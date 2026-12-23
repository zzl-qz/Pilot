package com.pilot.server.run;

import java.util.regex.Pattern;

/** `/pipeline` 多 Agent 审查与先测后修流水线模式解析器。 */
public record PipelineMode(boolean active, String pipelineName, String argument) {

    private static final String PREFIX = "/pipeline"; // 流水线模式命令前缀
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 分隔流水线名称与参数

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
