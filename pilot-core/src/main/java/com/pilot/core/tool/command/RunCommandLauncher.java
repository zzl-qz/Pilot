package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.command.RunCommandSegmentValidator.SegmentCheck;
import com.pilot.core.tool.command.RunCommandTool.CommandLaunch;
import com.pilot.core.tool.command.RunCommandTool.DirectArgvLaunch;
import com.pilot.core.tool.command.RunCommandTool.Prepared;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.workspace.PathValidator;

import lombok.extern.slf4j.Slf4j;

/**
 * 命令进程构造与 OS 沙箱装配工具：
 * 负责临时超长 PowerShell 脚本落盘、OS 沙箱包装、受限子进程环境装配及直接 argv 启动构造
 */
@Slf4j
final class RunCommandLauncher {

    private static final boolean WINDOWS = HostOs.isWindows();
    private static final Set<String> NODE_JS_TOOLS = Set.of("npm", "npx", "pnpm", "yarn", "bun", "corepack", "node");

    private RunCommandLauncher() {
    }

    /**
     * 按与 run_command 相同的安全策略与 OS 沙箱边界校验直接参数数组（无 shell 解释、杜绝命令注入）
     */
    static DirectArgvLaunch prepareDirectArgv(PathValidator paths, Path workingDir, List<String> argv,
        BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
        if (paths == null) {
            return DirectArgvLaunch.error("缺少工作区路径校验器");
        }

        // 1. 先查参数数组安全红线（禁 shell/sudo/NUL 字符）和工作目录边界
        String argvError = RunCommandArgChecks.validateDirectArgv(argv);
        if (argvError != null) {
            return DirectArgvLaunch.error(argvError);
        }
        Path resolvedWorkdir = RunCommandArgChecks.resolveDirectWorkdir(paths, workingDir);
        if (resolvedWorkdir == null) {
            return DirectArgvLaunch.error("工作目录越界或不存在: " + workingDir);
        }

        // 2. 走完整的单段命令安全策略校验，高危或需要出沙箱的命令直接拒绝
        SegmentCheck check = RunCommandSegmentValidator.checkSegment(paths,
            new CommandChain.Segment(List.copyOf(argv), true), resolvedWorkdir, true);
        String policyError = RunCommandArgChecks.directArgvPolicyError(check);
        if (policyError != null) {
            return DirectArgvLaunch.error(policyError);
        }

        // 3. 补齐 mvnw/gradlew 包装器并套上 OS 沙箱生成 ProcessBuilder
        List<String> actual =
            RunCommandScriptBuilder.withWrapper(paths.root(), check.getTokens(), System.getenv("PATH"), resolvedWorkdir);
        SandboxMode mode = RunCommandPlanner.resolveConfiguredSandboxMode(sandboxEnabled, sandboxMode);
        CommandLaunch launch =
            launch(paths, mode, true, actual, resolvedWorkdir, check.getEnv(), false, false, actual, null);
        if (launch.builder() == null) {
            return DirectArgvLaunch.error(launch.label() == null ? "构造受限进程失败" : launch.label());
        }
        return new DirectArgvLaunch(launch.builder(), String.join(" ", check.getTokens()), null);
    }

    /**
     * 为受管本地服务构造带 OS 沙箱与受限环境变量的 ProcessBuilder
     */
    static CommandLaunch launchForService(PathValidator paths, SandboxMode configuredMode, Prepared prepared,
        List<String> overrideCommand, Map<String, String> extraEnv) {
        Map<String, String> merged = new LinkedHashMap<>(prepared.env());
        if (extraEnv != null && !extraEnv.isEmpty()) {
            merged.putAll(extraEnv);
        }
        List<String> effective =
            overrideCommand == null || overrideCommand.isEmpty() ? prepared.command() : overrideCommand;
        return launch(paths, configuredMode, true, effective, prepared.workdir(), merged, false,
            prepared.discardStderr(), prepared.toolHintTokens(), prepared.pendingPowerShellScript());
    }

