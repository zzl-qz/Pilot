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
 * 页面在这里管理找代码的规则，也可以在检查前先预览命中范围。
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

    /** 给了工作区时一起列出项目里的选择器，否则只看用户配置和内置规则。 */
    @GetMapping
    public List<SelectorDefinition> list(@RequestParam(required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : toolFactory.resolve(workspace);
        return store.list(root);
    }

    /** 保存时为没指定的上下文行数和候选总数补上默认值。 */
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

    /** 让用户核对已经保存的规则能选中哪些代码，这一步不请求模型。 */
    @PostMapping("/{name}/preview")
    public DeterministicSelectorEngine.SelectionResult preview(@PathVariable String name,
        @RequestParam String workspace) {
        Path root = toolFactory.resolve(workspace);
        SelectorDefinition def =
            store.find(root, name).orElseThrow(() -> new IllegalArgumentException("未找到选择器：" + name));
        return engine.select(root, def);
    }

    /** 只删除指定目录里的规则，其他项目仍能使用自己的同名版本。 */
    @DeleteMapping("/{name}")
    public void delete(@PathVariable String name, @RequestParam(defaultValue = "project") String scope,
        @RequestParam(required = false) String workspace) {
        Path root = workspace == null || workspace.isBlank() ? null : toolFactory.resolve(workspace);
        store.delete(root, scope, name);
    }
}
