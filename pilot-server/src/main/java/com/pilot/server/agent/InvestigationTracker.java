package com.pilot.server.agent;

import static com.pilot.server.agent.InvestigationTrackerClassifier.arg;
import static com.pilot.server.agent.InvestigationTrackerClassifier.extractSearchPath;
import static com.pilot.server.agent.InvestigationTrackerClassifier.isFailureOutcome;
import static com.pilot.server.agent.InvestigationTrackerClassifier.isReadOnlyCommand;
import static com.pilot.server.agent.InvestigationTrackerClassifier.isTemporaryPath;
import static com.pilot.server.agent.InvestigationTrackerClassifier.looksLikeFile;
import static com.pilot.server.agent.InvestigationTrackerClassifier.normalizeCommandOutput;
import static com.pilot.server.agent.InvestigationTrackerClassifier.normalizePath;
import static com.pilot.server.agent.InvestigationTrackerClassifier.shortName;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.git.GitDiffTool;
import com.pilot.core.tool.git.GitLogTool;
import com.pilot.core.tool.git.GitStatusTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.Sha256;

import lombok.Getter;

/**
 * 记录这一轮查到了多少新信息。读不同文件很正常，反复读同一段或搜不到东西时才提醒模型换个办法。
 */
class InvestigationTracker {

    static final int WINDOW_SIZE = 6; // 边际收益滑动窗口大小
    static final int MIN_OBSERVATIONS_FOR_LOW_GAIN = 6; // 触发低增益提醒的最少观察次数
    static final int ZERO_GAIN_STREAK_AT = 4; // 连续零增益触发阈值
    static final int WINDOW_ZERO_GAIN_AT = 5; // 窗口内零增益总数触发阈值
    static final int LOW_GAIN_COOLDOWN = 4; // 两次提醒之间的冷却步数
    static final int NO_PROGRESS_STOP_AFTER_NUDGES = 3; // 连续低增益提醒后熔断停止阈值
    private static final int DISPLAY_HOTSPOT_MIN_OBS = 3; // 热点文件展示门槛
    private static final int MAX_DISPLAY_HOTSPOTS = 3; // 最多展示的热点文件数
    private static final int MAX_DISPLAY_READ_FILES = 6; // 最多展示的已读文件数
    private static final double OVERLAP_ZERO_GAIN_RATIO = 0.50; // 重叠读取判定为零增益的比例阈值

    private static final Set<String> PURE_OBSERVATION_TOOLS =
        Set.of(ToolNames.READ_FILE, ToolNames.SEARCH_TEXT, ToolNames.GLOB_FILES, ToolNames.LIST_DIR,
            CodeSymbolTool.NAME, ToolNames.READ_TOOL_OUTPUT, ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS,
            GitDiffTool.NAME, GitLogTool.NAME, GitStatusTool.NAME, CodeDiagnosticsTool.NAME);
    private static final Pattern READ_FOOTER = Pattern.compile("显示第\\s+(\\d+)\\s+到第\\s+(\\d+)\\s+行");

    enum ZeroKind {
        DEDUP, EMPTY_SEARCH, OVERLAP_READ, REDUNDANT_HIT, ERROR
    }

    record Nudge(String summary, String action, boolean lowGain, String diagnostics) {
        Nudge(String summary, String action, boolean lowGain) {
            this(summary, action, lowGain, "");
        }
    }

    @Getter
    private static class Entry {

        private final boolean gained; // 本次观察是否带来新信息增益
        private final ZeroKind zeroKind; // 零增益原因分类（有增益时为 null）

        Entry(boolean gained, ZeroKind zeroKind) {
            this.gained = gained;
            this.zeroKind = zeroKind;
        }
    }

