package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;

import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.PreFlightModels.Anchor;
import com.pilot.server.agent.PreFlightModels.AnchorHits;
import com.pilot.server.agent.PreFlightModels.ContentHit;
import com.pilot.server.agent.PreFlightModels.ScanContext;
import com.pilot.server.agent.PreFlightModels.WorkspaceScope;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 两阶段 Rust 原生进程内检索器：
 * Stage 1 通过有界虚拟线程批次获取无截断 DF 并剔除高频泛词；
 * Stage 2 仅对初筛 Top 15 候选文件扫描匹配行与结构化上下文，消除大 OR 正则截断悬崖。
 */
@Slf4j
class PreFlightNativeSearcher {

    static final Function<PilotNativeSearch.FilesSearchSpec,
        Optional<List<PilotNativeSearch.FileCount>>> DEFAULT_NATIVE_FILE_SEARCHER = PilotNativeSearch::searchFiles;

    private static final int MAX_STAGE1_NATIVE_ANCHORS = PreFlightLocator.MAX_ANCHORS; // Stage1 最大并发锚点批数
    private static final int MAX_STAGE2_CANDIDATE_FILES = 15; // Stage2 细扫候选文件数上限

    private final Function<PilotNativeSearch.FilesSearchSpec,
        Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher; // 可替换原生检索函数（便于单测注入）

    PreFlightNativeSearcher(
        Function<PilotNativeSearch.FilesSearchSpec, Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher) {
        this.nativeFileSearcher = nativeFileSearcher == null ? DEFAULT_NATIVE_FILE_SEARCHER : nativeFileSearcher;
    }

    boolean isNativeSearchAvailable() {
        return nativeFileSearcher != DEFAULT_NATIVE_FILE_SEARCHER || PilotNativeLibrary.isAvailable();
    }

    Map<String, AnchorHits> search(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        if (anchors.isEmpty()) {
            return Map.of();
        }
        // 带 AgentScope 限制时走回退检索，避免原生遍历越界扫描
        if (base.getValidator().scope() != null) {
            return null;
        }

        // 1. Stage 1：有界虚拟线程并发获取各锚点精确 DF，过滤超过 DF 上限的高频泛词
        List<Anchor> stage1Anchors =
            anchors.size() <= MAX_STAGE1_NATIVE_ANCHORS ? anchors : anchors.subList(0, MAX_STAGE1_NATIVE_ANCHORS);
        AtomicReferenceArray<Stage1Outcome> outcomes = runStage1ParallelBatch(base, stage1Anchors);
        if (outcomes == null) {
            return Map.of();
        }
        Map<Anchor, Set<String>> filesByAnchor = new LinkedHashMap<>();
        Map<Anchor, Integer> dfByAnchor = new LinkedHashMap<>();
        boolean nativeSucceeded = false;
        boolean nativeFailed = false;
        for (int i = 0; i < stage1Anchors.size(); i++) {
            Stage1Outcome outcome = outcomes.get(i);
            if (outcome == null) {
                continue;
            }
            if (!outcome.isAvailable()) {
                nativeFailed = true;
                continue;
            }
            nativeSucceeded = true;
            Anchor anchor = stage1Anchors.get(i);
            if (!outcome.getMatched().isEmpty() && outcome.getDf() <= PreFlightModels.maxFilesForAnchor(anchor)) {
                filesByAnchor.put(anchor, outcome.getMatched());
                dfByAnchor.put(anchor, outcome.getDf());
            }
        }
        if (!nativeSucceeded && nativeFailed) {
            return null;
        }
        if (filesByAnchor.isEmpty()) {
            return Map.of();
        }

        // 2. Stage 2：仅对粗排 Top 15 文件做行级结构化匹配扫描
        return scanStage2Candidates(base, filesByAnchor, dfByAnchor, hardDeadline);
    }

    private AtomicReferenceArray<Stage1Outcome> runStage1ParallelBatch(ScanContext base, List<Anchor> stage1Anchors) {
        int count = stage1Anchors.size();
        long softDeadline = base.getDeadline();
        if (System.nanoTime() >= softDeadline) {
            base.getState().markTimedOut();
            return new AtomicReferenceArray<>(count);
        }
        int concurrency = Math.min(count, PreFlightLocator.STAGE1_NATIVE_CONCURRENCY);
        AtomicReferenceArray<Stage1Outcome> outcomes = new AtomicReferenceArray<>(count);
        AtomicInteger nextIndex = new AtomicInteger(0);
        AtomicInteger completed = new AtomicInteger(0);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch workersDone = new CountDownLatch(concurrency);
        List<Thread> workers = new ArrayList<>(concurrency);
        for (int w = 0; w < concurrency; w++) {
            Thread worker = Thread.ofVirtual().name("preflight-stage1-", w).start(() -> runStage1Worker(base,
                stage1Anchors, softDeadline, nextIndex, completed, cancelled, outcomes, workersDone));
            workers.add(worker);
        }
        Boolean finished = awaitStage1Workers(workersDone, softDeadline, cancelled, workers);
        if (finished == null) return null;
        if (!finished || completed.get() < count) {
            cancelled.set(true);
            interruptWorkers(workers);
            base.getState().markTimedOut();
        }
        return outcomes;
    }

