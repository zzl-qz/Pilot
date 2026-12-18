package com.pilot.core.lint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;

/**
 * 从仓库根目录的清单发现 lint 命令。只读根上的固定文件，不遍历目录。
 * 工作区 {@code .pilot/settings.json} 的 quality.command 优先于自动发现。
 */
public record ProjectLint(Status status, String command, String source, int timeoutSeconds) {
    private static final List<String> RULE_FILES = List.of(".pilot/settings.json", "biome.json", "biome.jsonc",
        "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs", "eslint.config.ts", "eslint.config.mts",
        "eslint.config.cts", ".eslintrc", ".eslintrc.js", ".eslintrc.cjs", ".eslintrc.json", ".eslintrc.yaml",
        ".eslintrc.yml", "ruff.toml", ".ruff.toml", ".golangci.yml", ".golangci.yaml", ".golangci.toml", "phpcs.xml",
        "phpcs.xml.dist", ".rubocop.yml", ".rubocop.yaml", "analysis_options.yaml", "clippy.toml", ".clippy.toml",
        "deno.json", "deno.jsonc", "config/quality/rules.json", "config/java/checkstyle-strict.xml");
    private static final List<String> PYPROJECT_LINT_SECTIONS = List.of("[tool.ruff", "[tool.mypy", "[tool.flake8",
        "[tool.pylint", "[tool.pyright", "[tool.isort", "[tool.black");
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;
    private static final int MAX_TIMEOUT_SECONDS = 180;
    private static final int DIGEST_CHARS = 20_000;
    private static final Set<String> DIRECT_FILE_LINTERS =
        Set.of("eslint", "oxlint", "stylelint", "phpcs", "rubocop", "shellcheck", "markdownlint", "markdownlint-cli2");
    private static final Set<String> BIOME_READONLY_SUBCOMMANDS = Set.of("check", "lint", "ci");
    private static final Set<String> PRETTIER_READONLY_FLAGS = Set.of("--check", "-c", "--list-different", "-l");
    private static final Set<String> MUTATING_FLAGS =
        Set.of("--write", "--fix", "--fix-suggestions", "--fix-dangerously", "--apply", "--apply-unsafe",
            "--unsafe-fixes", "--autocorrect", "--autocorrect-all", "--auto-correct", "--in-place");
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env");
    /**
     * 根目录清单的探测顺序：靠前的优先，命中即用。顺序变化会改变发现结果，
     * 所以表本身是可读的唯一事实源，{@link #fromMarker} 只负责按序取第一条。
     */
    private static final List<MarkerProbe> ROOT_MARKERS = List.of(
        new MarkerProbe(root -> exists(root, "scripts/quality-gate.mjs") && exists(root, "config/quality/rules.json"),
            "node scripts/quality-gate.mjs {files}", "scripts/quality-gate.mjs"),
        new MarkerProbe(root -> anyExisting(root, "biome.json", "biome.jsonc"), "biome check {files}", "biome.json"),
        new MarkerProbe(root -> anyExisting(root, "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs",
            "eslint.config.ts", "eslint.config.mts", "eslint.config.cts", ".eslintrc", ".eslintrc.js", ".eslintrc.cjs",
            ".eslintrc.json", ".eslintrc.yaml", ".eslintrc.yml"), "eslint {files}", "eslint 配置"),
        new MarkerProbe(root -> anyExisting(root, "ruff.toml", ".ruff.toml") || pyprojectHas(root, "[tool.ruff]"),
            "ruff check {files}", "ruff 配置"),
        new MarkerProbe(root -> anyExisting(root, ".golangci.yml", ".golangci.yaml", ".golangci.toml"),
            "golangci-lint run ./...", "golangci-lint 配置"),
        new MarkerProbe(root -> exists(root, "go.mod"), "go vet ./...", "go.mod"),
        new MarkerProbe(root -> anyExisting(root, "phpcs.xml", "phpcs.xml.dist"), "phpcs {files}", "phpcs 配置"),
        new MarkerProbe(root -> anyExisting(root, ".rubocop.yml", ".rubocop.yaml"), "rubocop {files}", "rubocop 配置"),
        new MarkerProbe(root -> exists(root, "analysis_options.yaml"), "dart analyze {files}", "analysis_options.yaml"),
        new MarkerProbe(root -> anyExisting(root, "clippy.toml", ".clippy.toml"), "cargo clippy -- -D warnings",
            "clippy.toml"),
        new MarkerProbe(root -> anyExisting(root, "deno.json", "deno.jsonc"), "deno lint {files}", "deno.json"));

