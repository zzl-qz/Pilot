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
 * 用户给了完整路径就直接找，只写了文件名或类名时再查 Git 清单或遍历目录。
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

    /** 用户给了路径就先直接试，找不到时再用文件名或类名搜索。 */
    void locatePathAndStemAnchors(ScanContext base, List<Anchor> anchors, long startedNs) {
        // 能直接打开的路径在这里就处理完，剩下的分成文件名和类名两组。
        List<Anchor> unresolvedFileNames = new ArrayList<>();
        List<Anchor> stemAnchors = new ArrayList<>();
        for (Anchor anchor : anchors) {
            if (anchor.getKind() == AnchorKind.PATH && !tryResolveDirectPath(base, anchor)) {
                unresolvedFileNames.add(anchor);
                continue;
            }
            if (anchor.getKind() == AnchorKind.IDENTIFIER
                && PreFlightAnchorExtractor.looksLikeTypeStem(anchor.getText())) {
                stemAnchors.add(anchor);
            }
        }
        if ((unresolvedFileNames.isEmpty() && stemAnchors.isEmpty()) || System.nanoTime() >= base.getDeadline()) {
            return;
        }

        // 找文件名只用一部分时间，还要留时间查文件内容。
        long pathCapMs = Math.min(200L, Math.max(40L, softBudgetMs / 2));
        long pathDeadline = Math.min(base.getDeadline(), startedNs + TimeUnit.MILLISECONDS.toNanos(pathCapMs));
        scanFileNames(base.withDeadline(pathDeadline), unresolvedFileNames, stemAnchors);
    }

    /** 返回真表示这条路径已经处理过，不需要再按同名文件去猜。 */
    private boolean tryResolveDirectPath(ScanContext base, Anchor anchor) {
        try {
            PathValidator validator = base.getValidator();
            Path resolved = validator.resolve(anchor.getText());
            if (!Files.isRegularFile(resolved) || Files.isSymbolicLink(resolved) || !validator.allows(resolved)) {
                return false;
            }
            String display = validator.display(resolved);
            // 敏感文件和看过的文件同样算处理完，但不能加入推荐结果。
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

    /** 优先从 Git 的文件清单里找，拿不到清单时才逐层走目录。 */
    private void scanFileNames(ScanContext scan, List<Anchor> fileAnchors, List<Anchor> stemAnchors) {
        List<PreparedAnchor> preparedFiles = PreparedAnchor.prepare(fileAnchors);
        List<PreparedAnchor> preparedStems = PreparedAnchor.prepare(stemAnchors);
        if (allowRipgrep && Files.exists(scan.getRoot().resolve(".git"))
            && scanGitFileNames(scan, preparedFiles, preparedStems)) {
            return;
        }
        // 没有 Git 清单，遍历时同时限制耗时和文件数，避免扫完整个大仓库。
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
                    // 按走访过的文件计数，哪怕一个也匹配不上，到上限也得停。
                    if (System.nanoTime() > scan.getDeadline()) {
                        scan.getState().markTimedOut();
                        return FileVisitResult.TERMINATE;
                    }
                    if (++visited[0] > PATH_WALK_LIMIT) {
                        return FileVisitResult.TERMINATE;
                    }
                    // 链接、越界路径、敏感文件都只跳过当前这一项，继续找下一个。
                    if (attrs.isSymbolicLink() || !scan.getValidator().allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = scan.getValidator().display(file);
                    if (PreFlightModels.isSensitivePath(display) || scan.getExcluded().contains(display)) {
                        return FileVisitResult.CONTINUE;
                    }
                    FileMatch match =
                        matchFileAnchors(display, file.getFileName().toString(), preparedFiles, preparedStems);
                    if (match != null) recordFileMatch(display, match, scan.getState());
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

    /** 让 Git 同时列出已跟踪和刚新增的文件，忽略规则仍然生效。 */
    private boolean scanGitFileNames(ScanContext scan, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        long remainingMs = Math.max(15L, TimeUnit.NANOSECONDS.toMillis(scan.getDeadline() - System.nanoTime()));
        ProcessBuilder builder = new ProcessBuilder("git", "-c", "core.quotepath=false", "ls-files", "--cached",
            "--others", "--exclude-standard").directory(scan.getRoot().toFile());
        // 只读清单，不为了找文件顺带更新 Git 索引。
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(builder,
                Duration.ofMillis(remainingMs), PreFlightModels.MAX_PROCESS_OUTPUT_BYTES);
            if (captured.exitCode() != 0) {
                return false;
            }
            // Git 列出的路径可能已在工作区删除，交给下面再确认。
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

    /** 先比对文件名，再检查命中路径是否真的可读。 */
    private void recordCandidateRelativePath(ScanContext scan, String rawRelative, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        String relative = PreFlightModels.stripLeadingDotSlash(rawRelative.strip().replace('\\', '/'));
        if (relative.isEmpty()) {
            return;
        }
        // 有些线索带目录，有些只写文件名，两种都要准备。
        int slash = relative.lastIndexOf('/');
        String fileName = slash >= 0 ? relative.substring(slash + 1) : relative;
        FileMatch match = matchFileAnchors(relative, fileName, fileAnchors, stemAnchors);
        if (match == null) {
            return;
        }
        // 名字对得上也可能是链接、越界路径或已经删掉的文件。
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

    /** 完整路径、文件名和类名分别匹配，保留推荐这个文件的具体原因。 */
    private static FileMatch matchFileAnchors(String display, String fileName, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        String lowerDisplay = display.toLowerCase(Locale.ROOT);
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        String lowerStem = fileStem(lowerName);
        int score = 0;
        List<String> matchedReasons = new ArrayList<>();
        for (PreparedAnchor candidate : fileAnchors) {
            // 带目录的线索也可能是堆栈里截出的相对路径，允许只匹配路径末尾。
            boolean matched = candidate.isHasSlash()
                ? lowerDisplay.equals(candidate.getLower()) || lowerDisplay.endsWith("/" + candidate.getLower())
                : lowerName.equals(candidate.getLower());
            if (!matched) continue;
            score += candidate.getAnchor().getWeight();
            matchedReasons.add("文件名匹配 " + candidate.getAnchor().getText() + candidate.getAnchor().location());
        }
        // 用户只给了类名时，去掉扩展名再比较定义文件。
        for (PreparedAnchor candidate : stemAnchors) {
            if (!lowerStem.equals(candidate.getLower())) continue;
            score += TYPE_STEM_SCORE;
            matchedReasons.add("定义文件匹配 " + candidate.getAnchor().getText());
        }
        return matchedReasons.isEmpty() ? null : new FileMatch(score, matchedReasons);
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

        /** 同一组线索会和很多文件逐个比较，大小写和路径形式只需提前整理一次。 */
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
