package com.pilot.core.quality;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.util.FileNames;

/**
 * Classifies command summaries that can actually verify a code change.
 *
 * <p>A successful process is not automatically a successful verification: commands such as
 * {@code git status}, {@code node --version}, and {@code cargo metadata} only inspect the
 * environment. Keeping the classification here gives every completion policy the same typed,
 * conservative definition instead of relying on an {@code exit 0} suffix alone.
 */
public final class VerificationCheck {
    public enum Kind {
        TEST, BUILD, STATIC_ANALYSIS, FORMAT_CHECK, OTHER;

        public boolean qualifies() {
            // 格式/空白检查只能满足 lint 门，不能证明功能正确。
            return this == TEST || this == BUILD || this == STATIC_ANALYSIS;
        }
    }

    private static final Pattern SUMMARY = Pattern.compile("^(.*) → exit (-?\\d+)\\z", Pattern.DOTALL);
    private static final Pattern ENV_ASSIGNMENT = Pattern.compile("^[a-z_][a-z0-9_]*=.*$");
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env");
    private static final Set<String> TEST_RUNNERS = Set.of("jest", "vitest", "mocha", "ava", "jasmine", "playwright",
        "cypress", "pytest", "unittest", "rspec", "phpunit");
    private static final Set<String> ANALYZERS = Set.of("tsc", "eslint", "mypy", "pyright", "ruff", "checkstyle",
        "detekt", "shellcheck", "flake8", "pylint", "rubocop", "phpstan", "psalm");
    private static final Set<String> RUN_WRAPPERS = Set.of("uv", "poetry", "pipenv");
    private static final Set<String> SCRIPT_TESTS =
        Set.of("test", "e2e", "integration", "smoke", "behavior", "behaviour");
    private static final Set<String> SCRIPT_BUILDS = Set.of("build", "compile", "package", "assemble");
    private static final Set<String> SCRIPT_CHECKS = Set.of("lint", "typecheck", "check", "verify");
    private static final Set<String> INSPECTION_FLAGS = Set.of("-v", "--version", "-version", "version", "-h", "--help",
        "help", "--dry-run", "--list-tests", "--listtests");
    private static final Set<String> DISCOVERY_FLAGS = Set.of("--list", "--listtests", "--list-tests", "--collect-only",
        "--collectonly", "--co", "--no-run", "--dry-run", "--test-dry-run", "--showconfig");
    private static final Pattern SKIP_TESTS = Pattern.compile("-d(?:skiptests|maven\\.test\\.skip)(?:=(?!false$).*)?");
    private static final Set<String> MAVEN_SKIP_TEST_FLAGS = Set.of("-dskiptests", "-dskiptests=true",
        "-dmaven.test.skip", "-dmaven.test.skip=true", "-dmaven.test.skip.exec", "-dmaven.test.skip.exec=true");
    private static final Set<String> PYTEST_DRY_RUN_FLAGS = Set.of("--collect-only", "--co");
    private static final Set<String> MAVEN_OUTPUT_OPTIONS =
        Set.of("-q", "--quiet", "-B", "--batch-mode", "-e", "--errors", "-X", "--debug", "-DfailIfNoTests=false",
            "-Dsurefire.failIfNoSpecifiedTests=false", "-Dsurefire.useFile=false", "-Dsurefire.useFile=true",
            "-DredirectTestOutputToFile=false", "-DredirectTestOutputToFile=true");
    private static final Set<String> SHELL_WRAPPERS = Set.of("bash", "sh", "zsh");
    private static final Set<String> BUILD_WRAPPER_SCRIPTS = Set.of("mvnw", "gradlew");
    private static final Set<String> ARTIFACT_DELIVERABLE_SUFFIXES =
        Set.of(".html", ".htm", ".svg", ".md", ".txt", ".csv", ".json", ".pdf", ".docx", ".xlsx", ".pptx");
    private static final Set<String> MARKUP_VALIDATORS =
        Set.of("xmllint", "tidy", "htmlhint", "html-validate", "vnu", "stylelint", "jsonlint", "jq");
    private static final Set<String> NODE_INLINE_FLAGS = Set.of("-e", "--eval", "-p", "--print");
    private static final Set<String> PYTHON_INLINE_FLAGS = Set.of("-c", "--command");
    private static final Set<String> NODE_SERVER_STEMS = Set.of("server", "serve", "dev", "start", "preview", "watch");
    private static final Pattern NODE_SCRIPT_CHECK_STEM = Pattern.compile(
        "^(?:(?:check|verify|validate|lint|audit|test|smoke|spec|inspect|parse)(?:$|[-_].*)|.*[-_](?:check|verify|validate|lint|audit|test|smoke|spec))$");
    private static final List<String> JS_VALIDATION_SIGNALS = List.of("new function", "vm.script", "vm.compilefunction",
        "json.parse", "domparser", "regexp", ".match(", ".matchall(", ".test(", ".includes(", ".indexof(",
        ".startswith(", ".endswith(", "assert", "throw ", "process.exit", "if (", "if(", ".length", "check", "valid",
        "verify", "parse", "count", "error", "missing", "balanced");
    private static final List<String> PYTHON_VALIDATION_SIGNALS = List.of("elementtree", "et.parse", "htmlparser",
        "xml.", "json.load", "json.loads", "beautifulsoup", "lxml", "re.", "assert", "raise ", "sys.exit", "if ",
        "len(", "check", "valid", "verify", "parse", "count", "error", "missing");
    private static final Pattern DELIVERABLE_PATH_TOKEN = Pattern
        .compile("[A-Za-z0-9_./\\\\-]+\\.(?:html?|svg|md|txt|csv|json|pdf|docx|xlsx|pptx)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NODE_FS_READ =
        Pattern.compile("(?:readfilesync|readfile|readdirsync|createreadstream|statsync|fs\\.)");
    private static final Pattern PYTHON_FILE_READ =
        Pattern.compile("(?:open\\(|path\\(|et\\.parse|read_text|read_bytes)");
    private static final Pattern HEREDOC_MARKER = Pattern.compile("<<-?\\s*['\"]?([A-Za-z_][A-Za-z0-9_-]{0,63})['\"]?");
    /** 只改这些后缀的文档或办公/PDF 交付物不算「改了代码」，不强制跑工程构建或单元测试。 */
    private static final Set<String> DOC_SUFFIXES =
        Set.of(".md", ".txt", ".rst", ".adoc", ".docx", ".xlsx", ".pptx", ".pdf");
    /** 独立文档/展示 HTML 后缀；位于文档或报告目录（或工作区根目录的独立展示页）时不触发仓库工程构建门禁。 */
    private static final Set<String> HTML_SUFFIXES = Set.of(".html", ".htm");
    /** 明确属于工程源码或模板视图的目录段；命中时其中的 HTML 仍按可验证代码处理。 */
    private static final Set<String> SOURCE_CODE_DIRS =
        Set.of("src", "test", "tests", "e2e", "spec", "specs", "__tests__", "templates", "views");
    /** 纯文档、报告或交付产物目录段；其中的静态 HTML 不强逼跑工程构建门禁。 */
    private static final Set<String> DOC_HTML_DIRS =
        Set.of("docs", "doc", "documentation", "reports", "report", "artifacts", "artifact", "examples", "notes");
    /** 图片/字体/锁文件/纯数据等非代码资源，不触发构建或测试门。 */
    private static final Set<String> ASSET_SUFFIXES =
        Set.of(".png", ".jpg", ".jpeg", ".gif", ".webp", ".avif", ".ico", ".svg", ".woff", ".woff2", ".ttf", ".otf",
            ".map", ".lock", ".snap", ".csv", ".tsv", ".log", ".example", ".sample");
    /** 纯仓库元信息文件（非可执行代码），改动不强制跑构建或测试。 */
    private static final Set<String> META_FILE_NAMES = Set.of(".gitignore", ".gitattributes", ".editorconfig",
        ".dockerignore", ".npmignore", "license", "license.txt", "notice", "authors", "changelog");
    private static final Pattern ROUTINE_VCS_GOAL = Pattern.compile(
        "(?:提交(?:代码|改动|变更)|(?:把|将)?(?:代码|改动|变更).{0,10}(?:提交|推送)"
            + "|按(?:照)?功能.{0,8}(?:拆分.{0,4})?提交|拆分.{0,8}提交|提交.{0,6}推送"
            + "|推送.{0,12}(?:分支|远程|master|dev|代码|上去|一下)|合并分支|切换分支|拉取(?:代码|最新)|整理提交" + "|git\\s*(?:提交|推送|拉取|合并|变基|切分支)"
            + "|\\bgit\\s+(?:commit|push|pull|merge|rebase|cherry-pick|branch|tag|stash|reset|checkout)\\b"
            + "|\\b(?:commit\\s+(?:and\\s+)?push|split\\s+commits?|push\\s+(?:to\\s+)?(?:origin|remote|master|main|dev))\\b)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern VCS_CODING_OR_DIAGNOSTIC_OVERRIDE = Pattern.compile(
        "(?:修复|实现|新增|重构|开发|改造|优化|添加|增加|补全|完善|编写|升级|排查|根因|架构|选型|复盘|事故|诊断"
            + "|\\b(?:fix|implement|refactor|debug|optimize|upgrade|root\\s*cause|architecture|incident|postmortem|bug)\\b)",
        Pattern.CASE_INSENSITIVE);

    private VerificationCheck() {
    }

    /** 提取归一化后的验证命令键，用于按命令维度追踪最新通过/失败状态，避免不相关命令掩盖失败测试。 */
    public static String commandKey(String checkLine) {
        if (checkLine == null || checkLine.isBlank()) {
            return "";
        }
        String text = checkLine.strip();
        int arrow = Math.max(text.lastIndexOf('→'), text.lastIndexOf(" -> "));
        String cmd = arrow >= 0 ? text.substring(0, arrow).strip() : text;
        // 保留模块、配置、路径与选择器的大小写。只折叠确定不改变所选测试的 Maven 参数。
        String[] tokens = cmd.split("\\s+");
        if (tokens.length < 2 || !Set.of("mvn", "mvnw").contains(bare(tokens[0].toLowerCase(Locale.ROOT)))
            || cmd.contains("&&") || cmd.contains("\"") || cmd.contains("'")) {
            return cmd;
        }
        return Arrays.stream(tokens).filter(arg -> !MAVEN_OUTPUT_OPTIONS.contains(arg))
            .collect(Collectors.joining(" "));
    }

    /** 按命令维度更新最新通过/失败状态，返回是否仍存在未恢复的失败命令。 */
    public static boolean updateCommandStatuses(Map<String, Boolean> statusByCommand, Collection<String> checks) {
        if (checks != null) {
            for (String line : checks) {
                String key = commandKey(line);
                if (key.isEmpty()) {
                    continue;
                }
                if (isFailing(line)) {
                    statusByCommand.put(key, false);
                } else if (passingKind(line).qualifies()) {
                    statusByCommand.put(key, true);
                    // 后续通过的同级或更宽覆盖命令（如补上 -am 或跑通整模块测试）自然覆盖同范围的前序失败，
                    // 避免 `mvn -pl mod test` 因缺 -am 失败后，即便 `mvn -pl mod -am test` 全绿仍被死锁。
                    for (Map.Entry<String, Boolean> entry : statusByCommand.entrySet()) {
                        if (Boolean.FALSE.equals(entry.getValue()) && supersedes(key, entry.getKey())) {
                            entry.setValue(true);
                        }
                    }
                }
            }
        }
        return statusByCommand.values().stream().anyMatch(passed -> !passed);
    }

    /** 判断一次已通过的验证命令键是否严格覆盖（等同或更宽范围）先前失败的验证命令键。 */
    public static boolean supersedes(String passingKey, String failingKey) {
        if (passingKey == null || failingKey == null || passingKey.isBlank() || failingKey.isBlank()) {
            return false;
        }
        if (passingKey.equals(failingKey)) {
            return true;
        }
        MavenScope passing = parseMavenScope(passingKey);
        MavenScope failing = parseMavenScope(failingKey);
        if (passing == null || failing == null || passing.rank < failing.rank) {
            return false;
        }
        boolean modulesCovered =
            passing.modules.isEmpty() || (!failing.modules.isEmpty() && passing.modules.containsAll(failing.modules));
        if (!modulesCovered || !passing.extraOptions.equals(failing.extraOptions)) {
            return false;
        }
        return passing.testSelector.isEmpty() || passing.testSelector.equals(failing.testSelector);
    }

    private record MavenScope(int rank, Set<String> modules, String testSelector, Set<String> extraOptions) {
    }

    private static final Set<String> MAVEN_BROADENING_OPTIONS =
        Set.of("-am", "--also-make", "-amd", "--also-make-dependents");

    private static MavenScope parseMavenScope(String command) {
        if (hasShellMetachars(command)) {
            return null;
        }
        String[] tokens = command.strip().split("\\s+");
        if (tokens.length < 2 || !Set.of("mvn", "mvnw").contains(bare(tokens[0].toLowerCase(Locale.ROOT)))) {
            return null;
        }
        int rank = 0;
        boolean skipTests = false;
        Set<String> modules = new HashSet<>();
        Set<String> extraOptions = new HashSet<>();
        String testSelector = "";
        for (int i = 1; i < tokens.length; i++) {
            String tok = tokens[i];
            String lower = tok.toLowerCase(Locale.ROOT);
            if (isMavenSkipTestFlag(lower)) {
                skipTests = true;
            } else if (isIgnorableMavenScopeFlag(tok)) {
                // -am/-amd 只会扩大或等同构建覆盖，不缩小已选模块的测试范围。
            } else if ("-pl".equals(tok) || "--projects".equals(tok)) {
                if (i + 1 >= tokens.length) {
                    return null;
                }
                addCsvTokens(modules, tokens[++i]);
            } else if (tok.startsWith("-Dtest=") || tok.startsWith("-Dit.test=")) {
                testSelector = tok;
            } else if (tok.startsWith("-")) {
                extraOptions.add(tok);
            } else {
                rank = Math.max(rank, mavenGoalRank(lower));
            }
        }
        int effectiveRank = skipTests && rank >= 3 ? 2 : rank;
        return effectiveRank > 0
            ? new MavenScope(effectiveRank, Set.copyOf(modules), testSelector, Set.copyOf(extraOptions)) : null;
    }

    private static boolean hasShellMetachars(String command) {
        return command.contains("&&") || command.contains("||") || command.contains(";") || command.contains("|")
            || command.contains("\"") || command.contains("'");
    }

    private static boolean isMavenSkipTestFlag(String lower) {
        return MAVEN_SKIP_TEST_FLAGS.contains(lower) || SKIP_TESTS.matcher(lower).matches();
    }

    private static boolean isIgnorableMavenScopeFlag(String tok) {
        return MAVEN_BROADENING_OPTIONS.contains(tok) || MAVEN_OUTPUT_OPTIONS.contains(tok);
    }

    private static void addCsvTokens(Set<String> target, String csv) {
        for (String item : csv.split(",")) {
            String trimmed = item.strip();
            if (!trimmed.isEmpty()) {
                target.add(trimmed);
            }
        }
    }

    private static int mavenGoalRank(String goal) {
        return switch (goal) {
            case "test", "package", "verify", "install", "surefire:test" -> 3;
            case "test-compile" -> 2;
            case "compile" -> 1;
            default -> 0;
        };
    }

    /** 判断任务目标是否属于纯 Git/VCS 操作（提交、拆分提交、推送、合分支等），未包含编码修改或排障诊断意图。 */
    public static boolean isRoutineVcsTask(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        return ROUTINE_VCS_GOAL.matcher(goal).find() && !VCS_CODING_OR_DIAGNOSTIC_OVERRIDE.matcher(goal).find();
    }

    /** 改动里是否包含需要构建/测试验证的代码文件；纯文档、元信息、非代码资源、独立静态展示 HTML 与临时文件不强制校验。 */
    public static boolean touchesVerifiableCode(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
        return changedFiles.stream().anyMatch(VerificationCheck::isVerifiableFile);
    }

    public static boolean isVerifiableFile(String path) {
        if (path == null || path.isBlank() || scratchToken(path) != null) {
            return false;
        }
        String normalized = path.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isEmpty() || normalized.startsWith(".pilot/workflows/")
            || normalized.contains("/.pilot/workflows/") || normalized.startsWith(".pilot/e2e/")
            || normalized.contains("/.pilot/e2e/") || isLocalRuntimeConfigPath(normalized)) {
            return false;
        }
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (META_FILE_NAMES.contains(leaf)) {
            return false;
        }
        if (DOC_SUFFIXES.stream().anyMatch(normalized::endsWith)
            || ASSET_SUFFIXES.stream().anyMatch(normalized::endsWith)) {
            return false;
        }
        if (HTML_SUFFIXES.stream().anyMatch(normalized::endsWith)) {
            return !isStandaloneDocHtml(normalized, slash, leaf);
        }
        return true;
    }

