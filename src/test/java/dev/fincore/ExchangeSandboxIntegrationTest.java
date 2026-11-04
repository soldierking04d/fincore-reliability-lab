package dev.fincore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.application.BusinessConflictException;
import dev.fincore.application.ExchangeSandboxService;
import dev.fincore.application.ExchangeSandboxService.CommandRequest;
import dev.fincore.application.FenceRejectedException;
import dev.fincore.application.ShardLeaseService;
import dev.fincore.domain.FenceToken;
import dev.fincore.domain.SandboxDeliveryCommand;
import dev.fincore.domain.ShardRouter;
import dev.fincore.infrastructure.persistence.mapper.ExchangeSandboxMapper;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import dev.fincore.infrastructure.persistence.mapper.ShardLeaseMapper;
import dev.fincore.support.TestExecutors;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 真实 PostgreSQL 交互沙箱验收：只验证持久化金融事实，不把浏览器计算或固定场景作为证据。
 *
 * <p>每次调用使用独立事务，实际 Worker 测试保留真实数据库 Lease 与提交前 Fencing；Kafka 接入
 * 另由端到端套件验证。本套件在无隔离 PostgreSQL 时明确跳过，CI 要求数据库时必须失败。</p>
 *
 * @author FinCore Reliability Lab
 * @since 2026-11-04
 */
class ExchangeSandboxIntegrationTest extends AbstractLocalPostgresTestSupport {
    /** 合成会话能力；不能用于部署或测试以外的数据。 */
    private static final String TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    /** 另一份格式正确、但不具有该会话权限的能力。 */
    private static final String WRONG_TOKEN = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
    /** 与默认 Worker 分片数量一致的隔离测试路由。 */
    private static final int SHARDS = 8;
    /** 本套件在真实租约表中唯一使用的合成 Worker。 */
    private static final String WORKER = "exchange-sandbox-integration";
    /** 快照中命令回执列表的固定字段名。 */
    private static final String JSON_COMMANDS = "commands";
    /** 不可变账本列表的固定字段名。 */
    private static final String JSON_LEDGER = "ledger";
    /** 实际撮合成交列表的固定字段名。 */
    private static final String JSON_TRADES = "trades";
    /** 账户余额列表的固定字段名。 */
    private static final String JSON_BALANCES = "balances";
    /** 可用资金的固定字段名。 */
    private static final String JSON_AVAILABLE = "available";
    /** 交割在途资金的固定字段名。 */
    private static final String JSON_PENDING = "pending";
    /** 持仓保证金的固定字段名。 */
    private static final String JSON_POSITION_MARGIN = "positionMargin";
    /** 未成交预占资金的固定字段名。 */
    private static final String JSON_RESERVED = "reserved";
    /** 已交割仓位列表的固定字段名。 */
    private static final String JSON_POSITIONS = "positions";
    /** 线性永续合约市场标识。 */
    private static final String MARKET_PERP = "PERP";
    /** 短输入不得膨胀成巨量小数的负指数样本。 */
    private static final String EXTREME_NEGATIVE_EXPONENT = "1e-100000000";
    /** 短输入不得膨胀成巨量整数的正指数样本。 */
    private static final String EXTREME_POSITIVE_EXPONENT = "1e100000000";
    /** 按每笔充值上限耗尽有限资金库需要的实际充值次数。 */
    private static final int TREASURY_DEPOSIT_COUNT = 10;
    /** 在最后两笔普通命令前准备的无金融效果容量回执总量。 */
    private static final int CAPACITY_FIXTURE_RECEIPTS = 198;
    /** 不同交割次序下验证保证金舍入预算所需的分批平仓数量。 */
    private static final int ROUNDING_CLOSE_PARTS = 3;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private ExchangeSandboxService sandbox;
    private ShardLeaseService leases;

    /** 生产 Mapper、生产服务与真实 PostgreSQL 事务共同参与验收。 */
    @BeforeEach
    void service() {
        leases = new ShardLeaseService(sessions.getMapper(ShardLeaseMapper.class));
        sandbox = service(sessions.getMapper(OutboxMapper.class));
    }

    /** 用户起始为零，有限资金来源与能力校验都必须实际持久化。 */
    @Test
    void creationIsIdempotentButCapabilityCannotBeReplacedOrLeaked() {
        UUID session = UUID.randomUUID();
        JsonNode original = tree(transactions.execute(status -> sandbox.create(session, TOKEN)));
        JsonNode replay = tree(transactions.execute(status -> sandbox.create(session, TOKEN)));
        assertEquals(original.path("revision"), replay.path("revision"));
        assertEquals("SIMULATED", original.path("fundsMode").asText());
        money("0", balance(original, "USER", "USDT").path("balance"));
        money("0", balance(original, "USER", "BTC").path("openingBalance"));
        money("1000000", balance(original, "TREASURY", "USDT").path("balance"));
        money("200000", balance(original, "MAKER", "USDT").path("balance"));
        assertFalse(original.toString().contains(TOKEN));
        assertFalse(original.toString().contains("tokenHash"));
        assertThrows(SecurityException.class, () -> sandbox.snapshot(session, WRONG_TOKEN));
        assertThrows(SecurityException.class,
            () -> transactions.execute(status -> sandbox.create(session, WRONG_TOKEN)));
        assertThrows(IllegalArgumentException.class,
            () -> transactions.execute(status -> sandbox.create(UUID.randomUUID(), "short")));
        assertEquals(original.path(JSON_BALANCES), snapshot(session).path(JSON_BALANCES));
    }

    /** 不存在、过期和错误能力都不应泄漏该会话是否包含金融事实。 */
    @Test
    void absentAndExpiredSessionsUseTheSameCapabilityFailure() {
        assertThrows(SecurityException.class, () -> sandbox.snapshot(UUID.randomUUID(), TOKEN));
        UUID session = account();
        jdbc.update("UPDATE lab_exchange_session SET expires_at=clock_timestamp()-interval '1 second' WHERE session_id=?",
            session);
        assertThrows(SecurityException.class, () -> sandbox.snapshot(session, TOKEN));
        assertThrows(SecurityException.class,
            () -> command(session, "DEPOSIT", Map.of("amount", "100")));
    }

