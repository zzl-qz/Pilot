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
import com.pilot.core.model.ContextComposition;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;

class LayeredContextWindowTest {

    @Test
    void detectsEarliestDynamicBoundaryForStaticPromptCaching() {
        String prompt =
            "静态身份与规则\n\n" + ContextComposition.DYNAMIC_SYSTEM_BOUNDARY + "\n会话记忆\n\n[Runtime task context]\n环境";
        int idx = ContextComposition.dynamicBoundaryIndex(prompt);
        assertTrue(idx > 0);
        assertEquals("静态身份与规则", prompt.substring(0, idx));
        assertTrue(prompt.substring(idx).contains(ContextComposition.DYNAMIC_SYSTEM_BOUNDARY));
        assertEquals(-1, ContextComposition.dynamicBoundaryIndex("纯静态系统提示词"));
    }

    @Test
    void autoCompactionMarksContinuationNoticeAndDropsRawToolOutput() {
        ModelClient summarizer = (List<Message> messages, List<ToolDefinition> defs) -> new ModelResponse("""
            <analysis>检查约束与验证状态</analysis>
            <summary>
            ## 原始目标
            重构订单折扣计算模块并补齐边界单测。
            ## 硬约束
            保留折扣精度两位小数。
            ## 已修改文件
            - src/Discount.java：提取统一舍入函数
            ## 已通过验证
            尚未重跑完整测试。
            ## 未解决问题
            补齐负数金额异常单测。
            ## 下一步
            运行 mvn test 验证全部用例。
            </summary>
            """, List.of());

        List<Message> history = new ArrayList<>();
        history.add(Message.system("静态系统提示"));
        for (int i = 1; i <= 10; i++) {
            history.add(Message.user("第 " + i + " 步任务：处理模块 " + i));
            ToolCall call = new ToolCall("call_" + i, "read_file", Map.of("path", "src/File" + i + ".java"));
            history.add(Message.assistant("读取文件 " + i, List.of(call)));
            history.add(Message.tool("call_" + i, "RAW_FILE_PAYLOAD_" + i + " " + "x".repeat(600)));
            history.add(Message.assistant("完成分析 " + i, List.of()));
        }

        ContextCompactor compactor = new ContextCompactor(summarizer);
        ContextCompactor.Outcome outcome = compactor.compact(history, 2_500, 1_000);
        assertTrue(outcome.compacted(), "超预算历史必须触发自动压缩");

        String handoff = history.get(1).content();
        assertTrue(handoff.contains(ContextCompactor.CONTINUATION_NOTICE), "压缩后的交接摘要必须包含延续标注：" + handoff);
        assertTrue(handoff.contains("重构订单折扣计算模块"), "必须保留关键目标与决策：" + handoff);
        assertFalse(handoff.contains("RAW_FILE_PAYLOAD_1"), "必须丢弃折叠轮次的原始大工具输出");
    }

    @Test
    void hardDropFallbackAlsoAnnotatesContinuationNotice() {
        List<Message> history = new ArrayList<>();
        history.add(Message.system("sys"));
        for (int i = 1; i <= 8; i++) {
            history.add(Message.user("任务 " + i + " " + "a".repeat(250)));
            history.add(Message.assistant("回复 " + i + " " + "b".repeat(250), List.of()));
        }
        int dropped = ContextCompactor.dropOldestGroups(history, 1_500, 500);
        assertTrue(dropped > 0);
        assertTrue(history.get(1).content().contains(ContextCompactor.CONTINUATION_NOTICE),
            "硬裁剪兜底也必须标注延续提示：" + history.get(1).content());
    }
}
