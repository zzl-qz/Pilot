package com.pilot.core.tool.agent;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * /boost 单次运行的假设记录工具：仅允许使用执行器实际交付的工具观察支持确认或证伪结论
 */
@ToolMeta(name = RecordHypothesisTool.NAME,
        description = "登记或更新竞争假设。确认或证伪需引用本次运行的读文件结果或命令输出，无法验证时保留 OPEN 或 TESTING。",
        readOnly = true)
public class RecordHypothesisTool extends BoundTool.ReadOnly<RecordHypothesisTool.Args> {

    public static final String NAME = ToolNames.RECORD_HYPOTHESIS; // 工具注册名称

    private static final Set<String> VALID_STATUSES = Set.of("OPEN", "TESTING", "CONFIRMED", "REFUTED"); // 允许的假设状态集合
    private static final Set<String> VERDICTS = Set.of("CONFIRMED", "REFUTED"); // 必须携带实证核验的终态集合
    private static final int MAX_OBSERVATION_CHARS = 4 * 1024 * 1024; // 观察缓存总字符上限（4 MiB）
    private static final Pattern COMMAND_OUTPUT_HEADER = Pattern.compile("(?m)^(?:(?:当前)?输出尾部|输出)(?:（[^\\n]*）)?:\\n"); // 命令结果正文起始头

    public record Args(
            @Param(desc = "更新时指定已有编号，新建可留空自动分配", required = false) String hypothesisId,
            @Param(desc = "新建时必填的假设论断，更新时省略的字段沿用原值", required = false) String title,
            @Param(desc = "OPEN / TESTING / CONFIRMED / REFUTED", required = false) String status,
            @Param(desc = "哪种观察会推翻这个解释", required = false) String falsificationCriteria,
            @Param(desc = "read_file 已交付的文件路径:行号，或 run_command / command_status / command_logs 输出中的一行原文",
                    required = false) String evidence,
            @Param(desc = "验证轮次，从 1 开始。重开或改判须增加轮次", min = 1, required = false) Integer round,
            @Param(desc = "证据对应的工具调用 ID。原文可唯一定位时可省略", required = false) String evidenceCallId,
            @Param(desc = "解释观察如何支持或推翻假设。重开或改判时须说明理由", required = false) String reason) {
        public Args(String hypothesisId, String title, String status, String falsificationCriteria, String evidence,
                    Integer round) {
            this(hypothesisId, title, status, falsificationCriteria, evidence, round, null, null);
        }
    }

    /**
     * 已登记的假设账本条目（跨模块事件发布契约）
     */
    public record Entry(
            String hypothesisId,
            String title,
            String status,
            String falsificationCriteria,
            String evidence,
            int round,
            String evidenceCallId,
            int evidenceVersion,
            String reason) {
    }

    @Getter
    private static class EvidenceResolution {
        private final String error; // 核验失败时的错误文本
        private final String callId; // 命中的工具调用 ID
        private final String matchedQuote; // 规范化后的命中原文

        private EvidenceResolution(String error, String callId, String matchedQuote) {
            this.error = error;
            this.callId = callId;
            this.matchedQuote = matchedQuote;
        }

        static EvidenceResolution fail(String error) {
            return new EvidenceResolution(error, "", "");
        }

        static EvidenceResolution ok(String callId, String matchedQuote) {
            return new EvidenceResolution(null, callId, matchedQuote);
        }
    }

    private final Consumer<Entry> sink; // 假设变更发布回调（可空）
    private final Function<String, Path> resolvePath; // 相对路径解析器（可空）
    private final ReadGuard reads; // 读文件新鲜度与摘要守卫（可空）
    private final Map<String, Entry> ledger = new LinkedHashMap<>(); // 假设编号 -> 最新条目
    private final LinkedHashMap<String, HypothesisObservation> observations = new LinkedHashMap<>(); // callId -> 当前版本有效观察
    private final Set<String> observedIds = new HashSet<>(); // 当前版本已见过的 callId（用于拦截复用）
    private final Set<String> commandTasks = new HashSet<>(); // 本次运行启动的后台命令任务 ID
    private int observationChars; // 当前观察缓存总字符数
    private int version = 1; // 观察版本号
    private int sequence; // 自动分配假设编号递增计数
    private String correction = ""; // 最近一次用户纠偏补充

    public RecordHypothesisTool(Consumer<Entry> sink) {
        this(sink, null, null);
    }

