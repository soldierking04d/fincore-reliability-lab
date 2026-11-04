package dev.fincore.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * 持久化模拟交易所的交割身份；金额只从 PostgreSQL 读取，不信任消息内的金额。
 *
 * @param sessionId 隔离模拟会话的聚合编号
 * @param deliveryId 权威待交割事实编号
 * @param messageId 恢复时继续使用的稳定 Inbox 身份
 * @author FinCore Reliability Lab
 * @since 1.5.0
 */
public record SandboxDeliveryCommand(UUID sessionId, UUID deliveryId, String messageId) {
    /** 稳定消息身份的最大字符数，与持久化 Inbox 字段一致。 */
    private static final int MAX_MESSAGE_ID_LENGTH = 100;
    /** 在进入金融路由前，拒绝不完整的身份参数。 */
    public SandboxDeliveryCommand {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(deliveryId, "deliveryId");
        if (messageId == null || messageId.isBlank() || messageId.length() > MAX_MESSAGE_ID_LENGTH) {
            throw new IllegalArgumentException("messageId is required and bounded");
        }
    }
}
