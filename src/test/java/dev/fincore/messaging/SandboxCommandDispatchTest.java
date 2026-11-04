package dev.fincore.messaging;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.fincore.application.FenceRejectedException;
import dev.fincore.application.SettlementService;
import dev.fincore.application.SpotDeliveryService;
import dev.fincore.application.WorkerLeaseManager;
import dev.fincore.domain.FenceToken;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

/** 新产品只能经统一 Kafka Worker 获得围栏；失败不得吞掉或伪装成功。 */
class SandboxCommandDispatchTest {
    /** 扩展同样走分片租约，并在资金事务失效时清除旧 Epoch。 */
    @Test
    void extensionUsesSameLeaseAndPropagatesFenceFailure() {
        Object command = new Object();
        FinancialCommandHandler extension = mock(FinancialCommandHandler.class);
        WorkerLeaseManager leases = mock(WorkerLeaseManager.class);
        FenceToken fence = new FenceToken(0, "sandbox-worker", 2);
        when(extension.supports(command)).thenReturn(true);
        when(extension.kind()).thenReturn("exchange_sandbox");
        when(extension.shardKey(command)).thenReturn("stable-session");
        when(leases.currentFence(anyInt(), eq("sandbox-worker"))).thenReturn(fence);
        SettlementListener listener = new SettlementListener(mock(SettlementService.class), leases,
            8, "sandbox-worker", new SimpleMeterRegistry(), mock(SpotDeliveryService.class), List.of(extension));
        listener.onCommand(new ConsumerRecord<>("commands", 0, 0, "stable-session", command));
        verify(extension).settle(command, fence);
        doThrow(new FenceRejectedException("stale epoch")).when(extension).settle(command, fence);
        assertThrows(FenceRejectedException.class, () -> listener.onCommand(
            new ConsumerRecord<>("commands", 0, 1, "stable-session", command)));
        verify(leases).invalidate(anyInt(), eq(2L));
    }

    /** 没有明确类型处理器的命令不能被默认转成现货交割。 */
    @Test
    void unsupportedCommandCannotEnterAnyFinancialHandler() {
        SettlementListener listener = new SettlementListener(mock(SettlementService.class),
            mock(WorkerLeaseManager.class), 8, "sandbox-worker", new SimpleMeterRegistry(),
            mock(SpotDeliveryService.class), List.of());
        assertThrows(IllegalArgumentException.class, () -> listener.onCommand(
            new ConsumerRecord<>("commands", 0, 0, "unknown", new Object())));
    }
}