    public RecordHypothesisTool(Consumer<Entry> sink, Function<String, Path> resolvePath, ReadGuard reads) {
        super(Args.class);
        this.sink = sink;
        this.resolvePath = resolvePath;
        this.reads = reads;
    }

    /**
     * 工作区变更或用户纠偏后推进观察版本：旧结论保留出处，但禁止再拿旧输出给新结论背书
     */
    public synchronized void invalidateObservations(String steering) {
        version++;
        if (reads != null && !observations.isEmpty()) {
            // 允许重新取证，避免 read_file 的重叠读取提示把新一轮卡在旧视图上
            reads.invalidateDeliveredViews();
        }
        commandTasks.clear();
        if (steering != null || resolvePath == null || reads == null) {
            observations.clear();
            observedIds.clear();
            observationChars = 0;
        } else {
            // 仅由文件编辑触发的版本刷新：作废命令输出与被改文件，保留磁盘未变的已读文件观察
            pruneStaleObservations();
        }
        if (steering != null) correction = ToolSupport.evidencePreview(steering, 400);
    }

    // 逐条剔除命令输出以及磁盘内容已变动的文件观察，并同步更新缓存字符数
    private void pruneStaleObservations() {
        var it = observations.entrySet().iterator();
        while (it.hasNext()) {
            HypothesisObservation obs = it.next().getValue();
            if (!obs.getPath().isEmpty() && currentFile(obs)) continue;
            observationChars -= obs.getOutput().length();
            it.remove();
        }
        observedIds.retainAll(observations.keySet());
    }

    /**
     * 由主循环在真实工具执行结束后登记观察，不接受模型自述、工具参数或未结束命令作为证据
     */
    public synchronized void observe(ToolCall call, String result, boolean running) {
        String id = call.callId();
        if (id == null || id.isBlank() || result == null || result.isBlank()) return;
        String path = "";
        String digest = "";
        if (ToolNames.READ_FILE.equals(call.name())) {
            path = Copies.trimmed(ToolSupport.stringArg(call.args(), "path"));
            if (path.isEmpty() || running) return;
            Optional<String> resolved = resolveObservedDigest(path);
            if (resolved.isEmpty()) return;
            digest = resolved.get();
        } else if (ToolNames.RUN_COMMAND.equals(call.name()) || ToolNames.COMMAND_LOGS.equals(call.name())
                || ToolNames.COMMAND_STATUS.equals(call.name())) {
            result = commandOutput(call, result, running);
            if (result.isBlank()) return;
        } else {
            return;
        }

        if (!observedIds.add(id)) {
            // 同一版本的调用 ID 不唯一时作废该 ID，防止证据静默重定向
            HypothesisObservation old = observations.remove(id);
            if (old != null) observationChars -= old.getOutput().length();
            return;
        }
        observations.put(id, new HypothesisObservation(path, digest, result));
        observationChars += result.length();
        while (observationChars > MAX_OBSERVATION_CHARS && observations.size() > 1) {
            observationChars -= observations.pollFirstEntry().getValue().getOutput().length();
        }
    }

    // 从 ReadGuard 取当前文件的内容摘要，路径越界或不可读时返回空跳过登记
    private Optional<String> resolveObservedDigest(String path) {
        if (resolvePath == null || reads == null) return Optional.of("");
        try {
            String digest = reads.observedDigest(resolvePath.apply(path));
            return Optional.of(digest == null ? "" : digest);
        } catch (RuntimeException inaccessible) {
            return Optional.empty();
        }
    }

    /**
     * 分配、更新与发布共用同一把锁，确保并发写入的事件顺序与快照一致
     */
    @Override
    public synchronized String execute(Args args) {
        // 更新已有假设可以只传改动的部分，新建时至少要说清楚在验证什么
        String id = Copies.trimmed(args.hypothesisId());
        Entry previous = ledger.get(id);
        String title = Copies.trimmedOr(args.title(), previous == null ? "" : previous.title());
        if (title.isEmpty()) {
            return "ERROR: 新建假设须提供 title，更新时请指定已有的 hypothesisId。";
        }
        String status = Copies.trimmedOr(args.status(), previous == null ? "OPEN" : previous.status())
                .toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(status)) {
            return "ERROR: status 只支持 OPEN、TESTING、CONFIRMED 或 REFUTED。";
        }
        int lastRound = previous == null ? 1 : previous.round();
        int round = args.round() == null ? lastRound : args.round();
        if (round < lastRound) {
            return "ERROR: round 不得早于当前轮次 " + lastRound + "。";
        }

