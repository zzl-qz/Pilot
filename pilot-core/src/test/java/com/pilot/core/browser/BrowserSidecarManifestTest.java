package com.pilot.core.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * 校验 {@link PlaywrightBackend#SIDECAR_SUPPORT_FILES} 与 {@code browser-sidecar.mjs} 实际相对导入图完全一致，
 * 防止拆分或新增 sidecar 模块后漏配解包清单导致运行期 {@code ERR_MODULE_NOT_FOUND}。
 */
class BrowserSidecarManifestTest {
    private static final Pattern RELATIVE_IMPORT = Pattern.compile("(?:from|import)\\s+['\"]\\./([^'\"]+\\.mjs)['\"]");

    @Test
    void manifestCoversEntireSidecarImportGraph() throws IOException {
        Set<String> manifest = new LinkedHashSet<>(PlaywrightBackend.SIDECAR_SUPPORT_FILES);
        assertEquals(PlaywrightBackend.SIDECAR_SUPPORT_FILES.size(), manifest.size(), "SIDECAR_SUPPORT_FILES 存在重复条目");

        Set<String> visited = new LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        queue.add("browser-sidecar.mjs");

        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!visited.add(current)) {
                continue;
            }
            String source = readClasspathResource("/browser/" + current);
            Matcher matcher = RELATIVE_IMPORT.matcher(source);
            while (matcher.find()) {
                String imported = matcher.group(1);
                if (!visited.contains(imported)) {
                    queue.add(imported);
                }
            }
        }

        visited.remove("browser-sidecar.mjs");
        for (String imported : visited) {
            assertTrue(manifest.contains(imported),
                "browser-sidecar.mjs 依赖了 " + imported + "，但未登记在 PlaywrightBackend.SIDECAR_SUPPORT_FILES");
        }
        for (String listed : manifest) {
            readClasspathResource("/browser/" + listed);
        }
    }

    private static String readClasspathResource(String resourcePath) throws IOException {
        try (InputStream in = PlaywrightBackend.class.getResourceAsStream(resourcePath)) {
            assertNotNull(in, "缺少 classpath 资源：" + resourcePath);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
