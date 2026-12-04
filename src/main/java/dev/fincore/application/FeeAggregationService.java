package dev.fincore.application;

import dev.fincore.domain.BalancedJournal;
import dev.fincore.domain.FeeShardRouter;
import dev.fincore.domain.LedgerDirection;
import dev.fincore.domain.LedgerPosting;
import dev.fincore.domain.UuidOrder;
import dev.fincore.infrastructure.persistence.mapper.FeeAggregationMapper;
import dev.fincore.infrastructure.persistence.mapper.LedgerMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 手续费账户分片和归集服务。
 *
 * <p><strong>解决的问题：</strong>高并发成交若都写一个手续费账户，会形成行锁串行点。本服务让日常
 * 结算把手续费写入确定性分片账户，再由低频归集任务转入财资账户。</p>
 *
 * <p><strong>CPU 与锁优化：</strong>路由使用 2 的幂分片和位掩码完成 O(1) 计算；锁竞争从单账户拆到
 * 多个分片。归集不占成交热路径，并按 UUID 二进制顺序锁定账户，避免把字符串转换、随机锁序和死锁
 * 重试变成额外 CPU 消耗。</p>
 *
 * <p><strong>正确性边界：</strong>手续费分片仍是正式账本账户，不是可丢失缓存。归集键唯一约束阻止
 * 二次搬运；借贷平衡校验、分录、余额和任务状态必须在同一事务中提交。</p>
 *
 * @author FinCore Reliability Lab
 * @since 2026-08-27
 */
@Service
public class FeeAggregationService {
    /** 归集目标账户的唯一允许类型。 */
    private static final String TREASURY_ACCOUNT_TYPE = "SYSTEM_FEE_TREASURY";
    /** 手续费账户和归集任务持久化接口。 */
    private final FeeAggregationMapper feeMapper;
    /** 账户余额和不可变账本持久化接口。 */
    private final LedgerMapper ledgerMapper;

    /** 创建手续费归集服务。 */
    public FeeAggregationService(FeeAggregationMapper feeMapper, LedgerMapper ledgerMapper) {
        this.feeMapper = feeMapper;
        this.ledgerMapper = ledgerMapper;
    }

    /**
     * 幂等创建指定资产的全部手续费分片账户。
     *
     * @param asset 资产代码
     * @param shardCount 分片数量，必须是正的 2 的幂
     * @return 按账户所有者排序的分片账户
     */
    @Transactional(rollbackFor = Exception.class)
    public List<FeeAccount> ensureShards(String asset, int shardCount) {
        FeeShardRouter router = new FeeShardRouter(shardCount);
        for (int shard = 0; shard < shardCount; shard++) {
            String owner = router.accountOwner(shard);
            UUID id = UUID.nameUUIDFromBytes(("fee-shard:" + asset + ":" + shard).getBytes(StandardCharsets.UTF_8));
            feeMapper.insertShardAccount(id, owner, asset);
        }
        return feeMapper.findShards(asset).stream().map(FeeAggregationService::toFeeAccount).toList();
    }

    /**
     * 根据业务键查询应使用的手续费分片账户。
     *
     * @param asset 资产代码
     * @param shardCount 分片数量
     * @param businessKey 稳定业务键
     * @return 目标手续费账户
     */
    public FeeAccount route(String asset, int shardCount, String businessKey) {
        FeeShardRouter router = new FeeShardRouter(shardCount);
        String owner = router.accountOwner(router.shardFor(businessKey));
        FeeAggregationMapper.FeeAccountRow shard = feeMapper.findShard(owner, asset);
        if (shard == null) {
            throw new IllegalArgumentException("fee shard account not found: " + owner);
        }
        return toFeeAccount(shard);
    }

    /**
     * 幂等创建指定资产的财资账户。
     *
     * @param asset 资产代码
     * @return 财资账户
     */
    @Transactional(rollbackFor = Exception.class)
    public FeeAccount ensureTreasury(String asset) {
        UUID id = UUID.nameUUIDFromBytes(("fee-treasury:" + asset).getBytes(StandardCharsets.UTF_8));
        feeMapper.insertTreasury(id, asset);
        return toFeeAccount(feeMapper.findTreasury(asset));
    }

