package com.pilot.core.runtime.bootstrap;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * 源码启动器、后台服务和子进程共用的运行时环境变量与系统属性约定
 * <p>
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 内置 API。
 */
public final class RuntimeEnvironment {

    public static final String BOOTSTRAP_DIR = "PILOT_BOOTSTRAP_DIR"; // 启动引导缓存目录环境变量名
    public static final String BOOTSTRAP_NODE = "PILOT_BOOTSTRAP_NODE"; // 启动引导定位到的 Node 可执行文件环境变量名

    private static final String BUNDLED_BIN_PROPERTY = "pilot.runtime.bin"; // 已发布内置运行时 bin 目录列表系统属性
    private static final String MOBILE_BIN_PROPERTY = "pilot.mobile.runtime.bin"; // 已发布手机连接桥 Java bin 目录系统属性

    private RuntimeEnvironment() {
    }

    /**
     * 当前进程是否处于离线模式（PILOT_OFFLINE=true）
     */
    public static boolean offline() {
        return "true".equalsIgnoreCase(System.getenv("PILOT_OFFLINE"));
    }

    public static String bundledBinPath() {
        return System.getProperty(BUNDLED_BIN_PROPERTY, "");
    }

    public static String publishBundledBins(List<String> bins) {
        String path = String.join(File.pathSeparator, bins);
        System.setProperty(BUNDLED_BIN_PROPERTY, path);
        return path;
    }

    public static String mobileBinPath() {
        return System.getProperty(MOBILE_BIN_PROPERTY, "");
    }

    public static void publishMobileBin(Path directory) {
        System.setProperty(MOBILE_BIN_PROPERTY, directory.toString());
    }
}
