package dev.fincore.application;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.domain.MatchingResult;
import dev.fincore.domain.OrderSide;
import dev.fincore.domain.OrderStatus;
import dev.fincore.domain.OrderType;
import dev.fincore.domain.OrderView;
import dev.fincore.domain.TradeView;
import dev.fincore.infrastructure.persistence.mapper.MatchingMapper;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import dev.fincore.infrastructure.persistence.mapper.SpotFundsMapper;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 预占须使用取得行锁后的当前余额，并且避免再查询同一个账户。 */
class SpotFundsServiceTest {
    /** 并发变更后的不足余额不能被旧的非锁定快照放行。 */
    @Test
    void insufficientLockedSnapshotRejectsBeforeReservation() {
        Fixture fixture = fixture(BigDecimal.ZERO);

        assertThrows(IllegalStateException.class, () -> fixture.service().capture(fixture.result()));

        verify(fixture.funds(), never()).reserve(any(), any(), any(), any());
        verify(fixture.funds(), never()).funds(any());
    }

    /** 锁内余额充足时，直接使用锁定结果且保留一次预占。 */
    @Test
    void sufficientLockedSnapshotAvoidsRedundantRead() {
        Fixture fixture = fixture(BigDecimal.TEN);

        fixture.service().capture(fixture.result());

        verify(fixture.funds(), never()).funds(any());
        verify(fixture.funds()).reserve(fixture.result().order().orderId(), fixture.payer(),
            fixture.receiver(), BigDecimal.ONE);
    }

    /** 持锁撮合捕获成交时，应复用已加载的预占账户映射，避免每笔成交重复查询预占表。 */
    @Test
    void captureWithTradeAvoidsRedundantReservationQueriesWhileHoldingLocks() {
        SpotFundsMapper funds = mock(SpotFundsMapper.class);
        MatchingMapper matching = mock(MatchingMapper.class);
        OutboxMapper outbox = mock(OutboxMapper.class);
        UUID takerOrderId = UUID.randomUUID();
        UUID makerOrderId = UUID.randomUUID();
        UUID tradeId = UUID.randomUUID();
        UUID buyerQuote = UUID.randomUUID();
        UUID buyerBase = UUID.randomUUID();
        UUID sellerBase = UUID.randomUUID();
        UUID sellerQuote = UUID.randomUUID();

        OrderView taker = new OrderView(takerOrderId, "buy-1", "buyer", "BTC-USDT",
            OrderSide.BUY, OrderType.LIMIT, new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ZERO, OrderStatus.FILLED, 2, 1, false, "filled");
        OrderView maker = new OrderView(makerOrderId, "sell-1", "seller", "BTC-USDT",
            OrderSide.SELL, OrderType.LIMIT, new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ZERO, OrderStatus.FILLED, 1, 1, false, "filled");
        TradeView trade = new TradeView(tradeId, "BTC-USDT", makerOrderId, takerOrderId,
            new BigDecimal("100"), BigDecimal.ONE, new BigDecimal("100"), 3);

        when(funds.accountId("buyer", "USDT")).thenReturn(new SpotFundsMapper.AccountId(buyerQuote));
        when(funds.accountId("buyer", "BTC")).thenReturn(new SpotFundsMapper.AccountId(buyerBase));
        when(funds.reservation(makerOrderId)).thenReturn(new SpotFundsMapper.ReservationRow(
            makerOrderId, sellerBase, sellerQuote, BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0));
        when(funds.lockFunds(buyerQuote)).thenReturn(new SpotFundsMapper.FundsRow(
            buyerQuote, "USDT", new BigDecimal("200"), BigDecimal.ZERO, BigDecimal.ZERO, false, new BigDecimal("200")));
        when(funds.lockFunds(sellerBase)).thenReturn(new SpotFundsMapper.FundsRow(
            sellerBase, "BTC", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, false, new BigDecimal("9")));
        when(matching.findOrder(makerOrderId)).thenReturn(maker);
        when(funds.reserve(any(), any(), any(), any())).thenReturn(1);
        when(funds.changeFunds(any(), any(), any(), any())).thenReturn(1);
        when(funds.changeReservation(any(), any(), any(), any(), any())).thenReturn(1);
        when(funds.journal(anyString(), any(), any(), any(), any(), any())).thenReturn(1);
        when(funds.insertDelivery(any())).thenReturn(1);
        when(outbox.insert(any(), anyString(), anyString(), anyString())).thenReturn(1);

        SpotFundsService service = new SpotFundsService(funds, matching, outbox, new ObjectMapper());
        service.capture(new MatchingResult(taker, List.of(trade)));

        // 每个 Maker 只需读取一次预占映射，Taker 的收付款账户已在内存，不应再查库。
        verify(funds, times(1)).reservation(makerOrderId);
        verify(funds, never()).reservation(takerOrderId);
    }

    /** 非锁定快照故意与锁定余额相反，便于检出误用读路径。 */
    private static Fixture fixture(BigDecimal available) {
        SpotFundsMapper funds = mock(SpotFundsMapper.class);
        UUID payer = UUID.randomUUID();
        UUID receiver = UUID.randomUUID();
        OrderView order = new OrderView(UUID.randomUUID(), "client", "buyer", "BTC-USDT",
            OrderSide.BUY, OrderType.LIMIT, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
            BigDecimal.ONE, OrderStatus.OPEN, 1, 0, false, "open");
        when(funds.accountId("buyer", "USDT")).thenReturn(new SpotFundsMapper.AccountId(payer));
        when(funds.accountId("buyer", "BTC")).thenReturn(new SpotFundsMapper.AccountId(receiver));
        when(funds.lockFunds(payer)).thenReturn(new SpotFundsMapper.FundsRow(payer, "USDT", available,
            BigDecimal.ZERO, BigDecimal.ZERO, false, available));
        when(funds.funds(payer)).thenReturn(new SpotFundsMapper.FundsRow(payer, "USDT", BigDecimal.TEN,
            BigDecimal.ZERO, BigDecimal.ZERO, false, BigDecimal.TEN));
        when(funds.reserve(any(), any(), any(), any())).thenReturn(1);
        when(funds.changeFunds(any(), any(), any(), any())).thenReturn(1);
        when(funds.journal(anyString(), any(), any(), any(), any(), any())).thenReturn(1);
        return new Fixture(new SpotFundsService(funds, mock(MatchingMapper.class), mock(OutboxMapper.class),
            new ObjectMapper()), funds, new MatchingResult(order, List.of()), payer, receiver);
    }

    /** 预占测试上下文。 */
    private record Fixture(SpotFundsService service, SpotFundsMapper funds, MatchingResult result,
                           UUID payer, UUID receiver) { }
}
