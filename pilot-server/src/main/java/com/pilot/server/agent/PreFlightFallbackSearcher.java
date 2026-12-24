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
 * 原生搜索不可用时，依次试 rg、git grep 和直接读文件。几种方式共用同一个截止时间。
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
        // 每个搜索词单独传给 -e，词里有空格或以短横线开头也按原文搜。
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.getText());
        }
        // 双横线后面只放搜索目录，没指定范围时从当前项目开始。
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
        // 一次把所有词交给 Git，按固定文字匹配，避免把代码符号当成正则。
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.getText());
        }
        if (base.getScope().isScoped()) {
            command.add("--");
            command.addAll(base.getScope().getTargetDirs());
        }
        // 搜索只需读仓库，不需要顺手刷新索引。
        ProcessBuilder builder = new ProcessBuilder(command).directory(base.getRoot().toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        return runLineSearchBatch(builder, base.getValidator(), 15L, anchors, hardDeadline, base.getState(),
            base.getScope());
    }

    /** 本机没有合适的搜索工具时直接遍历文件，几个目录共用同一份时间和数量限制。 */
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

    /** 区分没有命中和工具本身不可用，只有后者才需要换一种方式重搜。 */
    private static Map<String, AnchorHits> runLineSearchBatch(ProcessBuilder builder, PathValidator validator,
        long minBudgetMs, List<Anchor> anchors, long hardDeadline, ScanState state, WorkspaceScope scope) {
        long remainingMs = Math.max(minBudgetMs, TimeUnit.NANOSECONDS.toMillis(hardDeadline - System.nanoTime()));
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(builder,
                Duration.ofMillis(remainingMs), PreFlightModels.MAX_PROCESS_OUTPUT_BYTES);
            // 两个命令退出码为 1 都可能只是没搜到，不能当成启动失败。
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

    /** 把命令输出拆成文件名、行号和正文，再归到各自的搜索词下面。 */
    private static Map<String, AnchorHits> parseLineMatches(PathValidator validator, List<Anchor> anchors, String text,
        WorkspaceScope scope) {
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        for (String line : text.lines().toList()) {
            // 只按前两个冒号分段，源码正文也可能含有冒号。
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

    /** 外部命令返回的路径也要过一遍工作区检查，再记录命中位置。 */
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
        // 即使命中了用户原文，也不能把敏感文件的位置推荐给模型。
        String display = validator.display(resolved);
        if (PreFlightModels.isSensitivePath(display)) {
            return;
        }
        // 同一行可能包含不止一个搜索词，每个词在每个文件里只留最有用的一行。
        for (Anchor anchor : anchors) {
            if (!content.contains(anchor.getText())) continue;
            ContentHit hit = ContentHit.from(anchor, display, lineNo, content, false);
            Map<String, ContentHit> fileMap =
                hitsByAnchor.computeIfAbsent(anchor.getText(), ignored -> new LinkedHashMap<>());
            if (hit.betterThan(fileMap.get(display))) fileMap.put(display, hit);
        }
    }

    /** 按关键词统计命中的文件数，同一文件里出现多次不重复计数。 */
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

    /** 优先走用户指定的子目录，没有可用目录时才从根目录开始。 */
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

    /** 逐层找可读文本文件，碰到时间或数量上限就结束整次遍历。 */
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
                    // 不允许访问的目录整棵跳过，没必要再逐个检查里面的文件。
                    if (!dir.equals(root) && (attrs.isSymbolicLink()
                        || PreFlightModels.shouldSkipDirectory(dir.getFileName().toString())
                        || !validator.allowsDirectory(dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    // 一个目录里也可能有成千上万个文件，进目录时查一次时间不够。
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
                    // 涉及密钥等内容的文件连正文都不读。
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

    /** 先看整份文件里有哪些词有希望命中，再逐行找具体位置。 */
    private static void scanFallbackFile(Path file, String display, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        String content = readFallbackText(file, display);
        if (content == null) return;
        List<Anchor> matched = new ArrayList<>();
        for (Anchor anchor : anchors) {
            Map<String, ContentHit> existing = hitsByAnchor.get(anchor.getText());
            if (existing != null && existing.size() > PreFlightModels.maxFilesForAnchor(anchor)) continue;
            if (!content.contains(anchor.getText())) continue;
            matched.add(anchor);
        }
        if (!matched.isEmpty()) PreFlightModels.scanFileLinesForAnchors(display, content, matched, hitsByAnchor);
    }

    private static String readFallbackText(Path file, String display) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            return Texts.isBinary(bytes) ? null : new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("跳过不可读文件 {}: {}", display, e.getMessage());
            return null;
        }
    }
}
