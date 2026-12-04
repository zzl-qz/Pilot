package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.testing.ScriptedModel;
import com.pilot.core.tool.ToolRegistry;

class ToolImageLoopTest {
    private final List<SessionEvent> events = new ArrayList<>();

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
}
