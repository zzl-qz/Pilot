package com.pilot.server.validation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Copies;

import lombok.Getter;

/**
 * 项目验证策略服务：从工作区 {@code pilot.policy.yaml}（或 {@code .pilot/policy.yaml}）读取路径与必跑检查规则。
 * 缺失必需检查时任务控制状态落为 VERIFICATION_FAILED；策略文件不存在视为未配置，存在但解析失败则 fail-closed 报错
 */
@Service
public class VerificationPolicyService {

    static final String ROOT_POLICY = "pilot.policy.yaml"; // 工作区根目录策略文件
    static final String HIDDEN_POLICY = ".pilot/policy.yaml"; // 工作区隐藏目录策略文件
    private static final long MAX_POLICY_BYTES = 256 * 1024; // 策略文件体积上限（256 KiB）
    private static final Pattern EXIT_ZERO = Pattern.compile("^(.*?)\\s*(?:→|->)\\s*exit\\s+0\\s*$", Pattern.DOTALL);

    /**
     * 策略核对报告（跨包公开契约）
     */
    public record PolicyReport(boolean configured, String source, String requirement, boolean allowOverride,
        List<String> required, List<String> matchedFiles, List<String> satisfied, List<String> missing, String error,
        boolean passed) {
        public PolicyReport(boolean configured, String source, String requirement, boolean allowOverride,
            List<String> required, List<String> matchedFiles, List<String> satisfied, List<String> missing,
            String error) {
            this(configured, source, requirement, allowOverride, required, matchedFiles, satisfied, missing, error,
                false);
        }

        public PolicyReport {
            requirement = "any".equals(requirement) ? "any" : "all";
            required = Copies.list(required);
            matchedFiles = Copies.list(matchedFiles);
            satisfied = Copies.list(satisfied);
            missing = Copies.list(missing);
            source = Copies.text(source);
            error = Copies.text(error);
            passed = !configured || (error.isBlank() && (allowOverride || required.isEmpty()
                || ("any".equals(requirement) ? !satisfied.isEmpty() : missing.isEmpty())));
        }

        /** 未配置策略时的默认通过报告 */
        public static PolicyReport notConfigured() {
            return new PolicyReport(false, "", "all", false, List.of(), List.of(), List.of(), List.of(), "");
        }

        /** 策略文件解析或路径校验失败时的阻断报告 */
        public static PolicyReport malformed(String source, String error) {
            return new PolicyReport(true, source, "all", false, List.of(), List.of(), List.of(), List.of(), error);
        }
    }

    /** 读取并执行工作区验证策略；工作区为空或无策略文件时返回未配置 */
    public PolicyReport evaluate(Path workspace, List<String> changedFiles, List<String> checks) {
        Path root = workspace == null ? null : workspace.toAbsolutePath().normalize();
        Path file = policyFile(root);
        if (file == null) {
            return PolicyReport.notConfigured();
        }
        String source = relative(root, file);

        // 解析真实路径并防止符号链接越界指向工作区外部
        try {
            file = file.toRealPath();
            if (!file.startsWith(root.toRealPath())) {
                return PolicyReport.malformed(source, "策略文件指向工作区之外");
            }
        } catch (IOException | SecurityException unavailable) {
            return PolicyReport.malformed(source, "无法确认工作区内的策略文件路径");
        }

        Parsed parsed = parse(file);
        if (!parsed.getError().isBlank()) {
            return PolicyReport.malformed(source, parsed.getError());
        }

        // 按策略规则顺序收集命中的改动文件与必跑命令
        List<String> files = normalizePaths(changedFiles);
        LinkedHashSet<String> required = new LinkedHashSet<>();
        LinkedHashSet<String> matched = new LinkedHashSet<>();
        for (Rule rule : parsed.getRules()) {
            List<String> hits = files.stream().filter(path -> globMatches(rule.getPattern(), path)).toList();
            if (hits.isEmpty()) {
                continue;
            }
            matched.addAll(hits);
            required.addAll(rule.getCommands());
        }

        // 对照已通过检查集合计算满足与缺失项
        Set<String> passing = passingCommands(checks);
        List<String> satisfied =
            required.stream().filter(command -> passing.contains(normalizeCommand(command))).toList();
        List<String> missing =
            required.stream().filter(command -> !passing.contains(normalizeCommand(command))).toList();
        return new PolicyReport(true, source, parsed.getRequirement(), parsed.isAllowOverride(), List.copyOf(required),
            List.copyOf(matched), satisfied, missing, "");
    }