    private final Deque<Entry> window = new ArrayDeque<>(); // 最近观察收益滑动窗口
    private final Set<String> seenFiles = new LinkedHashSet<>(); // 已触达文件路径集合
    private final Set<String> readFiles = new LinkedHashSet<>(); // 已读取文件路径集合
    private final Map<String, Integer> fileObservationCounts = new LinkedHashMap<>(); // 单文件查看频次
    private final Map<String, List<ReadGuard.LineRange>> readRangesByFile = new HashMap<>(); // 各文件已读行区间
    private final Set<String> inspectedTargets = new HashSet<>(); // 已检查的目录/符号/输出偏移键
    private final Set<String> commandOutputHashes = new HashSet<>(); // 只读命令与诊断输出去重指纹
    private final Set<String> verificationHashes = new HashSet<>(); // 失败验证输出去重指纹
    private int phaseObservations; // 当前阶段累计观察次数
    private int zeroGainStreak; // 当前连续零增益次数
    private int consecutiveLowGainNudges; // 连续发出低增益提醒次数
    private int lastLowGainNudgeAt = -LOW_GAIN_COOLDOWN; // 上次提醒时的观察计数
    private boolean sawServiceLifecycle; // 是否观察过服务启停生命周期操作
    private boolean sawSubstantiveWrite; // 是否观察过实质性代码/文件修改

    /** 开始新的调查阶段，上一阶段读过的内容可以重新成为线索。 */
    synchronized void reset() {
        window.clear();
        seenFiles.clear();
        readFiles.clear();
        fileObservationCounts.clear();
        readRangesByFile.clear();
        inspectedTargets.clear();
        commandOutputHashes.clear();
        phaseObservations = 0;
        zeroGainStreak = 0;
        consecutiveLowGainNudges = 0;
        lastLowGainNudgeAt = -LOW_GAIN_COOLDOWN;
    }

    /** 分清已经动手、得到新的检查结果和单纯继续查资料三种情况。 */
    synchronized void observe(ToolCall call, ToolExecutor.Outcome outcome) {
        if (call == null || outcome == null) {
            return;
        }
        // 代码变了，之前的检查结果和读取范围就不能再用来判断是否重复。
        if (isSubstantiveWrite(call, outcome)) {
            sawSubstantiveWrite = true;
            verificationHashes.clear();
            reset();
            return;
        }
        if (ToolNames.MANAGE_SERVICE.equals(call.name())) {
            observeServiceLifecycle(call, outcome);
            return;
        }
        // 有效验证通过，或首次获得新的构建/测试失败复现信息，均视作有效推进
        if (isResettingVerification(outcome)) {
            reset();
            return;
        }
        boolean readOnlyCommand = isReadOnlyCommand(call, outcome);
        if (!PURE_OBSERVATION_TOOLS.contains(call.name()) && !readOnlyCommand) return;

        // 只用最近一段查询判断有没有陷入重复，同时记住连续多少次没看到新东西。
        Entry entry = classifyObservation(call, outcome, readOnlyCommand);
        recordFileObservation(call);
        phaseObservations++;
        window.addLast(entry);
        if (window.size() > WINDOW_SIZE) window.removeFirst();
        zeroGainStreak = entry.isGained() ? 0 : zeroGainStreak + 1;
    }

    /** 写临时文件和修改项目代码要分开看，不能靠反复写草稿算进度。 */
    private boolean isSubstantiveWrite(ToolCall call, ToolExecutor.Outcome outcome) {
        if (outcome.changedPaths().stream().anyMatch(path -> !isTemporaryPath(path))) return true;
        if (!ToolNames.FILE_EDITS.contains(call.name()) || outcome.status() != ToolExecutor.OutcomeStatus.SUCCESS) {
            return false;
        }
        String target = normalizePath(arg(call, "path"));
        return !target.isEmpty() && !isTemporaryPath(target);
    }

    /** 启停服务成功算实际进展，反复查同一个服务的状态不算。 */
    private void observeServiceLifecycle(ToolCall call, ToolExecutor.Outcome outcome) {
        sawServiceLifecycle = true;
        String action = arg(call, "action").toLowerCase(Locale.ROOT);
        boolean mutating = "start".equals(action) || "stop".equals(action) || "stop_all".equals(action);
        if (mutating && outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS) reset();
    }

    synchronized Nudge nextNudge(boolean explicitReadOnly) {
        return nextNudge(explicitReadOnly, false);
    }

    /** 连续几次或最近一批查询都没什么收获时才提醒，两次提醒还要隔开。 */
    synchronized Nudge nextNudge(boolean explicitReadOnly, boolean serviceOpsTask) {
        boolean opsMode = !explicitReadOnly && (serviceOpsTask || (sawServiceLifecycle && !sawSubstantiveWrite));
        long windowZero = window.stream().filter(entry -> !entry.isGained()).count();
        boolean lowGainHit = phaseObservations >= MIN_OBSERVATIONS_FOR_LOW_GAIN
            && (zeroGainStreak >= ZERO_GAIN_STREAK_AT
                || (window.size() >= WINDOW_SIZE && windowZero >= WINDOW_ZERO_GAIN_AT))
            && phaseObservations - lastLowGainNudgeAt >= LOW_GAIN_COOLDOWN;
        if (lowGainHit) {
            return lowGainNudge(explicitReadOnly, opsMode, windowZero);
        }
        return null;
    }

