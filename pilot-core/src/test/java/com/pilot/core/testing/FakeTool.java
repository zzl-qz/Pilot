package com.pilot.core.testing;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.WritesFiles;

/**
 * 共享测试工具夹具（P1）：覆盖只读、计数、序列返回、文件写/检查摘要、审批确认、不可用及图片返回等高频测试工具形态。
 */
public class FakeTool implements Tool {
    public record Flags(boolean readOnly, boolean parallelSafe, boolean confirmRequired, Availability availability) {
        public static Flags of(boolean readOnly, boolean parallelSafe) {
            return new Flags(readOnly, parallelSafe, false, Availability.ready());
        }
    }

    private final String name;
    private final String description;
    private final Map<String, Object> parameters;
    private final Flags flags;
    private final Function<Map<String, Object>, ToolResult> handler;
    private final AtomicInteger executions = new AtomicInteger();

    public FakeTool(String name, String description, Map<String, Object> parameters, boolean readOnly,
        boolean parallelSafe, Function<Map<String, Object>, ToolResult> handler) {
        this(name, description, parameters, Flags.of(readOnly, parallelSafe), handler);
    }

    public FakeTool(String name, String description, Map<String, Object> parameters, Flags flags,
        Function<Map<String, Object>, ToolResult> handler) {
        this.name = name;
        this.description = description;
        this.parameters = parameters;
        this.flags = flags == null ? Flags.of(true, true) : flags;
        this.handler = handler;
    }

    public static FakeTool readOnly(String name, String result) {
        return new FakeTool(name, "测试只读工具 " + name, Map.of("type", "object", "properties", Map.of()), true, true,
            args -> ToolResult.text(result));
    }

    public static FakeTool readOnly(String name, Function<Map<String, Object>, String> handler) {
        return new FakeTool(name, "测试只读工具 " + name, Map.of("type", "object", "properties", Map.of()), true, true,
            args -> ToolResult.text(handler.apply(args)));
    }

    public static FakeTool counting(String name, String result, boolean readOnly) {
        return new FakeTool(name, "计数工具 " + name, Map.of("type", "object", "properties", Map.of()), readOnly, readOnly,
            args -> ToolResult.text(result));
    }

    public static FakeTool confirming(String name) {
        return new FakeTool(name, "需确认工具 " + name, Map.of("type", "object"),
            new Flags(false, false, true, Availability.ready()), args -> ToolResult.text(""));
    }

    public static FakeTool unavailable(String name, String reason) {
        return new FakeTool(name, "不可用工具 " + name, Map.of("type", "object"),
            new Flags(true, false, false, Availability.unavailable(reason)), args -> {
                throw new AssertionError("不可用工具不应被执行：" + name);
            });
    }

    public static FakeTool sequenced(String name, boolean readOnly, String... results) {
        Deque<String> queue = new ArrayDeque<>(List.of(results));
        return new FakeTool(name, "序列工具 " + name, Map.of("type", "object", "properties", Map.of()), readOnly, false,
            args -> {
                String next = queue.pollFirst();
                return ToolResult.text(next == null ? "" : next);
            });
    }

    public static FakeTool image(String name, String imagePath) {
        return new FakeTool(name, "图片工具 " + name, Map.of("type", "object", "properties", Map.of()), true, true,
            args -> ToolResult.withImages("已截取 " + name,
                List.of(new Attachment(name + ".png", "image/png", imagePath))));
    }

    public static Writing writing(String name, String pathArgKey, String checkSummary) {
        return new Writing(name, pathArgKey, checkSummary, null, null);
    }

    public static Writing writing(String name, String pathArgKey, String checkSummary, Runnable hook, String fixedOut) {
        return new Writing(name, pathArgKey, checkSummary, hook, fixedOut);
    }

    public int executions() {
        return executions.get();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public Map<String, Object> parameters() {
        return parameters;
    }

    @Override
    public boolean readOnly() {
        return flags.readOnly();
    }

    @Override
    public boolean parallelSafe() {
        return flags.parallelSafe();
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return flags.confirmRequired();
    }

    @Override
    public Availability availability() {
        return flags.availability() == null ? Availability.ready() : flags.availability();
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        executions.incrementAndGet();
        return handler.apply(args == null ? Map.of() : args);
    }

    /** 同时实现 {@link WritesFiles} 与 {@link ProducesCheck} 的写工具夹具。 */
    public static final class Writing extends FakeTool implements WritesFiles, ProducesCheck {
        private final String pathArgKey;
        private final String checkSummary;

        Writing(String name, String pathArgKey, String checkSummary, Runnable hook, String fixedOut) {
            super(name, "测试写文件工具 " + name,
                Map.of("type", "object", "properties", Map.of(pathArgKey, Map.of("type", "string"))), false, false,
                args -> {
                    if (hook != null) {
                        hook.run();
                    }
                    return ToolResult.text(fixedOut != null ? fixedOut : "已修改 " + args.getOrDefault(pathArgKey, ""));
                });
            this.pathArgKey = pathArgKey;
            this.checkSummary = checkSummary;
        }

        @Override
        public String changedPath(ToolCall call) {
            Object value = call.args().get(pathArgKey);
            return value == null ? "a.txt" : value.toString();
        }

        @Override
        public String checkSummary(ToolCall call, String result) {
            return checkSummary;
        }
    }
}