    private static boolean isStandaloneDocHtml(String normalized, int lastSlash, String leaf) {
        if (lastSlash < 0) {
            // 根目录下的 index.html / index.htm 常见为前端工程入口；其余根目录独立 *.html 视为展示文档产物。
            return !"index.html".equals(leaf) && !"index.htm".equals(leaf);
        }
        String[] segments = normalized.substring(0, lastSlash).split("/");
        for (String segment : segments) {
            if (SOURCE_CODE_DIRS.contains(segment)) {
                return false;
            }
            if (DOC_HTML_DIRS.contains(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 命中隐藏临时/暂存目录段（如 {@code .tmp}、{@code .tmp-*}、{@code .tmp_*}、{@code .*-tmp}、{@code .*_tmp}、
     * {@code .scratch}、{@code .scratch-*}、{@code .scratch_*}）或备份后缀（{@code .tmp/.bak/.orig/.rej}）时返回对应标识词。
     */
    public static String scratchToken(String rawPath) {
        return FileNames.scratchToken(rawPath);
    }

    /**
     * 判断路径是否位于本地运行期临时配置目录（如 {@code .local-run/}、{@code .pilot-run/}）：
     * 这些目录承载本地启动覆盖配置而非仓库源码，不应触发代码验证过期（{@code CHECKS_STALE}）也不应被强制删除。
     */
    public static boolean isLocalRuntimeConfigPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = rawPath.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String segment : normalized.split("/")) {
            if (segment.equals(".local-run") || segment.startsWith(".local-run-") || segment.equals(".local_run")
                || segment.equals(".pilot-run") || segment.startsWith(".pilot-run-")) {
                return true;
            }
        }
        return false;
    }

    /** 是否属于可发布交付的独立文档/可视化成果（而非工程源码）。 */
    public static boolean isArtifactDeliverable(String path) {
        if (path == null || path.isBlank() || scratchToken(path) != null) {
            return false;
        }
        String normalized = normalizeArtifactPath(path);
        return ARTIFACT_DELIVERABLE_SUFFIXES.stream().anyMatch(normalized::endsWith);
    }

    /**
     * 校验汇总是否构成针对指定交付成果的真实通过检查（允许通用测试/构建/静态检查，
     * 也允许针对独立文档/HTML/SVG 产物的轻量静态/脚本/标记检查，但严格拒绝无目标探测与纯读文件命令）。
     */
    public static boolean isPassingArtifactCheck(String summary, String artifactPath) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        Matcher matcher = SUMMARY.matcher(summary.strip());
        return matcher.matches() && "0".equals(matcher.group(2))
            && isArtifactCheckCommand(matcher.group(1), artifactPath);
    }

    /** 基于完整命令行与真实退出码判断是否通过了针对指定成果的校验。 */
    public static boolean isPassingArtifactCheck(String command, int exitCode, String artifactPath) {
        return exitCode == 0 && isArtifactCheckCommand(command, artifactPath);
    }

    /** 基于完整命令行与非 0 退出码判断是否针对指定成果运行了校验但未通过。 */
    public static boolean isFailingArtifactCheck(String command, int exitCode, String artifactPath) {
        return exitCode != 0 && isArtifactCheckCommand(command, artifactPath);
    }

    /** 校验汇总是否为针对指定成果的失败校验记录。 */
    public static boolean isFailingArtifactCheck(String summary, String artifactPath) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        Matcher matcher = SUMMARY.matcher(summary.strip());
        return matcher.matches() && !"0".equals(matcher.group(2))
            && isArtifactCheckCommand(matcher.group(1), artifactPath);
    }

