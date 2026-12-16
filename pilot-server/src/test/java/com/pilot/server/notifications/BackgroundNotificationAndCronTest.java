package com.pilot.server.notifications;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.server.interaction.InteractionHub;
import com.pilot.server.results.ResultInboxService;
import com.pilot.server.schedule.RecurringScheduleService;
import com.pilot.server.schedule.ScheduleService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class BackgroundNotificationAndCronTest {
    @TempDir
    Path root;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-10T01:00:00Z"), ZoneOffset.UTC);
    private AutomationStore store;
    private DeliveryService deliveryService;
    private InteractionHub interactionHub;
    private final List<String> sentPayloads = new ArrayList<>();

    @BeforeEach
    void setup() {
        store = new AutomationStore(new SqliteStore(root.resolve("automation.db")));
        ResultInboxService results = mock(ResultInboxService.class);
        when(results.deliveryItems(any(Instant.class))).thenReturn(List.of());
        DeliveryService.HostResolver resolver = host -> new InetAddress[] {InetAddress.getByName("93.184.216.34")};
        deliveryService = new DeliveryService(store, mapper, results, clock, (target, id, payload) -> {
            sentPayloads.add(payload);
            return 200;
        }, resolver);
    }

    @AfterEach
    void tearDown() {
        if (interactionHub != null) {
            interactionHub.shutdown();
        }
        if (deliveryService != null) {
            deliveryService.close();
        }
    }

    @Test
    void headlessApprovalQuestionAndHandoffPushToOutboxWithoutSseSubscribers() {
        deliveryService.configure(0, true, "https://open.feishu.cn/open-apis/bot/v2/hook/demo-token");
        SessionService sessions = new SessionService(clock);
        String sessionId = sessions.createSession("每日回归任务", root.toString()).id();
        InMemoryApprovalBroker approvals = new InMemoryApprovalBroker(Duration.ofMinutes(5), clock);
        QuestionBroker questions = new QuestionBroker(clock);
        interactionHub = new InteractionHub(approvals, questions, sessions, mapper);
        interactionHub.setDeliveryService(deliveryService);

        // 零 SSE 订阅者（无头后台模式）下发起审批与提问，应立即写入桌面与 Webhook 双通道通知队列
        approvals.register(sessionId, "call-approve-1", "edit_file", "修改 .env", Map.of("path", ".env"));
        interactionHub.broadcastSnapshot(); // 重复快照不得产生重复投递
        questions.register("call-ask-1", sessionId, "是否发布到预发环境？", List.of("发布", "仅生成报告"), Duration.ofMinutes(5));
        interactionHub.publishRunAttention(sessionId, "run-bg-1", "handoff", "HANDOFF", null, "等待人工确认生产凭据");
        // done 留给 ResultInboxService 统一收集，不在此重复写入
        interactionHub.publishRunAttention(sessionId, "run-bg-2", "done", "COMPLETED", null, "已完成");

        var deliveries = deliveryService.list();
        assertEquals(6, deliveries.size(), "3 类需介入事件 x (桌面 + Webhook) 应恰好写入 6 条幂等通知");
        assertTrue(deliveries.stream().anyMatch(
            d -> "NEED_APPROVAL".equals(d.outcome()) && d.title().contains("需要审批") && d.summary().contains(".env")));
        assertTrue(deliveries.stream().anyMatch(
            d -> "NEED_INPUT".equals(d.outcome()) && d.title().contains("需要输入") && d.summary().contains("发布 / 仅生成报告")));
        assertTrue(deliveries.stream().anyMatch(
            d -> "HANDOFF".equals(d.outcome()) && d.title().contains("需要介入") && d.summary().contains("生产凭据")));

        // 校验 Webhook 投递时自动适配飞书文本协议
        var claimed = deliveryService.claim(DeliveryChannel.WEBHOOK);
        assertNotNull(claimed);
        deliveryService.send(claimed);
        assertEquals(1, sentPayloads.size());
        var tree = mapper.readTree(sentPayloads.getFirst());
        assertEquals("text", tree.get("msg_type").asText());
        assertTrue(tree.get("content").get("text").asText().contains("[Pilot]"));
    }

    @Test
    void webhookPayloadAdaptsFeishuDingTalkSlackDiscordAndGenericJson() {
        Instant now = clock.instant();
        var feishu = new DeliveryService.Delivery("id-1", 1, "r-1", "v1", "WEBHOOK",
            "https://open.feishu.cn/open-apis/bot/v2/hook/abc", "每日巡检", "测试全部通过", "PENDING", 0, now, "", "", now,
            "COMPLETED");
        var dingTalk = new DeliveryService.Delivery("id-2", 1, "r-2", "v1", "WEBHOOK",
            "https://oapi.dingtalk.com/robot/send?access_token=abc", "每日巡检", "发现 1 个警告", "PENDING", 0, now, "", "", now,
            "NEED_INPUT");
        var slack = new DeliveryService.Delivery("id-3", 1, "r-3", "v1", "WEBHOOK",
            "https://hooks.slack.com/services/T00/B00/XXX", "PR 草稿完成", "共改动 4 个文件", "PENDING", 0, now, "", "", now,
            "COMPLETED");
        var discord = new DeliveryService.Delivery("id-4", 1, "r-4", "v1", "WEBHOOK",
            "https://discord.com/api/webhooks/12345/secret", "夜间回归", "全部通过", "PENDING", 0, now, "", "", now,
            "COMPLETED");
        var generic = new DeliveryService.Delivery("id-5", 1, "r-5", "v1", "WEBHOOK", "https://example.com/hook",
            "通用回调", "摘要", "PENDING", 0, now, "", "", now, "COMPLETED");

        var feishuJson = mapper.readTree(deliveryService.formatWebhookPayload(feishu));
        assertEquals("text", feishuJson.get("msg_type").asText());
        assertTrue(feishuJson.get("content").get("text").asText().contains("每日巡检"));

        var dingJson = mapper.readTree(deliveryService.formatWebhookPayload(dingTalk));
        assertEquals("text", dingJson.get("msgtype").asText());
        assertTrue(dingJson.get("text").get("content").asText().contains("发现 1 个警告"));

        var slackJson = mapper.readTree(deliveryService.formatWebhookPayload(slack));
        assertTrue(slackJson.get("text").asText().contains("*PR 草稿完成*"));

        var discordJson = mapper.readTree(deliveryService.formatWebhookPayload(discord));
        assertTrue(discordJson.get("content").asText().contains("**夜间回归**"));

        var genericJson = mapper.readTree(deliveryService.formatWebhookPayload(generic));
        assertEquals("r-5", genericJson.get("resultId").asText());
        assertEquals("COMPLETED", genericJson.get("state").asText());
    }

    @Test
    void standaloneWorkspaceCronTemplatesAndInPlaceUpdateWorkEndToEnd() {
        SessionService sessions = new SessionService(clock);
        ScheduleService scheduleService = mock(ScheduleService.class);
        RecurringScheduleService recurring =
            new RecurringScheduleService(store, mapper, scheduleService, sessions, clock);

        var starters = recurring.starterTemplates();
        assertEquals(4, starters.size());
        assertTrue(starters.stream().anyMatch(t -> "multi-session-patrol".equals(t.id())));
        var triage = starters.stream().filter(t -> "daily-issue-triage".equals(t.id())).findFirst().orElseThrow();

        // 不依赖预先存在的会话，直接指定工作区与 5 段 cron 即可创建周期任务并自动推导首次触发时刻
        var task = new ScheduleService.Create(triage.name(), "", triage.prompt(), null, "Asia/Shanghai", null, null,
            false, triage.isolated(), triage.requireResearch());
        var created = recurring
            .create(new RecurringScheduleService.Create(task, triage.cron(), triage.misfire(), root.toString()));

        assertNotNull(created.task().sourceSessionId());
        assertFalse(created.task().sourceSessionId().isBlank());
        assertEquals(root.toString(), created.sourceWorkspace());
        assertEquals("0 0 9 * * 1-5", created.cron());
        assertTrue(created.nextAt().isAfter(clock.instant()));

        // 原地更新周期表达式与任务目标，并校验乐观锁版本
        var updatedTask = new ScheduleService.Create("每日 Issue 分拣 v2", "", "更新后的巡检指令", null, "Asia/Shanghai", null,
            null, false, true, false);
        var updated = recurring.update(created.id(), created.version(),
            new RecurringScheduleService.Create(updatedTask, "30 10 * * 1-5", "ONCE", null));
        assertEquals(created.version() + 1, updated.version());
        assertEquals("0 30 10 * * 1-5", updated.cron());
        assertEquals("ONCE", updated.misfire());
        assertEquals(created.task().sourceSessionId(), updated.task().sourceSessionId());

        assertThrows(IllegalStateException.class, () -> recurring.update(created.id(), created.version(),
            new RecurringScheduleService.Create(updatedTask, "0 11 * * 1-5", "SKIP", null)));

        // 更新时传入相同 workspace 复用原会话；传入新 workspace 则持久化新工作区并绑定匹配会话
        var sameWorkspace = recurring.update(updated.id(), updated.version(),
            new RecurringScheduleService.Create(updatedTask, "30 10 * * 1-5", "ONCE", root.toString()));
        assertEquals(updated.task().sourceSessionId(), sameWorkspace.task().sourceSessionId());
        assertEquals(root.toString(), sameWorkspace.sourceWorkspace());

        String nextWorkspace = root.resolve("next-repo").toString();
        var moved = recurring.update(sameWorkspace.id(), sameWorkspace.version(),
            new RecurringScheduleService.Create(updatedTask, "45 10 * * 1-5", "SKIP", nextWorkspace));
        assertEquals(nextWorkspace, moved.sourceWorkspace());
        assertEquals(nextWorkspace, recurring.get(moved.id()).sourceWorkspace());
        assertNotEquals(sameWorkspace.task().sourceSessionId(), moved.task().sourceSessionId());
        assertEquals(nextWorkspace, sessions.find(moved.task().sourceSessionId()).orElseThrow().workspace());
        assertEquals(root.toString(), sessions.find(sameWorkspace.task().sourceSessionId()).orElseThrow().workspace());
    }
}
