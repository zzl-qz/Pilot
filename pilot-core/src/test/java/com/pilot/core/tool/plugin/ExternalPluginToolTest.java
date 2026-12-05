package com.pilot.core.tool.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.tool.Tool;
import com.pilot.kit.ext.PluginHost;
import com.pilot.kit.ext.PluginManifest;

import tools.jackson.databind.ObjectMapper;

class ExternalPluginToolTest {
    private static Path repoRoot() {
        Path current = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        return Files.isDirectory(current.resolve("examples")) ? current : current.getParent();
    }

    @Test
    void bridgesNodePluginIntoCoreToolRegistryAndChecksContracts() throws Exception {
        Path root = repoRoot();
        try (PluginHost host = ExternalPluginTool.createHost(new ObjectMapper(), Set.of("read_only"))) {
            host.loadFromManifest(root.resolve("examples/plugins/hello-ts/manifest.json"), root);
            List<Tool> tools = ExternalPluginTool.toolsOf(host);
            assertEquals(2, tools.size());

            Tool greet =
                tools.stream().filter(t -> t.name().equals("ext_hello_ts_hello_greet")).findFirst().orElseThrow();
            assertTrue(greet.readOnly());
            assertTrue(greet.execute(Map.of("name", "Core")).contains("你好，Core"));

            // 不满足核心契约时拒绝加载
            PluginManifest incompatible = new PluginManifest("future-plugin", "1.0.0", List.of("node", "-v"),
                List.of("ext.plugin_host@2"), List.of("read_only"), Map.of(), 5);
            assertThrows(IllegalStateException.class, () -> host.load(incompatible, root));
        }
    }
}
