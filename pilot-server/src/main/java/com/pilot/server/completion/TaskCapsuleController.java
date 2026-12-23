package com.pilot.server.completion;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 任务胶囊接口：导出当前任务的可移交状态，或在目标项目导入胶囊并恢复契约与交接说明（不自动应用来源 diff）。
 */
@RestController
@RequestMapping("/api")
public class TaskCapsuleController {

    private final SessionService sessions; // 会话查询服务
    private final TaskCapsuleService capsules; // 任务胶囊导出与导入服务

    public TaskCapsuleController(SessionService sessions, TaskCapsuleService capsules) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.capsules = Checks.isNotNull(capsules, "TaskCapsuleService 不能为空");
    }

    /** 导出指定会话的任务交接胶囊。 */
    @GetMapping("/sessions/{id}/capsule")
    public TaskCapsuleService.Capsule export(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return capsules.export(id);
    }

    /** 将任务胶囊导入目标项目，恢复契约与交接说明。 */
    @PostMapping("/projects/{projectId}/capsules")
    public TaskCapsuleService.ImportResult importCapsule(@PathVariable String projectId,
        @RequestParam(name = "workspace", required = false) String workspace,
        @RequestBody TaskCapsuleService.Capsule capsule) {
        return capsules.importCapsule(capsule, projectId, workspace);
    }
}
