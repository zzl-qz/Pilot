package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.tool.WorkspaceToolFactory;

/**
 * 管理保存好的流水线，页面断线重连时也从这里查当前跑到哪一步。
 */
@RestController
@RequestMapping("/api/pipelines")
public class PipelineController {

    private final PipelineStore store; // 流水线定义持久化服务
    private final WorkspaceToolFactory workspaces; // 工作区路径解析器（单测查询快照时允许为空）
    private final PipelineRunner runner; // 流水线运行态快照查询入口（可为空）

    public PipelineController(PipelineStore store, WorkspaceToolFactory workspaces, PipelineRunner runner) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.workspaces = workspaces;
        this.runner = runner;
    }

    public record SaveRequest(String name, String description, String scope, String workspace,
        List<PipelineDefinition.Step> steps, Boolean requireApproval) {
        public SaveRequest(String name, String description, String scope, String workspace,
            List<PipelineDefinition.Step> steps) {
            this(name, description, scope, workspace, steps, Boolean.FALSE);
        }
    }

    /** 传了工作区才会把这份项目里的流水线一起列出来。 */
    @GetMapping
    public List<PipelineDefinition> list(@RequestParam(value = "workspace", required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : workspaces.resolve(workspace);
        return store.list(root);
    }

    /** 查询当前活跃（运行中/待批准）的流水线实时进度快照，支持按 sessionId 过滤，供前端断线重连恢复。 */
    @GetMapping("/runs/active")
    public List<PipelineRunner.RunSnapshot>
        activeRuns(@RequestParam(value = "sessionId", required = false) String sessionId) {
        return runner == null ? List.of() : runner.activeRuns(sessionId);
    }

    /** 查询近期流水线运行快照（活跃优先，其次按更新时间倒序），支持按 sessionId 与 activeOnly 过滤。 */
    @GetMapping("/runs")
    public List<PipelineRunner.RunSnapshot> recentRuns(
        @RequestParam(value = "sessionId", required = false) String sessionId,
        @RequestParam(value = "activeOnly", defaultValue = "false") boolean activeOnly) {
        if (runner == null) {
            return List.of();
        }
        return activeOnly ? runner.activeRuns(sessionId) : runner.recentRuns(sessionId);
    }

    /** 保存定义时，旧客户端没传整条流水线的审批开关就沿用默认值。 */
    @PostMapping
    public PipelineDefinition save(@RequestBody SaveRequest request) {
        Checks.isNotNull(request, "请求体不能为空");
        Path root = request.workspace() == null || request.workspace().isBlank() ? null
            : workspaces.resolve(request.workspace());
        return store.save(root, request.scope(), new PipelineDefinition(request.name(), request.description(),
            request.scope(), request.steps(), Boolean.TRUE.equals(request.requireApproval())));
    }

    /** 只删除指定范围里的同名配置，没有这份配置时返回 404。 */
    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name,
        @RequestParam(value = "scope", defaultValue = "project") String scope,
        @RequestParam(value = "workspace", required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : workspaces.resolve(workspace);
        return store.delete(root, scope, name) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }
}
