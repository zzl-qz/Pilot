package com.pilot.core.tool.code;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 改完代码后的行级诊断工具：按需执行本地编译或类型检查并截断输出；工作区无检查器时不向模型暴露
 */
@ToolMeta(name = CodeDiagnosticsTool.NAME, description = "查看已改文件或项目的行级编译/类型诊断。每行格式为 文件:行号: 说明。没有检查器时不要调用。",
        readOnly = true, parallelSafe = true)
public class CodeDiagnosticsTool extends BoundTool.ParallelReadOnly<CodeDiagnosticsTool.Args> {

    public static final String NAME = "code_diagnostics"; // 工具注册名

    static final String NO_DIAGNOSTICS = "无诊断错误。"; // 零诊断时的统一通过文案

    private static final int MAX_LINES = 50; // 单次诊断最多保留的输出行数
    private static final int FALLBACK_TAIL_LINES = 8; // 无结构化行时兜底截取的尾部行数

    public record Args(@Param(required = false, desc = "可选，只检查这个相对路径所在模块或文件") String path) {
    }

    private final Supplier<String> checker; // 就绪探针或静态输出提供器
    private final Function<String, String> diagnose; // 按相对路径执行真实检查的委托函数

    public CodeDiagnosticsTool(Supplier<String> checker) {
        this(checker, null);
    }

    /**
     * ready 用非空文本表示检查器存在；diagnose 非空时按路径真正执行检查
     */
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

    /** 执行代码诊断：先确认检查器可用，再按路径跑检查并把输出收束成前 50 条关键报错 */
    @Override
    public String execute(Args args) {
        // 先探活检查器，没有本地检查器就直接提示，避免空跑
        String ready = checker.get();
        if (ready == null || ready.isBlank()) {
            return "ERROR: 没有可用的代码检查器";
        }
        String path = args == null || args.path() == null ? "" : args.path();
        String text = diagnose == null ? ready : diagnose.apply(path);
        if (text == null || text.isBlank()) {
            return NO_DIAGNOSTICS;
        }

        // 工具本身已经返回明确错误或“无诊断错误”时，原样透传不再二次过滤
        String trimmed = text.strip();
        if (trimmed.startsWith("ERROR:") || trimmed.startsWith("无诊断错误")) {
            return trimmed;
        }

        // 提取结构化诊断行并在超过上限时截断提示
        List<String> lines = collectDiagnosticLines(trimmed);
        if (lines.isEmpty()) {
            return NO_DIAGNOSTICS;
        }
        boolean more = lines.size() > MAX_LINES;
        String body = String.join("\n", more ? lines.subList(0, MAX_LINES) : lines);
        return more ? body + "\n… 还有更多诊断，已截断到 " + MAX_LINES + " 条" : body;
    }

    /** 从原始输出中挑出像诊断信息的行；一条都没命中时回退末尾几行，防止把真正报错吞掉 */
    private List<String> collectDiagnosticLines(String text) {
        // 逐行过滤出带定位或报错关键词的行，攒够上限+1就停（多留 1 条用来判断是否触发截断）
        List<String> nonEmpty = new ArrayList<>();
        List<String> collected = new ArrayList<>();
        for (String raw : text.lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            nonEmpty.add(line);
            if (!isRelevantDiagnosticLine(line)) continue;
            collected.add(line);
            if (collected.size() > MAX_LINES) break;
        }
        if (!collected.isEmpty()) {
            return collected;
        }

        // 编译器/构建器输出格式非标准时，截取末尾几行兜底展示给模型
        int start = Math.max(0, nonEmpty.size() - FALLBACK_TAIL_LINES);
        return nonEmpty.subList(start, nonEmpty.size());
    }

    /** 判断这一行像不像编译或类型报错（带文件行号冒号、日志级别前缀或常见失败关键词） */
    private static boolean isRelevantDiagnosticLine(String line) {
        if (line.contains(":") || line.contains("：")) {
            return true;
        }
        if (line.startsWith("当前文件无诊断错误") || line.startsWith("主源码编译失败") || line.startsWith("WARNING")
                || line.startsWith("ERROR") || line.startsWith("[ERROR]") || line.startsWith("[WARNING]")) {
            return true;
        }
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.startsWith("caused by") || lower.startsWith("build fail") || lower.startsWith("compilation fail")
                || lower.contains("编译失败") || lower.contains("构建失败") || lower.contains("cannot find symbol")
                || lower.contains("找不到符号");
    }
}
