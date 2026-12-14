package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.command.RunCommandTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.InMemorySettingsStore;

/**
 * 会话级沙箱模式不是只存在数据库里：RunCommandTool 按同一份解析结果执行。
 */
class SessionSandboxExecutionTest {
    @TempDir
    Path workspace;

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void sessionSandboxModeControlsWhetherTheToolCanWrite() throws Exception {
        Assumptions.assumeTrue(OsSandbox.windowsRunnerPresent(), "未找到 Windows 沙箱运行器");
        AgentProperties props =
            new AgentProperties(workspace.toString(), PermissionMode.ASK, 120, 3, 5, 300, 4, 120_000, true);
        PermissionSettings global = new PermissionSettings(props, new InMemorySettingsStore());
        global.updateSandboxMode(SandboxMode.WORKSPACE_WRITE);
        SessionService sessions = new SessionService();
        EffectivePermissionResolver resolver = new EffectivePermissionResolver(global, new InMemoryProjectRepository(),
            sessions, new SessionPermissionMemory());
        Session session = sessions.createSession("沙箱执行", workspace.toString());
        resolver.setSessionOverride(session.id(), null, SandboxMode.READ_ONLY);

        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace))
            .withSandboxMode(() -> resolver.resolve(session.id()).sandboxMode());
        Path blocked = workspace.resolve("read-only.txt");
        String denied = tool.execute(Map.of("command", "cmd /c echo x>" + blocked));
        assertFalse(Files.exists(blocked), denied);

        resolver.setSessionOverride(session.id(), null, SandboxMode.DANGER_FULL_ACCESS);
        Path allowed = workspace.resolve("full-access.txt");
        String executed = tool.execute(Map.of("command", "cmd /c echo x>" + allowed));
        assertTrue(Files.exists(allowed), executed);
    }
}