    synchronized int phaseObservations() {
        return phaseObservations;
    }

    synchronized int distinctReadFiles() {
        return readFiles.size();
    }

    synchronized int consecutiveLowGainNudges() {
        return consecutiveLowGainNudges;
    }

    /** 先列明反复查了哪些东西，再按任务允许的操作建议下一步。 */
    private Nudge lowGainNudge(boolean explicitReadOnly, boolean opsMode, long windowZero) {
        lastLowGainNudgeAt = phaseObservations;
        consecutiveLowGainNudges++;
        String breakdown = formatBreakdown();
        String hotspots = formatHotspots();
        String readList = formatReadFiles();
        String summary = lowGainSummary(windowZero, breakdown, readList, hotspots);
        // 明确只读的任务不能拿改文件当作走出困境的办法。
        if (explicitReadOnly) {
            String action = "当前处于只读模式：请基于已有证据收束结论，或明确指出代码库中缺失的信息与核验缺口，避免继续重复同方向空搜。";
            return new Nudge(summary, action, true, breakdown);
        }
        // 管服务的任务可以通过检查运行状态推进，不必强行转成编码任务。
        if (opsMode) {
            String action = "最近多次查询未获取新线索：若属于本地构建、启动或运行态操作，可直接执行构建命令或调用 manage_service 启动并验证服务，避免继续重复空搜。";
            return new Nudge(summary, action, true, breakdown);
        }
        String action = readFiles.isEmpty() ? "最近多次查询未获取新信息：请改换路径或关键词精准定位目标文件，或直接运行相关验证/复现命令获取真实线索，避免继续重复空搜。"
            : "最近多次查询未获取新信息：请调整查询方向，或基于已有证据直接推进修改、运行验证或收束结论给出明确答复，避免继续重复同方向空搜。";
        return new Nudge(summary, action, true, breakdown);
    }

    /** 说明哪些文件已经看过、哪些查询没有新结果，方便模型换个方向。 */
    private String lowGainSummary(long windowZero, String breakdown, String readList, String hotspots) {
        StringBuilder out = new StringBuilder("本阶段最近 ");
        out.append(window.size()).append(" 次查询中有 ").append(windowZero).append(" 次未获取新信息");
        if (!breakdown.isEmpty()) {
            out.append("（").append(breakdown).append("）");
        }
        if (!readList.isEmpty()) {
            out.append("；已读完 ").append(readList);
        }
        if (!hotspots.isEmpty()) {
            out.append("；高频反复查看：").append(hotspots);
        }
        return out.append("。").toString();
    }

    /** 通过检查总算进展，失败也可能带回新的诊断线索。 */
    private boolean isResettingVerification(ToolExecutor.Outcome outcome) {
        if (outcome.checks().isEmpty()) {
            return false;
        }
        boolean anyVerification = false;
        for (String check : outcome.checks()) {
            // 先识别检查本身，普通查询不能因为退出码为零就重置计数。
            if (VerificationCheck.passingKind(check).qualifies()) {
                return true;
            }
            if (VerificationCheck.classifySummary(check).qualifies()) {
                anyVerification = true;
            }
        }
        if (!anyVerification) {
            return false;
        }
        // 相同检查反复得到相同错误，只在第一次出现时算新线索。
        String normalizedResult = normalizeCommandOutput(Objects.toString(outcome.result(), "").strip());
        String signature = Sha256.hex(String.join("\n", outcome.checks()) + "\n" + normalizedResult);
        return verificationHashes.add(signature);
    }

