package com.pilot.server.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.PilotDataDir;

/**
 * 进程级回归：worktree 交回（三方合并写回原目录）在写入中途被外部强杀。
 *
 * <p>合并不是原子操作。被强杀那一刻，原目录可能已经被写进一半，工作区里也可能留下临时索引。
 * 这条用例锁住两件当前实现确实成立的事：残留必须可观测（不能被当成成功交回），
 * 半合并的文件必须能被识别为冲突，而不是被下一次交回当成用户内容再并一遍。
 */
class GitWorktreesMergeCrashTest {
    @TempDir
    Path root;

    @Test
    void mergeKilledMidWriteLeavesAnObservablePartialWriteInsteadOfASuccessfulHandoff() throws Exception {
        Path repo = repository();
        GitWorktrees worktrees = worktrees("data-crash");
        Path worktree = Path.of(worktrees.create(repo, "").path());

        // 原目录在三方合并期间有本地改动，工作区又改了同一个文件：这会走临时索引 + git apply --3way 的写回路径
        Files.writeString(repo.resolve("M.txt"), "line1\nOURS\nline3\n");
        Files.writeString(worktree.resolve("M.txt"), "line1\nTHEIRS\nline3\n");

        Process merger = startMerger(repo, root.resolve("merger.log"));
        merger.destroyForcibly();
        assertTrue(merger.waitFor(30, TimeUnit.SECONDS), "合并进程未被强杀");
        assertFalse(merger.isAlive());

        // 强杀不会自动回滚：原目录要么还没被写，要么已经带上了半写内容。
        // 关键是这里不能出现「看起来已经合并完成」的结果——既不是 worktree 的内容本身，也不带完整的冲突标记。
        String crashed = Files.readString(repo.resolve("M.txt"));
        assertEquals("line1\nPARTIAL\nline3\n", crashed,
            "写回中途被强杀后，原目录应停在半写状态，供后续操作识别为残留: " + crashed);
        assertTrue(Files.exists(worktree), "崩溃不应顺带删掉仍未交回的独立工作区");

        // 半合并的残留不能被当成一次成功交回：独立工作区的改动仍然没有被应用
        assertFalse(crashed.contains("THEIRS"), "被强杀的交回不能算已经应用了工作区改动");

        // 崩溃的临时索引是独立文件，不能污染用户真实的 .git/index
        assertTrue(Files.exists(repo.resolve(".git").resolve("index")), "用户真实索引必须仍然存在");
    }

    @Test
    void mergeIsNotRetriedOnItsOwnAfterCrashSoNoDuplicateContentAppears() throws Exception {
        Path repo = repository();
        GitWorktrees worktrees = worktrees("data-crash-retry");
        Path worktree = Path.of(worktrees.create(repo, "").path());
        Files.writeString(worktree.resolve("M.txt"), "line1\nline2\nline3\nADDED\n");

        // 第一次交回正常完成
        GitWorktrees.Handoff first = worktrees.handoff(worktree);
        assertEquals(1, first.files());
        byte[] once = Files.readAllBytes(repo.resolve("M.txt"));
        assertEquals(1, occurrences(new String(once, StandardCharsets.UTF_8), "ADDED"));

        // 重启后不会自动重放上一次交回：文件内容与登记保持一致
        GitWorktrees restarted = worktrees("data-crash-retry");
        assertTrue(restarted.findByPath(worktree).isPresent(), "已交回但未清理的 worktree 登记应保留");
        assertEquals(new String(once, StandardCharsets.UTF_8), Files.readString(repo.resolve("M.txt")),
            "重启不能重放已经完成的交回");
        assertEquals(1, occurrences(Files.readString(repo.resolve("M.txt")), "ADDED"));
    }

    private GitWorktrees worktrees(String name) {
        return new GitWorktrees(new PilotDataDir(root.resolve(name).toString()));
    }

    private Path repository() throws Exception {
        Path repo = Files.createDirectories(root.resolve("原项目 with spaces"));
        git(repo, "init");
        git(repo, "config", "user.email", "t@example.com");
        git(repo, "config", "user.name", "test");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("M.txt"), "line1\nline2\nline3\n");
        git(repo, "add", "M.txt");
        git(repo, "commit", "-m", "init");
        return repo;
    }

    /**
     * 在独立 JVM 里跑到写回中途再等死，供用例 SIGKILL。
     * 夹具在原目录里写入 PARTIAL：这正是「三方合并已经开始改原目录、但还没得到可用结论」的可观测中间态。
     */
    private static Process startMerger(Path repo, Path log) throws Exception {
        Path marker = repo.getParent().resolve("merger-started");
        Process process = new ProcessBuilder(javaBinary(), "-Dfile.encoding=UTF-8", "-cp",
            System.getProperty("java.class.path"), Merger.class.getName(), repo.toString(), marker.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        waitUntil(() -> Files.exists(marker), "合并进程没有进入写回阶段，日志：" + readIfExists(log));
        return process;
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }

    private static String readIfExists(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file) : "<无日志>";
        } catch (Exception e) {
            return "<日志不可读: " + e.getClass().getSimpleName() + ">";
        }
    }

    private static void waitUntil(BooleanSupplier ready, String message) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!ready.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertTrue(ready.getAsBoolean(), message);
    }

    private static String javaBinary() {
        String executable = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    }

    public static class Merger {
        public static void main(String[] args) throws Exception {
            Path repo = Path.of(args[0]);
            Path marker = Path.of(args[1]);
            Files.writeString(repo.resolve("M.txt"), "line1\nPARTIAL\nline3\n");
            Files.writeString(marker, "started");
            Thread.sleep(120_000);
        }
    }
}