    /**
     * 把全部非零手续费分片余额幂等归集到财资账户。
     *
     * @param aggregationKey 归集幂等键
     * @param asset 资产代码
     * @param treasuryAccountId 财资账户编号
     * @return 归集金额和参与分片数量
     */
    @Transactional(rollbackFor = Exception.class)
    public AggregationOutcome aggregate(String aggregationKey, String asset, UUID treasuryAccountId) {
        if (aggregationKey == null || aggregationKey.isBlank()) {
            throw new IllegalArgumentException("aggregationKey is required");
        }
        // 归集键唯一约束保证重复调度不会二次搬运手续费。
        int created = feeMapper.insertAggregation(aggregationKey, asset, treasuryAccountId);
        if (created == 0) {
            return current(aggregationKey, true);
        }

        AccountRow treasury = toAccountRow(requireAccount(ledgerMapper.findAccount(treasuryAccountId),
            treasuryAccountId));
        if (!asset.equals(treasury.asset()) || !TREASURY_ACCOUNT_TYPE.equals(treasury.type())) {
            throw new IllegalArgumentException("treasury account type or asset mismatch");
        }

        List<UUID> ids = ledgerMapper.findFeeShardIds(asset).stream()
            .map(LedgerMapper.AccountIdRow::accountId)
            .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        ids.add(treasuryAccountId);
        UuidOrder.sortAndRemoveDuplicates(ids);
        // 所有账户按固定 UUID 顺序加锁，避免多个归集任务形成锁顺序环。
        List<AccountRow> locked = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            locked.add(toAccountRow(requireAccount(ledgerMapper.lockAccount(id), id)));
        }
        List<AccountRow> shards = locked.stream().filter(a -> "SYSTEM_FEE_SHARD".equals(a.type()))
            .filter(a -> a.balance().signum() > 0).toList();
        BigDecimal total = shards.stream().map(AccountRow::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.signum() == 0) {
            feeMapper.markEmptySuccess(aggregationKey);
            return new AggregationOutcome(aggregationKey, "SUCCESS", BigDecimal.ZERO, false, 0);
        }

        List<LedgerPosting> postings = new ArrayList<>();
        for (AccountRow shard : shards) {
            postings.add(new LedgerPosting(
                shard.id(),
                LedgerDirection.DEBIT,
                shard.balance()
            ));
        }
        postings.add(new LedgerPosting(treasuryAccountId, LedgerDirection.CREDIT, total));
        BalancedJournal.requireBalanced(postings);
        // 分录、余额和任务状态在同一事务提交，任一步失败都会整体回滚。
        UUID transactionId = UUID.randomUUID();
        ledgerMapper.insertTransaction(
            transactionId, "FEE_AGG:" + aggregationKey, "FEE_AGGREGATION", asset);
        ledgerMapper.insertEntries(transactionId, postings.stream()
            .map(posting -> new LedgerMapper.LedgerEntryRow(
                UUID.randomUUID(), posting.accountId(), posting.direction().name(), posting.amount()))
            .toList());
        for (AccountRow shard : shards) {
            if (ledgerMapper.debitExact(shard.id(), shard.balance(), shard.balance()) != 1) {
                throw new IllegalStateException("fee shard changed during aggregation");
            }
        }
        if (ledgerMapper.credit(treasuryAccountId, total) != 1) {
            throw new IllegalStateException("treasury credit rejected");
        }
        feeMapper.markSuccess(aggregationKey, total);
        return new AggregationOutcome(aggregationKey, "SUCCESS", total, false, shards.size());
    }

    /** 校验查询或加锁返回的账户存在，避免把缺失账户退化成空指针。 */
    private static LedgerMapper.LockedAccountRow requireAccount(LedgerMapper.LockedAccountRow row, UUID id) {
        if (row == null) {
            throw new IllegalArgumentException("account not found: " + id);
        }
        return row;
    }

    /** 把通用账户锁快照转换为归集服务内部模型。 */
    private static AccountRow toAccountRow(LedgerMapper.LockedAccountRow row) {
        return new AccountRow(row.accountId(), row.asset(), row.accountType(), row.balance());
    }

    /** 查询已有归集结果，用于幂等重放。 */
    private AggregationOutcome current(String key, boolean duplicate) {
        FeeAggregationMapper.AggregationRow row = feeMapper.findAggregation(key);
        return new AggregationOutcome(row.aggregationKey(), row.status(), row.totalAmount(), duplicate, 0);
    }

    /** 把 Mapper 记录转换为对外手续费账户快照。 */
    private static FeeAccount toFeeAccount(FeeAggregationMapper.FeeAccountRow row) {
        return new FeeAccount(row.accountId(), row.ownerId(), row.asset(), row.balance());
    }

    /** 归集事务使用的账户内部快照。 */
    private record AccountRow(UUID id, String asset, String type, BigDecimal balance) {
    }

    /**
     * 手续费账户快照。
     *
     * @param accountId 账户编号
     * @param ownerId 所有者
     * @param asset 资产代码
     * @param balance 当前余额
     */
    public record FeeAccount(UUID accountId, String ownerId, String asset, BigDecimal balance) {
    }

    /**
     * 手续费归集结果。
     *
     * @param aggregationKey 归集幂等键
     * @param status 归集状态
     * @param totalAmount 归集总额
     * @param duplicate 是否为幂等重放
     * @param aggregatedShardCount 发生资金移动的分片数量
     */
    public record AggregationOutcome(String aggregationKey, String status, BigDecimal totalAmount,
                                     boolean duplicate, int aggregatedShardCount) {
    }
}