    /** 先认出明确没拿到内容的情形，再按工具类型判断内容是不是新的。 */
    private Entry classifyObservation(ToolCall call, ToolExecutor.Outcome outcome, boolean readOnlyCommand) {
        String result = Objects.toString(outcome.result(), "").strip();
        // 工具明确说结果没变，就不用再去解析后面的提示。
        if (result.startsWith("文件未变化") || result.startsWith("与上次相同，未再执行")) {
            return new Entry(false, ZeroKind.DEDUP);
        }
        if (isFailureOutcome(result, outcome)) {
            return new Entry(false, ZeroKind.ERROR);
        }
        if (result.isBlank() || outcome.status() == ToolExecutor.OutcomeStatus.EMPTY) {
            return new Entry(false, ZeroKind.EMPTY_SEARCH);
        }
        // 读文件比较行号，搜索比较命中的路径，命令则比较实际输出。
        return switch (call.name()) {
            case ToolNames.READ_FILE -> classifyRead(call, result);
            case ToolNames.SEARCH_TEXT -> classifySearch(result);
            case ToolNames.GLOB_FILES -> classifyGlob(result);
            case ToolNames.LIST_DIR, CodeSymbolTool.NAME -> classifyTargetInspection(call);
            case ToolNames.READ_TOOL_OUTPUT -> classifyToolOutputRead(call);
            case ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, GitDiffTool.NAME, GitLogTool.NAME, GitStatusTool.NAME,
                CodeDiagnosticsTool.NAME -> classifyContentObservation(call, result);
            default -> readOnlyCommand ? classifyReadOnlyCommand(result) : new Entry(true, null);
        };
    }

