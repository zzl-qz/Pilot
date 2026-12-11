package com.pilot.server.notifications;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

import com.pilot.server.results.ResultInboxService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.json.JsonMapper;

class MobileNotificationDeliveryTest {
    @TempDir
    Path root;

    private final MutableClock clock = new MutableClock();
    private ResultInboxService results;
    private DeliveryService service;
    private DeliveryController controller;

    @BeforeEach
    void setup() {
        AutomationStore store = new AutomationStore(new SqliteStore(root.resolve("mobile-deliveries.db")));
        results = mock(ResultInboxService.class);
        when(results.deliveryItems(any(Instant.class))).thenReturn(List.of());
        DeliveryService.HostResolver resolver = host -> new InetAddress[] {InetAddress.getByName("93.184.216.34")};
        service =
            new DeliveryService(store, JsonMapper.builder().build(), results, clock, (t, id, body) -> 204, resolver);
        controller = new DeliveryController(service);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.close();
        }
    }

    @Test
    void enqueueClaimLeaseAndReceiptWorkForApprovalAndCompletionAlertsIdempotently() {
        assertTrue(
            service.enqueueMobileAlert("approval:call-1", "approval", "需要审批 · 修改配置", "工具 edit_file：.env", "ses-42"));
        // 相同 key 幂等去重，不重复入队
        assertFalse(service.enqueueMobileAlert("approval:call-1", "approval", "需要审批 · 修改配置", "重复推送", "ses-42"));

        clock.now = clock.now.plusSeconds(1);
        assertTrue(service.enqueueMobileAlert("completed:run-9", "completed", "任务完成 · 回归测试", "42 项检查全部通过", "ses-42"));
        assertFalse(service.enqueueMobileAlert("  ", "completed", "忽略空键", "", "ses-42"));

        // 通过控制器领取第一条（待审批）
        var claimedFirstRes = controller.claimMobile();
        assertEquals(HttpStatus.OK, claimedFirstRes.getStatusCode());
        var first = (DeliveryService.Delivery)claimedFirstRes.getBody();
        assertNotNull(first);
        assertEquals("MOBILE", first.channel());
        assertEquals("NEED_APPROVAL", first.outcome());
        assertEquals("mobile:approval:ses-42", first.target());
        assertEquals("SENDING", first.state());
        assertFalse(first.lease().isBlank());

        // 回执确认后标记 DELIVERED
        controller.receipt(first.id(), new DeliveryService.Receipt(first.lease(), true, ""));
        assertEquals("DELIVERED", service.get(first.id()).state());

        // 领取第二条（任务完成），验证租约过期后旧租约回执被拒绝，并可被重新领取确认
        var claimedSecondRes = controller.claimMobile();
        assertEquals(HttpStatus.OK, claimedSecondRes.getStatusCode());
        var second = (DeliveryService.Delivery)claimedSecondRes.getBody();
        assertNotNull(second);
        assertEquals("COMPLETED", second.outcome());
        assertEquals("mobile:completed:ses-42", second.target());

        // 租约过期瞬间拒绝旧回执
        clock.now = second.nextAt();
        assertThrows(IllegalStateException.class,
            () -> controller.receipt(second.id(), new DeliveryService.Receipt(second.lease(), true, "")));

        // 手机重连后重新领取获得新租约，再确认送达
        var reclaimed = service.claim(DeliveryChannel.MOBILE);
        assertNotNull(reclaimed);
        assertEquals(second.id(), reclaimed.id());
        assertNotEquals(second.lease(), reclaimed.lease());
        controller.receipt(reclaimed.id(), new DeliveryService.Receipt(reclaimed.lease(), true, ""));
        assertEquals("DELIVERED", service.get(reclaimed.id()).state());

        // 全部送达后无更多可领取项，返回 204
        assertEquals(HttpStatus.NO_CONTENT, controller.claimMobile().getStatusCode());
    }

    @Test
    void explicitMobileSettingIntegratesCollectAndDisableCancelsOpenMobileAlerts() {
        var enabledSettings = service.configure(0, false, "https://example.com/hook", true);
        assertEquals(Boolean.TRUE, enabledSettings.mobile());

        clock.now = clock.now.plusSeconds(1);
        var resultItem = new ResultInboxService.Item("run-mobile-1", "v1", "ses-9", "夜间回归完成", "CHAT", "COMPLETED",
            "全部通过", clock.instant(), "run-mobile-1", null, false, false, List.of(), List.of(), List.of(), null);
        when(results.deliveryItems(any(Instant.class))).thenReturn(List.of(resultItem));
        service.collect();

        var mobileDelivery = service.claim(DeliveryChannel.MOBILE);
        assertNotNull(mobileDelivery);
        assertEquals("MOBILE", mobileDelivery.channel());
        assertEquals("mobile:completed:ses-9", mobileDelivery.target());

        // Webhook 投递仍禁止通过客户端 receipt 接口手动确认
        var webhookDelivery = service.claim(DeliveryChannel.WEBHOOK);
        assertNotNull(webhookDelivery);
        assertThrows(IllegalArgumentException.class, () -> controller.receipt(webhookDelivery.id(),
            new DeliveryService.Receipt(webhookDelivery.lease(), true, "")));

        // 显式关闭移动端通知后，未投递的移动端通知取消且新提醒不再入队
        assertTrue(service.enqueueMobileAlert("approval:pending-cancel", "approval", "待取消审批", "摘要", "ses-9"));
        var disabled = service.configure(enabledSettings.version(), false, "", false);
        assertEquals(Boolean.FALSE, disabled.mobile());
        assertFalse(service.enqueueMobileAlert("completed:after-disable", "completed", "关闭后通知", "摘要", "ses-9"));
        assertNull(service.claim(DeliveryChannel.MOBILE));
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
