package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.testing.ScriptedModel;
import com.pilot.core.tool.ToolRegistry;

class ToolImageLoopTest {
    private final List<SessionEvent> events = new ArrayList<>();

    @Test
    void skipsAlreadyRemovedToolImagesAndKeepsNonImageAttachmentsRecoverable() {
        var old = new Attachment("before.png", "image/png", "artifacts/before.png");
        var file = new Attachment("report.pdf", "application/pdf", "artifacts/report.pdf");
        var placeholder = Message.toolImages("旧图已转为引用", List.of());
        var history = new ArrayList<>(
            List.of(Message.system("sys"), placeholder, Message.user("历史对照", List.of(file, old), List.of(1))));
        var fitter = new LoopContextFitter(ScriptedModel.of(), new ToolRegistry(),
            new AgentLoop.Config(4, 3, "sys", List::of, 2_000, false), null, new AtomicBoolean(),
            new LoopContextFitter.Callbacks(() -> null, () -> "", (messages, guidance) -> messages));
        fitter.markObserved(history.size());
        fitter.setRunStartIndex(history.size());
        fitter.fitHistoryToInputBudget(history, events::add, null);

        assertEquals(placeholder, history.get(1));
        assertEquals(List.of(file), history.getLast().attachments());
        assertTrue(history.getLast().imagePositions().isEmpty());
        assertTrue(history.getLast().content().contains(old.path()));
        assertTrue(fitter.assessBudget(history).fits());
    }

