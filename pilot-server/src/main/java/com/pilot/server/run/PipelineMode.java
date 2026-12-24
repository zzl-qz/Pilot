package com.pilot.server.run;

import java.util.regex.Pattern;

/**
 * 从 {@code /pipeline} 后面提取流水线名和这一次的额外要求。
 */
public record PipelineMode(boolean active, String pipelineName, String argument) {

    private static final String PREFIX = "/pipeline"; // 流水线模式命令前缀
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 分隔流水线名称与参数

    /** 命令后只把第一个词当作流水线名，后面的要求整体保留。 */
    public static PipelineMode parse(String input) {
        String rest = SlashPrefix.rest(input, PREFIX, false);
        if (rest == null) {
            return new PipelineMode(false, "", "");
        }
        if (rest.isEmpty()) {
            return new PipelineMode(true, "", "");
        }
        String[] parts = WHITESPACE.split(rest, 2);
        return new PipelineMode(true, parts[0].strip(), parts.length > 1 ? parts[1].strip() : "");
    }
}
