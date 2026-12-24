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
 * 先让原生搜索列出每个词命中的文件，去掉到处都能找到的词。
 * 再读排名靠前的文件，找出具体行号和翻译键，留给后面判断相关程度。
 */
@Slf4j
class PreFlightNativeSearcher {

    static final Function<PilotNativeSearch.FilesSearchSpec,
        Optional<List<PilotNativeSearch.FileCount>>> DEFAULT_NATIVE_FILE_SEARCHER = PilotNativeSearch::searchFiles;

    private static final int MAX_STAGE1_NATIVE_ANCHORS = PreFlightLocator.MAX_ANCHORS; // 第一轮同时查找的词数上限
    private static final int MAX_STAGE2_CANDIDATE_FILES = 15; // 第二轮最多逐行检查多少个文件

    private final Function<PilotNativeSearch.FilesSearchSpec,
        Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher; // 可替换原生检索函数（便于单测注入）

    PreFlightNativeSearcher(
        Function<PilotNativeSearch.FilesSearchSpec, Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher) {
        this.nativeFileSearcher = nativeFileSearcher == null ? DEFAULT_NATIVE_FILE_SEARCHER : nativeFileSearcher;
    }

    boolean isNativeSearchAvailable() {
        return nativeFileSearcher != DEFAULT_NATIVE_FILE_SEARCHER || PilotNativeLibrary.isAvailable();
    }

    /** 先按关键词找出少量文件，再到这些文件里核对具体行号和上下文。 */
    Map<String, AnchorHits> search(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        if (anchors.isEmpty()) {
            return Map.of();
        }
        // 带 AgentScope 限制时走回退检索，避免原生遍历越界扫描
        if (base.getValidator().scope() != null) {
            return null;
        }

        // 先看每个词出现在哪些文件里，到处都有的词很难用来定位。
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
        // 线程结束有先有后，收结果仍按原来的关键词顺序，免得同分时排名忽前忽后。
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

        // 再从排名靠前的文件里逐行核对，最多看 15 个文件。
        return scanStage2Candidates(base, filesByAnchor, dfByAnchor, hardDeadline);
    }

    /** 并行查找关键词，每个词的结果放回原来的位置。 */
    private AtomicReferenceArray<Stage1Outcome> runStage1ParallelBatch(ScanContext base, List<Anchor> stage1Anchors) {
        int count = stage1Anchors.size();
        long softDeadline = base.getDeadline();
        if (System.nanoTime() >= softDeadline) {
            base.getState().markTimedOut();
            return new AtomicReferenceArray<>(count);
        }
        // 只开有限个线程，每个线程做完一项再去领下一项。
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
        // 超时就叫停剩下的搜索，已经找到的文件还可以继续用。
        Boolean finished = awaitStage1Workers(workersDone, softDeadline, cancelled, workers);
        if (finished == null) return null;
        if (!finished || completed.get() < count) {
            cancelled.set(true);
            interruptWorkers(workers);
            base.getState().markTimedOut();
        }
        return outcomes;
    }

    /** 即使某个词搜索失败，也得通知等待方这个线程已经退出。 */
    private void runStage1Worker(ScanContext base, List<Anchor> stage1Anchors, long softDeadline,
        AtomicInteger nextIndex, AtomicInteger completed, AtomicBoolean cancelled,
        AtomicReferenceArray<Stage1Outcome> outcomes, CountDownLatch workersDone) {
        try {
            drainStage1Anchors(base, stage1Anchors, softDeadline, nextIndex, completed, cancelled, outcomes);
        } finally {
            workersDone.countDown();
        }
    }

    /** 每次只领一个词，避免两个线程重复搜，也让后面的词有机会尽快开始。 */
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

    /** 返回空值表示调用方被中断，和正常等到超时分开处理。 */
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

