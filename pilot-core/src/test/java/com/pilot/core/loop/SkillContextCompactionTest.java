package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

class SkillContextCompactionTest {

    @Test
    void skillActivationMessageIsExcludedFromUserRequestsAndPinnedAsActiveSkill() {
        String hugeBody = "详细规范正文。".repeat(2_000);
        String activation = Message.SKILL_ACTIVATION_PREFIX + "can_stu，以下是该技能的指引。）\n\n" + hugeBody;
        assertTrue(Message.isInternalUserText(activation));

        List<Message> messages = List.of(Message.system("sys"), Message.user(activation), Message.user("帮我画一个架构图"),
            Message.assistant("好的", List.of()));

        String pins = ContextPins.capture(messages, messages.size(), "sha");
        assertTrue(pins.contains("帮我画一个架构图"), pins);
        assertFalse(pins.contains("详细规范正文"), "技能正文不应挤入 user_requests");
        assertTrue(pins.contains("\"active_skills\":[\"can_stu\"]"), pins);

        // 二次压缩解包时仍保留 active_skills
        List<Message> secondPass = List.of(Message.system("sys"),
            Message.user("[上下文交接摘要（自动生成，已折叠 3 条较早消息）]\n摘要" + pins), Message.user("补充一个节点"));
        String pins2 = ContextPins.capture(secondPass, secondPass.size(), "sha2");
        assertTrue(pins2.contains("\"active_skills\":[\"can_stu\"]"), pins2);
    }

    @Test
    void useSkillOutputSurvivesStage1PruneAndStage2TruncateAndIsRecordedInPins() {
        String skillBody = "技能执行步骤：\n" + "步骤详情内容。".repeat(2_000);
        String readBody = "普通代码文件内容\n".repeat(1_500);
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("sys"));
        messages.add(Message.user("按技能执行任务"));
        messages.add(
            Message.assistant("", List.of(new ToolCall("c1", ToolNames.USE_SKILL, Map.of("name", "code_review")))));
        messages.add(Message.tool("c1", skillBody));
        messages
            .add(Message.assistant("", List.of(new ToolCall("c2", ToolNames.READ_FILE, Map.of("path", "src/A.java")))));
        messages.add(Message.tool("c2", readBody));
        messages.add(Message.assistant("继续", List.of()));

        int pruned = ContextCompactor.pruneToolOutputs(messages, 100, 100, messages.size());
        assertEquals(1, pruned, "只应清理普通 read_file 输出，不应清理 use_skill");
        assertEquals(skillBody, messages.get(3).content(), "use_skill 全文应完整保留");
        assertTrue(messages.get(5).content().startsWith("[旧工具输出已清理"));

        int truncated = ContextCompactor.truncateLongToolOutputs(messages, messages.size());
        assertEquals(0, truncated, "use_skill 输出不应被第二层首尾截断");
        assertEquals(skillBody, messages.get(3).content());

        String pins = ContextPins.capture(messages, messages.size(), "sha");
        assertTrue(pins.contains("\"active_skills\":[\"code_review\"]"), pins);
    }
}