    public enum Status {
        READY, UNCONFIGURED, DISABLED
    }

    public ProjectLint {
        command = command == null ? "" : command.strip();
        source = source == null ? "" : source;
        timeoutSeconds = timeoutSeconds < 1 ? DEFAULT_TIMEOUT_SECONDS : Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS);
    }

    public boolean ready() {
        return status == Status.READY && !command.isBlank();
    }

    /** 命令是否含自动改写/格式化参数（如 --write / --fix / --apply）；自动门禁不得在模型背后静默改写源码。 */
    public boolean isMutating() {
        return isMutatingCommand(command);
    }

    /** 这次改动是不是在改 lint 自己的配置。模型改这些文件不能当成普通编辑放行。 */
    public static boolean isProtectedConfig(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String norm = path.replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        return RULE_FILES.contains(norm) || RULE_FILES.contains(name);
    }

    public static ProjectLint discover(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return new ProjectLint(Status.UNCONFIGURED, "", "无工作区", DEFAULT_TIMEOUT_SECONDS);
        }
        Settings settings = readSettings(root.resolve(".pilot").resolve("settings.json"));
        if (!settings.command().isBlank()) {
            return freeze(root, new ProjectLint(Status.READY, settings.command(),
                ".pilot/settings.json quality.command", settings.timeoutSeconds()));
        }
        ProjectLint fromPackage = fromPackageJson(root, settings.timeoutSeconds());
        if (fromPackage != null) {
            return freeze(root, fromPackage);
        }
        ProjectLint fromMarker = fromMarker(root, settings.timeoutSeconds());
        return fromMarker != null ? fromMarker
            : new ProjectLint(Status.UNCONFIGURED, "", "根目录没有 lint 清单", settings.timeoutSeconds());
    }

    /**
     * 包管理器的 lint 脚本在发现时就展开成脚本正文。
     * 之后模型改 package.json，也跑不到被换成 exit 0 的那一版。
     */
    static ProjectLint freeze(Path root, ProjectLint found) {
        if (found == null || !found.ready() || root == null) {
            return found;
        }
        String script = scriptBody(root, found.source());
        if (script.isBlank()) {
            return found;
        }
        // 仅当脚本正文被确证为单包、只读、按文件粒度执行的直接 linter 时才自动追加 {files}；
        // 对 workspace/monorepo 运行器（pnpm -r / turbo / nx）、整仓类型检查器（tsc / mypy / cargo / go vet）、
        // 复合脚本（&& / || / ; / | / npm run）及带 --write/--fix/--apply 的写入命令一律不追加 {files}。
        String command =
            script.contains("{files}") || !canAppendFilesPlaceholder(script) ? script : script + " {files}";
        return new ProjectLint(Status.READY, command, found.source(), found.timeoutSeconds());
    }

    /** 判断脚本是否可安全追加 {files} 占位符：必须是单包、只读、直接调用的文件级 linter。 */
    static boolean canAppendFilesPlaceholder(String script) {
        if (script == null || script.isBlank() || hasShellOperator(script) || isMutatingCommand(script)) {
            return false;
        }
        List<String> tokens = stripEnvPrefix(tokenizeSimple(script));
        if (tokens.isEmpty()) {
            return false;
        }
        String binary = bareExecutableName(tokens.getFirst());
        if (DIRECT_FILE_LINTERS.contains(binary)) {
            return true;
        }
        String sub = firstSubcommand(tokens);
        return switch (binary) {
            case "biome" -> BIOME_READONLY_SUBCOMMANDS.contains(sub);
            case "ruff" -> "check".equals(sub);
            case "deno" -> "lint".equals(sub);
            case "dart" -> "analyze".equals(sub);
            case "prettier" -> hasAnyToken(tokens, PRETTIER_READONLY_FLAGS);
            default -> false;
        };
    }

    /** 判断命令（含复合段）是否会主动改写源码文件（如 biome --write / eslint --fix / prettier -w / ruff format）。 */
    public static boolean isMutatingCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        for (String segment : splitShellSegments(command)) {
            List<String> tokens = stripEnvPrefix(tokenizeSimple(segment));
            if (tokens.isEmpty()) {
                continue;
            }
            if (segmentMutates(tokens)) {
                return true;
            }
        }
        return false;
    }

    private static boolean segmentMutates(List<String> tokens) {
        String binary = bareExecutableName(tokens.getFirst());
        boolean hasCheckOrDiff = false;
        for (int i = 1; i < tokens.size(); i++) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if ("--check".equals(lower) || "--diff".equals(lower) || "-c".equals(lower)
                || "--list-different".equals(lower)) {
                hasCheckOrDiff = true;
            }
            if (MUTATING_FLAGS.contains(lower) || lower.startsWith("--write=")
                || (lower.startsWith("--fix=") && !"--fix=false".equals(lower))) {
                return true;
            }
            if ("prettier".equals(binary) && "-w".equals(lower)) {
                return true;
            }
            if (("gofmt".equals(binary) || "goimports".equals(binary)) && "-w".equals(lower)) {
                return true;
            }
            if ("rubocop".equals(binary) && ("-a".equals(tokens.get(i)) || "-A".equals(tokens.get(i)))) {
                return true;
            }
        }
        String sub = firstSubcommand(tokens);
        if (("ruff".equals(binary) && "format".equals(sub)) || "black".equals(binary) || "rustfmt".equals(binary)
            || ("cargo".equals(binary) && "fmt".equals(sub))) {
            return !hasCheckOrDiff;
        }
        return false;
    }

    private static boolean hasShellOperator(String script) {
        return script.contains("&&") || script.contains("||") || script.contains(";") || script.contains("|")
            || script.contains("\n") || script.contains("\r") || script.contains("&") || script.contains("`")
            || script.contains("$(") || script.contains(">") || script.contains("<");
    }

    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                current.append(ch);
                if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
                continue;
            }
            if (ch == ';' || ch == '\n' || ch == '\r' || ch == '|' || ch == '&') {
                if (!current.isEmpty()) {
                    segments.add(current.toString());
                    current.setLength(0);
                }
                if ((ch == '|' || ch == '&') && i + 1 < command.length() && command.charAt(i + 1) == ch) {
                    i++;
                }
                continue;
            }
            current.append(ch);
        }
        if (!current.isEmpty()) {
            segments.add(current.toString());
        }
        return segments;
    }

    private static List<String> tokenizeSimple(String segment) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(ch);
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static List<String> stripEnvPrefix(List<String> tokens) {
        int i = 0;
        if (i < tokens.size() && ENV_WRAPPERS.contains(bareExecutableName(tokens.get(i)))) {
            i++;
        }
        while (i < tokens.size() && isEnvAssignment(tokens.get(i))) {
            i++;
        }
        return i >= tokens.size() ? List.of() : tokens.subList(i, tokens.size());
    }

    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        for (int i = 0; i < eq; i++) {
            char ch = token.charAt(i);
            boolean valid =
                (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_' || (i > 0 && ch >= '0' && ch <= '9');
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    private static String bareExecutableName(String token) {
        String normalized = token.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String name = (slash >= 0 ? normalized.substring(slash + 1) : normalized).toLowerCase(Locale.ROOT);
        for (String ext : List.of(".cmd", ".exe", ".bat")) {
            if (name.endsWith(ext) && name.length() > ext.length()) {
                return name.substring(0, name.length() - ext.length());
            }
        }
        return name;
    }

    private static String firstSubcommand(List<String> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!token.startsWith("-")) {
                return token.toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static boolean hasAnyToken(List<String> tokens, Set<String> expected) {
        for (int i = 1; i < tokens.size(); i++) {
            if (expected.contains(tokens.get(i).toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 规则文件和脚本正文的快照。运行中这些内容变了，就视为把检查改掉。 */
    public static String digest(Path root, ProjectLint lint) {
        if (root == null || lint == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        out.append(lint.command()).append('\n').append(lint.source()).append('\n');
        out.append("script=").append(scriptBody(root, lint.source())).append('\n');
        for (String name : RULE_FILES) {
            out.append(name).append('=').append(readSmall(root.resolve(name))).append('\n');
        }
        out.append("pyproject.lint=").append(pyprojectLintSections(root)).append('\n');
        for (String token : lint.command().split("\\s+")) {
            if (token.contains("/") || token.endsWith(".js") || token.endsWith(".mjs") || token.endsWith(".cjs")
                || token.endsWith(".py") || token.endsWith(".sh")) {
                out.append(token).append('=').append(readSmall(root.resolve(token))).append('\n');
            }
        }
        return out.toString();
    }

    /**
     * 命令里写了 {files} 才替换成本次改动的相对路径。
     * 没写占位符就原样执行，再靠输出过滤丢掉未改文件。路径里有空格或引号时不拼进去。
     */
    public String render(List<String> relativeFiles) {
        if (!command.contains("{files}")) {
            return command;
        }
        String joined = joinSafe(relativeFiles);
        String template = command;
        // 避免把 `eslint .` / `biome check .` 展开成 `eslint . src/a.ts` 从而在每次编辑后扫描整个仓库。
        if (!joined.isBlank() && isScopedFileLinter(template)) {
            template = template.replaceFirst("\\s+\\./?\\s+\\{files\\}$", " {files}");
        }
        return template.replace("{files}", joined).replaceAll("\\s+", " ").strip();
    }

    private static boolean isScopedFileLinter(String cmd) {
        String lower = cmd.strip().toLowerCase(Locale.ROOT);
        return lower.startsWith("eslint ") || lower.startsWith("biome ") || lower.startsWith("ruff ")
            || lower.startsWith("oxlint ") || lower.startsWith("stylelint ") || lower.startsWith("prettier ");
    }

    private static String joinSafe(List<String> relativeFiles) {
        if (relativeFiles == null || relativeFiles.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String file : relativeFiles) {
            // 允许 Next.js / SvelteKit 路由目录中的 [id]、(group)、@slot 等字符，同时继续严禁所有 shell 注入元字符。
            if (file == null || !file.matches("[A-Za-z0-9_./\\\\@+\\-,\\[\\]()]+")) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            String normalized = file.replace('\\', '/');
            if (needsShellQuoting(normalized)) {
                out.append(HostOs.isWindows() ? "\"" + normalized + "\"" : "'" + normalized + "'");
            } else {
                out.append(normalized);
            }
        }
        return out.toString();
    }

    private static boolean needsShellQuoting(String path) {
        return path.indexOf('[') >= 0 || path.indexOf(']') >= 0 || path.indexOf('(') >= 0 || path.indexOf(')') >= 0;
    }

    /** 仅提取 pyproject.toml 中的 lint/格式工具段纳入防篡改摘要，避免正常增删项目依赖触发误拦。 */
    private static String pyprojectLintSections(Path root) {
        String text = readSmall(root.resolve("pyproject.toml"));
        if (text.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        boolean insideLint = false;
        for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            String stripped = line.strip();
            if (stripped.startsWith("[")) {
                String lower = stripped.toLowerCase(Locale.ROOT);
                insideLint = PYPROJECT_LINT_SECTIONS.stream().anyMatch(lower::startsWith);
            }
            if (insideLint) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static ProjectLint fromPackageJson(Path root, int timeout) {
        Path file = root.resolve("package.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            Map<?, ?> json = Jsons.readMapFile(file);
            Object scripts = json == null ? null : json.get("scripts");
            if (!(scripts instanceof Map<?, ?> map)) {
                return null;
            }
            String lint = Jsons.asText(map.get("lint"));
            if (!lint.isBlank()) {
                String cmd = canAppendFilesPlaceholder(lint) ? runner(root) + " {files}" : runner(root);
                return new ProjectLint(Status.READY, cmd, "package.json scripts.lint", timeout);
            }
            String check = Jsons.asText(map.get("check"));
            if (looksLikeLint(check)) {
                String cmd =
                    canAppendFilesPlaceholder(check) ? runner(root, "check") + " {files}" : runner(root, "check");
                return new ProjectLint(Status.READY, cmd, "package.json scripts.check", timeout);
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        return null;
    }

    private static boolean looksLikeLint(String script) {
        String lower = script.toLowerCase(Locale.ROOT);
        return lower.contains("eslint") || lower.contains("biome") || lower.contains("ruff")
            || lower.contains("stylelint") || lower.contains("prettier") || lower.contains("phpcs")
            || lower.contains("rubocop") || lower.contains("golangci") || lower.contains("ktlint")
            || lower.contains("checkstyle") || lower.contains("detekt") || lower.contains("clippy");
    }

    private static String runner(Path root) {
        return runner(root, "lint");
    }

    private static String runner(Path root, String script) {
        if (Files.isRegularFile(root.resolve("pnpm-lock.yaml"), LinkOption.NOFOLLOW_LINKS)) {
            return "pnpm run " + script + " --";
        }
        if (Files.isRegularFile(root.resolve("yarn.lock"), LinkOption.NOFOLLOW_LINKS)) {
            return "yarn " + script;
        }
        if (Files.isRegularFile(root.resolve("bun.lock"), LinkOption.NOFOLLOW_LINKS)
            || Files.isRegularFile(root.resolve("bun.lockb"), LinkOption.NOFOLLOW_LINKS)) {
            return "bun run " + script + " --";
        }
        return "npm run " + script + " --";
    }

    private static ProjectLint fromMarker(Path root, int timeout) {
        for (MarkerProbe probe : ROOT_MARKERS) {
            if (probe.present().test(root)) {
                return ready(probe.command(), probe.source(), timeout);
            }
        }
        return null;
    }

    private static ProjectLint ready(String command, String source, int timeout) {
        return new ProjectLint(Status.READY, command, source, timeout);
    }

    private static boolean pyprojectHas(Path root, String marker) {
        Path file = root.resolve("pyproject.toml");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return Files.readString(file).contains(marker);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean exists(Path root, String name) {
        return Files.isRegularFile(root.resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean anyExisting(Path root, String... names) {
        for (String name : names) {
            if (exists(root, name)) {
                return true;
            }
        }
        return false;
    }

    private static String scriptBody(Path root, String source) {
        if (source == null || !source.startsWith("package.json scripts.")) {
            return "";
        }
        String name = source.substring("package.json scripts.".length());
        Path file = root.resolve("package.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try {
            Map<?, ?> json = Jsons.readMapFile(file);
            Object scripts = json == null ? null : json.get("scripts");
            if (scripts instanceof Map<?, ?> map) {
                return Jsons.asText(map.get(name));
            }
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
        return "";
    }

    private static String readSmall(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try {
            String text = Files.readString(file);
            return text.length() <= DIGEST_CHARS ? text : text.substring(0, DIGEST_CHARS);
        } catch (IOException e) {
            return "";
        }
    }

    private static Settings readSettings(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Settings.ABSENT;
        }
        try {
            Map<?, ?> root = Jsons.readMapFile(file);
            Object quality = root == null ? null : root.get("quality");
            if (!(quality instanceof Map<?, ?> map)) {
                return Settings.ABSENT;
            }
            boolean disabled = "false".equalsIgnoreCase(Jsons.asText(map.get("enabled")));
            int timeout = (int)Jsons.asLong(map.get("timeoutSeconds"), 0);
            return new Settings(disabled, Jsons.asText(map.get("command")),
                timeout < 1 ? DEFAULT_TIMEOUT_SECONDS : timeout);
        } catch (IOException | RuntimeException ignored) {
            return Settings.ABSENT;
        }
    }

    private record Settings(boolean disabled, String command, int timeoutSeconds) {
        static final Settings ABSENT = new Settings(false, "", DEFAULT_TIMEOUT_SECONDS);
    }

    /** 根目录清单的命中条件和它对应的 lint 命令；表里的先后顺序就是探测优先级。 */
    private record MarkerProbe(Predicate<Path> present, String command, String source) {
    }
}
