package com.pilot.server.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import jakarta.servlet.MultipartConfigElement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.util.HostOs;
import com.pilot.server.api.GlobalApiExceptionHandler;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.InMemorySettingsStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * 语音模块拆分协作者单测（无回环网络依赖，Windows/macOS/Linux 全平台常驻运行）：
 * 覆盖 LocalWhisperLocator、LocalWhisperRunner、VoiceGlossaryCorrector、VoiceCloudClient、VoiceLimits 与 VoiceController。
 */
class VoiceCollaboratorsTest {

    @TempDir
    Path tempRoot;

    @Test
    void localWhisperLocatorPrefersGgmlOrderAndValidatesConfiguredPaths() throws Exception {
        Path binDir = Files.createDirectories(tempRoot.resolve("bin"));
        Path modelDir = Files.createDirectories(tempRoot.resolve("models"));
        Path cli = createExecutableStub(binDir, "whisper-cli");
        Path base = Files.writeString(modelDir.resolve("ggml-base.bin"), "base");
        Path small = Files.writeString(modelDir.resolve("ggml-small.bin"), "small");

        LocalWhisperLocator locator = new LocalWhisperLocator("", "", List.of(binDir), List.of(modelDir));
        LocalWhisperTranscriber.ResolvedEngine engine = locator.resolveEngine();
        assertNotNull(engine);
        assertEquals(LocalWhisperTranscriber.EngineKind.WHISPER_CPP, engine.getKind());
        assertEquals(cli.toAbsolutePath().normalize(), engine.getBinary());
        assertEquals(small.toAbsolutePath().normalize().toString(), engine.getModel());

        // 显式指定模型路径优先级高于自动探测顺序
        LocalWhisperLocator explicitModel =
            new LocalWhisperLocator(cli.toString(), base.toString(), List.of(), List.of());
        assertEquals(base.toAbsolutePath().normalize().toString(), explicitModel.resolveEngine().getModel());

        // 显式配置不存在的可执行文件时返回 null
        LocalWhisperLocator missingBin =
            new LocalWhisperLocator(binDir.resolve("missing-whisper").toString(), "", List.of(binDir), List.of(modelDir));
        assertNull(missingBin.resolveEngine());

        // 引擎类型推断兼容 Windows/POSIX 后缀
        assertEquals(LocalWhisperTranscriber.EngineKind.OPENAI_WHISPER,
            LocalWhisperLocator.inferEngineKind(Path.of("whisper.exe")));
        assertEquals(LocalWhisperTranscriber.EngineKind.OPENAI_WHISPER,
            LocalWhisperLocator.inferEngineKind(Path.of("whisper.cmd")));
        assertEquals(LocalWhisperTranscriber.EngineKind.WHISPER_CPP,
            LocalWhisperLocator.inferEngineKind(Path.of("whisper-cli.sh")));

        // OpenAI whisper 拒绝带非法字符的模型名，允许合法逻辑名
        Path openaiBinDir = Files.createDirectories(tempRoot.resolve("openai-bin"));
        createExecutableStub(openaiBinDir, "whisper");
        LocalWhisperLocator badOpenAiModel =
            new LocalWhisperLocator("", "base && calc", List.of(openaiBinDir), List.of());
        assertEquals("", badOpenAiModel.resolveEngine().getModel());
        LocalWhisperLocator goodOpenAiModel = new LocalWhisperLocator("", "turbo-v3", List.of(openaiBinDir), List.of());
        assertEquals("turbo-v3", goodOpenAiModel.resolveEngine().getModel());

        // 禁用实例返回明确原因与指引
        LocalWhisperTranscriber.Availability disabled = LocalWhisperTranscriber.disabled().availability();
        assertFalse(disabled.available());
        assertTrue(disabled.reason().contains("已禁用"));
        assertTrue(disabled.guidance().contains("whisper-cli"));
    }

