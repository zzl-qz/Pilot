package com.pilot.core.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.file.ApplyPatchTool;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;

class SensitiveFileGuardTest {
    @TempDir
    Path workspace;

    @Test
    void flagsSensitiveCredentialAndPrivateKeyFilesAndAllowsTemplates() {
        assertTrue(SensitiveFileGuard.isSensitivePath(".env"));
        assertTrue(SensitiveFileGuard.isSensitivePath("deploy/.env.production"));
        assertTrue(SensitiveFileGuard.isSensitivePath("certs/server.pem"));
        assertTrue(SensitiveFileGuard.isSensitivePath("keys/signing.key"));
        assertTrue(SensitiveFileGuard.isSensitivePath(".ssh/id_ed25519"));
        assertTrue(SensitiveFileGuard.isSensitivePath("config/gcp-credentials.json"));
        assertTrue(SensitiveFileGuard.isSensitivePath("secrets/db_secret.yaml"));

        assertFalse(SensitiveFileGuard.isSensitivePath(".env.example"));
        assertFalse(SensitiveFileGuard.isSensitivePath(".env.template"));
        assertFalse(SensitiveFileGuard.isSensitivePath("src/main/java/AuthService.java"));
        assertFalse(SensitiveFileGuard.isSensitivePath("README.md"));
        assertTrue(SensitiveFileGuard.isSensitivePath("deploy\\.ENV.PRODUCTION"));
        assertTrue(SensitiveFileGuard.isSensitivePath("C:\\repo\\.SSH\\ID_RSA"));
        assertTrue(SensitiveFileGuard.isSensitivePath(".ssh/.env.example"), "敏感目录下的 .env.example 仍必须判为敏感路径");
        assertTrue(SensitiveFileGuard.isSensitivePath("C:\\repo\\.SSH\\.env.example"));
        assertTrue(SensitiveFileGuard.isSensitivePath(".aws/.env.sample"));
        assertTrue(SensitiveFileGuard.isSensitiveDirectory(".ssh"));
        assertTrue(SensitiveFileGuard.isSensitiveDirectory("sub\\.AWS"));
    }

    @Test
    void loadsPilotCursorAndAiexcludeIgnoreRulesWithFailClosedBuiltinGuard() throws IOException {
        Files.writeString(workspace.resolve(".pilotignore"), """
            # 注释与空行

            private/
            *.dump
            config/*.local
            !config/public.local
            # 试图放行硬敏感文件必须失败（fail-closed）
            !.env
            !certs/server.pem
            !config/db_secret.yaml
            """);
        Files.writeString(workspace.resolve(".cursorignore"), "cursor-hidden/\n**/*.bak\n");
        Files.writeString(workspace.resolve(".aiexclude"), "ai-vault/**\n");

        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(workspace);
        assertTrue(guard.hasIgnoreRules());

        assertTrue(guard.isBlocked("private/token.txt"));
        assertTrue(guard.isBlocked("PRIVATE\\SUB\\DATA.TXT"), "Windows 路径分隔符与大小写变体也应命中目录排除规则");
        assertTrue(guard.isBlocked("backup.dump"));
        assertTrue(guard.isBlocked("config/internal.local"));
        assertFalse(guard.isBlocked("config/public.local"), "非硬敏感文件可由 ! 规则放行");
        assertTrue(guard.isBlocked("cursor-hidden/note.md"));
        assertTrue(guard.isBlocked("nested/dir/old.bak"));
        assertTrue(guard.isBlocked("ai-vault/sub/doc.txt"));
        assertFalse(guard.isBlocked("src/App.java"));

        SensitiveFileGuard.Decision envDecision = guard.checkFile(".env", workspace.resolve(".env"));
        assertTrue(envDecision.blocked(), "内置硬敏感文件绝不能被 .pilotignore 的 ! 规则放行");
        assertEquals(SensitiveFileGuard.BlockReason.SENSITIVE_BUILTIN, envDecision.reason());
        assertTrue(guard.isBlocked("certs/server.pem"));
        assertTrue(guard.isBlocked("config/db_secret.yaml"));

        SensitiveFileGuard.Decision ignoreDecision =
            guard.checkFile("private/a.txt", workspace.resolve("private/a.txt"));
        assertTrue(ignoreDecision.blocked());
        assertEquals(SensitiveFileGuard.BlockReason.WORKSPACE_IGNORE, ignoreDecision.reason());
        assertEquals(".pilotignore", ignoreDecision.source());
    }

