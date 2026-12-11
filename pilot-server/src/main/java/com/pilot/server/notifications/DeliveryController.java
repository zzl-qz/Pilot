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

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/deliveries")
@RequiredArgsConstructor
public class DeliveryController {
    private final DeliveryService service;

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
        return service.configure(input.version(), input.desktop(), input.webhookUrl(), input.mobile());
    }

    @PostMapping("/claim")
    public ResponseEntity<?> claim() {
        var d = service.claim(DeliveryChannel.DESKTOP);
        return d == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(d);
    }

    @PostMapping("/mobile/claim")
    public ResponseEntity<?> claimMobile() {
        var d = service.claim(DeliveryChannel.MOBILE);
        return d == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(d);
    }

    @PostMapping("/{id}/receipt")
    public void receipt(@PathVariable String id, @RequestBody DeliveryService.Receipt input) {
        String channel = service.get(id).channel();
        Checks.isTrue(DeliveryChannel.DESKTOP.is(channel) || DeliveryChannel.MOBILE.is(channel),
            () -> new IllegalArgumentException("该投递由服务端处理"));
        service.receipt(id, input);
    }

    public record Retry(long version) {
    }

    @PostMapping("/{id}/retry")
    public void retry(@PathVariable String id, @RequestBody Retry input) {
        service.retry(id, input.version());
    }
}
