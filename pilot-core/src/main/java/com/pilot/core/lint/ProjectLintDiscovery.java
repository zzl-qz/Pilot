package com.pilot.core.lint;

import com.pilot.kit.wire.Jsons;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 仓库根目录 lint 清单发现、脚本冻结与防篡改摘要计算工具
 */
final class ProjectLintDiscovery {

    static final int DEFAULT_TIMEOUT_SECONDS = 60; // 默认单次 lint 超时秒数
    static final int MAX_TIMEOUT_SECONDS = 180; // 允许配置的 lint 超时上限秒数

    private static final int DIGEST_CHARS = 20_000; // 防篡改摘要读取单文件的字符上限
    private static final List<String> RULE_FILES = List.of(
            ".pilot/settings.json", "biome.json", "biome.jsonc",
            "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs", "eslint.config.ts", "eslint.config.mts",
            "eslint.config.cts", ".eslintrc", ".eslintrc.js", ".eslintrc.cjs", ".eslintrc.json", ".eslintrc.yaml",
            ".eslintrc.yml", "ruff.toml", ".ruff.toml", ".golangci.yml", ".golangci.yaml", ".golangci.toml",
            "phpcs.xml", "phpcs.xml.dist", ".rubocop.yml", ".rubocop.yaml", "analysis_options.yaml",
            "clippy.toml", ".clippy.toml", "deno.json", "deno.jsonc",
            "config/quality/rules.json", "config/java/checkstyle-strict.xml"); // 纳入防篡改守卫的 lint 与门禁规则文件白名单
    private static final List<String> PYPROJECT_LINT_SECTIONS = List.of(
            "[tool.ruff", "[tool.mypy", "[tool.flake8", "[tool.pylint", "[tool.pyright", "[tool.isort", "[tool.black"); // pyproject.toml 中受监控的 lint 配置段前缀
    // 根目录清单探测顺序：靠前优先，命中即用，顺序变化会改变发现行为
    private static final List<MarkerProbe> ROOT_MARKERS = List.of(
            new MarkerProbe(root -> exists(root, "scripts/quality-gate.mjs") && exists(root, "config/quality/rules.json"),
                    "node scripts/quality-gate.mjs {files}", "scripts/quality-gate.mjs"),
            new MarkerProbe(root -> anyExisting(root, "biome.json", "biome.jsonc"),
                    "biome check {files}", "biome.json"),
            new MarkerProbe(root -> anyExisting(root, "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs",
                    "eslint.config.ts", "eslint.config.mts", "eslint.config.cts", ".eslintrc", ".eslintrc.js",
                    ".eslintrc.cjs", ".eslintrc.json", ".eslintrc.yaml", ".eslintrc.yml"),
                    "eslint {files}", "eslint 配置"),
            new MarkerProbe(root -> anyExisting(root, "ruff.toml", ".ruff.toml") || pyprojectHas(root, "[tool.ruff]"),
                    "ruff check {files}", "ruff 配置"),
            new MarkerProbe(root -> anyExisting(root, ".golangci.yml", ".golangci.yaml", ".golangci.toml"),
                    "golangci-lint run ./...", "golangci-lint 配置"),
            new MarkerProbe(root -> exists(root, "go.mod"), "go vet ./...", "go.mod"),
            new MarkerProbe(root -> anyExisting(root, "phpcs.xml", "phpcs.xml.dist"), "phpcs {files}", "phpcs 配置"),
            new MarkerProbe(root -> anyExisting(root, ".rubocop.yml", ".rubocop.yaml"), "rubocop {files}", "rubocop 配置"),
            new MarkerProbe(root -> exists(root, "analysis_options.yaml"),
                    "dart analyze {files}", "analysis_options.yaml"),
            new MarkerProbe(root -> anyExisting(root, "clippy.toml", ".clippy.toml"),
                    "cargo clippy -- -D warnings", "clippy.toml"),
            new MarkerProbe(root -> anyExisting(root, "deno.json", "deno.jsonc"), "deno lint {files}", "deno.json"));

    private ProjectLintDiscovery() {
    }

