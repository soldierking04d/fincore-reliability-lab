package dev.fincore.messaging;

import dev.fincore.domain.FenceToken;

/**
 * 扩展金融命令的受信任分发合同。
 *
 * <p>新产品仍使用同一有界 Kafka 消费者与 Lease/Epoch 围栏，不能为演示另开 HTTP 直接结算入口。
 * 实现仅选择自身类型；分片键必须稳定，资金服务须在事务中重验令牌。</p>
 *
 * @author FinCore Reliability Lab
 * @since 1.5.0
 */
public interface FinancialCommandHandler {
    /**
     * 判断是否负责此类型，不能吞掉其他产品的命令。
     * @param command Kafka 还原的命令对象
     * @return 是否由此处理器负责
     */
    boolean supports(Object command);
    /**
     * 返回固定低基数指标标签，禁止带用户或会话编号。
     * @return 固定业务类型
     */
    String kind();
    /**
     * 提取稳定所有权键，由统一分片器映射到租约。
     * @param command 已确认由本处理器负责的命令
     * @return 不变的所有权键
     */
    String shardKey(Object command);
    /**
     * 同步完成事务后才允许 Kafka 确认消息，异常必须继续抛出。
     * @param command 已确认由本处理器负责的命令
     * @param fence 当前 Worker 的分片与 Epoch；须在资金事务内重验
     */
    void settle(Object command, FenceToken fence);
}
