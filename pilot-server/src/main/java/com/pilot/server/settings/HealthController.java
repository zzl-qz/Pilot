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
import com.pilot.server.config.AgentProperties;
import com.pilot.server.frontend.FrontendStartup;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.SqliteStore;

import lombok.RequiredArgsConstructor;

/** 运行状态：当前模型、权限档位、可用工具、原生引擎状态、存储健康度与活跃运行数。 */
@RestController
@RequestMapping("/api/health")
@RequiredArgsConstructor
public class HealthController {
    private static volatile Boolean frontendStale;

    private final AgentProperties agentProperties;
    private final ModelSettings modelSettings;
    private final PermissionSettings permissionSettings;
    private final ObjectProvider<ToolRegistry> toolRegistry;
    private ObjectProvider<SqliteStore> sqliteStore;

    @Autowired(required = false)
    void setSqliteStore(ObjectProvider<SqliteStore> sqliteStore) {
        this.sqliteStore = sqliteStore;
    }

    @GetMapping
    public HealthResponse health(HttpServletRequest request) {
        ToolRegistry registry = toolRegistry.getIfAvailable();
        List<String> tools = registry == null ? List.of() : registry.tools().stream().map(Tool::name).toList();
        String workspace = agentProperties.workspace();
        if (request != null && !isLoopback(request.getRemoteAddr())) {
            workspace = "";
        }
        StorageSnapshot storage = probeStorage();
        return new HealthResponse("ok", modelSettings.snapshot().model(), tools, permissionSettings.mode().name(),
            workspace, frontendStale(), sandboxStatus(), nativeEngineStatus(), storage.healthy(), storage.activeRuns());
    }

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

    /**
     * 沙箱状态：是否启用、能不能建立、隔离强度、失败时该跑什么修复命令。
     *
     * <p>Windows 的受限令牌按 DSH 的判定只能算 partial（硬链接、读盘不受限），界面和诊断页必须如实显示，
     * 不能当成 full。
     */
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

    public HealthResponse health() {
        return health(null);
    }

    private static boolean isLoopback(String address) {
        return address != null
            && (address.startsWith("127.") || "::1".equals(address) || "0:0:0:0:0:0:0:1".equalsIgnoreCase(address));
    }

    /**
     * 源码明显新于已构建的 static 资源时提示界面。
     *
     * <p>这只在仓库内运行（能找到 frontend/src）时有意义；打包后的桌面端没有源码，直接返回 false。
     * 结果缓存一次，健康检查不应每次遍历整棵源码树。
     */
    private static boolean frontendStale() {
        Boolean cached = frontendStale;
        if (cached != null) {
            return cached;
        }
        boolean stale = computeFrontendStale();
        frontendStale = stale;
        return stale;
    }

    private static boolean computeFrontendStale() {
        if (!FrontendStartup.runningFromClasses()) {
            return false;
        }
        Path workingDirectory = SourceLayout.workingDirectory();
        Path root = SourceLayout.frontendRoot(workingDirectory);
        Path staticSource = SourceLayout.staticSource(workingDirectory);
        if (root == null || staticSource == null) {
            return false;
        }
        Path source = SourceLayout.frontendDirectory(root).resolve("src");
        Path assets = staticSource.resolve("assets");
        try {
            return newest(source) > newest(assets) + 2_000L;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static long newest(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile).mapToLong(path -> path.toFile().lastModified()).max().orElse(0L);
        }
    }

    private record StorageSnapshot(boolean healthy, int activeRuns) {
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

    /**
     * @param enabled     用户是否开启了沙箱
     * @param available   当前机器上这条沙箱链路是否真的能建立
     * @param enforcement full 或 partial（Windows 受限令牌只能是 partial）
     * @param detail      平台态摘要，例如“未找到 pilot-sandbox.exe”
     * @param repairHint  失败时的修复命令
     */
    public record SandboxStatus(boolean enabled, boolean available, String mode, String enforcement, String detail,
        String repairHint) {
    }
}