    @Test
    void localWhisperRunnerSanitizesPromptsValidatesBatchAndExtractsBoundedOutput() throws Exception {
        LocalWhisperRunner runner = new LocalWhisperRunner();
        assertEquals("", LocalWhisperRunner.sanitizeCliPrompt("   & | ; ` \" ' () "));
        assertEquals("Context: --flag hello world",
            LocalWhisperRunner.sanitizeCliPrompt("--flag && hello | world\n"));

        // OpenAI CLI 在 language=auto 时不传 --language，非 auto 时携带 --language 与 --initial_prompt
        LocalWhisperTranscriber.ResolvedEngine openai = new LocalWhisperTranscriber.ResolvedEngine(
            LocalWhisperTranscriber.EngineKind.OPENAI_WHISPER, Path.of("whisper"), "base");
        List<String> autoCmd = runner.buildCommand(openai, Path.of("a.wav"), Path.of("t"), Path.of("w"), "auto", "");
        assertFalse(autoCmd.contains("--language"));
        assertFalse(autoCmd.contains("--initial_prompt"));
        List<String> zhCmd =
            runner.buildCommand(openai, Path.of("a.wav"), Path.of("t"), Path.of("w"), "zh", "Terms: AgentLoop");
        assertTrue(zhCmd.contains("--language") && zhCmd.contains("zh"));
        assertTrue(zhCmd.contains("--initial_prompt") && zhCmd.contains("Terms: AgentLoop"));

        // 批处理参数守卫允许普通二进制，拒绝 .cmd/.bat 中的危险元字符
        LocalWhisperRunner.validateBatchArguments(List.of("whisper-cli", "--prompt", "a && b"));
        LocalWhisperRunner.validateBatchArguments(List.of("whisper-cli.cmd", "--prompt", "safe prompt"));
        assertThrows(VoiceService.VoiceException.class,
            () -> LocalWhisperRunner.validateBatchArguments(List.of("whisper-cli.bat", "--prompt", "x|y")));

        // 结果文本优先读取文件，空文件回退 stdout，超限/截断时报错
        Path txt = tempRoot.resolve("transcript.txt");
        Files.writeString(txt, "  来自文件  ", StandardCharsets.UTF_8);
        LocalWhisperRunner.ExecutionOutput okExec = new LocalWhisperRunner.ExecutionOutput(0, false,
            new LocalWhisperRunner.BoundedBytes("来自标准输出".getBytes(StandardCharsets.UTF_8), false),
            new LocalWhisperRunner.BoundedBytes(new byte[0], false));
        assertEquals("来自文件", runner.extractText(txt, okExec));

        Files.writeString(txt, "   ", StandardCharsets.UTF_8);
        assertEquals("来自标准输出", runner.extractText(txt, okExec));

        LocalWhisperRunner.ExecutionOutput truncatedExec = new LocalWhisperRunner.ExecutionOutput(0, false,
            new LocalWhisperRunner.BoundedBytes("abc".getBytes(StandardCharsets.UTF_8), true),
            new LocalWhisperRunner.BoundedBytes(new byte[0], false));
        assertThrows(VoiceService.VoiceException.class,
            () -> runner.extractText(tempRoot.resolve("missing.txt"), truncatedExec));

        // 错误信息折叠空白并截断超过 160 字符
        String longErr = "error\n" + "x".repeat(200);
        String sanitized = LocalWhisperRunner.sanitizeErrorDetail(
            new LocalWhisperRunner.BoundedBytes(longErr.getBytes(StandardCharsets.UTF_8), false));
        assertEquals(161, sanitized.length());
        assertTrue(sanitized.endsWith("…"));
    }

