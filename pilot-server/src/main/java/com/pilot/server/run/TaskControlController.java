package com.pilot.server.run;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

import tools.jackson.databind.node.NullNode;

/**
 * 随时可以查当前任务的要求，想手动修改约束或验收条件时要先等会话空闲。
 */
@RestController
@RequestMapping("/api/sessions/{id}/task")
public class TaskControlController {

    private final SessionService sessions; // 会话存在性校验服务
    private final RunStarter runs; // 运行槽位占位与唤醒入口
    private final TaskControlService tasks; // 任务契约读写服务

    public TaskControlController(SessionService sessions, RunStarter runs, TaskControlService tasks) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.runs = Checks.isNotNull(runs, "RunStarter 不能为空");
        this.tasks = Checks.isNotNull(tasks, "TaskControlService 不能为空");
    }

    /** 会话存在但还没建立任务时返回空值，和会话本身不存在分开处理。 */
    @GetMapping
    public Object get(@PathVariable String id) {
        requireSession(id);
        TaskControlService.TaskContract task = tasks.load(id);
        return task == null ? NullNode.getInstance() : task;
    }

    /** 编辑要求期间暂时占住会话，防止模型在写到一半时按旧条件开始执行。 */
    @PutMapping
    public TaskControlService.TaskContract update(@PathVariable String id,
        @RequestBody TaskControlService.Requirements request) {
        requireSession(id);
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写任务约束和验收条件"));
        String slot = runs.claimRun(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "任务正在运行，请用立即纠正调整方向，或暂停后编辑约束和验收条件"));
        boolean completedTransition;
        try {
            TaskControlService.TaskContract before = tasks.load(id);
            TaskControlService.TaskContract updated = tasks.update(id, request.constraints(), request.acceptance());
            // 只有这次编辑把任务从未完成改成已完成，才需要通知下一条排队的消息。
            completedTransition = TaskControlStatus.COMPLETED.is(updated.status())
                && (before == null || !TaskControlStatus.COMPLETED.is(before.status()));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } finally {
            runs.abandon(slot);
        }
        // 编辑占位释放后才允许队列接棒，否则下一件事永远抢不到运行槽
        if (completedTransition) {
            runs.requirementsUpdated(id);
        }
        return tasks.load(id);
    }

    private void requireSession(String id) {
        SessionLookup.require(sessions, id);
    }
}
