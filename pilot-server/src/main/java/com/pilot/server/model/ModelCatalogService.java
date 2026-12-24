package com.pilot.server.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.pilot.core.model.ModelCatalog;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;

/**
 * 代理后端探测「可用模型」与本机免密钥模型服务清单：
 * 密钥只在内存过一遍，不落盘、不进日志；本机扫描固定不附带已保存密钥，防止云端密钥泄漏到本机端口。
 */
@Component
public class ModelCatalogService {

    private static final Duration LOCAL_SCAN_TIMEOUT = Duration.ofMillis(1200); // 单端口本机探测超时
    private static final long FUTURE_TIMEOUT_BUFFER_MS = 150L; // 异步等待兜底余量
    private static final List<LocalService> LOCAL_SERVICES =
        List.of(new LocalService("Ollama", "http://127.0.0.1:11434/v1"),
            new LocalService("LM Studio", "http://127.0.0.1:1234/v1"),
            new LocalService("llama.cpp", "http://127.0.0.1:8080/v1"),
            new LocalService("vLLM", "http://127.0.0.1:8000/v1"));

    private final ModelSettings settings; // 当前模型配置（仅单端点探测需要，纯本机扫描允许为空）
    private final ObjectMapper objectMapper; // 模型目录 JSON 编解码器
    private final HttpClient httpClient; // 复用的模型 HTTP 客户端

    public ModelCatalogService(ModelSettings settings, ObjectMapper objectMapper,
        @Qualifier("modelHttpClient") HttpClient httpClient) {
        this.settings = settings;
        this.objectMapper = Checks.isNotNull(objectMapper, "ObjectMapper 不能为空");
        this.httpClient = Checks.isNotNull(httpClient, "HttpClient 不能为空");
    }

    /** 拉取指定或已保存端点的可用模型名列表 */
    public List<String> fetchAvailableModels(String endpoint, String apiKey) {
        ModelSettings activeSettings = Checks.isNotNull(settings, "ModelSettings 不能为空");
        ModelSettings.Snapshot target = activeSettings.probeTarget(endpoint, apiKey);
        return ModelCatalog.fetch(httpClient, objectMapper, URI.create(target.endpoint()), target.apiKey());
    }

    /** 并发低超时扫描本机常见免密钥回环服务；离线、超时或非模型服务静默跳过，绝不附带已保存密钥 */
    public List<LocalModelService> scanLocalServices() {
        return scanLocalServices(LOCAL_SERVICES, LOCAL_SCAN_TIMEOUT);
    }

    /** 同时查询几个本机模型服务，只返回能正常取到列表的那些。 */
    List<LocalModelService> scanLocalServices(List<LocalService> targets, Duration timeout) {
        if (targets == null || targets.isEmpty()) {
            return List.of();
        }
        Duration effective = timeout == null || timeout.isNegative() || timeout.isZero() ? LOCAL_SCAN_TIMEOUT : timeout;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<LocalModelService>> probes = new ArrayList<>();
            // 先把查询都发出去，不让前一个服务的超时拖住其他服务。
            for (LocalService service : targets) {
                probes.add(CompletableFuture.supplyAsync(() -> probeLocal(service, effective), executor));
            }
            // 给网络超时留一点收尾时间，单个服务失败不影响其他结果。
            long waitMs = effective.toMillis() + FUTURE_TIMEOUT_BUFFER_MS;
            return probes.stream()
                .map(probe -> probe.completeOnTimeout(null, waitMs, TimeUnit.MILLISECONDS)
                    .exceptionally(error -> null).join())
                .filter(Objects::nonNull).toList();
        }
    }

    private LocalModelService probeLocal(LocalService service, Duration timeout) {
        try {
            List<String> found =
                ModelCatalog.fetch(httpClient, objectMapper, URI.create(service.getEndpoint()), null, timeout);
            return new LocalModelService(service.getName(), service.getEndpoint(), found);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public record LocalModelService(String name, String endpoint, List<String> models) {
    }

    /** 待探测的本机回环模型服务描述 */
    @Getter
    static class LocalService {
        private final String name; // 服务名称（如 Ollama / LM Studio）
        private final String endpoint; // 回环兼容接口地址

        LocalService(String name, String endpoint) {
            this.name = name;
            this.endpoint = endpoint;
        }
    }
}
