package com.pilot.core.tool.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;

class GitCommitToolTest {
    @TempDir
    Path repo;

    @Test
    void commitOnlyIsolatesRequestedPathsAndBlocksStagedSensitiveFiles() throws Exception {
        initRepo(repo);
        Files.writeString(repo.resolve("a.txt"), "a1\n");
        Files.writeString(repo.resolve("b.txt"), "b1\n");
        runGit(repo, "add", "a.txt", "b.txt");
        runGit(repo, "commit", "-m", "init");

        Files.writeString(repo.resolve("a.txt"), "a2\n");
        Files.writeString(repo.resolve("b.txt"), "b2\n");
        runGit(repo, "add", "b.txt");

        GitCommitTool commitTool = new GitCommitTool(new PathValidator(repo));
        String onlyResult = commitTool.execute(new GitCommitTool.Args("commit only a", List.of("a.txt"), false, true));
        assertFalse(onlyResult.startsWith("ERROR:"), onlyResult);

        String committedFiles = runGit(repo, "diff-tree", "--no-commit-id", "--name-only", "-r", "HEAD");
        assertEquals("a.txt", committedFiles.strip());

        Files.writeString(repo.resolve(".env"), "API_SECRET=topsecret\n");
        runGit(repo, "add", ".env");
        String sensitiveErr = commitTool.execute(new GitCommitTool.Args("leak env", List.of(), false));
        assertTrue(sensitiveErr.startsWith("ERROR:") && sensitiveErr.contains(".env"), sensitiveErr);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void commitExecutesRepositoryPreCommitHook() throws Exception {
        initRepo(repo);
        Files.writeString(repo.resolve("file.txt"), "hello\n");
        Path hook = repo.resolve(".git/hooks/pre-commit");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\necho blocked-by-pre-commit >&2\nexit 1\n");
        Files.setPosixFilePermissions(hook,
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));

        GitCommitTool commitTool = new GitCommitTool(new PathValidator(repo));
        String blocked = commitTool.execute(new GitCommitTool.Args("should fail hook", List.of("file.txt"), false));
        assertTrue(blocked.startsWith("ERROR:") && blocked.contains("blocked-by-pre-commit"), blocked);
    }

    @Test
    void guardsDirectCommitOnProtectedBranchesWithConfirmAndReminder() throws Exception {
        initRepo(repo);
        runGit(repo, "checkout", "-B", "main");
        Files.writeString(repo.resolve("a.txt"), "v1\n");
        runGit(repo, "add", "a.txt");
        runGit(repo, "commit", "-m", "init main");

        GitCommitTool commitTool = new GitCommitTool(new PathValidator(repo));
        assertTrue(commitTool.confirm(Map.of("message", "direct commit")), "在 main 分支直接提交必须触发人工确认");
        assertTrue(commitTool.approvalDescription(Map.of("message", "direct commit")).contains("保护分支 main"));

        Files.writeString(repo.resolve("a.txt"), "v2\n");
        String mainCommit = commitTool.execute(new GitCommitTool.Args("update on main", List.of("a.txt"), false));
        assertFalse(mainCommit.startsWith("ERROR:"), mainCommit);
        assertTrue(mainCommit.contains("[保护分支提醒]"), mainCommit);

        runGit(repo, "checkout", "-b", "feature/safe");
        assertFalse(commitTool.confirm(Map.of("message", "feature commit")), "普通特性分支非 amend 提交无需额外保护分支确认");
        assertTrue(commitTool.confirm(Map.of("message", "feature amend", "amend", true)));
    }

    private static void initRepo(Path root) throws Exception {
        runGit(root, "init");
        runGit(root, "config", "user.email", "test@pilot.local");
        runGit(root, "config", "user.name", "Pilot Test");
    }

    private static String runGit(Path root, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(HostOs.isWindows() ? "git.exe" : "git");
        cmd.addAll(List.of(args));
        Process process = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int code = process.waitFor();
        if (code != 0) {
            throw new IllegalStateException("git failed: " + cmd + " -> " + output);
        }
        return output;
    }
}
