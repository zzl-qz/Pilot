package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

/** 单条命令临时脱离 OS 沙箱审批：自动识别三平台全局安装、显式申请、单次生效、拒绝与硬红线不绕过。 */
class UnsandboxedEscalationTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path workspace;

    @TempDir
    Path outside;

    private RunCommandTool tool;

    @BeforeEach
    void setUp() {
        tool = new RunCommandTool(new PathValidator(workspace));
    }

    private ToolRegistry registryWith(RunCommandTool runTool) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(runTool);
        return registry;
    }

    @Test
    void detectsGlobalAndSystemPackageManagersAcrossPlatforms() {
        List<String> escalations = List.of("npm install -g typescript", "pnpm add -g pnpm", "yarn global add vite",
            "bun add -g cowsay", "brew install jq", "brew upgrade ripgrep", "port install curl",
            "winget install Git.Git", "choco install jq", "scoop install fd", "apt install jq", "apt-get install git",
            "dnf install ripgrep", "pacman -S jq", "pipx install ruff", "pip install --user black",
            "uv tool install ruff", "cargo install ripgrep", "go install golang.org/x/tools/gopls@latest",
            "composer global require laravel/installer", "dotnet tool install -g dotnet-ef");
        for (String command : escalations) {
            Map<String, Object> args = Map.of("command", command);
            assertTrue(tool.confirm(args), "应触发确认：" + command);
            assertFalse(tool.readOnly(args), "不应视为只读：" + command);
            String desc = tool.approvalDescription(args);
            assertNotNull(desc, command);
            assertTrue(desc.contains("临时脱离 OS 沙箱"), command + " -> " + desc);
            Map<String, Object> binding = tool.approvalBinding(args);
            assertEquals(Boolean.TRUE, binding.get("highRisk"), command);
            assertEquals(Boolean.TRUE, binding.get("unsandboxed"), command);
            assertEquals("unsandboxed_once", binding.get("sandboxMode"), command);
        }

        // 只读查询不应被误判成需要出沙箱的写操作
        for (String inspect : List.of("brew --version", "winget --version", "pacman -Ss jq")) {
            assertFalse(tool.confirm(Map.of("command", inspect)), "只读查询不应触发出沙箱确认：" + inspect);
        }
    }

    @Test
    void explicitUnsandboxedRequiresApprovalEvenInAutoModeAndOnlyAppliesOnce() {
        Assumptions.assumeFalse(WINDOWS);
        ApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        ToolExecutor executor =
            new ToolExecutor(registryWith(tool), new PolicyPermissionGate(PermissionMode.AUTO), broker);
        List<SessionEvent> events = new ArrayList<>();
        AtomicReference<ApprovalRequired> captured = new AtomicReference<>();

        Map<String, Object> escalatedArgs =
            Map.of("command", "echo host-ok", "unsandboxed", true, "escalation_reason", "安装本机缺失的工具");
        CompletableFuture<ToolExecutor.Outcome> future = CompletableFuture.supplyAsync(
            () -> executor.execute(new ToolCall("call-escalate-1", "run_command", escalatedArgs), event -> {
                events.add(event);
                if (event instanceof ApprovalRequired required) {
                    captured.set(required);
                    broker.resolve(required.callId(), true);
                }
            }));

        ToolExecutor.Outcome approvedOutcome = future.join();
        assertNotNull(captured.get(), "即使在 AUTO 模式下，出沙箱申请也必须弹窗确认");
        assertTrue(captured.get().argsSummary().contains("临时脱离 OS 沙箱"), captured.get().argsSummary());
        assertTrue(captured.get().argsSummary().contains("安装本机缺失的工具"), captured.get().argsSummary());
        assertEquals(Boolean.TRUE, captured.get().args().get("unsandboxed"));
        assertEquals("unsandboxed_once", captured.get().args().get("sandboxMode"));
        assertTrue(approvedOutcome.result().contains("已按用户本次批准临时脱离 OS 沙箱在宿主机执行"), approvedOutcome.result());
        assertTrue(approvedOutcome.result().contains("host-ok"), approvedOutcome.result());

        // 紧接着的下一条普通命令必须自动恢复沙箱，且不再带有出沙箱标记
        ToolExecutor.Outcome nextOutcome = executor.execute(
            new ToolCall("call-normal-2", "run_command", Map.of("command", "echo back-in-sandbox")), events::add);
        assertFalse(nextOutcome.result().contains("临时脱离 OS 沙箱"), nextOutcome.result());
        assertTrue(nextOutcome.result().contains("back-in-sandbox"), nextOutcome.result());
    }

    @Test
    void deniedEscalationAndReadOnlyModeNeverRunCommand() {
        ApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        ToolExecutor autoExecutor =
            new ToolExecutor(registryWith(tool), new PolicyPermissionGate(PermissionMode.AUTO), broker);
        Map<String, Object> args = Map.of("command", "npm install -g typescript");

        ToolExecutor.Outcome denied = CompletableFuture
            .supplyAsync(() -> autoExecutor.execute(new ToolCall("call-deny", "run_command", args), event -> {
                if (event instanceof ApprovalRequired required) {
                    broker.resolve(required.callId(), false, "不要装全局包");
                }
            })).join();
        assertTrue(denied.result().contains("拒绝") && denied.result().contains("不要装全局包"), denied.result());

        // READ_ONLY 模式下直接拒绝，不弹窗
        ToolExecutor readOnlyExecutor = new ToolExecutor(registryWith(tool),
            new PolicyPermissionGate(PermissionMode.READ_ONLY), new InMemoryApprovalBroker(Duration.ofSeconds(10)));
        List<SessionEvent> roEvents = new ArrayList<>();
        ToolExecutor.Outcome roOutcome =
            readOnlyExecutor.execute(new ToolCall("call-ro", "run_command", args), roEvents::add);
        assertTrue(roOutcome.result().contains("READ_ONLY"), roOutcome.result());
        assertTrue(roEvents.stream().noneMatch(ApprovalRequired.class::isInstance));
    }

    @Test
    void directUnapprovedCallFailsClosedAndHardRedLinesCannotBeBypassed() {
        // 绕过 ToolExecutor 直接带 unsandboxed=true 调用时必须 fail-closed 拒绝
        String unapproved = tool.execute(Map.of("command", "echo secret", "unsandboxed", true));
        assertTrue(unapproved.startsWith("ERROR:") && unapproved.contains("必须经过用户逐次明确审批"), unapproved);

        // 即使传了 unsandboxed=true，提权、越界删盘、读敏感路径、自杀保护与只读子代理仍然硬拦截
        List<String> blocked =
            List.of("sudo brew install jq", "rm -rf /", "python3 -c \"import shutil; shutil.rmtree('/')\"",
                "cat /etc/passwd", "kill -9 " + ProcessHandle.current().pid());
        for (String command : blocked) {
            Map<String, Object> args = Map.of("command", command, "unsandboxed", true);
            assertFalse(tool.confirm(args), "硬红线命令不应进入审批：" + command);
            String result = tool.execute(args);
            assertTrue(result.startsWith("ERROR:"), command + " -> " + result);
        }

        RunCommandTool readOnlyScopeTool =
            new RunCommandTool(new PathValidator(workspace, AgentScope.readOnly(List.of("."), List.of())));
        String scoped = readOnlyScopeTool.execute(Map.of("command", "echo hi", "unsandboxed", true));
        assertTrue(scoped.startsWith("ERROR:") && scoped.contains("只读任务不允许脱离 OS 沙箱"), scoped);
    }

    @Test
    void approvedUnsandboxedCanReachOutsideWorkspaceWhenSandboxedCannot() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/sandbox-exec"))
            || CommandRuntimeEnvironment.resolveOnPath("bwrap", System.getenv("PATH"), false) != null);
        Assumptions
            .assumeTrue(CommandRuntimeEnvironment.resolveOnPath("python3", System.getenv("PATH"), false) != null);
        Path marker = outside.resolve("approved-write.txt");
        String cmd = "python3 -c \"from pathlib import Path; Path('" + marker.toString().replace("\\", "\\\\")
            + "').write_text('ok')\"";

        ApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(10));
        ToolExecutor executor =
            new ToolExecutor(registryWith(tool), new PolicyPermissionGate(PermissionMode.AUTO), broker);

        // 审批通过的出沙箱命令可以成功写入工作区外的目标路径
        ToolExecutor.Outcome out = CompletableFuture.supplyAsync(() -> executor.execute(new ToolCall("call-host-write",
            "run_command", Map.of("command", cmd, "unsandboxed", true, "escalation_reason", "测试单次出沙箱写入")), event -> {
                if (event instanceof ApprovalRequired required) {
                    broker.resolve(required.callId(), true);
                }
            })).join();
        assertTrue(out.result().contains("退出码: 0"), out.result());
        assertEquals("ok", Files.readString(marker));
    }

    @Test
    void sandboxEscalationHintAppearsOnlyForHostInstallPermissionFailures() {
        String brewDenied = "Error: Permission denied @ apply2files - /opt/homebrew/Cellar/jq/1.7";
        assertTrue(CommandToolSupport.sandboxEscalationHint(brewDenied, 1).contains("unsandboxed=true"));

        String npmDenied = "npm ERR! code EACCES\nnpm ERR! syscall mkdir\nnpm ERR! path /usr/local/lib/node_modules";
        assertTrue(CommandToolSupport.sandboxEscalationHint(npmDenied, 1).contains("unsandboxed=true"));

        // 退出码为 0 或无关编译错误不误报
        assertEquals("", CommandToolSupport.sandboxEscalationHint(brewDenied, 0));
        assertEquals("", CommandToolSupport.sandboxEscalationHint("Compilation failure: missing semicolon", 1));
    }
}
