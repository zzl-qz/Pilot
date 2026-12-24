package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.server.agent.MonorepoWorkspaceScanner.PackageScriptsSummary;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Node 子项目清单与脚本解析协作者：解析 pnpm-workspace.yaml / package.json#workspaces、
 * 双配额抽取关键验证脚本并轻探测独立 check-* 脚本。
 */
@Slf4j
final class MonorepoWorkspaceScripts {

    private static final JsonMapper JSON = JsonMapper.builder().build(); // 复用清单 JSON 解析器
    static final int MAX_BASE_SCRIPTS = 8; // 基础门禁脚本上限
    static final int MAX_TARGETED_SCRIPTS = 20; // 定向检查脚本上限
    static final int MAX_PACKAGE_SCRIPTS = MAX_BASE_SCRIPTS + MAX_TARGETED_SCRIPTS; // 单包展示脚本总上限
    private static final int MAX_PACKAGE_JSON_BYTES = 64 * 1024; // 清单文件最大读取字节数

    private static final int PRIORITY_TYPECHECK = 10; // 类型检查核心脚本优先级
    private static final int PRIORITY_TYPECHECK_VARIANT = 15; // 类型检查变体优先级
    private static final int PRIORITY_LINT = 20; // Lint 核心脚本优先级
    private static final int PRIORITY_LINT_VARIANT = 25; // Lint 变体优先级
    private static final int PRIORITY_TEST = 30; // 测试核心脚本优先级
    private static final int PRIORITY_BUILD = 40; // 构建核心脚本优先级
    private static final int PRIORITY_BUILD_VARIANT = 45; // 构建变体优先级
    private static final int PRIORITY_DOMAIN_CHECK = 50; // check:* 领域检查优先级
    private static final int PRIORITY_DOMAIN_VERIFY = 52; // verify:* 领域校验优先级
    private static final int PRIORITY_DOMAIN_TEST = 55; // test:* 领域测试优先级
    private static final int PRIORITY_OTHER_KEY = 60; // 其他关键脚本优先级

    private static final List<String> KEY_SCRIPT_PREFIXES = List.of("test", "lint", "tsc", "typecheck", "type-check",
        "vue-tsc", "eslint", "vitest", "jest", "biome", "check", "build", "verify");
    private static final Set<String> TYPECHECK_SCRIPTS =
        Set.of("tsc", "typecheck", "type-check", "check-types", "check:types", "vue-tsc");
    private static final List<String> TYPECHECK_PREFIXES =
        List.of("tsc", "typecheck", "type-check", "check-types", "vue-tsc");
    private static final Set<String> LINT_SCRIPTS = Set.of("lint", "biome:lint", "biome:check", "eslint");
    private static final List<String> LINT_PREFIXES = List.of("lint", "eslint", "biome");
    private static final Set<String> TEST_SCRIPTS = Set.of("test", "vitest", "jest");
    private static final Set<String> BUILD_SCRIPTS = Set.of("build");
    private static final Pattern STANDALONE_CHECK_FILE =
        Pattern.compile("^check-.+\\.(?:cjs|mjs|js|sh)$", Pattern.CASE_INSENSITIVE);

    private MonorepoWorkspaceScripts() {
    }

    static List<String> extractKeyPackageScripts(Path packageJson, int maxCount) {
        if (maxCount <= 0) {
            return List.of();
        }
        List<String> all = inspectPackageScripts(packageJson).allScripts();
        return all.size() <= maxCount ? all : List.copyOf(all.subList(0, maxCount));
    }

    /** 双配额抽取关键 scripts：基础门禁 <= 8 条 + 定向检查 check:* / verify:* / test:* <= 20 条。 */
    static PackageScriptsSummary inspectPackageScripts(Path packageJson) {
        String raw = readSmallUtf8(packageJson);
        if (raw.isEmpty()) {
            return PackageScriptsSummary.EMPTY;
        }
        try {
            JsonNode scripts = JSON.readTree(raw).path("scripts");
            if (!scripts.isObject()) {
                return PackageScriptsSummary.EMPTY;
            }
            String testBody = scripts.path("test").asString("").toLowerCase(Locale.ROOT);
            boolean slowFullTest = testBody.contains("--runinband") || testBody.contains("playwright")
                || testBody.contains("cypress") || testBody.contains("jest");
            List<String> base = new ArrayList<>();
            List<String> targeted = new ArrayList<>();
            for (String name : scripts.propertyNames()) {
                if (isKeyNodeScript(name)) {
                    (isTargetedCheckScript(name) ? targeted : base).add(name);
                }
            }
            Comparator<String> order =
                Comparator.comparingInt(MonorepoWorkspaceScripts::scriptPriority).thenComparing(String::compareTo);
            List<String> keptBase = base.stream().sorted(order).limit(MAX_BASE_SCRIPTS).toList();
            List<String> keptTargeted = targeted.stream().sorted(order).limit(MAX_TARGETED_SCRIPTS).toList();
            int omitted = (base.size() - keptBase.size()) + (targeted.size() - keptTargeted.size());
            return new PackageScriptsSummary(keptBase, keptTargeted, omitted, slowFullTest);
        } catch (RuntimeException e) {
            log.debug("解析 package.json scripts 失败 ({}): {}", packageJson, e.getMessage());
            return PackageScriptsSummary.EMPTY;
        }
    }

