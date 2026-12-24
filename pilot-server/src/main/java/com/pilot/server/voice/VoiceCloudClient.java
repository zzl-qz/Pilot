package com.pilot.server.voice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 语音转写 HTTP 客户端：负责向 OpenAI 兼容或本机 whisper.cpp 服务发送 multipart 音频上传请求，
 * 并完成响应字节封顶、转写文本解析与上游错误翻译。
 */
@Slf4j
class VoiceCloudClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10); // 建连超时
    private static final Duration TRANSCRIBE_TIMEOUT = Duration.ofSeconds(60); // 上传音频并等待转写结果超时
    private static final int MAX_RESPONSE_BYTES = 256 * 1024; // 响应体读取上限（256KB）
    private static final int MAX_TEXT_CHARS = 20_000; // 转写文本最大字符数
    private static final int MAX_UPSTREAM_ERROR_CHARS = 120; // 上游错误摘录最大长度
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+"); // 连续空白折叠

    private final ObjectMapper mapper; // JSON 编解码器
    private final HttpClient client; // 禁止重定向的 HTTP 客户端

    VoiceCloudClient(ObjectMapper mapper) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.client =
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 将音频以 multipart/form-data 上传到目标转写端点并返回原始识别文本 */
    String transcribe(Target target, byte[] audio, String mime, String extension, String safePrompt) {
        String boundary = "pilot-voice-" + UUID.randomUUID();
        try {
            // 1. 组装 multipart 请求体并按需携带 Bearer 鉴权头
            byte[] payload = buildMultipartBody(boundary, target.getModel(), safePrompt, extension, mime, audio);
            HttpRequest.Builder request = HttpRequest.newBuilder(target.getEndpoint()).timeout(TRANSCRIBE_TIMEOUT)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary);
            if (target.getApiKey() != null && !target.getApiKey().isBlank()) {
                request.header("Authorization", "Bearer " + target.getApiKey());
            }

            // 2. 发送请求并在有界字节内读取响应体
            HttpResponse<InputStream> response =
                client.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            byte[] result;
            try (var input = response.body()) {
                result = input.readNBytes(MAX_RESPONSE_BYTES + 1);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw upstreamFailure(response.statusCode(), target, result);
            }

            // 3. 解析并校验转写结果文本
            return parseTranscriptionText(result);
        } catch (HttpTimeoutException e) {
            throw new VoiceService.VoiceException("语音转写超时，请重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VoiceService.VoiceException("语音转写已取消");
        } catch (IOException e) {
            throw new VoiceService.VoiceException("无法连接语音服务，请检查端点或网络后重试");
        }
    }

    /** 把模型、可选的提示词和原始录音放在同一次表单上传里。 */
    static byte[] buildMultipartBody(String boundary, String model, String prompt, String extension, String mime,
        byte[] audio) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(audio.length + prompt.length() + 1024);
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n" + model + "\r\n")
            .getBytes(StandardCharsets.UTF_8));
        // 没有提示词时省去这一项，让服务端采用默认处理方式。
        if (!prompt.isBlank()) {
            body.write(
                ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"prompt\"\r\n\r\n" + prompt + "\r\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        // 文件头沿用录音的格式，音频字节直接写入，不能当文字转码。
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording."
            + extension + "\"\r\nContent-Type: " + mime + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(audio);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return body.toByteArray();
    }

    /** 根据上游状态码给出可操作的提示，再附上服务商返回的简短原因。 */
    VoiceService.VoiceException upstreamFailure(int statusCode, Target target, byte[] result) {
        // 中转站的 503 通常是没有该模型的渠道，带出上游可读原因便于定位
        String upstream = upstreamError(result);
        log.warn("语音转写失败：HTTP {}，端点 {}，模型 {}{}", statusCode, target.getEndpoint(), target.getModel(),
            upstream.isBlank() ? "" : "，上游：" + upstream);
        String message = switch (statusCode) {
            case 401, 403 -> "语音服务鉴权失败，请检查设置中的语音 API Key";
            case 404, 405 -> "当前服务不支持语音转写，请在设置 → 模型 → 语音输入中配置支持转写的端点和模型";
            // 中转/兼容网关常缺少 /audio/transcriptions 路由或对应模型渠道
            case 500, 502, 503, 504 -> "语音服务不可用（HTTP " + statusCode + "）。端点可能不提供转写能力，请在设置 → 模型 → 语音输入中配置独立的转写端点与模型";
            case 429 -> "语音服务请求过多或额度不足，请稍后重试";
            default -> "语音服务未能完成转写（HTTP " + statusCode + "），请检查语音模型配置后重试";
        };
        return new VoiceService.VoiceException(withUpstream(message, upstream));
    }

    /** 区分响应格式不对、没听出文字和结果过长，方便用户决定改配置还是重录。 */
    String parseTranscriptionText(byte[] result) {
        Checks.isTrue(result.length <= MAX_RESPONSE_BYTES,
            () -> new VoiceService.VoiceException("语音服务返回内容过大，请缩短录音后重试"));
        String text;
        try {
            text = mapper.readTree(result).path("text").asText("").strip();
        } catch (RuntimeException e) {
            throw new VoiceService.VoiceException("语音服务返回格式不正确，请检查转写端点");
        }
        Checks.isTrue(!text.isEmpty(), () -> new VoiceService.VoiceException("没有识别到文字，请重试或重新录音"));
        Checks.isTrue(text.length() <= MAX_TEXT_CHARS, () -> new VoiceService.VoiceException("转写文字过长，请缩短录音后重试"));
        return text;
    }

    /** 提取上游报错原因，兼容 OpenAI 风格 {"error":{"message":…}} 与 one-api/new-api 的 {"message":…} */
    String upstreamError(byte[] body) {
        if (body.length == 0) {
            return "";
        }
        try {
            var node = mapper.readTree(body);
            // 有的服务把报错放在 error 里，也有网关直接返回顶层的 message。
            String text = node.path("error").path("message").asText("");
            if (text.isBlank()) {
                text = node.path("message").asText("");
            }
            // 压成一行并限制长度，避免一条错误把整段上游日志带到界面上。
            text = MULTI_SPACE.matcher(text.strip()).replaceAll(" ");
            return text.length() > MAX_UPSTREAM_ERROR_CHARS ? text.substring(0, MAX_UPSTREAM_ERROR_CHARS) + "…" : text;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String withUpstream(String message, String upstream) {
        return upstream.isBlank() ? message : message + "（上游： " + upstream + "）";
    }

    @Getter
    static class Target {
        private final URI endpoint; // 实际请求的转写端点
        private final String apiKey; // 鉴权密钥（可为空，如本机回环端点）
        private final String model; // 请求体中的模型标识

        Target(URI endpoint, String apiKey, String model) {
            this.endpoint = endpoint;
            this.apiKey = apiKey;
            this.model = model;
        }
    }
}
