package com.pilot.kit.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;

class PluginHostTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path repoRoot() {
        Path current = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        if (Files.isDirectory(current.resolve("examples"))) {
            return current;
        }
        return current.getParent();
    }

    @Test
    void dynamicallyLoadsCallsUnloadsAndReloadsNodeAndPythonPluginsWithoutRestart() throws Exception {
        Path root = repoRoot();
        Path tsManifest = root.resolve("examples/plugins/hello-ts/manifest.json");
        Path pyManifest = root.resolve("examples/plugins/hello-py/manifest.json");

        try (PluginHost host = new PluginHost(MAPPER,
            reqs -> reqs.stream().allMatch("ext.plugin_host@1"::equals) ? null : "不支持的契约", Set.of("read_only"))) {
            // 1. 加载 Node/TS 插件并调用
            PluginHost.LoadedPlugin ts = host.loadFromManifest(tsManifest, root);
            assertEquals("hello-ts", ts.getManifest().getId());
            assertEquals(2, ts.getTools().size());
            assertTrue(host.callTool("hello-ts", "hello_greet", Map.of("name", "Pilot")).contains("你好，Pilot"));
            assertEquals("lines=2 chars=5", host.callTool("hello-ts", "word_count", Map.of("text", "ab\ncd")));

            // 2. 在同一宿主内动态追加 Python 插件
            PluginHost.LoadedPlugin py = host.loadFromManifest(pyManifest, root);
            assertEquals("hello-py", py.getManifest().getId());
            assertEquals("count=3 sum=6", host.callTool("hello-py", "py_stats", Map.of("numbers", List.of(1, 2, 3))));

            // 3. 免重启卸载 hello-ts，hello-py 不受影响，之后可再次热加载 hello-ts
            assertTrue(host.unload("hello-ts"));
            assertFalse(host.loadedPluginIds().contains("hello-ts"));
            assertThrows(IllegalStateException.class,
                () -> host.callTool("hello-ts", "hello_greet", Map.of("name", "x")));
            assertEquals("count=2 sum=10", host.callTool("hello-py", "py_stats", Map.of("numbers", List.of(4, 6))));

            host.loadFromManifest(tsManifest, root);
            assertTrue(host.callTool("hello-ts", "hello_greet", Map.of("name", "热重载")).contains("热重载"));
        }
    }

    @Test
    void enforcesContractPermissionTimeoutAndCrashIsolation(@TempDir Path dir) throws Exception {
        Path crashScript = dir.resolve("crash.mjs");
        Files.writeString(crashScript, """
            import readline from 'node:readline';
            const rl = readline.createInterface({ input: process.stdin });
            rl.on('line', line => {
              const req = JSON.parse(line);
              if (req.method === 'plugin.describe') {
                process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: req.id, result: { tools: [
                  { name: 'boom', description: 'crash', readOnly: true },
                  { name: 'hang', description: 'hang', readOnly: true }
                ] } }) + '\\n');
              } else if (req.method === 'tool.call' && req.params.name === 'boom') {
                process.stderr.write('simulated fatal crash\\n');
                process.exit(2);
              }
            });
            """);

        try (PluginHost host =
            new PluginHost(MAPPER, reqs -> reqs.contains("ext.plugin_host@99") ? "版本不兼容" : null, Set.of("read_only"))) {
            // 1. 契约不兼容拒绝加载（不拉起子进程）
            PluginManifest badContract = new PluginManifest("bad-contract", "1.0.0", List.of("node", "-v"),
                List.of("ext.plugin_host@99"), List.of("read_only"), Map.of(), 5);
            assertThrows(IllegalStateException.class, () -> host.load(badContract, dir));

            // 2. 未授权权限拒绝加载
            PluginManifest badPerm = new PluginManifest("bad-perm", "1.0.0", List.of("node", "-v"),
                List.of("ext.plugin_host@1"), List.of("shell.exec"), Map.of(), 5);
            assertThrows(SecurityException.class, () -> host.load(badPerm, dir));

            // 3. 非法清单 id 拒绝构造
            assertThrows(IllegalArgumentException.class,
                () -> new PluginManifest("../evil", "1.0.0", List.of("node", "-v"), List.of(), List.of(), Map.of(), 5));

            // 4. 超时隔离 + 崩溃隔离（同时另一个健康插件继续可用）
            Path root = repoRoot();
            host.loadFromManifest(root.resolve("examples/plugins/hello-ts/manifest.json"), root);
            PluginManifest crashManifest =
                new PluginManifest("crash-demo", "1.0.0", List.of("node", crashScript.toString()),
                    List.of("ext.plugin_host@1"), List.of("read_only"), Map.of(), 1);
            host.load(crashManifest, dir);

            IllegalStateException timeoutErr =
                assertThrows(IllegalStateException.class, () -> host.callTool("crash-demo", "hang", Map.of()));
            assertTrue(timeoutErr.getMessage().contains("超时"));

            IllegalStateException crashErr =
                assertThrows(IllegalStateException.class, () -> host.callTool("crash-demo", "boom", Map.of()));
            assertTrue(crashErr.getMessage().contains("退出") || crashErr.getMessage().contains("crash"));

            // 宿主和其他健康插件毫发无损
            assertTrue(host.callTool("hello-ts", "hello_greet", Map.of("name", "依然存活")).contains("依然存活"));
        }
    }
}