    @Test
    void serverOverflowCanRecoverByReducingOnlyHistoricalImageTokens() {
        var old = new Attachment("before.png", "image/png", "artifacts/before.png");
        var current = new Attachment("after.png", "image/png", "artifacts/after.png");
        var client = ScriptedModel.of()
            .thenError(new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "context_length_exceeded"))
            .thenText("已核对");
        var loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "sys", List::of, 20_000, false));
        var result = loop.run("核对新版", List.of(current), List.of(2), List.of(Message.user("旧版", List.of(old))),
            events::add, ignored -> {
            });

        assertEquals(null, result.failureCode());
        assertEquals(2, client.callCount());
        var retried = client.requests().getLast();
        assertTrue(retried.get(1).attachments().isEmpty());
        assertTrue(retried.get(1).content().contains(old.path()));
        assertEquals(Message.user("核对新版", List.of(current), List.of(2)), retried.getLast());
    }

    @Test
    void resumeAfterAnOverflowCannotDiscardAnUnseenImageAndClaimSuccess() {
        var image = new Attachment("required.png", "image/png", "artifacts/required.png");
        var pending = Message.user("核对新版", List.of(image), List.of(2));
        var client = ScriptedModel.of()
            .thenError(new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "context_length_exceeded"))
            .thenText("已核对");
        var loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "sys", List::of, 20_000, false));
        var result = loop.resume(List.of(pending, Message.user("继续")), events::add, ignored -> {
        });

        assertTrue(RunFailureCode.CONTEXT_TOO_LARGE.is(result.failureCode()));
        assertEquals(1, client.callCount());
        assertTrue(result.conversation().contains(pending));
    }

    @Test
    void resumeCanShrinkObservedHistoryAndRetryWithTheWholePendingBatch() {
        var image = new Attachment("page.png", "image/png", "artifacts/page.png");
        var correction = Message.user("a".repeat(2_000) + "。更正：仅核对界面。" + "b".repeat(2_000));
        var pending = Message.user("看新版", List.of(image), List.of(1));
        var history = List.of(Message.assistant("x".repeat(3_000), List.of()), correction, pending);
        var client = ScriptedModel.of()
            .thenError(new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "context_length_exceeded"))
            .thenText("已核对");
        var loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "sys", List::of, 20_000, false));
        var result = loop.resume(history, events::add, ignored -> {
        });

        assertEquals(null, result.failureCode());
        assertEquals(2, client.callCount());
        var retried = client.requests().getLast();
        assertTrue(retried.get(1).content().length() < 3_000);
        assertEquals(List.of(correction, pending), retried.subList(2, 4));
    }

    @Test
    void previousServerOverflowDoesNotShrinkTheNextIndependentImageRequest() {
        var image = new Attachment("page.png", "image/png", "artifacts/page.png");
        var client = ScriptedModel.of()
            .thenError(new ModelClientException(ModelFailureKind.CONTEXT_OVERFLOW, "context_length_exceeded"))
            .thenText("已恢复").thenText("看到了页面");
        var loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "sys", List::of, 20_000, false));
        var first = loop.run("继续", List.of(Message.assistant("x".repeat(1_800), List.of())), events::add);
        assertEquals(null, first.failureCode());

        var second = loop.run("核对页面", List.of(image), List.of(), events::add, ignored -> {
        });
        assertEquals(null, second.failureCode());
        assertEquals(List.of(image), client.requests().getLast().getLast().attachments());
    }

    @Test
    void cannotClaimToHaveInspectedANewImageThatDidNotFitEvenOnce() {
        var image = new Attachment("required.png", "image/png", "artifacts/required.png");
        var client = ScriptedModel.of().thenText("看完了");
        var loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "sys", List::of, 1_000, false));
        var result = loop.run("解释这张图", List.of(image), List.of(), events::add, ignored -> {
        });

        assertEquals(0, client.callCount());
        assertTrue(RunFailureCode.CONTEXT_TOO_LARGE.is(result.failureCode()));
        assertTrue(result.conversation().stream().anyMatch(message -> message.attachments().contains(image)));
    }

    @Test
    void toolImagesArriveAsOneUserMessageAfterAllToolResults() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.image("screenshot_a", "/tmp/a.png"));
        registry.register(FakeTool.image("screenshot_b", "/tmp/b.png"));
        ScriptedModel client = ScriptedModel.of()
            .thenToolCalls(new ToolCall("c1", "screenshot_a", Map.of()), new ToolCall("c2", "screenshot_b", Map.of()))
            .thenText("看到了。");
        AgentLoop loop = new AgentLoop(client, registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(8, 3, "测试"));

        loop.run("截图", List.of(), events::add);

        List<Message> second = client.requests().get(1);
        int size = second.size();
        Message images = second.get(size - 1);
        assertTrue(images.isToolImages());
        assertEquals("user", images.role());
        assertEquals(2, images.attachments().size());
        assertEquals("tool", second.get(size - 2).role());
        assertEquals("tool", second.get(size - 3).role());
        assertTrue(second.get(size - 4).hasToolCalls());
        // tool 消息本身只有文本：图片绝不夹进 tool 角色里。
        assertTrue(second.get(size - 2).attachments().isEmpty());
        assertTrue(images.content().contains("screenshot_a(c1)") && images.content().contains("screenshot_b(c2)"));
    }

    @Test
    void staleToolImagesAreReplacedByPlaceholders() {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("sys"));
        for (int i = 0; i < 5; i++) {
            messages.add(Message.toolImages("shot " + i,
                List.of(new Attachment("s" + i + ".png", "image/png", "/tmp/s" + i + ".png"))));
            messages.add(Message.assistant("ok " + i, List.of()));
        }

        int dropped = ContextCompactor.dropStaleToolImages(messages, 2);

        assertEquals(3, dropped);
        List<Message> remaining = messages.stream().filter(m -> !m.attachments().isEmpty()).toList();
        assertEquals(2, remaining.size());
        assertEquals("s3.png", remaining.get(0).attachments().getFirst().name());
        assertEquals("s4.png", remaining.get(1).attachments().getFirst().name());
        Message oldest = messages.get(1);
        assertTrue(oldest.content().startsWith(Message.TOOL_IMAGE_MARKER), oldest.content());
        assertTrue(oldest.content().contains("/tmp/s0.png"), oldest.content());
        assertTrue(oldest.content().contains("read_file"), oldest.content());
        assertTrue(oldest.attachments().isEmpty());
        // 再次执行是幂等的。
        assertEquals(0, ContextCompactor.dropStaleToolImages(messages, 2));
    }

    @Test
    void unavailableToolIsHiddenFromTheModelAndRefusedWithAReason() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.image("screenshot_a", "/tmp/a.png"));
        registry.register(FakeTool.unavailable("browser", "未检测到 Chrome"));
        ScriptedModel client =
            ScriptedModel.of().thenToolCall("c1", "browser", Map.of("action", "snapshot")).thenText("好吧。");
        AgentLoop loop = new AgentLoop(client, registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(8, 3, "测试"));

        loop.run("看看页面", List.of(), events::add);

        assertEquals(List.of("screenshot_a"),
            client.toolDefinitions().get(0).stream().map(ToolDefinition::name).toList());
        Message toolMessage = client.requests().get(1).getLast();
        assertEquals("tool", toolMessage.role());
        assertTrue(toolMessage.content().startsWith("ERROR: 工具 browser 当前不可用：未检测到 Chrome"), toolMessage.content());
        assertFalse(client.requests().get(1).stream().anyMatch(Message::isToolImages));
    }

    @Test
    void recoversFromServerInvalidImage400ByStrippingTargetedMessageAndRetrying() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.image("screenshot_a", "/tmp/shot_a.png"));
        ScriptedModel client = ScriptedModel.of().thenToolCall("c1", "screenshot_a", Map.of())
            .thenError(ModelClientException.httpError(ModelFailureKind.INVALID_IMAGE, 400, -1L,
                "模型接口返回 HTTP 400：{\"error\":{\"message\":\".messages[4].content[1]: You have uploaded an invalid image. The image data is corrupted or truncated and could not be decoded.\"}}"))
            .thenText("已去掉异常截图并完成分析。");
        AgentLoop loop = new AgentLoop(client, registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(8, 3, "测试"));
        List<Attachment> userImages = List.of(new Attachment("user.png", "image/png", "/tmp/user.png"));

        AgentLoop.Result result = loop.run("对比这两张图", userImages, List.of(), events::add, ignored -> {
        });

        assertEquals(null, result.failureCode());
        assertEquals("已去掉异常截图并完成分析。", result.finalText());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("移除损坏图片")));
        List<Message> retried = client.requests().get(2);
        assertTrue(retried.get(1).attachments().stream().anyMatch(a -> "user.png".equals(a.name())),
            "精确定位第 4 条消息时不应误伤第 1 条用户附图");
        assertTrue(retried.get(4).attachments().isEmpty(), "被服务端拒绝的图片消息应已被清理");
        assertTrue(retried.get(4).content().contains("图片因模型接口无法解码已移除"));
    }

    @Test
    void twoConsecutiveInvalidImage400StripsAllRemainingImagesAndRecovers() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.image("screenshot_a", "/tmp/shot_a.png"));
        ModelClientException invalidErr = ModelClientException.httpError(ModelFailureKind.INVALID_IMAGE, 400, -1L,
            ".messages[4].content[1]: You have uploaded an invalid image. The image data is corrupted or truncated and could not be decoded.");
        ScriptedModel client = ScriptedModel.of().thenToolCall("c1", "screenshot_a", Map.of()).thenError(invalidErr)
            .thenError(invalidErr).thenText("全部问题图片移除后已正常恢复。");
        AgentLoop loop = new AgentLoop(client, registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(8, 3, "测试"));
        List<Attachment> userImages = List.of(new Attachment("user.png", "image/png", "/tmp/user.png"));

        AgentLoop.Result result = loop.run("检查页面", userImages, List.of(), events::add, ignored -> {
        });

        assertEquals(null, result.failureCode());
        assertEquals("全部问题图片移除后已正常恢复。", result.finalText());
        List<Message> finalRequest = client.requests().get(3);
        assertFalse(finalRequest.stream().anyMatch(m -> m.attachments().stream().anyMatch(Attachment::image)),
            "第二次仍报图片 400 时应兜底清掉全部残留图片附件");
    }

    @Test
    void invalidImage400WithoutImagesFailsImmediatelyInsteadOfRetrying(@TempDir Path unused) {
        ScriptedModel client = ScriptedModel.of().thenError(ModelClientException
            .httpError(ModelFailureKind.INVALID_IMAGE, 400, -1L, "invalid image could not be decoded"));
        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "测试"));

        AgentLoop.Result result = loop.run("纯文本请求", List.of(), events::add);

        assertTrue(RunFailureCode.MODEL_ERROR.is(result.failureCode()), String.valueOf(result.failureCode()));
        assertEquals(1, client.requests().size());
    }

    @Test
    void retriesOnlyTheRejectedImagePartAndKeepsTheOtherImageInPlace() {
        ScriptedModel client =
            ScriptedModel.of().thenError(ModelClientException.httpError(ModelFailureKind.INVALID_IMAGE, 400, -1L,
                "messages[1].content[3]: invalid image could not be decoded")).thenText("只收到了第一张图。");
        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "测试"));
        var first = new Attachment("first.jpg", "image/jpeg", "first.jpg");
        var second = new Attachment("second.jpg", "image/jpeg", "second.jpg");
        var result = loop.run("甲乙丙", List.of(first, second), List.of(1, 2), List.of(), events::add, ignored -> {
        });
        assertEquals(null, result.failureCode());
        Message retried = client.requests().get(1).get(1);
        assertEquals(List.of(first), retried.attachments());
        assertEquals(List.of(1), retried.imagePositions());
        assertTrue(retried.content().contains("second.jpg"));
        assertTrue(retried.content().contains("未看到"));
    }

    @Test
    void textOnlyRejectionDoesNotStripNewImagesInAnIndependentRun() {
        var client = ScriptedModel.of().thenError(ModelClientException.httpError(ModelFailureKind.INVALID_IMAGE, 400,
            -1L, "messages[1]: unknown variant `image_url`, expected `text`")).thenText("未看到图片。").thenText("已收到图片。");
        AgentLoop loop = new AgentLoop(client, new ToolRegistry(), new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(4, 3, "测试"));
        var image = new Attachment("shot.jpg", "image/jpeg", "shot.jpg");
        loop.run("检查图片", List.of(image), List.of(), events::add, ignored -> {
        });
        assertTrue(client.requests().get(1).get(1).content().contains("未看到"));
        loop.run("重新检查", List.of(image), List.of(), events::add, ignored -> {
        });
        assertEquals(List.of(image), client.requests().get(2).get(1).attachments());
    }

    @Test
    void textOnlyModelRejectionDegradesAllImagesImmediatelyAndSkipsImagesOnLaterTurns() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(FakeTool.image("screenshot_a", "/tmp/shot_a.jpg"));
        ScriptedModel client = ScriptedModel.of().thenError(ModelClientException.httpError(
            ModelFailureKind.INVALID_IMAGE, 400, -1L,
            "模型接口返回 HTTP 400：{\"error\":{\"message\":\"messages[1]: unknown variant `image_url`, expected `text`\"}}"))
            .thenToolCall("c1", "screenshot_a", Map.of()).thenText("已纯文本方式完成后续分析。");
        AgentLoop loop = new AgentLoop(client, registry, new PolicyPermissionGate(PermissionMode.READ_ONLY),
            new AgentLoop.Config(8, 3, "测试"));
        List<Attachment> userImages = List.of(new Attachment("u1.jpg", "image/jpeg", "/tmp/u1.jpg"),
            new Attachment("u2.jpg", "image/jpeg", "/tmp/u2.jpg"));

        AgentLoop.Result result = loop.run("检查这两张图", userImages, List.of(), events::add, ignored -> {
        });

        assertEquals(null, result.failureCode());
        assertEquals("已纯文本方式完成后续分析。", result.finalText());
        assertTrue(events.stream().anyMatch(e -> e instanceof RunContinued c && c.reason().contains("纯文本模式")));
        assertEquals(3, client.requests().size(), "仅首轮降级触发 1 次重试，后续工具出图前应提前按纯文本处理，不得再撞 400");

        List<Message> afterFirstRetry = client.requests().get(1);
        assertFalse(afterFirstRetry.stream().anyMatch(m -> m.attachments().stream().anyMatch(Attachment::image)),
            "纯文本拒收应在第一次重试就一次剥离全部图片");
        String userText = afterFirstRetry.get(1).content();
        assertTrue(userText.contains("当前模型不支持图片输入"), userText);
        assertTrue(userText.contains("/tmp/u1.jpg") && userText.contains("/tmp/u2.jpg"), userText);

        List<Message> afterToolTurn = client.requests().get(2);
        assertFalse(afterToolTurn.stream().anyMatch(m -> m.attachments().stream().anyMatch(Attachment::image)),
            "同一运行记住纯文本降级后，后续工具产出的新图片也不应再发给模型");
        assertTrue(afterToolTurn.stream().anyMatch(m -> m.content().contains("/tmp/shot_a.jpg")));
    }
}