    private void runStage1Worker(ScanContext base, List<Anchor> stage1Anchors, long softDeadline,
        AtomicInteger nextIndex, AtomicInteger completed, AtomicBoolean cancelled,
        AtomicReferenceArray<Stage1Outcome> outcomes, CountDownLatch workersDone) {
        try {
            drainStage1Anchors(base, stage1Anchors, softDeadline, nextIndex, completed, cancelled, outcomes);
        } finally {
            workersDone.countDown();
        }
    }

    private void drainStage1Anchors(ScanContext base, List<Anchor> stage1Anchors, long softDeadline,
        AtomicInteger nextIndex, AtomicInteger completed, AtomicBoolean cancelled,
        AtomicReferenceArray<Stage1Outcome> outcomes) {
        int count = stage1Anchors.size();
        while (!cancelled.get() && System.nanoTime() < softDeadline) {
            int idx = nextIndex.getAndIncrement();
            if (idx >= count) break;
            outcomes.set(idx, executeStage1Anchor(base, stage1Anchors.get(idx)));
            completed.incrementAndGet();
        }
    }

    private static Boolean awaitStage1Workers(CountDownLatch workersDone, long softDeadline, AtomicBoolean cancelled,
        List<Thread> workers) {
        long remainingNs = softDeadline - System.nanoTime();
        if (remainingNs <= 0L) return Boolean.FALSE;
        try {
            return workersDone.await(remainingNs, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            cancelled.set(true);
            interruptWorkers(workers);
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private Stage1Outcome executeStage1Anchor(ScanContext base, Anchor anchor) {
        try {
            Path searchRoot = resolveStage1SearchRoot(base);
            var spec = new PilotNativeSearch.FilesSearchSpec(searchRoot, base.getRoot(),
                escapeRustRegexLiteral(anchor.getText()), null, SearchTool.SKIPPED_DIRECTORIES);
            Optional<List<PilotNativeSearch.FileCount>> nativeFiles = nativeFileSearcher.apply(spec);
            if (nativeFiles == null || nativeFiles.isEmpty()) {
                return Stage1Outcome.unavailable();
            }
            Set<String> matched = filterValidNativeFiles(base.getValidator(), searchRoot, nativeFiles.get());
            if (matched.isEmpty()) {
                return new Stage1Outcome(true, Set.of(), 0);
            }
            int df = PreFlightModels.effectiveDocumentFrequency(matched, base.getScope());
            return new Stage1Outcome(true, Set.copyOf(matched), df);
        } catch (RuntimeException e) {
            log.debug("Stage1 原生锚点检索失败 {}: {}", anchor.getText(), e.getMessage());
            return Stage1Outcome.unavailable();
        }
    }

    private static Path resolveStage1SearchRoot(ScanContext base) {
        if (base.getScope().getTargetDirs().size() != 1) return base.getRoot();
        Path candidate = base.getRoot().resolve(base.getScope().getTargetDirs().getFirst()).normalize();
        if (candidate.startsWith(base.getRoot()) && Files.isDirectory(candidate)) return candidate;
        return base.getRoot();
    }

    private static void interruptWorkers(List<Thread> workers) {
        for (Thread worker : workers) {
            worker.interrupt();
        }
    }

    private static Set<String> filterValidNativeFiles(PathValidator validator, Path searchRoot,
        List<PilotNativeSearch.FileCount> rawFiles) {
        Set<String> matched = new LinkedHashSet<>();
        boolean scopedRoot = !searchRoot.equals(validator.root());
        for (PilotNativeSearch.FileCount entry : rawFiles) {
            String rawFile = PreFlightModels.stripLeadingDotSlash(entry.path().replace('\\', '/'));
            if (rawFile.isEmpty() || hasSkippedDirectorySegment(rawFile)) continue;
            String display = resolveValidNativeDisplay(validator, searchRoot, scopedRoot, rawFile);
            if (display != null) matched.add(display);
        }
        return matched;
    }

    private static String resolveValidNativeDisplay(PathValidator validator, Path searchRoot, boolean scopedRoot,
        String rawFile) {
        try {
            Path resolved = scopedRoot ? searchRoot.resolve(rawFile).normalize() : validator.resolve(rawFile);
            if (scopedRoot && !Files.isRegularFile(resolved)) resolved = validator.resolve(rawFile);
            if (!validator.allows(resolved) || Files.isSymbolicLink(resolved)) return null;
            String display = validator.display(resolved);
            return PreFlightModels.isSensitivePath(display) ? null : display;
        } catch (RuntimeException e) {
            log.debug("跳过非法原生候选路径 {}: {}", rawFile, e.getMessage());
            return null;
        }
    }

    private static Map<String, AnchorHits> scanStage2Candidates(ScanContext base,
        Map<Anchor, Set<String>> filesByAnchor, Map<Anchor, Integer> dfByAnchor, long hardDeadline) {
        Map<String, List<Anchor>> anchorsByFile = new LinkedHashMap<>();
        for (Map.Entry<Anchor, Set<String>> entry : filesByAnchor.entrySet()) {
            addAnchorFiles(anchorsByFile, base.getExcluded(), entry.getKey(), entry.getValue());
        }
        List<String> topFiles = selectTopStage2Files(anchorsByFile, base.getScope());
        Map<String, Map<String, ContentHit>> lineHits = new LinkedHashMap<>();
        for (String display : topFiles) {
            if (System.nanoTime() >= hardDeadline) {
                base.getState().markTimedOut();
                break;
            }
            scanSingleCandidateFile(base.getValidator(), display, anchorsByFile.get(display), lineHits);
        }
        Map<String, AnchorHits> result = new LinkedHashMap<>();
        for (Map.Entry<Anchor, Integer> entry : dfByAnchor.entrySet()) {
            String text = entry.getKey().getText();
            Map<String, ContentHit> hits = lineHits.get(text);
            if (hits != null && !hits.isEmpty()) {
                result.put(text, new AnchorHits(entry.getValue(), hits));
            }
        }
        return result;
    }

    private static void addAnchorFiles(Map<String, List<Anchor>> anchorsByFile, Set<String> excluded, Anchor anchor,
        Set<String> paths) {
        for (String path : paths) {
            if (excluded.contains(path)) continue;
            anchorsByFile.computeIfAbsent(path, ignored -> new ArrayList<>()).add(anchor);
        }
    }

    private static List<String> selectTopStage2Files(Map<String, List<Anchor>> anchorsByFile, WorkspaceScope scope) {
        if (anchorsByFile.size() <= MAX_STAGE2_CANDIDATE_FILES) {
            return List.copyOf(anchorsByFile.keySet());
        }
        Map<String, Integer> roughScores = new HashMap<>(anchorsByFile.size());
        for (Map.Entry<String, List<Anchor>> entry : anchorsByFile.entrySet()) {
            roughScores.put(entry.getKey(), roughFileScore(entry.getKey(), entry.getValue(), scope));
        }
        return anchorsByFile.keySet().stream()
            .sorted(
                Comparator.<String>comparingInt(roughScores::get).reversed().thenComparing(Comparator.naturalOrder()))
            .limit(MAX_STAGE2_CANDIDATE_FILES).toList();
    }

    private static int roughFileScore(String path, List<Anchor> anchors, WorkspaceScope scope) {
        Map<String, Integer> byGroup = new HashMap<>();
        for (Anchor anchor : anchors) {
            byGroup.merge(anchor.getGroupKey(), anchor.getWeight(), Math::max);
        }
        int total = byGroup.values().stream().mapToInt(Integer::intValue).sum();
        if (byGroup.size() >= 2) {
            total += (byGroup.size() - 1) * PreFlightScorer.COOCCURRENCE_FILE_BONUS;
        }
        if (scope.isSiblingApp(path)) {
            total = Math.max(1, total / PreFlightScorer.SIBLING_SCORE_DIVISOR);
        } else if (scope.isInTarget(path)) {
            total += PreFlightScorer.SCOPE_IN_BONUS;
        }
        return PreFlightModels.isDocOrReportPath(path) ? total : total + PreFlightScorer.PROD_CODE_BONUS;
    }

    private static void scanSingleCandidateFile(PathValidator validator, String display, List<Anchor> fileAnchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        try {
            Path file = validator.resolve(display);
            if (!Files.isRegularFile(file) || Files.size(file) > PreFlightModels.MAX_SCAN_FILE_BYTES) {
                return;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return;
            }
            PreFlightModels.scanFileLinesForAnchors(display, new String(bytes, StandardCharsets.UTF_8), fileAnchors,
                hitsByAnchor);
        } catch (IOException | RuntimeException e) {
            log.debug("跳过不可读 Stage2 候选文件 {}: {}", display, e.getMessage());
        }
    }

    private static boolean hasSkippedDirectorySegment(String relativePath) {
        String[] parts = relativePath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (PreFlightModels.shouldSkipDirectory(parts[i])) {
                return true;
            }
        }
        return false;
    }

    private static String escapeRustRegexLiteral(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ("\\.+*?()|[]{}^$".indexOf(ch) >= 0) {
                out.append('\\');
            }
            out.append(ch);
        }
        return out.toString();
    }

    @Getter
    private static class Stage1Outcome {

        private final boolean available; // 原生检索是否成功返回
        private final Set<String> matched; // 过滤后的有效命中文件路径
        private final int df; // 作用域感知后的有效文档频次

        private Stage1Outcome(boolean available, Set<String> matched, int df) {
            this.available = available;
            this.matched = matched;
            this.df = df;
        }

        static Stage1Outcome unavailable() {
            return new Stage1Outcome(false, Set.of(), 0);
        }
    }
}
