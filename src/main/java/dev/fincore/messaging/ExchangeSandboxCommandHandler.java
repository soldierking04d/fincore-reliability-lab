package dev.fincore.messaging;

import dev.fincore.application.ExchangeSandboxService;
import dev.fincore.domain.FenceToken;
import dev.fincore.domain.SandboxDeliveryCommand;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 把隔离模拟交易交割接入既有 Kafka 围栏消费链路。
 *
 * <p>只在 lab Profile 注册；账户、成交和分录均由沙盒服务从数据库核对，浏览器只能提交业务意图。
 * 消费成功返回并不把 HELD 状态伪装成已结算：暂停时原义务仍持久化，恢复再用原编号投递。</p>
 *
 * @author FinCore Reliability Lab
 * @since 1.5.0
 */
@Component
@Profile("lab")
public class ExchangeSandboxCommandHandler implements FinancialCommandHandler {
    /** 持久化沙盒交易与交割服务。 */
    private final ExchangeSandboxService service;

    /** 注入隔离域服务。 */
    public ExchangeSandboxCommandHandler(ExchangeSandboxService service) {
        this.service = service;
    }

    @Override
    public boolean supports(Object command) {
        return command instanceof SandboxDeliveryCommand;
    }

    @Override
    public String kind() {
        return "exchange_sandbox";
    }

    @Override
    public String shardKey(Object command) {
        return service.shardKey((SandboxDeliveryCommand) command);
    }

    @Override
    public void settle(Object command, FenceToken fence) {
        service.settle((SandboxDeliveryCommand) command, fence);
    }
}
