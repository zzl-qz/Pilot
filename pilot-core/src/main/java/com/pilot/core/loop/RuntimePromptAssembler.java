package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;

import com.pilot.core.message.Message;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单次请求尾部上下文装配器：追加 Cache-Safe 临时运行提示而不改写会话历史，
 * 也绝不追加 system 消息破坏 KV Cache 前缀
 */
public class RuntimePromptAssembler {

    /** 装配输入快照：防御性拷贝基础消息并把可选提示字段兜底为空串 */
    public record Input(List<Message> baseMessages, String runtimeGuidance, String phaseHint, String pathRules) {
        /** 拷贝列表并规范化空字符串，保证装配过程零副作用 */
        public Input {
            baseMessages = Copies.list(baseMessages);
            runtimeGuidance = Copies.text(runtimeGuidance);
            phaseHint = Copies.text(phaseHint);
            pathRules = Copies.text(pathRules);
        }
    }

    /** 把阶段提示、运行时引导、路径规则和检查点挂到基础消息尾部，原样保持前段前缀不动以保 KV Cache */
    public List<Message> assemble(Input input) {
        Checks.isNotNull(input, "输入参数不能为空");

        // 1. 收集本次需要挂尾的瞬态提示段，同时拆出可能内嵌的运行时检查点
        List<String> sections = new ArrayList<>(3);
        if (!input.phaseHint().isBlank()) {
            sections.add(input.phaseHint().strip());
        }
        String checkpoint = extractGuidance(sections, input.runtimeGuidance());
        if (!input.pathRules().isBlank()) {
            sections.add(input.pathRules().strip());
        }
        if (sections.isEmpty() && checkpoint.isEmpty()) {
            return input.baseMessages();
        }

        // 2. 在基础历史之后追加瞬态运行提示，最后单独追加检查点 user 消息（绝不动首条 system）
        List<Message> request = new ArrayList<>(input.baseMessages().size() + 2);
        request.addAll(input.baseMessages());
        if (!sections.isEmpty()) {
            request.add(Message.ephemeralRuntime(String.join("\n\n", sections)));
        }
        if (!checkpoint.isEmpty()) {
            // 运行时检查点保持以 RUNTIME_CHECKPOINT_MARKER 开头的瞬态 user 消息，兼顾缓存安全与协议识别
            request.add(Message.user(checkpoint));
        }
        return List.copyOf(request);
    }

    /** 拆分 runtimeGuidance：普通控制提示包上单次可见标头进 sections，检查点段落单独返回以便走 user 通道 */
    private static String extractGuidance(List<String> sections, String guidance) {
        String trimmed = guidance.strip();
        if (trimmed.isEmpty()) {
            return "";
        }

        // 1. 整段本身就是检查点：直接原样交由外层作为独立瞬态 user 消息发出
        if (trimmed.startsWith(Message.RUNTIME_CHECKPOINT_MARKER)) {
            return trimmed;
        }

        // 2. 既有普通引导又拼了检查点：按 "\n\n" + marker 切开，前半段进瞬态提示，后半段返回检查点
        int marker = trimmed.indexOf("\n\n" + Message.RUNTIME_CHECKPOINT_MARKER);
        if (marker >= 0) {
            String before = trimmed.substring(0, marker).strip();
            String checkpoint = trimmed.substring(marker + 2).strip();
            if (!before.isEmpty()) {
                sections.add("[Runtime guidance; applies only to this request]\n" + before);
            }
            return checkpoint;
        }

        // 3. 纯普通运行时引导：包上单次生效说明塞入 sections
        sections.add("[Runtime guidance; applies only to this request]\n" + trimmed);
        return "";
    }
}
