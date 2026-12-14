package com.pilot.server.model;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.model.ModelClient;

import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
public class ModelClientConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    HttpClient modelHttpClient(@Value("${pilot.model.connect-timeout-seconds:10}") long connectTimeoutSeconds) {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(connectTimeoutSeconds)).build();
    }

    /**
     * 返回热切换代理：按当前端点协议选择 OpenAI Chat Completions、OpenAI Responses 或 Anthropic Messages，
     * 配置变化时在下一次请求前重建对应客户端。
     */
    @Bean
    ModelClient modelClient(ModelSettings settings, ModelProfileStore profiles, ObjectMapper objectMapper,
        ModelRuntimeSettings runtime, @Qualifier("modelHttpClient") HttpClient httpClient) {
        return modelClientProvider(settings, objectMapper, runtime, httpClient).withFallback(profiles::fallbackTarget)
            .withProfileResolver(profiles::findSnapshot);
    }

    ModelClient modelClient(ModelSettings settings, ObjectMapper objectMapper, ModelRuntimeSettings runtime,
        HttpClient httpClient) {
        return modelClientProvider(settings, objectMapper, runtime, httpClient);
    }

    private ModelClientProvider modelClientProvider(ModelSettings settings, ObjectMapper objectMapper,
        ModelRuntimeSettings runtime, HttpClient httpClient) {
        return createProvider(settings, runtime, objectMapper, httpClient);
    }

    /** 供无 Spring 的 CLI/ACP 入口构建复用协议发现与动态配置刷新的 {@link ModelClientProvider}。 */
    public static ModelClientProvider createProvider(ModelSettings settings, ModelRuntimeSettings runtime,
        ObjectMapper objectMapper, HttpClient httpClient) {
        return new ModelClientProvider(settings, snapshot -> {
            var limits = runtime.timeouts(snapshot);
            return new DiscoveredModelClient(snapshot, runtime, httpClient, objectMapper,
                Duration.ofSeconds(limits.totalSeconds()), Duration.ofSeconds(limits.idleSeconds()));
        }, runtime::revision);
    }
}
