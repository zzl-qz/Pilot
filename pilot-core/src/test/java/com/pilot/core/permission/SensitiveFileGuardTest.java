package com.pilot.core.permission;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
