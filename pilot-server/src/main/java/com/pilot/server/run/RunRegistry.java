package com.pilot.server.run;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 想查一个任务为什么没能开始，先看 {@link #claim} 对会话和工作区的检查。
 * 内部续跑用 {@link #register} 接替旧任务，回滚和切分支则要单独占住整个目录。
 */
@Component
public class RunRegistry {

    private final ConcurrentMap<String, String> sessionToRun = new ConcurrentHashMap<>(); // 会话到当前活跃运行的映射
    private final ConcurrentMap<String, String> runToSession = new ConcurrentHashMap<>(); // 活跃运行到所属会话的反向映射
    private final Map<String, RunLock> runLocks = new HashMap<>(); // 各活跃运行持有的目录锁集合
    private final Map<String, List<String>> workspaceOperations = new HashMap<>(); // 回退/切分支等独占操作锁
    private final ActiveRunAwakeGuard awakeGuard; // 活跃运行期间的系统防休眠守卫

    public RunRegistry() {
        this(ActiveRunAwakeGuard.noop());
    }

    @Autowired
    public RunRegistry(ActiveRunAwakeGuard awakeGuard) {
        this.awakeGuard = awakeGuard == null ? ActiveRunAwakeGuard.noop() : awakeGuard;
    }

    /** 正在使用某个工作区的一次运行或独占操作。 */
    public record Occupant(String runId, String sessionId, boolean readOnly, boolean operation) {
        public Occupant(String runId, String sessionId) {
            this(runId, sessionId, false, false);
        }
    }

    /** 一次活跃运行持有的目录集合与读写模式。 */
    public record RunLock(String runId, String sessionId, List<String> workspaces, boolean readOnly,
        boolean collaborative) {
        public RunLock {
            workspaces = Copies.list(workspaces);
        }

        public RunLock(String runId, String sessionId, List<String> workspaces, boolean readOnly) {
            this(runId, sessionId, workspaces, readOnly, false);
        }
    }

    /** 抢占会话的运行槽位（默认写模式）；返回 false 表示已有运行或工作区被占用。 */
    public boolean claim(String runId, String sessionId) {
        return claim(runId, sessionId, List.of(), false);
    }

    public boolean claim(String runId, String sessionId, Path workspace) {
        return claim(runId, sessionId, workspace == null ? List.of() : List.of(workspace), false);
    }

    public boolean claim(String runId, String sessionId, Path workspace, boolean readOnly) {
        return claim(runId, sessionId, workspace == null ? List.of() : List.of(workspace), readOnly);
    }

    public synchronized boolean claim(String runId, String sessionId, List<Path> workspaces, boolean readOnly) {
        return claim(runId, sessionId, workspaces, readOnly, false);
    }

    /**
     * 普通写任务要独占写入的目录。开启协作后，多个会话可以同时写这个目录，
     * 原先在写的会话也要按文件分别认领，避免两边一起修改同一个文件。
     */
    public synchronized boolean claim(String runId, String sessionId, List<Path> workspaces, boolean readOnly,
        boolean collaborative) {
        Checks.isNotNull(runId, "runId 不能为空");
        Checks.isNotNull(sessionId, "sessionId 不能为空");
        List<String> keys = workspaceKeys(workspaces);
        // 回滚和切换分支会改变目录内容，即使这次只读也要等它们结束。
        if (hasConflictingOperation(runId, keys)) {
            return false;
        }
        // 同一个会话只能跑一轮，其他会话才按目录和读写方式判断能否同时运行。
        String existing = sessionToRun.get(sessionId);
        if (existing != null && !existing.equals(runId)) {
            return false;
        }
        if (!readOnly && !collaborative && hasConflictingWriteRun(runId, sessionId, keys)) {
            return false;
        }
        if (!readOnly && collaborative) {
            promoteOverlappingWriteLocks(keys);
        }
        // 检查全部通过后再记下归属，失败的申请不应留下半份占用记录。
        sessionToRun.put(sessionId, runId);
        runToSession.put(runId, sessionId);
        if (!keys.isEmpty()) {
            runLocks.put(runId, new RunLock(runId, sessionId, keys, readOnly, collaborative));
        }
        syncAwakeGuard();
        return true;
    }

    /** 无条件登记（覆盖同会话的旧 run），仅用于内部自动续跑。 */
    public void register(String runId, String sessionId) {
        register(runId, sessionId, List.of(), false, false);
    }

    public void register(String runId, String sessionId, Path workspace) {
        register(runId, sessionId, workspace == null ? List.of() : List.of(workspace), false, false);
    }

    public void register(String runId, String sessionId, Path workspace, boolean readOnly) {
        register(runId, sessionId, workspace == null ? List.of() : List.of(workspace), readOnly, false);
    }

    public synchronized void register(String runId, String sessionId, List<Path> workspaces, boolean readOnly) {
        register(runId, sessionId, workspaces, readOnly, false);
    }

    /** 内部续跑允许接替同一会话的旧任务，其他会话对目录的占用仍要检查。 */
    public synchronized void register(String runId, String sessionId, List<Path> workspaces, boolean readOnly,
        boolean collaborative) {
        Checks.isNotNull(runId, "runId 不能为空");
        Checks.isNotNull(sessionId, "sessionId 不能为空");
        List<String> keys = workspaceKeys(workspaces);
        Checks.isTrue(!hasConflictingOperation(runId, keys),
            () -> new IllegalStateException("工作区正在回退、切换分支或执行 Git 操作"));
        Checks.isTrue(readOnly || collaborative || !hasConflictingWriteRun(runId, sessionId, keys),
            () -> new IllegalStateException("工作区正被其他会话写入，不能并发修改同一目录"));
        // 新任务要求协作时，已经在写相同目录的任务也要一起改成协作模式。
        if (!readOnly && collaborative) {
            promoteOverlappingWriteLocks(keys);
        }
        if (!keys.isEmpty()) {
            runLocks.put(runId, new RunLock(runId, sessionId, keys, readOnly, collaborative));
        }
        // 保留旧运行号到会话的对应关系供收尾，按会话查则指向新一轮。
        runToSession.put(runId, sessionId);
        sessionToRun.put(sessionId, runId);
        syncAwakeGuard();
    }

    /** 按运行号清理，旧任务晚一步退出时不能把刚接手的新任务一起删掉。 */
    public synchronized void unregister(String runId) {
        runLocks.remove(runId);
        workspaceOperations.remove(runId);
        String sessionId = runToSession.remove(runId);
        if (sessionId != null) {
            sessionToRun.remove(sessionId, runId);
        }
        syncAwakeGuard();
    }

    /** 删除会话时清掉可能残留的槽位。 */
    public synchronized void forget(String sessionId) {
        String runId = sessionToRun.remove(sessionId);
        if (runId != null) {
            unregister(runId);
        }
    }

    public synchronized boolean lockWorkspace(String operationId, Path workspace) {
        return lockWorkspace(operationId, workspace == null ? List.of() : List.of(workspace), null);
    }

    /** 允许已持锁的父运行 {@code allowedRunId} 在同步交回 worktree 时申请操作锁，仍阻止其他并发运行与操作。 */
    public synchronized boolean lockWorkspace(String operationId, Path workspace, String allowedRunId) {
        return lockWorkspace(operationId, workspace == null ? List.of() : List.of(workspace), allowedRunId);
    }

    /** 回滚、切分支等操作必须同时拿到所有相关目录，任何一个有冲突都不能开始。 */
    public synchronized boolean lockWorkspace(String operationId, List<Path> workspaces, String allowedRunId) {
        Checks.isNotNull(operationId, "operationId 不能为空");
        List<String> keys = workspaceKeys(workspaces);
        if (keys.isEmpty() || hasConflictingOperation(operationId, keys)) {
            return false;
        }
        // 同步交回改动时可以放过发起操作的父任务，其余任务即使只读也不能重叠。
        for (RunLock lock : runLocks.values()) {
            if (!operationId.equals(lock.runId()) && (allowedRunId == null || !allowedRunId.equals(lock.runId()))
                && overlapsAny(keys, lock.workspaces())) {
                return false;
            }
        }
        workspaceOperations.put(operationId, keys);
        return true;
    }

    /** 与给定工作区重叠的一次活跃运行或独占操作，用于向用户说明 409 冲突占用方。 */
    public synchronized Optional<Occupant> occupier(Path workspace) {
        if (workspace == null) {
            return Optional.empty();
        }
        List<String> keys = List.of(workspaceKey(workspace));
        for (RunLock lock : runLocks.values()) {
            if (overlapsAny(keys, lock.workspaces())) {
                return Optional.of(new Occupant(lock.runId(), lock.sessionId(), lock.readOnly(), false));
            }
        }
        // 切换分支等操作未必属于某个会话，查不到运行时还得查操作记录。
        for (Map.Entry<String, List<String>> entry : workspaceOperations.entrySet()) {
            if (overlapsAny(keys, entry.getValue())) {
                return Optional
                    .of(new Occupant(entry.getKey(), runToSession.getOrDefault(entry.getKey(), ""), false, true));
            }
        }
        return Optional.empty();
    }

    /** 与给定目录集合重叠的写占用方（其他会话的写运行，或正在进行的独占操作）。 */
    public synchronized Optional<Occupant> writeOccupier(List<Path> workspaces, String excludeSessionId) {
        List<String> keys = workspaceKeys(workspaces);
        if (keys.isEmpty()) {
            return Optional.empty();
        }
        // 问的是谁正在写，别把只读任务或发起查询的会话自己报成冲突。
        for (RunLock lock : runLocks.values()) {
            if (!lock.readOnly() && (excludeSessionId == null || !excludeSessionId.equals(lock.sessionId()))
                && overlapsAny(keys, lock.workspaces())) {
                return Optional.of(new Occupant(lock.runId(), lock.sessionId(), false, false));
            }
        }
        // 即便没有任务在写，正在回滚的目录也不能交给新任务修改。
        for (Map.Entry<String, List<String>> entry : workspaceOperations.entrySet()) {
            if (!overlapsAny(keys, entry.getValue())) continue;
            String owner = runToSession.getOrDefault(entry.getKey(), "");
            if (excludeSessionId == null || !excludeSessionId.equals(owner)) {
                return Optional.of(new Occupant(entry.getKey(), owner, false, true));
            }
        }
        return Optional.empty();
    }

    /** 当前运行锁的只读快照，供工作区总览展示写锁与只读运行分布。 */
    public synchronized List<RunLock> activeLocks() {
        return List.copyOf(runLocks.values());
    }

    public synchronized Optional<RunLock> lockOfSession(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        String runId = sessionToRun.get(sessionId);
        return runId == null ? Optional.empty() : Optional.ofNullable(runLocks.get(runId));
    }

    public static boolean pathsOverlap(List<Path> first, List<Path> second) {
        return overlapsAny(workspaceKeys(first), workspaceKeys(second));
    }

    /** 同一个实际目录有两个不同会话在写时，才需要按文件认领。 */
    public synchronized boolean hasConcurrentWriters(Path workspace) {
        if (workspace == null) {
            return false;
        }
        List<String> keys = List.of(workspaceKey(workspace));
        Set<String> writerSessions = new LinkedHashSet<>();
        for (RunLock lock : runLocks.values()) {
            if (lock.readOnly() || !overlapsAny(keys, lock.workspaces())) continue;
            writerSessions.add(lock.sessionId());
            if (writerSessions.size() >= 2) return true;
        }
        return false;
    }

    public Optional<String> activeRun(String sessionId) {
        return sessionId == null ? Optional.empty() : Optional.ofNullable(sessionToRun.get(sessionId));
    }

    public synchronized Map<String, String> activeRuns() {
        return Map.copyOf(runToSession);
    }

    private void syncAwakeGuard() {
        awakeGuard.onActiveRunsChanged(runToSession.size());
    }

    /** 有新会话加入协同修改时，把原先独自写的会话也标成协作模式。 */
    private void promoteOverlappingWriteLocks(List<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        for (Map.Entry<String, RunLock> entry : new ArrayList<>(runLocks.entrySet())) {
            RunLock lock = entry.getValue();
            if (!lock.readOnly() && !lock.collaborative() && overlapsAny(keys, lock.workspaces())) {
                runLocks.put(entry.getKey(),
                    new RunLock(lock.runId(), lock.sessionId(), lock.workspaces(), false, true));
            }
        }
    }

    /** 申请的目录只要有一处正在执行别的独占操作，就不能开始。 */
    private boolean hasConflictingOperation(String selfId, List<String> keys) {
        if (keys.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, List<String>> entry : workspaceOperations.entrySet()) {
            if (!selfId.equals(entry.getKey()) && overlapsAny(keys, entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    /** 检查其他会话是否正在写相同或有包含关系的目录。 */
    private boolean hasConflictingWriteRun(String selfRunId, String selfSessionId, List<String> keys) {
        if (keys.isEmpty()) {
            return false;
        }
        for (RunLock lock : runLocks.values()) {
            if (!lock.readOnly() && !selfRunId.equals(lock.runId()) && !selfSessionId.equals(lock.sessionId())
                && overlapsAny(keys, lock.workspaces())) {
                return true;
            }
        }
        return false;
    }

    /** 同一个目录可能从不同入口传入，先换成实际路径再去重。 */
    private static List<String> workspaceKeys(List<Path> workspaces) {
        if (workspaces == null || workspaces.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (Path workspace : workspaces) {
            if (workspace != null) {
                unique.add(workspaceKey(workspace));
            }
        }
        return new ArrayList<>(unique);
    }

    /** 让符号链接和原目录参与同一次占用检查，暂时读不到时再用绝对路径。 */
    private static String workspaceKey(Path workspace) {
        try {
            return workspace.toRealPath().toString();
        } catch (IOException e) {
            return workspace.toAbsolutePath().normalize().toString();
        }
    }

    private static boolean overlapsAny(List<String> first, List<String> second) {
        if (first.isEmpty() || second.isEmpty()) return false;
        for (String left : first) {
            if (overlapsTarget(left, second)) return true;
        }
        return false;
    }

    private static boolean overlapsTarget(String left, List<String> targets) {
        for (String right : targets) {
            if (overlaps(left, right)) return true;
        }
        return false;
    }

    /** 一个会话打开了整个项目，另一个只打开子目录，也可能写到同一份文件。 */
    private static boolean overlaps(String first, String second) {
        Path left = Path.of(first);
        Path right = Path.of(second);
        return left.startsWith(right) || right.startsWith(left);
    }
}
