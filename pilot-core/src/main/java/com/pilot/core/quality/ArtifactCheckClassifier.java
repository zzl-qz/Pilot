package com.pilot.core.quality;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 独立交付成果（HTML/SVG/JSON/文档等）的轻量校验命令识别器：
 * 识别标记校验器、检查脚本与带校验意图的内联脚本，同时严格拒绝无目标探测与纯读文件命令
 */
final class ArtifactCheckClassifier {

    private static final Set<String> INSPECTION_FLAGS = Set.of(
            "-v", "--version", "-version", "version", "-h", "--help", "help",
            "--dry-run", "--list-tests", "--listtests"); // 版本与帮助探测参数
    private static final Set<String> MARKUP_VALIDATORS = Set.of(
            "xmllint", "tidy", "htmlhint", "html-validate", "vnu", "stylelint", "jsonlint", "jq"); // 专用标记校验工具
    private static final Set<String> PYTHON_MARKUP_MODULES = Set.of("json.tool", "html.parser"); // Python 内置校验模块
    private static final Set<String> NODE_INLINE_FLAGS = Set.of("-e", "--eval", "-p", "--print"); // Node 内联代码标志
    private static final Set<String> PYTHON_INLINE_FLAGS = Set.of("-c", "--command"); // Python 内联代码标志
    private static final Set<String> NODE_SERVER_STEMS = Set.of(
            "server", "serve", "dev", "start", "preview", "watch"); // 服务/预览脚本主干名
    private static final Pattern NODE_SCRIPT_CHECK_STEM = Pattern.compile(
            "^(?:(?:check|verify|validate|lint|audit|test|smoke|spec|inspect|parse)(?:$|[-_].*)"
                    + "|.*[-_](?:check|verify|validate|lint|audit|test|smoke|spec))$"); // 检查型 Node 脚本名模式
    private static final List<String> JS_VALIDATION_SIGNALS = List.of(
            "new function", "vm.script", "vm.compilefunction", "json.parse", "domparser", "regexp",
            ".match(", ".matchall(", ".test(", ".includes(", ".indexof(", ".startswith(", ".endswith(",
            "assert", "throw ", "process.exit", "if (", "if(", ".length", "check", "valid", "verify",
            "parse", "count", "error", "missing", "balanced"); // JS 内联校验信号
    private static final List<String> PYTHON_VALIDATION_SIGNALS = List.of(
            "elementtree", "et.parse", "htmlparser", "xml.", "json.load", "json.loads", "beautifulsoup",
            "lxml", "re.", "assert", "raise ", "sys.exit", "if ", "len(", "check", "valid", "verify",
            "parse", "count", "error", "missing"); // Python 内联校验信号
    private static final Pattern DELIVERABLE_PATH_TOKEN = Pattern.compile(
            "[A-Za-z0-9_./\\\\-]+\\.(?:html?|svg|md|txt|csv|json|pdf|docx|xlsx|pptx)",
            Pattern.CASE_INSENSITIVE); // 命令中引用的交付文件路径模式
    private static final Pattern NODE_FS_READ = Pattern.compile(
            "(?:readfilesync|readfile|readdirsync|createreadstream|statsync|fs\\.)"); // Node 文件读取模式
    private static final Pattern PYTHON_FILE_READ = Pattern.compile(
            "(?:open\\(|path\\(|et\\.parse|read_text|read_bytes)"); // Python 文件读取模式
    private static final Pattern HEREDOC_MARKER = Pattern.compile(
            "<<-?\\s*['\"]?([A-Za-z_][A-Za-z0-9_-]{0,63})['\"]?"); // Shell heredoc 边界标记

    private ArtifactCheckClassifier() {
    }

