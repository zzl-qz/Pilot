package com.pilot.core.tool.agent;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Copies;

/** /boost 单次运行的假设记录。只有执行器实际交付的观察可以支持结论。 */
@ToolMeta(name = RecordHypothesisTool.NAME, description = "登记或更新竞争假设。确认或证伪需引用本次运行的读文件结果或命令输出，无法验证时保留 OPEN 或 TESTING。",
    readOnly = true)
public final class RecordHypothesisTool extends BoundTool.ReadOnly<RecordHypothesisTool.Args> {
    public static final String NAME = ToolNames.RECORD_HYPOTHESIS;
    private static final Set<String> VALID_STATUSES = Set.of("OPEN", "TESTING", "CONFIRMED", "REFUTED");
    private static final Set<String> VERDICTS = Set.of("CONFIRMED", "REFUTED");
    private static final int MAX_OBSERVATION_CHARS = 4 * 1024 * 1024;
    private static final Pattern COMMAND_OUTPUT_HEADER = Pattern.compile("(?m)^(?:(?:当前)?输出尾部|输出)(?:（[^\\n]*）)?:\\n");

    public record Args(@Param(desc = "更新时指定已有编号，新建可留空自动分配", required = false) String hypothesisId,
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

    public record Entry(String hypothesisId, String title, String status, String falsificationCriteria, String evidence,
        int round, String evidenceCallId, int evidenceVersion, String reason) {
    }

    private static String normalizePathText(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    private record Observation(String path, String digest, String output) {
        String match(String citation) {
            if (path.isEmpty()) {
                return output.lines().map(String::strip)
                    .filter(line -> citation.equals(line) || citation.equals(stripLogLevelPrefix(line))).findFirst()
                    .orElse("");
            }
            String normalizedPath = normalizePathText(path);
            String normalizedCitation = normalizePathText(citation);
            LineRange range = parseLineRange(normalizedPath, normalizedCitation);
            String rangeStartBody = null;
            boolean rangeEndFound = false;
            // 只认 read_file 实际交付的编号行，跳过总行数提示、重复读取提示等元数据。
            for (var lines = output.lines().iterator(); lines.hasNext();) {
                String line = lines.next().strip();
                int separator = line.indexOf(" | ");
                if (separator < 1 || !line.substring(0, separator).chars().allMatch(Character::isDigit)) {
                    continue;
                }
                String lineNum = line.substring(0, separator);
                String body = line.substring(separator + 3).strip();
                String location = path + ":" + lineNum;
                String normalizedLocation = normalizedPath + ":" + lineNum;
                String normalizedL = normalizedPath + ":L" + lineNum;
                String cited = location + " " + body;
                String normalizedCited = normalizedLocation + " " + body;
                String normalizedColonCited = normalizedLocation + ": " + body;
                String normalizedTightColonCited = normalizedLocation + ":" + body;
                if (citation.equals(location) || citation.equals(cited) || citation.equals(line)
                    || normalizedCitation.equals(normalizedLocation) || normalizedCitation.equals(normalizedL)
                    || normalizedCitation.equals(normalizedCited) || normalizedCitation.equals(normalizedColonCited)
                    || normalizedCitation.equals(normalizedTightColonCited)) {
                    return cited;
                }
                if (range != null) {
                    int parsed = parsePositiveInt(lineNum);
                    if (parsed == range.start()) {
                        rangeStartBody = body;
                    }
                    if (parsed == range.end()) {
                        rangeEndFound = true;
                    }
                }
            }
            if (range != null && rangeStartBody != null && rangeEndFound
                && (range.expectedBody().isEmpty() || range.expectedBody().equals(rangeStartBody))) {
                return path + ":" + range.start() + "-" + range.end() + " " + rangeStartBody;
            }
            return "";
        }

        private record LineRange(int start, int end, String expectedBody) {
        }

        private static LineRange parseLineRange(String normalizedPath, String normalizedCitation) {
            String prefix = normalizedPath + ":";
            if (!normalizedCitation.startsWith(prefix)) {
                return null;
            }
            String rest = normalizedCitation.substring(prefix.length());
            int dash = rest.indexOf('-');
            if (dash <= 0 || dash >= rest.length() - 1) {
                return null;
            }
            int start = parseLineNumberToken(rest.substring(0, dash));
            String afterDash = rest.substring(dash + 1);
            int split = findRangeBodySeparator(afterDash);
            String endToken = split < 0 ? afterDash : afterDash.substring(0, split);
            String expectedBody = split < 0 ? "" : stripRangeBodyPrefix(afterDash.substring(split));
            int end = parseLineNumberToken(endToken);
            return start > 0 && end >= start ? new LineRange(start, end, expectedBody) : null;
        }

        private static int parseLineNumberToken(String token) {
            if (token == null || token.isEmpty()) {
                return -1;
            }
            String digits = token.charAt(0) == 'L' || token.charAt(0) == 'l' ? token.substring(1) : token;
            return parsePositiveInt(digits);
        }

        private static int findRangeBodySeparator(String text) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == ':' || Character.isWhitespace(c)) {
                    return i;
                }
            }
            return -1;
        }

