package com.pilot.server.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import jakarta.servlet.MultipartConfigElement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.util.HostOs;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.store.InMemorySettingsStore;

import tools.jackson.databind.json.JsonMapper;

/** 本地离线 Whisper 引擎测试：覆盖跨平台探测、零 API Key 转写、超时强杀、临时文件零残留、防命令注入与云端回退。 */
class LocalWhisperTranscriberTest {
    @TempDir
    Path tempRoot;

    @Test
    void transcribesOfflineWithZeroApiKeyAndCleansAllTempFiles() throws Exception {
        Path binDir = Files.createDirectories(tempRoot.resolve("bin"));
        Path modelDir = Files.createDirectories(tempRoot.resolve("models"));
        Path workTmp = Files.createDirectories(tempRoot.resolve("work-tmp"));
        createStubLauncher(binDir, "whisper-cli");
        Files.writeString(modelDir.resolve("ggml-base.bin"), "stub-ggml");

        LocalWhisperTranscriber transcriber = new LocalWhisperTranscriber(true, "", "", Duration.ofSeconds(15), "zh",
            new LocalWhisperTranscriber.SearchEnvironment(workTmp, List.of(binDir), List.of(modelDir)));

        LocalWhisperTranscriber.Availability status = transcriber.availability();
        assertTrue(status.available(), status.reason());
        assertEquals("whisper.cpp", status.engine());

        String text = transcriber.transcribe("OK:离线语音测试".getBytes(StandardCharsets.UTF_8), "wav", "Terms: AgentLoop");
        assertEquals("离线语音测试", text);
        assertTempDirEmpty(workTmp);
    }

    @Test
    void supportsOpenAiWhisperCliDetectionAndExecution() throws Exception {
        Path binDir = Files.createDirectories(tempRoot.resolve("openai-bin"));
        Path workTmp = Files.createDirectories(tempRoot.resolve("openai-tmp"));
        createStubLauncher(binDir, "whisper");

        LocalWhisperTranscriber transcriber = new LocalWhisperTranscriber(true, "", "base", Duration.ofSeconds(15),
            "auto", new LocalWhisperTranscriber.SearchEnvironment(workTmp, List.of(binDir), List.of()));

        LocalWhisperTranscriber.Availability status = transcriber.availability();
        assertTrue(status.available(), status.reason());
        assertEquals("openai-whisper", status.engine());

        String text = transcriber.transcribe("OK:OpenAI离线CLI".getBytes(StandardCharsets.UTF_8), "webm", "");
        assertEquals("OpenAI离线CLI", text);
        assertTempDirEmpty(workTmp);
    }

    @Test
    void killsTimedOutProcessAndLeavesZeroTempResidue() throws Exception {
        Path binDir = Files.createDirectories(tempRoot.resolve("timeout-bin"));
        Path modelDir = Files.createDirectories(tempRoot.resolve("timeout-models"));
        Path workTmp = Files.createDirectories(tempRoot.resolve("timeout-tmp"));
        createStubLauncher(binDir, "whisper-cli");
        Files.writeString(modelDir.resolve("ggml-base.bin"), "stub-ggml");

        LocalWhisperTranscriber transcriber = new LocalWhisperTranscriber(true, "", "", Duration.ofMillis(400), "auto",
            new LocalWhisperTranscriber.SearchEnvironment(workTmp, List.of(binDir), List.of(modelDir)));

        VoiceService.VoiceException error = assertThrows(VoiceService.VoiceException.class,
            () -> transcriber.transcribe("SLEEP".getBytes(StandardCharsets.UTF_8), "wav", ""));
        assertTrue(error.getMessage().contains("超时"), error.getMessage());
        assertTempDirEmpty(workTmp);
    }

