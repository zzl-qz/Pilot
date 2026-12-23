package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;
import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;
import com.pilot.server.ide.WorkspaceSymbolCache.FileEntry;

class WorkspaceSymbolCacheTest {

    @TempDir
    Path workspace;

    @Test
    void reusesSnapshotWithinTtlAndRefreshesOnExpiryOrExplicitInvalidate() throws Exception {
        Path stable = Files.writeString(workspace.resolve("Stable.java"), "public class Stable {}\n");
        Path mutable = Files.writeString(workspace.resolve("Alpha.java"), "public class Alpha {}\n");

        AtomicLong clock = new AtomicLong(10_000L);
        WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor(), 3_000L, clock::get);
        PathValidator validator = new PathValidator(workspace);

        // 1. 首次仅文件枚举 -> walkCount=1, parseCount=0
        WorkspaceSymbolCache.Snapshot filesFirst = cache.snapshot(validator, false);
        assertEquals(2, filesFirst.files().size());
        assertEquals(1L, cache.walkCount(workspace));
        assertEquals(0L, cache.parseCount(workspace));

        // 2. TTL 内再次仅文件枚举 -> 直接命中缓存，零 walkFileTree
        clock.addAndGet(500L);
        WorkspaceSymbolCache.Snapshot filesSecond = cache.snapshot(validator, false);
        assertEquals(2, filesSecond.files().size());
        assertEquals(1L, cache.walkCount(workspace));

        // 3. TTL 内升级为 includeSymbols=true -> 需要扫描并解析符号（walkCount=2, parseCount=2）
        WorkspaceSymbolCache.Snapshot symbolsFirst = cache.snapshot(validator, true);
        assertEquals(2, symbolsFirst.files().size());
        assertEquals(2L, cache.walkCount(workspace));
        assertEquals(2L, cache.parseCount(workspace));

        // 4. symbolsSnapshot 同时满足后续 includeSymbols=true 与 includeSymbols=false（walkCount 保持 2）
        clock.addAndGet(1_000L);
        assertEquals(2, cache.snapshot(validator, true).files().size());
        assertEquals(2, cache.snapshot(validator, false).files().size());
        assertEquals(2L, cache.walkCount(workspace));

        // 5. TTL 内新建文件并调用显式 invalidate -> 立刻可见，且未修改的 Stable/Alpha 仍命中增量解析缓存
        Path created = Files.writeString(workspace.resolve("Gamma.java"), "public class Gamma {}\n");
        assertTrue(Files.exists(created));
        cache.invalidate(workspace);
        WorkspaceSymbolCache.Snapshot afterInvalidate = cache.snapshot(validator, true);
        assertEquals(3, afterInvalidate.files().size());
        assertEquals(3L, cache.walkCount(workspace));
        assertEquals(3L, cache.parseCount(workspace), "仅新增的 Gamma.java 需要解析，Stable/Alpha 复用单文件缓存");

        // 6. TTL 过期后外部修改 mutable 与删除 created -> 自动刷新并仅重解析被修改文件
        Files.writeString(mutable, "public class AlphaRenamed { void run() {} }\n");
        Files.setLastModifiedTime(mutable, FileTime.from(Instant.now().plusSeconds(5)));
        Files.delete(created);
        // TTL 未过期前仍命中旧快照
        assertEquals(3, cache.snapshot(validator, true).files().size());
        assertEquals(3L, cache.walkCount(workspace));

