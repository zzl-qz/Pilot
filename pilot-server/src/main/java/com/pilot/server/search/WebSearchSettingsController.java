package com.pilot.server.search;

import java.net.http.HttpClient;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.core.tool.search.WebSearchTool;
import com.pilot.kit.util.Checks;
import com.pilot.server.model.ModelRuntimeSettings;

import tools.jackson.databind.ObjectMapper;

/**
 * 联网搜索设置与实时测试接口：API Key 只写不读，任何响应均不回传明文密钥。
 */
@RestController
@RequestMapping("/api/settings/web-search")
public class WebSearchSettingsController {

    private final WebSearchSettings settings; // 联网搜索运行时设置服务
    private final ObjectMapper mapper; // 搜索工具 JSON 编解码器
    private final ObjectProvider<LocalSearchRuntime> runtimeProvider; // 本机原生搜索运行时（可选）
    private final ObjectProvider<ModelRuntimeSettings> modelRuntimeProvider; // 当前模型运行时配置（可选）

    public WebSearchSettingsController(WebSearchSettings settings, ObjectMapper mapper,
        ObjectProvider<LocalSearchRuntime> runtimeProvider,
        ObjectProvider<ModelRuntimeSettings> modelRuntimeProvider) {
        this.settings = Checks.isNotNull(settings, "WebSearchSettings 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.runtimeProvider = Checks.isNotNull(runtimeProvider, "LocalSearchRuntime 提供器不能为空");
        this.modelRuntimeProvider = Checks.isNotNull(modelRuntimeProvider, "ModelRuntimeSettings 提供器不能为空");
    }

    /** 读取当前联网搜索设置、各提供商脱敏状态与本机运行时状态 */
    @GetMapping
    public WebSearchSettings.View get() {
        return currentView();
    }

    /** 更新联网搜索设置并持久化生效 */
    @PutMapping
    public WebSearchSettings.View update(@RequestBody(required = false) UpdateRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        settings.update(request.toCommand());
        return currentView();
    }

    /** 清除指定提供商或当前提供商的已保存 API Key */
    @DeleteMapping("/api-key")
    public WebSearchSettings.View clearApiKey(@RequestParam(required = false) String provider) {
        settings.clearApiKey(provider);
        return currentView();
    }

    /** 只读实时搜索测试：支持叠加当前表单中尚未保存的字段；不落盘、不回传密钥，始终绕过短时冷却 */
    @PostMapping("/test")
    public TestResponse test(@RequestBody(required = false) TestRequest request) {
        String query = request == null || request.query() == null || request.query().isBlank() ? "Spring Boot 3"
            : request.query().strip();
        WebSearchSettings.UpdateCommand overrides = request == null ? null : request.toOverrides();
        // 本次测试可以用页面上尚未保存的值，不动正在生效的设置。
        WebSearchConfig config = settings.probeConfig(overrides, WebSearchConfig.PublicSources.DEFAULT);
        ensureLocalRuntimeStartedIfNeeded(config);

        // 临时改了代理就为这次测试单独建连接，结束后只关闭临时客户端。
        HttpClient tempClient =
            request != null && request.proxy() != null ? settings.createTemporaryClientIfNeeded(request.proxy()) : null;
        try {
            HttpClient client = tempClient != null ? tempClient : settings.httpClient();
            WebSearchTool tool = new WebSearchTool(client, mapper, config);
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("query", query);
            args.put("count", request != null && request.count() != null ? request.count() : 5);
            if (request != null && request.category() != null && !request.category().isBlank()) {
                args.put("category", request.category().strip());
            }
            // 把试过哪些来源、哪里失败也一起回给用户，便于判断哪个设置起了作用。
            WebSearchTool.SearchReport report = tool.executeDetailed(args, true);
            return new TestResponse(report.ok(), report.sourceId(), report.sourceLabel(), report.triedSources(),
                report.hits(), report.answers(), report.warnings(), report.error(), report.elapsedMs());
        } finally {
            if (tempClient != null) {
                tempClient.close();
            }
        }
    }

    /** 重启本机托管搜索网关并返回最新视图 */
    @PostMapping("/restart-local")
    public WebSearchSettings.View restartLocal() {
        LocalSearchRuntime runtime = Checks.isNotNull(runtimeProvider.getIfAvailable(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前未加载本机搜索运行时"));
        LocalSearchRuntime.RuntimeStatus status = runtime.restart();
        return settings.view(status, nativeSearchState());
    }

    /** 选了 SearXNG，或自动模式下还没配 API 时，才需要检查是否启动本机搜索服务。 */
    private void ensureLocalRuntimeStartedIfNeeded(WebSearchConfig config) {
        boolean needsLocal = config.provider() == WebSearchProvider.SEARXNG
            || (config.provider() == WebSearchProvider.AUTO && config.configuredApiProviders().isEmpty());
        if (!needsLocal) return;
        LocalSearchRuntime runtime = runtimeProvider.getIfAvailable();
        if (runtime != null) runtime.ensureStarted();
    }

    private WebSearchSettings.View currentView() {
        LocalSearchRuntime runtime = runtimeProvider.getIfAvailable();
        LocalSearchRuntime.RuntimeStatus status = runtime == null ? null : runtime.status();
        return settings.view(status, nativeSearchState());
    }

    /** 告诉设置页这次联网会用模型自带搜索还是 Pilot 里配置的搜索源。 */
    private WebSearchSettings.NativeSearchState nativeSearchState() {
        ModelRuntimeSettings modelRuntime = modelRuntimeProvider.getIfAvailable();
        if (modelRuntime == null) {
            return new WebSearchSettings.NativeSearchState(false, "");
        }
        try {
            ModelRuntimeSettings.View view = modelRuntime.current();
            boolean nativeWeb = view.nativeCapabilities() != null && view.nativeCapabilities().contains("WEB_SEARCH");
            // 用户明确要求优先用 Pilot 时，即使模型支持搜索也要按用户选择显示。
            if (settings.preferPilotSearch()) {
                return new WebSearchSettings.NativeSearchState(false,
                    "已开启「优先使用 Pilot 自配置搜索」：当前模型（" + view.model() + "）将统一调用下方配置的搜索源。");
            }
            if (nativeWeb) {
                return new WebSearchSettings.NativeSearchState(true,
                    "当前模型（" + view.model() + "）默认启用了模型商内置搜索；如需改用下方博查/Tavily/SearXNG，请开启「优先使用 Pilot 自配置搜索」。");
            }
            return new WebSearchSettings.NativeSearchState(false,
                "当前模型（" + view.model() + "）未启用原生搜索，所有联网搜索均走下方 Pilot 配置。");
        } catch (RuntimeException ignored) {
            // 模型当前不可查询时保留搜索设置页面，只略过这条提示。
            return new WebSearchSettings.NativeSearchState(false, "");
        }
    }

    public record UpdateRequest(String provider, String apiKey, Boolean clearApiKey, String apiEndpoint,
        String searxngEndpoint, Boolean fallbackEnabled, Boolean preferPilotSearch, String proxy) {
        WebSearchSettings.UpdateCommand toCommand() {
            return new WebSearchSettings.UpdateCommand(provider, apiKey, clearApiKey, apiEndpoint, searxngEndpoint,
                fallbackEnabled, preferPilotSearch, proxy);
        }
    }

    public record TestRequest(String query, Integer count, String category, String provider, String apiKey,
        Boolean clearApiKey, String apiEndpoint, String searxngEndpoint, Boolean fallbackEnabled, String proxy) {
        WebSearchSettings.UpdateCommand toOverrides() {
            return new WebSearchSettings.UpdateCommand(provider, apiKey, clearApiKey, apiEndpoint, searxngEndpoint,
                fallbackEnabled, null, proxy);
        }
    }

    public record TestResponse(boolean ok, String sourceId, String sourceLabel, List<String> triedSources,
        List<SearchHit> hits, List<String> answers, List<String> warnings, String error, long elapsedMs) {
    }
}
