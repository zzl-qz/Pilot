package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.PreFlightModels.Anchor;
import com.pilot.server.agent.PreFlightModels.AnchorHits;
import com.pilot.server.agent.PreFlightModels.ContentHit;
import com.pilot.server.agent.PreFlightModels.ScanContext;
import com.pilot.server.agent.PreFlightModels.ScanState;
import com.pilot.server.agent.PreFlightModels.WorkspaceScope;

import lombok.extern.slf4j.Slf4j;

/**
 * Pre-flight 回退内容检索器：依次支持单进程 rg 批搜、git grep 批搜与纯 Java 有界目录遍历。
 */
@Slf4j
final class PreFlightFallbackSearcher {

    private static final int CONTENT_WALK_LIMIT = 1_500; // 纯 Java 内容回退遍历文件数上限

    private PreFlightFallbackSearcher() {
    }

    /** 单进程调用 rg -F -e 批量检索全部内容锚点，避免 Windows 多次 CreateProcess 开销。 */
    static Map<String, AnchorHits> runRipgrepBatch(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        ArrayList<String> command = new ArrayList<>(List.of("rg", "--fixed-strings", "--line-number", "--no-heading",
            "--color", "never", "--no-messages", "--with-filename", "--max-count", "25"));
        for (String skipped : SearchTool.SKIPPED_DIRECTORIES) {
            command.add("--glob");
            command.add("!" + skipped + "/**");
        }
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.getText());
        }
        command.add("--");
        if (base.getScope().isScoped()) {
            command.addAll(base.getScope().getTargetDirs());
        } else {
            command.add(".");
        }
        return runLineSearchBatch(new ProcessBuilder(command).directory(base.getRoot().toFile()), base.getValidator(),
            10L, anchors, hardDeadline, base.getState(), base.getScope());
    }

    /** 无 rg 时的 git 仓库高速回落：单进程 git grep -n -F -I，跨平台自动跳过二进制与忽略目录。 */
    static Map<String, AnchorHits> runGitGrepBatch(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        ArrayList<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotepath=false", "--no-pager", "grep", "--no-color", "-n", "-F", "-I"));
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.getText());
        }
        if (base.getScope().isScoped()) {
            command.add("--");
            command.addAll(base.getScope().getTargetDirs());
        }
        ProcessBuilder builder = new ProcessBuilder(command).directory(base.getRoot().toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        return runLineSearchBatch(builder, base.getValidator(), 15L, anchors, hardDeadline, base.getState(),
            base.getScope());
    }

    static Map<String, AnchorHits> fallbackContentScan(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        int[] visited = {0};
        for (Path walkRoot : resolveWalkRoots(base)) {
            if (System.nanoTime() > hardDeadline || visited[0] > CONTENT_WALK_LIMIT) {
                break;
            }
            walkFallbackTree(walkRoot, base.getValidator(), anchors, hardDeadline, base.getState(), hitsByAnchor,
                visited);
        }
        return wrapExactHits(hitsByAnchor, base.getScope());
    }

    private static Map<String, AnchorHits> runLineSearchBatch(ProcessBuilder builder, PathValidator validator,
        long minBudgetMs, List<Anchor> anchors, long hardDeadline, ScanState state, WorkspaceScope scope) {
        long remainingMs = Math.max(minBudgetMs, TimeUnit.NANOSECONDS.toMillis(hardDeadline - System.nanoTime()));
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(builder,
                Duration.ofMillis(remainingMs), PreFlightModels.MAX_PROCESS_OUTPUT_BYTES);
            if (captured.exitCode() < 0 || captured.exitCode() > 1) {
                return null;
            }
            return parseLineMatches(validator, anchors, captured.output(), scope);
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        } catch (TimeoutException e) {
            state.markTimedOut();
            return Map.of();
        }
    }

    private static Map<String, AnchorHits> parseLineMatches(PathValidator validator, List<Anchor> anchors, String text,
        WorkspaceScope scope) {
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        for (String line : text.lines().toList()) {
            int first = line.indexOf(':');
            int second = first < 0 ? -1 : line.indexOf(':', first + 1);
            if (second < 0) {
                continue;
            }
            String rawFile = PreFlightModels.stripLeadingDotSlash(line.substring(0, first).replace('\\', '/'));
            int lineNo;
            try {
                lineNo = Integer.parseInt(line.substring(first + 1, second));
            } catch (NumberFormatException ignored) {
                continue;
            }
            recordLineMatch(validator, anchors, hitsByAnchor, rawFile, lineNo, line.substring(second + 1));
        }
        return wrapExactHits(hitsByAnchor, scope);
    }

    private static void recordLineMatch(PathValidator validator, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor, String rawFile, int lineNo, String content) {
        Path resolved;
        try {
            resolved = validator.resolve(rawFile);
            if (!validator.allows(resolved) || Files.isSymbolicLink(resolved)) {
                return;
            }
        } catch (RuntimeException invalid) {
            return;
        }
        String display = validator.display(resolved);
        if (PreFlightModels.isSensitivePath(display)) {
            return;
        }
        for (Anchor anchor : anchors) {
            if (content.contains(anchor.getText())) {
                ContentHit hit = ContentHit.from(anchor, display, lineNo, content, false);
                Map<String, ContentHit> fileMap =
                    hitsByAnchor.computeIfAbsent(anchor.getText(), ignored -> new LinkedHashMap<>());
                if (hit.betterThan(fileMap.get(display))) {
                    fileMap.put(display, hit);
                }
            }
        }
    }

    private static Map<String, AnchorHits> wrapExactHits(Map<String, Map<String, ContentHit>> rawHits,
        WorkspaceScope scope) {
        Map<String, AnchorHits> wrapped = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, ContentHit>> entry : rawHits.entrySet()) {
            Map<String, ContentHit> files = entry.getValue();
            int df = PreFlightModels.effectiveDocumentFrequency(files.keySet(), scope);
            wrapped.put(entry.getKey(), new AnchorHits(df, files));
        }
        return wrapped;
    }

    private static List<Path> resolveWalkRoots(ScanContext base) {
        if (!base.getScope().isScoped()) {
            return List.of(base.getRoot());
        }
        List<Path> dirs = new ArrayList<>();
        for (String rel : base.getScope().getTargetDirs()) {
            Path resolved = base.getRoot().resolve(rel).normalize();
            if (resolved.startsWith(base.getRoot()) && Files.isDirectory(resolved)) {
                dirs.add(resolved);
            }
        }
        return dirs.isEmpty() ? List.of(base.getRoot()) : dirs;
    }

    private static void walkFallbackTree(Path root, PathValidator validator, List<Anchor> anchors, long hardDeadline,
        ScanState state, Map<String, Map<String, ContentHit>> hitsByAnchor, int[] visited) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (System.nanoTime() > hardDeadline) {
                        state.markTimedOut();
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root) && (attrs.isSymbolicLink()
                        || PreFlightModels.shouldSkipDirectory(dir.getFileName().toString())
                        || !validator.allowsDirectory(dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (System.nanoTime() > hardDeadline) {
                        state.markTimedOut();
                        return FileVisitResult.TERMINATE;
                    }
                    if (++visited[0] > CONTENT_WALK_LIMIT) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() || attrs.size() > PreFlightModels.MAX_SCAN_FILE_BYTES
                        || !validator.allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = validator.display(file);
                    if (!PreFlightModels.isSensitivePath(display)) {
                        scanFallbackFile(file, display, anchors, hitsByAnchor);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("回退扫描中断: {}", e.getMessage());
        }
    }

    private static void scanFallbackFile(Path file, String display, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return;
            }
            String content = new String(bytes, StandardCharsets.UTF_8);
            List<Anchor> matched = null;
            for (Anchor anchor : anchors) {
                Map<String, ContentHit> existing = hitsByAnchor.get(anchor.getText());
                if (existing != null && existing.size() > PreFlightModels.maxFilesForAnchor(anchor)) {
                    continue;
                }
                if (content.contains(anchor.getText())) {
                    if (matched == null) {
                        matched = new ArrayList<>(anchors.size());
                    }
                    matched.add(anchor);
                }
            }
            if (matched != null) {
                PreFlightModels.scanFileLinesForAnchors(display, content, matched, hitsByAnchor);
            }
        } catch (IOException e) {
            log.debug("跳过不可读文件 {}: {}", display, e.getMessage());
        }
    }
}