        private static String stripRangeBodyPrefix(String raw) {
            String text = raw.strip();
            if (text.startsWith(":")) {
                text = text.substring(1).strip();
            }
            return text;
        }

        private static int parsePositiveInt(String text) {
            if (text == null || text.isEmpty() || text.length() > 9 || !text.chars().allMatch(Character::isDigit)) {
                return -1;
            }
            return Integer.parseInt(text);
        }

        private static String stripLogLevelPrefix(String line) {
            for (String prefix : List.of("[INFO]", "[ERROR]", "[WARNING]", "[WARN]")) {
                if (line.startsWith(prefix) && line.length() > prefix.length()
                    && Character.isWhitespace(line.charAt(prefix.length()))) {
                    return line.substring(prefix.length()).stripLeading();
                }
            }
            return line;
        }
    }

    private final Consumer<Entry> sink;
    private final Function<String, Path> resolvePath;
    private final ReadGuard reads;
    private final Map<String, Entry> ledger = new LinkedHashMap<>();
    private final LinkedHashMap<String, Observation> observations = new LinkedHashMap<>();
    private final Set<String> observedIds = new HashSet<>();
    private final Set<String> commandTasks = new HashSet<>();
    private int observationChars;
    private int version = 1;
    private int sequence;
    private String correction = "";

    public RecordHypothesisTool(Consumer<Entry> sink) {
        this(sink, null, null);
    }

    public RecordHypothesisTool(Consumer<Entry> sink, Function<String, Path> resolvePath, ReadGuard reads) {
        super(Args.class);
        this.sink = sink;
        this.resolvePath = resolvePath;
        this.reads = reads;
    }

    /** 工作区变更或用户纠偏后，旧结论仍保留出处，但不能用旧输出给新结论背书。 */
    public synchronized void invalidateObservations(String steering) {
        version++;
        if (reads != null && !observations.isEmpty()) {
            // 允许重新取证，避免 read_file 的重叠读取提示把新一轮卡在旧视图上。
            reads.invalidateDeliveredViews();
        }
        commandTasks.clear();
        if (steering != null || resolvePath == null || reads == null) {
            observations.clear();
            observedIds.clear();
            observationChars = 0;
        } else {
            // 仅由文件编辑触发的版本刷新：命令输出与被改动文件必须作废，但磁盘内容未变的已读文件观察仍可安全核对，
            // 避免修改测试文件后引用未改动的生产文件行号时被误拒。
            var it = observations.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                Observation obs = entry.getValue();
                if (obs.path().isEmpty() || !currentFile(obs)) {
                    observationChars -= obs.output().length();
                    it.remove();
                }
            }
            observedIds.retainAll(observations.keySet());
        }
        if (steering != null) {
            correction = ToolSupport.evidencePreview(steering, 400);
        }
    }

    /** 由主循环在真实工具执行结束后调用，不接受模型提交的自述、工具参数或未结束命令作为观察。 */
    public synchronized void observe(ToolCall call, String result, boolean running) {
        String id = call.callId();
        if (id == null || id.isBlank() || result == null || result.isBlank()) {
            return;
        }
        String path = "";
        String digest = "";
        if (ToolNames.READ_FILE.equals(call.name())) {
            path = Copies.trimmed(ToolSupport.stringArg(call.args(), "path"));
            if (path.isEmpty() || running) {
                return;
            }
            if (resolvePath != null && reads != null) {
                try {
                    digest = reads.observedDigest(resolvePath.apply(path));
                } catch (RuntimeException inaccessible) {
                    return;
                }
            }
        } else if (ToolNames.RUN_COMMAND.equals(call.name()) || ToolNames.COMMAND_LOGS.equals(call.name())
            || ToolNames.COMMAND_STATUS.equals(call.name())) {
            result = commandOutput(call, result, running);
            if (result.isBlank()) {
                return;
            }
        } else {
            return;
        }
        if (!observedIds.add(id)) {
            // 同一版本的调用 ID 不唯一时，不再用它指向任何一条结果。
            Observation old = observations.remove(id);
            if (old != null) {
                observationChars -= old.output().length();
            }
            return;
        }
        observations.put(id, new Observation(path, digest, result));
        observationChars += result.length();
        while (observationChars > MAX_OBSERVATION_CHARS && observations.size() > 1) {
            observationChars -= observations.pollFirstEntry().getValue().output().length();
        }
    }

    private String commandOutput(ToolCall call, String result, boolean running) {
        result = result.replace("\r\n", "\n");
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

    /** 分配、更新与发布共用同一把锁，确保并发写入的事件顺序与快照一致。 */
    @Override
    public synchronized String execute(Args args) {
        String id = Copies.trimmed(args.hypothesisId());
        Entry previous = ledger.get(id);
        String title = Copies.trimmedOr(args.title(), previous == null ? "" : previous.title());
        if (title.isEmpty()) {
            return "ERROR: 新建假设须提供 title，更新时请指定已有的 hypothesisId。";
        }
        String status =
            Copies.trimmedOr(args.status(), previous == null ? "OPEN" : previous.status()).toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(status)) {
            return "ERROR: status 只支持 OPEN、TESTING、CONFIRMED 或 REFUTED。";
        }
        int lastRound = previous == null ? 1 : previous.round();
        int round = args.round() == null ? lastRound : args.round();
        if (round < lastRound) {
            return "ERROR: round 不得早于当前轮次 " + lastRound + "。";
        }
        String criteria =
            Copies.trimmedOr(args.falsificationCriteria(), previous == null ? "" : previous.falsificationCriteria());
        String reason = Copies.trimmedOr(args.reason(), previous == null ? "" : previous.reason());
        String evidence = Copies.trimmedOr(args.evidence(), previous == null ? "" : previous.evidence());
        String callId = Copies.trimmed(args.evidenceCallId());
        boolean revised = previous != null && VERDICTS.contains(previous.status()) && (!previous.status().equals(status)
            || !title.equals(previous.title()) || !criteria.equals(previous.falsificationCriteria()));
        if (revised) {
            if (round == lastRound || Copies.trimmed(args.reason()).isEmpty()) {
                return "ERROR: 重开或改判已结案假设须提高 round 并用 reason 说明新反例或纠偏理由。";
            }
            if (VERDICTS.contains(status) && Copies.trimmed(args.evidence()).isEmpty()) {
                return "ERROR: 改判须提供新的 evidence，或先重开为 TESTING。";
            }
        }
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
            String matched = "";
            String source = "";
            Observation matchedObs = null;
            for (var item : observations.entrySet()) {
                if (!callId.isEmpty() && !callId.equals(item.getKey())) {
                    continue;
                }
                Observation candidate = item.getValue();
                String quote = candidate.match(evidence);
                if (quote.isEmpty()) {
                    continue;
                }
                if (!source.isEmpty()) {
                    boolean sameUnchangedFile = matchedObs != null && !matchedObs.path().isEmpty()
                        && normalizePathText(matchedObs.path()).equals(normalizePathText(candidate.path()))
                        && matchedObs.digest().equals(candidate.digest())
                        && normalizePathText(matched).equals(normalizePathText(quote));
                    if (!sameUnchangedFile) {
                        return "ERROR: 多次工具调用包含相同观察，请用 evidenceCallId 指定其中一次。";
                    }
                }
                source = item.getKey();
                matched = quote;
                matchedObs = candidate;
            }
            if (source.isEmpty()) {
                return "ERROR: 无法在当前版本核对 evidence。引用已读的文件路径:行号或命令输出的一行原文，推断写在 reason。";
            }
            Observation observation = observations.get(source);
            if (revised && source.equals(previous.evidenceCallId()) && matched.equals(previous.evidence())) {
                return "ERROR: 改判不能复用同一次调用的同一条观察，请提供反例或先重开为 TESTING。";
            }
            if (!observation.path().isEmpty() && !currentFile(observation)) {
                return "ERROR: 证据文件已变化，请重新读取并引用新的观察。";
            }
            callId = source;
            evidence = matched;
            evidenceVersion = version;
        }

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

    private boolean currentFile(Observation source) {
        if (resolvePath == null || reads == null) {
            return resolvePath == null && reads == null;
        }
        try {
            Path file = resolvePath.apply(source.path());
            return reads.isObserved(file) && source.digest().equals(reads.observedDigest(file)) && reads.isFresh(file);
        } catch (RuntimeException inaccessible) {
            return false;
        }
    }

    public synchronized List<Entry> snapshot() {
        return List.copyOf(ledger.values());
    }

    /** 与客观工具输出分开，避免复核者把登记的状态当成独立证据。 */
    public synchronized String reviewNotes() {
        StringBuilder notes = new StringBuilder();
        if (!correction.isBlank()) {
            notes.append("用户最新补充　").append(correction).append('\n');
        }
        for (Entry entry : ledger.values()) {
            notes.append(entry.hypothesisId()).append(" [").append(entry.status()).append("] ")
                .append(ToolSupport.evidencePreview(entry.title(), 160)).append("　证伪条件　")
                .append(ToolSupport.evidencePreview(entry.falsificationCriteria(), 160));
            if (!entry.evidenceCallId().isEmpty()) {
                notes.append(entry.evidenceVersion() == version ? "　引用 " : "　历史引用，须复核 ").append(entry.evidenceCallId())
                    .append(" v").append(entry.evidenceVersion()).append(' ')
                    .append(ToolSupport.evidencePreview(entry.evidence(), 240));
            }
            notes.append('\n');
        }
        return notes.toString().strip();
    }
}
