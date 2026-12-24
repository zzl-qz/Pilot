package com.pilot.server.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.store.PilotDataDir;

/**
 * 验证 PipelineStore 与 SelectorStore 对超大 YAML 与恶意别名炸弹/深嵌套的防护，确保恶意配置被跳过且不影响同目录有效配置。
 */
class YamlStoreSecurityTest {

    @TempDir
    Path root;

    @Test
    void pipelineStoreSkipsOversizedAliasBombAndDeeplyNestedYamlWithoutBlockingValidFiles() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-pipe"));
        Path pipelineDir = Files.createDirectories(workspace.resolve(".pilot/pipelines"));

        // 超过 256 KB 上限的 YAML 应直接跳过，不拖垮内存
        String padding = "a".repeat((int)PipelineStore.MAX_PIPELINE_BYTES + 1024);
        Files.writeString(pipelineDir.resolve("huge.yaml"),
            "name: huge\ndescription: \"" + padding + "\"\nsteps:\n  - id: s1\n    kind: command\n",
            StandardCharsets.UTF_8);

        // 超过 20 个集合引用的 YAML 别名炸弹应被安全参数拦截
        Files.writeString(pipelineDir.resolve("bomb.yaml"), aliasBombYaml("bomb"), StandardCharsets.UTF_8);

        // 超过 20 层嵌套深度的 YAML 应被拦截
        Files.writeString(pipelineDir.resolve("deep.yaml"), deeplyNestedYaml(25), StandardCharsets.UTF_8);

        // 同目录的正常流水线应不受影响，照常加载
        Files.writeString(pipelineDir.resolve("valid.yaml"), """
            name: valid-pipe
            description: 正常流水线
            steps:
              - id: check
                kind: command
                command: echo ok
            """, StandardCharsets.UTF_8);

        PipelineStore store = new PipelineStore(new PilotDataDir(root.resolve("data-pipe").toString()));
        assertTrue(store.find(workspace, "huge").isEmpty());
        assertTrue(store.find(workspace, "bomb").isEmpty());
        assertTrue(store.find(workspace, "deep").isEmpty());

        PipelineDefinition valid = store.find(workspace, "valid-pipe").orElseThrow();
        assertEquals("project", valid.source());
        assertEquals(1, valid.steps().size());
    }

    @Test
    void selectorStoreSkipsOversizedAndAliasBombYamlWithoutBlockingValidFiles() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws-sel"));
        Path selectorDir = Files.createDirectories(workspace.resolve(".pilot/selectors"));

        // 超过 256 KB 上限的选择器 YAML 应直接跳过
        String padding = "b".repeat((int)SelectorStore.MAX_SELECTOR_BYTES + 1024);
        Files.writeString(selectorDir.resolve("huge-sel.yaml"),
            "name: huge-sel\ndescription: \"" + padding + "\"\npattern: foo\n", StandardCharsets.UTF_8);

        // 恶意 YAML 别名炸弹应被拦截
        Files.writeString(selectorDir.resolve("bomb-sel.yaml"), aliasBombYaml("bomb-sel"), StandardCharsets.UTF_8);

        // 同目录正常选择器应照常加载
        Files.writeString(selectorDir.resolve("valid-sel.yaml"), """
            name: valid-sel
            description: 正常选择器
            kind: regex
            pattern: TODO
            """, StandardCharsets.UTF_8);

        SelectorStore store = new SelectorStore(new PilotDataDir(root.resolve("data-sel").toString()));
        assertTrue(store.find(workspace, "huge-sel").isEmpty());
        assertTrue(store.find(workspace, "bomb-sel").isEmpty());

        SelectorDefinition valid = store.find(workspace, "valid-sel").orElseThrow();
        assertEquals("project", valid.source());
        assertEquals("TODO", valid.pattern());
    }

    private static String aliasBombYaml(String name) {
        StringBuilder sb = new StringBuilder();
        sb.append("name: ").append(name).append('\n');
        sb.append("a: &a [\"x\", \"x\", \"x\", \"x\"]\n");
        sb.append("b: &b [*a, *a, *a, *a]\n");
        sb.append("c: &c [*b, *b, *b, *b]\n");
        sb.append("d: &d [*c, *c, *c, *c]\n");
        sb.append("e: &e [*d, *d, *d, *d]\n");
        sb.append("f: [*e, *e, *e, *e, *e, *e]\n");
        sb.append("pattern: foo\n");
        sb.append("steps:\n  - id: s1\n    kind: command\n");
        return sb.toString();
    }

    private static String deeplyNestedYaml(int depth) {
        StringBuilder sb = new StringBuilder();
        sb.append("name: deep\n");
        sb.append("nested: ");
        sb.append("[".repeat(depth)).append("1").append("]".repeat(depth)).append('\n');
        sb.append("steps:\n  - id: s1\n    kind: command\n");
        return sb.toString();
    }
}
