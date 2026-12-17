package com.pilot.server.agent;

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
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.Sha256;

/**
 * 基于边际信息增益的调查有效度追踪器（无持久化、单次运行生命周期）。
 *
 * <p>不阻断任何只读工具，只在滑动窗口内边际新信息枯竭（空搜索、重叠重读、无新文件命中、重复报错）
 * 或实现类任务跨大量文件持续观察仍零编辑/验证时，给出带真实统计的温和收敛提醒。
 */
final class InvestigationTracker {
    static final int WINDOW_SIZE = 6;
    static final int MIN_OBSERVATIONS_FOR_LOW_GAIN = 6;
    static final int ZERO_GAIN_STREAK_AT = 4;
    static final int WINDOW_ZERO_GAIN_AT = 5;
    static final int LOW_GAIN_COOLDOWN = 4;
    static final int BROAD_NUDGE_FIRST_AT = 14;
    static final int BROAD_NUDGE_STEP = 6;
    static final int BROAD_NUDGE_MIN_FILES = 8;
    /** 即使只围绕少数核心文件，持续零编辑观察达到此值也应发出非阻断收敛检查点。 */
    static final int PROLONGED_NO_EDIT_AT = 14;
    static final int NO_PROGRESS_STOP_AFTER_NUDGES = 3;
    /** 同一文件在本阶段被反复读取/检索达到该次数，记为高频热点文件。 */
    static final int HOTSPOT_FILE_OBS = 4;
    private static final int DISPLAY_HOTSPOT_MIN_OBS = 3;
    private static final int MAX_DISPLAY_HOTSPOTS = 3;
    private static final int MAX_DISPLAY_READ_FILES = 6;
    private static final double OVERLAP_ZERO_GAIN_RATIO = 0.50;

