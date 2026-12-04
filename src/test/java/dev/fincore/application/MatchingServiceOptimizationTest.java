package dev.fincore.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.domain.OrderSide;
import dev.fincore.domain.OrderStatus;
import dev.fincore.domain.OrderType;
import dev.fincore.domain.OrderView;
import dev.fincore.domain.PlaceOrderCommand;
import dev.fincore.infrastructure.persistence.mapper.MatchingMapper;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 撮合事务只获取一次交易对锁，并且所有业务计数器仅在事务真实提交后递增。 */
class MatchingServiceOptimizationTest {
    /** 清理线程事务同步状态，防止泄漏到其他测试。 */
    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.clear();
    }

    /** 下单不应重复执行 pg_advisory_xact_lock，且未提交或回滚事务不增加指标计数。 */
    @Test
    void placeLocksSymbolOnceAndCountsAcceptedOnlyAfterCommit() {
        MatchingMapper mapper = mock(MatchingMapper.class);
        OutboxMapper outbox = mock(OutboxMapper.class);
        SpotFundsService spotFunds = mock(SpotFundsService.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PlaceOrderCommand command = new PlaceOrderCommand(
            "cli-opt-1", "user-a", "BTC-USDT", OrderSide.BUY, OrderType.LIMIT,
            new BigDecimal("100"), BigDecimal.ONE);
        when(mapper.nextSequence("BTC-USDT")).thenReturn(1L);
        when(mapper.findOrder(any())).thenAnswer(invocation -> new OrderView(
            invocation.getArgument(0), command.clientOrderId(), command.userId(), command.symbol(),
            command.side(), command.type(), command.price(), command.quantity(),
            BigDecimal.ZERO, command.quantity(), OrderStatus.OPEN, 1L, 0L, false, "open"));

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();

        MatchingService service = new MatchingService(mapper, outbox, new ObjectMapper(), registry, spotFunds);
        service.place(command);

        verify(mapper, times(1)).lockSymbol("BTC-USDT");
        assertEquals(0.0, registry.get("fincore.matching.orders.accepted").counter().count());

        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        assertEquals(1.0, registry.get("fincore.matching.orders.accepted").counter().count());
    }
}
