package com.pilot.server.ide;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.server.ide.StackTraceAnalyzer.StackFrame;
import com.pilot.server.ide.StackTracePathResolver.ResolvedPath;

import lombok.Getter;

/**
 * 多语言异常堆栈与编译器错误行解析器：识别 Java、Node.js/TypeScript/Vite、Python、Go、Rust、Maven 与 tsc 帧，
 * 结合 {@link StackTracePathResolver} 映射项目路径并标记 {@code Caused by:} 根因段。
 */
final class StackTraceFrameParser {

    private static final Pattern NODE_PAREN_FRAME =
        Pattern.compile("^\\s*at\\s+(?:async\\s+)?(.+?)\\s+\\((.+?):(\\d+)(?::(\\d+))?\\)\\s*$"); // Node/TS 带括号调用帧
    private static final Pattern NODE_BARE_FRAME = Pattern.compile(
        "^\\s*at\\s+(?:async\\s+)?((?:file://|https?://|/|[A-Za-z]:[\\\\/]|\\./|\\.\\./|[^\\s()]+[\\\\/]).+?):(\\d+)(?::(\\d+))?\\s*$"); // Node/TS 匿名调用帧
    private static final Pattern JAVA_FRAME =
        Pattern.compile("^\\s*at\\s+([A-Za-z0-9_$.@/\\-]+)\\(([^():]+)(?::(\\d+))?\\)\\s*$"); // Java 堆栈帧
    private static final Pattern PYTHON_FRAME =
        Pattern.compile("^\\s*File\\s+\"([^\"]+)\",\\s*line\\s+(\\d+)(?:,\\s*in\\s+(.+?))?\\s*$"); // Python Traceback 帧
    private static final Pattern GO_LOCATION_FRAME =
        Pattern.compile("^\\s+(.+?\\.go):(\\d+)(?:\\s+\\+0x[0-9a-fA-F]+)?\\s*$"); // Go panic 位置行
    private static final Pattern GO_COMPILER_LINE =
        Pattern.compile("^([^\\s:][^:]*\\.go):(\\d+)(?::(\\d+))?:\\s*(.+)$"); // Go 编译报错行
    private static final Pattern RUST_BACKTRACE_AT = Pattern.compile("^\\s+at\\s+(.+?\\.rs):(\\d+)(?::(\\d+))?\\s*$"); // Rust backtrace 位置行
    private static final Pattern RUST_BACKTRACE_SYM =
        Pattern.compile("^\\s*\\d+:\\s*(?:0x[0-9a-fA-F]+\\s+-\\s+)?(.+)$"); // Rust backtrace 符号行
    private static final Pattern RUST_PANIC_NEW =
        Pattern.compile("^thread\\s+'[^']+'\\s+panicked\\s+at\\s+(.+?\\.rs):(\\d+):(\\d+):?\\s*(.*)$"); // Rust 新版 panic 头
    private static final Pattern RUST_PANIC_OLD =
        Pattern.compile("^thread\\s+'[^']+'\\s+panicked\\s+at\\s+'([^']*)',\\s*(.+?\\.rs):(\\d+):(\\d+)\\s*$"); // Rust 旧版 panic 头
    private static final Pattern RUST_ARROW_LOC = Pattern.compile("^\\s*-->\\s+(.+?\\.rs):(\\d+):(\\d+)\\s*$"); // Rust 编译器箭头位置行
    private static final Pattern MAVEN_ERROR = Pattern.compile("^\\[ERROR]\\s+(.+?):\\[(\\d+),(\\d+)]\\s*(.+)$"); // Maven 编译错误行
    private static final Pattern TSC_PAREN =
        Pattern.compile("^(.+?)\\((\\d+),(\\d+)\\):\\s*(?:error|warning)\\s+(TS\\d+):\\s*(.+)$"); // tsc 括号行列报错行
    private static final Pattern TSC_COLON =
        Pattern.compile("^(.+?):(\\d+):(\\d+)\\s+-\\s+(?:error|warning)\\s+(TS\\d+):\\s*(.+)$"); // tsc 冒号行列报错行
    private static final Pattern EXCEPTION_HEADER =
        Pattern.compile("^(?:Caused by:\\s*|Suppressed:\\s*|Exception in thread \"[^\"]+\"\\s+)?"
            + "(?:[A-Za-z0-9_$.]+(?:Exception|Error|Throwable|Failure)|panic:|fatal error:|Traceback\\s+\\().*"); // 常见异常/崩溃头行