    @Test
    void voiceContextBuilderAndGlossaryCorrectorStripSecretsAndApplyNonOverlappingRules() {
        String prompt = VoiceContextBuilder.buildPrompt("Check Bearer secret12345678 and sk-secret1234567890",
            List.of("src/components/WebBrowserPanel.tsx", "AgentLoop"), "password=topsecret 排查 PlaywrightBackend",
            "访问 https://user:pass@example.com/v1");
        assertTrue(prompt.length() <= VoiceContextBuilder.MAX_PROMPT_CHARS);
        assertFalse(prompt.contains("secret12345678"));
        assertFalse(prompt.contains("sk-secret1234567890"));
        assertFalse(prompt.contains("topsecret"));
        assertFalse(prompt.contains("pass@"));
        assertTrue(prompt.contains("WebBrowserPanel.tsx"));

        // JSON 数组与分隔符解析
        assertEquals(List.of("VoiceController.java", "voice-input.ts"),
            VoiceContextBuilder.parseTerms("[\"a/VoiceController.java\", \"voice-input.ts\"]"));
        assertEquals(List.of("VoiceController.java", "VoiceController", "AgentLoop", "voice_mode"),
            VoiceContextBuilder.extractTermsFromContext(List.of(), "在改 AgentLoop 与 voice_mode", "打开 VoiceController.java"));

        // 最长非重叠纠偏 + 文件词干扩展 + 内置术语
        List<String> terms = List.of("VoiceController.java", "WebBrowserPanel", "BrowserPanel");
        assertEquals("检查 VoiceController.java 里的 VoiceController、WebBrowserPanel 和 TypeScript，保留 myWebBrowserPanelX",
            VoiceGlossaryCorrector.apply(
                "检查 voice controller.java 里的 voice controller、web browser panel 和 typescript，保留 myWebBrowserPanelX",
                terms));
        assertNull(VoiceGlossaryCorrector.apply(null, terms));
        assertEquals("   ", VoiceGlossaryCorrector.apply("   ", terms));
    }

