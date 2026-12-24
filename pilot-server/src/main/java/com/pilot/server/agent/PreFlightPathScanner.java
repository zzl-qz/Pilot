package com.pilot.server.agent;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.PreFlightModels.Anchor;
import com.pilot.server.agent.PreFlightModels.AnchorKind;
import com.pilot.server.agent.PreFlightModels.ScanContext;
import com.pilot.server.agent.PreFlightModels.ScanState;

import lombok.Getter;

/**
 * Pre-flight 路径与类型定义文件名扫描器：优先直连解析显式路径，未解析项回退 git ls-files 或有界目录遍历。
 */
class PreFlightPathScanner {

    private static final int PATH_WALK_LIMIT = 3_000; // 纯 Java 文件名遍历上限
    private static final int TYPE_STEM_SCORE = 90; // 类型定义文件精确同名得分

    private final boolean allowRipgrep; // 是否允许调用外部高速命令（含 git ls-files）
    private final long softBudgetMs; // 软预算时长（用于计算路径扫描封顶耗时）

    PreFlightPathScanner(boolean allowRipgrep, long softBudgetMs) {
        this.allowRipgrep = allowRipgrep;
        this.softBudgetMs = softBudgetMs;
    }

    void locatePathAndStemAnchors(ScanContext base, List<Anchor> anchors, long startedNs) {
        // 1. 优先尝试直接解析显式路径，同时收集待按文件名匹配的未解析路径与类型 stem 锚点
        List<Anchor> unresolvedFileNames = new ArrayList<>();
        List<Anchor> stemAnchors = new ArrayList<>();
        for (Anchor anchor : anchors) {
            if (anchor.getKind() == AnchorKind.PATH) {
                if (!tryResolveDirectPath(base, anchor)) {
                    unresolvedFileNames.add(anchor);
                }
            } else if (anchor.getKind() == AnchorKind.IDENTIFIER
                && PreFlightAnchorExtractor.looksLikeTypeStem(anchor.getText())) {
                stemAnchors.add(anchor);
            }
        }
        if ((unresolvedFileNames.isEmpty() && stemAnchors.isEmpty()) || System.nanoTime() >= base.getDeadline()) {
            return;
        }

        // 2. 在受限路径预算内扫描文件名索引（git ls-files 优先，失败则回退有界 walkFileTree）
        long pathCapMs = Math.min(200L, Math.max(40L, softBudgetMs / 2));
        long pathDeadline = Math.min(base.getDeadline(), startedNs + TimeUnit.MILLISECONDS.toNanos(pathCapMs));
        scanFileNames(base.withDeadline(pathDeadline), unresolvedFileNames, stemAnchors);
    }

