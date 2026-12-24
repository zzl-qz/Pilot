package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.List;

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
 * 版本化确定性选择器管理与预览接口，支撑大规模 MapReduce 扫描/迁移复查与 Git 版本化管理。
 */
@RestController
@RequestMapping("/api/selectors")
public class SelectorController {

    private final SelectorStore store; // 选择器持久化仓库
    private final DeterministicSelectorEngine engine; // 确定性选择器执行引擎
    private final WorkspaceToolFactory toolFactory; // 工作区路径解析器

    public SelectorController(SelectorStore store, DeterministicSelectorEngine engine,
        WorkspaceToolFactory toolFactory) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.engine = Checks.isNotNull(engine, "engine 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
    }

    public record SaveRequest(String name, String version, String description, String kind, String language,
        List<String> includeGlobs, List<String> excludeGlobs, String pattern, String symbolKind, Integer contextLines,
        Integer maxCandidates, String scope, String workspace) {
    }

    @GetMapping
    public List<SelectorDefinition> list(@RequestParam(required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : toolFactory.resolve(workspace);
        return store.list(root);
    }

    @PostMapping
    public SelectorDefinition save(@RequestBody SaveRequest req) {
        Checks.isNotNull(req, "请求体不能为空");
        Path root = req.workspace() == null || req.workspace().isBlank() ? null : toolFactory.resolve(req.workspace());
        SelectorDefinition def = new SelectorDefinition(req.name(), req.version(), req.description(), req.kind(),
            req.language(), req.includeGlobs(), req.excludeGlobs(), req.pattern(), req.symbolKind(),
            req.contextLines() == null ? SelectorDefinition.DEFAULT_CONTEXT_LINES : req.contextLines(),
            req.maxCandidates() == null ? SelectorDefinition.DEFAULT_MAX_CANDIDATES : req.maxCandidates(), req.scope());
        return store.save(root, req.scope(), def);
    }

    @PostMapping("/{name}/preview")
    public DeterministicSelectorEngine.SelectionResult preview(@PathVariable String name,
        @RequestParam String workspace) {
        Path root = toolFactory.resolve(workspace);
        SelectorDefinition def =
            store.find(root, name).orElseThrow(() -> new IllegalArgumentException("未找到选择器：" + name));
        return engine.select(root, def);
    }

    @DeleteMapping("/{name}")
    public void delete(@PathVariable String name, @RequestParam(defaultValue = "project") String scope,
        @RequestParam(required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : toolFactory.resolve(workspace);
        store.delete(root, scope, name);
    }
}
