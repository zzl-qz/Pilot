package com.pilot.server.observability;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunRetrying;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.session.SessionService;
import com.pilot.core.util.PilotTemp;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.RecoveryReportService;
import com.pilot.server.run.RunStateTracker;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * 脱敏诊断包导出服务：汇总运行环境、启动恢复状态、最近脱敏事件与失败请求记录，
 * 并在 JSON AST 层递归兜底脱敏后序列化，确保不泄露凭据且不破坏 JSON 合法性。
 */
@Component
public class DiagnosticsExportService {

    static final int MAX_RECENT_EVENTS = 200; // 导出包含的最近事件上限
    static final int MAX_FAILED_REQUESTS = 50; // 导出包含的失败/重试请求上限
    private static final int MAX_PAYLOAD_SUMMARY_LENGTH = 2_000; // 单条事件载荷脱敏摘要最大字符数
    private static final DateTimeFormatter FILE_TIMESTAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC); // 诊断包文件名时间戳格式

    public record ExportResult(String filename, byte[] payload) {
    }

    public record ExportBundle(Instant exportedAt, String appVersion, String os, String javaVersion, String instanceId,
        String sessionId, RuntimeEnvironment environment, List<SanitizedEvent> recentEvents,
        List<FailedRequest> failedRequests, SanitizedRecovery recovery, boolean sanitized) {
    }

    /** 运行时形态与沙箱状态：排查命令执行与写入受限的第一现场信息。 */
    public record RuntimeEnvironment(String runtime, String dataDir, String tempDir, String sandboxMode,
        boolean sandboxAvailable, String sandboxEnforcement, String sandboxSummary) {
    }

    public record SanitizedEvent(long sequence, Instant timestamp, String type, String runId, String summary) {
    }

    public record FailedRequest(long sequence, Instant timestamp, String runId, String kind, String code,
        String message, Integer attempt, Long delayMs) {
    }

    public record SanitizedRecovery(Instant recoveredAt, String instanceId, String note, boolean completed,
        List<SanitizedRecoveryEntry> entries) {
    }

    public record SanitizedRecoveryEntry(String runId, String sessionId, String step, String lastSuccessfulStep,
        String nextAction, String workspace, String leaseState, Instant updatedAt) {
    }

    private final SessionService sessions; // 会话事件查询服务
    private final RecoveryReportService recovery; // 启动恢复报告服务
    private final RunStateTracker runStates; // 实例标识提供器
    private final JsonMapper mapper; // 诊断包 JSON 序列化器

    public DiagnosticsExportService(SessionService sessions, RecoveryReportService recovery, RunStateTracker runStates,
        JsonMapper mapper) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.recovery = Checks.isNotNull(recovery, "recovery 不能为空");
        this.runStates = Checks.isNotNull(runStates, "runStates 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    /** 默认只导出运行环境和恢复信息，指定会话后才带上它的事件。 */
    public ExportResult export(String sessionId) {
        Instant now = Instant.now();
        String normalizedSessionId = sessionId == null || sessionId.isBlank() ? null : sessionId.trim();
        List<EventEnvelope> allEvents = normalizedSessionId == null ? List.of() : sessions.events(normalizedSessionId);
        List<SanitizedEvent> recentEvents = extractRecentEvents(allEvents);
        List<FailedRequest> failedRequests = extractFailedRequests(allEvents);
        SanitizedRecovery recoveryView = sanitizeRecovery(recovery.latest());
        ExportBundle bundle = new ExportBundle(now, resolveAppVersion(), resolveOs(),
            System.getProperty("java.version", "unknown"), Redaction.text(runStates.instanceId()), normalizedSessionId,
            environment(), recentEvents, failedRequests, recoveryView, true);
        // 在 JSON AST 层逐节点脱敏后再格式化输出，防止正则跨越 JSON 语法边界
        JsonNode scrubbedTree = scrubJsonNode(mapper.valueToTree(bundle));
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(scrubbedTree);
        String filename = "pilot-diagnostics-" + FILE_TIMESTAMP.format(now) + ".json";
        return new ExportResult(filename, json.getBytes(StandardCharsets.UTF_8));
    }

    /** 采集运行时形态与沙箱状态，诊断页与导出包共用同一份口径。 */
    public RuntimeEnvironment environment() {
        String location = DiagnosticsExportService.class.getProtectionDomain().getCodeSource() == null ? ""
            : String.valueOf(DiagnosticsExportService.class.getProtectionDomain().getCodeSource().getLocation());
        String runtime = location.endsWith(".jar") || location.contains(".jar!") ? "jar" : "classes";
        String dataDir = System.getProperty("pilot.data.dir", "");
        String tempDir = PilotTemp.root().toString();
        return new RuntimeEnvironment(runtime, Redaction.text(dataDir), Redaction.text(tempDir),
            OsSandbox.currentMode().name(), OsSandbox.sandboxAvailable(), OsSandbox.enforcement(),
            OsSandbox.platformSandboxSummary());
    }

    /** 取最后一段事件，仍按发生的先后顺序展示。 */
    private List<SanitizedEvent> extractRecentEvents(List<EventEnvelope> events) {
        if (events.isEmpty()) {
            return List.of();
        }
        int start = Math.max(0, events.size() - MAX_RECENT_EVENTS);
        List<SanitizedEvent> result = new ArrayList<>(events.size() - start);
        for (int i = start; i < events.size(); i++) {
            EventEnvelope event = events.get(i);
            result.add(new SanitizedEvent(event.sequence(), event.timestamp(), event.type(),
                Redaction.text(event.runId()), sanitizePayload(event)));
        }
        return result;
    }

    /** 把失败和重试记录单独拎出来，方便查看当时等了多久、为什么又发请求。 */
    private List<FailedRequest> extractFailedRequests(List<EventEnvelope> events) {
        if (events.isEmpty()) {
            return List.of();
        }
        List<FailedRequest> matches = new ArrayList<>();
        for (EventEnvelope event : events) {
            if (event.payload() instanceof RunFailed failed) {
                matches.add(new FailedRequest(event.sequence(), event.timestamp(), Redaction.text(event.runId()),
                    EventType.RUN_FAILED.wireName(), Redaction.text(failed.code()), Redaction.text(failed.message()),
                    null, null));
            } else if (event.payload() instanceof RunRetrying retrying) {
                matches.add(new FailedRequest(event.sequence(), event.timestamp(), Redaction.text(event.runId()),
                    EventType.RUN_RETRYING.wireName(), "RETRYING", Redaction.text(retrying.reason()),
                    retrying.attempt(), retrying.delayMs()));
            }
        }
        // 先从全部事件里找失败，再限制条数，避免被大量普通事件挤掉。
        if (matches.size() <= MAX_FAILED_REQUESTS) {
            return matches;
        }
        return List.copyOf(matches.subList(matches.size() - MAX_FAILED_REQUESTS, matches.size()));
    }

    /** 恢复记录里的工作区和下一步操作也可能包含个人路径。 */
    private SanitizedRecovery sanitizeRecovery(RecoveryReportService.Snapshot snapshot) {
        List<SanitizedRecoveryEntry> entries = snapshot.entries().stream()
            .map(entry -> new SanitizedRecoveryEntry(Redaction.text(entry.runId()), Redaction.text(entry.sessionId()),
                Redaction.text(entry.step()), Redaction.text(entry.lastSuccessfulStep()),
                Redaction.text(entry.nextAction()), Redaction.text(entry.workspace()),
                Redaction.text(entry.leaseState()), entry.updatedAt()))
            .toList();
        return new SanitizedRecovery(snapshot.recoveredAt(), Redaction.text(runStates.instanceId()),
            Redaction.text(snapshot.note()), snapshot.completed(), entries);
    }

    /** 先去掉敏感内容再截短，避免只截到密钥的一部分后认不出来。 */
    private String sanitizePayload(EventEnvelope event) {
        try {
            JsonNode tree = scrubJsonNode(mapper.valueToTree(event.payload()));
            String serialized = mapper.writeValueAsString(tree);
            return serialized.length() <= MAX_PAYLOAD_SUMMARY_LENGTH ? serialized
                : serialized.substring(0, MAX_PAYLOAD_SUMMARY_LENGTH) + "…";
        } catch (Exception ignored) {
            return Redaction.text(String.valueOf(event.payload()));
        }
    }

    /** 沿着 JSON 层次逐项遮盖文本，保留原来的数字和布尔值。 */
    private JsonNode scrubJsonNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isString()) {
            return StringNode.valueOf(Redaction.scrub(node.asString()));
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode child : node) {
                out.add(scrubJsonNode(child));
            }
            return out;
        }
        // 对象的键也可能是用户路径，名字和值都要处理。
        if (!node.isObject()) return node;
        ObjectNode out = mapper.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            out.set(Redaction.scrub(entry.getKey()), scrubJsonNode(entry.getValue()));
        }
        return out;
    }

    private static String resolveAppVersion() {
        Package pkg = DiagnosticsExportService.class.getPackage();
        String version = pkg == null ? null : pkg.getImplementationVersion();
        return version == null || version.isBlank() ? "dev" : version;
    }

    private static String resolveOs() {
        String name = System.getProperty("os.name", "unknown");
        String version = System.getProperty("os.version", "");
        String arch = System.getProperty("os.arch", "");
        return (name + " " + version + (arch.isBlank() ? "" : " (" + arch + ")")).trim();
    }
}
