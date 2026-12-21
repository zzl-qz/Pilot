package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class ToolJsonRepairTest {
    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void repairsDoubleEncodedRawControlCharsAndWindowsBackslashesDeterministically() {
        Map<String, Object> doubleEncoded =
            ModelHttp.parseToolArgs(mapper, "\"{\\\"path\\\":\\\"src/App.java\\\"}\"", "read_file");
        assertEquals("src/App.java", doubleEncoded.get("path"));

        Map<String, Object> rawNewlineAndTab = ModelHttp.parseToolArgs(mapper,
            "{\"path\":\"a.txt\",\"content\":\"line1\nline2\tindent\r\nend\"}", "edit_file");
        assertEquals("line1\nline2\tindent\r\nend", rawNewlineAndTab.get("content"));

        Map<String, Object> windowsPath = ModelHttp.parseToolArgs(mapper,
            "{\"path\":\"C:\\Users\\peter\\project\\app.txt\",\"unicode\":\"\\u0041\"}", "read_file");
        assertEquals("C:\\Users\\peter\\project\\app.txt", windowsPath.get("path"));
        assertEquals("A", windowsPath.get("unicode"));

        Map<String, Object> doubleEncodedWithWindows =
            ModelHttp.parseToolArgs(mapper, "\"{\\\"path\\\":\\\"C:\\\\Users\\\\peter\\\\app.java\\\"}\"", "read_file");
        assertEquals("C:\\Users\\peter\\app.java", doubleEncodedWithWindows.get("path"));
    }

    @Test
    void rejectsConflictingDoubleObjectsDuplicateKeysAndIncludesToolNameAndParseSummary() {
        for (String bad : List.of("{\"path\":\"a\"}{\"path\":\"b\"}", "{\"path\":\"a\",\"path\":\"b\"}",
            "{\"path\":\"unterminated", "[1, 2, 3]")) {
            ModelClientException error = assertThrows(ModelClientException.class,
                () -> ModelHttp.parseToolArgs(mapper, bad, "apply_patch"), bad);
            assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, error.kind());
            assertTrue(error.getMessage().contains("apply_patch"), error.getMessage());
        }
    }

    @Test
    void missingToolNameOrIdClassifiesAsMalformedToolCallAcrossAllThreeProtocols() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            // 1. OpenAI Chat non-streaming missing function.name
            HttpServer chatServer = singleJsonServer("/v1/chat/completions",
                "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"content\":\"\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"\",\"arguments\":\"{}\"}}]}}]}");
            try {
                var chat = new OpenAiCompatibleModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + chatServer.getAddress().getPort() + "/v1/chat/completions"), "k",
                    "m");
                ModelClientException err =
                    assertThrows(ModelClientException.class, () -> chat.chat(List.of(Message.user("hi")), List.of()));
                assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, err.kind());
            } finally {
                chatServer.stop(0);
            }

            // 2. OpenAI Responses non-streaming missing name
            HttpServer respServer = singleJsonServer("/v1/responses",
                "{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"status\":\"completed\",\"call_id\":\"c1\",\"name\":\"\",\"arguments\":\"{}\"}]}");
            try {
                var responses = new OpenAiResponsesModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + respServer.getAddress().getPort() + "/v1"), "k", "gpt-5.4",
                    Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
                ModelClientException err = assertThrows(ModelClientException.class,
                    () -> responses.chat(List.of(Message.user("hi")), List.of()));
                assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, err.kind());
            } finally {
                respServer.stop(0);
            }

            // 3. Anthropic non-streaming & streaming missing id/name
            HttpServer anthServer = singleJsonServer("/v1/messages",
                "{\"stop_reason\":\"tool_use\",\"content\":[{\"type\":\"tool_use\",\"id\":\"\",\"name\":\"read_file\",\"input\":{}}]}");
            try {
                var anthropic = new AnthropicMessagesModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + anthServer.getAddress().getPort() + "/v1/messages"), "k",
                    "claude-sonnet-4-6", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
                ModelClientException err = assertThrows(ModelClientException.class,
                    () -> anthropic.chat(List.of(Message.user("hi")), List.of()));
                assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, err.kind());
            } finally {
                anthServer.stop(0);
            }

            HttpServer anthStream = singleSseServer("/v1/messages",
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n"
                    + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"\"}}\n\n"
                    + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}\n\n");
            try {
                var anthropic = new AnthropicMessagesModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + anthStream.getAddress().getPort() + "/v1/messages"), "k",
                    "claude-sonnet-4-6", Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
                ModelClientException err = assertThrows(ModelClientException.class,
                    () -> anthropic.chat(List.of(Message.user("hi")), List.of(), d -> {
                    }));
                assertEquals(ModelFailureKind.MALFORMED_TOOL_CALL, err.kind());
            } finally {
                anthStream.stop(0);
            }
        }
    }

    private static HttpServer singleJsonServer(String path, String body) throws IOException {
        return singleServer(path, "application/json", body);
    }

    private static HttpServer singleSseServer(String path, String body) throws IOException {
        return singleServer(path, "text/event-stream", body);
    }

    private static HttpServer singleServer(String path, String contentType, String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }
}