    /** 从命令文本或内联脚本中提取引用的交付成果相对路径（去重保序）。 */
    public static List<String> extractReferencedPaths(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        Matcher matcher = DELIVERABLE_PATH_TOKEN.matcher(command);
        while (matcher.find()) {
            String normalized = normalizeArtifactPath(matcher.group());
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
        String target = normalizeArtifactPath(artifactPath);
        if (target.isEmpty()) {
            return false;
        }
        String header = command.strip();
        String heredocBody = "";
        if (header.indexOf('\n') >= 0 || header.indexOf('\r') >= 0) {
            String normalized = header.replace("\r\n", "\n").replace('\r', '\n');
            int newline = normalized.indexOf('\n');
            String firstLine = normalized.substring(0, newline);
            Matcher heredoc = HEREDOC_MARKER.matcher(firstLine);
            if (!heredoc.find()) {
                return false;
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
                return false;
            }
            header = firstLine.substring(0, heredoc.start()).strip() + " " + firstLine.substring(heredoc.end()).strip();
            header = header.strip();
            heredocBody = String.join("\n", Arrays.asList(lines).subList(0, closing));
        }
        List<String> rawSegments = splitAndChain(header).orElse(List.of());
        if (rawSegments.isEmpty()) {
            return false;
        }
        if (heredocBody.isEmpty() && classifyCommand(header).qualifies()
            && !hasDeliverableTargetMismatch(header, target)) {
            return true;
        }
        if (!isArtifactDeliverable(target)) {
            return false;
        }
        for (String rawSegment : rawSegments) {
            List<String> tokens = stripEnvPrefixQuoted(tokenizeQuoted(rawSegment));
            if (tokens.isEmpty() || hasInspectionFlagBeforePayload(tokens)) {
                continue;
            }
            String executable = bare(tokens.getFirst().toLowerCase(Locale.ROOT));
            List<String> args = tokens.subList(1, tokens.size());
            if (isMarkupValidator(executable, args, target) || isArtifactNodeScript(executable, args, target)
                || ("node".equals(executable) && isInlineScriptCheck(args, heredocBody, target, NODE_INLINE_FLAGS,
                    "--eval=", NODE_FS_READ, JS_VALIDATION_SIGNALS))
                || (("python".equals(executable) || "python3".equals(executable)) && isInlineScriptCheck(args,
                    heredocBody, target, PYTHON_INLINE_FLAGS, null, PYTHON_FILE_READ, PYTHON_VALIDATION_SIGNALS))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeliverableTargetMismatch(String command, String target) {
        List<String> refs = extractReferencedPaths(command);
        if (refs.isEmpty()) {
            return false;
        }
        return refs.stream().noneMatch(ref -> matchesArtifactPath(ref, target));
    }

    private static boolean isMarkupValidator(String executable, List<String> args, String target) {
        if ("python".equals(executable) || "python3".equals(executable)) {
            if (args.size() >= 3 && "-m".equals(args.getFirst())
                && Set.of("json.tool", "html.parser").contains(args.get(1).toLowerCase(Locale.ROOT))) {
                return targetsArtifactInText(String.join(" ", args.subList(2, args.size())), target, false);
            }
            return false;
        }
        if (!MARKUP_VALIDATORS.contains(executable)) {
            return false;
        }
        return targetsArtifactInText(String.join(" ", args), target, false);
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
        String stem = scriptName(bare(scriptPath.toLowerCase(Locale.ROOT)));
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
            if (inlineFlags.contains(arg)) {
                if (i + 1 < args.size()) {
                    payload = args.get(i + 1);
                    restStart = i + 2;
                    break;
                }
                return false;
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
        String combined =
            restStart < args.size() ? payload + " " + String.join(" ", args.subList(restStart, args.size())) : payload;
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
        String leaf = leafName(target);
        return !leaf.isEmpty() && text.toLowerCase(Locale.ROOT).contains(leaf);
    }

    private static boolean matchesArtifactPath(String ref, String target) {
        String normalizedRef = normalizeArtifactPath(ref);
        String normalizedTarget = normalizeArtifactPath(target);
        if (normalizedRef.isEmpty() || normalizedTarget.isEmpty()) {
            return false;
        }
        if (normalizedRef.contains("/")) {
            return normalizedTarget.equals(normalizedRef) || normalizedTarget.endsWith("/" + normalizedRef);
        }
        return leafName(normalizedTarget).equals(normalizedRef);
    }

    private static boolean containsAnySignal(String lowerText, List<String> signals) {
        for (String signal : signals) {
            if (lowerText.contains(signal)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeArtifactPath(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    private static String leafName(String normalizedPath) {
        int slash = normalizedPath.lastIndexOf('/');
        return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
    }

    private static List<String> tokenizeQuoted(String segment) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inToken = false;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                inToken = true;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true;
                inToken = true;
                continue;
            }
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                inToken = true;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                inToken = true;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (inToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    inToken = false;
                }
                continue;
            }
            current.append(ch);
            inToken = true;
        }
        if (escaped) {
            current.append('\\');
        }
        if (inToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static List<String> stripEnvPrefixQuoted(List<String> tokens) {
        int index = 0;
        if (index < tokens.size() && ENV_WRAPPERS.contains(bare(tokens.get(index).toLowerCase(Locale.ROOT)))) {
            if (index + 1 >= tokens.size() || tokens.get(index + 1).startsWith("-")) {
                return List.of();
            }
            index++;
        }
        while (index < tokens.size() && ENV_ASSIGNMENT.matcher(tokens.get(index).toLowerCase(Locale.ROOT)).matches()) {
            index++;
        }
        return tokens.subList(index, tokens.size());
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

    /** Returns the command kind only when the summary has a final successful exit code. */
    public static Kind passingKind(String summary) {
        if (summary == null || summary.isBlank()) {
            return Kind.OTHER;
        }
        Matcher matcher = SUMMARY.matcher(summary.strip());
        if (!matcher.matches() || !"0".equals(matcher.group(2))) {
            return Kind.OTHER;
        }
        return classifyCommand(matcher.group(1));
    }

    /** 目录只用于标识命令执行范围，显示文本不会传给 shell。 */
    public static String scopedCommand(Path root, Path directory, String command) {
        if (root == null || directory == null) {
            return command;
        }
        Path base = root.toAbsolutePath().normalize();
        Path dir = directory.toAbsolutePath().normalize();
        if (dir.equals(base)) {
            return command;
        }
        String path = (dir.startsWith(base) ? base.relativize(dir) : dir).toString().replace('\\', '/');
        if (!path.matches("[\\p{L}\\p{N}_./-]+")) {
            path = "\"" + path.replace("\"", "\\\"") + "\"";
        }
        return "cd " + path + " && " + command;
    }

    /** 只有工作目录、运行器和项目选择都匹配，才复用当前代码版本的定向测试。 */
    public static boolean coversTestScope(Path workspace, Path directory, String ecosystem, String expected,
        Collection<String> passingTests) {
        Path root = workspace.toAbsolutePath().normalize();
        Set<String> remaining = new HashSet<>(selectedModules(tokenizeQuoted(expected)));
        for (String check : passingTests) {
            String command = commandKey(check);
            if (scopedCommand(root, directory, expected).equals(command)) {
                return true;
            }
            if ("custom".equals(ecosystem) || command.contains(" … ")) {
                continue;
            }
            Path cwd = root;
            for (String segment : splitAndChain(command).orElse(List.of())) {
                List<String> tokens = stripEnvPrefixQuoted(tokenizeQuoted(segment.replace('\\', '/')));
                if (tokens.isEmpty()) {
                    break;
                }
                String executable = bare(tokens.getFirst().toLowerCase(Locale.ROOT));
                try {
                    if (executable.equals("cd")) {
                        if (tokens.size() != 2) {
                            break;
                        }
                        cwd = cwd.resolve(tokens.get(1)).normalize();
                        continue;
                    }
                    if (classifyCommand(segment) != Kind.TEST) {
                        continue;
                    }
                    if (SHELL_WRAPPERS.contains(executable) && tokens.size() > 1) {
                        executable = bare(tokens.get(1).toLowerCase(Locale.ROOT));
                    }
                    if (!matchesRunner(ecosystem, executable)) {
                        continue;
                    }
                    if (!selectedProject(cwd, tokens).equals(directory)) {
                        continue;
                    }
                } catch (InvalidPathException ignored) {
                    break;
                }
                if (!"maven".equals(ecosystem)) {
                    return true;
                }
                List<String> actual = selectedModules(tokens);
                if (actual.isEmpty()) {
                    return true;
                }
                if (!remaining.isEmpty() && remaining.removeAll(actual) && remaining.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Path selectedProject(Path cwd, List<String> tokens) {
        Path project = cwd;
        for (int i = 1; i < tokens.size(); i++) {
            String flag = tokens.get(i);
            if (Set.of("--prefix", "--dir", "--cwd", "-C", "-f", "--file", "--manifest-path", "--workspace", "-w",
                "--filter").contains(flag) && i + 1 < tokens.size()) {
                project = cwd.resolve(tokens.get(++i)).normalize();
            } else if (flag.startsWith("--prefix=") || flag.startsWith("--workspace=") || flag.startsWith("--filter=")
                || flag.startsWith("--file=")) {
                project = cwd.resolve(flag.substring(flag.indexOf('=') + 1)).normalize();
            }
        }
        return project;
    }

    /** 单条 Maven 测试命令选择的模块，空列表表示当前目录下的整个反应堆。 */
    public static Optional<List<String>> mavenTestModules(String command) {
        if (command == null || command.contains("&&") || classifyCommand(command) != Kind.TEST) {
            return Optional.empty();
        }
        List<String> args = stripEnvPrefixQuoted(tokenizeQuoted(command.replace('\\', '/')));
        if (args.isEmpty()) {
            return Optional.empty();
        }
        String executable = bare(args.getFirst().toLowerCase(Locale.ROOT));
        if (SHELL_WRAPPERS.contains(executable) && args.size() > 1) {
            executable = bare(args.get(1).toLowerCase(Locale.ROOT));
        }
        return matchesRunner("maven", executable) ? Optional.of(selectedModules(args)) : Optional.empty();
    }

    private static List<String> selectedModules(List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            String arg = tokens.get(i);
            if (arg.equals("-pl") || arg.equals("--projects")) {
                return i + 1 < tokens.size() ? List.of(tokens.get(i + 1).split(",")) : List.of("?");
            }
            if (arg.startsWith("-pl=") || arg.startsWith("--projects=")) {
                return List.of(arg.substring(arg.indexOf('=') + 1).split(","));
            }
        }
        return List.of();
    }

    private static boolean matchesRunner(String ecosystem, String executable) {
        return switch (ecosystem) {
            case "maven" -> executable.equals("mvn") || executable.equals("mvnw");
            case "gradle" -> executable.equals("gradle") || executable.equals("gradlew");
            case "node" -> Set.of("npm", "pnpm", "npx", "pnpx", "yarn", "node", "bun", "bunx", "vitest", "jest",
                "mocha", "playwright").contains(executable);
            case "python" -> Set.of("python", "python3", "pytest", "uv", "poetry").contains(executable);
            case "rust" -> executable.equals("cargo");
            case "ruby" -> executable.equals("bundle") || executable.equals("rspec");
            case "unknown" -> true;
            default -> ecosystem.equals(executable);
        };
    }

    /** 测试报告明确失败时，不允许零退出码覆盖失败事实。 */
    public static boolean isFailing(String summary) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        if (summary.contains(" → TEST_REPORT_FAILED（")) {
            return true;
        }
        Matcher matcher = SUMMARY.matcher(summary.strip());
        if (!matcher.matches() || "0".equals(matcher.group(2))) {
            return false;
        }
        return classifyCommand(matcher.group(1)).qualifies();
    }

    /** 从验证摘要（如 {@code cmd → exit 0} 或 {@code cmd → TIMED_OUT...}）提取命令部分并分类，不看退出码。 */
    public static Kind classifySummary(String summary) {
        if (summary == null || summary.isBlank()) {
            return Kind.OTHER;
        }
        String trimmed = summary.strip();
        Matcher matcher = SUMMARY.matcher(trimmed);
        if (matcher.matches()) {
            return classifyCommand(matcher.group(1));
        }
        int arrow = trimmed.lastIndexOf(" → ");
        return classifyCommand(arrow > 0 ? trimmed.substring(0, arrow) : trimmed);
    }

    /** Classifies the command portion of a check summary, without considering its exit code. */
    public static Kind classifyCommand(String command) {
        if (command == null || command.isBlank()) {
            return Kind.OTHER;
        }
        String normalized = command.strip().toLowerCase(Locale.ROOT);
        if (normalized.contains("\n") || normalized.contains("\r")) {
            return Kind.OTHER;
        }
        // 仅允许 && 串行链：任何一步失败都会让整条命令返回非 0；
        // 管道 |、分号 ;、回退 || 或后台 & 可能掩盖上游测试失败退出码，一律保守判 OTHER。
        List<String> segments = splitAndChain(normalized).orElse(List.of());
        if (segments.isEmpty()) {
            return Kind.OTHER;
        }
        Kind best = Kind.OTHER;
        for (String segment : segments) {
            List<String> tokens = tokenizeQuoted(segment.replace('\\', '/'));
            Kind kind = classifyTokens(tokens);
            if (kind == Kind.TEST && doesNotExecuteTests(tokens)) {
                continue;
            }
            if (priority(kind) > priority(best)) {
                best = kind;
            }
        }
        return best;
    }

    private static boolean doesNotExecuteTests(List<String> tokens) {
        List<String> invocation = stripEnvPrefix(tokens);
        String executable = bare(invocation.getFirst());
        if (invocation.stream()
            .anyMatch(arg -> DISCOVERY_FLAGS.contains(arg)
                || (arg.endsWith("=true") && DISCOVERY_FLAGS.contains(arg.substring(0, arg.length() - 5)))
                || SKIP_TESTS.matcher(arg).matches())) {
            return true;
        }
        if (executable.equals("go")
            && invocation.stream().anyMatch(a -> a.equals("-list") || a.startsWith("-list=") || a.equals("-c"))) {
            return true;
        }
        if (executable.equals("ctest") && invocation.contains("-n")) {
            return true;
        }
        for (int i = 1; i < invocation.size(); i++) {
            if (bare(invocation.get(i - 1)).equals("vitest") && invocation.get(i).equals("list")) {
                return true;
            }
        }
        return false;
    }

    private static int priority(Kind kind) {
        return switch (kind) {
            case TEST -> 4;
            case BUILD -> 3;
            case STATIC_ANALYSIS -> 2;
            case FORMAT_CHECK -> 1;
            case OTHER -> 0;
        };
    }

    /** 按未加引号的 {@code &&} 拆分子命令；若出现未加引号的 {@code |}、{@code ||}、{@code ;} 或单个 {@code &} 则返回空。 */
    private static Optional<List<String>> splitAndChain(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (escaped) {
                current.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\' && quote != '\'') {
                current.append(ch);
                escaped = true;
                continue;
            }
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                }
                current.append(ch);
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
                continue;
            }
            if (ch == '|' || ch == ';') {
                return Optional.empty();
            }
            if (ch == '&') {
                if (i + 1 < command.length() && command.charAt(i + 1) == '&') {
                    String part = current.toString().strip();
                    if (part.isEmpty()) {
                        return Optional.empty();
                    }
                    segments.add(part);
                    current.setLength(0);
                    i++;
                    continue;
                }
                return Optional.empty();
            }
            current.append(ch);
        }
        String tail = current.toString().strip();
        if (tail.isEmpty()) {
            return Optional.empty();
        }
        segments.add(tail);
        return Optional.of(segments);
    }

    private static Kind classifyTokens(List<String> tokens) {
        tokens = stripEnvPrefix(tokens);
        if (tokens.isEmpty()) {
            return Kind.OTHER;
        }
        String executable = bare(tokens.getFirst());
        List<String> args = tokens.subList(1, tokens.size());

        // A successful version/help probe only proves that a binary exists. Reject it before
        // dispatch so combinations such as `mvn --version test` cannot smuggle in a test token.
        boolean verboseTest =
            "pytest".equals(executable) || "go".equals(executable) && args.contains("test") || args.contains("pytest");
        if (args.stream().anyMatch(arg -> INSPECTION_FLAGS.contains(arg) && !(verboseTest && arg.equals("-v")))) {
            return Kind.OTHER;
        }
        if (SHELL_WRAPPERS.contains(executable)) {
            return classifyShellWrapper(args);
        }
        if (ToolNames.RUN_E2E_SPEC.equals(executable)) {
            return Kind.TEST;
        }

        if (Set.of("mvn", "mvnw").contains(executable)) {
            return classifyMaven(args);
        }
        if (Set.of("gradle", "gradlew").contains(executable)) {
            return classifyGradle(args);
        }
        if (Set.of("npm", "pnpm", "yarn", "bun").contains(executable)) {
            return classifyPackageManager(args);
        }
        if (Set.of("npx", "pnpx", "bunx").contains(executable)) {
            return classifyRunner(args);
        }
        if ("node".equals(executable)) {
            return classifyNode(args);
        }
        if ("pytest".equals(executable)) {
            return hasAnyFlag(args, PYTEST_DRY_RUN_FLAGS) ? Kind.OTHER : Kind.TEST;
        }
        if ("ctest".equals(executable)) {
            return args.contains("--show-only") || args.contains("-n") ? Kind.OTHER : Kind.TEST;
        }
        if (RUN_WRAPPERS.contains(executable)) {
            return args.size() >= 2 && "run".equals(args.getFirst()) ? classifyTokens(args.subList(1, args.size()))
                : Kind.OTHER;
        }
        if ("bundle".equals(executable)) {
            return args.size() >= 2 && "exec".equals(args.getFirst()) ? classifyTokens(args.subList(1, args.size()))
                : Kind.OTHER;
        }
        if (Set.of("python", "python3").contains(executable)) {
            return classifyPython(args);
        }
        if ("tsc".equals(executable)) {
            return Kind.BUILD;
        }
        if ("javac".equals(executable) || "rustc".equals(executable)) {
            return args.isEmpty() ? Kind.OTHER : Kind.BUILD;
        }
        if ("biome".equals(executable)) {
            return !args.isEmpty() && Set.of("check", "lint", "ci").contains(args.getFirst()) ? Kind.STATIC_ANALYSIS
                : Kind.OTHER;
        }
        if (TEST_RUNNERS.contains(executable) || ANALYZERS.contains(executable) || "prettier".equals(executable)) {
            return classifyRunner(tokens);
        }
        if ("java".equals(executable)) {
            return args.stream().anyMatch(token -> token.contains("junit")) ? Kind.TEST : Kind.OTHER;
        }
        if ("go".equals(executable)) {
            return classifyGo(args);
        }
        if ("cargo".equals(executable)) {
            return classifyCargo(args);
        }
        if ("dotnet".equals(executable)) {
            return classifyDotnet(args);
        }
        if ("swift".equals(executable)) {
            return !args.isEmpty() && "test".equals(args.getFirst()) ? Kind.TEST
                : !args.isEmpty() && "build".equals(args.getFirst()) ? Kind.BUILD : Kind.OTHER;
        }
        if ("mix".equals(executable)) {
            return !args.isEmpty() && "test".equals(args.getFirst()) ? Kind.TEST
                : !args.isEmpty() && "compile".equals(args.getFirst()) ? Kind.BUILD : Kind.OTHER;
        }
        if ("bazel".equals(executable) || "bazelisk".equals(executable)) {
            return !args.isEmpty() && "test".equals(args.getFirst()) ? Kind.TEST
                : !args.isEmpty() && "build".equals(args.getFirst()) ? Kind.BUILD : Kind.OTHER;
        }
        if ("cmake".equals(executable)) {
            return args.contains("--build") ? Kind.BUILD : Kind.OTHER;
        }
        if ("deno".equals(executable)) {
            return classifyDeno(args);
        }
        if ("make".equals(executable)) {
            return classifyMake(args);
        }
        if ("git".equals(executable) && args.size() >= 2 && "diff".equals(args.getFirst())
            && args.contains("--check")) {
            return Kind.FORMAT_CHECK;
        }
        return Kind.OTHER;
    }

    /**
     * Unwraps leading {@code KEY=VALUE} assignments and bare {@code env} / {@code cross-env}
     * prefixes (never allowing flags such as {@code env -S}) so commands like
     * {@code env NODE_ENV=test ./node_modules/.bin/mocha ...} classify cleanly.
     */
    private static List<String> stripEnvPrefix(List<String> tokens) {
        int index = 0;
        if (index < tokens.size() && ENV_WRAPPERS.contains(bare(tokens.get(index)))) {
            if (index + 1 >= tokens.size() || tokens.get(index + 1).startsWith("-")) {
                return List.of();
            }
            index++;
        }
        while (index < tokens.size() && ENV_ASSIGNMENT.matcher(tokens.get(index)).matches()) {
            index++;
        }
        return tokens.subList(index, tokens.size());
    }

    /**
     * Accept only a direct shell invocation of a known repository wrapper. Shell command strings
     * ({@code -c}/{@code -lc}), arbitrary scripts and nested operators remain untrusted/OTHER.
     */
    private static Kind classifyShellWrapper(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        if ("-n".equals(args.getFirst()) && args.size() >= 2 && !args.get(1).startsWith("-")) {
            return Kind.STATIC_ANALYSIS;
        }
        if (args.getFirst().startsWith("-")) {
            return Kind.OTHER;
        }
        String script = bare(args.getFirst());
        if (!BUILD_WRAPPER_SCRIPTS.contains(script)) {
            return Kind.OTHER;
        }
        return classifyTokens(args);
    }

    private static Kind classifyMaven(List<String> args) {
        boolean testsSkipped = hasAnyFlag(args, MAVEN_SKIP_TEST_FLAGS);
        Kind best = Kind.OTHER;
        for (String arg : args) {
            if (arg.startsWith("-")) {
                continue;
            }
            String goal = lastSegment(arg);
            Kind candidate = Kind.OTHER;
            if ("test".equals(goal)) {
                candidate = testsSkipped ? Kind.OTHER : Kind.TEST;
            } else if ("verify".equals(goal)) {
                candidate = testsSkipped ? Kind.BUILD : Kind.TEST;
            } else if (Set.of("compile", "package", "install").contains(goal)) {
                candidate = Kind.BUILD;
            } else if (goal.equals("check") || goal.endsWith("check")) {
                candidate = Kind.STATIC_ANALYSIS;
            }
            if (priority(candidate) > priority(best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static Kind classifyGradle(List<String> args) {
        if (args.contains("-m")) {
            return Kind.OTHER;
        }
        boolean testExcluded = isGradleTaskExcluded(args, "test");
        Kind best = Kind.OTHER;
        for (String arg : args) {
            if (arg.startsWith("-")) {
                continue;
            }
            String task = lastSegment(arg).replace("-", "").replace("_", "");
            Kind candidate = Kind.OTHER;
            if (isGradleTestTask(task)) {
                candidate = testExcluded && "test".equals(task) ? Kind.OTHER : Kind.TEST;
            } else if (task.equals("build") || task.equals("assemble") || task.startsWith("compile")) {
                candidate = Kind.BUILD;
            } else if (task.equals("check") || task.contains("lint") || task.contains("check")
                || task.contains("detekt")) {
                candidate = Kind.STATIC_ANALYSIS;
            }
            if (priority(candidate) > priority(best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static boolean hasAnyFlag(List<String> args, Set<String> flags) {
        for (String arg : args) {
            if (flags.contains(arg)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGradleTaskExcluded(List<String> args, String targetTask) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (("-x".equals(arg) || "--exclude-task".equals(arg)) && i + 1 < args.size()
                && targetTask.equals(lastSegment(args.get(i + 1)))) {
                return true;
            }
            if (arg.startsWith("-x") && arg.length() > 2 && targetTask.equals(lastSegment(arg.substring(2)))) {
                return true;
            }
            if (arg.startsWith("--exclude-task=")
                && targetTask.equals(lastSegment(arg.substring("--exclude-task=".length())))) {
                return true;
            }
        }
        return false;
    }

    private static Kind classifyPackageManager(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        // Package managers accept project selectors before the script. Skipping only known
        // selectors keeps `npm --prefix web test` verifiable without treating arbitrary flags
        // (or their values) as a test command.
        int index = 0;
        while (index < args.size()) {
            String option = args.get(index);
            if (Set.of("--prefix", "--workspace", "-w", "--dir", "-c", "--cwd", "--filter", "-f").contains(option)) {
                if (index + 1 >= args.size() || args.get(index + 1).startsWith("-")) {
                    return Kind.OTHER;
                }
                index += 2;
            } else if (Set.of("--prefix", "--workspace", "--dir", "--cwd", "--filter").stream()
                .anyMatch(flag -> option.startsWith(flag + "=") && option.length() > flag.length() + 1)) {
                index++;
            } else if (Set.of("-r", "--recursive", "--silent", "-s", "--if-present").contains(option)) {
                index++;
            } else {
                break;
            }
        }
        if (index >= args.size() || args.get(index).startsWith("-")) {
            return Kind.OTHER;
        }
        List<String> command = args.subList(index, args.size());
        if ("workspace".equals(command.getFirst()) && command.size() >= 3) {
            command = command.subList(2, command.size());
        } else if ("workspaces".equals(command.getFirst()) && command.size() >= 3 && "run".equals(command.get(1))) {
            command = command.subList(2, command.size());
        }
        if (Set.of("exec", "dlx").contains(command.getFirst())) {
            return classifyRunner(command.subList(1, command.size()));
        }
        Kind directRunner = classifyRunner(command);
        if (directRunner != Kind.OTHER) {
            return directRunner;
        }
        int scriptIndex = "run".equals(command.getFirst()) ? 1 : 0;
        if (scriptIndex >= command.size()) {
            return Kind.OTHER;
        }
        return classifyPackageScript(command.get(scriptIndex));
    }

    private static Kind classifyPackageScript(String rawScript) {
        String script = rawScript.split(":", 2)[0];
        if (SCRIPT_TESTS.contains(script) || script.startsWith("test-") || script.startsWith("test_")
            || script.endsWith("-test") || script.endsWith("_test") || script.endsWith("-tests")
            || script.endsWith("_tests")) {
            return Kind.TEST;
        }
        if (SCRIPT_BUILDS.contains(script) || script.startsWith("build-") || script.startsWith("build_")
            || script.endsWith("-build") || script.endsWith("_build")) {
            return Kind.BUILD;
        }
        if (SCRIPT_CHECKS.contains(script) || "type-check".equals(script) || "check-types".equals(script)
            || script.startsWith("lint-") || script.startsWith("lint_") || script.startsWith("typecheck-")
            || script.startsWith("check-")) {
            return Kind.STATIC_ANALYSIS;
        }
        return Kind.OTHER;
    }

    private static Kind classifyRunner(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        String runner = bare(args.getFirst());
        List<String> runnerArgs = args.subList(1, args.size());
        if ("playwright".equals(runner)) {
            return !runnerArgs.isEmpty() && "test".equals(runnerArgs.getFirst()) ? Kind.TEST : Kind.OTHER;
        }
        if ("cypress".equals(runner)) {
            return !runnerArgs.isEmpty() && "run".equals(runnerArgs.getFirst()) ? Kind.TEST : Kind.OTHER;
        }
        if ("biome".equals(runner)) {
            return !runnerArgs.isEmpty() && Set.of("check", "lint", "ci").contains(runnerArgs.getFirst())
                ? Kind.STATIC_ANALYSIS : Kind.OTHER;
        }
        if ("tsc".equals(runner)) {
            return Kind.BUILD;
        }
        if (TEST_RUNNERS.contains(runner)) {
            if (runnerArgs.contains("--list") || hasAnyFlag(runnerArgs, PYTEST_DRY_RUN_FLAGS)) {
                return Kind.OTHER;
            }
            return Kind.TEST;
        }
        if ("prettier".equals(runner) && args.contains("--check")) {
            return Kind.FORMAT_CHECK;
        }
        if (ANALYZERS.contains(runner)) {
            return Kind.STATIC_ANALYSIS;
        }
        return Kind.OTHER;
    }

    private static Kind classifyNode(List<String> args) {
        if (args.contains("--test") || args.stream().anyMatch(token -> token.startsWith("--test="))) {
            return Kind.TEST;
        }
        if (args.contains("--check")) {
            return Kind.STATIC_ANALYSIS;
        }
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        Kind runnerKind = classifyRunner(args);
        if (runnerKind != Kind.OTHER) {
            return runnerKind;
        }
        String script = scriptName(bare(args.getFirst()));
        if (SCRIPT_TESTS.contains(script) || script.endsWith("-smoke") || script.endsWith(".test")
            || script.startsWith("test-")) {
            return Kind.TEST;
        }
        if (SCRIPT_CHECKS.contains(script) || script.startsWith("verify-") || script.startsWith("lint-")
            || script.startsWith("check-")) {
            return Kind.STATIC_ANALYSIS;
        }
        if (SCRIPT_BUILDS.contains(script) || script.startsWith("build-") || script.startsWith("compile-")) {
            return Kind.BUILD;
        }
        return Kind.OTHER;
    }

    private static String scriptName(String path) {
        int dot = path.lastIndexOf('.');
        return dot > 0 ? path.substring(0, dot) : path;
    }

    private static Kind classifyPython(List<String> args) {
        if (args.size() >= 2 && "-m".equals(args.getFirst())) {
            String module = args.get(1);
            List<String> rest = args.subList(2, args.size());
            if ("pytest".equals(module)) {
                return hasAnyFlag(rest, PYTEST_DRY_RUN_FLAGS) ? Kind.OTHER : Kind.TEST;
            }
            if (Set.of("unittest", "doctest").contains(module)) {
                return Kind.TEST;
            }
            if (Set.of("compileall", "py_compile").contains(module)) {
                return Kind.BUILD;
            }
            if (Set.of("mypy", "pyright", "ruff", "flake8", "pylint").contains(module)) {
                return Kind.STATIC_ANALYSIS;
            }
        }
        return Kind.OTHER;
    }

    private static Kind classifyDeno(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> Kind.TEST;
            case "compile" -> Kind.BUILD;
            case "check", "lint" -> Kind.STATIC_ANALYSIS;
            case "fmt" -> args.contains("--check") ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind classifyGo(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> isGoTestSkippedOrListed(args) ? Kind.OTHER : Kind.TEST;
            case "build" -> Kind.BUILD;
            case "vet" -> Kind.STATIC_ANALYSIS;
            default -> Kind.OTHER;
        };
    }

    private static boolean isGoTestSkippedOrListed(List<String> args) {
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if ("-list".equals(arg) || arg.startsWith("-list=") || "-run=^$".equals(arg)) {
                return true;
            }
            if ("-run".equals(arg) && i + 1 < args.size() && "^$".equals(args.get(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static Kind classifyCargo(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> args.contains("--list") ? Kind.OTHER : args.contains("--no-run") ? Kind.BUILD : Kind.TEST;
            case "build" -> Kind.BUILD;
            case "check", "clippy" -> Kind.STATIC_ANALYSIS;
            case "fmt" -> args.contains("--check") ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind classifyDotnet(List<String> args) {
        if (args.isEmpty()) {
            return Kind.OTHER;
        }
        return switch (args.getFirst()) {
            case "test" -> Kind.TEST;
            case "build" -> Kind.BUILD;
            case "format" -> args.contains("--verify-no-changes") ? Kind.FORMAT_CHECK : Kind.OTHER;
            default -> Kind.OTHER;
        };
    }

    private static Kind classifyMake(List<String> args) {
        for (String arg : args) {
            if (arg.startsWith("-")) {
                continue;
            }
            String target = arg.split(":", 2)[0];
            if (SCRIPT_TESTS.contains(target)) {
                return Kind.TEST;
            }
            if (SCRIPT_BUILDS.contains(target)) {
                return Kind.BUILD;
            }
            if (SCRIPT_CHECKS.contains(target)) {
                return Kind.STATIC_ANALYSIS;
            }
        }
        return Kind.OTHER;
    }

    private static boolean isGradleTestTask(String task) {
        if ("test".equals(task)) {
            return true;
        }
        if (List.of("unit", "integration", "functional", "e2e", "smoke").stream()
            .anyMatch(prefix -> task.equals(prefix + "test"))) {
            return true;
        }
        // Android/variant tasks commonly look like testDebugUnitTest. Require a known test
        // suffix too, so tasks such as testClasses/testResources/testimony do not qualify.
        return task.startsWith("test")
            && List.of("unittest", "instrumentationtest", "connectedtest").stream().anyMatch(task::endsWith);
    }

    private static String bare(String executable) {
        String value = executable.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        value = slash >= 0 ? value.substring(slash + 1) : value;
        for (String ext : List.of(".cmd", ".bat", ".exe")) {
            if (value.endsWith(ext) && value.length() > ext.length()) {
                return value.substring(0, value.length() - ext.length());
            }
        }
        return value;
    }

    private static String lastSegment(String task) {
        int colon = task.lastIndexOf(':');
        return colon >= 0 ? task.substring(colon + 1) : task;
    }
}
