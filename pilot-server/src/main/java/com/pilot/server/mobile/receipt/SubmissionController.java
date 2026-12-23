package com.pilot.server.mobile.receipt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Web 与桌面端提交凭据接口：复用受备份保护的持久回执，查询结果绝不会触发原写操作。
 */
@RestController
public class SubmissionController {

    private static final SecureRandom RANDOM = new SecureRandom(); // 生成随机客户端会话标识的安全随机源

    private final MobileReceiptStore receipts; // 持久回执存储服务
    private final ObjectMapper mapper; // JSON 编解码器

    public SubmissionController(MobileReceiptStore receipts, ObjectMapper mapper) {
        this.receipts = Checks.isNotNull(receipts, "receipts 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    /** 签发一次性的 Web/桌面提交请求标识 */
    @GetMapping("/api/submissions/token")
    public ResponseEntity<?> token() throws IOException {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String peer = HexFormat.of().formatHex(bytes);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
            .body(Map.of("requestId", peer + ":" + receipts.issue(peer)));
    }

    /** 只读核对指定提交标识的持久化执行结果 */
    @GetMapping("/api/submissions/result")
    public ResponseEntity<?> result(@RequestHeader("X-Pilot-Request-Id") String id) throws IOException {
        MobileReceiptStore.Receipt receipt = receipts.lookup(id);
        if (receipt == null || receipt.status() == 0) {
            // 未收到、仍在传输、执行中或中途崩溃均不能当作明确失败
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(Map.of("state", "unknown"));
        }
        JsonNode body = mapper.readTree(new String(Base64.getDecoder().decode(receipt.body()), StandardCharsets.UTF_8));
        boolean unknown = receipt.status() >= 500 || body.path("uncertain").asBoolean(false);
        String state = unknown ? "unknown" : receipt.status() < 300 ? "accepted" : "rejected";
        return ResponseEntity.ok().header("Cache-Control", "no-store")
            .body(Map.of("state", state, "status", receipt.status(), "response", body));
    }

    /** 确认客户端已消费指定提交标识的回执结果 */
    @PostMapping("/api/submissions/ack")
    public Map<String, Boolean> acknowledge(@RequestBody Acknowledgment request) throws IOException {
        receipts.acknowledgeRequest(request == null ? null : request.requestId());
        return Map.of("acknowledged", true);
    }

    @ExceptionHandler(MobileReceiptStore.Rejected.class)
    public ResponseEntity<?> rejected(MobileReceiptStore.Rejected failure) {
        return ResponseEntity.status(failure.status())
            .body(Map.of("message", failure.getMessage(), "uncertain", failure.uncertain()));
    }

    /** 提交结果确认请求载荷 */
    public record Acknowledgment(String requestId) {
    }
}
