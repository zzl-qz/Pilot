package com.pilot.server.schedule;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Objects;

import com.pilot.core.session.SessionService;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.git.GitWorktrees.Created;
import com.pilot.server.git.GitWorktrees.Preview;
import com.pilot.server.run.RunStarter;
import com.pilot.server.skill.SkillService;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.extern.slf4j.Slf4j;

/**
 * 定时任务隔离工作区协作者：负责 Git worktree 的创建、健康检查、安全回收与改动交回。
 */
@Slf4j
class ScheduleWorkspaces {

    private final ScheduleRepository repository; // 定时任务持久化仓储
    private final SessionService sessions; // 会话查询服务
    private final RunStarter runs; // 活跃运行检查接口
    private final SkillService skills; // 可选技能目录校验服务
    private final Clock clock; // 调度时钟
    private final GitWorktrees worktrees; // 可选 Git worktree 管理服务
    private final WorkspaceToolFactory toolFactory; // 可选工作区路径解析器

    ScheduleWorkspaces(ScheduleRepository repository, SessionService sessions, RunStarter runs, SkillService skills,
        Clock clock, GitWorktrees worktrees, WorkspaceToolFactory toolFactory) {
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.skills = skills;
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.worktrees = worktrees;
        this.toolFactory = toolFactory;
    }

    Created createIsolated(String sourceWorkspace, String skill) {
        Checks.isTrue(worktrees != null && toolFactory != null, () -> new IllegalStateException("独立工作区服务不可用"));
        Created isolated = worktrees.create(toolFactory.resolve(sourceWorkspace), "HEAD");
        if (skill != null && skills.catalogFor(isolated.path()).find(skill).isEmpty()) {
            try {
                worktrees.remove(Path.of(isolated.path()));
            } catch (RuntimeException cleanup) {
                log.debug("清理缺少技能的独立工作区失败：{}", cleanup.getMessage());
            }
            throw new IllegalArgumentException("独立工作区缺少所选技能；请先将项目技能提交到 Git，或改用原目录执行");
        }
        return isolated;
    }

    void removeIsolated(Created isolated) {
        if (isolated != null && worktrees != null) {
            worktrees.remove(Path.of(isolated.path()));
        }
    }

    boolean isBroken(ScheduledTask job) {
        if (job.workspace() == null || !WorkspaceMode.ISOLATED.is(job.workspace().mode())) {
            return false;
        }
        String path = sessions.find(job.sessionId()).orElseThrow().workspace();
        return !Objects.equals(path, job.workspace().path()) || !Files.isDirectory(Path.of(path))
            || !Files.isRegularFile(Path.of(path).resolve(".git"));
    }

    void cleanup(ScheduledTask job) {
        if (!ScheduleState.terminal(job.state()) || runs.activeRun(job.sessionId()).isPresent() || worktrees == null
            || job.workspace() == null || !WorkspaceMode.ISOLATED.is(job.workspace().mode())) {
            return;
        }
        Path target = Path.of(job.workspace().path());
        if (worktrees.findByPath(target).isEmpty()) {
            return;
        }

        boolean safeToRemove = job.workspace().handedOffAt() != null || ScheduleState.CANCELLED.is(job.state());
        if (!safeToRemove) {
            if (!Files.exists(target)) {
                safeToRemove = true;
            } else {
                try {
                    // 未交接且包含实质改动的隔离产出必须保留给用户审阅，仅无改动的只读轮次自动回收
                    safeToRemove = worktrees.preview(target).files().isEmpty();
                } catch (RuntimeException e) {
                    log.debug("跳过清理周期任务 {} 隔离 worktree（无法确认改动状态）：{}", job.id(), e.getMessage());
                    return;
                }
            }
        }
        if (!safeToRemove) {
            return;
        }

        var session = sessions.find(job.sessionId()).orElse(null);
        if (session == null || Objects.equals(session.workspace(), job.workspace().path())
            || Objects.equals(session.workspace(), job.workspace().base())) {
            try {
                worktrees.remove(target, true);
            } catch (RuntimeException e) {
                log.warn("清理周期任务 {} 隔离 worktree 失败：{}", job.id(), e.getMessage());
            }
        }
    }

    Preview handoffPreview(ScheduledTask job) {
        validateHandoff(job);
        return worktrees.preview(Path.of(job.workspace().path()));
    }

    ScheduledTask handoff(ScheduledTask job, String revision) {
        Checks.isNotBlank(revision, "请先预览改动");
        validateHandoff(job);
        worktrees.handoff(Path.of(job.workspace().path()), revision);
        return markHandedOff(job.id(), job.version());
    }

    private void validateHandoff(ScheduledTask job) {
        Checks.isTrue(WireEnum.in(job.state(), ScheduleState.COMPLETED, ScheduleState.NEEDS_ATTENTION)
            && runs.activeRun(job.sessionId()).isEmpty(), () -> new IllegalStateException("任务还在运行或等待，请结束执行后交回"));
        Checks.isTrue(worktrees != null && job.workspace() != null && WorkspaceMode.ISOLATED.is(job.workspace().mode()),
            "该任务未使用独立工作区");
        Checks.isTrue(job.workspace().handedOffAt() == null, () -> new IllegalStateException("改动已经交回，请在原目录查看"));
        var current = sessions.find(job.sessionId()).orElseThrow(() -> new IllegalArgumentException("执行对话不存在"));
        Checks.isTrue(Objects.equals(current.workspace(), job.workspace().path()),
            () -> new IllegalStateException("执行位置已变化，请打开对话检查"));
    }

    private synchronized ScheduledTask markHandedOff(String id, long expectedVersion) {
        var job = repository.find(id).orElseThrow(() -> new IllegalArgumentException("定时任务不存在"));
        Checks.isTrue(job.version() == expectedVersion, () -> new IllegalStateException("计划已变化，请重新检查交回结果"));
        var w = job.workspace();
        var next = job.withWorkspace(
            new ScheduledTask.Workspace(w.mode(), w.path(), w.base(), w.branch(), w.commit(), clock.instant()));
        Checks.isTrue(repository.replace(job, next), () -> new IllegalStateException("交回已执行，但计划状态写入冲突，请核对原目录"));
        return next;
    }
}