    /** 在模型交付前反馈项目必需检查的缺口，已满足时返回空串 */
    public String deliveryGap(Path workspace, List<String> changedFiles, List<String> checks) {
        PolicyReport report = evaluate(workspace, changedFiles, checks);
        if (report.passed()) {
            return "";
        }
        if (!report.error().isBlank()) {
            return "无法核对 " + report.source() + "，" + Texts.oneLine(SecretScrubber.scrub(report.error()), 400);
        }
        String requirement = "any".equals(report.requirement()) ? "至少补验其中一项" : "仍需补验以下检查";
        String missing = Texts.oneLine(SecretScrubber.scrub(String.join("、", report.missing())), 900);
        return "当前改动尚未满足 " + report.source() + " 的要求，" + requirement + "。\n" + missing;
    }

    // 同一检查只认最新执行结果，防止缩小范围或失败后被旧通过记录覆盖
    private static Set<String> passingCommands(List<String> checks) {
        Set<String> commands = new LinkedHashSet<>();
        for (String check : checks == null ? List.<String>of() : checks) {
            if (check == null || check.isBlank()) {
                continue;
            }
            String command = normalizeCommand(check);
            if (EXIT_ZERO.matcher(check.strip()).matches()) {
                commands.add(command);
            } else {
                commands.remove(command);
            }
        }
        return commands;
    }

    private static String normalizeCommand(String value) {
        return VerificationCheck.commandKey(Texts.oneLine(value, Integer.MAX_VALUE));
    }

