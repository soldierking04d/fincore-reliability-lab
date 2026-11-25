package dev.fincore.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.infrastructure.concurrent.ConcurrencyProperties;
import dev.fincore.infrastructure.concurrent.StripedTaskExecutor;
import dev.fincore.infrastructure.persistence.mapper.MatchingMapper;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MatchingCancellationTest {
    @Test
    void unknownOrderIsRejectedByBothCancellationEntrypointsWithoutWriting() {
        MatchingMapper orders = mock(MatchingMapper.class);
        OutboxMapper outbox = mock(OutboxMapper.class);
        SpotFundsService funds = mock(SpotFundsService.class);
        StripedTaskExecutor lanes = mock(StripedTaskExecutor.class);
        MatchingService matching = new MatchingService(orders, outbox, new ObjectMapper(),
            new SimpleMeterRegistry(), funds);
        MatchingCommandCoordinator coordinator = new MatchingCommandCoordinator(matching, lanes,
            new ConcurrencyProperties());
        UUID missingOrder = UUID.randomUUID();

        IllegalArgumentException routed = assertThrows(IllegalArgumentException.class,
            () -> coordinator.cancel(missingOrder, "user-a"));
        IllegalArgumentException direct = assertThrows(IllegalArgumentException.class,
            () -> matching.cancel(missingOrder, "user-a"));
        assertEquals("order not found", routed.getMessage());
        assertEquals(routed.getMessage(), direct.getMessage());
        verify(orders, times(2)).findOrder(missingOrder);
        verifyNoMoreInteractions(orders);
        verifyNoInteractions(lanes, funds, outbox);
    }
}