    private boolean tryResolveDirectPath(ScanContext base, Anchor anchor) {
        try {
            PathValidator validator = base.getValidator();
            Path resolved = validator.resolve(anchor.getText());
            if (!Files.isRegularFile(resolved) || Files.isSymbolicLink(resolved) || !validator.allows(resolved)) {
                return false;
            }
            String display = validator.display(resolved);
            if (PreFlightModels.isSensitivePath(display) || base.getExcluded().contains(display)) {
                return true;
            }
            base.getState().markStrongAnchorMatched();
            base.getState().getScores().merge(display, PreFlightModels.TIER_PATH, Integer::sum);
            base.getState().getReasons().computeIfAbsent(display, ignored -> new LinkedHashSet<>())
                .add("路径精确匹配" + anchor.location());
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void scanFileNames(ScanContext scan, List<Anchor> fileAnchors, List<Anchor> stemAnchors) {
        List<PreparedAnchor> preparedFiles = PreparedAnchor.prepare(fileAnchors);
        List<PreparedAnchor> preparedStems = PreparedAnchor.prepare(stemAnchors);
        if (allowRipgrep && Files.exists(scan.getRoot().resolve(".git"))
            && scanGitFileNames(scan, preparedFiles, preparedStems)) {
            return;
        }
        int[] visited = {0};
        try {
            Files.walkFileTree(scan.getRoot(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (System.nanoTime() > scan.getDeadline()) {
                        scan.getState().markTimedOut();
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(scan.getRoot())
                        && (attrs.isSymbolicLink() || PreFlightModels.shouldSkipDirectory(dir.getFileName().toString())
                            || !scan.getValidator().allowsDirectory(dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (System.nanoTime() > scan.getDeadline()) {
                        scan.getState().markTimedOut();
                        return FileVisitResult.TERMINATE;
                    }
                    if (++visited[0] > PATH_WALK_LIMIT) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() || !scan.getValidator().allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = scan.getValidator().display(file);
                    if (!PreFlightModels.isSensitivePath(display) && !scan.getExcluded().contains(display)) {
                        FileMatch match =
                            matchFileAnchors(display, file.getFileName().toString(), preparedFiles, preparedStems);
                        if (match != null) {
                            recordFileMatch(display, match, scan.getState());
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // 扫描失败静默降级
        }
    }

    private boolean scanGitFileNames(ScanContext scan, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        long remainingMs = Math.max(15L, TimeUnit.NANOSECONDS.toMillis(scan.getDeadline() - System.nanoTime()));
        ProcessBuilder builder = new ProcessBuilder("git", "-c", "core.quotepath=false", "ls-files", "--cached",
            "--others", "--exclude-standard").directory(scan.getRoot().toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(builder,
                Duration.ofMillis(remainingMs), PreFlightModels.MAX_PROCESS_OUTPUT_BYTES);
            if (captured.exitCode() != 0) {
                return false;
            }
            for (String rawLine : captured.output().lines().toList()) {
                recordCandidateRelativePath(scan, rawLine, fileAnchors, stemAnchors);
            }
            return true;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException e) {
            scan.getState().markTimedOut();
            return false;
        }
    }

    private void recordCandidateRelativePath(ScanContext scan, String rawRelative, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        String relative = PreFlightModels.stripLeadingDotSlash(rawRelative.strip().replace('\\', '/'));
        if (relative.isEmpty()) {
            return;
        }
        int slash = relative.lastIndexOf('/');
        String fileName = slash >= 0 ? relative.substring(slash + 1) : relative;
        FileMatch match = matchFileAnchors(relative, fileName, fileAnchors, stemAnchors);
        if (match == null) {
            return;
        }
        Path resolved;
        try {
            resolved = scan.getValidator().resolve(relative);
            if (!scan.getValidator().allows(resolved) || Files.isSymbolicLink(resolved)
                || !Files.isRegularFile(resolved)) {
                return;
            }
        } catch (RuntimeException invalid) {
            return;
        }
        String display = scan.getValidator().display(resolved);
        if (!PreFlightModels.isSensitivePath(display) && !scan.getExcluded().contains(display)) {
            recordFileMatch(display, match, scan.getState());
        }
    }

    private static FileMatch matchFileAnchors(String display, String fileName, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        String lowerDisplay = display.toLowerCase(Locale.ROOT);
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        String lowerStem = fileStem(lowerName);
        int score = 0;
        List<String> matchedReasons = null;
        for (PreparedAnchor candidate : fileAnchors) {
            boolean matched = candidate.isHasSlash()
                ? lowerDisplay.equals(candidate.getLower()) || lowerDisplay.endsWith("/" + candidate.getLower())
                : lowerName.equals(candidate.getLower());
            if (matched) {
                score += candidate.getAnchor().getWeight();
                if (matchedReasons == null) {
                    matchedReasons = new ArrayList<>(2);
                }
                matchedReasons.add("文件名匹配 " + candidate.getAnchor().getText() + candidate.getAnchor().location());
            }
        }
        for (PreparedAnchor candidate : stemAnchors) {
            if (lowerStem.equals(candidate.getLower())) {
                score += TYPE_STEM_SCORE;
                if (matchedReasons == null) {
                    matchedReasons = new ArrayList<>(2);
                }
                matchedReasons.add("定义文件匹配 " + candidate.getAnchor().getText());
            }
        }
        return matchedReasons == null ? null : new FileMatch(score, matchedReasons);
    }

    private static void recordFileMatch(String display, FileMatch match, ScanState state) {
        state.markStrongAnchorMatched();
        state.getScores().merge(display, match.getScore(), Integer::sum);
        state.getReasons().computeIfAbsent(display, ignored -> new LinkedHashSet<>()).addAll(match.getReasons());
    }

    private static String fileStem(String lowerFileName) {
        int dot = lowerFileName.lastIndexOf('.');
        return dot > 0 ? lowerFileName.substring(0, dot) : lowerFileName;
    }

    @Getter
    private static class PreparedAnchor {

        private final Anchor anchor; // 原始锚点对象
        private final String lower; // 预转小写的锚点文本
        private final boolean hasSlash; // 是否包含路径分隔符

        private PreparedAnchor(Anchor anchor, String lower, boolean hasSlash) {
            this.anchor = anchor;
            this.lower = lower;
            this.hasSlash = hasSlash;
        }

        static List<PreparedAnchor> prepare(List<Anchor> anchors) {
            return anchors.stream().map(a -> {
                String lower = a.getText().toLowerCase(Locale.ROOT);
                return new PreparedAnchor(a, lower, lower.contains("/"));
            }).toList();
        }
    }

    @Getter
    private static class FileMatch {

        private final int score; // 文件名/定义名匹配得分
        private final List<String> reasons; // 对应命中理由列表

        private FileMatch(int score, List<String> reasons) {
            this.score = score;
            this.reasons = reasons;
        }
    }
}
