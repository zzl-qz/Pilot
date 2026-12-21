package com.pilot.core.trace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;

import tools.jackson.databind.ObjectMapper;

/** 每次工具执行一行 JSONL；每行独立追加，携带时间、会话、运行与步号关联键，摘要不落入完整工具输出。 */
public final class JsonlTraceRecorder implements TraceRecorder {
    private final Path file;
    private final ObjectMapper mapper;
    private final String sessionId;
    private final String runId;
    private final AtomicInteger stepCounter = new AtomicInteger();

    public JsonlTraceRecorder(Path file, ObjectMapper mapper) {
        this(file, mapper, "", "");
    }

    public JsonlTraceRecorder(Path file, ObjectMapper mapper, String sessionId, String runId) {
        this.file = file.toAbsolutePath().normalize();
        this.mapper = mapper;
        this.sessionId = sessionId == null ? "" : sessionId.strip();
        this.runId = runId == null ? "" : runId.strip();
    }

    @Override
    public synchronized void record(ToolCall call, String result, long latencyMs) {
        try {
            Files.createDirectories(file.getParent());
            String args = SecretScrubber.scrub(mapper.writeValueAsString(call.args() == null ? Map.of() : call.args()));
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("timestamp", Instant.now().toString());
            record.put("sessionId", sessionId);
            record.put("runId", runId);
            record.put("step", stepCounter.incrementAndGet());
            record.put("callId", call.callId());
            record.put("name", call.name());
            record.put("argsSummary", Texts.oneLine(args, 300));
            record.put("resultSummary", Texts.oneLine(SecretScrubber.scrub(result), 300));
            record.put("latencyMs", latencyMs);
            record.put("decision", decision(result).name());
            String line = mapper.writeValueAsString(record);
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to write tool trace", e);
        }
    }

    /** 写进 trace 的 decision 字段；名字就是落盘的字符串。 */
    private enum Decision {
        EXECUTED, DENIED, FAILED
    }

    private static Decision decision(String result) {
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
