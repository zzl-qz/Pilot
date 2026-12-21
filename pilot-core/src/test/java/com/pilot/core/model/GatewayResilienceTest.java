package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

class GatewayResilienceTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void wrapIoMapsSocketTimeoutToNetworkWhileKeepingTrueInterruptionAsInterrupted() {
        ModelClientException timeout = ModelHttp.wrapIo(new SocketTimeoutException("Read timed out"));
        assertEquals(ModelFailureKind.NETWORK, timeout.kind());
        assertTrue(timeout.kind().retryable());

        ModelClientException interrupted = ModelHttp.wrapIo(new InterruptedIOException("cancelled"));
        assertEquals(ModelFailureKind.INTERRUPTED, interrupted.kind());
    }

    @Test
    void statusKindRecognizesRelayTransient400And404WhilePreservingRealAuthAndBillingPermanent() {
        for (int status : new int[] {400, 403, 404}) {
            assertEquals(ModelFailureKind.TRANSIENT,
                ModelFailureSignals.statusKind(status, "{\"error\":{\"message\":\"no available channel for model\"}}"));
            assertEquals(ModelFailureKind.TRANSIENT,
                ModelFailureSignals.statusKind(status, "{\"error\":{\"message\":\"upstream timeout\"}}"));
            assertEquals(ModelFailureKind.TRANSIENT,
                ModelFailureSignals.statusKind(status, "{\"error\":{\"code\":\"rate_limit_exceeded\"}}"));
            assertEquals(ModelFailureKind.TRANSIENT,
                ModelFailureSignals.statusKind(status, "{\"error\":{\"message\":\"service overloaded\"}}"));
            assertEquals(ModelFailureKind.TRANSIENT, ModelFailureSignals.statusKind(status, "上游负载过高，请稍后重试"));

            assertEquals(ModelFailureKind.PERMANENT, ModelFailureSignals.statusKind(status,
                "{\"error\":{\"code\":\"invalid_api_key\",\"message\":\"upstream timeout\"}}"));
            assertEquals(ModelFailureKind.PERMANENT,
                ModelFailureSignals.statusKind(status, "{\"error\":{\"message\":\"insufficient_quota: overloaded\"}}"));
        }
        assertEquals(ModelFailureKind.PERMANENT,
            ModelFailureSignals.statusKind(400, "{\"error\":{\"message\":\"invalid_request_error: bad param\"}}"));
    }

    @Test
    void classifies200HtmlProxyPageEmptyChoicesAndMissingOutputAsRetryable() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            // 1. Non-streaming HTTP 200 HTML 502 error page -> TRANSIENT
            HttpServer htmlServer = server("/v1/chat/completions", "text/html",
                "<!DOCTYPE html><html><head><title>502 Bad Gateway</title></head><body>nginx</body></html>");
            try {
                var chat = new OpenAiCompatibleModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + htmlServer.getAddress().getPort() + "/v1/chat/completions"), "k",
                    "m");
                ModelClientException err =
                    assertThrows(ModelClientException.class, () -> chat.chat(List.of(Message.user("hi")), List.of()));
                assertEquals(ModelFailureKind.TRANSIENT, err.kind());
                assertTrue(err.kind().retryable());
            } finally {
                htmlServer.stop(0);
            }

            // 2. Chat empty choices:[] (non-streaming and streaming) -> INCOMPLETE
            HttpServer emptyChoices = server("/v1/chat/completions", "application/json", "{\"choices\":[]}");
            try {
                var chat = new OpenAiCompatibleModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + emptyChoices.getAddress().getPort() + "/v1/chat/completions"), "k",
                    "m");
                assertEquals(ModelFailureKind.INCOMPLETE,
                    assertThrows(ModelClientException.class, () -> chat.chat(List.of(Message.user("hi")), List.of()))
                        .kind());
                assertEquals(ModelFailureKind.INCOMPLETE, assertThrows(ModelClientException.class,
                    () -> chat.chat(List.of(Message.user("hi")), List.of(), d -> {
                    })).kind());
            } finally {
                emptyChoices.stop(0);
            }

            // 3. Responses missing output -> INCOMPLETE
            HttpServer missingOutput = server("/v1/responses", "application/json", "{\"status\":\"completed\"}");
            try {
                var responses = new OpenAiResponsesModelClient(http, mapper,
                    URI.create("http://127.0.0.1:" + missingOutput.getAddress().getPort() + "/v1"), "k", "gpt-5.4",
                    Duration.ofSeconds(5), ModelProfile.generic(), Set.of());
                assertEquals(ModelFailureKind.INCOMPLETE, assertThrows(ModelClientException.class,
                    () -> responses.chat(List.of(Message.user("hi")), List.of())).kind());
            } finally {
                missingOutput.stop(0);
            }
        }
    }

    private static HttpServer server(String path, String contentType, String body) throws IOException {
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