    @Test
    void preventsShellCommandInjectionThroughPromptAndCleansUpOnFailure() throws Exception {
        Path binDir = Files.createDirectories(tempRoot.resolve("inject-bin"));
        Path modelDir = Files.createDirectories(tempRoot.resolve("inject-models"));
        Path workTmp = Files.createDirectories(tempRoot.resolve("inject-tmp"));
        createStubLauncher(binDir, "whisper-cli");
        Files.writeString(modelDir.resolve("ggml-base.bin"), "stub-ggml");

        LocalWhisperTranscriber transcriber = new LocalWhisperTranscriber(true, "", "", Duration.ofSeconds(15), "auto",
            new LocalWhisperTranscriber.SearchEnvironment(workTmp, List.of(binDir), List.of(modelDir)));

        Path marker = tempRoot.resolve("injected-marker.txt");
        String maliciousPrompt = "--bad-flag & && | < > ^ %PATH% !VAR! $(touch " + marker + "); touch " + marker
            + " && `touch " + marker + "` \"quoted\"";

        // 1. buildCommand 直接验证跨平台（含 Windows .cmd/.bat）参数数组与元字符彻底净化
        List<String> argv = transcriber.buildCommand(
            new LocalWhisperTranscriber.ResolvedEngine(LocalWhisperTranscriber.EngineKind.WHISPER_CPP,
                binDir.resolve("whisper-cli.cmd"), modelDir.resolve("ggml-base.bin").toString()),
            workTmp.resolve("recording.wav"), workTmp.resolve("transcript"), workTmp, maliciousPrompt);
        int promptIdx = argv.indexOf("--prompt");
        assertTrue(promptIdx > 0 && promptIdx + 1 < argv.size(), "buildCommand 应包含 --prompt 参数：" + argv);
        String sanitizedArg = argv.get(promptIdx + 1);
        assertTrue(sanitizedArg.startsWith("Context: --bad-flag"), sanitizedArg);
        for (String forbidden : List.of("&", "|", "<", ">", "^", "%", "!", ";", "$", "(", ")", "`", "\"")) {
            assertFalse(sanitizedArg.contains(forbidden),
                "净化后的命令行提示词绝不能保留 shell/cmd.exe 元字符 " + forbidden + "：" + sanitizedArg);
        }
        // .cmd/.bat 批处理调用发现任何未净化危险参数时必须 fail-closed 拒绝
        assertThrows(VoiceService.VoiceException.class,
            () -> LocalWhisperTranscriber.validateBatchArguments(List.of("whisper-cli.cmd", "--prompt", "a && calc")));
        assertThrows(VoiceService.VoiceException.class,
            () -> LocalWhisperTranscriber.validateBatchArguments(List.of("whisper-cli.bat", "--prompt", "%TEMP%")));

        // 2. 真实子进程执行验证：绝不触发 shell/cmd.exe 注入且临时目录零残留
        String out = transcriber.transcribe("ECHO_PROMPT".getBytes(StandardCharsets.UTF_8), "wav", maliciousPrompt);

        assertFalse(Files.exists(marker), "提示词中的 shell/cmd.exe 注入载荷绝不能被执行");
        assertTrue(out.startsWith("Context: --bad-flag"), "以 '-' 开头的提示词应添加安全前缀避免被当作参数选项：" + out);
        assertFalse(out.contains("&&") || out.contains("|") || out.contains("%") || out.contains("$"), out);
        assertTempDirEmpty(workTmp);

        VoiceService.VoiceException crash = assertThrows(VoiceService.VoiceException.class,
            () -> transcriber.transcribe("FAIL".getBytes(StandardCharsets.UTF_8), "wav", ""));
        assertTrue(crash.getMessage().contains("退出码 3"), crash.getMessage());
        assertTempDirEmpty(workTmp);
    }

