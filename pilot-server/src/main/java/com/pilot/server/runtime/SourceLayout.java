package com.pilot.server.runtime;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.function.Function;
import java.util.function.Predicate;

import com.pilot.core.runtime.bootstrap.MobileBridgeLayout;

/** 源码启动所用的仓库布局。各入口按实际所需模块查找，安装包继续使用自己的回退目录。 */
public final class SourceLayout {
    private static final int SOURCE_SEARCH_LEVELS = 6;
    private static final int STATIC_SEARCH_LEVELS = 5;
    private static final int MOBILE_ROOT_LEVELS = 5;
    private static final int MOBILE_LIBRARY_LEVELS = 4;
    private static final Path FRONTEND = Path.of("pilot-web", "frontend");
    private static final Path STATIC_FILES = Path.of("pilot-web", "src", "main", "resources", "static");

    private SourceLayout() {
    }

    public static Path workingDirectory() {
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    public static Path serverRoot(Path start) {
        return find(start, SOURCE_SEARCH_LEVELS, SourceLayout::hasServer);
    }

    public static Path desktopRoot(Path start) {
        return find(start, SOURCE_SEARCH_LEVELS,
            path -> hasServer(path) && Files.isDirectory(path.resolve("pilot-desktop-tauri")));
    }

    public static Path frontendRoot(Path start) {
        return find(start, SOURCE_SEARCH_LEVELS, path -> Files.isRegularFile(path.resolve("pom.xml"))
            && Files.isRegularFile(frontendDirectory(path).resolve("package.json")));
    }

    public static Path frontendDirectory(Path root) {
        return root.resolve(FRONTEND);
    }

    public static Path staticSource(Path start) {
        Path root = find(start, STATIC_SEARCH_LEVELS, path -> Files.isDirectory(path.resolve(STATIC_FILES)));
        return root == null ? null : root.resolve(STATIC_FILES);
    }

    public static Path mobileRoot(Path start) {
        Path root = find(start, MOBILE_ROOT_LEVELS, MobileBridgeLayout::hasBridge);
        return root == null ? start.toAbsolutePath().normalize() : root;
    }

    public static Path mobileLibraries(Path start) {
        return findPath(start, MOBILE_LIBRARY_LEVELS, path -> {
            Path libraries = MobileBridgeLayout.libraries(path);
            return Files.isDirectory(libraries) ? libraries : null;
        });
    }

    public static Path localData(Path root) {
        return root.resolve(".pilot");
    }

    public static Path bundledRuntime(Path root) {
        return localData(root).resolve("runtime");
    }

    /** 判断指定类是否从源码编译输出目录（classes）加载，而非打包后的 fat jar。 */
    public static boolean runningFromClasses(Class<?> anchor) {
        return anchor != null && runningFromClasses(anchor.getProtectionDomain().getCodeSource());
    }

    public static boolean runningFromClasses(CodeSource source) {
        return source != null && source.getLocation() != null
            && isDevelopmentLocation(String.valueOf(source.getLocation()));
    }

    /** Spring Boot 4 的 jar:nested: 地址也能被解析成目录，只有 file: 目录才是开发态。 */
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

    private static Path findPath(Path start, int levels, Function<Path, Path> locate) {
        Path current = start.toAbsolutePath().normalize();
        for (int i = 0; i < levels && current != null; i++, current = current.getParent()) {
            Path found = locate.apply(current);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
