package com.pilot.core.workspace;

import lombok.EqualsAndHashCode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 子 Agent 的硬隔离权限视图：限定可见文件、可写负责范围、允许工具与可执行命令前缀
 * 禁止清单始终优先于允许清单；允许清单为空表示不额外收窄。
 */
@EqualsAndHashCode
public class AgentScope {

    private final List<String> allowFiles; // 可读文件路径白名单（空表示全工作区可读）
    private final List<String> denyFiles; // 禁止访问的文件路径黑名单
    private final List<String> writableFiles; // 额外收窄的可写负责范围（空表示不额外收窄）
    private final Set<String> allowTools; // 允许调用的工具名白名单（支持 * 通配符）
    private final Set<String> denyTools; // 禁止调用的工具名黑名单
    private final List<String> allowCommands; // 允许执行的命令参数前缀白名单
    private final List<String> denyCommands; // 禁止执行的命令参数前缀黑名单
    private final boolean writable; // 是否允许执行文件写入操作

    /**
     * 私有构造：把路径、工具名、命令前缀统一规整并去重，防止大小写或多余斜杠绕过校验
     */
    private AgentScope(Collection<String> allowFiles, Collection<String> denyFiles, Collection<String> writableFiles,
                       Collection<String> allowTools, Collection<String> denyTools, Collection<String> allowCommands,
                       Collection<String> denyCommands, boolean writable) {
        this.allowFiles = ScopePatternMatcher.clean(allowFiles, ScopePatternMatcher::normalizePath);
        this.denyFiles = ScopePatternMatcher.clean(denyFiles, ScopePatternMatcher::normalizePath);
        this.writableFiles = ScopePatternMatcher.clean(writableFiles, ScopePatternMatcher::normalizePath);
        this.allowTools = Set.copyOf(ScopePatternMatcher.clean(allowTools, value -> value.strip().toLowerCase(Locale.ROOT)));
        this.denyTools = Set.copyOf(ScopePatternMatcher.clean(denyTools, value -> value.strip().toLowerCase(Locale.ROOT)));
        this.allowCommands = ScopePatternMatcher.clean(allowCommands,
                value -> String.join(" ", ScopePatternMatcher.commandTokens(value)));
        this.denyCommands = ScopePatternMatcher.clean(denyCommands,
                value -> String.join(" ", ScopePatternMatcher.commandTokens(value)));
        this.writable = writable;
    }

    /**
     * 构建只读审计视图：可按范围读取文件，一律禁止写入
     */
    public static AgentScope readOnly(Collection<String> allowFiles, Collection<String> denyFiles) {
        return new AgentScope(allowFiles, denyFiles, List.of(), List.of(), List.of(), List.of(), List.of(), false);
    }

    /**
     * 构建可写视图：允许在允许范围内提交改动
     */
    public static AgentScope readWrite(Collection<String> allowFiles, Collection<String> denyFiles) {
        return new AgentScope(allowFiles, denyFiles, List.of(), List.of(), List.of(), List.of(), List.of(), true);
    }

    /**
     * 限定可写负责范围（可读全仓，仅允许写此清单内路径）；空清单表示不额外收窄
     */
    public AgentScope withWritableFiles(Collection<String> writableFiles) {
        return new AgentScope(allowFiles, denyFiles, writableFiles, allowTools, denyTools, allowCommands, denyCommands,
                writable);
    }

    /**
     * 配置允许和禁止调用的工具清单（禁止清单优先级高于允许清单）
     */
    public AgentScope withTools(Collection<String> allowTools, Collection<String> denyTools) {
        return new AgentScope(allowFiles, denyFiles, writableFiles, allowTools, denyTools, allowCommands, denyCommands,
                writable);
    }

    /**
     * 配置命令白名单与黑名单（空允许清单表示沿用内置可执行白名单）
     */
    public AgentScope withCommands(Collection<String> allowCommands, Collection<String> denyCommands) {
        return new AgentScope(allowFiles, denyFiles, writableFiles, allowTools, denyTools, allowCommands, denyCommands,
                writable);
    }

    /**
     * 返回切换了可写总开关的新权限视图，其余规则保持不变
     */
    public AgentScope withWritable(boolean writable) {
        return new AgentScope(allowFiles, denyFiles, writableFiles, allowTools, denyTools, allowCommands, denyCommands,
                writable);
    }