    @Test
    void voiceServicePrefersLocalOfflineAndFallsBackToCloudOrGuidance() throws Exception {
        Path binDir = Files.createDirectories(tempRoot.resolve("svc-bin"));
        Path modelDir = Files.createDirectories(tempRoot.resolve("svc-models"));
        Path workTmp = Files.createDirectories(tempRoot.resolve("svc-tmp"));
        createStubLauncher(binDir, "whisper-cli");
        Files.writeString(modelDir.resolve("ggml-base.bin"), "stub-ggml");

        LocalWhisperTranscriber readyLocal = new LocalWhisperTranscriber(true, "", "", Duration.ofSeconds(15), "auto",
            new LocalWhisperTranscriber.SearchEnvironment(workTmp, List.of(binDir), List.of(modelDir)));

        // 1. 零 API Key + 无云端端点时，auto / local 直接走本地离线 Whisper 成功
        var store = new InMemorySettingsStore();
        VoiceService zeroKeyService = new VoiceService(
            new ModelSettings(new ModelProperties("", "https://api.example.invalid/v1", "chat", List.of()), store),
            store, JsonMapper.builder().build(), new VoiceLimits(new MultipartConfigElement("", 4096, 8192, 0), 60),
            "gpt-4o-mini-transcribe", "auto", readyLocal);
        assertTrue(zeroKeyService.settings().localWhisperAvailable());
        assertEquals("whisper.cpp", zeroKeyService.settings().localWhisperEngine());
        assertEquals("纯离线成功", zeroKeyService.transcribe("OK:纯离线成功".getBytes(StandardCharsets.UTF_8), "audio/wav"));

        // 2. 本地引擎不可用且无云端 API Key 时，给出清晰安装/模型指引
        LocalWhisperTranscriber missingLocal = new LocalWhisperTranscriber(true, "", "", Duration.ofSeconds(15), "auto",
            new LocalWhisperTranscriber.SearchEnvironment(workTmp, List.of(tempRoot.resolve("empty-bin")),
                List.of(tempRoot.resolve("empty-models"))));
        VoiceService unconfiguredService = new VoiceService(
            new ModelSettings(new ModelProperties("", "https://api.example.invalid/v1", "chat", List.of()),
                new InMemorySettingsStore()),
            new InMemorySettingsStore(), JsonMapper.builder().build(),
            new VoiceLimits(new MultipartConfigElement("", 4096, 8192, 0), 60), "gpt-4o-mini-transcribe", "auto",
            missingLocal);
        VoiceService.VoiceException guidance = assertThrows(VoiceService.VoiceException.class,
            () -> unconfiguredService.transcribe(new byte[] {1, 2}, "audio/wav"));
        assertTrue(guidance.getMessage().contains("whisper-cli") && guidance.getMessage().contains("model-path"),
            guidance.getMessage());

        // 3. auto 模式下本地运行时失败时平滑回退到云端 Whisper API；local 模式绝不回退云端
        try (VoiceServiceTest.Fixture cloud = new VoiceServiceTest.Fixture()) {
            var hybridStore = new InMemorySettingsStore();
            VoiceService hybrid = new VoiceService(
                new ModelSettings(new ModelProperties("chat-test-key", cloud.endpoint, "test-chat", List.of()),
                    hybridStore),
                hybridStore, JsonMapper.builder().build(),
                new VoiceLimits(new MultipartConfigElement("", 4096, 8192, 0), 60), "gpt-4o-mini-transcribe", "auto",
                readyLocal);

            // 本地失败 -> auto 平滑回退云端
            assertEquals("请检查队列引导", hybrid.transcribe("FAIL".getBytes(StandardCharsets.UTF_8), "audio/wav"));

            // 切到 local 模式 -> 本地失败时直接报错，绝不向云端发送音频
            cloud.body.set(null);
            hybrid.update(new VoiceService.Update(null, null, null, null, "local"));
            assertThrows(VoiceService.VoiceException.class,
                () -> hybrid.transcribe("FAIL".getBytes(StandardCharsets.UTF_8), "audio/wav"));
            assertEquals(null, cloud.body.get(), "local 模式绝不能把音频回退发送到云端");

            // 切到 cloud 模式 -> 直接走云端跳过本地
            hybrid.update(new VoiceService.Update(null, null, null, null, "cloud"));
            assertEquals("请检查队列引导", hybrid.transcribe("OK:不该走本地".getBytes(StandardCharsets.UTF_8), "audio/wav"));
        }
    }

    private static void assertTempDirEmpty(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            assertEquals(List.of(), entries.toList(), "临时目录中不得残留任何音频或输出文件");
        }
    }

    private static Path createStubLauncher(Path dir, String name) throws IOException {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", HostOs.isWindows() ? "java.exe" : "java");
        String classpath = System.getProperty("java.class.path");
        if (HostOs.isWindows()) {
            Path cmd = dir.resolve(name + ".cmd");
            Files.writeString(cmd, "@echo off\r\n\"" + javaBin + "\" -cp \"" + classpath + "\" "
                + StubWhisperMain.class.getName() + " %*\r\n", StandardCharsets.UTF_8);
            return cmd;
        }
        Path script = dir.resolve(name);
        Files.writeString(script, "#!/bin/sh\nexec '" + javaBin + "' -cp '" + classpath + "' '"
            + StubWhisperMain.class.getName() + "' \"$@\"\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return script;
    }

    public static final class StubWhisperMain {
        public static void main(String[] args) throws Exception {
            Path audioFile = null;
            Path outputPrefix = null;
            Path outputDir = null;
            String prompt = "";
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "-f" -> audioFile = i + 1 < args.length ? Path.of(args[++i]) : null;
                    case "-of" -> outputPrefix = i + 1 < args.length ? Path.of(args[++i]) : null;
                    case "--output_dir" -> outputDir = i + 1 < args.length ? Path.of(args[++i]) : null;
                    case "--prompt", "--initial_prompt" -> prompt = i + 1 < args.length ? args[++i] : "";
                    case "-m", "-l", "--model", "--output_format", "--fp16", "--language" -> i++;
                    default -> {
                        if (audioFile == null && !args[i].startsWith("-")) {
                            audioFile = Path.of(args[i]);
                        }
                    }
                }
            }
            String payload = audioFile == null ? "" : Files.readString(audioFile, StandardCharsets.UTF_8);
            if ("SLEEP".equals(payload)) {
                Thread.sleep(10_000L);
                return;
            }
            if ("FAIL".equals(payload)) {
                System.err.println("simulated local whisper failure");
                System.exit(3);
            }
            String output =
                "ECHO_PROMPT".equals(payload) ? prompt : payload.startsWith("OK:") ? payload.substring(3) : "ok";
            if (outputPrefix != null) {
                Files.writeString(Path.of(outputPrefix + ".txt"), output, StandardCharsets.UTF_8);
            } else if (outputDir != null) {
                Files.writeString(outputDir.resolve("recording.txt"), output, StandardCharsets.UTF_8);
            } else {
                System.out.println(output);
            }
        }
    }
}