    /** 先查一个词落在哪些文件里，这一步还不用读每一行的内容。 */
    private Stage1Outcome executeStage1Anchor(ScanContext base, Anchor anchor) {
        try {
            Path searchRoot = resolveStage1SearchRoot(base);
            var spec = new PilotNativeSearch.FilesSearchSpec(searchRoot, base.getRoot(),
                escapeRustRegexLiteral(anchor.getText()), null, SearchTool.SKIPPED_DIRECTORIES);
            Optional<List<PilotNativeSearch.FileCount>> nativeFiles = nativeFileSearcher.apply(spec);
            // 原生搜索不可用才需要换工具。正常搜完但没找到也算执行成功。
            if (nativeFiles == null || nativeFiles.isEmpty()) {
                return Stage1Outcome.unavailable();
            }
            Set<String> matched = filterValidNativeFiles(base.getValidator(), searchRoot, nativeFiles.get());
            if (matched.isEmpty()) {
                return new Stage1Outcome(true, Set.of(), 0);
            }
            // 按当前项目范围统计命中文件数，给下一步筛掉太常见的词。
            int df = PreFlightModels.effectiveDocumentFrequency(matched, base.getScope());
            return new Stage1Outcome(true, Set.copyOf(matched), df);
        } catch (RuntimeException e) {
            log.debug("Stage1 原生锚点检索失败 {}: {}", anchor.getText(), e.getMessage());
            return Stage1Outcome.unavailable();
        }
    }

    /** 只指定一个子项目才直接缩小搜索根目录，否则仍从仓库根目录找。 */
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

    /** 把原生搜索返回的路径统一为项目内的写法，顺便过滤无权访问的文件。 */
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

    /** 结果路径可能相对子目录，也可能已经从项目根目录算起，最终都要重新检查权限。 */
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

    /** 把同一个文件命中的词放在一起，一次读完就能标出它们的具体行号。 */
    private static Map<String, AnchorHits> scanStage2Candidates(ScanContext base,
        Map<Anchor, Set<String>> filesByAnchor, Map<Anchor, Integer> dfByAnchor, long hardDeadline) {
        Map<String, List<Anchor>> anchorsByFile = new LinkedHashMap<>();
        for (Map.Entry<Anchor, Set<String>> entry : filesByAnchor.entrySet()) {
            addAnchorFiles(anchorsByFile, base.getExcluded(), entry.getKey(), entry.getValue());
        }
        // 文件太多时先挑最可能相关的一批，剩下的时间留给读正文。
        List<String> topFiles = selectTopStage2Files(anchorsByFile, base.getScope());
        Map<String, Map<String, ContentHit>> lineHits = new LinkedHashMap<>();
        for (String display : topFiles) {
            if (System.nanoTime() >= hardDeadline) {
                base.getState().markTimedOut();
                break;
            }
            scanSingleCandidateFile(base.getValidator(), display, anchorsByFile.get(display), lineHits);
        }
        // 最后仍按词返回结果，命中频率沿用筛选前的统计。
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

    /** 候选文件没超限就全部检查，超限才按相关程度和路径挑选。 */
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

    /** 还没读到正文时，先看文件里命中了几组不同的线索。 */
    private static int roughFileScore(String path, List<Anchor> anchors, WorkspaceScope scope) {
        Map<String, Integer> byGroup = new HashMap<>();
        for (Anchor anchor : anchors) {
            // 同一个词的长短写法只取最高分，多组不同的词同时出现才加分。
            byGroup.merge(anchor.getGroupKey(), anchor.getWeight(), Math::max);
        }
        int total = byGroup.values().stream().mapToInt(Integer::intValue).sum();
        if (byGroup.size() >= 2) {
            total += (byGroup.size() - 1) * PreFlightScorer.COOCCURRENCE_FILE_BONUS;
        }
        // 同仓库里别的应用也可能有同名页面，优先看用户指明的那一个。
        if (scope.isSiblingApp(path)) {
            total = Math.max(1, total / PreFlightScorer.SIBLING_SCORE_DIVISOR);
        } else if (scope.isInTarget(path)) {
            total += PreFlightScorer.SCOPE_IN_BONUS;
        }
        return PreFlightModels.isDocOrReportPath(path) ? total : total + PreFlightScorer.PROD_CODE_BONUS;
    }

    /** 到候选文件里找真正命中的行，读不了或体积过大就跳过这一份。 */
    private static void scanSingleCandidateFile(PathValidator validator, String display, List<Anchor> fileAnchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        try {
            Path file = validator.resolve(display);
            if (!Files.isRegularFile(file) || Files.size(file) > PreFlightModels.MAX_SCAN_FILE_BYTES) {
                return;
            }
            // 文件名看不出是否二进制，拿到内容后还得检查一次。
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

    /** 只看路径中的目录部分，最后一段是文件名。 */
    private static boolean hasSkippedDirectorySegment(String relativePath) {
        String[] parts = relativePath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (PreFlightModels.shouldSkipDirectory(parts[i])) {
                return true;
            }
        }
        return false;
    }

    /** 底层按正则搜索，用户输入的点、括号和星号都要按原文处理。 */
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