    /**
     * 判断改动路径是否属于受保护的 lint 规则或门禁配置文件
     */
    static boolean isProtectedConfig(String path) {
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

    /**
     * 仅从仓库根目录清单发现 lint 命令，优先级：.pilot/settings.json > package.json > 根目录标记表
     */
    static ProjectLint discover(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return new ProjectLint(ProjectLint.Status.UNCONFIGURED, "", "无工作区", DEFAULT_TIMEOUT_SECONDS);
        }

        // 1. 工作区 .pilot/settings.json 的 quality.command 优先于自动发现
        Settings settings = readSettings(root.resolve(".pilot").resolve("settings.json"));
        if (!settings.getCommand().isBlank()) {
            return freeze(root, new ProjectLint(ProjectLint.Status.READY, settings.getCommand(),
                    ".pilot/settings.json quality.command", settings.getTimeoutSeconds()));
        }

        // 2. 根 package.json 的 lint/check 脚本次之，并在发现时冻结脚本正文
        ProjectLint fromPackage = fromPackageJson(root, settings.getTimeoutSeconds());
        if (fromPackage != null) {
            return freeze(root, fromPackage);
        }

        // 3. 按固定优先级探测根目录语言与工具清单
        ProjectLint fromMarker = fromMarker(root, settings.getTimeoutSeconds());
        return fromMarker != null ? fromMarker
                : new ProjectLint(ProjectLint.Status.UNCONFIGURED, "", "根目录没有 lint 清单", settings.getTimeoutSeconds());
    }

    /**
     * 将 package.json 的 lint 脚本展开为冻结正文，防止运行中途改写脚本绕过检查
     */
    static ProjectLint freeze(Path root, ProjectLint found) {
        if (found == null || !found.ready() || root == null) {
            return found;
        }
        String script = scriptBody(root, found.source());
        if (script.isBlank()) {
            return found;
        }
        // 仅当脚本正文确证为单包、只读、文件级直接 linter 时追加 {files}，避免破坏复合脚本与 monorepo 运行器
        String command = script.contains("{files}") || !ProjectLintCommand.canAppendFilesPlaceholder(script)
                ? script : script + " {files}";
        return new ProjectLint(ProjectLint.Status.READY, command, found.source(), found.timeoutSeconds());
    }

    /**
     * 计算规则文件、pyproject lint 段及命令引用脚本的快照摘要，用于检测运行期篡改
     */
    static String digest(Path root, ProjectLint lint) {
        if (root == null || lint == null) {
            return "";
        }
        // 1. 记录冻结命令、脚本正文、各受保护规则文件以及 pyproject.toml 的 lint 段落
        StringBuilder out = new StringBuilder();
        out.append(lint.command()).append('\n').append(lint.source()).append('\n');
        out.append("script=").append(scriptBody(root, lint.source())).append('\n');
        for (String name : RULE_FILES) {
            out.append(name).append('=').append(readSmall(root.resolve(name))).append('\n');
        }
        out.append("pyproject.lint=").append(pyprojectLintSections(root)).append('\n');

        // 2. 命令直接调用了仓库内自定义脚本（如 scripts/quality-gate.mjs）时，也把它并入摘要防中途改空
        for (String token : lint.command().split("\\s+")) {
            if (token.contains("/") || token.endsWith(".js") || token.endsWith(".mjs") || token.endsWith(".cjs")
                    || token.endsWith(".py") || token.endsWith(".sh")) {
                out.append(token).append('=').append(readSmall(root.resolve(token))).append('\n');
            }
        }
        return out.toString();
    }

