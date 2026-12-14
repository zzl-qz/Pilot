package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

/**
 * 进程级回归：命令子进程持有者（服务进程）被外部强杀，而不是走 {@link CommandTaskManager#close()} 的优雅关闭。
 * 强杀后子进程会变成孤儿继续跑；重启恢复必须明确处置这笔任务，既不能把孤儿当作自己的进程杀掉
 * （PID 可能已被系统复用），也不能让「命令还在跑」的假象留在任务列表里。
 */
class CommandTaskManagerHardKillTest {
    @TempDir
    Path storage;
    @TempDir
    Path workspace;

    @Test
    void externalKillOfOwnerLeavesNoLiveTaskAndNeverReusesTheOrphanPid() throws Exception {
        String taskId = runHolderAndKillIt();

        long orphanPid = readRecordedPid(taskId);
        // 前提校验：强杀不会连带杀掉子进程，否则这条用例证明不了「孤儿仍在跑」
        assertTrue(isAlive(orphanPid), "强杀持有者后子进程应仍然存活，实际已退出: " + orphanPid);

        try (CommandTaskManager restarted = manager()) {
            CommandTaskManager.Task recovered = restarted.get("session_kill", taskId);
            assertEquals("INTERRUPTED", recovered.status(), "重启后不能把无人认领的任务继续报成 RUNNING");
            assertEquals(orphanPid, recovered.pid(), "恢复应保留原始 PID 供排查，而不是清空");
            assertFalse(restarted.hasRunningInWorkspace(workspace), "孤儿进程不能算作本目录正在运行的任务");
            assertNull(restarted.runningInWorkspace(workspace).stream().findFirst().orElse(null));

            String reason = recovered.reason() == null ? "" : recovered.reason();
            assertTrue(reason.contains("未按旧 PID"), reason);
            // 恢复记录必须已落盘，否则二次重启会把「仍在运行」的旧状态再恢复一遍
            String persisted = Files.readString(storage.resolve("session_kill").resolve(taskId + ".json"));
            assertTrue(persisted.contains("INTERRUPTED"), persisted);
            assertTrue(persisted.contains("\"pid\":" + orphanPid), persisted);

            // 停止一笔无人认领的任务必须是空操作：旧 PID 可能已被系统复用，绝不能按它发信号
            restarted.stop("session_kill", taskId);
            assertEquals("INTERRUPTED", restarted.get("session_kill", taskId).status());
        }

        assertTrue(isAlive(orphanPid), "恢复与停止都不能按旧 PID 操作孤儿进程");
        killOwnFixture(orphanPid);
    }

    @Test
    void orphanGrandchildOfKilledOwnerIsNeverReapedByRestart() throws Exception {
        String taskId = runHolderAndKillIt();
        long orphanPid = readRecordedPid(taskId);
        assertTrue(isAlive(orphanPid), "子进程应仍然存活: " + orphanPid);

        try (CommandTaskManager restarted = manager()) {
            // 重启恢复只读登记，不扫描 / 不收割进程树
            assertEquals("INTERRUPTED", restarted.get("session_kill", taskId).status());
            assertEquals("INTERRUPTED", new CommandTaskManager(storage, JsonMapper.builder().build())
                .get("session_kill", taskId).status(), "重复重启必须保持同一结论");
        }

        assertTrue(isAlive(orphanPid), "重复重启后孤儿仍应存活，说明恢复没有误杀无关进程");
        killOwnFixture(orphanPid);
    }

    /** 在独立 JVM 里真实启动一笔后台任务，确认子进程已跑起来后 SIGKILL 持有者进程。 */
    private String runHolderAndKillIt() throws Exception {
        Path marker = workspace.resolve("started-" + System.nanoTime());
        Path holderLog = workspace.resolve("holder.log");
        Process holder = new ProcessBuilder(javaBinary(), "-Dfile.encoding=UTF-8", "-cp",
            System.getProperty("java.class.path"), Holder.class.getName(), storage.toString(), workspace.toString(),
            marker.toString())
            .redirectErrorStream(true)
            .redirectOutput(holderLog.toFile())
            .start();
        try {
            waitUntil(() -> Files.exists(marker), "命令持有者没有启动子进程，日志：" + readIfExists(holderLog));
            String taskId = Files.readString(marker).strip();
            assertFalse(taskId.isEmpty(), "标记文件里应写入任务 ID");
            holder.destroyForcibly();
            assertTrue(holder.waitFor(30, TimeUnit.SECONDS), "持有者进程未被强杀");
            assertFalse(holder.isAlive(), "持有者进程必须已被强杀");
            return taskId;
        } finally {
            if (holder.isAlive()) {
                holder.destroyForcibly();
                holder.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private long readRecordedPid(String taskId) throws Exception {
        Path metadata = storage.resolve("session_kill").resolve(taskId + ".json");
        waitUntil(() -> Files.isRegularFile(metadata), "任务元数据尚未落盘");
        String json = Files.readString(metadata);
        assertTrue(json.contains("\"status\":\"RUNNING\""), "强杀前任务应处于 RUNNING: " + json);
        // 直接读登记里的 PID：启动一个新管理器会立即把记录改写成 INTERRUPTED
        var node = JsonMapper.builder().build().readTree(json);
        assertTrue(node.get("pid") != null && node.get("pid").isNumber(), "登记里应记录子进程 PID: " + json);
        return node.get("pid").asLong();
    }

    private CommandTaskManager manager() {
        return new CommandTaskManager(storage, JsonMapper.builder().build());
    }

    private static String readIfExists(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file) : "<无日志>";
        } catch (IOException e) {
            return "<日志不可读: " + e.getClass().getSimpleName() + ">";
        }
    }

    private static boolean isAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    /** 只清理本用例自己起的夹具，按精确 PID 结束，不影响同机其他进程。 */
    private static void killOwnFixture(long pid) throws Exception {
        ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(handle -> {
            handle.descendants().forEach(ProcessHandle::destroyForcibly);
            handle.destroyForcibly();
        });
        waitUntil(() -> !isAlive(pid), "夹具子进程未能按时退出: " + pid);
    }

    private static void waitUntil(BooleanSupplier ready, String message) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!ready.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertTrue(ready.getAsBoolean(), message);
    }

    private static String javaBinary() {
        String executable = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    /** 模拟被强杀的服务进程：只负责启动一笔真实的后台命令，然后等死。 */
    public static class Holder {
        public static void main(String[] args) throws Exception {
            Path storage = Path.of(args[0]);
            Path workspaceDir = Path.of(args[1]);
            Path marker = Path.of(args[2]);
            CommandTaskManager manager = new CommandTaskManager(storage, JsonMapper.builder().build());
            CommandTaskManager.Task task = manager.start("session_kill", "long running probe",
                new ProcessBuilder(javaBinary(), "-Dfile.encoding=UTF-8", "-cp",
                    System.getProperty("java.class.path"), Child.class.getName())
                    .directory(workspaceDir.toFile()),
                true, 0);
            Files.writeString(marker, task.taskId(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            // 持有者在这里被本用例 SIGKILL：它不会走到 close()，也就不会终止子进程
            Thread.sleep(120_000);
        }
    }

    /** 真实的长时间子进程，被强杀场景里会变孤儿。 */
    public static class Child {
        public static void main(String[] args) throws Exception {
            List.of("running").forEach(System.out::print);
            System.out.flush();
            Thread.sleep(120_000);
        }
    }
}
