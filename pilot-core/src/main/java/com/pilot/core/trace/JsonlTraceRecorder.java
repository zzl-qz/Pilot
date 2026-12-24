package com.pilot.core.trace;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 JSONL 文件的运行轨迹记录器
 * <p>
 * 每次工具执行独立追加一行 JSON，携带时间、会话、运行与步号关联键，
 * 入参与结果均先脱敏再截断为单行摘要，不落入完整工具输出。
 */
public class JsonlTraceRecorder implements TraceRecorder {

    private static final int MAX_SUMMARY_CHARS = 300; // 参数与结果摘要最大字符数

    private final Path file; // 规范化后的轨迹落盘文件路径
    private final ObjectMapper mapper; // JSON 序列化器
    private final String sessionId; // 会话关联标识
    private final String runId; // 单次运行关联标识
    private final AtomicInteger stepCounter = new AtomicInteger(); // 单次运行内递增工具步号

    public JsonlTraceRecorder(Path file, ObjectMapper mapper) {
        this(file, mapper, "", "");
    }

    /**
     * 构造带会话与运行关联键的轨迹记录器，提前把落盘路径规范化
     */
    public JsonlTraceRecorder(Path file, ObjectMapper mapper, String sessionId, String runId) {
        this.file = Checks.isNotNull(file, "轨迹文件路径 file 不能为空").toAbsolutePath().normalize();
        this.mapper = Checks.isNotNull(mapper, "JSON 序列化器 mapper 不能为空");
        this.sessionId = Copies.trimmed(sessionId);
        this.runId = Copies.trimmed(runId);
    }

    /**
     * 将单次工具调用脱敏截断后以一行 JSON 追加写入轨迹文件（加锁保证并发写不交错）
     */
    @Override
    public synchronized void record(ToolCall call, String result, long latencyMs) {
        Checks.isNotNull(call, "工具调用 call 不能为空");
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            // 1. 脱敏并拼装单条工具轨迹字段
            Map<String, Object> callArgs = call.args() == null ? Map.of() : call.args();
            String scrubbedArgs = SecretScrubber.scrub(mapper.writeValueAsString(callArgs));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("sessionId", sessionId);
            entry.put("runId", runId);
            entry.put("step", stepCounter.incrementAndGet());
            entry.put("callId", call.callId());
            entry.put("name", call.name());
            entry.put("argsSummary", Texts.oneLine(scrubbedArgs, MAX_SUMMARY_CHARS));
            entry.put("resultSummary", Texts.oneLine(SecretScrubber.scrub(result), MAX_SUMMARY_CHARS));
            entry.put("latencyMs", latencyMs);
            entry.put("decision", resolveDecision(result).name());

            // 2. 以 UTF-8 追加一行 JSONL 记录
            String line = mapper.writeValueAsString(entry);
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        } catch (IOException ioError) {
            throw new IllegalStateException("Unable to write tool trace", ioError);
        }
    }

    /**
     * 落盘到 trace 的决策状态枚举，名称直接作为序列化值
     */
    private enum Decision {
        EXECUTED, DENIED, FAILED
    }

    /**
     * 根据工具返回文案前缀判断本次调用属于正常执行、被拒绝还是执行失败
     */
    private static Decision resolveDecision(String result) {
        if (result == null) {
            return Decision.EXECUTED;
        }
        if (ToolResults.isDenied(result)) {
            return Decision.DENIED;
        }
        if (ToolResults.isError(result)) {
            return Decision.FAILED;
        }
        return Decision.EXECUTED;
    }
}
