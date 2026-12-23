package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.hook.HookTrustStore;

class ApprovalControllerTest {

    @TempDir
    Path tempDir;

    @Test
    void rejectsNullBrokerMissingBodyAndUnknownCallId() {
        assertThrows(IllegalArgumentException.class, () -> new ApprovalController(null));

        ApprovalController controller = new ApprovalController(new InMemoryApprovalBroker(Duration.ofSeconds(5)));
        ResponseStatusException missingBody =
            assertThrows(ResponseStatusException.class, () -> controller.resolve("call_1", null));
        assertEquals(400, missingBody.getStatusCode().value());

        ResponseStatusException unknown = assertThrows(ResponseStatusException.class,
            () -> controller.resolve("missing", new ApprovalController.ApprovalRequest(true)));
        assertEquals(404, unknown.getStatusCode().value());
    }

    @Test
    void resolvesPendingApprovalAndPersistsHookTrustOnlyWhenApproved() {
        InMemoryApprovalBroker broker = new InMemoryApprovalBroker(Duration.ofSeconds(5));
        HookTrustStore hookTrustStore = new HookTrustStore(tempDir.resolve("hook-trust.json"));
        ApprovalController controller = new ApprovalController(broker);
        controller.setHookTrustStore(hookTrustStore);

        Path workspace = tempDir.resolve("repo");
        CompletableFuture<Boolean> deniedFuture = broker.register("ses_1", "call_deny", "hook", "运行钩子",
            Map.of("hookFingerprint", "sha256:deny", "hookWorkspace", workspace.toString()));
        CompletableFuture<Boolean> allowedFuture = broker.register("ses_1", "call_allow", "hook", "运行钩子",
            Map.of("hookFingerprint", "sha256:ok", "hookWorkspace", workspace.toString()));

        assertEquals(2, controller.pending().size());

        ApprovalController.ApprovalResponse denied = controller.resolve("call_deny",
            new ApprovalController.ApprovalRequest(false, "拒绝执行", "always_hook"));
        assertFalse(denied.approved());
        assertTrue(denied.resolved());
        assertFalse(deniedFuture.join());
        assertFalse(hookTrustStore.isTrusted(workspace, "sha256:deny"));

        ApprovalController.ApprovalResponse allowed =
            controller.resolve("call_allow", new ApprovalController.ApprovalRequest(true, null, "always_hook"));
        assertTrue(allowed.approved());
        assertTrue(allowed.resolved());
        assertTrue(allowedFuture.join());
        assertTrue(hookTrustStore.isTrusted(workspace, "sha256:ok"));
        assertTrue(controller.pending().isEmpty());
    }
}
