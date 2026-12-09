package com.pilot.server.run;

/**
 * {@code /plan} 斜杠只读规划模式的识别与提示词提取。
 *
 * <p>消息以 {@code /plan} 开头（词边界，忽略大小写；{@code /planx} 不算，
 * 支持 {@code /plan}、{@code /plan 任务描述} 及 {@code /plan: 任务描述}）即进入服务端只读规划模式：
 * 从源头剥离写文件与外部副作用工具，注入只读规划系统提示并切换到只读权限门控，
 * 确保直接键入或通过 API 发送 {@code /plan ...} 同样生效。
 */
public record PlanSlashMode(boolean active, String prompt) {

    private static final String PREFIX = "/plan";

    /** @param input 用户消息原文；null 安全 */
    public static PlanSlashMode parse(String input) {
        String text = input == null ? "" : input.strip();
        if (text.length() < PREFIX.length() || !text.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return new PlanSlashMode(false, "");
        }
        String rest = text.substring(PREFIX.length());
        if (rest.isEmpty()) {
            return new PlanSlashMode(true, "");
        }
        char next = rest.charAt(0);
        if (Character.isWhitespace(next)) {
            return new PlanSlashMode(true, rest.strip());
        }
        if (next == ':' || next == '：') {
            return new PlanSlashMode(true, rest.substring(1).strip());
        }
        return new PlanSlashMode(false, "");
    }
}