    static boolean isPassingArtifactCheck(String summary, String artifactPath) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        Matcher matcher = ShellCommandSupport.matchSummary(summary);
        return matcher.matches() && "0".equals(matcher.group(2))
                && isArtifactCheckCommand(matcher.group(1), artifactPath);
    }

    static boolean isPassingArtifactCheck(String command, int exitCode, String artifactPath) {
        return exitCode == 0 && isArtifactCheckCommand(command, artifactPath);
    }

    static boolean isFailingArtifactCheck(String command, int exitCode, String artifactPath) {
        return exitCode != 0 && isArtifactCheckCommand(command, artifactPath);
    }

    static boolean isFailingArtifactCheck(String summary, String artifactPath) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        Matcher matcher = ShellCommandSupport.matchSummary(summary);
        return matcher.matches() && !"0".equals(matcher.group(2))
                && isArtifactCheckCommand(matcher.group(1), artifactPath);
    }

    /**
     * 从命令文本或内联脚本中提取引用的交付成果相对路径（去重保序）
     */
    static List<String> extractReferencedPaths(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        Matcher matcher = DELIVERABLE_PATH_TOKEN.matcher(command);
        while (matcher.find()) {
            String normalized = VerificationFileClassifier.normalizeArtifactPath(matcher.group());
            if (!normalized.isEmpty() && !paths.contains(normalized)) {
                paths.add(normalized);
            }
        }
        return List.copyOf(paths);
    }

    private static boolean isArtifactCheckCommand(String command, String artifactPath) {
        if (command == null || command.isBlank() || artifactPath == null || artifactPath.isBlank()) {
            return false;
        }
        String target = VerificationFileClassifier.normalizeArtifactPath(artifactPath);
        if (target.isEmpty()) {
            return false;
        }

        // 1. 若含多行输入，仅接受语法完整的 heredoc 脚本块
        String[] headerAndBody = splitHeaderAndHeredoc(command.strip());
        if (headerAndBody == null) return false;
        String header = headerAndBody[0];
        String heredocBody = headerAndBody[1];

        // 2. 先校验 && 串行链与常规工程校验命令
        List<String> rawSegments = ShellCommandSupport.splitAndChain(header).orElse(List.of());
        if (rawSegments.isEmpty()) {
            return false;
        }
        if (heredocBody.isEmpty() && VerificationCommandClassifier.classifyCommand(header, null).qualifies()
                && !hasDeliverableTargetMismatch(header, target)) {
            return true;
        }
        if (!VerificationFileClassifier.isArtifactDeliverable(target)) {
            return false;
        }

        // 3. 逐段检查专用标记校验器、检查型 Node 脚本及带校验信号的内联脚本
        for (String rawSegment : rawSegments) {
            List<String> tokens = ShellCommandSupport.stripEnvPrefix(ShellCommandSupport.tokenizeQuoted(rawSegment));
            if (tokens.isEmpty() || hasInspectionFlagBeforePayload(tokens)) {
                continue;
            }
            String executable = ShellCommandSupport.bare(tokens.getFirst().toLowerCase(Locale.ROOT));
            List<String> args = tokens.subList(1, tokens.size());
            if (isMarkupValidator(executable, args, target) || isArtifactNodeScript(executable, args, target)
                    || ("node".equals(executable) && isInlineScriptCheck(args, heredocBody, target, NODE_INLINE_FLAGS,
                            "--eval=", NODE_FS_READ, JS_VALIDATION_SIGNALS))
                    || (("python".equals(executable) || "python3".equals(executable)) && isInlineScriptCheck(args,
                            heredocBody, target, PYTHON_INLINE_FLAGS, null, PYTHON_FILE_READ,
                            PYTHON_VALIDATION_SIGNALS))) {
                return true;
            }
        }
        return false;
    }

    private static String[] splitHeaderAndHeredoc(String raw) {
        if (raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0) return new String[] {raw, ""};
        return extractHeredoc(raw);
    }

    private static String[] extractHeredoc(String raw) {
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        int newline = normalized.indexOf('\n');
        String firstLine = normalized.substring(0, newline);
        Matcher heredoc = HEREDOC_MARKER.matcher(firstLine);
        if (!heredoc.find()) {
            return null;
        }
        String delimiter = heredoc.group(1);
        String[] lines = normalized.substring(newline + 1).split("\n", -1);
        int closing = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].strip().equals(delimiter)) {
                closing = i;
                break;
            }
        }
        if (closing < 0) {
            return null;
        }
        String header = (firstLine.substring(0, heredoc.start()).strip() + " "
                + firstLine.substring(heredoc.end()).strip()).strip();
        String body = String.join("\n", Arrays.asList(lines).subList(0, closing));
        return new String[] {header, body};
    }

    private static boolean hasDeliverableTargetMismatch(String command, String target) {
        List<String> refs = extractReferencedPaths(command);
        if (refs.isEmpty()) {
            return false;
        }
        return refs.stream().noneMatch(ref -> matchesArtifactPath(ref, target));
    }

    private static boolean isMarkupValidator(String executable, List<String> args, String target) {
        if (!"python".equals(executable) && !"python3".equals(executable)) {
            return MARKUP_VALIDATORS.contains(executable)
                    && targetsArtifactInText(String.join(" ", args), target, false);
        }
        return args.size() >= 3 && "-m".equals(args.getFirst())
                && PYTHON_MARKUP_MODULES.contains(args.get(1).toLowerCase(Locale.ROOT))
                && targetsArtifactInText(String.join(" ", args.subList(2, args.size())), target, false);
    }

    private static boolean isArtifactNodeScript(String executable, List<String> args, String target) {
        if (!"node".equals(executable) || args.isEmpty()) {
            return false;
        }
        int idx = 0;
        while (idx < args.size() && args.get(idx).startsWith("-")) {
            if (NODE_INLINE_FLAGS.contains(args.get(idx)) || args.get(idx).startsWith("--eval=")) {
                return false;
            }
            idx++;
        }
        if (idx >= args.size()) {
            return false;
        }
        String scriptPath = args.get(idx);
        String stem = ShellCommandSupport.scriptName(ShellCommandSupport.bare(scriptPath.toLowerCase(Locale.ROOT)));
        if (NODE_SERVER_STEMS.contains(stem)) {
            return false;
        }
        boolean checkScript = NODE_SCRIPT_CHECK_STEM.matcher(stem).matches();
        String restArgs = String.join(" ", args.subList(idx + 1, args.size()));
        if (checkScript) {
            return !hasDeliverableTargetMismatch(restArgs, target);
        }
        return !restArgs.isBlank() && targetsArtifactInText(restArgs, target, false);
    }

    private static boolean isInlineScriptCheck(List<String> args, String heredocBody, String target,
            Set<String> inlineFlags, String equalsPrefix, Pattern fileReadPattern, List<String> signals) {
        String payload = null;
        int restStart = args.size();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (inlineFlags.contains(arg) && i + 1 >= args.size()) return false;
            if (inlineFlags.contains(arg)) {
                payload = args.get(i + 1);
                restStart = i + 2;
                break;
            }
            if (equalsPrefix != null && arg.startsWith(equalsPrefix)) {
                payload = arg.substring(equalsPrefix.length());
                restStart = i + 1;
                break;
            }
        }
        if (payload == null && !heredocBody.isBlank()) {
            payload = heredocBody;
            restStart = args.size();
        }
        if (payload == null || payload.isBlank()) {
            return false;
        }
        String combined = restStart < args.size()
                ? payload + " " + String.join(" ", args.subList(restStart, args.size())) : payload;
        String lowerPayload = payload.toLowerCase(Locale.ROOT);
        boolean readsGenericFile = fileReadPattern.matcher(lowerPayload).find();
        return targetsArtifactInText(combined, target, readsGenericFile) && containsAnySignal(lowerPayload, signals);
    }

    private static boolean targetsArtifactInText(String text, String target, boolean allowGenericRead) {
        List<String> refs = extractReferencedPaths(text);
        if (!refs.isEmpty()) {
            return refs.stream().anyMatch(ref -> matchesArtifactPath(ref, target));
        }
        if (allowGenericRead) {
            return true;
        }
        String leaf = VerificationFileClassifier.leafName(target);
        return !leaf.isEmpty() && text.toLowerCase(Locale.ROOT).contains(leaf);
    }

    private static boolean matchesArtifactPath(String ref, String target) {
        String normalizedRef = VerificationFileClassifier.normalizeArtifactPath(ref);
        String normalizedTarget = VerificationFileClassifier.normalizeArtifactPath(target);
        if (normalizedRef.isEmpty() || normalizedTarget.isEmpty()) {
            return false;
        }
        if (normalizedRef.contains("/")) {
            return normalizedTarget.equals(normalizedRef) || normalizedTarget.endsWith("/" + normalizedRef);
        }
        return VerificationFileClassifier.leafName(normalizedTarget).equals(normalizedRef);
    }

    private static boolean hasInspectionFlagBeforePayload(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (INSPECTION_FLAGS.contains(lower)) {
                return true;
            }
            if (NODE_INLINE_FLAGS.contains(lower) || "-c".equals(lower) || "--command".equals(lower)
                    || lower.startsWith("--eval=")) {
                return false;
            }
        }
        return false;
    }

    private static boolean containsAnySignal(String lowerText, List<String> signals) {
        for (String signal : signals) {
            if (lowerText.contains(signal)) {
                return true;
            }
        }
        return false;
    }
}