    /** 轻探测项目 scripts/check-*.{cjs,mjs,js,sh} 独立定向检查脚本。 */
    static List<String> discoverStandaloneCheckScripts(Path projectDir) {
        Path scriptsDir = projectDir == null ? null : projectDir.resolve("scripts");
        if (scriptsDir == null || !Files.isDirectory(scriptsDir) || Files.isSymbolicLink(scriptsDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(scriptsDir)) {
            return files.filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p))
                .map(p -> p.getFileName().toString())
                .filter(name -> STANDALONE_CHECK_FILE.matcher(name).matches())
                .sorted().map(name -> "scripts/" + name).toList();
        } catch (IOException e) {
            log.debug("探测 scripts/check-* 失败 ({}): {}", scriptsDir, e.getMessage());
            return List.of();
        }
    }

    static List<String> readPnpmWorkspacePatterns(Path root) {
        String text = readSmallUtf8(root.resolve("pnpm-workspace.yaml"));
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> patterns = new ArrayList<>();
        boolean inPackages = false;
        for (String rawLine : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            String stripped = rawLine.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            if (!Character.isWhitespace(rawLine.charAt(0))) {
                inPackages = stripped.startsWith("packages:");
                continue;
            }
            if (inPackages && stripped.startsWith("-")) {
                String item = stripYamlValue(stripped.substring(1));
                if (!item.isEmpty()) {
                    patterns.add(item);
                }
            }
        }
        return patterns;
    }

    static List<String> readPackageJsonWorkspaces(Path root) {
        String raw = readSmallUtf8(root.resolve("package.json"));
        if (raw.isEmpty()) {
            return List.of();
        }
        try {
            JsonNode workspaces = JSON.readTree(raw).path("workspaces");
            JsonNode array =
                workspaces.isArray() ? workspaces : (workspaces.isObject() ? workspaces.path("packages") : null);
            if (array == null || !array.isArray()) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>();
            for (JsonNode item : array) {
                String val = item.asString("").strip();
                if (!val.isEmpty()) {
                    patterns.add(val);
                }
            }
            return patterns;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    static String readSmallUtf8(Path file) {
        if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try {
            byte[] all = Files.readAllBytes(file);
            return new String(all, 0, Math.min(all.length, MAX_PACKAGE_JSON_BYTES), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取清单文件失败 ({}): {}", file, e.getMessage());
            return "";
        }
    }

    private static String stripYamlValue(String raw) {
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        char first = s.charAt(0);
        if (first == '\'' || first == '"') {
            int end = s.indexOf(first, 1);
            return end > 0 ? s.substring(1, end).strip() : s.substring(1).strip();
        }
        int comment = s.indexOf(" #");
        return (comment >= 0 ? s.substring(0, comment) : s).strip();
    }

    private static boolean isTargetedCheckScript(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT);
        return !TYPECHECK_SCRIPTS.contains(lower)
            && (hasPrefixDelim(lower, "check") || hasPrefixDelim(lower, "verify") || hasPrefixDelim(lower, "test"));
    }

    private static boolean hasPrefixDelim(String lower, String prefix) {
        return lower.startsWith(prefix + ":") || lower.startsWith(prefix + "-") || lower.startsWith(prefix + "_");
    }

    private static int scriptPriority(String name) {
        String lower = name.strip().toLowerCase(Locale.ROOT);
        if (TYPECHECK_SCRIPTS.contains(lower)) {
            return PRIORITY_TYPECHECK;
        }
        if (TYPECHECK_PREFIXES.stream().anyMatch(p -> hasPrefixDelim(lower, p))) {
            return PRIORITY_TYPECHECK_VARIANT;
        }
        if (LINT_SCRIPTS.contains(lower)) {
            return PRIORITY_LINT;
        }
        if (LINT_PREFIXES.stream().anyMatch(p -> hasPrefixDelim(lower, p))) {
            return PRIORITY_LINT_VARIANT;
        }
        if (TEST_SCRIPTS.contains(lower)) {
            return PRIORITY_TEST;
        }
        if (BUILD_SCRIPTS.contains(lower)) {
            return PRIORITY_BUILD;
        }
        if (hasPrefixDelim(lower, "build")) {
            return PRIORITY_BUILD_VARIANT;
        }
        if (hasPrefixDelim(lower, "check")) {
            return PRIORITY_DOMAIN_CHECK;
        }
        if (hasPrefixDelim(lower, "verify")) {
            return PRIORITY_DOMAIN_VERIFY;
        }
        return hasPrefixDelim(lower, "test") ? PRIORITY_DOMAIN_TEST : PRIORITY_OTHER_KEY;
    }

    private static boolean isKeyNodeScript(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        return KEY_SCRIPT_PREFIXES.stream().anyMatch(p -> lower.equals(p) || hasPrefixDelim(lower, p));
    }
}
