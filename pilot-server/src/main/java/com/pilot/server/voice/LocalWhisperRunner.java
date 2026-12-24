package com.pilot.server.voice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 本地 Whisper 子进程构建与有界执行器：严格通过参数数组启动子进程，防御 Windows BatBadBut，
 * 并负责输出字节封顶、超时强杀子进程树与结果文本提取。
 */
@Slf4j
class LocalWhisperRunner {

    static final int MAX_OUTPUT_BYTES = 256 * 1024; // 转写文件或标准输出最大读取字节
    static final int MAX_STDERR_BYTES = 16 * 1024; // 错误输出最大捕获字节

    private static final long DRAIN_JOIN_TIMEOUT_MS = 2_000L; // 子进程退出后等待输出排空线程的上限
    private static final long TERMINATE_WAIT_SECONDS = 2L; // 强杀子进程后的等待回收上限
    private static final int MAX_ERROR_DETAIL_CHARS = 160; // 返回给调用方的 stderr 截断上限
    private static final Pattern CLI_METACHARS =
        Pattern.compile("[&|<>^%!;$`\"'()\\r\\n\\x00]+"); // POSIX shell 与 Windows cmd.exe 危险元字符
    private static final Pattern BATCH_UNSAFE_ARG =
        Pattern.compile("[&|<>^%!;\"\\r\\n\\x00]"); // Windows .cmd/.bat 参数拦截字符集
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+"); // 连续空白折叠

    /** 按引擎类型拼装纯参数数组命令，不经过任何 shell 解释器 */
    List<String> buildCommand(LocalWhisperTranscriber.ResolvedEngine engine, Path audioFile, Path outputPrefix,
        Path workDir, String language, String contextPrompt) {
        String safePrompt = sanitizeCliPrompt(contextPrompt);
        List<String> argv = new ArrayList<>();
        if (engine.getKind() == LocalWhisperTranscriber.EngineKind.WHISPER_CPP) {
            // whisper.cpp 接收的是输出文件前缀，它会自行加上文本扩展名。
            argv.addAll(List.of(engine.getBinary().toString(), "-m", engine.getModel(), "-f", audioFile.toString(),
                "-nt", "-otxt", "-of", outputPrefix.toString(), "-l", language));
            if (!safePrompt.isEmpty()) {
                argv.addAll(List.of("--prompt", safePrompt));
            }
        } else {
            argv.addAll(List.of(engine.getBinary().toString(), audioFile.toString(), "--model", engine.getModel(),
                "--output_format", "txt", "--output_dir", workDir.toString(), "--fp16", "False"));
            // 让 OpenAI Whisper 自行识别语言时要省略语言参数。
            if (!"auto".equalsIgnoreCase(language)) {
                argv.addAll(List.of("--language", language));
            }
            if (!safePrompt.isEmpty()) {
                argv.addAll(List.of("--initial_prompt", safePrompt));
            }
        }
        return List.copyOf(argv);
    }

