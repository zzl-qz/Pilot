package com.pilot.server.run;

/**
 * {@code /pipeline} 可复用多 Agent 审查与先测后修流水线触发解析器。
 */
public record PipelineMode(boolean active, String pipelineName, String argument) {
    private static final String PREFIX = "/pipeline";

    public static PipelineMode parse(String input) {
        String text = input == null ? "" : input.strip();
        if (text.length() < PREFIX.length() || !text.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return new PipelineMode(false, "", "");
        }
        String rest = text.substring(PREFIX.length());
        if (!rest.isEmpty() && !Character.isWhitespace(rest.charAt(0))) {
            return new PipelineMode(false, "", "");
        }
        String trimmed = rest.strip();
        if (trimmed.isEmpty()) {
            return new PipelineMode(true, "", "");
        }
        String[] parts = trimmed.split("\\s+", 2);
        return new PipelineMode(true, parts[0].strip(), parts.length > 1 ? parts[1].strip() : "");
    }
}