    /** 同一目录的列表和符号查询提供的信息不同，要按工具分别记。 */
    private Entry classifyTargetInspection(ToolCall call) {
        String target = normalizePath(arg(call, "path"));
        if (CodeSymbolTool.NAME.equals(call.name()) && !target.isEmpty()) {
            seenFiles.add(target);
        }
        return inspectedTargets.add(call.name() + ":" + target) ? new Entry(true, null)
            : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    /** 长输出可以分段读，只有读同一次调用的同一段才算重复。 */
    private Entry classifyToolOutputRead(ToolCall call) {
        String key = call.name() + ":" + arg(call, "run_id") + ":" + arg(call, "call_id") + ":" + arg(call, "offset");
        return inspectedTargets.add(key) ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    /** 文件名没变但差异或诊断内容变了，也算有新信息。 */
    private Entry classifyContentObservation(ToolCall call, String result) {
        String target = normalizePath(arg(call, "path"));
        if (!target.isEmpty()) {
            seenFiles.add(target);
        }
        String signature = Sha256.hex(call.name() + "\n" + result);
        return commandOutputHashes.add(signature) ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    private Entry classifyReadOnlyCommand(String result) {
        return commandOutputHashes.add(Sha256.hex(normalizeCommandOutput(result))) ? new Entry(true, null)
            : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    /** 判断这次读到了多少以前没看过的行，不能只看文件名。 */
    private Entry classifyRead(ToolCall call, String result) {
        if (result.contains("无内容返回") || result.startsWith("(空文件")) {
            return new Entry(false, ZeroKind.OVERLAP_READ);
        }
        String path = normalizePath(arg(call, "path"));
        if (path.isEmpty()) {
            return new Entry(true, null);
        }
        seenFiles.add(path);
        Matcher footer = READ_FOOTER.matcher(result);
        // 旧输出不带行号范围时，只好看之前有没有读过整个文件。
        if (!footer.find()) {
            boolean freshFile = readFiles.add(path);
            return freshFile ? new Entry(true, null) : new Entry(false, ZeroKind.OVERLAP_READ);
        }
        int start = Integer.parseInt(footer.group(1));
        int end = Integer.parseInt(footer.group(2));
        if (start < 1 || end < start) {
            return new Entry(false, ZeroKind.OVERLAP_READ);
        }
        // 先算与旧范围的重合程度，再把这次读到的范围合进去。
        List<ReadGuard.LineRange> existing = readRangesByFile.getOrDefault(path, List.of());
        double overlap = ReadGuard.LineRange.overlapRatio(existing, start, end);
        readFiles.add(path);
        readRangesByFile.put(path, ReadGuard.LineRange.merge(existing, new ReadGuard.LineRange(start, end)));
        return overlap < OVERLAP_ZERO_GAIN_RATIO ? new Entry(true, null) : new Entry(false, ZeroKind.OVERLAP_READ);
    }

    /** 搜索词换了但只找到老文件，说明还没发现新位置。 */
    private Entry classifySearch(String result) {
        if (result.startsWith("未找到匹配项:")) {
            return new Entry(false, ZeroKind.EMPTY_SEARCH);
        }
        boolean foundNew = false;
        boolean parsedAny = false;
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            // 分隔符和截断提示不算命中的文件。
            if (trimmed.isEmpty() || "--".equals(trimmed) || trimmed.startsWith("…")) continue;
            String extracted = extractSearchPath(trimmed);
            if (extracted == null) continue;
            parsedAny = true;
            if (seenFiles.add(normalizePath(extracted))) foundNew = true;
        }
        // 解析不出路径时先不判重复，免得误伤换了格式的结果。
        if (!parsedAny) {
            return new Entry(true, null);
        }
        return foundNew ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    /** 按文件名判断这次匹配有没有发现之前没见过的路径。 */
    private Entry classifyGlob(String result) {
        if (result.startsWith("没有匹配的文件:")) {
            return new Entry(false, ZeroKind.EMPTY_SEARCH);
        }
        boolean foundNew = false;
        boolean parsedAny = false;
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            // 略过结果条数等说明，不能把说明文字也记成一个文件。
            if (trimmed.isEmpty() || trimmed.startsWith("…") || trimmed.startsWith("（")) {
                continue;
            }
            parsedAny = true;
            if (seenFiles.add(normalizePath(trimmed))) {
                foundNew = true;
            }
        }
        // 只在真正认出了路径时才判断是否全部重复。
        if (!parsedAny) {
            return new Entry(true, null);
        }
        return foundNew ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    /** 告诉模型重复调查的具体原因，方便区分该换关键词还是换文件。 */
    private String formatBreakdown() {
        EnumMap<ZeroKind, Integer> counts = new EnumMap<>(ZeroKind.class);
        for (Entry entry : window) {
            if (!entry.isGained() && entry.getZeroKind() != null) {
                counts.merge(entry.getZeroKind(), 1, Integer::sum);
            }
        }
        // 工具直接跳过的读取和自己又读了一遍的情况放在一起报。
        List<String> parts = new ArrayList<>();
        appendPart(parts, "空搜索", counts.getOrDefault(ZeroKind.EMPTY_SEARCH, 0));
        appendPart(parts, "重复/重叠读取",
            counts.getOrDefault(ZeroKind.DEDUP, 0) + counts.getOrDefault(ZeroKind.OVERLAP_READ, 0));
        appendPart(parts, "仅命中已知位置", counts.getOrDefault(ZeroKind.REDUNDANT_HIT, 0));
        appendPart(parts, "查询失败", counts.getOrDefault(ZeroKind.ERROR, 0));
        return String.join("、", parts);
    }

    /** 只按明确的文件路径计数，搜索整个目录不算把目录下所有文件都看过。 */
    private void recordFileObservation(ToolCall call) {
        String name = call.name();
        if (!ToolNames.READ_FILE.equals(name) && !CodeSymbolTool.NAME.equals(name)
            && !ToolNames.SEARCH_TEXT.equals(name)) {
            return;
        }
        String path = normalizePath(arg(call, "path"));
        // 宽目录检索不记作单文件反复查看；只统计指向具体文件（含扩展名）的观察
        if (path.isEmpty() || (ToolNames.SEARCH_TEXT.equals(name) && !looksLikeFile(path))) {
            return;
        }
        fileObservationCounts.merge(path, 1, Integer::sum);
    }

    /** 高频访问的文件按查看次数列出，提示模型别再反复读同一处。 */
    private String formatHotspots() {
        return fileObservationCounts.entrySet().stream().filter(e -> e.getValue() >= DISPLAY_HOTSPOT_MIN_OBS)
            .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())).limit(MAX_DISPLAY_HOTSPOTS)
            .map(e -> shortName(e.getKey()) + " " + e.getValue() + "次").collect(Collectors.joining("、"));
    }

    private String formatReadFiles() {
        if (readFiles.isEmpty()) {
            return "";
        }
        List<String> names =
            readFiles.stream().limit(MAX_DISPLAY_READ_FILES).map(InvestigationTrackerClassifier::shortName).distinct()
                .toList();
        String joined = String.join("、", names);
        return readFiles.size() > MAX_DISPLAY_READ_FILES ? joined + " 等 " + readFiles.size() + " 个文件" : joined;
    }

    private static void appendPart(List<String> parts, String label, int count) {
        if (count > 0) {
            parts.add(label + " " + count + " 次");
        }
    }
}
