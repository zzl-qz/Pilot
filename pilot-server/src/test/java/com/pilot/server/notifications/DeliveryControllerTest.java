package com.pilot.server.notifications;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.pilot.server.results.ResultInboxService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class DeliveryControllerTest {

    @TempDir
    Path root;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final MutableClock clock = new MutableClock();
    private AutomationStore store;
    private ResultInboxService results;
    private DeliveryService service;
    private DeliveryController controller;

    private static final DeliveryService.HostResolver TEST_RESOLVER = host -> switch (host) {
        case "example.com", "hooks.slack.com", "hooks.example.com", "open.feishu.cn", "oapi.dingtalk.com" ->
            new InetAddress[] {InetAddress.getByName("93.184.216.34")};
        case "rebind.example" -> new InetAddress[] {InetAddress.getByName("127.0.0.1")};
        default -> throw new UnknownHostException(host);
    };

    @BeforeEach
    void setup() {
        store = new AutomationStore(new SqliteStore(root.resolve("controller-deliveries.db")));
        results = mock(ResultInboxService.class);
        when(results.deliveryItems(any(Instant.class))).thenReturn(List.of());
        service = new DeliveryService(store, mapper, results, clock, (target, id, payload) -> 204, TEST_RESOLVER);
        controller = new DeliveryController(service);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.close();
        }
    }

    @Test
    void constructorsAndInputsRejectNullArgumentsWithChineseMessages() {
        IllegalArgumentException ctrlEx =
            assertThrows(IllegalArgumentException.class, () -> new DeliveryController(null));
        assertTrue(ctrlEx.getMessage().contains("DeliveryService 不能为空"));

        assertThrows(IllegalArgumentException.class,
            () -> new DeliveryService(null, mapper, results, clock, (t, id, body) -> 204));
        assertThrows(IllegalArgumentException.class,
            () -> new DeliveryService(store, null, results, clock, (t, id, body) -> 204));
        assertThrows(IllegalArgumentException.class,
            () -> new DeliveryService(store, mapper, null, clock, (t, id, body) -> 204));
        assertThrows(IllegalArgumentException.class,
            () -> new DeliveryService(store, mapper, results, null, (t, id, body) -> 204));
        assertThrows(IllegalArgumentException.class,
            () -> new DeliveryService(store, mapper, results, clock, null));
        assertThrows(IllegalArgumentException.class, () -> new DeliveryOutboxStore(null, mapper));
        assertThrows(IllegalArgumentException.class, () -> new DeliveryOutboxStore(store, null));
        assertThrows(IllegalArgumentException.class, () -> controller.settings(null));
        assertThrows(IllegalArgumentException.class, () -> controller.retry("missing", null));
        assertThrows(IllegalArgumentException.class, () -> service.claim(null));
        assertThrows(IllegalArgumentException.class, () -> service.send(null));
    }

    @Test
    void settingsListClaimReceiptAndRetryEndpointsWorkEndToEnd() {
        assertEquals(HttpStatus.NO_CONTENT, controller.claim().getStatusCode());
        assertEquals(HttpStatus.NO_CONTENT, controller.claimMobile().getStatusCode());

        DeliveryService.Settings updated = (DeliveryService.Settings)controller
            .settings(new DeliveryController.Settings(0, true, "https://hooks.slack.com/services/T1/B2/SECRET"));
        assertEquals(1, updated.version());
        assertTrue(updated.desktop());
        assertEquals("https://hooks.slack.com/services/***", updated.webhookUrl());
        assertEquals(updated, controller.settings());

        assertTrue(service.notifyAttention("evt-1", "需人工确认", "请查看变更", "NEED_INPUT"));
        List<?> listed = (List<?>)controller.list();
        assertEquals(2, listed.size());

        ResponseEntity<?> claimedRes = controller.claim();
        assertEquals(HttpStatus.OK, claimedRes.getStatusCode());
        DeliveryService.Delivery claimed = (DeliveryService.Delivery)claimedRes.getBody();
        assertNotNull(claimed);
        assertEquals("DESKTOP", claimed.channel());

        controller.receipt(claimed.id(), new DeliveryService.Receipt(claimed.lease(), false, "弹窗失败"));
        DeliveryService.Delivery retrying = service.get(claimed.id());
        assertEquals("RETRY", retrying.state());

        controller.retry(retrying.id(), new DeliveryController.Retry(retrying.version()));
        assertEquals("PENDING", service.get(retrying.id()).state());
    }

    @Test
    void outboxPreservesRealWebhookTargetAndHandlesLeaseExpiryAndBusinessErrors() {
        for (String blocked : List.of("http://127.0.0.1/hook", "http://localhost/hook", "http://rebind.example/hook",
            "file:///etc/passwd")) {
            assertThrows(IllegalArgumentException.class, () -> service.configure(0, false, blocked));
        }

        AtomicReference<String> body = new AtomicReference<>("{\"code\":19024,\"msg\":\"keyword mismatch\"}");
        AtomicInteger sends = new AtomicInteger();
        service.close();
        service = new DeliveryService(store, mapper, results, clock, new DeliveryService.Sender() {
            @Override
            public int send(String target, String id, String payload) {
                return 200;
            }

            @Override
            public DeliveryService.SendResult sendDetailed(String target, String id, String payload) {
                sends.incrementAndGet();
                return new DeliveryService.SendResult(200, body.get());
            }
        }, TEST_RESOLVER);

        DeliveryService.Settings saved =
            service.configure(0, false, "https://open.feishu.cn/open-apis/bot/v2/hook/secret-token");
        assertEquals("https://open.feishu.cn/open-apis/bot/v2/hook/***", saved.webhookUrl());
        DeliveryService.Settings kept = service.configure(saved.version(), false, saved.webhookUrl());
        assertEquals(saved.webhookUrl(), kept.webhookUrl());

        assertTrue(service.notifyAttention("evt-feishu", "告警", "业务返回异常", "NEED_INPUT"));
        DeliveryService.Delivery first = service.claim(DeliveryChannel.WEBHOOK);
        assertNotNull(first);
        assertEquals("https://open.feishu.cn/open-apis/bot/v2/hook/secret-token", first.target());

        service.send(first);
        DeliveryService.Delivery afterBizErr = service.get(first.id());
        assertEquals("RETRY", afterBizErr.state());
        assertTrue(afterBizErr.error().contains("19024"));

        clock.now = afterBizErr.nextAt();
        body.set("{\"code\":0,\"msg\":\"ok\"}");
        DeliveryService.Delivery second = service.claim(DeliveryChannel.WEBHOOK);
        assertNotNull(second);
        service.send(second);
        assertEquals("DELIVERED", service.get(second.id()).state());
        assertEquals(2, sends.get());

        // 领取后更改目标地址，旧任务在 prepareSend 阶段被取消，不会发往旧地址
        assertTrue(service.notifyAttention("evt-cancel", "待取消", "渠道变更", "NEED_INPUT"));
        DeliveryService.Delivery stale = service.claim(DeliveryChannel.WEBHOOK);
        assertNotNull(stale);
        service.configure(kept.version(), false, "https://example.com/new-hook");
        service.send(stale);
        assertEquals("CANCELLED", service.get(stale.id()).state());
        assertEquals(2, sends.get());
    }

    @Test
    void webhookSupportScrubsSensitivePartsAndValidatesProviderBodies() {
        assertEquals("", DeliveryWebhookSupport.scrubWebhook(" "));
        assertEquals("https://user:***@example.com/webhooks/***?token=***",
            DeliveryWebhookSupport.scrubWebhook("https://user:pass@example.com/webhooks/a/b?token=secret"));
        assertEquals("[REDACTED]", DeliveryWebhookSupport.scrubWebhook("http://bad host/path"));

        assertNull(DeliveryWebhookSupport.webhookResponseError(mapper, "https://example.com/hook", "not-json"));
        assertTrue(DeliveryWebhookSupport.webhookResponseError(mapper, "https://open.feishu.cn/hook", " ")
            .contains("响应为空"));
        assertTrue(DeliveryWebhookSupport.webhookResponseError(mapper, "https://open.feishu.cn/hook", "[1,2]")
            .contains("不是有效 JSON 对象"));
        assertTrue(DeliveryWebhookSupport.webhookResponseError(mapper, "https://open.feishu.cn/hook", "{bad")
            .contains("JSON 解析失败"));
        assertTrue(DeliveryWebhookSupport.webhookResponseError(mapper, "https://open.feishu.cn/hook", "{}")
            .contains("缺少状态码"));
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-24T08:00:00Z");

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