    @Test
    void voiceCloudClientFramesMultipartParsesResponsesAndMapsUpstreamErrors() throws Exception {
        VoiceCloudClient client = new VoiceCloudClient(JsonMapper.builder().build());

        byte[] bodyWithPrompt = VoiceCloudClient.buildMultipartBody("bnd-1", "whisper-1", "Terms: AgentLoop", "wav",
            "audio/wav", new byte[] {1, 2});
        String bodyStr = new String(bodyWithPrompt, StandardCharsets.UTF_8);
        assertTrue(bodyStr.contains("name=\"model\"\r\n\r\nwhisper-1\r\n"));
        assertTrue(bodyStr.contains("name=\"prompt\"\r\n\r\nTerms: AgentLoop\r\n"));
        assertTrue(bodyStr.contains("filename=\"recording.wav\"\r\nContent-Type: audio/wav\r\n"));

        byte[] bodyNoPrompt =
            VoiceCloudClient.buildMultipartBody("bnd-2", "whisper-1", "   ", "webm", "audio/webm", new byte[] {3});
        assertFalse(new String(bodyNoPrompt, StandardCharsets.UTF_8).contains("name=\"prompt\""));

        assertEquals("识别结果", client.parseTranscriptionText("{\"text\":\" 识别结果 \"}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(VoiceService.VoiceException.class,
            () -> client.parseTranscriptionText("{\"text\":\"  \"}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(VoiceService.VoiceException.class,
            () -> client.parseTranscriptionText("not-json".getBytes(StandardCharsets.UTF_8)));
        assertThrows(VoiceService.VoiceException.class, () -> client.parseTranscriptionText(new byte[256 * 1024 + 1]));

        VoiceCloudClient.Target target =
            new VoiceCloudClient.Target(URI.create("https://voice.test/v1/audio/transcriptions"), "k", "whisper-1");
        assertTrue(client
            .upstreamFailure(401, target, "{\"message\":\"无效令牌\"}".getBytes(StandardCharsets.UTF_8))
            .getMessage().contains("鉴权失败"));
        assertTrue(client
            .upstreamFailure(503, target, "{\"error\":{\"message\":\"无可用渠道\"}}".getBytes(StandardCharsets.UTF_8))
            .getMessage().contains("无可用渠道"));
        // 非标准 error 字符串不会泄漏内部敏感细节
        assertFalse(client
            .upstreamFailure(500, target, "{\"error\":\"internal-secret\"}".getBytes(StandardCharsets.UTF_8))
            .getMessage().contains("internal-secret"));
    }

    @Test
    void voiceLimitsServiceValidationAndControllerEndpointsWorkWithoutLoopback() throws Exception {
        VoiceLimits limits = new VoiceLimits(new MultipartConfigElement("", 4096, 3072, 0), 73);
        assertEquals(2048, limits.budget().maxBytes());
        assertEquals(73, limits.budget().maxSeconds());
        assertTrue(limits.exceedsUploadLimit(2049));
        assertFalse(limits.exceedsUploadLimit(2048));
        assertThrows(IllegalArgumentException.class, () -> new VoiceLimits((MultipartConfigElement)null, 0));

        assertEquals("https://voice.test/v1/audio/transcriptions",
            VoiceService.transcriptionEndpoint("https://voice.test/v1/chat/completions").toString());
        assertEquals("http://127.0.0.1:8080/inference",
            VoiceService.transcriptionEndpoint("http://127.0.0.1:8080/inference").toString());
        assertThrows(IllegalArgumentException.class, () -> VoiceService.transcriptionEndpoint("https://u:p@a.test/v1"));
        assertTrue(VoiceService.isLoopbackEndpoint("http://127.0.0.1:8080/inference"));
        assertTrue(VoiceService.isLoopbackEndpoint("http://[::1]:8080/inference"));
        assertFalse(VoiceService.isLoopbackEndpoint("https://api.openai.com/v1"));

        var store = new InMemorySettingsStore();
        VoiceService service = new VoiceService(
            new ModelSettings(new ModelProperties("chat-key", "https://chat.test/v1", "chat-model", List.of()), store),
            store, JsonMapper.builder().build(), limits, "gpt-4o-mini-transcribe");

        assertThrows(IllegalArgumentException.class, () -> new VoiceController(null));
        assertThrows(IllegalArgumentException.class, () -> service.update(null));
        assertThrows(IllegalArgumentException.class,
            () -> service.update(new VoiceService.Update(null, "bad model", null, null)));
        assertThrows(IllegalArgumentException.class,
            () -> service.update(new VoiceService.Update(null, null, null, null, "bad-mode")));
        assertThrows(IllegalArgumentException.class, () -> service.transcribe(new byte[0], "audio/wav"));
        assertThrows(IllegalArgumentException.class, () -> service.transcribe(new byte[2049], "audio/wav"));
        assertThrows(IllegalArgumentException.class, () -> service.transcribe(new byte[] {1}, "text/plain"));

        var mvc = MockMvcBuilders.standaloneSetup(new VoiceController(service))
            .setControllerAdvice(new GlobalApiExceptionHandler()).build();

        mvc.perform(get("/api/voice/settings")).andExpect(status().isOk())
            .andExpect(jsonPath("$.effectiveEndpoint").value("https://chat.test/v1/audio/transcriptions"))
            .andExpect(jsonPath("$.mode").value("auto"));

        mvc.perform(put("/api/voice/settings").contentType(MediaType.APPLICATION_JSON)
            .content("{\"endpoint\":\"https://voice.example/v1\",\"model\":\"whisper-1\",\"mode\":\"cloud\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.effectiveEndpoint").value("https://voice.example/v1/audio/transcriptions"))
            .andExpect(jsonPath("$.mode").value("cloud"));

        mvc.perform(post("/api/voice/correct").contentType(MediaType.APPLICATION_JSON)
            .content("{\"text\":\"修复 agent loop 和 typescript\",\"recentContext\":\"正在改 AgentLoop\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("修复 AgentLoop 和 TypeScript"))
            .andExpect(jsonPath("$.changed").value("true"));

        mvc.perform(post("/api/voice/correct").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"  \"}"))
            .andExpect(status().isBadRequest());

        mvc.perform(multipart("/api/voice/transcriptions").file(new MockMultipartFile("file", new byte[2049])))
            .andExpect(status().isPayloadTooLarge());
    }

    private static Path createExecutableStub(Path dir, String name) throws IOException {
        if (HostOs.isWindows()) {
            return Files.writeString(dir.resolve(name + ".cmd"), "@echo off\r\n", StandardCharsets.UTF_8);
        }
        Path script = Files.writeString(dir.resolve(name), "#!/bin/sh\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script;
    }
}
