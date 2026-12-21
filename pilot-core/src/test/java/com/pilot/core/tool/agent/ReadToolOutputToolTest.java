// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.runtime.ToolCallJournal;

class ReadToolOutputToolTest {

    @Test
    void clampsOversizedLimitWithNoticeInsteadOfErrorAcrossAllReadModes() {
        String longPayload = "0123456789".repeat(2_000) + "\nTAIL_MARKER\n";
        ReadToolOutputTool tool = new ReadToolOutputTool(new InMemoryJournal("run-1", "call-1", longPayload));

        String offsetResult =
            tool.execute(Map.of("run_id", "run-1", "call_id", "call-1", "offset", 0, "limit", 50_000));
        assertFalse(offsetResult.startsWith("ERROR:"), offsetResult);
        assertTrue(offsetResult.startsWith("offset=0 next_offset=16000 total=" + longPayload.length() + " eof=false"),
            offsetResult);
        assertTrue(offsetResult.contains("50000") && offsetResult.contains("16000"), offsetResult);
        int bodyStart = offsetResult.indexOf('\n') + 1;
        assertEquals(ReadToolOutputTool.MAX_LIMIT, offsetResult.substring(bodyStart).length());

        String queryResult =
            tool.execute(Map.of("run_id", "run-1", "call_id", "call-1", "query", "TAIL_MARKER", "limit", 25_000));
        assertFalse(queryResult.startsWith("ERROR:"), queryResult);
        assertTrue(queryResult.contains("TAIL_MARKER") && queryResult.contains("16000"), queryResult);

        String lineResult = tool.execute(
            Map.of("run_id", "run-1", "call_id", "call-1", "line_start", 1, "line_count", 2, "limit", 32_000));
        assertFalse(lineResult.startsWith("ERROR:"), lineResult);
        assertTrue(lineResult.contains("line_start=1") && lineResult.contains("16000"), lineResult);
    }

    @Test
    void returnsClampedEofWithTailPreviewWhenOffsetReachesOrExceedsLongOutput() {
        String tail = "FINAL_DIAGNOSTIC_LINE_999";
        String content = "A".repeat(1_200) + tail;
        int total = content.length();
        ReadToolOutputTool tool = new ReadToolOutputTool(new InMemoryJournal("run-2", "call-2", content));

        String atEnd = tool.execute(Map.of("run_id", "run-2", "call_id", "call-2", "offset", total));
        assertFalse(atEnd.startsWith("ERROR:"), atEnd);
        assertTrue(atEnd.startsWith("offset=" + total + " next_offset=" + total + " total=" + total + " eof=true"),
            atEnd);
        assertTrue(atEnd.endsWith(tail) && atEnd.contains("末尾 500 字符预览"), atEnd);

        String beyondEnd =
            tool.execute(Map.of("run_id", "run-2", "call_id", "call-2", "offset", total + 9_999, "limit", 99_999));
        assertFalse(beyondEnd.startsWith("ERROR:"), beyondEnd);
        assertTrue(beyondEnd.startsWith("offset=" + total + " next_offset=" + total + " total=" + total + " eof=true"),
            beyondEnd);
        assertTrue(beyondEnd.contains("16000") && beyondEnd.endsWith(tail), beyondEnd);
        String previewPayload = beyondEnd.substring(beyondEnd.lastIndexOf('\n') + 1);
        assertEquals(ReadToolOutputTool.EOF_TAIL_PREVIEW_CHARS, previewPayload.length());
    }

    @Test
    void returnsClampedEofForShortAndEmptyOutputs() {
        String shortContent = "short-tail";
        ReadToolOutputTool shortTool = new ReadToolOutputTool(new InMemoryJournal("run-3", "call-3", shortContent));
        String shortBeyond = shortTool.execute(Map.of("run_id", "run-3", "call_id", "call-3", "offset", 100));
        assertFalse(shortBeyond.startsWith("ERROR:"), shortBeyond);
        assertTrue(shortBeyond.startsWith("offset=10 next_offset=10 total=10 eof=true"), shortBeyond);
        assertTrue(shortBeyond.endsWith(shortContent), shortBeyond);

        ReadToolOutputTool emptyTool = new ReadToolOutputTool(new InMemoryJournal("run-4", "call-4", ""));
        String emptyBeyond = emptyTool.execute(Map.of("run_id", "run-4", "call_id", "call-4", "offset", 5));
        assertFalse(emptyBeyond.startsWith("ERROR:"), emptyBeyond);
        assertTrue(emptyBeyond.startsWith("offset=0 next_offset=0 total=0 eof=true"), emptyBeyond);
    }

    @Test
    void stillRejectsNegativeOffsetAndNonPositiveLimit() {
        ReadToolOutputTool tool = new ReadToolOutputTool(new InMemoryJournal("run-5", "call-5", "hello"));
        assertTrue(tool.execute(Map.of("run_id", "run-5", "call_id", "call-5", "offset", -1)).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("run_id", "run-5", "call_id", "call-5", "limit", 0)).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("run_id", "run-5", "call_id", "call-5", "limit", -10)).startsWith("ERROR:"));
    }

    private static final class InMemoryJournal implements ToolCallJournal {
        private final Map<String, String> store = new ConcurrentHashMap<>();

        private InMemoryJournal(String runId, String callId, String content) {
            store.put(runId + "|" + callId, content);
        }

        @Override
        public Optional<Recorded> replay(String targetRunId, ToolCall call) {
            return Optional.empty();
        }

        @Override
        public void record(String targetRunId, ToolCall call, String result, List<String> changedPaths,
            List<String> checks, boolean replayable) {
        }

        @Override
        public void recordObservation(String targetRunId, ToolCall call, String result) {
            store.put(targetRunId + "|" + call.callId(), result);
        }

        @Override
        public Optional<String> observation(String targetRunId, String targetCallId) {
            return Optional.ofNullable(store.get(targetRunId + "|" + targetCallId));
        }

        @Override
        public int deleteBySession(String sessionId) {
            return 0;
        }
    }
}
