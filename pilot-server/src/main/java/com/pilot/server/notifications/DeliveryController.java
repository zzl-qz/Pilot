package com.pilot.server.notifications;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 通知投递接口：提供投递记录列表、渠道配置更新、桌面/移动端领取回执与失败重试。
 */
@RestController
@RequestMapping("/api/deliveries")
public class DeliveryController {

    private final DeliveryService service; // 通知投递编排与配置服务

    public DeliveryController(DeliveryService service) {
        this.service = Checks.isNotNull(service, "DeliveryService 不能为空");
    }

    @GetMapping
    public Object list() {
        return service.list();
    }

    @GetMapping("/settings")
    public Object settings() {
        return service.settings();
    }

    public record Settings(long version, boolean desktop, String webhookUrl, Boolean mobile) {
        public Settings(long version, boolean desktop, String webhookUrl) {
            this(version, desktop, webhookUrl, null);
        }
    }

    @PutMapping("/settings")
    public Object settings(@RequestBody Settings input) {
        Checks.isNotNull(input, "通知设置不能为空");
        return service.configure(input.version(), input.desktop(), input.webhookUrl(), input.mobile());
    }

    @PostMapping("/claim")
    public ResponseEntity<?> claim() {
        DeliveryService.Delivery claimed = service.claim(DeliveryChannel.DESKTOP);
        return claimed == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(claimed);
    }

    @PostMapping("/mobile/claim")
    public ResponseEntity<?> claimMobile() {
        DeliveryService.Delivery claimed = service.claim(DeliveryChannel.MOBILE);
        return claimed == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(claimed);
    }

    @PostMapping("/{id}/receipt")
    public void receipt(@PathVariable String id, @RequestBody DeliveryService.Receipt input) {
        String channel = service.get(id).channel();
        Checks.isTrue(DeliveryChannel.DESKTOP.is(channel) || DeliveryChannel.MOBILE.is(channel), "该投递由服务端处理");
        service.receipt(id, input);
    }

    public record Retry(long version) {
    }

    @PostMapping("/{id}/retry")
    public void retry(@PathVariable String id, @RequestBody Retry input) {
        Checks.isNotNull(input, "重试请求不能为空");
        service.retry(id, input.version());
    }
}
