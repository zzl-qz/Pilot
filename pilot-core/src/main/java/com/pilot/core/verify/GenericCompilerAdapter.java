package com.pilot.core.verify;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.util.Copies;

/**
 * 通用编译器与类型检查输出解析器（兼容 Windows 盘符路径、javac、tsc、rustc 与 go build）
 */
public class GenericCompilerAdapter implements VerifyAdapter {

    private static final Pattern COLON_ERROR_PATTERN = Pattern.compile(
            "(?m)^((?:[A-Za-z]:)?[^\\s:][^:\\r\\n]*):(\\d+)(?::\\d+)?:\\s*error\\s*:?\\s*(.+)$"); // 冒号格式编译错误行
    private static final Pattern MAVEN_JAVAC_ERROR_PATTERN = Pattern.compile(
            "(?m)^(?:\\[ERROR\\][ \\t]+)?((?:[A-Za-z]:)?[^\\s:\\[]+\\.java):\\[(\\d+),\\d+\\][ \\t]*(.+)$"); // Maven javac 错误行
    private static final Pattern TSC_ERROR_PATTERN = Pattern.compile(
            "(?m)^((?:[A-Za-z]:)?[^\\s(][^(\\r\\n]*)\\((\\d+),\\d+\\):\\s*error\\s+TS\\d+:\\s*(.+)$"); // TypeScript 编译错误行

    @Override
    public String getAdapterName() {
        return "generic-compiler";
    }

    @Override
    public boolean canVerifyWorkspace(Path workspace) {
        return workspace != null;
    }

    /** 依次套用常见编译器错误正则，抽不出明细但退出码非零时兜底补一条失败记录 */
    @Override
    public VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode) {
        // 先把几类主流编译器（gcc/go/javac/tsc/rustc）的报错行全扫一遍
        String output = Copies.text(rawOutput);
        List<TestFailureDetail> diagnostics = new ArrayList<>();
        collectMatches(COLON_ERROR_PATTERN, output, diagnostics);
        collectMatches(MAVEN_JAVAC_ERROR_PATTERN, output, diagnostics);
        collectMatches(TSC_ERROR_PATTERN, output, diagnostics);
        RustDiagnostics.collectCompilerErrors(output, diagnostics);

        // 进程非零退出却没匹配到具体报错行时，塞一条兜底错误防止误判通过
        boolean isPassed = exitCode == 0 && diagnostics.isEmpty();
        if (!isPassed && diagnostics.isEmpty()) {
            diagnostics.add(new TestFailureDetail("compiler", "", "", 0, "Command exited with code " + exitCode));
        }

        // 汇总通过数与一句话摘要
        int passedCount = isPassed ? 1 : 0;
        String summary = isPassed ? "Compiler check passed" : "Compiler reported " + diagnostics.size() + " error(s)";
        return new VerifyReport(getAdapterName(), isPassed, passedCount, diagnostics.size(), 0, diagnostics, summary);
    }

    /** 按指定正则提取“文件、行号、错误文案”三元组，统一追加到诊断列表 */
    private static void collectMatches(Pattern pattern, String output, List<TestFailureDetail> target) {
        Matcher matcher = pattern.matcher(output);
        while (matcher.find()) {
            int lineNumber = parseLineNumberSafe(matcher.group(2));
            target.add(new TestFailureDetail("compiler", "", matcher.group(1).strip(), lineNumber,
                    matcher.group(3).strip()));
        }
    }

    /** 安全解析行号，防止超长数字溢出把整次解析打断 */
    private static int parseLineNumberSafe(String rawLineNumber) {
        try {
            return Integer.parseInt(rawLineNumber);
        } catch (NumberFormatException overflow) {
            return 0;
        }
    }
}