        String criteria = Copies.trimmedOr(args.falsificationCriteria(),
                previous == null ? "" : previous.falsificationCriteria());
        String reason = Copies.trimmedOr(args.reason(), previous == null ? "" : previous.reason());
        String evidence = Copies.trimmedOr(args.evidence(), previous == null ? "" : previous.evidence());
        String callId = Copies.trimmed(args.evidenceCallId());

        // 已经下过结论后再改标题或推翻条件，也属于改口，要和上一轮分开记
        boolean revised = previous != null && VERDICTS.contains(previous.status())
                && (!previous.status().equals(status) || !title.equals(previous.title())
                || !criteria.equals(previous.falsificationCriteria()));
        String revisionError = validateRevision(revised, round, lastRound, status, args);
        if (revisionError != null) return revisionError;

        // 还在调查时可以保留原证据。要下结论，或指定了工具调用，就得回到那次实际输出核对
        int evidenceVersion = 0;
        if (!VERDICTS.contains(status) && callId.isEmpty()) {
            if (previous != null && evidence.equals(previous.evidence())) {
                callId = previous.evidenceCallId();
                evidenceVersion = previous.evidenceVersion();
            }
        } else {
            if (criteria.isEmpty() || evidence.isEmpty()) {
                return "ERROR: 结论须提供 falsificationCriteria 和 evidence。尚无证据时请保持 OPEN 或 TESTING。";
            }
            if (callId.isEmpty() && previous != null && Copies.trimmed(args.evidence()).isEmpty()) {
                callId = previous.evidenceCallId();
            }
            EvidenceResolution verified = verifyEvidence(evidence, callId, revised, previous);
            if (verified.getError() != null) {
                return verified.getError();
            }
            callId = verified.getCallId();

            // 只保存工具结果里真正找到的原话，不能把模型补写的内容也当成证据
            evidence = verified.getMatchedQuote();
            evidenceVersion = version;
        }

