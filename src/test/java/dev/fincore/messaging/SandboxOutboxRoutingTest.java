package dev.fincore.messaging;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.domain.SandboxDeliveryCommand;
import dev.fincore.infrastructure.concurrent.ConcurrencyProperties;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

/** 可执行命令与只读事件必须投递到不同 Topic；错误载荷保留重试。 */
class SandboxOutboxRoutingTest {
    /** 恢复正确命令类型，避免 JSON 被作为普通字符串通知并丢失交割。 */
    @Test
    @SuppressWarnings("unchecked")
    void sandboxDeliveryUsesTypedCommandAndConfiguredCommandTopic() throws Exception {
        OutboxMapper mapper = mock(OutboxMapper.class);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        ObjectMapper json = new ObjectMapper();
        UUID event = UUID.randomUUID();
        SandboxDeliveryCommand command = new SandboxDeliveryCommand(UUID.randomUUID(), UUID.randomUUID(), "message");
        when(mapper.claimBatch(anyString(), anyInt())).thenReturn(List.of(new OutboxMapper.OutboxEventRow(
            event, command.sessionId().toString(), "EXCHANGE_SANDBOX_DELIVERY_REQUESTED", json.writeValueAsString(command))));
        when(kafka.send("configured.commands", command.sessionId().toString(), command))
            .thenReturn(CompletableFuture.completedFuture(null));
        OutboxPublisher publisher = new OutboxPublisher(mapper, kafka, "events", "matching", "spot",
            "publisher", new ConcurrencyProperties(), new SimpleMeterRegistry(), json, "configured.commands");
        publisher.publishBatch();
        verify(kafka).send("configured.commands", command.sessionId().toString(), command);
        verify(mapper).markPublishedBatch(List.of(event), "publisher");
        verify(mapper, never()).releaseForRetryBatch(List.of(event), "publisher");
    }

    /** 无法解析的持久化命令不能伪装成已发布，必须交还重试状态。 */
    @Test
    @SuppressWarnings("unchecked")
    void malformedCommandIsRetainedForRecovery() {
        OutboxMapper mapper = mock(OutboxMapper.class);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        UUID event = UUID.randomUUID();
        when(mapper.claimBatch(anyString(), anyInt())).thenReturn(List.of(new OutboxMapper.OutboxEventRow(
            event, "session", "EXCHANGE_SANDBOX_DELIVERY_REQUESTED", "{broken")));
        OutboxPublisher publisher = new OutboxPublisher(mapper, kafka, "events", "matching", "spot",
            "publisher", new ConcurrencyProperties(), new SimpleMeterRegistry(), new ObjectMapper(), "commands");
        publisher.publishBatch();
        verify(mapper).releaseForRetryBatch(List.of(event), "publisher");
        verify(mapper, never()).markPublishedBatch(List.of(event), "publisher");
    }

    /** 空闲轮询不应反复执行全表 COUNT 扫描；仅当本批打满上限时才查询剩余积压。 */
    @Test
    @SuppressWarnings("unchecked")
    void idlePollSkipsRedundantBacklogCountQuery() {
        OutboxMapper mapper = mock(OutboxMapper.class);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConcurrencyProperties properties = new ConcurrencyProperties();
        properties.setOutboxBatchSize(2);
        when(mapper.claimBatch(anyString(), anyInt())).thenReturn(List.of());
        OutboxPublisher publisher = new OutboxPublisher(mapper, kafka, "events", "matching", "spot",
            "publisher", properties, registry, new ObjectMapper(), "commands");

        publisher.publishBatch();

        verify(mapper, never()).countReadyBacklog();
        org.junit.jupiter.api.Assertions.assertEquals(0.0,
            registry.get("fincore.outbox.ready.backlog").gauge().value());
    }
}