    private static final Set<String> PURE_OBSERVATION_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.SEARCH_TEXT,
        ToolNames.GLOB_FILES, ToolNames.LIST_DIR, CodeSymbolTool.NAME, ToolNames.READ_TOOL_OUTPUT);
    private static final Pattern READ_FOOTER = Pattern.compile("显示第\\s+(\\d+)\\s+到第\\s+(\\d+)\\s+行");
    private static final Pattern SEARCH_FILES_ONLY = Pattern.compile("^(.+?)\\s+\\(\\d+\\s*处匹配\\)$");
    private static final Pattern SEARCH_CONTENT_LINE = Pattern.compile("^(.+?)[:-]\\d+[:-]\\s.*$");
    private static final Pattern TRUNCATED_COMMAND_OUTPUT = Pattern.compile("(?m)^输出（[^\\n]*）:\\n");

    enum ZeroKind {
        DEDUP, EMPTY_SEARCH, OVERLAP_READ, REDUNDANT_HIT, ERROR
    }

    record Nudge(String summary, String action, boolean lowGain, String diagnostics) {
        Nudge(String summary, String action, boolean lowGain) {
            this(summary, action, lowGain, "");
        }
    }

    private record Entry(boolean gained, ZeroKind zeroKind) {
    }

    private final Deque<Entry> window = new ArrayDeque<>();
    private final Set<String> seenFiles = new LinkedHashSet<>();
    private final Set<String> readFiles = new LinkedHashSet<>();
    private final Map<String, Integer> fileObservationCounts = new LinkedHashMap<>();
    private final Map<String, List<ReadGuard.LineRange>> readRangesByFile = new HashMap<>();
    private final Set<String> inspectedTargets = new HashSet<>();
    private final Set<String> commandOutputHashes = new HashSet<>();
    private final Set<String> verificationHashes = new HashSet<>();
    private int phaseObservations;
    private int zeroGainStreak;
    private int consecutiveLowGainNudges;
    private int lastLowGainNudgeAt = -LOW_GAIN_COOLDOWN;
    private int nextBroadNudgeAt = BROAD_NUDGE_FIRST_AT;
    private boolean sawServiceLifecycle;
    private boolean sawSubstantiveWrite;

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
        nextBroadNudgeAt = BROAD_NUDGE_FIRST_AT;
    }

    synchronized void observe(ToolCall call, ToolExecutor.Outcome outcome) {
        if (call == null || outcome == null) {
            return;
        }
        // 临时诊断脚本不是任务产物，不能清空调查停滞窗口。
        boolean substantiveWrite = outcome.changedPaths().stream().anyMatch(path -> !isTemporaryPath(path));
        if (!substantiveWrite && ToolNames.FILE_EDITS.contains(call.name())
            && outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS) {
            String target = normalizePath(arg(call, "path"));
            substantiveWrite = !target.isEmpty() && !isTemporaryPath(target);
        }
        if (substantiveWrite) {
            sawSubstantiveWrite = true;
            verificationHashes.clear();
            reset();
            return;
        }
        if (ToolNames.MANAGE_SERVICE.equals(call.name())) {
            sawServiceLifecycle = true;
            String action = arg(call, "action").toLowerCase(Locale.ROOT);
            boolean mutatingServiceAction =
                "start".equals(action) || "stop".equals(action) || "stop_all".equals(action);
            if (mutatingServiceAction && outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS) {
                reset();
            }
            return;
        }
        // 2. 有效验证通过，或首次获得新的构建/测试失败复现信息，均视作有效推进
        if (isResettingVerification(outcome)) {
            reset();
            return;
        }
        boolean readOnlyCommand = isReadOnlyCommand(call, outcome);
        if (!PURE_OBSERVATION_TOOLS.contains(call.name()) && !readOnlyCommand) {
            return;
        }

        Entry entry = classifyObservation(call, outcome, readOnlyCommand);
        recordFileObservation(call);
        phaseObservations++;
        window.addLast(entry);
        if (window.size() > WINDOW_SIZE) {
            window.removeFirst();
        }
        zeroGainStreak = entry.gained() ? 0 : zeroGainStreak + 1;
    }

    synchronized Nudge nextNudge(boolean readOnlyOrResearch) {
        return nextNudge(readOnlyOrResearch, false);
    }

    synchronized Nudge nextNudge(boolean readOnlyOrResearch, boolean serviceOpsTask) {
        boolean opsMode = !readOnlyOrResearch && (serviceOpsTask || (sawServiceLifecycle && !sawSubstantiveWrite));
        long windowZero = window.stream().filter(entry -> !entry.gained()).count();
        boolean lowGainHit = phaseObservations >= MIN_OBSERVATIONS_FOR_LOW_GAIN
            && (zeroGainStreak >= ZERO_GAIN_STREAK_AT
                || (window.size() >= WINDOW_SIZE && windowZero >= WINDOW_ZERO_GAIN_AT))
            && phaseObservations - lastLowGainNudgeAt >= LOW_GAIN_COOLDOWN;
        if (lowGainHit) {
            return lowGainNudge(readOnlyOrResearch, opsMode, windowZero);
        }
        long hotspotCount = fileObservationCounts.values().stream().filter(c -> c >= HOTSPOT_FILE_OBS).count();
        boolean broadOrProlonged = phaseObservations >= nextBroadNudgeAt && (readFiles.size() >= BROAD_NUDGE_MIN_FILES
            || phaseObservations >= PROLONGED_NO_EDIT_AT || hotspotCount >= 2);
        if (!readOnlyOrResearch && !opsMode && broadOrProlonged) {
            nextBroadNudgeAt = phaseObservations + BROAD_NUDGE_STEP;
            return implementationEditCheckpoint(false, "", formatHotspots());
        }
        return null;
    }

    private Nudge lowGainNudge(boolean readOnlyOrResearch, boolean opsMode, long windowZero) {
        lastLowGainNudgeAt = phaseObservations;
        consecutiveLowGainNudges++;
        String breakdown = formatBreakdown();
        String hotspots = formatHotspots();
        if (readOnlyOrResearch) {
            String summary = lowGainSummary(windowZero, "未产生新文件或新线索", breakdown, hotspots);
            String action = "当前为分析/只读任务：请先基于已有证据收束结论，或明确指出代码库中缺失的信息与核验缺口，不要继续重复同方向空搜。";
            return new Nudge(summary, action, true, breakdown);
        }
        if (opsMode) {
            String summary = lowGainSummary(windowZero, "未产生新线索", breakdown, hotspots);
            String action =
                "当前为本地构建/启动或运行态操作任务，无需修改源码：请直接执行构建命令或调用 manage_service(action=\"start\", ...) 启动并验证服务，不要继续重复空搜。";
            return new Nudge(summary, action, true, breakdown);
        }
        if (readFiles.isEmpty()) {
            String summary = "本阶段最近 " + window.size() + " 次只读查询中有 " + windowZero + " 次未产生新线索"
                + (breakdown.isEmpty() ? "" : "（" + breakdown + "）") + "，尚未读取目标文件或开始修改。";
            String action = "不要继续重复同方向空搜：请改换路径或关键词定位目标文件后立即开始修改，或直接运行最贴近的单测/复现命令获取真实报错堆栈。";
            return new Nudge(summary, action, true, breakdown);
        }
        return implementationEditCheckpoint(true, breakdown, hotspots);
    }

    private String lowGainSummary(long windowZero, String reason, String breakdown, String hotspots) {
        return "本阶段最近 " + window.size() + " 次只读查询中有 " + windowZero + " 次" + reason
            + (breakdown.isEmpty() ? "" : "（" + breakdown + "）")
            + (hotspots.isEmpty() ? "。" : "；高频反复查看：" + hotspots + "。");
    }

    private Nudge implementationEditCheckpoint(boolean lowGain, String breakdown, String hotspots) {
        String readList = formatReadFiles();
        StringBuilder scope = new StringBuilder();
        if (!readFiles.isEmpty()) {
            scope.append("跨 ").append(readFiles.size()).append(" 个文件");
            if (!readList.isEmpty()) {
                scope.append("，已读完 ").append(readList);
            }
        }
        if (!hotspots.isEmpty()) {
            if (!scope.isEmpty()) {
                scope.append("；");
            }
            scope.append("高频反复查看：").append(hotspots);
        }
        String scopeClause = scope.isEmpty() ? "" : "（" + scope + "）";
        String summary = "你已经连续做了 " + phaseObservations + " 次只读查询" + scopeClause + "，但还没有改过一行代码。";
        String action =
            "现在必须停止只读查询：下一步直接调用 apply_patch、edit_file 或 create_file 开始修改目标文件，改完后再通过跑单测验证边界和调用方（不要先猜完所有次要文件再动手）。";
        return new Nudge(summary, action, lowGain, breakdown);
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

    private static boolean isTemporaryPath(String raw) {
        if (VerificationCheck.scratchToken(raw) != null || VerificationCheck.isLocalRuntimeConfigPath(raw)) {
            return true;
        }
        String path = normalizePath(raw);
        for (String part : path.split("/")) {
            String name = part.toLowerCase(Locale.ROOT);
            if (name.equals(".analysis") || name.equals(".pilot") || name.startsWith("tmp-") || name.endsWith(".tmp")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isReadOnlyCommand(ToolCall call, ToolExecutor.Outcome outcome) {
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || outcome.status() == ToolExecutor.OutcomeStatus.RUNNING
            || !outcome.changedPaths().isEmpty()) {
            return false;
        }
        if (hasVerificationOrArtifactCheck(outcome.checks())) {
            return false;
        }
        if (outcome.checks().isEmpty()) {
            String rawCommand = arg(call, "command");
            VerificationCheck.Kind kind = VerificationCheck.classifyCommand(rawCommand);
            if (kind.qualifies() || kind == VerificationCheck.Kind.FORMAT_CHECK
                || isArtifactVerificationCommand(rawCommand)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasVerificationOrArtifactCheck(List<String> checks) {
        for (String check : checks) {
            VerificationCheck.Kind kind = VerificationCheck.classifySummary(check);
            if (kind.qualifies() || kind == VerificationCheck.Kind.FORMAT_CHECK
                || isArtifactVerificationSummary(check)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isArtifactVerificationSummary(String check) {
        for (String ref : VerificationCheck.extractReferencedPaths(check)) {
            if (VerificationCheck.isPassingArtifactCheck(check, ref)
                || VerificationCheck.isFailingArtifactCheck(check, ref)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isArtifactVerificationCommand(String command) {
        for (String ref : VerificationCheck.extractReferencedPaths(command)) {
            if (VerificationCheck.isPassingArtifactCheck(command, 0, ref)) {
                return true;
            }
        }
        return false;
    }

    private boolean isResettingVerification(ToolExecutor.Outcome outcome) {
        if (outcome.checks().isEmpty()) {
            return false;
        }
        boolean anyVerification = false;
        for (String check : outcome.checks()) {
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
        String normalizedResult = normalizeCommandOutput(Objects.toString(outcome.result(), "").strip());
        String signature = Sha256.hex(String.join("\n", outcome.checks()) + "\n" + normalizedResult);
        return verificationHashes.add(signature);
    }

    private Entry classifyObservation(ToolCall call, ToolExecutor.Outcome outcome, boolean readOnlyCommand) {
        String result = Objects.toString(outcome.result(), "").strip();
        if (result.startsWith("文件未变化") || result.startsWith("与上次相同，未再执行")) {
            return new Entry(false, ZeroKind.DEDUP);
        }
        if (isFailureOutcome(result, outcome)) {
            return new Entry(false, ZeroKind.ERROR);
        }
        if (result.isBlank() || outcome.status() == ToolExecutor.OutcomeStatus.EMPTY) {
            return new Entry(false, ZeroKind.EMPTY_SEARCH);
        }
        return switch (call.name()) {
            case ToolNames.READ_FILE -> classifyRead(call, result);
            case ToolNames.SEARCH_TEXT -> classifySearch(result);
            case ToolNames.GLOB_FILES -> classifyGlob(result);
            case ToolNames.LIST_DIR, CodeSymbolTool.NAME -> classifyTargetInspection(call);
            case ToolNames.READ_TOOL_OUTPUT -> classifyToolOutputRead(call);
            default -> readOnlyCommand ? classifyReadOnlyCommand(result) : new Entry(true, null);
        };
    }

    private static boolean isFailureOutcome(String result, ToolExecutor.Outcome outcome) {
        return result.startsWith("ERROR:") || outcome.status() == ToolExecutor.OutcomeStatus.PERMANENT_FAILURE
            || outcome.status() == ToolExecutor.OutcomeStatus.TRANSIENT_FAILURE
            || outcome.status() == ToolExecutor.OutcomeStatus.DENIED
            || outcome.status() == ToolExecutor.OutcomeStatus.SKIPPED;
    }

    private Entry classifyTargetInspection(ToolCall call) {
        String target = normalizePath(arg(call, "path"));
        if (CodeSymbolTool.NAME.equals(call.name()) && !target.isEmpty()) {
            seenFiles.add(target);
        }
        return inspectedTargets.add(call.name() + ":" + target) ? new Entry(true, null)
            : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    private Entry classifyToolOutputRead(ToolCall call) {
        String key = call.name() + ":" + arg(call, "run_id") + ":" + arg(call, "call_id") + ":" + arg(call, "offset");
        return inspectedTargets.add(key) ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    private Entry classifyReadOnlyCommand(String result) {
        return commandOutputHashes.add(Sha256.hex(normalizeCommandOutput(result))) ? new Entry(true, null)
            : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    /** 剥离 RunCommandTool 每次运行都会变化的任务ID、PID、耗时与日志指针，只保留稳定正文或头字段用于重复判定。 */
    private static String normalizeCommandOutput(String result) {
        if (result.isEmpty()) {
            return "";
        }
        int outputMarker = result.indexOf("\n输出:\n");
        if (outputMarker >= 0) {
            String body = result.substring(outputMarker + "\n输出:\n".length()).strip();
            if (!body.isEmpty()) {
                return body;
            }
        } else if (result.startsWith("输出:\n")) {
            String body = result.substring("输出:\n".length()).strip();
            if (!body.isEmpty()) {
                return body;
            }
        } else {
            Matcher truncatedHeader = TRUNCATED_COMMAND_OUTPUT.matcher(result);
            if (truncatedHeader.find()) {
                String body = result.substring(truncatedHeader.end()).strip();
                if (!body.isEmpty()) {
                    return body;
                }
            }
        }
        StringBuilder stable = new StringBuilder();
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.startsWith("任务ID:") || trimmed.startsWith("PID:") || trimmed.startsWith("耗时:")
                || trimmed.startsWith("日志: command_logs(")) {
                continue;
            }
            if (!stable.isEmpty()) {
                stable.append('\n');
            }
            stable.append(trimmed);
        }
        return stable.toString();
    }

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
        if (!footer.find()) {
            boolean freshFile = readFiles.add(path);
            return freshFile ? new Entry(true, null) : new Entry(false, ZeroKind.OVERLAP_READ);
        }
        int start = Integer.parseInt(footer.group(1));
        int end = Integer.parseInt(footer.group(2));
        if (start < 1 || end < start) {
            return new Entry(false, ZeroKind.OVERLAP_READ);
        }
        List<ReadGuard.LineRange> existing = readRangesByFile.getOrDefault(path, List.of());
        double overlap = ReadGuard.LineRange.overlapRatio(existing, start, end);
        readFiles.add(path);
        readRangesByFile.put(path, ReadGuard.LineRange.merge(existing, new ReadGuard.LineRange(start, end)));
        return overlap < OVERLAP_ZERO_GAIN_RATIO ? new Entry(true, null) : new Entry(false, ZeroKind.OVERLAP_READ);
    }

    private Entry classifySearch(String result) {
        if (result.startsWith("未找到匹配项:")) {
            return new Entry(false, ZeroKind.EMPTY_SEARCH);
        }
        boolean foundNew = false;
        boolean parsedAny = false;
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || "--".equals(trimmed) || trimmed.startsWith("…")) {
                continue;
            }
            String extracted = extractSearchPath(trimmed);
            if (extracted != null) {
                parsedAny = true;
                if (seenFiles.add(normalizePath(extracted))) {
                    foundNew = true;
                }
            }
        }
        if (!parsedAny) {
            return new Entry(true, null);
        }
        return foundNew ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    private Entry classifyGlob(String result) {
        if (result.startsWith("没有匹配的文件:")) {
            return new Entry(false, ZeroKind.EMPTY_SEARCH);
        }
        boolean foundNew = false;
        boolean parsedAny = false;
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("…") || trimmed.startsWith("（")) {
                continue;
            }
            parsedAny = true;
            if (seenFiles.add(normalizePath(trimmed))) {
                foundNew = true;
            }
        }
        if (!parsedAny) {
            return new Entry(true, null);
        }
        return foundNew ? new Entry(true, null) : new Entry(false, ZeroKind.REDUNDANT_HIT);
    }

    private String formatBreakdown() {
        EnumMap<ZeroKind, Integer> counts = new EnumMap<>(ZeroKind.class);
        for (Entry entry : window) {
            if (!entry.gained() && entry.zeroKind() != null) {
                counts.merge(entry.zeroKind(), 1, Integer::sum);
            }
        }
        List<String> parts = new ArrayList<>();
        appendPart(parts, "空搜索", counts.getOrDefault(ZeroKind.EMPTY_SEARCH, 0));
        appendPart(parts, "重复/重叠读取",
            counts.getOrDefault(ZeroKind.DEDUP, 0) + counts.getOrDefault(ZeroKind.OVERLAP_READ, 0));
        appendPart(parts, "仅命中已知位置", counts.getOrDefault(ZeroKind.REDUNDANT_HIT, 0));
        appendPart(parts, "查询失败", counts.getOrDefault(ZeroKind.ERROR, 0));
        return String.join("、", parts);
    }

    private void recordFileObservation(ToolCall call) {
        String name = call.name();
        if (!ToolNames.READ_FILE.equals(name) && !CodeSymbolTool.NAME.equals(name)
            && !ToolNames.SEARCH_TEXT.equals(name)) {
            return;
        }
        String path = normalizePath(arg(call, "path"));
        // 宽目录检索不记作单文件反复查看；只统计指向具体文件（含扩展名）的观察。
        if (path.isEmpty() || (ToolNames.SEARCH_TEXT.equals(name) && !looksLikeFile(path))) {
            return;
        }
        fileObservationCounts.merge(path, 1, Integer::sum);
    }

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
            readFiles.stream().limit(MAX_DISPLAY_READ_FILES).map(InvestigationTracker::shortName).distinct().toList();
        String joined = String.join("、", names);
        return readFiles.size() > MAX_DISPLAY_READ_FILES ? joined + " 等 " + readFiles.size() + " 个文件" : joined;
    }

    private static boolean looksLikeFile(String path) {
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = base.lastIndexOf('.');
        return dot > 0 && dot < base.length() - 1;
    }

    private static String shortName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static void appendPart(List<String> parts, String label, int count) {
        if (count > 0) {
            parts.add(label + " " + count + " 次");
        }
    }

    private static String extractSearchPath(String line) {
        Matcher filesOnly = SEARCH_FILES_ONLY.matcher(line);
        if (filesOnly.matches()) {
            return filesOnly.group(1);
        }
        Matcher content = SEARCH_CONTENT_LINE.matcher(line);
        if (content.matches()) {
            return content.group(1);
        }
        return null;
    }

    private static String arg(ToolCall call, String key) {
        if (call.args() == null) {
            return "";
        }
        return Objects.toString(call.args().get(key), "").strip();
    }

    private static String normalizePath(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }
}
