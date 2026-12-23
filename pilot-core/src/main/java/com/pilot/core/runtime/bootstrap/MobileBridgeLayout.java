package com.pilot.core.runtime.bootstrap;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 源码准备与服务端启动共用的手机连接桥目录布局约定
 * <p>
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 内置 API。
 */
public final class MobileBridgeLayout {

    public static final String MAIN_CLASS = "com.pilot.mobile.bridge.MainKt"; // 手机连接桥入口主类

    private static final Path PACKAGED_LIBRARIES = Path.of("mobile-bridge", "lib"); // 安装包随附库目录
    private static final Path SOURCE_BRIDGE = Path.of("pilot-mobile", "bridge"); // 源码仓库桥接模块目录
    private static final Path BUILT_LIBRARIES = SOURCE_BRIDGE.resolve(Path.of("build", "install", "bridge", "lib")); // 本地构建产物库目录

    private MobileBridgeLayout() {
    }

    /**
     * 检查给定根目录下是否存在手机连接桥源码或已打包库目录
     */
    public static boolean hasBridge(Path root) {
        return Files.isDirectory(root.resolve(SOURCE_BRIDGE).resolve("src"))
                || Files.isDirectory(root.resolve(PACKAGED_LIBRARIES));
    }

    /**
     * 解析手机连接桥依赖库目录；同一根目录中优先使用安装包随附的库
     */
    public static Path libraries(Path root) {
        Path packaged = root.resolve(PACKAGED_LIBRARIES);
        return Files.isDirectory(packaged) ? packaged : root.resolve(BUILT_LIBRARIES);
    }

    /**
     * 拼装通配符 classpath，交由 Java launcher 展开（Windows 的 Path 接口不能表示星号）
     */
    public static String classpath(Path libraries) {
        return libraries + File.separator + "*";
    }
}
