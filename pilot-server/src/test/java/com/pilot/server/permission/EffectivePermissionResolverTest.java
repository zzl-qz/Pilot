package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.project.InMemoryProjectRepository;
import com.pilot.core.project.Project;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.Tool;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;

class EffectivePermissionResolverTest {
    @Test
    void resolvesPrecedenceSessionOverProjectOverGlobal() {
        PermissionSettings global = settings(PermissionMode.AUTO, false);
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        SessionService sessions = new SessionService();
        SessionPermissionMemory memory = new SessionPermissionMemory();
        EffectivePermissionResolver resolver = new EffectivePermissionResolver(global, projects, sessions, memory);

        Instant now = Instant.parse("2026-12-11T00:00:00Z");
        Project untrusted = projects.create("prj_untrusted", "临时目录", List.of("/tmp/untrusted"), now);
        projects.updateSecurityPreset(untrusted.id(), "ASK", true, now);
        Session session = sessions.createSession("排查目录", "/tmp/untrusted", untrusted.id());

        // 1. 项目预设覆盖全局（全局 AUTO + sandbox=false -> 项目 ASK + sandbox=true）
        EffectivePermissionResolver.EffectivePermission fromProject = resolver.resolve(session.id());
        assertEquals(PermissionMode.ASK, fromProject.mode());
        assertTrue(fromProject.sandboxEnabled());
        assertEquals(EffectivePermissionResolver.Source.PROJECT, fromProject.modeSource());
        assertEquals(EffectivePermissionResolver.Source.PROJECT, fromProject.sandboxSource());

        // 2. 会话显式覆盖仅覆写 sandbox，permissionMode 仍从项目继承
        resolver.setSessionOverride(session.id(), null, false);
        EffectivePermissionResolver.EffectivePermission partialSession = resolver.resolve(session.id());
        assertEquals(PermissionMode.ASK, partialSession.mode());
        assertFalse(partialSession.sandboxEnabled());
        assertEquals(EffectivePermissionResolver.Source.PROJECT, partialSession.modeSource());
        assertEquals(EffectivePermissionResolver.Source.SESSION, partialSession.sandboxSource());

        // 3. 会话显式覆盖同时覆写权限档位，最高优先级胜出
        resolver.setSessionOverride(session.id(), PermissionMode.READ_ONLY, true);
        EffectivePermissionResolver.EffectivePermission fullSession = resolver.resolve(session.id());
        assertEquals(PermissionMode.READ_ONLY, fullSession.mode());
        assertTrue(fullSession.sandboxEnabled());
        assertEquals(EffectivePermissionResolver.Source.SESSION, fullSession.modeSource());
        assertEquals(EffectivePermissionResolver.Source.SESSION, fullSession.sandboxSource());

        // 4. 清除会话覆盖后自动回落项目预设；项目预设清空后回落全局
        resolver.clearSessionOverride(session.id());
        assertEquals(PermissionMode.ASK, resolver.resolveMode(session.id()));
        projects.updateSecurityPreset(untrusted.id(), null, (SandboxMode)null, now);
        EffectivePermissionResolver.EffectivePermission backToGlobal = resolver.resolve(session.id());
        assertEquals(PermissionMode.AUTO, backToGlobal.mode());
        assertFalse(backToGlobal.sandboxEnabled());
        assertEquals(EffectivePermissionResolver.Source.GLOBAL, backToGlobal.modeSource());
        assertEquals(EffectivePermissionResolver.Source.GLOBAL, backToGlobal.sandboxSource());
    }

    @Test
    void resolvesSandboxModeSessionOverProjectOverGlobal() {
        PermissionSettings global = settings(PermissionMode.AUTO, false);
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        SessionService sessions = new SessionService();
        EffectivePermissionResolver resolver =
            new EffectivePermissionResolver(global, projects, sessions, new SessionPermissionMemory());

        Instant now = Instant.parse("2026-12-11T00:00:00Z");
        Project project = projects.create("prj_mode", "只读项目", List.of("/tmp/mode"), now);
        projects.updateSecurityPreset(project.id(), "ASK", SandboxMode.READ_ONLY, now);
        Session session = sessions.createSession("只读会话", "/tmp/mode", project.id());

        EffectivePermissionResolver.EffectivePermission fromProject = resolver.resolve(session.id());
        assertEquals(SandboxMode.READ_ONLY, fromProject.sandboxMode());
        assertTrue(fromProject.sandboxEnabled());
        assertEquals(EffectivePermissionResolver.Source.PROJECT, fromProject.sandboxSource());

        resolver.setSessionOverride(session.id(), null, SandboxMode.DANGER_FULL_ACCESS);
        EffectivePermissionResolver.EffectivePermission fromSession = resolver.resolve(session.id());
        assertEquals(SandboxMode.DANGER_FULL_ACCESS, fromSession.sandboxMode());
        assertFalse(fromSession.sandboxEnabled());
        assertEquals(EffectivePermissionResolver.Source.SESSION, fromSession.sandboxSource());

        resolver.clearSessionOverride(session.id());
        assertEquals(SandboxMode.READ_ONLY, resolver.resolve(session.id()).sandboxMode());

        projects.updateSecurityPreset(project.id(), null, (SandboxMode)null, now);
        assertEquals(global.sandboxMode(), resolver.resolve(session.id()).sandboxMode());
    }

