package com.pilot.server.run;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunRegistryTest {
    @TempDir
    Path root;

    @Test
    void restoreAndRunsAreMutuallyExclusiveAcrossNestedWorkspaces() throws Exception {
        RunRegistry registry = new RunRegistry();
        Path parent = Files.createDirectories(root.resolve("repo"));
        Path child = Files.createDirectories(parent.resolve("child"));
        Path sibling = Files.createDirectories(root.resolve("repo-other"));
        Assertions.assertTrue(registry.claim("child-run", "one", child));
        Assertions.assertFalse(registry.lockWorkspace("restore", parent));
        registry.unregister("child-run");
        Assertions.assertTrue(registry.lockWorkspace("restore", parent));
        Assertions.assertFalse(registry.claim("next", "two", child));
        Assertions.assertThrows(IllegalStateException.class, () -> registry.register("direct", "three", child));
        Assertions.assertFalse(registry.lockWorkspace("child-restore", child));
        Assertions.assertTrue(registry.claim("sibling-run", "four", sibling));
        registry.unregister("restore");
        Assertions.assertTrue(registry.claim("next", "two", child));
    }

    @Test
    void unregisteringPreviousRunDoesNotClearAutomaticallyContinuedRun() {
        RunRegistry registry = new RunRegistry();
        registry.register("run-old", "session");
        registry.register("run-next", "session");

        registry.unregister("run-old");

        assertEquals("run-next", registry.activeRun("session").orElseThrow());
    }

    @Test
    void workspaceRestoreBlocksNewRunsAndReleasesLeaseOnAbandon() {
        RunRegistry registry = new RunRegistry();
        Path workspace = Path.of(".").toAbsolutePath();
        Assertions.assertTrue(registry.claim("run", "one", workspace));
        Assertions.assertFalse(registry.lockWorkspace("restore", workspace));
        registry.unregister("run");
        Assertions.assertTrue(registry.lockWorkspace("restore", workspace));
        Assertions.assertFalse(registry.claim("next", "two", workspace));
        registry.unregister("restore");
        Assertions.assertTrue(registry.claim("next", "two", workspace));
    }

    /** 409 要能说清是谁占着工作区，不然用户只能挨个会话翻。 */
    @Test
    void occupierNamesTheRunHoldingTheWorkspace() throws Exception {
        RunRegistry registry = new RunRegistry();
        Path workspace = Files.createDirectories(root.resolve("repo"));
        Assertions.assertTrue(registry.claim("run-1", "session-1", workspace));

        RunRegistry.Occupant occupier = registry.occupier(workspace).orElseThrow();

        assertEquals("run-1", occupier.runId());
        assertEquals("session-1", occupier.sessionId());
        registry.unregister("run-1");
        Assertions.assertTrue(registry.occupier(workspace).isEmpty());
    }

    @Test
    void writeRunsAcrossDifferentSessionsAreMutuallyExclusiveWhilePlanRunsMayShareWorkspace() throws Exception {
        RunRegistry registry = new RunRegistry();
        Path repo = Files.createDirectories(root.resolve("shared-repo"));
        Path sub = Files.createDirectories(repo.resolve("sub"));
        Path extra = Files.createDirectories(root.resolve("extra-folder"));

        Assertions.assertTrue(registry.claim("run-a", "ses-a", List.of(repo, extra), false));
        // 不同会话对同一目录、子目录、或共享 extraRoot 的写抢占都应拒绝
        Assertions.assertFalse(registry.claim("run-b", "ses-b", repo, false));
        Assertions.assertFalse(registry.claim("run-b2", "ses-b", sub, false));
        Assertions.assertFalse(registry.claim("run-b3", "ses-b", extra, false));
        // writeOccupier 精准指出占用方，且排除自身
        var conflict = registry.writeOccupier(List.of(sub), "ses-b").orElseThrow();
        assertEquals("ses-a", conflict.sessionId());
        assertEquals("run-a", conflict.runId());
        Assertions.assertTrue(registry.writeOccupier(List.of(repo), "ses-a").isEmpty());
        // 只读 plan 会话可以与写会话并行
        Assertions.assertTrue(registry.claim("run-plan", "ses-plan", repo, true));
        assertEquals(2, registry.activeLocks().size());
        // 独占操作锁（如回退/切分支）仍与只读和写运行互斥
        Assertions.assertFalse(registry.lockWorkspace("op-1", repo));

        registry.unregister("run-a");
        // 写会话结束后，另一写会话即可获取写锁（即使仍有只读 plan 在跑）
        Assertions.assertTrue(registry.claim("run-b", "ses-b", repo, false));
        registry.unregister("run-plan");
        registry.unregister("run-b");
        Assertions.assertTrue(registry.lockWorkspace("op-1", repo));
    }

    @Test
    void promotesOverlappingWritersForCollaborativeModeAndSupportsAllowedRunOperationLock() throws Exception {
        RunRegistry registry = new RunRegistry();
        Path repo = Files.createDirectories(root.resolve("collab-repo"));

        Assertions.assertTrue(registry.claim("run-1", "ses-1", List.of(repo), false, false));
        Assertions.assertFalse(registry.hasConcurrentWriters(repo));
        Assertions.assertTrue(registry.lockWorkspace("op-self", repo, "run-1"));
        registry.unregister("op-self");

        Assertions.assertTrue(registry.claim("run-2", "ses-2", List.of(repo), false, true));
        Assertions.assertTrue(registry.hasConcurrentWriters(repo));
        Assertions.assertTrue(registry.lockOfSession("ses-1").orElseThrow().collaborative());
        Assertions.assertTrue(registry.lockOfSession("ses-2").orElseThrow().collaborative());

        Assertions.assertThrows(IllegalArgumentException.class, () -> registry.claim(null, "ses-3"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> registry.claim("run-3", null));
        Assertions.assertThrows(IllegalArgumentException.class, () -> registry.lockWorkspace(null, repo));
    }

}