        // 确认这一条能写进去以后再分配编号，避免失败的请求占用编号
        if (id.isEmpty()) {
            do {
                id = "H" + ++sequence;
            } while (ledger.containsKey(id));
        }
        Entry entry = new Entry(id, title, status, criteria, ToolSupport.scrubEvidence(evidence), round, callId,
                evidenceVersion, ToolSupport.scrubEvidence(reason));
        ledger.put(id, entry);
        if (sink != null) {
            sink.accept(entry);
        }
        return "已登记假设 " + id + " [" + status + "] R" + round + "：" + title + "（当前账本共 " + ledger.size() + " 条假设）"
                + (callId.isEmpty() ? "" : "\n来源 " + callId + " v" + evidenceVersion + "：" + entry.evidence());
    }

    public synchronized List<Entry> snapshot() {
        return List.copyOf(ledger.values());
    }

    /**
     * 与客观工具输出分开呈现假设账本，避免复核者把登记状态误当成独立证据
     */
    public synchronized String reviewNotes() {
        StringBuilder notes = new StringBuilder();
        if (!correction.isBlank()) {
            notes.append("用户最新补充　").append(correction).append('\n');
        }
        for (Entry entry : ledger.values()) {
            notes.append(entry.hypothesisId()).append(" [").append(entry.status()).append("] ")
                    .append(ToolSupport.evidencePreview(entry.title(), 160)).append("　证伪条件　")
                    .append(ToolSupport.evidencePreview(entry.falsificationCriteria(), 160));
            appendEntryReference(notes, entry);
            notes.append('\n');
        }
        return notes.toString().strip();
    }

    // 把假设引用的 callId 和版本附到复核笔记后面，跨版本的旧引用标明“历史引用，须复核”
    private void appendEntryReference(StringBuilder notes, Entry entry) {
        if (entry.evidenceCallId().isEmpty()) return;
        notes.append(entry.evidenceVersion() == version ? "　引用 " : "　历史引用，须复核 ")
                .append(entry.evidenceCallId())
                .append(" v").append(entry.evidenceVersion()).append(' ')
                .append(ToolSupport.evidencePreview(entry.evidence(), 240));
    }

    // 校验已结案假设的重开/改判规则：必须递增 round、写明 reason，改判终态还须给新证据
    private static String validateRevision(boolean revised, int round, int lastRound, String status, Args args) {
        if (!revised) return null;
        if (round == lastRound || Copies.trimmed(args.reason()).isEmpty()) {
            return "ERROR: 重开或改判已结案假设须提高 round 并用 reason 说明新反例或纠偏理由。";
        }
        if (VERDICTS.contains(status) && Copies.trimmed(args.evidence()).isEmpty()) {
            return "ERROR: 改判须提供新的 evidence，或先重开为 TESTING。";
        }
        return null;
    }

    // 在当前版本的真实工具观察里核验 evidence：要求唯一命中、改判不得复用旧证据、且证据文件尚未变动
    private EvidenceResolution verifyEvidence(String evidence, String requestedCallId, boolean revised, Entry previous) {
        // 扫描全部（或指定 callId 的）观察，多次调用命中不同来源时要求显式传 evidenceCallId 消歧
        String matched = "";
        String source = "";
        HypothesisObservation matchedObs = null;
        for (var item : observations.entrySet()) {
            if (!requestedCallId.isEmpty() && !requestedCallId.equals(item.getKey())) continue;
            HypothesisObservation candidate = item.getValue();
            String quote = candidate.match(evidence);
            if (quote.isEmpty()) continue;
            if (!source.isEmpty() && !isSameUnchangedFile(matchedObs, matched, candidate, quote)) {
                return EvidenceResolution.fail("ERROR: 多次工具调用包含相同观察，请用 evidenceCallId 指定其中一次。");
            }
            source = item.getKey();
            matched = quote;
            matchedObs = candidate;
        }

        // 核对确实命中，且不违反改判不复用旧证据、证据文件新鲜未改这两条红线
        if (source.isEmpty()) {
            return EvidenceResolution.fail("ERROR: 无法在当前版本核对 evidence。引用已读的文件路径:行号或命令输出的一行原文，推断写在 reason。");
        }
        HypothesisObservation observation = observations.get(source);
        if (revised && source.equals(previous.evidenceCallId()) && matched.equals(previous.evidence())) {
            return EvidenceResolution.fail("ERROR: 改判不能复用同一次调用的同一条观察，请提供反例或先重开为 TESTING。");
        }
        if (!observation.getPath().isEmpty() && !currentFile(observation)) {
            return EvidenceResolution.fail("ERROR: 证据文件已变化，请重新读取并引用新的观察。");
        }
        return EvidenceResolution.ok(source, matched);
    }

    // 两次 read_file 读到的是同一个没改过的文件和同一行原文时，视为等价观察不算歧义
    private static boolean isSameUnchangedFile(
            HypothesisObservation matchedObs, String matched, HypothesisObservation candidate, String quote) {
        return matchedObs != null && !matchedObs.getPath().isEmpty()
                && HypothesisObservation.normalizePathText(matchedObs.getPath())
                .equals(HypothesisObservation.normalizePathText(candidate.getPath()))
                && matchedObs.getDigest().equals(candidate.getDigest())
                && HypothesisObservation.normalizePathText(matched)
                .equals(HypothesisObservation.normalizePathText(quote));
    }

    // 只收割本次运行自己发起且已结束命令的正文输出（裁掉元数据头，且不收其他会话任务日志）
    private String commandOutput(ToolCall call, String result, boolean running) {
        result = result.replace("\r\n", "\n");

        // run_command 登记本轮启动的任务 ID；command_logs/status 只认本轮登记过且无跨会话 ownerSessionId 的任务
        if (ToolNames.RUN_COMMAND.equals(call.name())) {
            String taskId = ToolResults.commandTaskId(result);
            if (!taskId.isBlank()) {
                commandTasks.add(taskId);
            }
        } else if (!commandTasks.contains(ToolSupport.stringArg(call.args(), "taskId"))
                || !Copies.trimmed(ToolSupport.stringArg(call.args(), "ownerSessionId")).isEmpty()) {
            return "";
        }
        if (running) {
            return "";
        }
        Matcher header = COMMAND_OUTPUT_HEADER.matcher(result);
        return header.find() ? result.substring(header.end()) : "";
    }

    // 复查文件观察对应的磁盘文件摘要与新鲜度是否仍与读取当时一致
    private boolean currentFile(HypothesisObservation source) {
        if (resolvePath == null || reads == null) {
            return resolvePath == null && reads == null;
        }
        try {
            Path file = resolvePath.apply(source.getPath());
            return reads.isObserved(file) && source.getDigest().equals(reads.observedDigest(file))
                    && reads.isFresh(file);
        } catch (RuntimeException inaccessible) {
            return false;
        }
    }
}