    /**
     * 装配子进程启动器：先过滤凭据并补齐工具链，仅在用户本次明确批准出沙箱时才跳过 OsSandbox 包装
     */
    static CommandLaunch launch(PathValidator paths, SandboxMode configuredMode, boolean managedServiceMode,
        List<String> command, Path workdir, Map<String, String> extra, boolean unsandboxed, boolean discardStderr,
        List<String> toolHintTokens, String pendingPowerShellScript) {
        // 1. Windows 超长 PowerShell 脚本延迟到这里才真正落盘，再把占位符替换成真实 .ps1 路径
        Path tempScriptFile;
        List<String> effectiveCommand;
        try {
            tempScriptFile = maybeMaterializeTempPowerShellScript(paths.root(), pendingPowerShellScript);
            effectiveCommand = tempScriptFile == null ? command : replaceTempScriptPlaceholder(command, tempScriptFile);
        } catch (IOException e) {
            return new CommandLaunch(null, "无法写入临时 PowerShell 脚本：" + e.getMessage(), null, null);
        }

        // 2. 包装 OS 沙箱命令；包装失败要顺手删掉刚落盘的临时脚本，不留垃圾文件
        OsSandbox.Launch sandbox = wrapCommandForLaunch(paths, configuredMode, effectiveCommand, workdir, unsandboxed);
        if (sandbox.command().isEmpty()) {
            deleteTempFileQuietly(tempScriptFile);
            return new CommandLaunch(null, sandbox.label(), null, null);
        }

        // 3. 组装 ProcessBuilder：按 2>/dev/null 决定丢弃还是合并 stderr，再注入清洗后的环境与独立临时目录
        ProcessBuilder builder = new ProcessBuilder(sandbox.command()).directory(workdir.toFile());
        if (discardStderr) {
            builder.redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD);
        } else {
            builder.redirectErrorStream(true);
        }