    /** 充值先形成持久化在途，Worker 与相同消息重放只能产生一份金融效果。 */
    @Test
    void depositRequiresWorkerAndDuplicateSettlementDoesNotMintMoney() {
        UUID session = account();
        UUID command = UUID.randomUUID();
        JsonNode accepted = command(session, command, "DEPOSIT", Map.of("amount", "1000"));
        receipt(accepted, command, "ACCEPTED");
        money("0", balance(accepted, "USER", "USDT").path("balance"));
        JsonNode pending = last(accepted.path("deliveries"));
        assertEquals("PENDING", pending.path("status").asText());
        UUID delivery = UUID.fromString(pending.path("deliveryId").asText());
        settle(session, delivery);
        JsonNode committed = snapshot(session);
        assertBalancedAndReconstructable(committed);
        money("1000", balance(committed, "USER", "USDT").path("balance"));
        money("999000", balance(committed, "TREASURY", "USDT").path("balance"));
        assertEquals("SETTLED", find(committed.path("deliveries"), "deliveryId", delivery.toString())
            .path("status").asText());
        JsonNode journal = committed.path(JSON_LEDGER).deepCopy();
        settle(session, delivery);
        JsonNode duplicate = snapshot(session);
        assertEquals(committed.path(JSON_BALANCES), duplicate.path(JSON_BALANCES));
        assertEquals(journal, duplicate.path(JSON_LEDGER));
        command(session, command, "DEPOSIT", Map.of("amount", "1000"));
        assertEquals(1, matching(snapshot(session).path(JSON_COMMANDS), "commandId", command.toString()).size());
    }

