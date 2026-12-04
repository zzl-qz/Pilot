package com.pilot.core.tool.code;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/** 改完代码后的行级诊断。没有检查器时不向模型声明。 */
@ToolMeta(name = CodeDiagnosticsTool.NAME, description = "查看已改文件或项目的行级编译/类型诊断。每行格式为 文件:行号: 说明。没有检查器时不要调用。",
    readOnly = true)
public final class CodeDiagnosticsTool extends BoundTool.ReadOnly<CodeDiagnosticsTool.Args> {
    public static final String NAME = "code_diagnostics";
    static final String NO_DIAGNOSTICS = "无诊断错误。";
    private static final int MAX_LINES = 50;

    public record Args(@Param(required = false, desc = "可选，只检查这个相对路径所在模块或文件") String path) {
    }

    private final Supplier<String> checker;
    private final Function<String, String> diagnose;

    public CodeDiagnosticsTool(Supplier<String> checker) {
        this(checker, null);
    }

    /** ready 用非空文本表示检查器存在；diagnose 非空时按路径真正执行检查。 */
    public CodeDiagnosticsTool(Supplier<String> ready, Function<String, String> diagnose) {
        super(Args.class);
        this.checker = ready == null ? () -> "" : ready;
        this.diagnose = diagnose;
    }

    @Override
    public Availability availability() {
        String text = checker.get();
        return text == null || text.isBlank() ? Availability.unavailable("没有可用的代码检查器") : Availability.ready();
    }

    @Override
    public String execute(Args args) {
        String ready = checker.get();
        if (ready == null || ready.isBlank()) {
            return "ERROR: 没有可用的代码检查器";
        }
        String path = args.path() == null ? "" : args.path();
        String text = diagnose == null ? ready : diagnose.apply(path);
        if (text == null || text.isBlank()) {
            return NO_DIAGNOSTICS;
        }
        String trimmed = text.strip();
        if (trimmed.startsWith("ERROR:")) {
            return trimmed;
        }
        if (trimmed.startsWith("无诊断错误")) {
            return trimmed;
        }
        List<String> lines = collectDiagnosticLines(trimmed);
        if (lines.isEmpty()) {
            return NO_DIAGNOSTICS;
        }
        boolean more = lines.size() > MAX_LINES;
        String body = String.join("\n", more ? lines.subList(0, MAX_LINES) : lines);
        return more ? body + "\n… 还有更多诊断，已截断到 " + MAX_LINES + " 条" : body;
    }

    private List<String> collectDiagnosticLines(String text) {
        List<String> collected = new ArrayList<>();
        for (String raw : text.lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.contains(":") || line.startsWith("当前文件无诊断错误")) {
                collected.add(line);
                if (collected.size() > MAX_LINES) {
                    break;
                }
            }
        }
        return collected;
    }
}