    public List<String> allowFiles() {
        return allowFiles;
    }

    public List<String> denyFiles() {
        return denyFiles;
    }

    public List<String> writableFiles() {
        return writableFiles;
    }

    public Set<String> allowTools() {
        return allowTools;
    }

    public Set<String> denyTools() {
        return denyTools;
    }

    public List<String> allowCommands() {
        return allowCommands;
    }

    public List<String> denyCommands() {
        return denyCommands;
    }

    public boolean writable() {
        return writable;
    }

    /**
     * 判断相对路径是否在可读视图内（使用工作区相对 / 分隔形式）
     */
    public boolean allowsPath(String relativePath) {
        String path = ScopePatternMatcher.normalizePath(relativePath);
        if (path.isEmpty()) {
            return false;
        }
        if (ScopePatternMatcher.matchesAny(denyFiles, path)) {
            return false;
        }
        return allowFiles.isEmpty() || ScopePatternMatcher.matchesAny(allowFiles, path);
    }

    /**
     * 判断路径是否允许写入：先校验可读视图与可写开关，再校验负责范围
     */
    public boolean allowsWritePath(String relativePath) {
        if (!writable || !allowsPath(relativePath)) {
            return false;
        }
        if (writableFiles.isEmpty()) {
            return true;
        }
        return ScopePatternMatcher.matchesAny(writableFiles, ScopePatternMatcher.normalizePath(relativePath));
    }

    /**
     * 保守判定两组路径通配符范围是否可能重叠（任一组为空视为覆盖全仓，必然重叠）
     */
    public static boolean pathsMayOverlap(Collection<String> left, Collection<String> right) {
        return ScopePatternMatcher.pathsMayOverlap(left, right);
    }

