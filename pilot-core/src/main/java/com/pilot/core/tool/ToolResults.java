package com.pilot.core.tool;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工具结果文本开头标记约定：统一写入与识别两端常量，普通失败直接写 {@code ERROR: 原因} 即可
 */
public final class ToolResults {

    public static final String ERROR = "ERROR"; // 所有失败结果的统一前缀
    public static final String PERMISSION_DENIED = "ERROR: 权限拒绝"; // 权限规则拒绝，未执行
    public static final String USER_DENIED = "ERROR: 用户拒绝"; // 用户在确认框拒绝，未执行
    public static final String RESULT_UNKNOWN = "ERROR: 结果未确认"; // 外部操作可能已生效但未拿到确切结果
    public static final String CHANGE_TRACKING_INCOMPLETE = "ERROR: 命令已结束，但无法完整确认其工作区变更"; // 变更追踪不完整
    public static final String CHANGE_TRACKING_UNAVAILABLE =
            "WARN: 未能建立命令前文件基线，命令仍会执行；本轮的改动不会进入差异/回滚追踪"; // 基线未建立的降级警告
    public static final String CHANGE_TRACKING_PARTIAL =
            "NOTE: 部分文件没有进入命令前文件基线，其改动不在本轮差异/回滚追踪内，不能据此认为它们没有改动"; // 部分文件未入基线提示
    public static final String SKIPPED = "SKIPPED:"; // 被运行策略或中断信号跳过，未执行
    public static final String NESTED_SANDBOX_HINT_PREFIX = "[环境提示] 检测到嵌套 OS 沙箱失败"; // 嵌套沙箱失败头部固定前缀

    private static final Pattern COMMAND_TASK_ID = Pattern.compile("任务ID: ([A-Za-z0-9_-]+)"); // 命令元数据任务 ID 行

    private ToolResults() {
    }

    /**
     * 生成一条已跳过的结果文本
     */
    public static String skipped(String reason) {
        return SKIPPED + " " + reason;
    }

    public static boolean isError(String result) {
        return result != null && result.startsWith(ERROR);
    }

    /**
     * 判断是否为权限拒绝或用户拒绝
     */
    public static boolean isDenied(String result) {
        return result != null && (result.startsWith(PERMISSION_DENIED) || result.startsWith(USER_DENIED));
    }

    public static boolean isSkipped(String result) {
        return result != null && result.startsWith(SKIPPED);
    }

    public static boolean isResultUnknown(String result) {
        return result != null && result.startsWith(RESULT_UNKNOWN);
    }

    public static boolean isChangeTrackingIncomplete(String result) {
        return result != null && result.startsWith(CHANGE_TRACKING_INCOMPLETE);
    }

    /**
     * 从命令元数据头部提取任务 ID（不读取「输出:」之后程序打印的内容）
     */
    public static String commandTaskId(String result) {
        if (result == null) {
            return "";
        }
        return result.lines()
                .takeWhile(line -> !"输出:".equals(line))
                .map(COMMAND_TASK_ID::matcher)
                .filter(Matcher::matches)
                .map(matcher -> matcher.group(1))
                .findFirst()
                .orElse("");
    }

    /**
     * 仅识别命令工具头部（输出正文之前）由运行时写入的嵌套 OS 沙箱环境提示，防止被命令输出伪造
     */
    public static boolean isNestedSandboxFailure(String result) {
        if (result == null || result.isEmpty()) {
            return false;
        }

        // 只截取 "\n输出:\n" 之前的运行时元数据头逐行扫描，防止被命令打印的文本伪造环境提示
        int outputIndex = result.indexOf("\n输出:\n");
        String header = outputIndex >= 0 ? result.substring(0, outputIndex) : result;
        int start = 0;
        while (start <= header.length()) {
            int end = header.indexOf('\n', start);
            String line = end < 0 ? header.substring(start) : header.substring(start, end);
            if (line.startsWith(NESTED_SANDBOX_HINT_PREFIX)) {
                return true;
            }
            if (end < 0) {
                break;
            }
            start = end + 1;
        }
        return false;
    }
}
