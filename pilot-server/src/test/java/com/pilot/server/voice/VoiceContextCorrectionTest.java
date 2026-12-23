package com.pilot.server.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.api.GlobalApiExceptionHandler;
import com.sun.net.httpserver.HttpServer;

@WindowsJdkLoopbackSensitive
class VoiceContextCorrectionTest {

    @Test
    void buildsSafePromptWithLengthCapAndSecretStripping() {
        assertEquals("", VoiceContextBuilder.buildPrompt(null, List.of(), "  ", null));

        String prompt =
            VoiceContextBuilder.buildPrompt("Focus on code\nwith Bearer supersecret123456 and sk-secretkey1234567890",
                List.of("src/components/WebBrowserPanel.tsx", "PlaywrightBackend", "AgentLoop"),
                "api_key=my_hidden_secret_999 刚才在改 PlaywrightBackend\n的超时逻辑",
                "请检查 https://alice:secretpass@example.com/api 和 AgentLoop");

        assertTrue(prompt.length() <= VoiceContextBuilder.MAX_PROMPT_CHARS);
        assertFalse(prompt.contains("\n"));
        assertFalse(prompt.contains("\r"));
        assertFalse(prompt.contains("supersecret123456"));
        assertFalse(prompt.contains("sk-secretkey1234567890"));
        assertFalse(prompt.contains("my_hidden_secret_999"));
        assertFalse(prompt.contains("secretpass"));
        assertTrue(prompt.contains("WebBrowserPanel.tsx"));
        assertTrue(prompt.contains("PlaywrightBackend"));
        assertTrue(prompt.contains("AgentLoop"));

        String huge = "alpha ".repeat(300);
        String capped = VoiceContextBuilder.buildPrompt(huge, List.of("WebBrowserPanel"), huge, huge);
        assertTrue(capped.length() <= VoiceContextBuilder.MAX_PROMPT_CHARS);
        assertTrue(capped.contains("WebBrowserPanel"));
    }

    @Test
    void parsesTermsFromJsonArrayAndDelimitedStrings() {
        assertEquals(List.of("WebBrowserPanel.tsx", "PlaywrightBackend", "AgentLoop"),
            VoiceContextBuilder.parseTerms("[\"src/WebBrowserPanel.tsx\", \"PlaywrightBackend\", \"AgentLoop\"]"));
        assertEquals(List.of("VoiceController.java", "voice-input.ts"),
            VoiceContextBuilder.parseTerms("pilot-server/VoiceController.java, voice-input.ts\nVoiceController.java"));
        assertEquals(List.of(), VoiceContextBuilder.parseTerms("   "));
    }

    @Test
    void appliesDeterministicGlossaryCorrectionWithoutManglingChineseOrSubstrings() {
        List<String> terms =
            List.of("WebBrowserPanel", "PlaywrightBackend", "AgentLoop", "VoiceController.java", "BrowserPanel");

        assertEquals("请帮我修改 WebBrowserPanel 和 PlaywrightBackend，顺便查一下 AgentLoop", VoiceContextBuilder
            .applyGlossaryCorrection("请帮我修改 web browser panel 和 playwright backend，顺便查一下 agentloop", terms));
        assertEquals("查看 VoiceController.java 里的 VoiceController 方法，不要动 myAgentLoopHelper", VoiceContextBuilder
            .applyGlossaryCorrection("查看 voice controller.java 里的 voice controller 方法，不要动 myAgentLoopHelper", terms));
        assertEquals("升级 TypeScript、Playwright 和 WebSocket 依赖",
            VoiceContextBuilder.applyGlossaryCorrection("升级 typescript、playwright 和 web socket 依赖", List.of()));
        assertEquals("今天把输入框的快捷键和提示文案再顺一遍。",
            VoiceContextBuilder.applyGlossaryCorrection("今天把输入框的快捷键和提示文案再顺一遍。", terms));
    }

