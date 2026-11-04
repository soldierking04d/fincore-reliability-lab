package dev.fincore.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.domain.FenceToken;
import dev.fincore.domain.SandboxDeliveryCommand;
import dev.fincore.domain.ShardRouter;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.AccountRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.CommandRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.DeliveryRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.EventRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.LedgerRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.OrderRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.PositionRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.SessionRow;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper.TradeRow;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 有界、持久化的 SIMULATED 现货和线性永续交易沙箱，不接入真实托管通道。
 *
 * <p>核心不变量是资产守恒：有限期初夹具加不可变分录解释所有钱包余额，可用金额扣除订单预占、
 * 交割在途和持仓保证金。受理的撮合事实先持久化，再通过 Kafka 交割。同一会话以数据库行锁串行，
 * 随后按 UUID 顺序锁住账户。这是规模明确的教学聚合，不能把它作为生产吞吐基准。</p>
 *
 * <p>资金结算只能由持有效租约的 Kafka Worker 执行。暂停会把 HELD 事实和在途义务保留在
 * PostgreSQL，不记录 Inbox 成功；恢复时重新发布原始消息身份。旧 Worker 必须在真实提交前失败关闭。
 * 业务拒绝回滚保存点并留下回执，意外错误回滚整个命令。手续费明确为零；资金费、强平成交、真实
 * KYC 和外部资金通道不在本有界模型内。</p>
 *
 * @author FinCore Reliability Lab
 * @since 1.5.0
 */
@Profile("lab")
@Service
public class ExchangeSandboxService {
    /** 固定会话主体，调用方不能自行指定可信资金身份。 */
    private static final String ACTOR_USER = "USER";
    private static final String ACTOR_MAKER = "MAKER";
    private static final String ACTOR_TREASURY = "TREASURY";
    private static final String ACTOR_SINK = "SINK";
    /** 固定模拟资产与市场。 */
    private static final String ASSET_BTC = "BTC";
    private static final String ASSET_USDT = "USDT";
    private static final String MARKET_SPOT = "SPOT";
    private static final String MARKET_PERP = "PERP";
    /** 交易方向和终态常量同时用于业务校验与快照。 */
    private static final String SIDE_BUY = "BUY";
    private static final String SIDE_SELL = "SELL";
    private static final String STATUS_SETTLED = "SETTLED";
    private static final String STATUS_CANCELED = "CANCELED";
    /** 多处使用的命令及参数名保持一致。 */
    private static final String CMD_DEPOSIT = "DEPOSIT";
    private static final String CMD_WITHDRAW = "WITHDRAW";
    private static final String CMD_LOSE_RESPONSE = "LOSE_RESPONSE";
    private static final String CMD_RESUME_DELIVERY = "RESUME_DELIVERY";
    private static final String CMD_CANCEL_ORDER = "CANCEL_ORDER";
    private static final String PARAM_AMOUNT = "amount";
    private static final String PARAM_PRICE = "price";
    private static final String PARAM_QUANTITY = "quantity";
    private static final String PARAM_ORDER_ID = "orderId";
    /** 所有公开输入都先受固定格式与长度限制。 */
    private static final String TOKEN_PATTERN = "[A-Fa-f0-9]{64}";
    private static final int MAX_PARAMETERS = 10;
    private static final int MAX_PARAMETER_KEY_LENGTH = 40;
    private static final int MAX_PARAMETER_VALUE_LENGTH = 100;
    private static final int MAX_COMMAND_TYPE_LENGTH = 40;
    /** 输入与派生金额统一八位小数，双腿分录采用对称 HALF_EVEN 舍入。 */
    private static final int SCALE = 8;
    /** 金额始终使用十进制，不使用二进制浮点数。 */
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(SCALE);
    /** 固定教学杠杆，不代表真实交易所规则。 */
    private static final BigDecimal LEVERAGE = new BigDecimal("5");
    /** 每单价格上限，控制模拟风险规模。 */
    private static final BigDecimal MAX_PRICE = new BigDecimal("1000000");
    /** 固定单笔数量上限，保持聚合及夹具敞口有界。 */
    private static final BigDecimal MAX_QUANTITY = new BigDecimal("10");
    /** 单笔转账有界，不能以无限请求金额消耗夹具。 */
    private static final BigDecimal MAX_TRANSFER = new BigDecimal("100000");
    /** 委托和执行价格均限制在参考价上下百分之二十内。 */
    private static final BigDecimal PRICE_DEVIATION = new BigDecimal("0.20");
    /** 每个能力令牌会话的正常命令数量上限。 */
    private static final int MAX_COMMANDS = 200;
    /** 正常命令上限后仅允许一次恢复和最多六十张存量订单的撤销，避免限额困住既有义务。 */
    private static final int MAX_RECOVERY_COMMANDS = 61;
    /** 全局上限在 PostgreSQL 创建锁内裁决；保留过期历史，不自动删账回收容量。 */
    private static final int MAX_SESSIONS = 5_000;
    /** Maker 和用户分别限制累计订单数，历史订单也计入。 */
    private static final int MAX_ORDERS_PER_ACTOR = 30;
    /** 取得锁后按数据库时间检查参考价新鲜度。 */
    private static final Duration QUOTE_AGE = Duration.ofSeconds(60);
    /** 按会话隔离的持久化访问接口。 */
    private final ExchangeSandboxMapper mapper;
    /** 复用应用已有的 PostgreSQL 到 Kafka 真实 Outbox。 */
    private final OutboxMapper outbox;
    /** 完整请求指纹与强类型 Kafka 载荷的序列化器。 */
    private final ObjectMapper json;
    /** 与已有资金 Worker 共用数据面租约校验。 */
    private final ShardLeaseService leases;
    /** 会话 UUID 路由到已有金融命令共用的租约 Worker 基础设施。 */
    private final ShardRouter router;

    /** 创建独立模拟交易服务；浏览器状态不能成为金融模型的事实来源。 */
    public ExchangeSandboxService(ExchangeSandboxMapper mapper, OutboxMapper outbox, ObjectMapper json,
                                  ShardLeaseService leases,
                                  @Value("${fincore.worker.shard-count:8}") int shardCount) {
        this.mapper = mapper;
        this.outbox = outbox;
        this.json = json;
        this.leases = leases;
        this.router = new ShardRouter(shardCount);
    }

    /**
     * 创建能力令牌所属聚合，用户期初资金为零，系统模拟资金来源明确且有限。
     * 相同 UUID 和令牌可以安全重放，另一个令牌不能替换原有访问能力。
     */
    @Transactional(rollbackFor = Exception.class)
    public Snapshot create(UUID sessionId, String token) {
        Objects.requireNonNull(sessionId, "sessionId");
        String hash = tokenHash(token);
        mapper.lockCreation();
        if (mapper.lockSession(sessionId) == null && mapper.sessionCount() >= MAX_SESSIONS) {
            throw new BusinessConflictException("SANDBOX_CAPACITY: simulated session capacity requires operator review");
        }
        int inserted = mapper.insertSession(sessionId, hash);
        State state = authorized(sessionId, token);
        if (inserted == 0) {
            freezeIfDifferent(state);
            return render(state);
        }
        for (String actor : List.of(ACTOR_USER, ACTOR_MAKER, ACTOR_TREASURY, ACTOR_SINK)) {
            for (String asset : List.of(ASSET_BTC, ASSET_USDT)) {
                BigDecimal opening = fixture(actor, asset);
                AccountRow row = new AccountRow(UUID.randomUUID(), sessionId, actor, asset,
                    opening, opening, ZERO, ZERO, ZERO);
                state.accounts.put(key(actor, asset), row);
                state.newLedger.add(new LedgerRow(UUID.randomUUID(), sessionId, null, row.accountId(),
                    actor, asset, ZERO, opening, "SIMULATED_OPENING", state.now));
            }
        }
        for (String actor : List.of(ACTOR_USER, ACTOR_MAKER)) {
            state.positions.put(actor, new PositionRow(sessionId, actor, ZERO, ZERO, ZERO, ZERO));
        }
        event(state, "SESSION_CREATED", "SIMULATED: user starts at zero; finite treasury and maker fixtures; fees 0");
        touch(state);
        persist(state);
        return render(load(mapper.lockSession(sessionId)));
    }

    /** 查询一致版本；无法解释的金融差异只冻结待复核，不自动修复。 */
    @Transactional(rollbackFor = Exception.class)
    public Snapshot snapshot(UUID sessionId, String token) {
        State state = authorized(sessionId, token);
        freezeIfDifferent(state);
        return render(state);
    }

