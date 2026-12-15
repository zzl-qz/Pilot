package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.workspace.PathValidator;

/** 验证 IdeTextSearch 双模式等价性与 WorkspaceSymbolCache 驱逐/关闭生命周期安全。 */
class IdeNativeEquivalenceTest {
    @TempDir
    Path tempRoot;

    @Test
    void ideTextSearchMatchesStrictlyAcrossNativeOnAndOffForDotDirsMinifiedAndCjkColumns() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过双模式实测");

        Path ws = Files.createDirectories(tempRoot.resolve("ide-ws"));
        Files.createDirectories(ws.resolve("src"));
        Files.createDirectories(ws.resolve(".github"));
        Files.createDirectories(ws.resolve(".secret-dot"));
        Files.writeString(ws.resolve("src/App.java"), "// 中文注释\nString msg = \"你好 needleToken\";\n");
        Files.writeString(ws.resolve(".github/ci.yml"), "run: echo needleToken\n");
        Files.writeString(ws.resolve(".secret-dot/hidden.txt"), "needleToken\n");
        Files.writeString(ws.resolve("src/bundle.min.js"), "var a='needleToken';\n");
        Files.writeString(ws.resolve(".DS_Store"), "needleToken\n");

        PathValidator validator = new PathValidator(ws);
        try (WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor())) {
            var opts = new IdeTextSearch.SearchOptions(true, true, false, null, 50);
            var globOpts = new IdeTextSearch.SearchOptions(false, false, false, "App", 50);

            var onAll = IdeTextSearch.search(validator, cache, "needleToken", opts);
            var onGlob = IdeTextSearch.search(validator, cache, "needleToken", globOpts);

            String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
            System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
            PilotNativeLibrary.resetForTests();
            try {
                var offAll = IdeTextSearch.search(validator, cache, "needleToken", opts);
                var offGlob = IdeTextSearch.search(validator, cache, "needleToken", globOpts);

                assertEquals(offAll.totalMatches(), onAll.totalMatches(), "命中总数在双模式下必须一致");
                assertEquals(offAll.fileCount(), onAll.fileCount(), "命中文件数在双模式下必须一致");
                assertEquals(offAll.items().stream().map(IdeTextSearch.TextMatch::path).sorted().toList(),
                    onAll.items().stream().map(IdeTextSearch.TextMatch::path).sorted().toList(),
                    "隐藏点目录与压缩文件过滤在双模式下必须一致");
                assertFalse(onAll.items().stream().anyMatch(m -> m.path().contains(".secret-dot")));
                assertFalse(onAll.items().stream().anyMatch(m -> m.path().endsWith(".min.js")));
                assertTrue(onAll.items().stream().anyMatch(m -> m.path().equals(".github/ci.yml")));

                IdeTextSearch.TextMatch onCjk =
                    onAll.items().stream().filter(m -> m.path().equals("src/App.java")).findFirst().orElseThrow();
                IdeTextSearch.TextMatch offCjk =
                    offAll.items().stream().filter(m -> m.path().equals("src/App.java")).findFirst().orElseThrow();
                assertEquals(offCjk.column(), onCjk.column(), "含中文前缀时的字符列号在双模式下必须一致");
                assertEquals(offCjk.matchLength(), onCjk.matchLength());

                assertEquals(offGlob.totalMatches(), onGlob.totalMatches(), "子串文件掩码过滤在双模式下必须一致");
                assertEquals(1, onGlob.totalMatches());
                assertEquals("src/App.java", onGlob.items().getFirst().path());
            } finally {
                if (previous == null) {
                    System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
                } else {
                    System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, previous);
                }
                PilotNativeLibrary.resetForTests();
            }
        }
    }

    @Test
    void ideTextSearchFallsBackWhenHiddenDotDirFillsNativeLimit() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过双模式实测");

        Path ws = Files.createDirectories(tempRoot.resolve("ide-budget-ws"));
        Files.createDirectories(ws.resolve(".aaa-hidden"));
        Files.createDirectories(ws.resolve("src"));
        // 隐藏点目录字典序排在 src/ 之前且命中数远超 limit=5，会填满原生预算并触发 truncated=true
        Files.writeString(ws.resolve(".aaa-hidden/spam.txt"), "BUDGET_NEEDLE\n".repeat(25));
        Files.writeString(ws.resolve("src/Real.java"),
            "class Real {\n  String a = \"BUDGET_NEEDLE\";\n  String b = \"BUDGET_NEEDLE\";\n}\n");

        PathValidator validator = new PathValidator(ws);
        try (WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor())) {
            var opts = new IdeTextSearch.SearchOptions(true, true, false, null, 5);
            var onRes = IdeTextSearch.search(validator, cache, "BUDGET_NEEDLE", opts);

            String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
            System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
            PilotNativeLibrary.resetForTests();
            try {
                var offRes = IdeTextSearch.search(validator, cache, "BUDGET_NEEDLE", opts);
                assertEquals(2, onRes.totalMatches(), "隐藏点目录占满原生预算后必须回退并找全正常目录命中");
                assertEquals(offRes.totalMatches(), onRes.totalMatches());
                assertEquals(offRes.fileCount(), onRes.fileCount());
                assertEquals(offRes.truncated(), onRes.truncated());
                assertEquals(offRes.items().stream().map(IdeTextSearch.TextMatch::path).toList(),
                    onRes.items().stream().map(IdeTextSearch.TextMatch::path).toList());
            } finally {
                if (previous == null) {
                    System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
                } else {
                    System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, previous);
                }
                PilotNativeLibrary.resetForTests();
            }
        }
    }

    @Test
    void workspaceSymbolCacheEvictsLruEntriesAndClosesCleanly() throws Exception {
        try (WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor())) {
            for (int i = 0; i < 18; i++) {
                Path dir = Files.createDirectories(tempRoot.resolve("ws-" + i));
                Files.writeString(dir.resolve("A.java"), "class A" + i + " {}\n");
                var snap = cache.snapshot(new PathValidator(dir), false);
                assertEquals(1, snap.files().size());
            }
        }
    }
}