    /**
     * 判断目录是否可见：即使目录本身未直接被白名单覆盖，只要其下存在白名单路径仍允许列出
     */
    public boolean allowsDirectory(String relativePath) {
        String path = ScopePatternMatcher.normalizePath(relativePath);
        if (path.isEmpty()) {
            return true;
        }

        // 先排查目录黑名单（含显式 dir/** 规则）
        if (ScopePatternMatcher.matchesAny(denyFiles, path)) {
            return false;
        }
        for (String glob : denyFiles) {
            if (glob.endsWith("/**") && path.equals(glob.substring(0, glob.length() - 3))) {
                return false;
            }
        }

        if (allowFiles.isEmpty() || allowsPath(path)) {
            return true;
        }

        // 允许白名单中指向该目录子孙路径的祖先目录被列举
        for (String glob : allowFiles) {
            if (glob.startsWith("**")) {
                return true;
            }
            String literal = ScopePatternMatcher.literalPrefix(glob, false);
            if (!literal.isEmpty() && (literal.equals(path) || literal.startsWith(path + "/"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 提取通配符之前的字面前缀；includeCharClasses 为 true 时同时在 {} / [] 处截断
     */
    public static String literalPrefix(String glob, boolean includeCharClasses) {
        return ScopePatternMatcher.literalPrefix(glob, includeCharClasses);
    }

    /**
     * 判断工具名是否在允许清单内（支持 * 通配符，禁止清单优先）
     */
    public boolean allowsTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }

        String name = toolName.strip().toLowerCase(Locale.ROOT);
        if (ScopePatternMatcher.matchesAny(denyTools, name)) {
            return false;
        }
        return allowTools.isEmpty() || ScopePatternMatcher.matchesAny(allowTools, name);
    }

    /**
     * 判断命令字符串是否在视图内（按参数前缀匹配，* 匹配单参数，** 匹配后续参数）
     */
    public boolean allowsCommand(String command) {
        return allowsCommandArgs(ScopePatternMatcher.commandTokens(command));
    }

    /**
     * 使用已分词的参数集合做命令白名单校验，避免引号内空格被二次拆分
     */
    public boolean allowsCommandArgs(Collection<String> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }

        // 先洗掉空参数并统一转小写，避免参数大小写差异绕过命令黑白名单
        List<String> tokens = new ArrayList<>();
        for (String arg : args) {
            if (arg != null && !arg.isBlank()) {
                tokens.add(arg.strip().toLowerCase(Locale.ROOT));
            }
        }
        if (tokens.isEmpty()) {
            return false;
        }

        // 禁止清单永远优先于允许清单；白名单留空代表不额外限制
        if (denyCommands.stream().anyMatch(pattern -> ScopePatternMatcher.commandMatches(pattern, tokens))) {
            return false;
        }
        return allowCommands.isEmpty()
                || allowCommands.stream().anyMatch(pattern -> ScopePatternMatcher.commandMatches(pattern, tokens));
    }

    /**
     * 生成注入子 Agent 系统提示词的权限边界说明
     */
    public String describe() {
        // 先拼可读/禁读路径，让子代理一开始就知道自己能看哪些目录
        StringBuilder out = new StringBuilder();
        out.append(allowFiles.isEmpty() ? "- 可读文件：整个工作区" : "- 可读文件：\n" + bullets(allowFiles));
        if (!denyFiles.isEmpty()) {
            out.append("\n- 禁止访问：\n").append(bullets(denyFiles));
        }

        // 再补充工具与命令的允许/禁止清单
        if (!allowTools.isEmpty()) {
            out.append("\n- 可用工具：").append(String.join(" / ", allowTools));
        }
        if (!denyTools.isEmpty()) {
            out.append("\n- 禁用工具：").append(String.join(" / ", denyTools));
        }
        if (!allowCommands.isEmpty()) {
            out.append("\n- 可用命令（按参数前缀匹配）：").append(String.join(" / ", allowCommands));
        }
        if (!denyCommands.isEmpty()) {
            out.append("\n- 禁用命令：").append(String.join(" / ", denyCommands));
        }

        // 最后把写入边界说死（只读 / 限定负责范围 / 全范围可写）
        out.append(writable
                ? (writableFiles.isEmpty() ? "\n- 改动权限：可以在允许范围内修改文件" : "\n- 可写负责范围（其余文件只读）：\n" + bullets(writableFiles))
                : "\n- 改动权限：只读，不提交任何文件改动");
        return out.toString();
    }

    /**
     * 拼装路径不可读时的提示文案
     */
    public String denialHint(String path) {
        return rangeHint("路径 " + path, "文件白名单", "允许范围 ", allowFiles, "禁止范围 ", denyFiles);
    }

    /**
     * 拼装路径不可写时的可行动提示（不阻断只读参考）
     */
    public String writeDenialHint(String path) {
        if (!writable) {
            return "当前子代理为只读权限，禁止写入 " + path;
        }
        if (!writableFiles.isEmpty()) {
            return "路径 " + path + " 不在你负责的可写范围（" + String.join("、", writableFiles)
                    + "）内；你可以读取它作参考，但不得直接修改，如需调整请反馈给父代理协调。";
        }
        return denialHint(path);
    }

    /**
     * 拼装命令越界时的提示文案
     */
    public String commandHint(String command) {
        return rangeHint("命令 " + command, "命令白名单", "允许 ", allowCommands, "禁止 ", denyCommands);
    }

    static String normalizePath(String raw) {
        return ScopePatternMatcher.normalizePath(raw);
    }

    static boolean commandMatches(String pattern, List<String> tokens) {
        return ScopePatternMatcher.commandMatches(pattern, tokens);
    }

    static boolean matches(String rawGlob, String rawPath) {
        return ScopePatternMatcher.matches(rawGlob, rawPath);
    }

    /** 把多条规则格式化成缩进的无序列表，供系统提示词直接拼接 */
    private static String bullets(Collection<String> values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("  - ").append(value);
        }
        return out.toString();
    }

    /** 组装越界拒绝文案，把触发拦截的允许/禁止范围直接亮出来方便模型纠偏 */
    private static String rangeHint(String subject, String scopeLabel, String allowLabel, List<String> allow,
                                    String denyLabel, List<String> deny) {
        List<String> parts = new ArrayList<>(2);
        if (!allow.isEmpty()) {
            parts.add(allowLabel + allow);
        }
        if (!deny.isEmpty()) {
            parts.add(denyLabel + deny);
        }
        return subject + " 不在你的" + scopeLabel + "内（" + String.join("；", parts) + "）";
    }

    @Override
    public String toString() {
        return "AgentScope{allow=" + allowFiles + ", deny=" + denyFiles + ", writableFiles=" + writableFiles
                + ", tools=" + allowTools + ", commands=" + allowCommands + ", writable=" + writable + '}';
    }
}
