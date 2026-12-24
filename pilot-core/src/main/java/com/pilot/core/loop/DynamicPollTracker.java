package com.pilot.core.loop;

import java.util.List;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 后台动态状态轮询追踪器（command_status / command_logs / wait_agents）：
 * 剥离易变计时行后比较连续观察是否停滞，在有界窗口内提醒或暂停高频轮询
 */
class DynamicPollTracker {

    private static final int MIN_ABORT = 8; // 动态轮询连续无变化触发中止的最小阈值
    private static final Pattern VOLATILE_TIMING_LINES = // 剥离每轮都会自增的耗时/静默行，避免误判“有进展”
        Pattern.compile("(?m)^[ \\t]*(?:静默无输出:\\s*\\d+s|耗时\\s*[:：].*|已运行\\s*[:：].*)[ \\t]*\\R?");
    private static final Pattern INLINE_QUIET_SECONDS = Pattern.compile("已连续静默\\s*\\d+s"); // 行内静默秒数占位替换
    private static final Pattern BLANK_LINE_RUN = Pattern.compile("\\R{2,}"); // 折叠连续空行

    /** 单轮观察后的处置决定：温和提醒、强制中止以及当前无变化连击数 */
    record Decision(boolean remind, boolean abort, int unchangedCount) {
        static final Decision NONE = new Decision(false, false, 0);
    }

    private final int remindAt; // 连续无变化达到该次数时发出提醒
    private final int abortAt; // 连续无变化达到该次数时触发暂停中止
    private String signature; // 最近一次动态轮询批次签名
    private String observation; // 归一化后的最近一次动态观察快照
    private int unchangedCount; // 相同观察连续出现次数
    private boolean awaiting; // 当前是否处于等待中的动态轮询序列

    /** 构造轮询追踪器：动态等待容忍度按普通重复阈值翻倍（且不少于 8 次），防误杀正常长跑构建 */
    DynamicPollTracker(int remindAt, int ordinaryAbortAt) {
        this.remindAt = remindAt;
        long expanded = Math.max(MIN_ABORT, ordinaryAbortAt * 2L);
        this.abortAt = (int)Math.min(Integer.MAX_VALUE, expanded);
    }

    /** 判断下一批工具调用是不是在继续轮询同一批运行中的后台任务（允许放过普通去重拦截） */
    boolean canObserveAgain(String nextSignature, List<ToolCall> calls) {
        return awaiting && nextSignature.equals(signature) && dynamicBatch(calls);
    }

    /** 记录本轮轮询结果：如果任务都已结束则清零，仍在等待时比较归一化快照决定提醒或中止 */
    Decision observe(String currentSignature, List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes) {
        // 1. 非纯轮询批次或结果数对不上，说明穿插了别的动作，重置追踪状态
        if (!dynamicBatch(calls) || outcomes.size() != calls.size()) {
            reset();
            return Decision.NONE;
        }

        // 2. 逐条检查是否仍在等待，并拼出剔除秒数噪声后的本轮观察快照
        boolean stillAwaiting = true;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            ToolExecutor.Outcome outcome = outcomes.get(i);
            stillAwaiting &= isAwaitingOutcome(call, outcome);
            current.append(call.name()).append(':').append(outcome.status()).append(':')
                .append(normalizeObservation(outcome.result())).append('\n');
        }
        // 只要任意任务已经产出终态，就不是干等空转，重置放行
        if (!stillAwaiting) {
            reset();
            return Decision.NONE;
        }

        // 3. 对比上次快照：签名和内容都没变就累加无变化连击，有新日志则从 1 重新起算
        String currentObservation = current.toString();
        if (currentSignature.equals(signature) && currentObservation.equals(observation)) {
            unchangedCount++;
        } else {
            unchangedCount = 1;
        }
        signature = currentSignature;
        observation = currentObservation;
        awaiting = true;
        return new Decision(remindAt > 0 && unchangedCount == remindAt, unchangedCount >= abortAt, unchangedCount);
    }

    /** 清空轮询状态，重新开始计数 */
    void reset() {
        signature = null;
        observation = null;
        unchangedCount = 0;
        awaiting = false;
    }

    /** 剔除随时间跳动的耗时与静默秒数，让无实质新日志的轮询输出能稳定判等 */
    static String normalizeObservation(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String stripped = VOLATILE_TIMING_LINES.matcher(raw).replaceAll("");
        stripped = INLINE_QUIET_SECONDS.matcher(stripped).replaceAll("已连续静默 <N>s");
        return BLANK_LINE_RUN.matcher(stripped).replaceAll("\n").strip();
    }

    /** 判断单条工具回执是否表明后台命令或子代理仍在运行（未到终态） */
    private static boolean isAwaitingOutcome(ToolCall call, ToolExecutor.Outcome outcome) {
        if (outcome.status() == ToolExecutor.OutcomeStatus.RUNNING) {
            return true;
        }
        String text = outcome.result();
        if (text == null) {
            return false;
        }

        // command_logs / wait_agents 即使外层状态是完成，内容里仍会标明还没结束
        if (ToolNames.COMMAND_LOGS.equals(call.name())) {
            return text.contains("eof: false");
        }
        if (ToolNames.WAIT_AGENTS.equals(call.name())) {
            return text.contains("仍在运行") || text.contains("状态：running") || text.contains("状态: RUNNING");
        }
        return false;
    }

    /** 判断本批调用是不是全部属于后台状态轮询类工具 */
    private static boolean dynamicBatch(List<ToolCall> calls) {
        return !calls.isEmpty() && calls.stream().allMatch(call -> ToolNames.COMMAND_STATUS.equals(call.name())
            || ToolNames.COMMAND_LOGS.equals(call.name()) || ToolNames.WAIT_AGENTS.equals(call.name()));
    }
}