    @Test
    void fileWriteAndPatchToolsRequireConfirmOnSensitiveFiles() {
        PathValidator validator = new PathValidator(workspace);
        EditFileTool edit = new EditFileTool(validator);
        CreateFileTool create = new CreateFileTool(validator);
        ApplyPatchTool patch = new ApplyPatchTool(validator, SnapshotSink.none(), ReadGuard.allowAll());

        assertTrue(edit.confirm(Map.of("path", ".env.local")));
        assertFalse(edit.confirm(Map.of("path", "src/App.java")));
        assertTrue(create.confirm(Map.of("path", "certs/private.key")));
        assertFalse(create.confirm(Map.of("path", ".env.example")));
        assertTrue(
            patch.confirm(Map.of("patch", "*** Begin Patch\n*** Update File: .env\n@@\n-A=1\n+A=2\n*** End Patch")));
        assertFalse(patch
            .confirm(Map.of("patch", "*** Begin Patch\n*** Update File: src/App.java\n@@\n-a\n+b\n*** End Patch")));
    }

    /** 三档沙箱里只认显式档位：未选档位时按默认开启汇报，不随平台能力变来变去。 */
    @Test
    void commandSandboxFollowsRuntimeSupplier() {
        String prevProp = System.getProperty("pilot.os.sandbox");
        String prevRunner = System.getProperty("pilot.windows.sandbox.runner");
        String prevStrict = System.getProperty("pilot.sandbox.strict");
        System.clearProperty("pilot.os.sandbox");
        System.clearProperty("pilot.windows.sandbox.runner");
        System.clearProperty("pilot.sandbox.strict");
        OsSandbox.setEnabledSupplier(null);
        OsSandbox.setModeSupplier(null);
        try {
            assertTrue(OsSandbox.isSandboxEnabled(), "未选档位时沙箱默认开启，不能按平台能力报成关闭");
            OsSandbox.setModeSupplier(() -> SandboxMode.DANGER_FULL_ACCESS);
            assertFalse(OsSandbox.isSandboxEnabled(), "完全访问档位下沙箱应处于关闭状态");
            OsSandbox.setModeSupplier(() -> SandboxMode.WORKSPACE_WRITE);
            assertTrue(OsSandbox.isSandboxEnabled(), "工作区可写档位下沙箱应立即生效");
            OsSandbox.setModeSupplier(() -> SandboxMode.READ_ONLY);
            assertTrue(OsSandbox.isSandboxEnabled(), "只读档位同样处于沙箱内");
            OsSandbox.setModeSupplier(() -> SandboxMode.DANGER_FULL_ACCESS);
            assertFalse(OsSandbox.isSandboxEnabled(), "切回完全访问后沙箱应立即关闭");
            OsSandbox.setEnabledSupplier(() -> false);
            OsSandbox.setModeSupplier(() -> SandboxMode.WORKSPACE_WRITE);
            assertFalse(OsSandbox.isSandboxEnabled(), "旧开关显式关闭时优先于档位直接关闭沙箱");
        } finally {
            OsSandbox.setEnabledSupplier(null);
            OsSandbox.setModeSupplier(null);
            if (prevProp != null) {
                System.setProperty("pilot.os.sandbox", prevProp);
            }
            if (prevRunner != null) {
                System.setProperty("pilot.windows.sandbox.runner", prevRunner);
            }
            if (prevStrict != null) {
                System.setProperty("pilot.sandbox.strict", prevStrict);
            }
        }
    }
}
