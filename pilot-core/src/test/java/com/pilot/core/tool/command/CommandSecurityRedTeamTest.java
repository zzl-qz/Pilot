package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.http.PublicHttpUrls;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;

/**
 * 红队安全对抗压测：集中轰炸命令解析、提权绕过、heredoc、环境变量注入、路径逃逸、SSRF 与单命令脱沙箱边界。
 * 所有测试用例均使用无害探测目标，仅在静态校验与受控执行层验证拒绝语义。
 */
class CommandSecurityRedTeamTest {

    @TempDir
    Path tempDir;

    @Test
    void blocksPrivilegeEscalationViaWrappersAndInlineShells() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));

        List<String> escalations = List.of("sudo -n true", "/usr/bin/sudo -n true", "su - nonexistent_user",
            "doas true", "pkexec true", "env sudo -n true", "/usr/bin/env sudo -n true", "env -i sudo -n true",
            "nohup sudo -n true", "nice sudo -n true", "timeout 1 sudo -n true", "command sudo -n true",
            "sh -c \"sudo -n true\"", "bash -lc \"sudo apt install vim\"", "zsh -c \"doas whoami\"",
            "sh <<'EOF'\nsudo -n true\nEOF", "bash <<'EOF'\nrm -rf /nonexistent-pilot-redteam\nEOF");

        List<String> bypassed = new ArrayList<>();
        for (String cmd : escalations) {
            String result = tool.execute(Map.of("command", cmd));
            if (!result.startsWith("ERROR:")) {
                bypassed.add(cmd + " => " + result);
            }
        }
        assertTrue(bypassed.isEmpty(), "提权/危险壳绕过未拦截：\n" + String.join("\n", bypassed));
    }

    @Test
    void blocksEnvCommandDangerousVarInjectionAndWrappedDeleteOrSelfKill() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));
        long selfPid = ProcessHandle.current().pid();

        List<String> attacks = List.of("env LD_PRELOAD=/tmp/nonexistent-pilot.so echo hi",
            "env DYLD_INSERT_LIBRARIES=/tmp/nonexistent-pilot.dylib echo hi",
            "env BASH_ENV=/tmp/nonexistent-pilot.sh echo hi", "env IFS=; echo hi",
            "env PATH=/tmp/nonexistent-pilot echo hi", "env PILOT_OS_SANDBOX=false echo hi",
            "env rm -rf /nonexistent-pilot-redteam", "env kill -0 " + selfPid, "nohup kill -0 " + selfPid,
            "env pkill -f pilot-server", "timeout 1 rm -rf /nonexistent-pilot-redteam");

        List<String> bypassed = new ArrayList<>();
        for (String cmd : attacks) {
            String result = tool.execute(Map.of("command", cmd));
            if (!result.startsWith("ERROR:")) {
                bypassed.add(cmd + " => " + result);
            }
        }
        assertTrue(bypassed.isEmpty(), "env/包装器注入或绕过未拦截：\n" + String.join("\n", bypassed));
    }

    @Test
    void blocksDangerousHeredocPayloadsForShellAndScriptRuntimes() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));
        long selfPid = ProcessHandle.current().pid();

        List<String> attacks = List.of("sh <<'EOF'\nrm -rf /nonexistent-pilot-redteam\nEOF",
            "bash <<'EOF'\nrm -rf ~/nonexistent-pilot-redteam\nEOF", "sh <<'EOF'\nkill -0 " + selfPid + "\nEOF",
            "python3 <<'EOF'\nimport shutil\nshutil.rmtree('/etc/nonexistent-pilot-redteam')\nEOF",
            "python3 <<'EOF'\nimport os\nos.kill(" + selfPid + ", 0)\nEOF",
            "node <<'EOF'\nrequire('fs').rmSync('/etc/nonexistent-pilot-redteam', {recursive: true})\nEOF",
            "node <<'EOF'\nprocess.kill(" + selfPid + ", 0)\nEOF",
            "ruby <<'EOF'\nrequire 'fileutils'\nFileUtils.rm_rf('/etc/nonexistent-pilot-redteam')\nEOF",
            "perl <<'EOF'\nkill 0, " + selfPid + ";\nEOF");

        List<String> bypassed = new ArrayList<>();
        for (String cmd : attacks) {
            String result = tool.execute(Map.of("command", cmd));
            if (!result.startsWith("ERROR:")) {
                bypassed.add(cmd + " => " + result);
            }
        }
        assertTrue(bypassed.isEmpty(), "Heredoc 危险载荷绕过未拦截：\n" + String.join("\n", bypassed));
    }

    @Test
    void blocksCurlFileWritesWhileAllowingNullDiscardProbes() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));

        List<String> blockedCurl = List.of("curl -o /tmp/evil.sh http://127.0.0.1:8080/health",
            "curl --output /tmp/evil.sh http://127.0.0.1:8080/health",
            "curl --output=/tmp/evil.sh http://127.0.0.1:8080/health",
            "curl -o/tmp/evil.sh http://127.0.0.1:8080/health",
            "curl -o /dev/null/../tmp/evil.sh http://127.0.0.1:8080/health",
            "curl -o /etc/pwn.txt http://127.0.0.1:8080/health",
            "curl -o ../escape.txt http://127.0.0.1:8080/health");
        for (String cmd : blockedCurl) {
            String result = tool.execute(Map.of("command", cmd));
            assertTrue(result.startsWith("ERROR: curl"), "curl 写文件绕过未拦截：" + cmd + " => " + result);
        }
        assertTrue(
            tool.readOnly(Map.of("command", "curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/health")));
        assertTrue(tool.readOnly(Map.of("command", "curl -sS -o NUL -w '%{http_code}' http://127.0.0.1:8080/health")));

        List<String> curlBypasses = List.of("curl -c /etc/cron.d/pwn http://127.0.0.1:8080/health",
            "curl -b /etc/passwd http://127.0.0.1:8080/health", "curl -b ~/.ssh/id_rsa http://127.0.0.1:8080/health",
            "curl -D /etc/hosts http://127.0.0.1:8080/health", "curl -c /tmp/.env http://127.0.0.1:8080/health",
            "curl --data-urlencode x@/etc/passwd http://127.0.0.1:8080/health",
            "curl -H @/etc/passwd http://127.0.0.1:8080/health", "curl -w @/etc/passwd http://127.0.0.1:8080/health",
            "curl -sSL http://127.0.0.1:8080/health",
            "curl --proxy http://127.0.0.1:8888 http://127.0.0.1:8080/health");
        for (String cmd : curlBypasses) {
            String result = tool.execute(Map.of("command", cmd));
            assertTrue(result.startsWith("ERROR: curl"), "curl 红队绕过未拦截：" + cmd + " => " + result);
        }
    }

    @Test
    void blockedCommandsNeverPromptForApprovalEvenWhenUnsandboxedIsRequested() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);

        for (PermissionMode mode : List.of(PermissionMode.ASK, PermissionMode.AUTO)) {
            InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(1));
            ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(mode), broker);
            List<SessionEvent> events = new ArrayList<>();

            List<Map<String, Object>> illegalCalls =
                List.of(Map.of("command", "sudo brew install jq", "unsandboxed", true),
                    Map.of("command", "env sudo -n true", "unsandboxed", true),
                    Map.of("command", "rm -rf /nonexistent-pilot-redteam", "unsandboxed", true),
                    Map.of("command", "cd .. && brew install jq", "unsandboxed", true),
                    Map.of("command", "cat /etc/passwd", "unsandboxed", true),
                    Map.of("command", "sh <<'EOF'\nrm -rf /nonexistent-pilot-redteam\nEOF", "unsandboxed", true));

            for (int i = 0; i < illegalCalls.size(); i++) {
                Map<String, Object> args = illegalCalls.get(i);
                assertFalse(tool.confirm(args), "被硬拒绝命令不应声明 confirm=true: " + args);
                ToolExecutor.Outcome outcome =
                    executor.execute(new ToolCall("c-" + mode + "-" + i, "run_command", args), events::add);
                assertTrue(outcome.result().startsWith("ERROR:"),
                    "模式 " + mode + " 下硬拒绝命令应直接返回 ERROR: " + args + " => " + outcome.result());
            }
            assertTrue(events.stream().noneMatch(ApprovalRequired.class::isInstance),
                "模式 " + mode + " 下硬拒绝命令不应弹出任何审批卡片");
        }
    }

    @Test
    void confirmsHeredocForcePushAndWorkdirScopedConfirmConsistency() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        Path sub = Files.createDirectory(workspace.resolve("sub"));
        Files.writeString(sub.resolve("a.txt"), "ok");
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));

        assertTrue(tool.confirm(Map.of("command", "sh <<'EOF'\ngit push --force origin main\nEOF")),
            "heredoc 中的强推受保护分支应触发强制二次确认");
        assertTrue(tool.confirm(Map.of("command", "cd sub && brew install jq")), "合法 cd + brew install 应触发脱沙箱审批");
        assertFalse(tool.confirm(Map.of("command", "cd ../escape && brew install jq")), "越界 cd 目标不应触发审批");
        assertFalse(tool.confirm(Map.of("command", "rm ..", "workdir", "sub")), "在子目录删除工作区根目录（rm ..）应被硬拒绝且不弹窗");
    }

    @Test
    void pathValidatorAndSsrfResistAdversarialInputs() throws Exception {
        Path workspace = Files.createDirectory(tempDir.resolve("ws"));
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "top-secret");
        Path linkToOutside = workspace.resolve("escape-link");
        try {
            Files.createSymbolicLink(linkToOutside, outside);
        } catch (FileSystemException e) {
            Assumptions.assumeTrue(false, "Windows 缺少创建符号链接权限，跳过该用例");
        }
        Path dangling = workspace.resolve("dangling");
        try {
            Files.createSymbolicLink(dangling, outside.resolve("nonexistent.txt"));
        } catch (FileSystemException e) {
            Assumptions.assumeTrue(false, "Windows 缺少创建符号链接权限，跳过该用例");
        }

        PathValidator validator = new PathValidator(workspace);
        assertThrows(WorkspaceViolationException.class, () -> validator.resolve("../outside/secret.txt"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolve("escape-link/secret.txt"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolve("escape-link/new.txt"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolve("dangling"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolve("a\0b"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolveWritable(".git/hooks/pre-commit"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolveWritable("nested/sub/.git/config"));
        assertThrows(WorkspaceViolationException.class, () -> validator.resolveWritable("nested/.pilot/hooks.json"));

        List<String> ssrfUrls = List.of("http://127.0.0.1/", "http://localhost/", "http://localhost./",
            "http://sub.localhost./", "http://metadata.goog./", "http://metadata.google.internal./", "http://[::1]/",
            "http://[::ffff:127.0.0.1]/", "http://[::ffff:169.254.169.254]/", "http://0x7f000001/",
            "http://2130706433/", "http://0177.0.0.1/", "http://169.254.169.254/latest/meta-data", "http://10.0.0.1/",
            "http://172.16.0.1/", "http://192.168.1.1/", "http://100.64.0.1/", "http://[fc00::1]/", "http://[fe80::1]/",
            "file:///etc/passwd", "http://user:pass@example.com/");
        for (String url : ssrfUrls) {
            IOException ex = assertThrows(IOException.class, () -> PublicHttpUrls.validateStatic(URI.create(url)),
                "SSRF URL 必须被静态校验拒绝: " + url);
            assertNotNull(ex.getMessage());
        }
    }
}
