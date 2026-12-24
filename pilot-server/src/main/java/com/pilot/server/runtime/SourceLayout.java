package com.pilot.server.runtime;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.function.Function;
import java.util.function.Predicate;

import com.pilot.core.runtime.bootstrap.MobileBridgeLayout;
import com.pilot.kit.util.Checks;

/**
 * 源码启动所用的仓库目录布局探测工具；各入口按所需模块向上回溯定位，打包安装态回退各自目录。
 */
public final class SourceLayout {

    private static final int SOURCE_SEARCH_LEVELS = 6; // 源码仓库根向上探测最大层数
    private static final int STATIC_SEARCH_LEVELS = 5; // 前端静态资源目录向上探测最大层数
    private static final int MOBILE_ROOT_LEVELS = 5; // 移动端桥接根目录向上探测最大层数
    private static final int MOBILE_LIBRARY_LEVELS = 4; // 移动端桥接依赖库目录向上探测最大层数
    private static final Path FRONTEND = Path.of("pilot-web", "frontend"); // 前端工程相对路径
    private static final Path STATIC_FILES = Path.of("pilot-web", "src", "main", "resources", "static"); // 内嵌静态产物相对路径

    private SourceLayout() {
    }

    /** 获取当前进程规范化后的工作目录 */
    public static Path workingDirectory() {
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    /** 向上查找包含 pilot-server 模块的源码仓库根目录 */
    public static Path serverRoot(Path start) {
        return find(start, SOURCE_SEARCH_LEVELS, SourceLayout::hasServer);
    }

    /** 向上查找同时包含服务端与 Tauri 桌面模块的仓库根目录 */
    public static Path desktopRoot(Path start) {
        return find(start, SOURCE_SEARCH_LEVELS,
            path -> hasServer(path) && Files.isDirectory(path.resolve("pilot-desktop-tauri")));
    }

    /** 向上查找包含前端源码工程的仓库根目录 */
    public static Path frontendRoot(Path start) {
        return find(start, SOURCE_SEARCH_LEVELS, path -> Files.isRegularFile(path.resolve("pom.xml"))
            && Files.isRegularFile(frontendDirectory(path).resolve("package.json")));
    }

    /** 返回仓库根目录下的前端工程目录 */
    public static Path frontendDirectory(Path root) {
        return Checks.isNotNull(root, "root 不能为空").resolve(FRONTEND);
    }

    /** 向上查找源码树中的静态资源输出目录 */
    public static Path staticSource(Path start) {
        Path root = find(start, STATIC_SEARCH_LEVELS, path -> Files.isDirectory(path.resolve(STATIC_FILES)));
        return root == null ? null : root.resolve(STATIC_FILES);
    }

    /** 向上查找移动端桥接根目录，未命中时回退规范化后的起始目录 */
    public static Path mobileRoot(Path start) {
        Path base = Checks.isNotNull(start, "start 不能为空").toAbsolutePath().normalize();
        Path root = find(base, MOBILE_ROOT_LEVELS, MobileBridgeLayout::hasBridge);
        return root == null ? base : root;
    }

    /** 向上查找已构建或随包分发的移动端桥接库目录 */
    public static Path mobileLibraries(Path start) {
        return findPath(start, MOBILE_LIBRARY_LEVELS, path -> {
            Path libraries = MobileBridgeLayout.libraries(path);
            return Files.isDirectory(libraries) ? libraries : null;
        });
    }

    /** 返回指定根目录下的默认本地数据目录（.pilot） */
    public static Path localData(Path root) {
        return Checks.isNotNull(root, "root 不能为空").resolve(".pilot");
    }

    /** 返回指定根目录下的内置运行时目录（.pilot/runtime） */
    public static Path bundledRuntime(Path root) {
        return localData(root).resolve("runtime");
    }

    /** 判断指定类是否从源码编译输出目录（classes）加载，而非打包后的 fat jar */
    public static boolean runningFromClasses(Class<?> anchor) {
        return anchor != null && runningFromClasses(anchor.getProtectionDomain().getCodeSource());
    }

    /** 判断指定 CodeSource 是否指向开发态编译目录 */
    public static boolean runningFromClasses(CodeSource source) {
        return source != null && source.getLocation() != null
            && isDevelopmentLocation(String.valueOf(source.getLocation()));
    }

    /** Spring Boot 4 的 jar:nested: 地址也能被解析成目录，只有 file: 目录才视为开发态 */
    public static boolean isDevelopmentLocation(String location) {
        if (location == null || !location.regionMatches(true, 0, "file:", 0, 5)) {
            return false;
        }
        try {
            return Files.isDirectory(Path.of(URI.create(location)));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean hasServer(Path root) {
        return Files.isRegularFile(root.resolve("pom.xml"))
            && Files.isRegularFile(root.resolve("pilot-server/pom.xml"));
    }

    private static Path find(Path start, int levels, Predicate<Path> matches) {
        return findPath(start, levels, path -> matches.test(path) ? path : null);
    }

    /** 从启动目录逐层往上找，先用最近的匹配，超过指定层数就停。 */
    private static Path findPath(Path start, int levels, Function<Path, Path> locate) {
        Path current = Checks.isNotNull(start, "start 不能为空").toAbsolutePath().normalize();
        for (int i = 0; i < levels && current != null; i++, current = current.getParent()) {
            Path found = locate.apply(current);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
