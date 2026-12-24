package com.pilot.server.browser;

import java.nio.file.Path;
import java.nio.file.Paths;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.util.HostOs;
import com.pilot.kit.PilotBrand;
import com.pilot.kit.util.Checks;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.PilotDataDir;

/**
 * 浏览器进程、桌面端点和安装日志共用的运行目录解析器：
 * 浏览器二进制和安装日志按 pilot.browser.home / 显式数据目录 / 仓库 .pilot/browser 优先级落盘；
 * 桌面控制端点文件 desktop-browser.json 默认落到用户私有运行目录，避免暴露在工作区内。
 */
@Component
public class BrowserHome {

    private final Path directory; // 浏览器运行时根目录
    private final Path desktopEndpoint; // 桌面浏览器控制端点文件路径
    private final boolean explicitlyConfigured; // 是否显式配置了浏览器目录

    @Autowired
    public BrowserHome(PilotDataDir dataDir, @Value("${pilot.browser.home:}") String configured) {
        this(dataDir, configured, System.getenv("PILOT_DESKTOP_ENDPOINT"), System.getenv("PILOT_BROWSER_HOME"),
            System.getProperty("os.name", ""), System.getenv("LOCALAPPDATA"), System.getProperty("user.home", "."));
        OsSandbox.registerSensitivePath(desktopEndpoint);
    }

    /** 确定浏览器数据目录，以及桌面端和服务端用来相互找到对方的文件位置。 */
    BrowserHome(PilotDataDir dataDir, String configured, String envEndpoint, String envBrowserHome, String osName,
        String localAppData, String userHome) {
        Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        boolean configuredHome = configured != null && !configured.isBlank();
        boolean envHome = envBrowserHome != null && !envBrowserHome.isBlank();
        this.explicitlyConfigured = configuredHome || envHome;
        // 配置项和环境变量都指定了目录时，用配置项。
        String effectiveConfigured = configuredHome ? configured : envHome ? envBrowserHome : "";
        this.directory = resolve(SourceLayout.workingDirectory(), dataDir.file("browser"), effectiveConfigured,
            dataDir.explicitlyConfigured());

        // 单独指定的连接文件优先，否则跟随自定义目录，默认放在用户自己的运行目录。
        if (envEndpoint != null && !envEndpoint.isBlank()) {
            this.desktopEndpoint = Paths.get(envEndpoint).toAbsolutePath().normalize();
        } else if (configuredHome || envHome || dataDir.explicitlyConfigured()) {
            this.desktopEndpoint = directory.resolve("desktop-browser.json");
        } else {
            this.desktopEndpoint = privateRunDir(osName, localAppData, userHome).resolve("desktop-browser.json");
        }
    }

    /** Windows 优先使用当前用户的本地应用目录，取不到再回到用户主目录。 */
    static Path privateRunDir(String osName, String localAppData, String userHome) {
        boolean windows = HostOs.isWindows(osName);
        Path base = windows && localAppData != null && !localAppData.isBlank()
            ? Path.of(localAppData, PilotBrand.DATA_DIR_NAME)
            : Path.of(userHome == null || userHome.isBlank() ? "." : userHome, ".pilot");
        return base.toAbsolutePath().normalize().resolve("run");
    }

    /** 明确给出的目录优先，只有走默认路径时才需要找源码根目录。 */
    static Path resolve(Path workingDir, Path fallback, String configured, boolean dataDirConfigured) {
        Path start = workingDir.toAbsolutePath().normalize();
        if (configured != null && !configured.isBlank()) {
            return start.resolve(configured).normalize();
        }
        if (dataDirConfigured) {
            return fallback;
        }
        Path root = SourceLayout.serverRoot(start);
        return root == null ? fallback : SourceLayout.localData(root).resolve("browser");
    }

    public Path directory() {
        return directory;
    }

    public Path desktopEndpoint() {
        return desktopEndpoint;
    }

    public boolean explicitlyConfigured() {
        return explicitlyConfigured;
    }
}
