package dev.fincore.web;

import dev.fincore.application.ExchangeSandboxService;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 有能力令牌保护的模拟交易操作台；只有意图入口，没有 HTTP 直接结算入口。
 *
 * <p>每个浏览器仅持有自己随机创建的隔离会话，不能选择现有账户或注入资金账户编号。
 * 响应不缓存。故意丢失回执只发生在命令提交后，资金是否完成仍由数据库和正常 Kafka Worker 决定。</p>
 *
 * @author FinCore Reliability Lab
 * @since 1.5.0
 */
@RestController
@Profile("lab")
@RequestMapping("/lab/exchange-sandbox/sessions")
public class ExchangeSandboxController {
    /** 令牌不出现在 URL 中，也不回传到快照或审计事件。 */
    private static final String CAPABILITY_HEADER = "X-Sandbox-Token";
    /** 故障只影响后续命令回执，布防操作本身正常返回。 */
    private static final String ARM_RESPONSE_LOSS = "LOSE_RESPONSE";
    /** 持久化业务状态与事务边界。 */
    private final ExchangeSandboxService service;

    /** 注入只接受会话范围意图的服务。 */
    public ExchangeSandboxController(ExchangeSandboxService service) {
        this.service = service;
    }

    /** 客户端预先生成请求身份，创建超时也能查询同一会话，而不是重复开户。 */
    @PostMapping
    public ResponseEntity<ExchangeSandboxService.Snapshot> create(
        @RequestHeader(CAPABILITY_HEADER) String token, @RequestBody CreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(service.create(request.sessionId(), token));
    }

    /** 从数据库恢复状态，不采用浏览器存储的余额或成功标记。 */
    @GetMapping("/{sessionId}")
    public ResponseEntity<ExchangeSandboxService.Snapshot> snapshot(
        @PathVariable UUID sessionId, @RequestHeader(CAPABILITY_HEADER) String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(service.snapshot(sessionId, token));
    }

    /** 受理命令后可以仍有待交割义务；HTTP200从来不表示全部金融状态已完成。 */
    @PostMapping("/{sessionId}/commands")
    public ResponseEntity<?> command(@PathVariable UUID sessionId,
        @RequestHeader(CAPABILITY_HEADER) String token,
        @RequestBody ExchangeSandboxService.CommandRequest request) {
        ExchangeSandboxService.Snapshot snapshot = service.command(sessionId, token, request);
        if (!ARM_RESPONSE_LOSS.equals(request.type())
            && service.consumeLostResponse(sessionId, token, request.commandId())) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .body(Map.of("code", "SANDBOX_RESULT_UNKNOWN", "commandId", request.commandId(),
                    "error", "模拟回执丢失：原命令已持久化，请查询原会话，不要生成新请求编号。"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot);
    }

    /** 隐藏不存在、过期和无权访问的差异，避免泄露其他访客的会话信息。 */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, String>> denied() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore())
            .body(Map.of("code", "SANDBOX_SESSION_UNAVAILABLE", "error", "会话不存在、已过期或无权访问"));
    }

    /** 创建身份由浏览器生成；资金账户编号全部由服务端创建。 */
    public record CreateRequest(UUID sessionId) {
    }
}