    @Test
    void sendsMultipartPromptToOpenAiAndLocalWhisperAndKeepsTwoArgCompatible() throws Exception {
        try (VoiceServiceTest.Fixture f = new VoiceServiceTest.Fixture()) {
            f.response.set("{\"text\":\"请检查 web browser panel 和 agentloop\"}");

            // 2-arg backward-compatible overload sends no prompt field
            String basic = f.service.transcribe(new byte[] {1, 2, 3}, "audio/wav");
            assertEquals("请检查 web browser panel 和 agentloop", basic);
            assertFalse(f.body.get().contains("name=\"prompt\""));

            // 4-arg overload includes prompt field and runs glossary correction
            String corrected = f.service.transcribe(new byte[] {1, 2, 3}, "audio/wav",
                "Terms: WebBrowserPanel, AgentLoop", List.of("WebBrowserPanel", "AgentLoop"));
            assertEquals("请检查 WebBrowserPanel 和 AgentLoop", corrected);
            assertTrue(f.body.get().contains("name=\"prompt\"\r\n\r\nTerms: WebBrowserPanel, AgentLoop\r\n"));

            // Local whisper.cpp /inference endpoint also receives multipart prompt field
            HttpServer whisper = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            AtomicReference<String> whisperBody = new AtomicReference<>();
            whisper.createContext("/inference", exchange -> {
                whisperBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] out = "{\"text\":\"修一下 playwright backend\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
            });
            whisper.start();
            try {
                String url = "http://127.0.0.1:" + whisper.getAddress().getPort() + "/inference";
                f.service.update(new VoiceService.Update(url, "whisper-1", null, null, "server"));
                String localResult = f.service.transcribe(new byte[] {4, 5}, "audio/wav", "Terms: PlaywrightBackend",
                    List.of("PlaywrightBackend"));
                assertEquals("修一下 PlaywrightBackend", localResult);
                assertTrue(whisperBody.get().contains("name=\"prompt\"\r\n\r\nTerms: PlaywrightBackend\r\n"));
            } finally {
                whisper.stop(0);
            }
        }
    }

    @Test
    void transcriptionsAndCorrectEndpointsApplyContextAndPreserveCompatibility() throws Exception {
        try (VoiceServiceTest.Fixture f = new VoiceServiceTest.Fixture()) {
            f.response.set("{\"text\":\"把 web browser panel 里的 playwright backend 切到 typescript\"}");
            var mvc = MockMvcBuilders.standaloneSetup(new VoiceController(f.service))
                .setControllerAdvice(new GlobalApiExceptionHandler()).build();

            mvc.perform(multipart("/api/voice/transcriptions")
                .file(new MockMultipartFile("file", "clip.wav", "audio/wav", new byte[] {1, 2, 3}))
                .param("terms", "[\"WebBrowserPanel\",\"PlaywrightBackend\"]")
                .param("recentContext", "我们正在排查 AgentLoop 的回调").param("cursorText", "检查 WebBrowserPanel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("把 WebBrowserPanel 里的 PlaywrightBackend 切到 TypeScript"))
                .andExpect(jsonPath("$.rawText").value("把 web browser panel 里的 playwright backend 切到 typescript"))
                .andExpect(jsonPath("$.contextApplied").value("true"));
            assertTrue(f.body.get().contains("name=\"prompt\"\r\n\r\n"));
            assertTrue(f.body.get().contains("WebBrowserPanel"));

            // No context fields -> contextApplied=false and backward-compatible $.text
            f.response.set("{\"text\":\"纯中文转写内容\"}");
            mvc.perform(multipart("/api/voice/transcriptions")
                .file(new MockMultipartFile("file", "clip.wav", "audio/wav", new byte[] {1, 2, 3})))
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("纯中文转写内容"))
                .andExpect(jsonPath("$.rawText").value("纯中文转写内容"))
                .andExpect(jsonPath("$.contextApplied").value("false"));

            // Browser speech correction endpoint
            mvc.perform(post("/api/voice/correct").contentType(MediaType.APPLICATION_JSON).content("""
                {
                  "text": "请修复 agent loop 和 playwright backend 里的 typescript 类型",
                  "terms": ["PlaywrightBackend"],
                  "recentContext": "上一轮修改了 AgentLoop",
                  "cursorText": "正在编辑 VoiceController.java"
                }
                """)).andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("请修复 AgentLoop 和 PlaywrightBackend 里的 TypeScript 类型"))
                .andExpect(jsonPath("$.rawText").value("请修复 agent loop 和 playwright backend 里的 typescript 类型"))
                .andExpect(jsonPath("$.changed").value("true"));

            mvc.perform(post("/api/voice/correct").contentType(MediaType.APPLICATION_JSON).content("""
                {"text":"   "}
                """)).andExpect(status().isBadRequest());
        }
    }
}
