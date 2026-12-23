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
            "config/quality/rules.json", "config/java/checkstyle-strict.xml");
    private static final List<String> PYPROJECT_LINT_SECTIONS = List.of(
            "[tool.ruff", "[tool.mypy", "[tool.flake8", "[tool.pylint", "[tool.pyright", "[tool.isort", "[tool.black");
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

    private static boolean looksLikeLint(String script) {
        String lower = script.toLowerCase(Locale.ROOT);
        return lower.contains("eslint") || lower.contains("biome") || lower.contains("ruff")
                || lower.contains("stylelint") || lower.contains("prettier") || lower.contains("phpcs")
                || lower.contains("rubocop") || lower.contains("golangci") || lower.contains("ktlint")
                || lower.contains("checkstyle") || lower.contains("detekt") || lower.contains("clippy");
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
            if (probe.getPresent().test(root)) {
                return new ProjectLint(ProjectLint.Status.READY, probe.getCommand(), probe.getSource(), timeout);
            }
        }
        return null;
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

    /**
     * 仅提取 pyproject.toml 中的 lint/格式工具段纳入防篡改摘要，避免正常增删项目依赖触发误拦
     */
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
            int timeout = (int) Jsons.asLong(map.get("timeoutSeconds"), 0);
            return new Settings(Jsons.asText(map.get("command")),
                    timeout < 1 ? DEFAULT_TIMEOUT_SECONDS : timeout);
        } catch (IOException | RuntimeException ignored) {
            return Settings.ABSENT;
        }
    }

    @Getter
    private static class Settings {
        static final Settings ABSENT = new Settings("", DEFAULT_TIMEOUT_SECONDS);

        private final String command; // quality.command 显式命令
        private final int timeoutSeconds; // quality.timeoutSeconds 超时秒数

        Settings(String command, int timeoutSeconds) {
            this.command = command;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    @Getter
    private static class MarkerProbe {
        private final Predicate<Path> present; // 根目录命中判定条件
        private final String command; // 命中后对应的 lint 命令模板
        private final String source; // 发现来源说明

        MarkerProbe(Predicate<Path> present, String command, String source) {
            this.present = present;
            this.command = command;
            this.source = source;
        }
    }
}
