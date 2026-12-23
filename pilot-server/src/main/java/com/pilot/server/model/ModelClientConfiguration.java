package com.pilot.server.model;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.model.ModelClient;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 模型 HTTP 客户端与热切换代理装配配置：统一管理建连超时、多协议路由以及备用预设故障转移绑定。
 */
@Configuration(proxyBeanMethods = false)
public class ModelClientConfiguration {

    @Bean(destroyMethod = "shutdownNow")
    HttpClient modelHttpClient(@Value("${pilot.model.connect-timeout-seconds:10}") long connectTimeoutSeconds) {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(connectTimeoutSeconds)).build();
    }

    /** 返回带备用预设链与跨供应商解析能力的热切换模型客户端代理 */
    @Bean
    ModelClient modelClient(ModelSettings settings, ModelProfileStore profiles, ObjectMapper objectMapper,
        ModelRuntimeSettings runtime, @Qualifier("modelHttpClient") HttpClient httpClient) {
        Checks.isNotNull(profiles, "profiles 不能为空");
        return createProvider(settings, runtime, objectMapper, httpClient).withFallback(profiles::fallbackTarget)
            .withProfileResolver(profiles::findSnapshot);
    }

    ModelClient modelClient(ModelSettings settings, ObjectMapper objectMapper, ModelRuntimeSettings runtime,
        HttpClient httpClient) {
        return createProvider(settings, runtime, objectMapper, httpClient);
    }

    /** 供无 Spring 的 CLI/ACP 入口构建复用协议发现与动态配置刷新的 ModelClientProvider */
    public static ModelClientProvider createProvider(ModelSettings settings, ModelRuntimeSettings runtime,
        ObjectMapper objectMapper, HttpClient httpClient) {
        Checks.isNotNull(settings, "settings 不能为空");
        Checks.isNotNull(runtime, "runtime 不能为空");
        Checks.isNotNull(objectMapper, "objectMapper 不能为空");
        Checks.isNotNull(httpClient, "httpClient 不能为空");
        return new ModelClientProvider(settings, snapshot -> {
            ModelRuntimeSettings.RequestTimeouts limits = runtime.timeouts(snapshot);
            return new DiscoveredModelClient(snapshot, runtime, httpClient, objectMapper,
                Duration.ofSeconds(limits.totalSeconds()), Duration.ofSeconds(limits.idleSeconds()));
        }, runtime::revision);
    }
}