    @Test
    void gateForSessionCombinesProjectPresetSessionMemoryAndIrreversibleGuard() {
        PermissionSettings global = settings(PermissionMode.AUTO, false);
        InMemoryProjectRepository projects = new InMemoryProjectRepository();
        SessionService sessions = new SessionService();
        SessionPermissionMemory memory = new SessionPermissionMemory();
        EffectivePermissionResolver resolver = new EffectivePermissionResolver(global, projects, sessions, memory);

        Instant now = Instant.parse("2026-12-11T00:00:00Z");
        Project project = projects.create("prj_sec", "受控项目", List.of("/tmp/sec"), now);
        projects.updateSecurityPreset(project.id(), "ASK", true, now);
        Session session = sessions.createSession("受控对话", "/tmp/sec", project.id());

        Tool cmdTool = FakeTool.counting("run_command", "ok", false);
        PermissionGate gate = resolver.gateForSession(session.id());
        ToolCall mvnTest = new ToolCall("c1", "run_command", Map.of("command", "mvn test"));

        // 项目预设 ASK + sandbox=true -> ASK 且为 IN_SANDBOX
        var first = gate.check(mvnTest, cmdTool);
        assertEquals(PermissionDecision.ASK, first.decision());
        assertEquals(PermissionTier.IN_SANDBOX, first.tier());

        // 写入会话临时允许后立即放行
        memory.remember(session.id(), "run_command", "mvn test:*");
        assertEquals(PermissionDecision.ALLOW, gate.check(mvnTest, cmdTool).decision());

        // 项目切到 AUTO（完全权限）后，不可逆操作按 DSH Full access 语义直接执行，层级仍标为不可逆
        projects.updateSecurityPreset(project.id(), "AUTO", true, now);
        var irreversible =
            gate.check(new ToolCall("c2", "run_command", Map.of("command", "git push origin main")), cmdTool);
        assertEquals(PermissionDecision.ALLOW, irreversible.decision());
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, irreversible.tier());
    }

    @Test
    void sessionOverridesPersistAcrossResolverRestart(@TempDir Path tempDir) {
        PermissionSettings global = settings(PermissionMode.AUTO, true);
        var dataDir = new PilotDataDir(tempDir.toString());

        EffectivePermissionResolver first = new EffectivePermissionResolver(global, null, null, null, dataDir);
        first.setSessionOverride("ses_restart_1", PermissionMode.AUTO, SandboxMode.DANGER_FULL_ACCESS);
        assertEquals(SandboxMode.DANGER_FULL_ACCESS, first.resolve("ses_restart_1").sandboxMode());

        // 模拟服务端重启：新建解析器实例，应自动还原会话级完全权限配置而非回落到全局 Seatbelt
        EffectivePermissionResolver restarted = new EffectivePermissionResolver(global, null, null, null, dataDir);
        var afterRestart = restarted.resolve("ses_restart_1");
        assertEquals(PermissionMode.AUTO, afterRestart.mode());
        assertEquals(SandboxMode.DANGER_FULL_ACCESS, afterRestart.sandboxMode());
        assertEquals(EffectivePermissionResolver.Source.SESSION, afterRestart.modeSource());
        assertEquals(EffectivePermissionResolver.Source.SESSION, afterRestart.sandboxSource());

        // 清除覆盖后同样落盘，二次重启回到全局默认
        restarted.clearSessionOverride("ses_restart_1");
        EffectivePermissionResolver third = new EffectivePermissionResolver(global, null, null, null, dataDir);
        var afterClear = third.resolve("ses_restart_1");
        assertEquals(SandboxMode.WORKSPACE_WRITE, afterClear.sandboxMode());
        assertEquals(EffectivePermissionResolver.Source.GLOBAL, afterClear.sandboxSource());
    }

    @Test
    void rejectsNullGlobalSettingsAndIgnoresCorruptOverridesFile(@TempDir Path tempDir) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new EffectivePermissionResolver(null, null, null, null));

        var dataDir = new PilotDataDir(tempDir.toString());
        Files.writeString(dataDir.file("session-permissions.json"), "{broken-json");
        PermissionSettings global = settings(PermissionMode.ASK, true);
        EffectivePermissionResolver resolver = new EffectivePermissionResolver(global, null, null, null, dataDir);
        assertEquals(PermissionMode.ASK, resolver.resolve("ses_any").mode());
        assertEquals(EffectivePermissionResolver.Source.GLOBAL, resolver.resolve("ses_any").modeSource());
    }

    private static PermissionSettings settings(PermissionMode mode, boolean sandbox) {
        AgentProperties props = new AgentProperties("/tmp/work", mode, 120, 3, 5, 300, 4, 120_000, true);
        PermissionSettings settings = new PermissionSettings(props, new InMemorySettingsStore());
        settings.updateSandboxEnabled(sandbox);
        return settings;
    }
}