    private StackTraceFrameParser() {
    }

    @Getter
    static class ParsedTrace {
        private final List<String> causes; // 按出现顺序收集的异常与编译错误头
        private final List<StackFrame> frames; // 已标记 rootCause 的完整调用帧列表

        ParsedTrace(List<String> causes, List<StackFrame> frames) {
            this.causes = causes;
            this.frames = frames;
        }
    }

    /** 逐行解析堆栈文本，返回不可变的异常链与标记好根因段的调用帧列表 */
    static ParsedTrace parse(List<String> lines, StackTracePathResolver resolver) {
        ParseAccumulator acc = new ParseAccumulator(resolver);
        for (int i = 0; i < lines.size(); i++) {
            parseLine(lines, i, acc);
        }
        return new ParsedTrace(List.copyOf(acc.causes), finalizeRootCauseFlags(acc));
    }

    /** 一行只按一种格式解析，认出来就停止尝试后面的规则。 */
    private static void parseLine(List<String> lines, int index, ParseAccumulator acc) {
        String raw = lines.get(index);
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return;
        }
        if (trimmed.startsWith("Caused by:")) {
            // 记住异常链走到了第几层，等整份堆栈读完才能判断哪段更接近根因。
            acc.causeSection++;
            acc.causes.add(trimmed);
            return;
        }
        if (tryMatchCompilerLine(raw, trimmed, acc)) {
            return;
        }
        if (tryMatchRustLine(lines, index, raw, trimmed, acc)) {
            return;
        }
        if (tryMatchNodeAndJava(raw, trimmed, acc)) {
            return;
        }
        if (tryMatchPythonAndGo(lines, index, raw, trimmed, acc)) {
            return;
        }
        // 跳转位置都没匹配到时，这行仍可能是异常说明。
        if (EXCEPTION_HEADER.matcher(trimmed).matches()) {
            acc.causes.add(trimmed);
        }
    }

    /** 编译错误通常在同一行给出位置和原因，两个地方都要记录。 */
    private static boolean tryMatchCompilerLine(String raw, String trimmed, ParseAccumulator acc) {
        Matcher maven = MAVEN_ERROR.matcher(trimmed);
        if (maven.matches()) {
            String rawPath = maven.group(1).strip();
            int line = parseIntOrZero(maven.group(2));
            int col = parseIntOrZero(maven.group(3));
            String msg = maven.group(4).strip();
            acc.addFileFrame(raw, "maven", msg, rawPath, line, col);
            acc.causes.add("Maven 编译错误: " + msg);
            return true;
        }
        // TypeScript 的诊断编号也保留下来，方便按 TS 错误码检索。
        Matcher tsc = matchTscLine(trimmed);
        if (tsc == null) return false;
        String rawPath = tsc.group(1).strip();
        int line = parseIntOrZero(tsc.group(2));
        int col = parseIntOrZero(tsc.group(3));
        String code = tsc.group(4);
        String msg = tsc.group(5).strip();
        acc.addFileFrame(raw, "tsc", code + ": " + msg, rawPath, line, col);
        acc.causes.add(code + ": " + msg);
        return true;
    }

    /** 兼容 TypeScript 把行列放在括号里或用冒号分开的两种输出。 */
    private static Matcher matchTscLine(String trimmed) {
        Matcher paren = TSC_PAREN.matcher(trimmed);
        if (paren.matches()) return paren;
        Matcher colon = TSC_COLON.matcher(trimmed);
        return colon.matches() ? colon : null;
    }

    /** Rust 的 panic、回溯和编译错误都能提供可跳转的位置。 */
    private static boolean tryMatchRustLine(List<String> lines, int index, String raw, String trimmed,
        ParseAccumulator acc) {
        Matcher panicNew = RUST_PANIC_NEW.matcher(trimmed);
        if (panicNew.matches()) {
            acc.causes.add(trimmed);
            acc.addFileFrame(raw, "rust", "panic", panicNew.group(1), parseIntOrZero(panicNew.group(2)),
                parseIntOrZero(panicNew.group(3)));
            return true;
        }
        // 旧格式把异常正文写在位置前面，路径和行列对应的分组会后移。
        Matcher panicOld = RUST_PANIC_OLD.matcher(trimmed);
        if (panicOld.matches()) {
            acc.causes.add(trimmed);
            acc.addFileFrame(raw, "rust", panicOld.group(1), panicOld.group(2), parseIntOrZero(panicOld.group(3)),
                parseIntOrZero(panicOld.group(4)));
            return true;
        }
        Matcher btAt = RUST_BACKTRACE_AT.matcher(raw);
        if (btAt.matches()) {
            // 回溯常把符号和位置分成两行，所以还要往上看一行。
            String symbol = lookBehindRustSymbol(lines, index);
            acc.addFileFrame(raw, "rust", symbol, btAt.group(1), parseIntOrZero(btAt.group(2)),
                parseIntOrZero(btAt.group(3)));
            return true;
        }
        Matcher arrow = RUST_ARROW_LOC.matcher(raw);
        // 编译器箭头指向的那一行只有位置，没有函数名。
        if (arrow.matches()) {
            acc.addFileFrame(raw, "rust", "", arrow.group(1), parseIntOrZero(arrow.group(2)),
                parseIntOrZero(arrow.group(3)));
            return true;
        }
        return false;
    }

    /** 两边的栈帧都可能以 at 开头，要先区分 Node 的路径和 Java 的类名。 */
    private static boolean tryMatchNodeAndJava(String raw, String trimmed, ParseAccumulator acc) {
        if (tryMatchNodeParen(raw, acc)) return true;
        // 匿名调用有时省略函数名和括号，只剩路径、行和列。
        Matcher nodeBare = NODE_BARE_FRAME.matcher(raw);
        if (nodeBare.matches()) {
            String location = nodeBare.group(1);
            String lang = inferJsOrTsLang(location);
            acc.addFileFrame(raw, lang, "<anonymous>", location, parseIntOrZero(nodeBare.group(2)),
                parseIntOrZero(nodeBare.group(3)));
            return true;
        }
        Matcher java = JAVA_FRAME.matcher(trimmed);
        if (!java.matches()) return false;
        String symbol = java.group(1);
        String fileName = java.group(2).strip();
        int line = parseIntOrZero(java.group(3));
        // Java 通常只给文件名，得结合包名才能从多个模块里找对文件。
        ResolvedPath resolved = acc.resolver.resolveJavaFrame(symbol, fileName);
        acc.frames.add(new RawFrame(new StackFrame(trimmed, "java", symbol, fileName, resolved.getPath(), line, 1,
            resolved.isInProject(), false), acc.causeSection));
        return true;
    }

    /** 有括号不一定是 Node 调用，再检查位置部分是否像脚本路径。 */
    private static boolean tryMatchNodeParen(String raw, ParseAccumulator acc) {
        Matcher nodeParen = NODE_PAREN_FRAME.matcher(raw);
        if (!nodeParen.matches()) return false;
        String location = nodeParen.group(2);
        if (!looksLikeJsLocation(location, nodeParen.group(4))) return false;
        String lang = inferJsOrTsLang(location);
        acc.addFileFrame(raw, lang, nodeParen.group(1).strip(), location, parseIntOrZero(nodeParen.group(3)),
            parseIntOrZero(nodeParen.group(4)));
        return true;
    }

    /** Python 的函数名常在本行，Go 的运行时堆栈则会把函数名放在上一行。 */
    private static boolean tryMatchPythonAndGo(List<String> lines, int index, String raw, String trimmed,
        ParseAccumulator acc) {
        Matcher py = PYTHON_FRAME.matcher(raw);
        if (py.matches()) {
            String symbol = py.group(3) == null ? "" : py.group(3).strip();
            acc.addFileFrame(raw, "python", symbol, py.group(1), parseIntOrZero(py.group(2)), 1);
            return true;
        }
        Matcher goLoc = GO_LOCATION_FRAME.matcher(raw);
        if (goLoc.matches()) {
            // 文件名和行号在这里，函数名要从前一行取。
            String symbol = lookBehindGoSymbol(lines, index);
            acc.addFileFrame(raw, "go", symbol, goLoc.group(1), parseIntOrZero(goLoc.group(2)), 1);
            return true;
        }
        // 编译失败的 Go 消息还带着列号和错误正文。
        Matcher goCompile = GO_COMPILER_LINE.matcher(trimmed);
        if (!goCompile.matches()) return false;
        acc.addFileFrame(raw, "go", goCompile.group(4).strip(), goCompile.group(1),
            parseIntOrZero(goCompile.group(2)), parseIntOrZero(goCompile.group(3)));
        acc.causes.add("Go 编译错误: " + goCompile.group(4).strip());
        return true;
    }

    /** 优先标出异常链里最靠里、又包含项目源码的那一段。 */
    private static List<StackFrame> finalizeRootCauseFlags(ParseAccumulator acc) {
        if (acc.frames.isEmpty()) {
            return List.of();
        }
        int deepestProjectSection = -1;
        for (RawFrame rf : acc.frames) {
            if (rf.getFrame().inProject() && rf.getCauseSection() > deepestProjectSection) {
                deepestProjectSection = rf.getCauseSection();
            }
        }
        // 整条链都没有项目帧时才取最后一段。
        int rootSection = deepestProjectSection >= 0 ? deepestProjectSection : acc.causeSection;
        List<StackFrame> result = new ArrayList<>(acc.frames.size());
        for (RawFrame rf : acc.frames) {
            StackFrame f = rf.getFrame();
            // 普通堆栈没有 Caused by 分段，不把所有行都标成根因。
            boolean isRoot = rf.getCauseSection() == rootSection && acc.causeSection > 0;
            result.add(new StackFrame(f.raw(), f.language(), f.symbol(), f.fileName(), f.path(), f.line(), f.column(),
                f.inProject(), isRoot));
        }
        return List.copyOf(result);
    }

    private static boolean looksLikeJsLocation(String location, String colGroup) {
        return colGroup != null || location.contains("/") || location.contains("\\") || location.startsWith("file://")
            || location.startsWith("http://") || location.startsWith("https://") || location.startsWith("node:");
    }

    /** 判断后缀前先去掉开发服务器附在脚本地址上的查询参数。 */
    private static String inferJsOrTsLang(String location) {
        String cleaned = StackTracePathResolver.cleanRawLocation(location).toLowerCase(Locale.ROOT);
        if (cleaned.endsWith(".ts") || cleaned.endsWith(".tsx") || cleaned.endsWith(".mts")
            || cleaned.endsWith(".cts")) {
            return "typescript";
        }
        return "javascript";
    }

    /** 上一行通常把实参也打出来了，取左括号前的函数名就够了。 */
    private static String lookBehindGoSymbol(List<String> lines, int index) {
        if (index <= 0) {
            return "";
        }
        String prev = lines.get(index - 1).strip();
        int paren = prev.indexOf('(');
        return paren > 0 ? prev.substring(0, paren) : prev;
    }

    private static String lookBehindRustSymbol(List<String> lines, int index) {
        if (index <= 0) {
            return "";
        }
        Matcher matcher = RUST_BACKTRACE_SYM.matcher(lines.get(index - 1));
        return matcher.matches() ? matcher.group(1).strip() : "";
    }

    /** 错误日志可能来自另一种系统，两种分隔符都要认。 */
    private static String extractFileName(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String slash = path.replace('\\', '/');
        int idx = slash.lastIndexOf('/');
        return idx >= 0 ? slash.substring(idx + 1) : slash;
    }

    /** 过长的行列数字不直接转成整数，缺失或无效用 0 表示。 */
    private static int parseIntOrZero(String digits) {
        if (digits == null || digits.isBlank() || digits.length() > 9) {
            return 0;
        }
        return Math.max(0, Integer.parseInt(digits.strip()));
    }

    @Getter
    private static class RawFrame {
        private final StackFrame frame; // 初步解析出的堆栈帧
        private final int causeSection; // 所属 Caused by 分段序号

        RawFrame(StackFrame frame, int causeSection) {
            this.frame = frame;
            this.causeSection = causeSection;
        }
    }

    private static class ParseAccumulator {
        final StackTracePathResolver resolver; // 工作区路径映射器
        final List<String> causes = new ArrayList<>(); // 累计异常与编译错误头
        final List<RawFrame> frames = new ArrayList<>(); // 累计调用帧
        int causeSection; // 当前所处的 Caused by 深度

        ParseAccumulator(StackTracePathResolver resolver) {
            this.resolver = resolver;
        }

        /** 找不到项目内的实际文件也保留原始位置，方便用户自己查看日志。 */
        void addFileFrame(String raw, String lang, String symbol, String rawLocation, int line, int col) {
            ResolvedPath resolved = resolver.resolveFileLocation(rawLocation);
            String cleaned = StackTracePathResolver.cleanRawLocation(rawLocation);
            String fileName = extractFileName(resolved.getPath().isEmpty() ? cleaned : resolved.getPath());
            int safeCol = col > 0 ? col : 1;
            frames.add(new RawFrame(new StackFrame(raw.strip(), lang, symbol == null ? "" : symbol, fileName,
                resolved.getPath(), line, safeCol, resolved.isInProject(), false), causeSection));
        }
    }
}