    /** 以有界输出与硬超时方式执行子进程，超时或取消时递归清理整个子进程树 */
    ExecutionOutput executeBounded(List<String> argv, Path workDir, Duration timeout) throws IOException {
        validateBatchArguments(argv);
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workDir.toFile());
        Process process = builder.start();
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("关闭本地 Whisper 子进程标准输入失败（已忽略）: {}", e.getMessage());
        }

        // 标准输出和报错要同时读走，任何一边写满都可能卡住转写进程。
        AtomicReference<BoundedBytes> stdoutRef = new AtomicReference<>(new BoundedBytes(new byte[0], false));
        AtomicReference<BoundedBytes> stderrRef = new AtomicReference<>(new BoundedBytes(new byte[0], false));
        Thread outThread =
            Thread.startVirtualThread(() -> stdoutRef.set(readBounded(process.getInputStream(), MAX_OUTPUT_BYTES)));
        Thread errThread =
            Thread.startVirtualThread(() -> stderrRef.set(readBounded(process.getErrorStream(), MAX_STDERR_BYTES)));

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            terminateProcessTree(process);
            Thread.currentThread().interrupt();
            throw new VoiceService.VoiceException("本地语音转写已取消");
        }
        // 超时后先停掉整组进程，再让读输出的线程收尾。
        if (!finished) {
            terminateProcessTree(process);
            joinQuietly(outThread);
            joinQuietly(errThread);
            return new ExecutionOutput(-1, true, stdoutRef.get(), stderrRef.get());
        }
        // 进程退出时最后一段文字可能还在管道里，给两个读取线程留一点时间。
        joinQuietly(outThread);
        joinQuietly(errThread);
        return new ExecutionOutput(process.exitValue(), false, stdoutRef.get(), stderrRef.get());
    }

    /** 优先从预期输出文件读取转写文本，不存在或为空时回退到有界标准输出 */
    String extractText(Path expectedTxt, ExecutionOutput exec) throws IOException {
        String fromFile = readOutputFile(expectedTxt);
        if (!fromFile.isEmpty()) return fromFile;
        Checks.isTrue(!exec.getStdout().isTruncated(),
            () -> new VoiceService.VoiceException("本地语音转写输出过大，请缩短录音后重试"));
        return new String(exec.getStdout().getBytes(), StandardCharsets.UTF_8).strip();
    }

    /** 先查结果文件的大小，太长时直接提示缩短录音，避免整份读进内存。 */
    private static String readOutputFile(Path expectedTxt) throws IOException {
        if (!Files.isRegularFile(expectedTxt)) return "";
        long size = Files.size(expectedTxt);
        Checks.isTrue(size <= MAX_OUTPUT_BYTES, () -> new VoiceService.VoiceException("本地语音转写输出过大，请缩短录音后重试"));
        return Files.readString(expectedTxt, StandardCharsets.UTF_8).strip();
    }

    /** 防御 Windows BatBadBut（CVE-2024-24576）：调用 .cmd/.bat 时拒绝任何含 cmd.exe 元字符的参数 */
    static void validateBatchArguments(List<String> argv) {
        if (argv == null || argv.isEmpty()) {
            return;
        }
        String exe = argv.getFirst().toLowerCase(Locale.ROOT);
        if (!exe.endsWith(".cmd") && !exe.endsWith(".bat")) {
            return;
        }
        for (int i = 1; i < argv.size(); i++) {
            String arg = argv.get(i);
            Checks.isTrue(arg == null || !BATCH_UNSAFE_ARG.matcher(arg).find(),
                () -> new VoiceService.VoiceException("本地 Whisper 批处理参数包含不安全的命令行元字符，已拒绝执行"));
        }
    }

    /** 净化传入 CLI 的上下文提示词，剥离 shell/cmd 元字符并避免前导连字符被误认成选项 */
    static String sanitizeCliPrompt(String rawPrompt) {
        String safe = VoiceContextBuilder.sanitizePrompt(rawPrompt);
        if (safe.isEmpty()) {
            return "";
        }
        safe = MULTI_SPACE.matcher(CLI_METACHARS.matcher(safe).replaceAll(" ")).replaceAll(" ").strip();
        if (safe.isEmpty()) {
            return "";
        }
        return safe.startsWith("-") ? "Context: " + safe : safe;
    }

    /** 只把一小段单行报错带回界面，避免整篇运行日志挤占提示框。 */
    static String sanitizeErrorDetail(BoundedBytes stderr) {
        String raw = new String(stderr.getBytes(), StandardCharsets.UTF_8).strip();
        String text = MULTI_SPACE.matcher(raw).replaceAll(" ");
        return text.length() > MAX_ERROR_DETAIL_CHARS ? text.substring(0, MAX_ERROR_DETAIL_CHARS) + "…" : text;
    }

    private static void terminateProcessTree(Process process) {
        // 先递归终止子进程树再终止主进程，避免 Windows 包装脚本残留锁住临时目录
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException e) {
            log.debug("清理本地 Whisper 子进程树异常（继续终止主进程）: {}", e.getMessage());
        }
        process.destroyForcibly();
        try {
            process.waitFor(TERMINATE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 输出管道中途关闭时仍保留已读到的部分，方便定位转写失败的原因。 */
    private static BoundedBytes readBounded(InputStream in, int maxBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        boolean truncated = false;
        try (InputStream stream = in) {
            truncated = copyBounded(stream, out, maxBytes);
        } catch (IOException e) {
            log.debug("读取本地 Whisper 子进程输出流结束: {}", e.getMessage());
        }
        return new BoundedBytes(out.toByteArray(), truncated);
    }

    /** 限制在内存里保留的输出量，调用方还要知道结果是否完整。 */
    private static boolean copyBounded(InputStream stream, ByteArrayOutputStream out, int maxBytes) throws IOException {
        byte[] buf = new byte[4096];
        boolean truncated = false;
        int read;
        while ((read = stream.read(buf)) != -1) {
            int remaining = maxBytes - out.size();
            // 已存够的部分不再追加，但要继续读到结尾，否则子进程可能一直等管道腾出空间。
            if (remaining <= 0) {
                truncated = true;
                continue;
            }
            // 最后一批字节也可能只放得下一部分。
            int take = Math.min(read, remaining);
            out.write(buf, 0, take);
            if (take < read) truncated = true;
        }
        return truncated;
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(DRAIN_JOIN_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Getter
    static class BoundedBytes {
        private final byte[] bytes; // 在字节上限内捕获的输出内容
        private final boolean truncated; // 是否因超过上限发生截断

        BoundedBytes(byte[] bytes, boolean truncated) {
            this.bytes = bytes;
            this.truncated = truncated;
        }
    }

    @Getter
    static class ExecutionOutput {
        private final int exitCode; // 子进程退出码，超时时为 -1
        private final boolean timedOut; // 是否因超时被强杀
        private final BoundedBytes stdout; // 有界标准输出
        private final BoundedBytes stderr; // 有界错误输出

        ExecutionOutput(int exitCode, boolean timedOut, BoundedBytes stdout, BoundedBytes stderr) {
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }
}
