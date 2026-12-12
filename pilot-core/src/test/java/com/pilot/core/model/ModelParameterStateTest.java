package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class ModelParameterStateTest {
    private static ModelClientException rejected(String field) {
        return ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1,
            "{\"error\":{\"param\":\"" + field + "\",\"message\":\"Unsupported parameter\"}}");
    }

    @Test
    void aRefusedToolChoiceMustNotExposeToolsInARestrictedRequest() {
        var state = new ModelParameterState();
        state.reject("tool_choice");
        var body = new LinkedHashMap<String, Object>();
        body.put("tools", List.of("write"));
        body.put("tool_choice", "none");
        body.put("tool_stream", true);
        state.project(body, true, false);
        Assertions.assertTrue(body.isEmpty());
    }

    @Test
    void matchesOnlyPresentOptionalFieldsAndProjectKeepsSiblingOptions() {
        for (String field : List.of("include", "reasoning", "reasoning.enabled", "reasoning.summary",
            "reasoning.effort", "thinking.clear_thinking", "reasoning_split", "reasoning_format", "enable_thinking",
            "include_reasoning", "preserve_thinking")) {
            var state = new ModelParameterState();
            var request = new LinkedHashMap<String, Object>();
            request.put("reasoning", Map.of("enabled", true, "effort", "high", "summary", "auto"));
            request.put("thinking", Map.of("type", "enabled", "clear_thinking", false));
            request.put("include", List.of("reasoning.encrypted_content"));
            request.put("reasoning_split", true);
            request.put("reasoning_format", "parsed");
            request.put("enable_thinking", true);
            request.put("include_reasoning", true);
            request.put("preserve_thinking", true);
            state.project(request, false, false);
            assertTrue(state.rejectSent(rejected(field)), field);
            assertFalse(state.rejectSent(rejected(field)), "不能复用同一拒绝");
            assertEquals(Set.of(field), state.rejected());
            state.project(request, false, false);
            if (field.contains(".")) {
                String[] parts = field.split("\\.");
                Map<?, ?> siblings = (Map<?, ?>)request.get(parts[0]);
                assertFalse(siblings.containsKey(parts[1]));
                assertFalse(siblings.isEmpty());
            } else {
                assertFalse(request.containsKey(field));
            }
            if ("reasoning".equals(field)) {
                assertFalse(state.rejectSent(rejected("reasoning.effort")), "父字段未发时不能禁用子字段");
            }
        }
    }

    @Test
    void unrequestedCacheControlsAndEncryptedIncludeMustNotBeInferred() {
        var state = new ModelParameterState();
        var request = new LinkedHashMap<String, Object>();
        request.put("include", List.of("web_search_call.action.sources"));
        state.project(request, false, true);
        assertFalse(state.rejectSent(rejected("cache_control")));
        state.project(request, false, false);
        assertFalse(state.rejectSent(rejected("reasoning.encrypted_content")));
        request.put("include", List.of("reasoning.encrypted_content"));
        state.project(request, false, false);
        assertTrue(state.rejectSent(rejected("reasoning.encrypted_content")));
        assertTrue(state.disabled("include"));
        state.project(request, false, false);
        assertFalse(request.containsKey("include"));
    }

    @Test
    void rejectedNoneRemovesToolsWhileConcurrentRequestsCanOnlyDisableTheirOwnParameters() throws Exception {
        var state = new ModelParameterState();
        var compact = new LinkedHashMap<String, Object>();
        compact.put("tools", List.of(Map.of("name", "edit_file")));
        compact.put("tool_stream", true);
        compact.put("tool_choice", "none");
        state.project(compact, true, false);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            assertFalse(pool.submit(() -> {
                state.project(new LinkedHashMap<>(Map.of("reasoning_effort", "high")), false, false);
                return state.rejectSent(rejected("tool_choice"));
            }).get());
        }
        assertTrue(state.rejectSent(rejected("tool_choice")));
        state.project(compact, true, false);
        assertFalse(compact.containsKey("tools"));
        assertFalse(compact.containsKey("tool_stream"));
        assertFalse(compact.containsKey("tool_choice"));
        var main = new LinkedHashMap<String, Object>();
        main.put("tools", List.of(Map.of("name", "edit_file")));
        state.project(main, false, false);
        assertTrue(main.containsKey("tools"));
    }

    @Test
    void matchesQualifiedNamesAndQuotedErrorParametersWithoutGuessingFromAnotherField() {
        for (String message : List.of("Unknown parameter: 'reasoning.summary'",
            "Unsupported parameter: " + (char)96 + "reasoning.summary" + (char)96,
            "{\"error\":{\"parameter\":\"reasoning.summary\",\"message\":\"Unknown field\"}}")) {
            var failure = ModelClientException.httpError(ModelFailureKind.PERMANENT, 422, -1, message);
            assertTrue(ModelHttp.rejectsParameter(failure, "reasoning.summary"));
            assertFalse(ModelHttp.rejectsParameter(failure, "reasoning"));
            assertFalse(ModelHttp.rejectsParameter(failure, "summary"));
        }
        for (String message : List.of("Unsupported value for reasoning.summary",
            "Unsupported parameter: 'other'. Use reasoning.summary instead",
            "{'param':'other','message':'unsupported parameter reasoning.summary'}",
            "Unknown parameter: 'reasoning.summary_format'")) {
            var failure = ModelClientException.httpError(ModelFailureKind.PERMANENT, 400, -1, message);
            assertFalse(ModelHttp.rejectsParameter(failure, "reasoning.summary"), message);
        }
    }
}
