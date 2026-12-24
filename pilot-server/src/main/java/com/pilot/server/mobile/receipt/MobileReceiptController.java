package com.pilot.server.mobile.receipt;

import java.io.IOException;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 移动端回执令牌签发、确认与维护接口：设备身份由已认证的连接桥注入，维护接口不在移动代理白名单内。
 */
@RestController
public class MobileReceiptController {

    private final MobileReceiptStore receipts; // 持久回执与令牌存储服务

    public MobileReceiptController(MobileReceiptStore receipts) {
        this.receipts = Checks.isNotNull(receipts, "receipts 不能为空");
    }

    /** 为指定设备签发新的限时写操作请求令牌 */
    @GetMapping("/api/mobile/receipts/token")
    public ResponseEntity<?> token(@RequestHeader("X-Pilot-Device-Id") String peer) throws IOException {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
            .body(Map.of("requestId", receipts.issue(peer), "receiptVersion", 3));
    }

    /** 确认移动设备已收到写操作回执结果 */
    @PostMapping("/api/mobile/receipts/ack")
    public Map<String, Boolean> acknowledge(@RequestHeader("X-Pilot-Device-Id") String peer,
        @RequestBody Acknowledgment request) throws IOException {
        receipts.acknowledge(peer, request == null ? null : request.requestId());
        return Map.of("acknowledged", true);
    }

    /** 查询回执存储的容量、待确认与损坏统计状态 */
    @GetMapping("/api/maintenance/mobile-receipts")
    public MobileReceiptStore.Status status() throws IOException {
        return receipts.status();
    }

    /** 手动触发已确认且超过保留期的过期回执清理 */
    @PostMapping("/api/maintenance/mobile-receipts/cleanup")
    public MobileReceiptStore.Status cleanup() throws IOException {
        return receipts.cleanup();
    }

    /** 把结果是否仍待确认一起交给手机，避免客户端把失败一律当成可以重试。 */
    @ExceptionHandler(MobileReceiptStore.Rejected.class)
    public ResponseEntity<?> rejected(MobileReceiptStore.Rejected failure) {
        return ResponseEntity.status(failure.status())
            .body(Map.of("message", failure.getMessage(), "code", failure.code(), "uncertain", failure.uncertain()));
    }

    /** 回执确认请求载荷 */
    public record Acknowledgment(String requestId) {
    }
}
