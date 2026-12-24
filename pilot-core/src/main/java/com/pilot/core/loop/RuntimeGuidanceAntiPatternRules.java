package com.pilot.core.loop;

import java.util.List;
import java.util.Set;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Texts;

import lombok.Getter;

/**
 * 运行态反模式轮次汇总与提示构造工具：统计单轮编辑失败与纯只读检索行为并生成精简纠偏文案。
 */
final class RuntimeGuidanceAntiPatternRules {

    private static final Set<String> READ_ONLY_EXPLORE_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT, ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS,
        ToolNames.READ_TOOL_OUTPUT, ToolNames.SEARCH_HISTORY, ToolNames.SEARCH_MEMORY, "code_symbol", "file_outline");

    @Getter
    static class TurnSummary {

        private final int editFailures; // 本轮编辑失败次数
        private final boolean hasEditSuccess; // 本轮是否存在成功编辑
        private final boolean pureReadOnlyTurn; // 本轮是否为纯只读检索
        private final boolean hasNonReadOnly; // 本轮是否存在非只读工具调用
        private final String failedEditPath; // 最近一次编辑失败的目标路径

        TurnSummary(int editFailures, boolean hasEditSuccess, boolean pureReadOnlyTurn, boolean hasNonReadOnly,
            String failedEditPath) {
            this.editFailures = editFailures;
            this.hasEditSuccess = hasEditSuccess;
            this.pureReadOnlyTurn = pureReadOnlyTurn;
            this.hasNonReadOnly = hasNonReadOnly;
            this.failedEditPath = failedEditPath;
        }
    }

    private RuntimeGuidanceAntiPatternRules() {
    }

    static TurnSummary summarizeTurn(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
        int editFailures = 0;
        boolean hasEditSuccess = false;
        boolean hasReadOnly = false;
        boolean hasNonReadOnly = false;
        String failedPath = "";
        for (int i = 0; i < outcomes.size(); i++) {
            ToolExecutor.Outcome outcome = outcomes.get(i);
            if (outcome == null || ToolResults.isSkipped(outcome.result())) {
                continue;
            }
            ToolCall call = calls != null && i < calls.size() ? calls.get(i) : null;
            String toolName = call != null && call.name() != null ? call.name() : outcome.toolName();
            if (READ_ONLY_EXPLORE_TOOLS.contains(toolName)) {
                hasReadOnly = true;
                continue;
            }
            if (!ToolNames.FILE_EDITS.contains(toolName)) {
                hasNonReadOnly = hasNonReadOnly || (toolName != null && !toolName.isBlank());
                continue;
            }
            hasNonReadOnly = true;
            if (isEditFailure(outcome)) {
                editFailures++;
                failedPath = extractPathArg(call, failedPath);
            } else if (!isDeniedOrRunning(outcome)) {
                hasEditSuccess = true;
            }
        }
        return new TurnSummary(editFailures, hasEditSuccess, hasReadOnly && !hasNonReadOnly, hasNonReadOnly,
            failedPath);
    }

    static RuntimeGuidance.AntiPatternTracker.AntiPatternAlert buildEditFailureAlert(int streak, String failedPath) {
        String target = failedPath.isEmpty() ? "" : "（" + failedPath + "）";
        String line1 = "编辑工具已连续失败 " + streak + " 次" + target + "：请先用 read_file 核对目标行原文与缩进，再缩小替换块重试。";
        String line2 = "避免盲目提交大段替换或沿用失配片段，每次仅替换最小且唯一匹配的上下文锚点。";
        return new RuntimeGuidance.AntiPatternTracker.AntiPatternAlert(
            RuntimeGuidance.AntiPatternTracker.Kind.CONSECUTIVE_EDIT_FAILURE, streak, line1, line2);
    }

    static RuntimeGuidance.AntiPatternTracker.AntiPatternAlert buildReadOnlyStallAlert(int streak) {
        String line1 = "已连续 " + streak + " 轮只读检索而未写入改动：请停止继续泛读，立即转入代码实施阶段。";
        String line2 = "先对已确认的核心文件做出最小化修改并运行定向验证，必要时再按报错补充读取。";
        return new RuntimeGuidance.AntiPatternTracker.AntiPatternAlert(
            RuntimeGuidance.AntiPatternTracker.Kind.READ_ONLY_STALL, streak, line1, line2);
    }

    private static boolean isEditFailure(ToolExecutor.Outcome outcome) {
        String raw = outcome.result() == null ? "" : outcome.result();
        return !isDeniedOrRunning(outcome) && ToolResults.isError(raw);
    }

    private static boolean isDeniedOrRunning(ToolExecutor.Outcome outcome) {
        String raw = outcome.result() == null ? "" : outcome.result();
        return outcome.status() == ToolExecutor.OutcomeStatus.DENIED
            || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING || ToolResults.isDenied(raw);
    }

    private static String extractPathArg(ToolCall call, String fallback) {
        if (call != null && call.args() != null && call.args().get("path") instanceof String pathText
            && !pathText.isBlank()) {
            return Texts.oneLine(pathText, 80);
        }
        return fallback;
    }
}
