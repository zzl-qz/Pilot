package com.pilot.server.run;

/**
 * {@code /pipeline} 可复用多 Agent 审查与先测后修流水线触发解析器。
 */
public record PipelineMode(boolean active, String pipelineName, String argument) {
    private static final String PREFIX = "/pipeline";

    public static PipelineMode parse(String input) {
        String rest = SlashPrefix.rest(input, PREFIX, false);
        if (rest == null) {
            return new PipelineMode(false, "", "");
        }
        if (rest.isEmpty()) {
            return new PipelineMode(true, "", "");
        }
        String[] parts = rest.split("\\s+", 2);
        return new PipelineMode(true, parts[0].strip(), parts.length > 1 ? parts[1].strip() : "");
    }
}
