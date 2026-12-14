package com.pilot.server.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.PilotDataDir;

/** 崩溃后 worktree 登记收尾：目录没了的登记要被清掉，目录还在的不能误删。 */
class GitWorktreesRecoveryTest {
    @TempDir
    Path directory;

    @Test
    void prunesRegistrationsWhoseDirectoriesAreGone() throws Exception {
        GitWorktrees worktrees = new GitWorktrees(new PilotDataDir(directory.toString()));
        Path alive = Files.createDirectories(directory.resolve("alive"));
        worktrees
            .restoreRegistration(new GitWorktrees.Meta("wt_00000001", alive.toString(), "base", "main", "abc", ""));
        worktrees.restoreRegistration(
            new GitWorktrees.Meta("wt_00000002", directory.resolve("gone").toString(), "base", "main", "abc", ""));
        assertEquals(2, worktrees.registrations().size());

        assertEquals(1, worktrees.pruneMissingRegistrations());

        assertEquals(1, worktrees.registrations().size());
        assertEquals("wt_00000001", worktrees.registrations().getFirst().id());
        assertTrue(Files.isDirectory(alive), "不能删除用户目录");
    }
}