    /** 部分成交按实际价进入在途，撤单只释放未成交余量，已成交资金不能被撤回。 */
    @Test
    void partialSpotFillAndCancellationKeepMatchedFundsPendingUntilDelivery() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order("SPOT", "SELL", "100", "2", false));
        UUID client = UUID.randomUUID();
        JsonNode matched = command(session, client, "SPOT_ORDER", order(null, "BUY", "110", "3", false));
        JsonNode userOrder = find(matched.path("orders"), "actor", "USER");
        assertEquals("PARTIALLY_FILLED", userOrder.path("status").asText());
        money("2", userOrder.path("filled"));
        money("1", userOrder.path("remaining"));
        JsonNode wallet = balance(matched, "USER", "USDT");
        money("1000", wallet.path("balance"));
        money("110", wallet.path(JSON_RESERVED));
        money("200", wallet.path(JSON_PENDING));
        money("690", wallet.path(JSON_AVAILABLE));
        UUID delivery = UUID.fromString(last(matched.path("deliveries")).path("deliveryId").asText());
        JsonNode canceled = command(session, "CANCEL_ORDER", Map.of("orderId", userOrder.path("orderId").asText()));
        money("0", balance(canceled, "USER", "USDT").path(JSON_RESERVED));
        money("200", balance(canceled, "USER", "USDT").path(JSON_PENDING));
        money("800", balance(canceled, "USER", "USDT").path(JSON_AVAILABLE));
        settle(session, delivery);
        JsonNode settled = snapshot(session);
        assertBalancedAndReconstructable(settled);
        money("800", balance(settled, "USER", "USDT").path("balance"));
        money("2", balance(settled, "USER", "BTC").path("balance"));
        money("8", balance(settled, "MAKER", "BTC").path("balance"));
        money("200200", balance(settled, "MAKER", "USDT").path("balance"));
        money("0", balance(settled, "USER", "USDT").path(JSON_PENDING));
        assertEquals(1, settled.path(JSON_TRADES).size());
        assertEquals("CANCELED", find(settled.path("orders"), "orderId", userOrder.path("orderId").asText())
            .path("status").asText());
    }

    /** 同价 Maker 保留持久化先后顺序，撮合数量可以跨两个实际挂单。 */
    @Test
    void spotMatchingUsesPriceThenPersistentFifoSequence() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        JsonNode first = command(session, "SEED_LIQUIDITY", order("SPOT", "SELL", "100", "1", false));
        String firstId = last(first.path("orders")).path("orderId").asText();
        JsonNode second = command(session, "SEED_LIQUIDITY", order("SPOT", "SELL", "100", "1", false));
        String secondId = last(second.path("orders")).path("orderId").asText();
        JsonNode filled = command(session, "SPOT_ORDER", order(null, "BUY", "100", "1.5", false));
        money("1", find(filled.path("orders"), "orderId", firstId).path("filled"));
        money("0.5", find(filled.path("orders"), "orderId", secondId).path("filled"));
        assertEquals(2, filled.path(JSON_TRADES).size());
    }

    /** 暂停只作用于一个会话，持久化 HELD 事实在恢复后通过原始消息继续处理。 */
    @Test
    void heldDeliveryRetainsFinancialFactsAndResumePublishesOriginalIdentity() {
        UUID session = account();
        command(session, "PAUSE_DELIVERY", Map.of());
        JsonNode pending = command(session, "DEPOSIT", Map.of("amount", "250"));
        UUID delivery = UUID.fromString(last(pending.path("deliveries")).path("deliveryId").asText());
        JsonNode before = pending.path(JSON_BALANCES).deepCopy();
        settle(session, delivery);
        JsonNode held = snapshot(session);
        assertEquals(before, held.path(JSON_BALANCES));
        assertEquals("HELD", find(held.path("deliveries"), "deliveryId", delivery.toString()).path("status").asText());
        assertFalse(held.path(JSON_LEDGER).toString().contains(delivery.toString()));
        int beforeResume = outboxDeliveries(session, delivery);
        JsonNode resumed = command(session, "RESUME_DELIVERY", Map.of());
        assertFalse(resumed.path("deliveryPaused").asBoolean());
        assertEquals(beforeResume + 1, outboxDeliveries(session, delivery));
        settle(session, delivery);
        money("250", balance(snapshot(session), "USER", "USDT").path("balance"));
        command(session, "REPLAY_DELIVERY", Map.of("deliveryId", delivery.toString()));
        JsonNode financial = snapshot(session);
        settle(session, delivery);
        assertEquals(financial.path(JSON_BALANCES), snapshot(session).path(JSON_BALANCES));
        assertEquals(financial.path(JSON_LEDGER), snapshot(session).path(JSON_LEDGER));
    }

    /** 模拟丢失 HTTP 回执必须晚于命令提交，同一编号恢复查询不能再创建一笔充值。 */
    @Test
    void lostResponseIsConsumedOnceAfterDurableCommandAcceptance() {
        UUID session = account();
        command(session, "LOSE_RESPONSE", Map.of());
        UUID deposit = UUID.randomUUID();
        JsonNode accepted = command(session, deposit, "DEPOSIT", Map.of("amount", "25"));
        receipt(accepted, deposit, "ACCEPTED");
        assertEquals(Boolean.TRUE, transactions.execute(status ->
            sandbox.consumeLostResponse(session, TOKEN, deposit)));
        JsonNode recovered = snapshot(session);
        receipt(recovered, deposit, "ACCEPTED");
        money("0", balance(recovered, "USER", "USDT").path("balance"));
        JsonNode replay = command(session, deposit, "DEPOSIT", Map.of("amount", "25"));
        assertEquals(Boolean.FALSE, transactions.execute(status ->
            sandbox.consumeLostResponse(session, TOKEN, deposit)));
        assertEquals(1, replay.path("deliveries").size());
        UUID delivery = UUID.fromString(last(replay.path("deliveries")).path("deliveryId").asText());
        settle(session, delivery);
        money("25", balance(snapshot(session), "USER", "USDT").path("balance"));
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM lab_exchange_response_loss WHERE session_id=? AND command_id=?",
            Integer.class, session, deposit));
    }

    /** 实际多空成交开仓、盯市与只减仓平仓共同守恒现金、保证金和净合约数量。 */
    @Test
    void perpetualOpeningAndReduceOnlyClosingRealizePnlAndReleaseMargin() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "100", "1", false));
        JsonNode opened = command(session, "PERP_ORDER", order(null, "BUY", "100", "1", false));
        UUID openingDelivery = UUID.fromString(last(opened.path("deliveries")).path("deliveryId").asText());
        JsonNode pending = command(session, "PERP_ORDER", order(null, "BUY", "100", "1", false));
        assertEquals("REJECTED", last(pending.path(JSON_COMMANDS)).path("status").asText());
        settle(session, openingDelivery);
        JsonNode position = find(snapshot(session).path(JSON_POSITIONS), "actor", "USER");
        money("1", position.path("quantity"));
        money("100", position.path("entryPrice"));
        money("20", position.path("margin"));
        money("0", netContracts(snapshot(session)));
        JsonNode marked = command(session, "MARK_PRICE", Map.of("price", "110"));
        money("10", find(marked.path(JSON_POSITIONS), "actor", "USER").path("unrealizedPnl"));
        money("30", find(marked.path(JSON_POSITIONS), "actor", "USER").path("equity"));
        command(session, "QUOTE", Map.of("price", "110"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "BUY", "110", "1", true));
        JsonNode closing = command(session, "PERP_ORDER", order(null, "SELL", "110", "1", true));
        UUID closingDelivery = UUID.fromString(last(closing.path("deliveries")).path("deliveryId").asText());
        settle(session, closingDelivery);
        JsonNode closed = snapshot(session);
        assertBalancedAndReconstructable(closed);
        JsonNode flat = find(closed.path(JSON_POSITIONS), "actor", "USER");
        money("0", flat.path("quantity"));
        money("0", flat.path("margin"));
        money("10", flat.path("realizedPnl"));
        money("1010", balance(closed, "USER", "USDT").path("balance"));
        money("199990", balance(closed, "MAKER", "USDT").path("balance"));
        money("0", balance(closed, "USER", "USDT").path(JSON_POSITION_MARGIN));
        money("0", netContracts(closed));
    }

    /** 只减仓的部分成交在撤掉剩余委托后仍需交割，保证金只按实际平仓数量释放。 */
    @Test
    void partialReduceOnlyFillAndCancellationReleaseOnlyExecutedPositionMargin() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "100", "2", false));
        JsonNode opened = command(session, "PERP_ORDER", order(null, "BUY", "100", "2", false));
        settle(session, UUID.fromString(last(opened.path("deliveries")).path("deliveryId").asText()));
        command(session, "QUOTE", Map.of("price", "110"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "BUY", "110", "1", true));
        JsonNode partial = command(session, "PERP_ORDER", order(null, "SELL", "110", "2", true));
        JsonNode userClose = last(partial.path("orders"));
        assertEquals("PARTIALLY_FILLED", userClose.path("status").asText());
        money("1", userClose.path("filled"));
        money("1", userClose.path("remaining"));
        money("2", find(partial.path(JSON_POSITIONS), "actor", "USER").path("quantity"));
        money("40", balance(partial, "USER", "USDT").path(JSON_POSITION_MARGIN));
        UUID delivery = UUID.fromString(last(partial.path("deliveries")).path("deliveryId").asText());
        command(session, "CANCEL_ORDER", Map.of("orderId", userClose.path("orderId").asText()));
        settle(session, delivery);
        JsonNode reduced = snapshot(session);
        money("1", find(reduced.path(JSON_POSITIONS), "actor", "USER").path("quantity"));
        money("20", find(reduced.path(JSON_POSITIONS), "actor", "USER").path("margin"));
        money("10", find(reduced.path(JSON_POSITIONS), "actor", "USER").path("realizedPnl"));
        money("1010", balance(reduced, "USER", "USDT").path("balance"));
        money("20", balance(reduced, "USER", "USDT").path(JSON_POSITION_MARGIN));
        UUID excess = UUID.randomUUID();
        receipt(command(session, excess, "PERP_ORDER", order(null, "SELL", "110", "2", true)), excess, "REJECTED");
        assertBalancedAndReconstructable(snapshot(session));
    }

    /** 持仓期间即使浮盈且钱包充足也不能提现；只减仓真正完成后才恢复提现能力。 */
    @Test
    void openPerpetualPositionBlocksWithdrawalUntilItsActualCloseSettles() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "100", "1", false));
        JsonNode opened = command(session, "PERP_ORDER", order(null, "BUY", "100", "1", false));
        money("0", find(opened.path(JSON_POSITIONS), "actor", "USER").path("quantity"));
        UUID pendingWithdrawal = UUID.randomUUID();
        JsonNode pendingRejected = command(session, pendingWithdrawal, "WITHDRAW", Map.of("amount", "1"));
        receipt(pendingRejected, pendingWithdrawal, "REJECTED");
        assertTrue(find(pendingRejected.path(JSON_COMMANDS), "commandId", pendingWithdrawal.toString()).path("reason").asText()
            .contains("OPEN_POSITION_WITHDRAW_BLOCKED"));
        assertEquals(opened.path(JSON_BALANCES), pendingRejected.path(JSON_BALANCES));
        assertEquals(opened.path("deliveries"), pendingRejected.path("deliveries"));
        settle(session, UUID.fromString(last(opened.path("deliveries")).path("deliveryId").asText()));
        JsonNode marked = command(session, "MARK_PRICE", Map.of("price", "110"));
        money("10", find(marked.path(JSON_POSITIONS), "actor", "USER").path("unrealizedPnl"));
        money("30", find(marked.path(JSON_POSITIONS), "actor", "USER").path("equity"));
        UUID withdrawal = UUID.randomUUID();
        JsonNode rejected = command(session, withdrawal, "WITHDRAW", Map.of("amount", "1"));
        receipt(rejected, withdrawal, "REJECTED");
        assertTrue(find(rejected.path(JSON_COMMANDS), "commandId", withdrawal.toString()).path("reason").asText()
            .contains("OPEN_POSITION_WITHDRAW_BLOCKED"));
        assertEquals(marked.path(JSON_BALANCES), rejected.path(JSON_BALANCES));
        money("1", find(rejected.path(JSON_POSITIONS), "actor", "USER").path("quantity"));
        command(session, "QUOTE", Map.of("price", "110"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "BUY", "110", "1", true));
        JsonNode closing = command(session, "PERP_ORDER", order(null, "SELL", "110", "1", true));
        settle(session, UUID.fromString(last(closing.path("deliveries")).path("deliveryId").asText()));
        UUID afterClose = UUID.randomUUID();
        JsonNode accepted = command(session, afterClose, "WITHDRAW", Map.of("amount", "1"));
        receipt(accepted, afterClose, "ACCEPTED");
        settle(session, UUID.fromString(last(accepted.path("deliveries")).path("deliveryId").asText()));
        JsonNode settled = snapshot(session);
        money("1009", balance(settled, "USER", "USDT").path("balance"));
        money("1", balance(settled, "SINK", "USDT").path("balance"));
        assertBalancedAndReconstructable(settled);
    }

    /** 逐仓权益耗尽会阻止双方增加风险，但充值和实际只减仓退出仍可继续。 */
    @Test
    void exhaustedIsolatedPositionEquityBlocksNewRiskForUserAndMaker() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "100", "1", false));
        JsonNode opened = command(session, "PERP_ORDER", order(null, "BUY", "100", "1", false));
        settle(session, UUID.fromString(last(opened.path("deliveries")).path("deliveryId").asText()));
        command(session, "MARK_PRICE", Map.of("price", "80"));
        command(session, "QUOTE", Map.of("price", "80"));
        JsonNode before = snapshot(session);
        UUID increase = UUID.randomUUID();
        JsonNode rejected = command(session, increase, "PERP_ORDER", order(null, "BUY", "80", "1", false));
        receipt(rejected, increase, "REJECTED");
        assertTrue(find(rejected.path(JSON_COMMANDS), "commandId", increase.toString()).path("reason").asText()
            .contains("POSITION_EQUITY_EXHAUSTED"));
        assertEquals(before.path(JSON_BALANCES), rejected.path(JSON_BALANCES));
        assertEquals(before.path("orders"), rejected.path("orders"));
        UUID deposit = UUID.randomUUID();
        JsonNode toppedUp = command(session, deposit, "DEPOSIT", Map.of("amount", "10"));
        receipt(toppedUp, deposit, "ACCEPTED");
        settle(session, UUID.fromString(last(toppedUp.path("deliveries")).path("deliveryId").asText()));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "BUY", "80", "1", true));
        UUID reduce = UUID.randomUUID();
        JsonNode reduced = command(session, reduce, "PERP_ORDER", order(null, "SELL", "80", "1", true));
        receipt(reduced, reduce, "ACCEPTED");
        settle(session, UUID.fromString(last(reduced.path("deliveries")).path("deliveryId").asText()));
        money("0", find(snapshot(session).path(JSON_POSITIONS), "actor", "USER").path("quantity"));
        assertBalancedAndReconstructable(snapshot(session));

        UUID makerSession = funded("1000");
        command(makerSession, "QUOTE", Map.of("price", "100"));
        command(makerSession, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "100", "1", false));
        JsonNode makerOpen = command(makerSession, "PERP_ORDER", order(null, "BUY", "100", "1", false));
        settle(makerSession, UUID.fromString(last(makerOpen.path("deliveries")).path("deliveryId").asText()));
        command(makerSession, "MARK_PRICE", Map.of("price", "120"));
        command(makerSession, "QUOTE", Map.of("price", "120"));
        JsonNode makerBefore = snapshot(makerSession);
        UUID makerIncrease = UUID.randomUUID();
        JsonNode makerRejected = command(makerSession, makerIncrease, "SEED_LIQUIDITY",
            order(MARKET_PERP, "SELL", "120", "1", false));
        receipt(makerRejected, makerIncrease, "REJECTED");
        assertTrue(find(makerRejected.path(JSON_COMMANDS), "commandId", makerIncrease.toString()).path("reason").asText()
            .contains("POSITION_EQUITY_EXHAUSTED"));
        assertEquals(makerBefore.path(JSON_BALANCES), makerRejected.path(JSON_BALANCES));
        assertEquals(makerBefore.path("orders"), makerRejected.path("orders"));
    }

    /** 分批释放保证金必须保守预留舍入差额，不能把已接受交割变成无法恢复的资金不足。 */
    @Test
    void partialCloseRoundingReservesDustAndSettlesInReverseExecutionOrder() {
        UUID session = funded("72.00000003");
        command(session, "QUOTE", Map.of("price", "100.00000003"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "100.00000003", "3", false));
        JsonNode opened = command(session, "PERP_ORDER", order(null, "BUY", "100.00000003", "3", false));
        UUID openingDelivery = UUID.fromString(last(opened.path("deliveries")).path("deliveryId").asText());
        settle(session, openingDelivery);
        JsonNode positioned = snapshot(session);
        money("60.00000002", balance(positioned, "USER", "USDT").path(JSON_POSITION_MARGIN));
        money("12.00000001", balance(positioned, "USER", "USDT").path(JSON_AVAILABLE));
        JsonNode spot = command(session, "SPOT_ORDER", order(null, "BUY", "100.00000008", "0.12", false));
        String spotOrderId = find(spot.path("orders"), "market", "SPOT").path("orderId").asText();
        money("12.00000001", balance(spot, "USER", "USDT").path(JSON_RESERVED));
        money("0", balance(spot, "USER", "USDT").path(JSON_AVAILABLE));
        command(session, "QUOTE", Map.of("price", "80.00000002"));
        command(session, "MARK_PRICE", Map.of("price", "80.00000002"));
        for (int index = 0; index < ROUNDING_CLOSE_PARTS; index++) {
            command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "BUY", "80.00000002", "1", true));
        }
        JsonNode before = snapshot(session);
        UUID underfunded = UUID.randomUUID();
        JsonNode rejected = command(session, underfunded, "PERP_ORDER",
            order(null, "SELL", "80.00000002", "3", true));
        receipt(rejected, underfunded, "REJECTED");
        assertTrue(find(rejected.path(JSON_COMMANDS), "commandId", underfunded.toString()).path("reason").asText()
            .contains("INSUFFICIENT_AVAILABLE"));
        assertEquals(before.path(JSON_BALANCES), rejected.path(JSON_BALANCES));
        assertEquals(before.path("orders"), rejected.path("orders"));
        assertEquals(before.path(JSON_TRADES), rejected.path(JSON_TRADES));
        assertEquals(before.path("deliveries"), rejected.path("deliveries"));
        command(session, "CANCEL_ORDER", Map.of("orderId", spotOrderId));
        UUID fundedClose = UUID.randomUUID();
        JsonNode accepted = command(session, fundedClose, "PERP_ORDER",
            order(null, "SELL", "80.00000002", "3", true));
        receipt(accepted, fundedClose, "ACCEPTED");
        money("0.00000003", balance(accepted, "USER", "USDT").path(JSON_PENDING));
        List<UUID> closingDeliveries = new ArrayList<>();
        for (JsonNode trade : accepted.path(JSON_TRADES)) {
            UUID delivery = UUID.fromString(trade.path("deliveryId").asText());
            if (!openingDelivery.equals(delivery)) {
                closingDeliveries.add(delivery);
            }
        }
        assertEquals(ROUNDING_CLOSE_PARTS, closingDeliveries.size());
        for (int index = closingDeliveries.size() - 1; index >= 0; index--) {
            settle(session, closingDeliveries.get(index));
        }
        JsonNode closed = snapshot(session);
        money("12", balance(closed, "USER", "USDT").path("balance"));
        money("0", balance(closed, "USER", "USDT").path(JSON_PENDING));
        money("0", balance(closed, "USER", "USDT").path(JSON_POSITION_MARGIN));
        money("0", find(closed.path(JSON_POSITIONS), "actor", "USER").path("quantity"));
        assertTrue(closed.path("metrics").path("reconciled").asBoolean());
        assertBalancedAndReconstructable(closed);
    }

    /** 请求时的提现在途不能重复消费；原拒绝命令不能因后来充值而被改写为成功。 */
    @Test
    void withdrawalCannotSpendPendingMoneyOrRewriteAnEarlierRejection() {
        UUID session = funded("100");
        JsonNode withdrawal = command(session, "WITHDRAW", Map.of("amount", "80"));
        UUID delivery = UUID.fromString(last(withdrawal.path("deliveries")).path("deliveryId").asText());
        money("20", balance(withdrawal, "USER", "USDT").path(JSON_AVAILABLE));
        UUID rejectedId = UUID.randomUUID();
        JsonNode rejected = command(session, rejectedId, "WITHDRAW", Map.of("amount", "30"));
        receipt(rejected, rejectedId, "REJECTED");
        JsonNode deposit = command(session, "DEPOSIT", Map.of("amount", "50"));
        settle(session, UUID.fromString(last(deposit.path("deliveries")).path("deliveryId").asText()));
        JsonNode replay = command(session, rejectedId, "WITHDRAW", Map.of("amount", "30"));
        receipt(replay, rejectedId, "REJECTED");
        settle(session, delivery);
        JsonNode settled = snapshot(session);
        assertBalancedAndReconstructable(settled);
        money("70", balance(settled, "USER", "USDT").path("balance"));
        money("80", balance(settled, "SINK", "USDT").path("balance"));
        assertThrows(RuntimeException.class,
            () -> command(session, rejectedId, "WITHDRAW", Map.of("amount", "31")));
        assertEquals(settled.path(JSON_BALANCES), snapshot(session).path(JSON_BALANCES));
    }

    /** 聚合锁把并发提交串行化，同一会话资金不能被两个订单同时花掉。 */
    @Test
    void concurrentOrdersShareOneAuthoritativeAvailableBudget() throws Exception {
        UUID session = funded("100");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order("SPOT", "SELL", "100", "2", false));
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = TestExecutors.fixedThreadPool(2, "sandbox-budget-test-")) {
            Future<JsonNode> first;
            Future<JsonNode> second;
            try {
                first = executor.submit(() -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return command(session, "SPOT_ORDER", order(null, "BUY", "100", "0.8", false));
                });
                second = executor.submit(() -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return command(session, "SPOT_ORDER", order(null, "BUY", "100", "0.8", false));
                });
            } finally {
                start.countDown();
            }
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        }
        JsonNode after = snapshot(session);
        assertEquals(1, matching(after.path("orders"), "actor", "USER").size());
        money("80", balance(after, "USER", "USDT").path(JSON_PENDING));
        money("20", balance(after, "USER", "USDT").path(JSON_AVAILABLE));
        assertEquals(1, matching(after.path(JSON_COMMANDS), "status", "REJECTED").size());
    }

    /** 失效所有者与错误分片均必须在入账前失败，合法围栏重试仍能完成一次。 */
    @Test
    void staleFenceAndLateOutboxFailureRollBackFinancialEffects() {
        UUID session = account();
        JsonNode deposited = command(session, "DEPOSIT", Map.of("amount", "100"));
        UUID delivery = UUID.fromString(last(deposited.path("deliveries")).path("deliveryId").asText());
        SandboxDeliveryCommand command = delivery(session, delivery);
        FenceToken fence = fence(session);
        JsonNode before = snapshot(session);
        assertThrows(FenceRejectedException.class, () -> transactions.executeWithoutResult(status ->
            sandbox.settle(command, new FenceToken(fence.shardId(), "old-worker", fence.epoch()))));
        assertEquals(before.path(JSON_BALANCES), snapshot(session).path(JSON_BALANCES));
        OutboxMapper broken = spy(sessions.getMapper(OutboxMapper.class));
        doThrow(new IllegalStateException("injected final outbox failure"))
            .when(broken).insert(any(), anyString(), anyString(), anyString());
        ExchangeSandboxService failing = service(broken);
        assertThrows(IllegalStateException.class,
            () -> transactions.executeWithoutResult(status -> failing.settle(command, fence)));
        JsonNode rolledBack = snapshot(session);
        assertEquals(before.path(JSON_BALANCES), rolledBack.path(JSON_BALANCES));
        assertEquals(before.path(JSON_LEDGER), rolledBack.path(JSON_LEDGER));
        assertEquals("PENDING", find(rolledBack.path("deliveries"), "deliveryId", delivery.toString())
            .path("status").asText());
        settle(session, delivery);
        money("100", balance(snapshot(session), "USER", "USDT").path("balance"));
    }

    /** 小数精度与行情时效拒绝都会保存回执，但不能留下订单、在途或资金变化。 */
    @Test
    void precisionAndStaleReferenceAreDurableRejectionsWithoutFinancialMutation() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        JsonNode before = snapshot(session);
        UUID precision = UUID.randomUUID();
        JsonNode badPrecision = command(session, precision, "SPOT_ORDER",
            order(null, "BUY", "100", "0.123456789", false));
        receipt(badPrecision, precision, "REJECTED");
        assertEquals(before.path(JSON_BALANCES), badPrecision.path(JSON_BALANCES));
        assertEquals(before.path("orders"), badPrecision.path("orders"));
        assertEquals(before.path("deliveries"), badPrecision.path("deliveries"));
        jdbc.update("UPDATE lab_exchange_session SET reference_at=clock_timestamp()-interval '61 seconds' WHERE session_id=?",
            session);
        UUID stale = UUID.randomUUID();
        JsonNode staleQuote = command(session, stale, "SPOT_ORDER", order(null, "BUY", "100", "1", false));
        receipt(staleQuote, stale, "REJECTED");
        assertEquals(before.path(JSON_BALANCES), staleQuote.path(JSON_BALANCES));
        assertEquals(before.path("orders"), staleQuote.path("orders"));
        assertEquals(before.path(JSON_LEDGER), staleQuote.path(JSON_LEDGER));
        command(session, "QUOTE", Map.of("price", "100"));
        receipt(command(session, stale, "SPOT_ORDER", order(null, "BUY", "100", "1", false)), stale, "REJECTED");
    }

    /** 发现差异后冻结而不修账，历史账本不能被更新或删除来隐藏差异。 */
    @Test
    void reconciliationFreezesCorruptionAndHistoryRemainsAppendOnly() {
        UUID session = funded("100");
        JsonNode original = snapshot(session);
        jdbc.update("""
            UPDATE lab_exchange_account SET balance=balance+1
            WHERE session_id=? AND actor='USER' AND asset='USDT'
            """, session);
        JsonNode frozen = snapshot(session);
        assertTrue(frozen.path("frozen").asBoolean());
        money("101", balance(frozen, "USER", "USDT").path("balance"));
        assertEquals(original.path(JSON_LEDGER), frozen.path(JSON_LEDGER));
        UUID rejected = UUID.randomUUID();
        receipt(command(session, rejected, "WITHDRAW", Map.of("amount", "1")), rejected, "REJECTED");
        assertThrows(RuntimeException.class, () -> jdbc.update(
            "UPDATE lab_exchange_ledger SET delta=delta+1 WHERE session_id=?", session));
        assertThrows(RuntimeException.class, () -> jdbc.update(
            "DELETE FROM lab_exchange_ledger WHERE session_id=?", session));
        assertEquals(original.path(JSON_LEDGER), snapshot(session).path(JSON_LEDGER));
    }

    /** 科学计数法的短字符串不能在规范化时膨胀成巨量内存或绕过输入精度边界。 */
    @Test
    void extremeDecimalExponentsAreBoundedDurableRejections() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        JsonNode before = snapshot(session);
        for (String quantity : List.of(EXTREME_NEGATIVE_EXPONENT, EXTREME_POSITIVE_EXPONENT)) {
            UUID id = UUID.randomUUID();
            JsonNode rejected = assertTimeout(Duration.ofSeconds(2), () -> command(session, id,
                "SPOT_ORDER", order(null, "BUY", "100", quantity, false)));
            receipt(rejected, id, "REJECTED");
            assertEquals(before.path(JSON_BALANCES), rejected.path(JSON_BALANCES));
            assertEquals(before.path("orders"), rejected.path("orders"));
            assertEquals(before.path(JSON_LEDGER), rejected.path(JSON_LEDGER));
        }
    }

    /** 平仓双方现金在同一事务净额清算；已用完充值库的会话仍能实现对手方支付的盈利。 */
    @Test
    void profitableShortCloseDoesNotNeedTemporaryTreasuryLiquidity() {
        UUID session = account();
        for (int index = 0; index < TREASURY_DEPOSIT_COUNT; index++) {
            JsonNode deposited = command(session, "DEPOSIT", Map.of("amount", "100000"));
            settle(session, UUID.fromString(last(deposited.path("deliveries")).path("deliveryId").asText()));
        }
        money("0", balance(snapshot(session), "TREASURY", "USDT").path("balance"));
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "BUY", "100", "1", false));
        JsonNode opened = command(session, "PERP_ORDER", order(null, "SELL", "100", "1", false));
        settle(session, UUID.fromString(last(opened.path("deliveries")).path("deliveryId").asText()));
        command(session, "QUOTE", Map.of("price", "90"));
        command(session, "MARK_PRICE", Map.of("price", "90"));
        command(session, "SEED_LIQUIDITY", order(MARKET_PERP, "SELL", "90", "1", true));
        JsonNode closing = command(session, "PERP_ORDER", order(null, "BUY", "90", "1", true));
        settle(session, UUID.fromString(last(closing.path("deliveries")).path("deliveryId").asText()));
        JsonNode closed = snapshot(session);
        assertBalancedAndReconstructable(closed);
        money("1000010", balance(closed, "USER", "USDT").path("balance"));
        money("199990", balance(closed, "MAKER", "USDT").path("balance"));
        money("0", balance(closed, "TREASURY", "USDT").path("balance"));
        money("10", find(closed.path(JSON_POSITIONS), "actor", "USER").path("realizedPnl"));
        money("0", netContracts(closed));
    }

    /** Worker 独立发现差异也必须持久化冻结，不能随异常回滚而丢失待复核证据。 */
    @Test
    void workerDetectedCorruptionDurablyHoldsDeliveryWithoutInboxSuccess() {
        UUID session = funded("100");
        JsonNode pending = command(session, "DEPOSIT", Map.of("amount", "25"));
        UUID delivery = UUID.fromString(last(pending.path("deliveries")).path("deliveryId").asText());
        jdbc.update("""
            UPDATE lab_exchange_account SET balance=balance+1
            WHERE session_id=? AND actor='USER' AND asset='USDT'
            """, session);
        settle(session, delivery);
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
            "SELECT frozen FROM lab_exchange_session WHERE session_id=?", Boolean.class, session));
        assertEquals(0, jdbc.queryForObject("""
            SELECT count(*) FROM lab_exchange_inbox WHERE session_id=? AND message_id=?
            """, Integer.class, session, "sandbox:" + delivery));
        JsonNode held = snapshot(session);
        money("101", balance(held, "USER", "USDT").path("balance"));
        assertEquals("HELD", find(held.path("deliveries"), "deliveryId", delivery.toString()).path("status").asText());
        assertEquals(pending.path(JSON_LEDGER), held.path(JSON_LEDGER));
    }

    /** 旧 Maker 的执行价也要重新通过当前价格保护，不能只检查新 Taker 的限价。 */
    @Test
    void staleMakerExecutionOutsideCurrentReferenceBandIsRejectedAtomically() {
        UUID session = funded("1000");
        command(session, "QUOTE", Map.of("price", "100"));
        command(session, "SEED_LIQUIDITY", order("SPOT", "SELL", "100", "1", false));
        JsonNode bought = command(session, "SPOT_ORDER", order(null, "BUY", "100", "1", false));
        settle(session, UUID.fromString(last(bought.path("deliveries")).path("deliveryId").asText()));
        command(session, "QUOTE", Map.of("price", "1000"));
        command(session, "SEED_LIQUIDITY", order("SPOT", "BUY", "1000", "1", false));
        command(session, "QUOTE", Map.of("price", "100"));
        JsonNode before = snapshot(session);
        UUID order = UUID.randomUUID();
        JsonNode rejected = command(session, order, "SPOT_ORDER", order(null, "SELL", "100", "1", false));
        receipt(rejected, order, "REJECTED");
        assertTrue(find(rejected.path(JSON_COMMANDS), "commandId", order.toString()).path("reason").asText()
            .contains("EXECUTION_PRICE_DEVIATION"));
        assertEquals(before.path(JSON_BALANCES), rejected.path(JSON_BALANCES));
        assertEquals(before.path("orders"), rejected.path("orders"));
        assertEquals(before.path(JSON_TRADES), rejected.path(JSON_TRADES));
        assertEquals(before.path("deliveries"), rejected.path("deliveries"));
    }

    /** 普通命令额度用尽后仍可释放真实开放订单并恢复 HELD 交割，不能再次开启无限控制循环。 */
    @Test
    void ordinaryCommandLimitRetainsBoundedCancellationAndResumeCapacity() {
        UUID session = funded("100");
        command(session, "QUOTE", Map.of("price", "100"));
        JsonNode resting = command(session, "SPOT_ORDER", order(null, "BUY", "100", "0.5", false));
        String orderId = find(resting.path("orders"), "actor", "USER").path("orderId").asText();
        // 只为接近容量边界准备无金融效果的历史回执；实际取消、暂停、充值和恢复仍调用生产命令。
        List<Object[]> capacityFixture = new ArrayList<>();
        for (int index = resting.path(JSON_COMMANDS).size(); index < CAPACITY_FIXTURE_RECEIPTS; index++) {
            capacityFixture.add(new Object[] {session, UUID.randomUUID()});
        }
        jdbc.batchUpdate("""
            INSERT INTO lab_exchange_command(session_id,command_id,type,request,status,reason)
            VALUES (?,?,'CAPACITY_FIXTURE','isolated capacity fixture','APPLIED','capacity fixture; no financial effect')
            """, capacityFixture);
        command(session, "PAUSE_DELIVERY", Map.of());
        JsonNode pending = command(session, "DEPOSIT", Map.of("amount", "25"));
        UUID delivery = UUID.fromString(last(pending.path("deliveries")).path("deliveryId").asText());
        assertEquals(200, pending.path(JSON_COMMANDS).size());
        settle(session, delivery);
        JsonNode canceled = command(session, "CANCEL_ORDER", Map.of("orderId", orderId));
        money("0", balance(canceled, "USER", "USDT").path(JSON_RESERVED));
        UUID resume = UUID.randomUUID();
        JsonNode resumed = command(session, resume, "RESUME_DELIVERY", Map.of());
        assertFalse(resumed.path("deliveryPaused").asBoolean());
        assertEquals(202, resumed.path(JSON_COMMANDS).size());
        int emitted = outboxDeliveries(session, delivery);
        command(session, resume, "RESUME_DELIVERY", Map.of());
        assertEquals(emitted, outboxDeliveries(session, delivery));
        assertThrows(BusinessConflictException.class, () -> command(session, "RESUME_DELIVERY", Map.of()));
        assertThrows(BusinessConflictException.class, () -> command(session, "PAUSE_DELIVERY", Map.of()));
        assertThrows(BusinessConflictException.class, () -> command(session, "DEPOSIT", Map.of("amount", "1")));
        settle(session, delivery);
        JsonNode finalState = snapshot(session);
        money("125", balance(finalState, "USER", "USDT").path("balance"));
        assertEquals(202, finalState.path(JSON_COMMANDS).size());
        assertBalancedAndReconstructable(finalState);
    }

    /** 创建服务不使用 Spring 测试事务，避免隐藏真实提交、重放与并发边界。 */
    private ExchangeSandboxService service(OutboxMapper outbox) {
        return new ExchangeSandboxService(sessions.getMapper(ExchangeSandboxMapper.class), outbox,
            json, leases, SHARDS);
    }

    /** 新用户账户与教学 KYC 都由实际命令推进。 */
    private UUID account() {
        UUID id = UUID.randomUUID();
        transactions.execute(status -> sandbox.create(id, TOKEN));
        command(id, "OPEN_ACCOUNT", Map.of());
        command(id, "KYC_APPROVE", Map.of());
        return id;
    }

    /** 充值仍必须走真实服务与有围栏 Worker；不直接改期初余额。 */
    private UUID funded(String amount) {
        UUID id = account();
        JsonNode pending = command(id, "DEPOSIT", Map.of("amount", amount));
        settle(id, UUID.fromString(last(pending.path("deliveries")).path("deliveryId").asText()));
        return id;
    }

    /** 每次写请求都创建独立数据库事务。 */
    private JsonNode command(UUID id, String type, Map<String, String> parameters) {
        return command(id, UUID.randomUUID(), type, parameters);
    }

    /** 同一业务标识重试保留完整原始载荷。 */
    private JsonNode command(UUID id, UUID commandId, String type, Map<String, String> parameters) {
        return tree(transactions.execute(status -> sandbox.command(id, TOKEN,
            new CommandRequest(commandId, type, parameters))));
    }

    /** 只读快照始终由后端数据库生成。 */
    private JsonNode snapshot(UUID id) {
        return tree(transactions.execute(status -> sandbox.snapshot(id, TOKEN)));
    }

    /** 保留真实分片租约校验与提交前复验；此处不代替 Kafka 端到端测试。 */
    private void settle(UUID session, UUID delivery) {
        FenceToken fence = fence(session);
        transactions.executeWithoutResult(status -> sandbox.settle(delivery(session, delivery), fence));
    }

    /** 使用生产路由规则领取真实 PostgreSQL Lease。 */
    private FenceToken fence(UUID session) {
        int shard = new ShardRouter(SHARDS).shardFor(session.toString());
        var lease = transactions.execute(status -> leases.claim(shard, WORKER, Duration.ofSeconds(60)));
        assertNotNull(lease);
        return new FenceToken(shard, WORKER, lease.epoch());
    }

    /** 持久化交割身份不能因消费重试更换。 */
    private static SandboxDeliveryCommand delivery(UUID session, UUID delivery) {
        return new SandboxDeliveryCommand(session, delivery, "sandbox:" + delivery);
    }

    /** 不依赖快照展示顺序来验证命令回执。 */
    private static void receipt(JsonNode snapshot, UUID command, String expected) {
        assertEquals(expected, find(snapshot.path(JSON_COMMANDS), "commandId", command.toString()).path("status").asText());
    }

    /** 两个市场使用同一组精确十进制输入，市场类型只在做市命令中出现。 */
    private static Map<String, String> order(String market, String side, String price,
                                            String quantity, boolean reduceOnly) {
        Map<String, String> values = new java.util.LinkedHashMap<>();
        if (market != null) {
            values.put("market", market);
        }
        values.put("side", side);
        values.put("price", price);
        values.put("quantity", quantity);
        if (reduceOnly || MARKET_PERP.equals(market)) {
            values.put("reduceOnly", Boolean.toString(reduceOnly));
        }
        return values;
    }

    /** Outbox 本体而非前端事件列表证明恢复确实重新提交了原始交割身份。 */
    private int outboxDeliveries(UUID session, UUID delivery) {
        return jdbc.queryForObject("""
            SELECT count(*) FROM outbox_event
            WHERE event_type='EXCHANGE_SANDBOX_DELIVERY_REQUESTED'
              AND payload::jsonb->>'sessionId'=? AND payload::jsonb->>'deliveryId'=?
            """, Integer.class, session.toString(), delivery.toString());
    }

    /** 保留十进制字符串并按数值比较，拒绝将金融金额转换为浮点数。 */
    private static void money(String expected, JsonNode actual) {
        assertTrue(actual.isTextual(), "amount must be an exact decimal string: " + actual);
        assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual.asText())));
    }

    /** 从快照中的不可变事实独立复算余额，并逐交割、逐资产验证两腿平衡和分桶覆盖。 */
    private static void assertBalancedAndReconstructable(JsonNode snapshot) {
        Map<String, BigDecimal> movements = new java.util.HashMap<>();
        Map<String, BigDecimal> deliveryTotals = new java.util.HashMap<>();
        for (JsonNode entry : snapshot.path(JSON_LEDGER)) {
            BigDecimal delta = new BigDecimal(entry.path("delta").asText());
            String account = entry.path("actor").asText() + ":" + entry.path("asset").asText();
            movements.merge(account, delta, BigDecimal::add);
            if (!entry.path("deliveryId").isNull() && !entry.path("deliveryId").isMissingNode()) {
                String group = entry.path("deliveryId").asText() + ":" + entry.path("asset").asText();
                deliveryTotals.merge(group, delta, BigDecimal::add);
            }
        }
        deliveryTotals.forEach((delivery, delta) -> assertEquals(0, delta.compareTo(BigDecimal.ZERO), delivery));
        for (JsonNode account : snapshot.path(JSON_BALANCES)) {
            String key = account.path("actor").asText() + ":" + account.path("asset").asText();
            BigDecimal expected = new BigDecimal(account.path("openingBalance").asText())
                .add(movements.getOrDefault(key, BigDecimal.ZERO));
            money(expected.toPlainString(), account.path("balance"));
            BigDecimal covered = BigDecimal.ZERO;
            for (String bucket : List.of(JSON_AVAILABLE, JSON_RESERVED, JSON_PENDING, JSON_POSITION_MARGIN)) {
                BigDecimal amount = new BigDecimal(account.path(bucket).asText());
                assertTrue(amount.signum() >= 0, key + ":" + bucket);
                covered = covered.add(amount);
            }
            money(covered.toPlainString(), account.path("balance"));
        }
    }

    /** 净合约数量应始终为零；派生合计仍使用 BigDecimal。 */
    private JsonNode netContracts(JsonNode snapshot) {
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode position : snapshot.path(JSON_POSITIONS)) {
            total = total.add(new BigDecimal(position.path("quantity").asText()));
        }
        return json.getNodeFactory().textNode(total.toPlainString());
    }

    /** 查询固定合成角色与资产，不能把其他账户的行误当成目标账户。 */
    private static JsonNode balance(JsonNode snapshot, String actor, String asset) {
        for (JsonNode row : snapshot.path(JSON_BALANCES)) {
            if (actor.equals(row.path("actor").asText()) && asset.equals(row.path("asset").asText())) {
                return row;
            }
        }
        throw new AssertionError("balance absent for " + actor + ":" + asset);
    }

    /** 找不到目标就是验收失败，不返回空快照伪装成零值。 */
    private static JsonNode find(JsonNode rows, String key, String value) {
        List<JsonNode> matched = matching(rows, key, value);
        assertFalse(matched.isEmpty(), "row absent: " + key + "=" + value);
        return matched.getFirst();
    }

    /** 仅遍历当前会话的有界结果，不扫描数据库历史。 */
    private static List<JsonNode> matching(JsonNode rows, String key, String value) {
        List<JsonNode> matched = new ArrayList<>();
        rows.forEach(row -> {
            if (value.equals(row.path(key).asText())) {
                matched.add(row);
            }
        });
        return matched;
    }

    /** Snapshot 合约承诺按持久化序列升序返回事实。 */
    private static JsonNode last(JsonNode rows) {
        assertTrue(rows.isArray() && !rows.isEmpty(), "expected nonempty persisted facts");
        return rows.get(rows.size() - 1);
    }

    /** 通过公开 Snapshot 合约核对结果，避免测试依赖 Java 内部实现类型。 */
    private JsonNode tree(Object value) {
        return json.valueToTree(value);
    }
}
