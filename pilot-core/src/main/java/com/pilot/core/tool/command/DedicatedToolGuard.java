package com.pilot.core.tool.command;

import java.util.Set;

/**
 * 专用工具优先软引导元数据：不再对 {@code cat}/{@code head}/{@code tail}/{@code sed}/{@code awk}/
 * {@code grep}/{@code rg}/{@code find}/{@code tree} 等常规 POSIX/跨平台查看与文本处理命令做硬拦截，
 * 而是由提示词软引导优先使用专用文件/搜索工具，安全边界交由 OS 沙箱、{@link CommandPolicy}、
 * {@link CommandRiskGuard} 与 {@link CommandSensitiveArgumentGuard} 严格守护。
 */
public final class DedicatedToolGuard {
    /** 不再在 run_command 工具说明的 inspection 列表里向模型推荐这些已被专用工具覆盖的命令。 */
    static final Set<String> COVERED_INSPECTION_COMMANDS = Set.of("cat", "head", "tail", "rg", "grep", "find", "tree");

    private DedicatedToolGuard() {
    }

    /**
     * 保留公开调用签名以兼容既有调用方；常规读/搜/文本处理命令不再硬拦截，统一放行（返回 {@code null}）。
     */
    public static String check(String rawCommand) {
        return null;
    }
}