        applyLaunchEnvironment(paths.root(), managedServiceMode, builder.environment(), effectiveCommand,
            sandbox.command(), toolHintTokens, workdir, sandbox.enforced(), extra);
        applyIsolatedTempDir(builder.environment(), sandbox.tempDir());
        return new CommandLaunch(builder, sandbox.label(), sandbox.profileFile(), tempScriptFile);
    }

    private static Path maybeMaterializeTempPowerShellScript(Path workspaceRoot, String scriptText) throws IOException {
        return scriptText == null ? null : materializeTempPowerShellScript(workspaceRoot, scriptText);
    }

    // 沙箱分配了专属可写临时目录时，同时覆盖 TMPDIR/TEMP/TMP，兼容 Unix 与 Windows 各类工具
    private static void applyIsolatedTempDir(Map<String, String> environment, Path tempDir) {
        if (tempDir == null) return;
        String isolatedTemp = tempDir.toString();
        environment.put("TMPDIR", isolatedTemp);
        environment.put("TEMP", isolatedTemp);
        environment.put("TMP", isolatedTemp);
    }

    // 静默清理临时脚本文件，删除失败只记 debug 日志不影响主流程
    static void deleteTempFileQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("清理临时 PowerShell 脚本失败：{}", e.getMessage());
        }
    }

    // 根据是否批准单次出沙箱，决定直接放行还是先准备 Windows 工作区 ACL 再套上 OS 沙箱
    private static OsSandbox.Launch wrapCommandForLaunch(PathValidator paths, SandboxMode configuredMode,
        List<String> effectiveCommand, Path workdir, boolean unsandboxed) {
        if (unsandboxed) {
            return new OsSandbox.Launch(effectiveCommand, "隔离：已按用户本次批准临时脱离 OS 沙箱在宿主机执行（仅本条命令生效）", false);
        }
        String prepareError = OsSandbox.prepareWindowsWorkspace(paths.root(), paths.roots(), configuredMode);
        if (prepareError != null) {
            return new OsSandbox.Launch(List.of(), prepareError, false);
        }
        return OsSandbox.wrap(effectiveCommand, paths.root(), paths.roots(), configuredMode, workdir);
    }

    // 按顺序准备子进程环境变量：先做基础清洗和工具链补齐，再应用构建工具护栏，最后叠加安全的命令前缀变量
    private static void applyLaunchEnvironment(Path workspace, boolean managedServiceMode, Map<String, String> env,
        List<String> effectiveCommand, List<String> actualCommand, List<String> toolHintTokens, Path workdir,
        boolean sandboxEnforced, Map<String, String> extra) {
        // 1. 过滤宿主凭据、补齐 PATH/JDK/venv，并在沙箱跑 Node 工具时屏蔽宿主 ~/.npmrc
        CommandRuntimeEnvironment.prepareEnvironment(env, workspace, workdir, managedServiceMode);
        List<String> hintTokens = toolHintTokens == null || toolHintTokens.isEmpty() ? actualCommand : toolHintTokens;
        if (sandboxEnforced && (referencesNodeJsTool(effectiveCommand) || referencesNodeJsTool(hintTokens))) {
            CommandRuntimeEnvironment.applySandboxedNpmUserConfigGuard(env, WINDOWS);
        }
        BuildToolEnvironment.applyTo(env, hintTokens, workdir);
        BuildToolEnvironment.applyMavenIncrementalGuard(env, hintTokens, workdir);

        // 2. 叠加命令段自带的 NAME=value 前缀（跳过被禁止覆盖的高危变量，显式 JAVA_HOME 走同步 PATH 的专用入口）
        if (extra == null) {
            return;
        }
        for (Map.Entry<String, String> entry : extra.entrySet()) {
            String key = entry.getKey();
            if (key == null || entry.getValue() == null || CommandPolicy.isBlockedPrefixEnv(key)) {
                continue;
            }
            if ("JAVA_HOME".equalsIgnoreCase(key)) {
                BuildToolEnvironment.applyExplicitJavaHome(env, entry.getValue());
            } else {
                env.put(key, entry.getValue());
            }
        }
    }

    // 把超长 PowerShell 脚本落到工作区外的专属沙箱临时目录，避免污染项目 git 状态
    private static Path materializeTempPowerShellScript(Path workspaceRoot, String scriptText) throws IOException {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String dirName = "sandbox-" + Integer.toUnsignedString(root.toString().hashCode());
        Path base = PilotTemp.root().toAbsolutePath().normalize();
        Path targetDir = !base.startsWith(root) ? PilotTemp.directory(dirName)
            : Path.of(System.getProperty("java.io.tmpdir", "/tmp")).toAbsolutePath().normalize().resolve(dirName);
        Files.createDirectories(targetDir);
        Path scriptFile = targetDir.resolve("pilot-cmd-" + UUID.randomUUID() + ".ps1");
        Files.writeString(scriptFile, scriptText, StandardCharsets.UTF_8);
        return scriptFile;
    }

    // 将命令行里的临时脚本占位符替换为刚落盘的真实文件路径
    private static List<String> replaceTempScriptPlaceholder(List<String> command, Path scriptFile) {
        List<String> replaced = new ArrayList<>(command.size());
        for (String arg : command) {
            replaced.add(RunCommandScriptBuilder.WINDOWS_TEMP_SCRIPT_PLACEHOLDER.equals(arg)
                ? scriptFile.toString() : arg);
        }
        return List.copyOf(replaced);
    }

    // 判断命令行中是否会调用 npm/pnpm/yarn/node 等 Node.js 工具，用于触发沙箱 npmrc 护栏
    private static boolean referencesNodeJsTool(List<String> command) {
        if (command == null || command.isEmpty()) return false;
        for (String token : command) {
            if (tokenReferencesNodeJsTool(token)) return true;
        }
        return false;
    }

    private static boolean tokenReferencesNodeJsTool(String token) {
        if (token == null || token.isBlank()) return false;
        if (NODE_JS_TOOLS.contains(CommandPolicy.leaf(token))) return true;
        for (String part : token.split("[^A-Za-z0-9._-]+")) {
            if (NODE_JS_TOOLS.contains(CommandPolicy.leaf(part))) return true;
        }
        return false;
    }
}
