package com.pilot.server.tool;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.code.InlineCodeDiagnostics;
import com.pilot.core.tool.code.LspManager;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.tool.search.WebFetchTool;
import com.pilot.core.tool.search.WebSearchConfig;
import com.pilot.core.tool.search.WebSearchProvider;
import com.pilot.core.tool.search.WebSearchTool;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.search.LocalSearchRuntime;
import com.pilot.server.search.WebSearchSettings;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * 工作区工具资源缓存与生命周期管理协作者。
 * 负责管理工作区 LRU 工具表缓存、{@link LspPool} 所有权切换、{@link CodeIndex} 与内联诊断状态缓存，
 * 以及 Web 搜索/抓取客户端的共享与销毁。
 */
@Slf4j
class WorkspaceToolResources implements AutoCloseable {

    private static final Duration WEB_CONNECT_TIMEOUT = Duration.ofSeconds(5); // 网页工具连接超时时间
    private static final int CACHE_LIMIT = 64; // 工作区缓存条目上限

    private final WebSearchProperties webSearchProperties; // 默认 Web 搜索配置
    private final ObjectMapper mapper; // JSON 编解码器
    private final HttpClient webClient =
        HttpClient.newBuilder().connectTimeout(WEB_CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build(); // 默认 HTTP 客户端（禁用自动重定向）
    private final Map<String, ToolRegistry> registryCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ToolRegistry> eldest) {
            return size() > CACHE_LIMIT;
        }
    }; // 按规范化工作区键缓存的只读/默认工具表
    private final LinkedHashMap<String, InlineCodeDiagnostics.SharedState> inlineDiagnosticStates =
        new LinkedHashMap<>(16, 0.75f, true); // 按工作区缓存的内联诊断共享状态
    private final LinkedHashMap<String, CodeIndex> codeIndexes = new LinkedHashMap<>(16, 0.75f, true); // 按工作区缓存的增量代码索引

    private volatile LspPool lspPool = new LspPool(); // 语言服务器进程池（默认自持有，可替换为全局共享实例）
    private boolean ownsLspPool = true; // 是否由当前资源池负责关闭 lspPool
    private WebSearchSettings webSearchSettings; // 可选动态 Web 搜索配置
    private ObjectProvider<LocalSearchRuntime> localSearchRuntime; // 可选本地搜索引擎运行时
    private volatile WebSearchTool sharedSearchTool; // 基于动态搜索配置复用的搜索工具实例

    WorkspaceToolResources(WebSearchProperties webSearchProperties, ObjectMapper mapper) {
        this.webSearchProperties = Checks.isNotNull(webSearchProperties, "webSearchProperties 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    ToolRegistry getOrCreateRegistry(Path root, Supplier<ToolRegistry> creator) {
        return registryCache.computeIfAbsent(workspaceCacheKey(root), ignored -> creator.get());
    }

    void clearRegistryCache() {
        registryCache.clear();
    }

    /** 搜索设置变了，旧工具表里还握着旧的搜索工具，需要一起更新。 */
    void setWebSearchSettings(WebSearchSettings settings) {
        this.webSearchSettings = settings;
        this.sharedSearchTool = settings == null ? null : new WebSearchTool(settings::httpClient, mapper,
            () -> ensureLocalSearchIfNeeded(settings.toConfig()));
        this.registryCache.clear();
    }

    void setLocalSearchRuntime(ObjectProvider<LocalSearchRuntime> runtime) {
        this.localSearchRuntime = runtime;
    }

    /** 切换为全局共享 {@link LspPool}，并在接管前关闭原自建进程池。 */
    void setLspPool(LspPool sharedLspPool) {
        if (sharedLspPool == null || sharedLspPool == this.lspPool) {
            return;
        }
        LspPool previous = this.lspPool;
        boolean previousOwned = this.ownsLspPool;
        this.lspPool = sharedLspPool;
        this.ownsLspPool = false;
        this.registryCache.clear();
        if (previousOwned && previous != null) {
            previous.close();
        }
    }

    /** 有运行时设置就用共享的搜索工具，否则按启动配置创建。 */
    WebSearchTool searchTool() {
        WebSearchTool shared = sharedSearchTool;
        if (shared != null) {
            return shared;
        }
        return new WebSearchTool(webClient, mapper, webSearchProperties.toConfig());
    }

    WebFetchTool fetchTool() {
        WebSearchSettings settings = webSearchSettings;
        return settings == null ? new WebFetchTool(webClient) : new WebFetchTool(settings::httpClient);
    }

    LspManager lspManagerFor(Path root) {
        return lspPool.acquireCachedManager(root);
    }

    LspManager existingLspManagerFor(Path root) {
        return lspPool.findCachedManager(root);
    }

    LspManager createTransientLspManager(Path root) {
        return lspPool.createTransientManager(root);
    }

    void releaseTransientLspManager(LspManager lsp) {
        lspPool.releaseTransientManager(lsp);
    }

    /** 同一目录复用上一次的诊断状态，打开太多项目时逐出旧记录。 */
    InlineCodeDiagnostics.SharedState inlineDiagnosticStateFor(Path root) {
        synchronized (codeIndexes) {
            InlineCodeDiagnostics.SharedState state = inlineDiagnosticStates.computeIfAbsent(workspaceCacheKey(root),
                ignored -> new InlineCodeDiagnostics.SharedState());
            if (inlineDiagnosticStates.size() > CACHE_LIMIT) {
                inlineDiagnosticStates.pollFirstEntry();
            }
            return state;
        }
    }

    /** 长期打开的项目共用索引，临时工作树用自己的索引。 */
    CodeIndex codeIndexFor(Path root, boolean cacheWorkspaceResources) {
        if (!cacheWorkspaceResources) {
            return new CodeIndex(root);
        }
        CodeIndex evicted;
        CodeIndex index;
        synchronized (codeIndexes) {
            index = codeIndexes.computeIfAbsent(workspaceCacheKey(root), ignored -> new CodeIndex(root));
            evicted = codeIndexes.size() > CACHE_LIMIT ? codeIndexes.pollFirstEntry().getValue() : null;
        }
        // 锁里只做查找和替换，耗时的关闭操作放到锁外。
        if (evicted != null) {
            evicted.close();
        }
        return index;
    }

    int cachedLspManagerCount() {
        return lspPool.countCachedManagers();
    }

    int cachedInlineStateCount() {
        synchronized (codeIndexes) {
            return inlineDiagnosticStates.size();
        }
    }

    /** 共享的语言服务池由外部管理，这里只关自己创建的池和索引。 */
    @Override
    public void close() {
        webClient.close();
        if (ownsLspPool) {
            lspPool.close();
        }
        List<CodeIndex> toClose;
        synchronized (codeIndexes) {
            inlineDiagnosticStates.clear();
            toClose = List.copyOf(codeIndexes.values());
            codeIndexes.clear();
        }
        toClose.forEach(CodeIndex::close);
        log.debug("已释放工作区工具资源：closedIndexes={}, ownsLspPool={}", toClose.size(), ownsLspPool);
    }

    /** 明确选了本地搜索，或者自动选择却没配其他服务时，才需要启动本地进程。 */
    private WebSearchConfig ensureLocalSearchIfNeeded(WebSearchConfig config) {
        if (config == null || localSearchRuntime == null) return config;
        boolean needsLocal = config.provider() == WebSearchProvider.SEARXNG
            || (config.provider() == WebSearchProvider.AUTO && config.configuredApiProviders().isEmpty());
        if (!needsLocal) return config;
        LocalSearchRuntime runtime = localSearchRuntime.getIfAvailable();
        if (runtime != null) runtime.ensureStarted();
        return config;
    }

    private static String workspaceCacheKey(Path root) {
        return HostOs.isWindows() ? root.toString().toLowerCase(Locale.ROOT) : root.toString();
    }
}