    /**
     * 执行唯一命令，每次重试都比对规范化后的完整请求，包括已经拒绝的请求；
     * 不允许修改载荷，把原有决定悄悄转换成新的资金操作。
     */
    @Transactional(rollbackFor = Exception.class)
    public Snapshot command(UUID sessionId, String token, CommandRequest command) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(command.commandId(), "commandId");
        State state = authorized(sessionId, token);
        String type = normalizeType(command.type());
        Map<String, String> parameters = canonicalParameters(command.parameters());
        String request = encode(List.of(type, parameters));
        CommandRow previous = state.commands.stream().filter(row -> row.commandId().equals(command.commandId()))
            .findFirst().orElse(null);
        if (previous != null) {
            if (!previous.request().equals(request)) {
                throw new BusinessConflictException("COMMAND_PAYLOAD_CONFLICT: reuse the original command payload");
            }
            freezeIfDifferent(state);
            return render(state);
        }
        if (state.commands.size() >= MAX_COMMANDS && !boundedRecovery(state, type, parameters)) {
            throw new BusinessConflictException("SESSION_COMMAND_LIMIT: create a new simulated session");
        }
        freezeIfDifferent(state);
        mapper.savepoint();
        String status = "APPLIED";
        String reason = "APPLIED: command committed to the simulated exchange";
        try {
            reject(state.frozen, "SESSION_FROZEN", "financial difference requires review");
            status = apply(state, command.commandId(), type, parameters);
            requireHealthy(state);
        } catch (RejectedException rejection) {
            mapper.rollbackCommand();
            state = load(mapper.lockSession(sessionId));
            status = "REJECTED";
            reason = rejection.getMessage();
        }
        mapper.releaseCommand();
        state.newCommands.add(new CommandRow(sessionId, command.commandId(), type, request, status, reason, state.now));
        event(state, "COMMAND_" + status, type + ": " + reason);
        touch(state);
        persist(state);
        return render(load(mapper.lockSession(sessionId)));
    }

    /**
     * 在后续非设防命令已经持久化后，消费一次刻意丢失响应的故障。
     * 控制器只在返回 true 时报告响应不确定；重放和 GET 始终可用于恢复原命令状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean consumeLostResponse(UUID sessionId, String token, UUID commandId) {
        State state = authorized(sessionId, token);
        CommandRow receipt = state.commands.stream().filter(row -> row.commandId().equals(commandId)).findFirst().orElse(null);
        if (receipt == null || CMD_LOSE_RESPONSE.equals(receipt.type()) || !state.loseResponseArmed
            || mapper.responseLost(sessionId, commandId) != 0) {
            return false;
        }
        changed(mapper.insertResponseLoss(sessionId, commandId));
        state.loseResponseArmed = false;
        event(state, "RESPONSE_LOST", "Durable command accepted; recover the original command receipt with GET");
        touch(state);
        persist(state);
        return true;
    }

    /** 路由稳定绑定会话，Kafka 命令只携带身份，不携带可被篡改的金融金额。 */
    public String shardKey(SandboxDeliveryCommand command) {
        return command.sessionId().toString();
    }

    /**
     * 仅供 Worker 使用的原子交割，HTTP 控制器不得直接调用。浏览器会话过期不能取消已经受理的
     * 金融义务。暂停后可把消息确认为 HELD，因为独立持久化的在途事实仍在，恢复命令会重新发布它。
     */
    @Transactional(rollbackFor = Exception.class)
    public Snapshot settle(SandboxDeliveryCommand command, FenceToken fence) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(fence, "worker fence");
        if (fence.shardId() != router.shardFor(shardKey(command))) {
            throw new FenceRejectedException("fence rejected: wrong sandbox shard");
        }
        requireFenceThroughCommit(fence);
        SessionRow session = mapper.lockSession(command.sessionId());
        if (session == null) {
            throw new IllegalArgumentException("simulated delivery session does not exist");
        }
        State state = load(session);
        DeliveryRow delivery = state.deliveries.get(command.deliveryId());
        if (delivery == null) {
            throw new IllegalArgumentException("delivery does not belong to the simulated session");
        }
        var inbox = mapper.inbox(command.sessionId(), command.messageId());
        if (inbox != null && !inbox.deliveryId().equals(delivery.deliveryId())) {
            throw new IllegalArgumentException("message identity conflicts with a different delivery");
        }
        if (STATUS_SETTLED.equals(delivery.status())) {
            if (inbox == null) {
                changed(mapper.insertInbox(command.sessionId(), command.messageId(), command.deliveryId()));
            }
            state.deliveries.put(delivery.deliveryId(), deliveryStatus(delivery, STATUS_SETTLED, true, state.now));
            event(state, "DUPLICATE_DELIVERY", "Original delivery replayed without changing financial state");
        } else if (state.deliveryPaused) {
            state.deliveries.put(delivery.deliveryId(), deliveryStatus(delivery, "HELD", false, state.now));
            event(state, "DELIVERY_HELD", "Pending obligation retained; no ledger or inbox success written");
        } else {
            freezeIfDifferent(state);
            if (state.frozen) {
                state.deliveries.put(delivery.deliveryId(), deliveryStatus(delivery, "HELD", false, state.now));
                event(state, "DELIVERY_FROZEN", "Persisted obligation held for financial review; no inbox success written");
                touch(state);
                persist(state);
                leases.requireValidFenceForUpdate(fence);
                return render(load(mapper.lockSession(command.sessionId())));
            }
            switch (delivery.kind()) {
                case CMD_DEPOSIT:
                case CMD_WITHDRAW:
                    settleTransfer(state, delivery);
                    break;
                case MARKET_SPOT:
                    settleSpot(state, delivery);
                    break;
                case MARKET_PERP:
                    settlePerpetual(state, delivery);
                    break;
                default:
                    throw new IllegalStateException("unknown persisted sandbox delivery kind");
            }
            state.deliveries.put(delivery.deliveryId(), deliveryStatus(delivery, STATUS_SETTLED, false, state.now));
            requireHealthy(state);
            event(state, "DELIVERY_SETTLED", delivery.kind() + " atomically settled; simulated funds only, fees 0");
            touch(state);
            persist(state);
            changed(mapper.insertInbox(command.sessionId(), command.messageId(), command.deliveryId()));
            changed(outbox.insert(UUID.randomUUID(), command.sessionId().toString(), "EXCHANGE_SANDBOX_DELIVERY_SETTLED",
                encode(Map.of("sessionId", command.sessionId(), "deliveryId", command.deliveryId(), "fundsMode", "SIMULATED"))));
            leases.requireValidFenceForUpdate(fence);
            return render(load(mapper.lockSession(command.sessionId())));
        }
        touch(state);
        persist(state);
        leases.requireValidFenceForUpdate(fence);
        return render(load(mapper.lockSession(command.sessionId())));
    }

    /** 持久化前明确命令类别；预期业务失败必须形成拒绝，不能伪装成成功。 */
    private String apply(State state, UUID commandId, String type, Map<String, String> parameters) {
        switch (type) {
            case "OPEN_ACCOUNT": {
                keys(parameters);
                reject(!"NEW".equals(state.state), "ACCOUNT_ALREADY_OPEN", "account is already open");
                state.state = "OPEN";
                break;
            }
            case "KYC_APPROVE": {
                keys(parameters);
                reject(!"OPEN".equals(state.state), "ACCOUNT_NOT_OPEN", "open the simulated account first");
                state.state = "VERIFIED";
                break;
            }
            case "QUOTE": {
                verified(state);
                keys(parameters, PARAM_PRICE);
                state.referencePrice = number(parameters, PARAM_PRICE, MAX_PRICE);
                state.referenceAt = state.now;
                break;
            }
            case "MARK_PRICE": {
                verified(state);
                keys(parameters, PARAM_PRICE);
                state.markPrice = number(parameters, PARAM_PRICE, MAX_PRICE);
                break;
            }
            case CMD_DEPOSIT:
            case CMD_WITHDRAW: {
                verified(state);
                keys(parameters, PARAM_AMOUNT);
                transferRequest(state, type, number(parameters, PARAM_AMOUNT, MAX_TRANSFER));
                return "ACCEPTED";
            }
            case "SPOT_ORDER":
            case "PERP_ORDER":
            case "SEED_LIQUIDITY": {
                placeCommand(state, commandId, type, parameters);
                return "ACCEPTED";
            }
            case CMD_CANCEL_ORDER: {
                cancelCommand(state, parameters);
                break;
            }
            case "PAUSE_DELIVERY": {
                keys(parameters);
                state.deliveryPaused = true;
                break;
            }
            case CMD_RESUME_DELIVERY: {
                resumeDelivery(state, parameters);
                break;
            }
            case "REPLAY_DELIVERY": {
                keys(parameters, "deliveryId");
                UUID delivery = identity(parameters, "deliveryId");
                reject(!state.deliveries.containsKey(delivery), "DELIVERY_NOT_FOUND", "delivery does not belong to this session");
                state.publish.add(delivery);
                break;
            }
            case CMD_LOSE_RESPONSE: {
                keys(parameters);
                state.loseResponseArmed = true;
                break;
            }
            default:
                throw new RejectedException("UNKNOWN_COMMAND: unsupported simulated exchange command");
        }
        return "APPLIED";
    }

    /** 撮合命令先限定交易主体及市场，再进入共用的真实订单簿流程。 */
    private void placeCommand(State state, UUID commandId, String type, Map<String, String> parameters) {
        verified(state);
        keys(parameters, "market", "side", PARAM_PRICE, PARAM_QUANTITY, "reduceOnly");
        String actor = "SEED_LIQUIDITY".equals(type) ? ACTOR_MAKER : ACTOR_USER;
        String market = "SEED_LIQUIDITY".equals(type) ? required(parameters, "market")
            : "SPOT_ORDER".equals(type) ? MARKET_SPOT : MARKET_PERP;
        oneOf(market, "market", MARKET_SPOT, MARKET_PERP);
        reject(parameters.containsKey("market") && !market.equals(parameters.get("market")),
            "MARKET_MISMATCH", "market parameter must agree with the command type");
        place(state, commandId, actor, market, parameters);
    }

    /** 取消只处理当前会话的开放委托；已取消命令重试不再次释放资金。 */
    private void cancelCommand(State state, Map<String, String> parameters) {
        verified(state);
        keys(parameters, PARAM_ORDER_ID);
        UUID orderId = identity(parameters, PARAM_ORDER_ID);
        OrderRow order = state.orders.get(orderId);
        reject(order == null, "ORDER_NOT_FOUND", "order does not belong to this session");
        if (!STATUS_CANCELED.equals(order.status())) {
            reject(!open(order), "ORDER_TERMINAL", "filled orders cannot be canceled");
            cancel(state, order);
        }
    }

    /** 恢复只重新发布已有义务，不创建第二份资金事实。 */
    private void resumeDelivery(State state, Map<String, String> parameters) {
        keys(parameters);
        state.deliveryPaused = false;
        for (DeliveryRow delivery : state.deliveries.values()) {
            if (!STATUS_SETTLED.equals(delivery.status())) {
                state.publish.add(delivery.deliveryId());
            }
        }
    }

    /** 先预留有限模拟池或用户金额，最终双腿资金转移由 Worker 执行。 */
    private void transferRequest(State state, String kind, BigDecimal amount) {
        boolean perpetualPending = state.deliveries.values().stream().anyMatch(row -> MARKET_PERP.equals(row.kind())
            && !STATUS_SETTLED.equals(row.status()) && (ACTOR_USER.equals(row.debitActor()) || ACTOR_USER.equals(row.creditActor())));
        reject(CMD_WITHDRAW.equals(kind) && (state.positions.get(ACTOR_USER).quantity().signum() != 0 || perpetualPending),
            "OPEN_POSITION_WITHDRAW_BLOCKED", "settle and close the simulated perpetual position before withdrawal");
        String debit = CMD_DEPOSIT.equals(kind) ? ACTOR_TREASURY : ACTOR_USER;
        String credit = CMD_DEPOSIT.equals(kind) ? ACTOR_USER : ACTOR_SINK;
        AccountRow payer = account(state, debit, ASSET_USDT);
        reject(available(payer).compareTo(amount) < 0, "INSUFFICIENT_AVAILABLE", "available simulated funds do not cover the request");
        move(state, debit, ASSET_USDT, ZERO, ZERO, amount, ZERO);
        DeliveryRow delivery = new DeliveryRow(UUID.randomUUID(), state.id, kind, debit, credit,
            amount, ZERO, ZERO, amount, ZERO, false, "PENDING", 0, 0, state.now, null);
        state.deliveries.put(delivery.deliveryId(), delivery);
        state.publish.add(delivery.deliveryId());
    }

    /** 对持久化对手订单按价格时间优先实际撮合，支持部分成交，规模由订单上限约束。 */
    private void place(State state, UUID commandId, String actor, String market, Map<String, String> parameters) {
        String side = required(parameters, "side");
        oneOf(side, "side", SIDE_BUY, SIDE_SELL);
        BigDecimal price = number(parameters, PARAM_PRICE, MAX_PRICE);
        BigDecimal quantity = number(parameters, PARAM_QUANTITY, MAX_QUANTITY);
        boolean reduce = bool(parameters, "reduceOnly");
        reject(MARKET_SPOT.equals(market) && reduce, "SPOT_REDUCE_ONLY", "reduce-only applies to perpetual positions");
        reject(state.referenceAt == null || state.referenceAt.isBefore(state.now.minus(QUOTE_AGE)),
            "STALE_REFERENCE", "refresh the reference quote; maximum age is 60 seconds");
        reject(price.subtract(state.referencePrice).abs().compareTo(state.referencePrice.multiply(PRICE_DEVIATION)) > 0,
            "PRICE_DEVIATION", "limit price exceeds the 20 percent reference protection");
        reject(state.orders.values().stream().filter(row -> row.actor().equals(actor)).count() >= MAX_ORDERS_PER_ACTOR,
            "ORDER_LIMIT", "this actor has reached the session order limit");
        BigDecimal unit;
        if (MARKET_PERP.equals(market)) {
            reject(state.deliveries.values().stream().anyMatch(row -> MARKET_PERP.equals(row.kind()) && !STATUS_SETTLED.equals(row.status())),
                "PERP_DELIVERY_PENDING", "settle pending perpetual deliveries before another risk-changing order");
            unit = perpetualReserve(state, actor, side, price, quantity, reduce);
        } else {
            unit = SIDE_BUY.equals(side) ? price : BigDecimal.ONE;
        }
        BigDecimal reserved = rounded(unit.multiply(quantity));
        String asset = MARKET_SPOT.equals(market) && SIDE_SELL.equals(side) ? ASSET_BTC : ASSET_USDT;
        reject(available(account(state, actor, asset)).compareTo(reserved) < 0,
            "INSUFFICIENT_AVAILABLE", "available funds do not cover the entire limit order reservation");
        move(state, actor, asset, ZERO, reserved, ZERO, ZERO);
        OrderRow taker = new OrderRow(UUID.randomUUID(), state.id, commandId, actor, market, side,
            price, quantity, ZERO, quantity, reserved, rounded(unit), reduce, "OPEN", ++state.sequence);
        state.orders.put(taker.orderId(), taker);
        while (open(taker) && taker.remaining().signum() > 0) {
            OrderRow maker = bestMaker(state, taker);
            if (maker == null || (SIDE_BUY.equals(side) ? price.compareTo(maker.price()) < 0 : price.compareTo(maker.price()) > 0)) {
                break;
            }
            reject(maker.price().subtract(state.referencePrice).abs().compareTo(state.referencePrice.multiply(PRICE_DEVIATION)) > 0,
                "EXECUTION_PRICE_DEVIATION", "resting execution price exceeds current reference protection; cancel stale liquidity");
            if (maker.actor().equals(actor)) {
                cancel(state, taker);
                event(state, "SELF_TRADE_PREVENTED", "CANCEL_TAKER released only unmatched reservation");
                break;
            }
            reject(MARKET_PERP.equals(market) && maker.reduceOnly() != reduce,
                "PERP_DIRECTION_CONFLICT", "both counterpart orders must agree on opening or reducing this net position");
            BigDecimal fill = taker.remaining().min(maker.remaining());
            BigDecimal notional = rounded(maker.price().multiply(fill));
            reject(notional.signum() == 0, "DUST_NOTIONAL", "derived trade amount rounds to zero");
            OrderRow buy = SIDE_BUY.equals(side) ? taker : maker;
            OrderRow sell = SIDE_SELL.equals(side) ? taker : maker;
            BigDecimal buyCost = tradeBudget(state, buy, fill, maker.price(), notional);
            BigDecimal sellCost = tradeBudget(state, sell, fill, maker.price(), notional);
            stageOrder(state, buy, fill, buyCost);
            stageOrder(state, sell, fill, sellCost);
            DeliveryRow delivery = new DeliveryRow(UUID.randomUUID(), state.id, market, buy.actor(), sell.actor(),
                notional, fill, maker.price(), buyCost, sellCost, reduce, "PENDING", 0, 0, state.now, null);
            state.deliveries.put(delivery.deliveryId(), delivery);
            TradeRow trade = new TradeRow(UUID.randomUUID(), state.id, market, buy.orderId(), sell.orderId(),
                maker.price(), fill, notional, ++state.sequence, delivery.deliveryId());
            state.newTrades.add(trade);
            state.publish.add(delivery.deliveryId());
            taker = state.orders.get(taker.orderId());
            event(state, "MATCH_EXECUTED", market + " price/time execution persisted; financial delivery is pending");
        }
    }

    /** 固定五倍杠杆并预留价格保护空间；只减仓单额外预占持仓保证金不能覆盖的亏损。 */
    private BigDecimal perpetualReserve(State state, String actor, String side, BigDecimal price,
                                        BigDecimal quantity, boolean reduce) {
        PositionRow position = state.positions.get(actor);
        boolean buy = SIDE_BUY.equals(side);
        List<OrderRow> resting = state.orders.values().stream().filter(row -> row.actor().equals(actor)
            && MARKET_PERP.equals(row.market()) && open(row)).toList();
        reject(resting.stream().anyMatch(row -> !row.side().equals(side) || row.reduceOnly() != reduce),
            "PERP_DIRECTION_CONFLICT", "cancel incompatible resting perpetual orders first");
        if (!reduce) {
            BigDecimal positionEquity = position.margin().add(rounded(state.markPrice.subtract(position.entryPrice())
                .multiply(position.quantity())));
            reject(position.quantity().signum() != 0 && positionEquity.signum() <= 0,
                "POSITION_EQUITY_EXHAUSTED", "isolated position equity is exhausted; only risk-reducing actions are allowed");
            reject(position.quantity().signum() != 0 && (position.quantity().signum() > 0) != buy,
                "REDUCE_ONLY_REQUIRED", "opposite-side orders must explicitly reduce the current net position");
            return rounded(state.referencePrice.multiply(BigDecimal.ONE.add(PRICE_DEVIATION)).divide(LEVERAGE, SCALE, RoundingMode.HALF_EVEN));
        }
        reject(position.quantity().signum() == 0 || (position.quantity().signum() > 0) == buy,
            "REDUCE_ONLY_DIRECTION", "reduce-only must oppose an existing position");
        BigDecimal restingQuantity = resting.stream().map(OrderRow::remaining).reduce(ZERO, BigDecimal::add);
        reject(quantity.add(restingQuantity).compareTo(position.quantity().abs()) > 0,
            "REDUCE_ONLY_QUANTITY", "reduce-only cannot exceed the uncommitted existing position");
        BigDecimal lossPerUnit = (buy ? price.subtract(position.entryPrice()) : position.entryPrice().subtract(price)).max(ZERO);
        BigDecimal marginPerUnit = position.margin().divide(position.quantity().abs(), SCALE, RoundingMode.DOWN);
        return rounded(lossPerUnit.subtract(marginPerUnit).max(ZERO));
    }

    /** 不可变交割事实记录实际成交义务，不把未使用的限价预算当作应付资金。 */
    private BigDecimal tradeBudget(State state, OrderRow order, BigDecimal quantity, BigDecimal price, BigDecimal notional) {
        if (MARKET_SPOT.equals(order.market())) {
            return SIDE_BUY.equals(order.side()) ? notional : quantity;
        }
        if (!order.reduceOnly()) {
            BigDecimal margin = notional.divide(LEVERAGE, SCALE, RoundingMode.HALF_EVEN);
            reject(margin.signum() == 0, "DUST_MARGIN", "derived initial margin rounds to zero");
            return margin;
        }
        PositionRow position = state.positions.get(order.actor());
        BigDecimal signed = quantity.multiply(BigDecimal.valueOf(position.quantity().signum()));
        BigDecimal pnl = rounded(price.subtract(position.entryPrice()).multiply(signed));
        BigDecimal released = releasedMargin(position, quantity);
        return pnl.negate().subtract(released).max(ZERO);
    }

    /** 仅将已成交预算从预占转为在途，价格改善差额立即回到可用。 */
    private void stageOrder(State state, OrderRow order, BigDecimal fill, BigDecimal actual) {
        BigDecimal remaining = order.remaining().subtract(fill);
        BigDecimal budget = remaining.signum() == 0 ? order.reserved()
            : rounded(order.reservePerUnit().multiply(fill)).min(order.reserved());
        reject(budget.compareTo(actual) < 0, "INSUFFICIENT_EXECUTION_BUDGET", "execution exceeds the protected reservation");
        String asset = MARKET_SPOT.equals(order.market()) && SIDE_SELL.equals(order.side()) ? ASSET_BTC : ASSET_USDT;
        move(state, order.actor(), asset, ZERO, budget.negate(), actual, ZERO);
        OrderRow updated = new OrderRow(order.orderId(), order.sessionId(), order.commandId(), order.actor(), order.market(),
            order.side(), order.price(), order.quantity(), order.filled().add(fill), remaining, order.reserved().subtract(budget),
            order.reservePerUnit(), order.reduceOnly(), remaining.signum() == 0 ? "FILLED" : "PARTIALLY_FILLED", order.sequence());
        state.orders.put(order.orderId(), updated);
    }

    /** 同价按持久化 FIFO 序号排序，不依赖浏览器或 JVM 墙钟时间。 */
    private OrderRow bestMaker(State state, OrderRow taker) {
        Comparator<OrderRow> prices = Comparator.comparing(OrderRow::price);
        if (SIDE_SELL.equals(taker.side())) {
            prices = prices.reversed();
        }
        return state.orders.values().stream().filter(row -> !row.orderId().equals(taker.orderId())
            && row.market().equals(taker.market()) && !row.side().equals(taker.side()) && open(row))
            .min(prices.thenComparingLong(OrderRow::sequence)).orElse(null);
    }

    /** 撤单不得释放已成交在途或已锁定的持仓保证金。 */
    private void cancel(State state, OrderRow order) {
        String asset = MARKET_SPOT.equals(order.market()) && SIDE_SELL.equals(order.side()) ? ASSET_BTC : ASSET_USDT;
        move(state, order.actor(), asset, ZERO, order.reserved().negate(), ZERO, ZERO);
        state.orders.put(order.orderId(), new OrderRow(order.orderId(), order.sessionId(), order.commandId(), order.actor(),
            order.market(), order.side(), order.price(), order.quantity(), order.filled(), order.remaining(), ZERO,
            order.reservePerUnit(), order.reduceOnly(), STATUS_CANCELED, order.sequence()));
    }

    /** 转账消耗已持久化的付款义务，并追加金额相反的不可变分录。 */
    private void settleTransfer(State state, DeliveryRow delivery) {
        move(state, delivery.debitActor(), ASSET_USDT, delivery.amount().negate(), ZERO, delivery.amount().negate(), ZERO);
        move(state, delivery.creditActor(), ASSET_USDT, delivery.amount(), ZERO, ZERO, ZERO);
        journal(state, delivery, delivery.debitActor(), ASSET_USDT, delivery.amount().negate(), delivery.kind());
        journal(state, delivery, delivery.creditActor(), ASSET_USDT, delivery.amount(), delivery.kind());
    }

    /** BTC 和 USDT 两组交割分录共享同一个有围栏的 PostgreSQL 提交边界。 */
    private void settleSpot(State state, DeliveryRow delivery) {
        move(state, delivery.debitActor(), ASSET_USDT, delivery.amount().negate(), ZERO, delivery.amount().negate(), ZERO);
        move(state, delivery.creditActor(), ASSET_USDT, delivery.amount(), ZERO, ZERO, ZERO);
        move(state, delivery.creditActor(), ASSET_BTC, delivery.quantity().negate(), ZERO, delivery.quantity().negate(), ZERO);
        move(state, delivery.debitActor(), ASSET_BTC, delivery.quantity(), ZERO, ZERO, ZERO);
        journal(state, delivery, delivery.debitActor(), ASSET_USDT, delivery.amount().negate(), "SPOT_QUOTE");
        journal(state, delivery, delivery.creditActor(), ASSET_USDT, delivery.amount(), "SPOT_QUOTE");
        journal(state, delivery, delivery.creditActor(), ASSET_BTC, delivery.quantity().negate(), "SPOT_BASE");
        journal(state, delivery, delivery.debitActor(), ASSET_BTC, delivery.quantity(), "SPOT_BASE");
    }

    /** 开仓形成实际相反合约数量；平仓实现双方盈亏并释放逐仓保证金。 */
    private void settlePerpetual(State state, DeliveryRow delivery) {
        if (delivery.reduceOnly()) {
            BigDecimal netPnl = ZERO;
            for (String actor : List.of(delivery.debitActor(), delivery.creditActor())) {
                PositionRow position = state.positions.get(actor);
                netPnl = netPnl.add(rounded(delivery.price().subtract(position.entryPrice()).multiply(delivery.quantity())
                    .multiply(BigDecimal.valueOf(position.quantity().signum()))));
            }
            // 同一清算事务先计算完整净额；已耗尽的模拟池不应被合法双边盈亏的中间顺序卡住。
            move(state, ACTOR_TREASURY, ASSET_USDT, netPnl.negate(), ZERO, ZERO, ZERO);
            closePosition(state, delivery, delivery.debitActor(), delivery.buyBudget());
            closePosition(state, delivery, delivery.creditActor(), delivery.sellBudget());
        } else {
            openPosition(state, delivery, delivery.debitActor(), delivery.quantity(), delivery.buyBudget());
            openPosition(state, delivery, delivery.creditActor(), delivery.quantity().negate(), delivery.sellBudget());
        }
    }

    /** 在途保证金只消耗一次，并转入该持仓保证金分桶。 */
    private void openPosition(State state, DeliveryRow delivery, String actor, BigDecimal signed, BigDecimal margin) {
        PositionRow old = state.positions.get(actor);
        if (old.quantity().signum() != 0 && old.quantity().signum() != signed.signum()) {
            throw new IllegalStateException("opening delivery conflicts with current position direction");
        }
        BigDecimal quantity = old.quantity().add(signed);
        BigDecimal entry = old.entryPrice().multiply(old.quantity().abs()).add(delivery.price().multiply(signed.abs()))
            .divide(quantity.abs(), SCALE, RoundingMode.HALF_EVEN);
        state.positions.put(actor, new PositionRow(state.id, actor, quantity, entry, old.margin().add(margin), old.realizedPnl()));
        move(state, actor, ASSET_USDT, ZERO, ZERO, margin.negate(), margin);
        journal(state, delivery, actor, ASSET_USDT, ZERO, "PERP_OPEN_MARGIN");
    }

    /** 即使不同成本价产生不同已实现盈亏，清算池对手分录也让现金明确守恒。 */
    private void closePosition(State state, DeliveryRow delivery, String actor, BigDecimal pending) {
        PositionRow old = state.positions.get(actor);
        if (old.quantity().abs().compareTo(delivery.quantity()) < 0 || old.quantity().signum() == 0) {
            throw new IllegalStateException("reduce-only delivery exceeds the current position");
        }
        BigDecimal signed = delivery.quantity().multiply(BigDecimal.valueOf(old.quantity().signum()));
        BigDecimal quantity = old.quantity().subtract(signed);
        BigDecimal margin = releasedMargin(old, delivery.quantity());
        BigDecimal pnl = rounded(delivery.price().subtract(old.entryPrice()).multiply(signed));
        state.positions.put(actor, new PositionRow(state.id, actor, quantity, quantity.signum() == 0 ? ZERO : old.entryPrice(),
            old.margin().subtract(margin), old.realizedPnl().add(pnl)));
        move(state, actor, ASSET_USDT, pnl, ZERO, pending.negate(), margin.negate());
        journal(state, delivery, actor, ASSET_USDT, pnl, "PERP_CLOSE_" + actor);
        journal(state, delivery, ACTOR_TREASURY, ASSET_USDT, pnl.negate(), "PERP_CLOSE_" + actor);
    }

    /** 部分释放向下舍入使剩余单位保证金不减少；最后平仓释放全部，保证乱序交割预算保守。 */
    private static BigDecimal releasedMargin(PositionRow position, BigDecimal quantity) {
        return position.quantity().abs().compareTo(quantity) == 0 ? position.margin()
            : position.margin().multiply(quantity).divide(position.quantity().abs(), SCALE, RoundingMode.DOWN);
    }

    /** 账户修改先构成事务内候选状态，再由同一个明确事务整体持久化。 */
    private void move(State state, String actor, String asset, BigDecimal cash, BigDecimal reserved,
                      BigDecimal pending, BigDecimal margin) {
        AccountRow old = account(state, actor, asset);
        AccountRow row = new AccountRow(old.accountId(), state.id, actor, asset, old.openingBalance(),
            rounded(old.balance().add(cash)), rounded(old.reserved().add(reserved)), rounded(old.pending().add(pending)),
            rounded(old.positionMargin().add(margin)));
        reject(row.balance().signum() < 0 || row.reserved().signum() < 0 || row.pending().signum() < 0
            || row.positionMargin().signum() < 0 || available(row).signum() < 0,
            "FUNDS_NOT_COVERED", "cash does not cover reservations, pending obligations and position margin");
        state.accounts.put(key(actor, asset), row);
    }

    /** 以有限期初事实加不可变有符号分录，独立解释每个账户余额。 */
    private void journal(State state, DeliveryRow delivery, String actor, String asset, BigDecimal delta, String reason) {
        AccountRow row = account(state, actor, asset);
        state.newLedger.add(new LedgerRow(UUID.randomUUID(), state.id, delivery.deliveryId(), row.accountId(), actor, asset,
            rounded(delta), row.balance(), reason, state.now));
    }

    /** 先写父记录和事实，再写依赖明细；Outbox 明确放在最后一组金融写入。 */
    private void persist(State state) {
        for (AccountRow row : state.accounts.values()) {
            changed(state.accountIds.contains(row.accountId()) ? mapper.updateAccount(row) : mapper.insertAccount(row));
        }
        for (OrderRow row : state.orders.values()) {
            changed(state.orderIds.contains(row.orderId()) ? mapper.updateOrder(row) : mapper.insertOrder(row));
        }
        for (DeliveryRow row : state.deliveries.values()) {
            changed(state.deliveryIds.contains(row.deliveryId()) ? mapper.updateDelivery(row) : mapper.insertDelivery(row));
        }
        for (PositionRow row : state.positions.values()) {
            changed(state.positionActors.contains(row.actor()) ? mapper.updatePosition(row) : mapper.insertPosition(row));
        }
        for (TradeRow row : state.newTrades) {
            changed(mapper.insertTrade(row));
        }
        for (CommandRow row : state.newCommands) {
            changed(mapper.insertCommand(row));
        }
        for (EventRow row : state.newEvents) {
            changed(mapper.insertEvent(row));
        }
        for (LedgerRow row : state.newLedger) {
            changed(mapper.insertLedger(row));
        }
        changed(mapper.updateSession(state.sessionRow()));
        for (UUID deliveryId : state.publish) {
            changed(outbox.insert(UUID.randomUUID(), state.id.toString(), "EXCHANGE_SANDBOX_DELIVERY_REQUESTED",
                encode(new SandboxDeliveryCommand(state.id, deliveryId, messageId(deliveryId)))));
        }
    }

    /** 会话不存在、过期和令牌错误返回相同授权错误，避免泄露他人会话存在性。 */
    private State authorized(UUID sessionId, String token) {
        Objects.requireNonNull(sessionId, "sessionId");
        String supplied = tokenHash(token);
        SessionRow session = mapper.lockSession(sessionId);
        if (session == null || !MessageDigest.isEqual(session.tokenHash().getBytes(StandardCharsets.US_ASCII),
            supplied.getBytes(StandardCharsets.US_ASCII)) || !session.expiresAt().isAfter(mapper.now())) {
            throw new SecurityException("sandbox session is unavailable");
        }
        return load(session);
    }

    /** 所有集合规模有界并在会话锁内读取；PostgreSQL 是唯一权威事实来源。 */
    private State load(SessionRow session) {
        State state = new State(session, mapper.now());
        for (AccountRow row : mapper.accounts(state.id)) {
            state.accounts.put(key(row.actor(), row.asset()), row);
            state.accountIds.add(row.accountId());
        }
        for (OrderRow row : mapper.orders(state.id)) {
            state.orders.put(row.orderId(), row);
            state.orderIds.add(row.orderId());
        }
        for (DeliveryRow row : mapper.deliveries(state.id)) {
            state.deliveries.put(row.deliveryId(), row);
            state.deliveryIds.add(row.deliveryId());
        }
        for (PositionRow row : mapper.positions(state.id)) {
            state.positions.put(row.actor(), row);
            state.positionActors.add(row.actor());
        }
        state.trades.addAll(mapper.trades(state.id));
        state.commands.addAll(mapper.commands(state.id));
        state.events.addAll(mapper.events(state.id));
        state.ledger.addAll(mapper.ledger(state.id));
        return state;
    }

    /** 金融差异生成持久化冻结事件，不静默改账修复。 */
    private void freezeIfDifferent(State state) {
        if (!state.frozen && checks(state).stream().anyMatch(row -> "FAIL".equals(row.status()))) {
            state.frozen = true;
            event(state, "RECONCILIATION_FROZEN", "Opening facts, journals, reservations or pending obligations differ; manual review required");
            touch(state);
            persist(state);
            state.acceptPersisted();
        }
    }

    /** 写入候选状态必须通过与查询相同的独立重算检查。 */
    private void requireHealthy(State state) {
        if (checks(state).stream().anyMatch(row -> "FAIL".equals(row.status()))) {
            throw new IllegalStateException("simulated exchange financial invariant failed; transaction rejected");
        }
    }

    /** 独立核对现金、账户分桶、订单预占、交割义务和净合约数量。 */
    private List<CheckView> checks(State state) {
        boolean cash = true;
        boolean buckets = true;
        boolean held = true;
        boolean pending = true;
        boolean margin = true;
        List<LedgerRow> ledger = together(state.ledger, state.newLedger);
        for (AccountRow account : state.accounts.values()) {
            BigDecimal delta = ledger.stream().filter(row -> row.accountId().equals(account.accountId()))
                .map(LedgerRow::delta).reduce(ZERO, BigDecimal::add);
            cash &= equal(account.balance(), account.openingBalance().add(delta));
            buckets &= account.balance().signum() >= 0 && account.reserved().signum() >= 0
                && account.pending().signum() >= 0 && account.positionMargin().signum() >= 0 && available(account).signum() >= 0;
            BigDecimal expectedHeld = state.orders.values().stream().filter(row -> row.actor().equals(account.actor())
                && orderAsset(row).equals(account.asset())).map(OrderRow::reserved).reduce(ZERO, BigDecimal::add);
            held &= equal(account.reserved(), expectedHeld);
            BigDecimal expectedPending = ZERO;
            for (DeliveryRow delivery : state.deliveries.values()) {
                if (!STATUS_SETTLED.equals(delivery.status())) {
                    expectedPending = expectedPending.add(obligation(delivery, account.actor(), account.asset()));
                }
            }
            pending &= equal(account.pending(), expectedPending);
            PositionRow position = state.positions.get(account.actor());
            BigDecimal expectedMargin = ASSET_USDT.equals(account.asset()) && position != null ? position.margin() : ZERO;
            margin &= equal(account.positionMargin(), expectedMargin);
        }
        Map<String, BigDecimal> movement = new LinkedHashMap<>();
        for (LedgerRow row : ledger) {
            String identity = row.deliveryId() + ":" + row.asset();
            movement.merge(identity, row.delta(), BigDecimal::add);
        }
        boolean balanced = movement.values().stream().allMatch(value -> value.signum() == 0);
        BigDecimal contracts = state.positions.values().stream().map(PositionRow::quantity).reduce(ZERO, BigDecimal::add);
        return List.of(check("AGGREGATE_SHAPE", state.accounts.size() == 8 && state.positions.size() == 2,
                "All eight fixture wallets and both net-position records remain present"),
            check("BALANCE_LEDGER", cash, "Wallet equals finite opening balance plus immutable journal movements"),
            check("FUNDS_COVERAGE", buckets, "Available, reserved, pending and position margin are nonnegative"),
            check("ORDER_RESERVATIONS", held, "Account reservations equal unmatched order reservations"),
            check("PENDING_DELIVERIES", pending, "Pending buckets equal durable unsettled obligations"),
            check("POSITION_MARGIN", margin, "Account margin equals actual settled position margin"),
            check("BALANCED_JOURNAL", balanced, "Every delivery has zero signed cash movement per asset"),
            check("NET_CONTRACTS", contracts.signum() == 0, "Settled perpetual contracts sum to zero"));
    }

    /** 从持久化事实独立计算在途义务，不借用账户分桶值作为答案。 */
    private static BigDecimal obligation(DeliveryRow delivery, String actor, String asset) {
        if (CMD_DEPOSIT.equals(delivery.kind()) || CMD_WITHDRAW.equals(delivery.kind())) {
            return actor.equals(delivery.debitActor()) && ASSET_USDT.equals(asset) ? delivery.amount() : ZERO;
        }
        if (MARKET_SPOT.equals(delivery.kind())) {
            return actor.equals(delivery.debitActor()) && ASSET_USDT.equals(asset) ? delivery.amount()
                : actor.equals(delivery.creditActor()) && ASSET_BTC.equals(asset) ? delivery.quantity() : ZERO;
        }
        return !ASSET_USDT.equals(asset) ? ZERO : actor.equals(delivery.debitActor()) ? delivery.buyBudget()
            : actor.equals(delivery.creditActor()) ? delivery.sellBudget() : ZERO;
    }

    /** 金额明确输出十进制字符串，避免浏览器浮点计算被误当作金融证据。 */
    private Snapshot render(State state) {
        List<BalanceView> balances = state.accounts.values().stream()
            .sorted(Comparator.comparing(AccountRow::actor).thenComparing(AccountRow::asset))
            .map(row -> new BalanceView(row.accountId(), row.actor(), row.asset(), decimal(row.balance()), decimal(available(row)),
                decimal(row.reserved()), decimal(row.pending()), decimal(row.positionMargin()), decimal(row.openingBalance()))).toList();
        List<OrderView> orders = state.orders.values().stream().map(row -> new OrderView(row.orderId(), row.commandId(), row.actor(),
            row.market(), row.side(), decimal(row.price()), decimal(row.quantity()), decimal(row.filled()), decimal(row.remaining()),
            decimal(row.reserved()), row.status(), row.reduceOnly(), row.sequence())).toList();
        List<TradeView> trades = together(state.trades, state.newTrades).stream().map(row -> new TradeView(row.tradeId(), row.market(),
            row.buyOrderId(), row.sellOrderId(), decimal(row.price()), decimal(row.quantity()), decimal(row.notional()), row.sequence(), row.deliveryId())).toList();
        List<DeliveryView> deliveries = state.deliveries.values().stream().map(row -> new DeliveryView(row.deliveryId(), row.kind(), row.status(),
            decimal(row.amount()), decimal(row.quantity()), decimal(row.price()), row.attempts(), row.duplicateCount(), row.createdAt(), row.settledAt())).toList();
        List<PositionView> positions = state.positions.values().stream().map(row -> {
            BigDecimal pnl = rounded(state.markPrice.subtract(row.entryPrice()).multiply(row.quantity()));
            return new PositionView(row.actor(), "BTC-USDT-PERP", decimal(row.quantity()), decimal(row.entryPrice()), decimal(row.margin()),
                decimal(pnl), decimal(row.realizedPnl()), decimal(row.margin().add(pnl)), "5");
        }).toList();
        List<CommandRow> commands = together(state.commands, state.newCommands);
        List<LedgerRow> ledger = together(state.ledger, state.newLedger);
        List<CheckView> checks = checks(state);
        Metrics metrics = new Metrics(commands.stream().filter(row -> !"REJECTED".equals(row.status())).count(),
            commands.stream().filter(row -> "REJECTED".equals(row.status())).count(),
            state.deliveries.values().stream().filter(row -> STATUS_SETTLED.equals(row.status())).count(),
            state.deliveries.values().stream().mapToLong(DeliveryRow::duplicateCount).sum(),
            state.deliveries.values().stream().filter(row -> !STATUS_SETTLED.equals(row.status())).count(), ledger.size(),
            decimal(state.positions.values().stream().map(PositionRow::quantity).reduce(ZERO, BigDecimal::add)),
            !state.frozen && checks.stream().allMatch(row -> "PASS".equals(row.status())));
        return new Snapshot(1, "SIMULATED", state.id, state.revision, state.updatedAt, state.session.expiresAt(), state.state,
            state.deliveryPaused, state.loseResponseArmed, state.frozen, decimal(state.referencePrice), state.referenceAt, decimal(state.markPrice),
            balances, orders, trades, deliveries, positions,
            commands.stream().map(row -> new CommandView(row.commandId(), row.type(), row.status(), row.reason(), row.createdAt())).toList(),
            together(state.events, state.newEvents).stream().map(row -> new EventView(row.eventId(), row.sequence(), row.type(), row.detail(), row.createdAt())).toList(),
            ledger.stream().map(row -> new LedgerView(row.entryId(), row.deliveryId(), row.actor(), row.asset(), decimal(row.delta()),
                decimal(row.balanceAfter()), row.reason(), row.createdAt())).toList(), checks, metrics);
    }

    /** 租约锁和准确所有权必须维持到最外层金融事务真实提交。 */
    private void requireFenceThroughCommit(FenceToken fence) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("sandbox delivery requires a real financial transaction");
        }
        leases.requireValidFenceForUpdate(fence);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                leases.requireValidFenceForUpdate(fence);
            }
        });
    }

    /** 固定期初夹具不代表充值、真实资金池或真实做市商。 */
    private static BigDecimal fixture(String actor, String asset) {
        if (ACTOR_TREASURY.equals(actor)) {
            return new BigDecimal(ASSET_USDT.equals(asset) ? "1000000" : "100").setScale(SCALE);
        }
        if (ACTOR_MAKER.equals(actor)) {
            return new BigDecimal(ASSET_USDT.equals(asset) ? "200000" : "10").setScale(SCALE);
        }
        return ZERO;
    }

    /** 哈希前验证能力令牌格式，原始值不写日志或数据库。 */
    private static String tokenHash(String token) {
        if (token == null || !token.matches(TOKEN_PATTERN)) {
            throw new IllegalArgumentException("sandbox token must contain exactly 64 hexadecimal characters");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    /** 规范化键顺序和已知标量，保留全部参数供幂等冲突比较。 */
    private static Map<String, String> canonicalParameters(Map<String, String> parameters) {
        if (parameters == null || parameters.size() > MAX_PARAMETERS) {
            throw new IllegalArgumentException("bounded command parameters are required");
        }
        Map<String, String> normalized = new TreeMap<>();
        parameters.forEach((key, value) -> {
            if (key == null || key.length() > MAX_PARAMETER_KEY_LENGTH || value == null || value.length() > MAX_PARAMETER_VALUE_LENGTH) {
                throw new IllegalArgumentException("command parameter is missing or too long");
            }
            String canonical = value.strip();
            if (Set.of(PARAM_AMOUNT, PARAM_PRICE, PARAM_QUANTITY).contains(key)) {
                try {
                    BigDecimal amount = new BigDecimal(canonical);
                    BigDecimal normalizedAmount = amount.stripTrailingZeros();
                    canonical = normalizedAmount.scale() >= -20 && normalizedAmount.scale() <= SCALE
                        && normalizedAmount.precision() <= 28 && amount.abs().compareTo(MAX_PRICE) <= 0
                        ? normalizedAmount.toPlainString() : canonical;
                } catch (NumberFormatException exception) {
                    canonical = value.strip();
                }
            }
            normalized.put(key, canonical);
        });
        return normalized;
    }

    /** 序列化完整请求和不可变消息；序列化失败必须终止事务。 */
    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("cannot encode simulated exchange fact", exception);
        }
    }

    /** 拒绝超精度输入，不让 PostgreSQL 静默舍入用户金额。 */
    private static BigDecimal number(Map<String, String> values, String key, BigDecimal maximum) {
        try {
            BigDecimal raw = new BigDecimal(required(values, key)).stripTrailingZeros();
            reject(raw.scale() < -20 || raw.scale() > SCALE || raw.precision() > 28,
                "AMOUNT_PRECISION", key + " exceeds the bounded eight-decimal input format");
            BigDecimal value = raw.setScale(SCALE, RoundingMode.UNNECESSARY);
            reject(value.signum() <= 0 || value.compareTo(maximum) > 0, "AMOUNT_BOUNDS", key + " must be positive and within the simulated limit");
            return value;
        } catch (NumberFormatException | ArithmeticException exception) {
            throw new RejectedException("AMOUNT_PRECISION: " + key + " must be a decimal with at most eight fractional digits");
        }
    }

    /** 参数键使用明确允许清单，调用方参数不能变成 SQL、账户所有权或可信交易主体。 */
    private static void keys(Map<String, String> parameters, String... allowed) {
        Set<String> keys = Set.of(allowed);
        reject(parameters.keySet().stream().anyMatch(key -> !keys.contains(key)), "UNKNOWN_PARAMETER", "unexpected command parameter");
    }

    /** 规范请求契约约束参数为长度有界的普通字符串。 */
    private static String required(Map<String, String> parameters, String key) {
        String value = parameters.get(key);
        reject(value == null || value.isBlank(), "PARAMETER_REQUIRED", key + " is required");
        return value;
    }

    /** 可选只减仓开关只接受明确真假字符串，不能做任意非空值转换。 */
    private static boolean bool(Map<String, String> parameters, String key) {
        String value = parameters.getOrDefault(key, "false");
        oneOf(value, key, "true", "false");
        return "true".equals(value);
    }

    /** UUID 仅用于当前会话内查找，不能绕过所有权授权。 */
    private static UUID identity(Map<String, String> parameters, String key) {
        try {
            return UUID.fromString(required(parameters, key));
        } catch (IllegalArgumentException exception) {
            throw new RejectedException("INVALID_IDENTITY: " + key + " must be a UUID");
        }
    }

    /** 固定命令词汇保证回执和界面行为可预测。 */
    private static String normalizeType(String type) {
        if (type == null || type.isBlank() || type.length() > MAX_COMMAND_TYPE_LENGTH) {
            throw new IllegalArgumentException("bounded command type is required");
        }
        return type.strip().toUpperCase(Locale.ROOT);
    }

    /** 交易资格来自持久化教学状态，不代表真实 KYC 核验。 */
    private static void verified(State state) {
        reject(!"VERIFIED".equals(state.state), "KYC_REQUIRED", "open the account and approve simulated KYC first");
    }

    /** 超限后的控制请求必须实际减少存量风险，不能通过无效操作无限追加历史。 */
    private static boolean boundedRecovery(State state, String type, Map<String, String> parameters) {
        if (state.frozen || state.commands.size() >= MAX_COMMANDS + MAX_RECOVERY_COMMANDS) {
            return false;
        }
        if (CMD_RESUME_DELIVERY.equals(type)) {
            return state.deliveryPaused && parameters.isEmpty();
        }
        if (!CMD_CANCEL_ORDER.equals(type) || !parameters.keySet().equals(Set.of(PARAM_ORDER_ID))) {
            return false;
        }
        try {
            OrderRow row = state.orders.get(UUID.fromString(parameters.get(PARAM_ORDER_ID)));
            return row != null && open(row);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /** 仅接受固定且有限的业务词汇。 */
    private static void oneOf(String value, String field, String... permitted) {
        reject(!Set.of(permitted).contains(value), "PARAMETER_VALUE", field + " has an unsupported value");
    }

    /** 候选账户必须已经在会话创建时完整初始化。 */
    private static AccountRow account(State state, String actor, String asset) {
        return Objects.requireNonNull(state.accounts.get(key(actor, asset)), "persisted sandbox account is missing");
    }

    /** Map 键仅存在于单次已锁定会话内，不构成权威金融缓存。 */
    private static String key(String actor, String asset) {
        return actor + ":" + asset;
    }

    /** 现货卖单预占 BTC，其余订单预算使用 USDT。 */
    private static String orderAsset(OrderRow row) {
        return MARKET_SPOT.equals(row.market()) && SIDE_SELL.equals(row.side()) ? ASSET_BTC : ASSET_USDT;
    }

    /** 可用现金不得包含已成交义务或逐仓持仓担保。 */
    private static BigDecimal available(AccountRow account) {
        return account.balance().subtract(account.reserved()).subtract(account.pending()).subtract(account.positionMargin());
    }

    /** 只有开放委托数量可以参与持久化订单簿撮合。 */
    private static boolean open(OrderRow order) {
        return "OPEN".equals(order.status()) || "PARTIALLY_FILLED".equals(order.status());
    }

    /** 所有派生金额使用相同且确定的对称舍入规则。 */
    private static BigDecimal rounded(BigDecimal value) {
        return value.setScale(SCALE, RoundingMode.HALF_EVEN);
    }

    /** 对外金额始终不需要浮点数表示。 */
    private static String decimal(BigDecimal value) {
        return rounded(value).toPlainString();
    }

    /** 按数值比较金额，不受 BigDecimal 小数位数影响。 */
    private static boolean equal(BigDecimal first, BigDecimal second) {
        return first.compareTo(second) == 0;
    }

    /** 首次发布、恢复和明确重放均保留稳定消息身份。 */
    private static String messageId(UUID delivery) {
        return "sandbox:" + delivery;
    }

    /** 交割事实永不改变，只在聚合锁内更新进度元数据。 */
    private static DeliveryRow deliveryStatus(DeliveryRow row, String status, boolean duplicate, Instant now) {
        return new DeliveryRow(row.deliveryId(), row.sessionId(), row.kind(), row.debitActor(), row.creditActor(), row.amount(),
            row.quantity(), row.price(), row.buyBudget(), row.sellBudget(), row.reduceOnly(), status, row.attempts() + 1,
            row.duplicateCount() + (duplicate ? 1 : 0), row.createdAt(),
            STATUS_SETTLED.equals(status) ? row.settledAt() == null ? now : row.settledAt() : null);
    }

    /** 结构化检查结果保留失败证据，不引入自动修复。 */
    private static CheckView check(String code, boolean pass, String detail) {
        return new CheckView(code, pass ? "PASS" : "FAIL", detail);
    }

    /** 操作事实与订单和成交共用同一持久化聚合序号。 */
    private static void event(State state, String type, String detail) {
        state.newEvents.add(new EventRow(UUID.randomUUID(), state.id, ++state.sequence, type, detail, state.now));
    }

    /** 版本变化表示已提交聚合迁移，不表示界面推测动作。 */
    private static void touch(State state) {
        state.revision++;
        state.updatedAt = state.now;
    }

    /** 只有事务局部候选聚合才会合并历史记录和待追加记录。 */
    private static <T> List<T> together(List<T> historical, List<T> appended) {
        List<T> values = new ArrayList<>(historical.size() + appended.size());
        values.addAll(historical);
        values.addAll(appended);
        return values;
    }

    /** 唯一金融写入未命中属于意外错误，必须回滚，不能报告业务成功。 */
    private static void changed(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("simulated exchange write did not affect one authoritative row");
        }
    }

    /** 预期领域拒绝只允许在明确命令保存点范围内捕获。 */
    private static void reject(boolean rejected, String code, String detail) {
        if (rejected) {
            throw new RejectedException(code + ": " + detail);
        }
    }

    /** 预期业务拒绝与 SQL、租约及程序错误明确区分。 */
    private static final class RejectedException extends RuntimeException {
        private RejectedException(String message) {
            super(message);
        }
    }

    /** 事务局部有界候选聚合，提交后丢弃，绝不跨请求缓存。 */
    private static final class State {
        private final SessionRow session;
        private final UUID id;
        private final Instant now;
        private String state;
        private boolean deliveryPaused;
        private boolean frozen;
        private boolean loseResponseArmed;
        private BigDecimal referencePrice;
        private Instant referenceAt;
        private BigDecimal markPrice;
        private long revision;
        private long sequence;
        private Instant updatedAt;
        private final Map<String, AccountRow> accounts = new LinkedHashMap<>();
        private final Map<UUID, OrderRow> orders = new LinkedHashMap<>();
        private final Map<UUID, DeliveryRow> deliveries = new LinkedHashMap<>();
        private final Map<String, PositionRow> positions = new LinkedHashMap<>();
        private final Set<UUID> accountIds = new java.util.HashSet<>();
        private final Set<UUID> orderIds = new java.util.HashSet<>();
        private final Set<UUID> deliveryIds = new java.util.HashSet<>();
        private final Set<String> positionActors = new java.util.HashSet<>();
        private final List<TradeRow> trades = new ArrayList<>();
        private final List<CommandRow> commands = new ArrayList<>();
        private final List<EventRow> events = new ArrayList<>();
        private final List<LedgerRow> ledger = new ArrayList<>();
        private final List<TradeRow> newTrades = new ArrayList<>();
        private final List<CommandRow> newCommands = new ArrayList<>();
        private final List<EventRow> newEvents = new ArrayList<>();
        private final List<LedgerRow> newLedger = new ArrayList<>();
        private final List<UUID> publish = new ArrayList<>();

        private State(SessionRow row, Instant now) {
            this.session = row;
            this.id = row.sessionId();
            this.now = now;
            this.state = row.state();
            this.deliveryPaused = row.deliveryPaused();
            this.frozen = row.frozen();
            this.loseResponseArmed = row.loseResponseArmed();
            this.referencePrice = row.referencePrice();
            this.referenceAt = row.referenceAt();
            this.markPrice = row.markPrice();
            this.revision = row.revision();
            this.sequence = row.sequence();
            this.updatedAt = row.updatedAt();
        }

        private SessionRow sessionRow() {
            return new SessionRow(id, session.tokenHash(), state, deliveryPaused, frozen, loseResponseArmed,
                referencePrice, referenceAt, markPrice, revision, sequence, session.createdAt(), updatedAt, session.expiresAt());
        }

        /** 冻结可能先于拒绝保存点提交到当前事务，避免重复追加同一差异事件。 */
        private void acceptPersisted() {
            events.addAll(newEvents);
            newEvents.clear();
        }
    }

    /** 唯一命令身份、固定词汇和完整字符串参数。 */
    public record CommandRequest(UUID commandId, String type, Map<String, String> parameters) { }
    /** 模拟交易所完整权威版本快照。 */
    public record Snapshot(int schemaVersion, String fundsMode, UUID sessionId, long revision, Instant updatedAt, Instant expiresAt,
                           String state, boolean deliveryPaused, boolean loseResponseArmed, boolean frozen, String referencePrice,
                           Instant referencePriceAt, String markPrice, List<BalanceView> balances, List<OrderView> orders,
                           List<TradeView> trades, List<DeliveryView> deliveries, List<PositionView> positions,
                           List<CommandView> commands, List<EventView> events, List<LedgerView> ledger, List<CheckView> checks, Metrics metrics) { }
    /** 总现金、派生可用现金和明确受限分桶。 */
    public record BalanceView(UUID accountId, String actor, String asset, String balance, String available, String reserved,
                              String pending, String positionMargin, String openingBalance) { }
    /** 持久化撮合订单，撮合成交与资金交割分别展示。 */
    public record OrderView(UUID orderId, UUID commandId, String actor, String market, String side, String price, String quantity,
                            String filled, String remaining, String reserved, String status, boolean reduceOnly, long sequence) { }
    /** 实际价格时间优先成交及其异步金融事实。 */
    public record TradeView(UUID tradeId, String market, UUID buyOrderId, UUID sellOrderId, String price, String quantity,
                            String notional, long sequence, UUID deliveryId) { }
    /** HELD 表示持久化待恢复，SETTLED 才是完成终态。 */
    public record DeliveryView(UUID deliveryId, String kind, String status, String amount, String quantity, String price,
                               int attempts, int duplicateCount, Instant createdAt, Instant settledAt) { }
    /** USDT 线性逐仓教学持仓，固定五倍杠杆且明确零手续费。 */
    public record PositionView(String actor, String symbol, String quantity, String entryPrice, String margin, String unrealizedPnl,
                               String realizedPnl, String equity, String leverage) { }
    /** 不可变的已受理、已应用或已拒绝命令回执。 */
    public record CommandView(UUID commandId, String type, String status, String reason, Instant createdAt) { }
    /** 操作事件提供证据，不能替代金融账本。 */
    public record EventView(UUID eventId, long sequence, String type, String detail, Instant createdAt) { }
    /** 不可变有符号分录；零增量期初审计条目单独展示有限夹具。 */
    public record LedgerView(UUID entryId, UUID deliveryId, String actor, String asset, String delta, String balanceAfter,
                             String reason, Instant createdAt) { }
    /** 独立金融重算检查结果。 */
    public record CheckView(String code, String status, String detail) { }
    /** 按实际已提交记录统计数量，不预填吞吐宣传数字。 */
    public record Metrics(long acceptedCommands, long rejectedCommands, long settledDeliveries, long duplicateDeliveries,
                          long pendingDeliveries, long ledgerEntries, String netContracts, boolean reconciled) { }
}