    private Path policyFile(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return null;
        }
        Path root = workspace.resolve(ROOT_POLICY);
        if (Files.isRegularFile(root)) {
            return root;
        }
        Path hidden = workspace.resolve(HIDDEN_POLICY);
        return Files.isRegularFile(hidden) ? hidden : null;
    }

    private Parsed parse(Path file) {
        String text;
        try {
            if (Files.size(file) > MAX_POLICY_BYTES) {
                return Parsed.error("策略文件超过 256 KB");
            }
            text = Files.readString(file, StandardCharsets.UTF_8).replace("\uFEFF", "");
        } catch (IOException e) {
            return Parsed.error("读取策略文件失败：" + e.getMessage());
        }

        Object loaded;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(20);
            options.setNestingDepthLimit(20);
            options.setCodePointLimit((int)MAX_POLICY_BYTES);
            loaded = new Yaml(new SafeConstructor(options)).load(text);
        } catch (YAMLException e) {
            return Parsed.error("策略 YAML 无效：" + e.getMessage());
        }
        if (loaded == null) {
            return new Parsed(List.of(), "all", false, "");
        }
        if (!(loaded instanceof Map<?, ?> root)) {
            return Parsed.error("策略顶层必须是字段映射");
        }

        // 解析 checks 规则映射或命令列表
        List<Rule> rules = new ArrayList<>();
        String error = parseChecks(root.get("checks"), rules);
        if (!error.isBlank()) {
            return Parsed.error(error);
        }

        // 解析 completion 完成门槛配置
        String requirement = "all";
        boolean allowOverride = false;
        Object completion = root.get("completion");
        if (completion != null) {
            if (!(completion instanceof Map<?, ?> map)) {
                return Parsed.error("completion 必须是字段映射");
            }
            Object require = map.get("require");
            if (require != null) {
                String value = String.valueOf(require).strip().toLowerCase(Locale.ROOT);
                if (!"all".equals(value) && !"any".equals(value)) {
                    return Parsed.error("completion.require 只接受 all / any");
                }
                requirement = value;
            }
            Object override = map.get("allowOverride");
            if (override != null) {
                if (!(override instanceof Boolean flag)) {
                    return Parsed.error("completion.allowOverride 必须是布尔值");
                }
                allowOverride = flag;
            }
        }
        return new Parsed(List.copyOf(rules), requirement, allowOverride, "");
    }

    private String parseChecks(Object checks, List<Rule> rules) {
        if (checks == null) {
            return "";
        }
        if (checks instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String pattern = String.valueOf(entry.getKey()).strip();
                if (pattern.isEmpty()) {
                    return "checks 的路径模式不能为空";
                }
                List<String> commands = commands(entry.getValue());
                if (commands.isEmpty()) {
                    return "checks." + pattern + " 至少需要一条命令";
                }
                rules.add(new Rule(pattern, commands));
            }
            return "";
        }
        if (checks instanceof List<?> list) {
            List<String> commands = commands(list);
            if (commands.isEmpty()) {
                return "checks 列表不能为空";
            }
            rules.add(new Rule("**", commands));
            return "";
        }
        if (checks instanceof String text) {
            List<String> commands = commands(text);
            return commands.isEmpty() ? "checks 至少需要一条命令" : addRule(rules, "**", commands);
        }
        return "checks 必须是路径到命令的映射，或命令列表";
    }

    private static String addRule(List<Rule> rules, String pattern, List<String> commands) {
        rules.add(new Rule(pattern, commands));
        return "";
    }

    private static List<String> commands(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof String text) {
            return text.isBlank() ? List.of() : List.of(text.strip());
        }
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                if (item == null) {
                    continue;
                }
                String command = String.valueOf(item).strip();
                if (!command.isEmpty()) {
                    result.add(command);
                }
            }
            return List.copyOf(result);
        }
        return List.of();
    }

    private static List<String> normalizePaths(List<String> files) {
        if (files == null) {
            return List.of();
        }
        return files.stream().filter(file -> file != null && !file.isBlank()).map(file -> {
            String path = file.replace('\\', '/').strip();
            while (path.startsWith("./")) {
                path = path.substring(2);
            }
            return path;
        }).filter(path -> !path.isEmpty()).distinct().toList();
    }

    /** 路径 glob 匹配：** 跨目录，* 单段，? 单字符；无通配符时按精确路径或目录前缀匹配 */
    static boolean globMatches(String pattern, String path) {
        if (pattern == null || path == null) {
            return false;
        }
        String glob = pattern.replace('\\', '/').strip();
        String target = path.replace('\\', '/').strip();
        while (glob.startsWith("./")) {
            glob = glob.substring(2);
        }
        while (target.startsWith("./")) {
            target = target.substring(2);
        }
        if (glob.isEmpty()) {
            return false;
        }
        if ("*".equals(glob) || "**".equals(glob)) {
            return true;
        }
        if (glob.indexOf('*') < 0 && glob.indexOf('?') < 0) {
            return target.equals(glob) || target.startsWith(glob.endsWith("/") ? glob : glob + "/");
        }
        StringBuilder regex = new StringBuilder("^");
        for (int index = 0; index < glob.length(); index++) {
            char character = glob.charAt(index);
            if (character == '*') {
                if (index + 1 < glob.length() && glob.charAt(index + 1) == '*') {
                    index++;
                    if (index + 1 < glob.length() && glob.charAt(index + 1) == '/') {
                        index++;
                        regex.append("(?:.*/)?");
                    } else {
                        regex.append(".*");
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (character == '?') {
                regex.append("[^/]");
            } else {
                regex.append(Pattern.quote(String.valueOf(character)));
            }
        }
        regex.append('$');
        return target.matches(regex.toString());
    }

    private static String relative(Path root, Path file) {
        try {
            return root.relativize(file).toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return file.toString();
        }
    }

    @Getter
    private static class Rule {
        private final String pattern; // 路径匹配模式
        private final List<String> commands; // 命中的必跑命令

        Rule(String pattern, List<String> commands) {
            this.pattern = pattern;
            this.commands = commands;
        }
    }

    @Getter
    private static class Parsed {
        private final List<Rule> rules; // 策略规则列表
        private final String requirement; // 完成要求（all / any）
        private final boolean allowOverride; // 是否允许覆盖缺失项
        private final String error; // 解析或校验错误

        Parsed(List<Rule> rules, String requirement, boolean allowOverride, String error) {
            this.rules = rules;
            this.requirement = requirement;
            this.allowOverride = allowOverride;
            this.error = error;
        }

        static Parsed error(String message) {
            return new Parsed(List.of(), "all", false, message);
        }
    }
}