        clock.addAndGet(3_001L);
        WorkspaceSymbolCache.Snapshot afterExpiry = cache.snapshot(validator, true);
        assertEquals(2, afterExpiry.files().size());
        assertEquals(4L, cache.walkCount(workspace));
        assertEquals(4L, cache.parseCount(workspace), "Stable.java 未变动不重复解析，仅重新解析 Alpha.java");
        FileTime stableMtime = Files.getLastModifiedTime(stable);
        assertTrue(afterExpiry.files().stream()
            .anyMatch(f -> f.path().equals("Stable.java") && f.mtime().equals(stableMtime)));
        assertTrue(afterExpiry.files().stream().flatMap(f -> f.symbols().stream())
            .anyMatch(s -> "AlphaRenamed".equals(s.name())));
    }

    @Test
    void enforcesSensitiveFileGuardAndRefreshesImmediatelyWhenPilotignoreChanges() throws Exception {
        Files.writeString(workspace.resolve("PublicService.java"), "public class PublicService {}\n");
        Files.writeString(workspace.resolve(".env"), "API_KEY=secret\n");
        Files.writeString(workspace.resolve("cert.pem"), "PRIVATE KEY");
        Path vaultDir = Files.createDirectories(workspace.resolve("private_vault"));
        Files.writeString(vaultDir.resolve("Vault.java"), "public class Vault {}\n");
        Path hiddenFile = Files.writeString(workspace.resolve("Hidden.java"), "public class Hidden {}\n");
        Path pilotignore = Files.writeString(workspace.resolve(".pilotignore"), "private_vault/\n");

        AtomicLong clock = new AtomicLong(50_000L);
        WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor(), 3_000L, clock::get);
        PathValidator validator = new PathValidator(workspace);

        WorkspaceSymbolCache.Snapshot first = cache.snapshot(validator, true);
        List<String> firstPaths = first.files().stream().map(WorkspaceSymbolCache.FileEntry::path).toList();
        assertTrue(firstPaths.contains("PublicService.java"));
        assertTrue(firstPaths.contains("Hidden.java"));
        assertFalse(firstPaths.contains(".env"), "内置敏感文件 .env 不得进入工作区符号快照");
        assertFalse(firstPaths.contains("cert.pem"), "内置敏感密钥 *.pem 不得进入工作区符号快照");
        assertFalse(firstPaths.stream().anyMatch(p -> p.contains("private_vault")), "被 .pilotignore 排除的目录不得进入快照");
        assertEquals(1L, cache.walkCount(workspace));

        // 即使在 3 秒 TTL 内，只要 .pilotignore 内容变更，下一次 snapshot 立即失效重扫
        clock.addAndGet(100L);
        Files.writeString(pilotignore, "private_vault/\nHidden.java\n!.env\n");
        Files.setLastModifiedTime(pilotignore, FileTime.from(Instant.now().plusSeconds(10)));

        WorkspaceSymbolCache.Snapshot second = cache.snapshot(validator, true);
        List<String> secondPaths = second.files().stream().map(WorkspaceSymbolCache.FileEntry::path).toList();
        assertEquals(2L, cache.walkCount(workspace), ".pilotignore 变更必须触发即时刷新");
        assertTrue(secondPaths.contains("PublicService.java"));
        assertFalse(secondPaths.contains("Hidden.java"), "新增排除规则 Hidden.java 应立即生效");
        assertFalse(secondPaths.contains(".env"), "否定规则 !.env 不得绕过内置 SensitiveFileGuard");
        assertTrue(Files.exists(hiddenFile));
    }

    @Test
    void remainsThreadSafeUnderConcurrentSnapshotsAndInvalidations() throws Exception {
        for (int i = 0; i < 8; i++) {
            Files.writeString(workspace.resolve("Service" + i + ".java"), "public class Service" + i + " {}\n");
        }
        WorkspaceSymbolCache cache = new WorkspaceSymbolCache(new MultiLanguageSymbolExtractor());
        PathValidator validator = new PathValidator(workspace);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < 6; t++) {
                final int worker = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    int total = 0;
                    for (int iter = 0; iter < 15; iter++) {
                        if (worker % 3 == 0 && iter % 3 == 0) {
                            cache.invalidate(workspace);
                        }
                        WorkspaceSymbolCache.Snapshot snap = cache.snapshot(validator, (worker + iter) % 2 == 0);
                        total += snap.files().size();
                    }
                    return total;
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                assertEquals(8 * 15, future.get());
            }
        }
    }

    @Test
    void extractsSupplementalFallbackLanguagesAndAppliesWatcherDeltaSafely() throws Exception {
        // 1. 验证兜底语言提取器覆盖 Kotlin、C++、Markdown（跳过代码块）、YAML 与 TOML
        List<ExtractedSymbol> kt = SymbolExtractorFallbackLanguages.extract("kt", "src/App.kt",
            List.of("data class User(val id: String)", "suspend fun loadUser() {}"));
        assertTrue(kt.stream().anyMatch(s -> "User".equals(s.name()) && "class".equals(s.kind())));
        assertTrue(kt.stream().anyMatch(s -> "loadUser".equals(s.name()) && "function".equals(s.kind())));

        List<ExtractedSymbol> cpp =
            SymbolExtractorFallbackLanguages.extract("cpp", "src/core.cpp", List.of("struct Engine {", "};"));
        assertTrue(cpp.stream().anyMatch(s -> "Engine".equals(s.name()) && "struct".equals(s.kind())));

        List<ExtractedSymbol> md = SymbolExtractorFallbackLanguages.extract("md", "README.md",
            List.of("# Overview", "```", "# InsideFence", "```", "## Usage"));
        assertEquals(List.of("Overview", "Usage"), md.stream().map(ExtractedSymbol::name).toList());

        List<ExtractedSymbol> yaml =
            SymbolExtractorFallbackLanguages.extract("yml", "config.yml", List.of("server:", "  port: 8080"));
        assertEquals(List.of("server"), yaml.stream().map(ExtractedSymbol::name).toList());

        List<ExtractedSymbol> toml = SymbolExtractorFallbackLanguages.extract("toml", "Cargo.toml",
            List.of("[package]", "name = \"pilot\""));
        assertTrue(toml.stream().anyMatch(s -> "[package]".equals(s.name()) && "section".equals(s.kind())));
        assertTrue(toml.stream().anyMatch(s -> "name".equals(s.name()) && "[package]".equals(s.containerName())));

        // 2. 验证扫描器增量合并：新增/删除、跳过噪音目录，以及遇到 .pilotignore 返回 false 触发全量重扫
        Path srcDir = Files.createDirectories(workspace.resolve("src"));
        Path added = Files.writeString(srcDir.resolve("Delta.java"), "public class Delta {}\n");
        PathValidator validator = new PathValidator(workspace);
        WorkspaceSymbolScanner scanner = new WorkspaceSymbolScanner(new MultiLanguageSymbolExtractor());
        Map<String, FileEntry> files = new HashMap<>();
        AtomicLong parses = new AtomicLong();

        assertTrue(scanner.applyWatcherDelta(validator, files, parses, true,
            List.of("src/Delta.java", "node_modules/ignored.js", ".DS_Store")));
        assertTrue(files.containsKey("src/Delta.java"));
        assertFalse(files.containsKey("node_modules/ignored.js"));
        assertEquals(1L, parses.get());

        Files.delete(added);
        assertTrue(scanner.applyWatcherDelta(validator, files, parses, true, List.of("src/Delta.java")));
        assertFalse(files.containsKey("src/Delta.java"));

        assertFalse(scanner.applyWatcherDelta(validator, files, parses, false, List.of(".pilotignore")));
    }
}
