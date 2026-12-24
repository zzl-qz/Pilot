package com.pilot.server.settings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.frontend.FrontendStartup;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.SqliteStore;

import lombok.Getter;

/**
 * 运行状态接口：返回当前模型、权限档位、可用工具、原生引擎状态、存储健康度与活跃运行数。
 */
@RestController
@RequestMapping("/api/health")
public class HealthController {

    private static final long FRONTEND_STALE_TOLERANCE_MS = 2_000L; // 前端源码与打包产物的时间容差
    private static volatile Boolean frontendStale; // 缓存一次前端构建产物过期检测结果

    private final AgentProperties agentProperties; // 默认工作区配置
    private final ModelSettings modelSettings; // 模型配置快照入口
    private final PermissionSettings permissionSettings; // 权限档位配置
    private final ObjectProvider<ToolRegistry> toolRegistry; // 可选工具注册表提供者
    private ObjectProvider<SqliteStore> sqliteStore; // 可选 SQLite 存储提供者

    public HealthController(AgentProperties agentProperties, ModelSettings modelSettings,
        PermissionSettings permissionSettings, ObjectProvider<ToolRegistry> toolRegistry) {
        this.agentProperties = Checks.isNotNull(agentProperties, "AgentProperties 不能为空");
        this.modelSettings = Checks.isNotNull(modelSettings, "ModelSettings 不能为空");
        this.permissionSettings = Checks.isNotNull(permissionSettings, "PermissionSettings 不能为空");
        this.toolRegistry = Checks.isNotNull(toolRegistry, "ToolRegistry Provider 不能为空");
    }

    @Autowired(required = false)
    void setSqliteStore(ObjectProvider<SqliteStore> sqliteStore) {
        this.sqliteStore = sqliteStore;
    }

    /** 工作台可以据此区分服务在线、存储异常和本机可用的实际能力。 */
    @GetMapping
    public HealthResponse health(HttpServletRequest request) {
        ToolRegistry registry = toolRegistry.getIfAvailable();
        List<String> tools = registry == null ? List.of() : registry.tools().stream().map(Tool::name).toList();
        String workspace = agentProperties.workspace();
        // 非本机回环请求隐藏服务端绝对工作区路径，避免局域网暴露目录结构
        if (request != null && !isLoopback(request.getRemoteAddr())) {
            workspace = "";
        }
        StorageSnapshot storage = probeStorage();
        return new HealthResponse("ok", modelSettings.snapshot().model(), tools, permissionSettings.mode().name(),
            workspace, frontendStale(), sandboxStatus(), nativeEngineStatus(), storage.isHealthy(),
            storage.getActiveRuns());
    }

    public HealthResponse health() {
        return health(null);
    }

    /** 用活跃运行查询检查存储能否读取，未启用 SQLite 时不报故障。 */
    private StorageSnapshot probeStorage() {
        SqliteStore store = sqliteStore == null ? null : sqliteStore.getIfAvailable();
        if (store == null) {
            return new StorageSnapshot(true, 0);
        }
        try {
            int activeRuns = store.activeRunIds().size();
            return new StorageSnapshot(true, activeRuns);
        } catch (RuntimeException ignored) {
            return new StorageSnapshot(false, 0);
        }
    }

    private static NativeEngineStatus nativeEngineStatus() {
        boolean available = PilotNativeLibrary.isAvailable();
        String version = available ? PilotNativeLibrary.version() : "";
        return new NativeEngineStatus(available, available ? "native" : "fallback", version);
    }

    /** 沙箱状态：是否启用、能否建立、隔离强度与修复提示（Windows 受限令牌如实标记为 partial）。 */
    private static SandboxStatus sandboxStatus() {
        boolean windows = HostOs.isWindows();
        boolean enabled = OsSandbox.isSandboxEnabled();
        boolean available = OsSandbox.sandboxAvailable();
        String repair = windows
            ? "沙箱建立失败：运行 scripts/repair-windows-sandbox-acl.ps1 -Path <工作区>；未找到运行器时先运行 scripts/build-windows-sandbox.ps1"
            : "沙箱建立失败：确认已安装 bubblewrap（Linux）或 sandbox-exec（macOS）";
        return new SandboxStatus(enabled, enabled && available, OsSandbox.currentMode().name(), OsSandbox.enforcement(),
            OsSandbox.platformSandboxSummary(), repair);
    }

    private static boolean isLoopback(String address) {
        return address != null
            && (address.startsWith("127.") || "::1".equals(address) || "0:0:0:0:0:0:0:1".equalsIgnoreCase(address));
    }

    /** 仅在仓库源码模式下检测一次前端构建产物是否落后，避免每次健康检查全量扫描源码树。 */
    private static boolean frontendStale() {
        Boolean cached = frontendStale;
        if (cached != null) {
            return cached;
        }
        boolean stale = computeFrontendStale();
        frontendStale = stale;
        return stale;
    }

    /** 本地从源码启动时，提醒用户当前页面可能还没包含最新前端改动。 */
    private static boolean computeFrontendStale() {
        if (!FrontendStartup.runningFromClasses()) {
            return false;
        }
        Path workingDirectory = SourceLayout.workingDirectory();
        Path root = SourceLayout.frontendRoot(workingDirectory);
        Path staticSource = SourceLayout.staticSource(workingDirectory);
        // 没有可比的目录时不猜测资源是否过期。
        if (root == null || staticSource == null) {
            return false;
        }
        Path source = SourceLayout.frontendDirectory(root).resolve("src");
        Path assets = staticSource.resolve("assets");
        try {
            // 两边时间只差一点可能是文件系统的时间精度不同，留出误差范围。
            return newest(source) > newest(assets) + FRONTEND_STALE_TOLERANCE_MS;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static long newest(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile).mapToLong(path -> path.toFile().lastModified()).max().orElse(0L);
        }
    }

    @Getter
    private static class StorageSnapshot {
        private final boolean healthy; // 存储是否可正常响应查询
        private final int activeRuns; // 数据库记录的活跃运行数

        StorageSnapshot(boolean healthy, int activeRuns) {
            this.healthy = healthy;
            this.activeRuns = activeRuns;
        }
    }

    public record NativeEngineStatus(boolean available, String mode, String version) {
    }

    public record HealthResponse(String status, String model, List<String> tools, String permissionMode,
        String workspace, boolean frontendStale, SandboxStatus sandbox, NativeEngineStatus nativeEngine,
        boolean storageHealthy, int activeRuns) {
        public HealthResponse(String status, String model, List<String> tools, String permissionMode, String workspace,
            boolean frontendStale, SandboxStatus sandbox) {
            this(status, model, tools, permissionMode, workspace, frontendStale, sandbox, nativeEngineStatus(), true,
                0);
        }
    }

    /** 沙箱状态摘要：是否启用、链路可用性、隔离强度（full/partial）及失败修复命令。 */
    public record SandboxStatus(boolean enabled, boolean available, String mode, String enforcement, String detail,
        String repairHint) {
    }
}