    /** 从根 package.json 提取 scripts.lint 或像 lint 的 scripts.check，并按锁文件匹配包管理器 */
    private static ProjectLint fromPackageJson(Path root, int timeout) {
        Path file = root.resolve("package.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            // 读取 scripts 字段；scripts.lint 无条件采纳，scripts.check 必须长得像 linter 才采纳以免误跑全量构建
            Map<?, ?> json = Jsons.readMapFile(file);
            Object scripts = json == null ? null : json.get("scripts");
            if (!(scripts instanceof Map<?, ?> map)) {
                return null;
            }
            String lint = Jsons.asText(map.get("lint"));
            if (!lint.isBlank()) {
                String cmd = ProjectLintCommand.canAppendFilesPlaceholder(lint)
                        ? runner(root, "lint") + " {files}" : runner(root, "lint");
                return new ProjectLint(ProjectLint.Status.READY, cmd, "package.json scripts.lint", timeout);
            }
            String check = Jsons.asText(map.get("check"));
            if (looksLikeLint(check)) {
                String cmd = ProjectLintCommand.canAppendFilesPlaceholder(check)
                        ? runner(root, "check") + " {files}" : runner(root, "check");
                return new ProjectLint(ProjectLint.Status.READY, cmd, "package.json scripts.check", timeout);
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        return null;
    }

    /** 判断 package.json 的 check 脚本正文里是否真的调用了常见静态检查工具 */
    private static boolean looksLikeLint(String script) {
        String lower = script.toLowerCase(Locale.ROOT);
        return lower.contains("eslint") || lower.contains("biome") || lower.contains("ruff")
                || lower.contains("stylelint") || lower.contains("prettier") || lower.contains("phpcs")
                || lower.contains("rubocop") || lower.contains("golangci") || lower.contains("ktlint")
                || lower.contains("checkstyle") || lower.contains("detekt") || lower.contains("clippy");
    }

    /** 根据仓库根目录锁文件选择 pnpm / yarn / bun / npm 来运行 package.json 脚本 */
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

    /** 按 ROOT_MARKERS 固定优先级顺序匹配第一个命中的仓库 lint 工具 */
    private static ProjectLint fromMarker(Path root, int timeout) {
        for (MarkerProbe probe : ROOT_MARKERS) {
            if (probe.getPresent().test(root)) {
                return new ProjectLint(ProjectLint.Status.READY, probe.getCommand(), probe.getSource(), timeout);
            }
        }
        return null;
    }

    /** 检查根目录 pyproject.toml 是否包含指定工具节标记（如 [tool.ruff]） */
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

    /** 检查根目录是否存在候选文件名中的任意一个普通文件（不跟随符号链接） */
    private static boolean anyExisting(Path root, String... names) {
        for (String name : names) {
            if (exists(root, name)) {
                return true;
            }
        }
        return false;
    }

    /** 读取 package.json 中对应脚本的原始正文，用于冻结命令与篡改检测 */
    private static String scriptBody(Path root, String source) {
        if (source == null || !source.startsWith("package.json scripts.")) {
            return "";
        }
        String name = source.substring("package.json scripts.".length());
        Path file = root.resolve("package.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        // 解析 scripts 字典并取出目标脚本文本，文件损坏时返回空串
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

    /**
     * 仅提取 pyproject.toml 中的 lint/格式工具段纳入防篡改摘要，避免正常增删项目依赖触发误拦
     */
    private static String pyprojectLintSections(Path root) {
        String text = readSmall(root.resolve("pyproject.toml"));
        if (text.isBlank()) {
            return "";
        }
        // 逐行按 TOML 的 [section] 头切换状态，只把属于 lint/格式工具的段拼进摘要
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

    /** 不跟随符号链接有界读取单个配置文件文本，超过 20000 字符截断 */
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

    /** 读取工作区 .pilot/settings.json 中的 quality.command 与 timeoutSeconds 配置 */
    private static Settings readSettings(Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Settings.ABSENT;
        }
        // 解析 quality 子对象；缺失、格式非法或超时不合法时回退默认值
        try {
            Map<?, ?> root = Jsons.readMapFile(file);
            Object quality = root == null ? null : root.get("quality");
            if (!(quality instanceof Map<?, ?> map)) {
                return Settings.ABSENT;
            }
            int timeout = (int) Jsons.asLong(map.get("timeoutSeconds"), 0);
            return new Settings(Jsons.asText(map.get("command")),
                    timeout < 1 ? DEFAULT_TIMEOUT_SECONDS : timeout);
        } catch (IOException | RuntimeException ignored) {
            return Settings.ABSENT;
        }
    }

    /** 工作区 .pilot/settings.json 的 quality 配置快照 */
    @Getter
    private static class Settings {
        static final Settings ABSENT = new Settings("", DEFAULT_TIMEOUT_SECONDS); // 未配置时的默认空快照

        private final String command; // quality.command 显式命令
        private final int timeoutSeconds; // quality.timeoutSeconds 超时秒数

        /** 构造显式 lint 配置项 */
        Settings(String command, int timeoutSeconds) {
            this.command = command;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    /** 根目录单条 lint 标记探针定义 */
    @Getter
    private static class MarkerProbe {
        private final Predicate<Path> present; // 根目录命中判定条件
        private final String command; // 命中后对应的 lint 命令模板
        private final String source; // 发现来源说明

        /** 构造根目录探测项 */
        MarkerProbe(Predicate<Path> present, String command, String source) {
            this.present = present;
            this.command = command;
            this.source = source;
        }
    }
}
