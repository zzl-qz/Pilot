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

import lombok.RequiredArgsConstructor;

/**
 * 可复用多 Agent 审查与先测后修流水线管理接口（项目 `.pilot/pipelines/` + 用户目录 + 内置模板）。
 */
@RestController
@RequestMapping("/api/pipelines")
@RequiredArgsConstructor
public class PipelineController {
    private final PipelineStore store;
    private final WorkspaceToolFactory workspaces;

    public record SaveRequest(String name, String description, String scope, String workspace,
        List<PipelineDefinition.Step> steps) {
    }

    @GetMapping
    public List<PipelineDefinition> list(@RequestParam(value = "workspace", required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : workspaces.resolve(workspace);
        return store.list(root);
    }

    @PostMapping
    public PipelineDefinition save(@RequestBody SaveRequest request) {
        Checks.isNotNull(request, () -> new IllegalArgumentException("请求体不能为空"));
        Path root = request.workspace() == null || request.workspace().isBlank() ? null
            : workspaces.resolve(request.workspace());
        return store.save(root, request.scope(),
            new PipelineDefinition(request.name(), request.description(), request.scope(), request.steps()));
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name,
        @RequestParam(value = "scope", defaultValue = "project") String scope,
        @RequestParam(value = "workspace", required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : workspaces.resolve(workspace);
        return store.delete(root, scope, name) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }
}
