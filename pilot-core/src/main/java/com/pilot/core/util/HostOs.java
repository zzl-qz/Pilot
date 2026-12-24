package com.pilot.core.util;

import java.util.Locale;

/**
 * 操作系统家族统一判断工具（供全仓与启动引导共用，须保持仅依赖 JDK）
 * <p>
 * 带参数重载为纯函数，便于测试直接传入各平台 os.name。
 */
public final class HostOs {

    private HostOs() {
    }

    public static boolean isWindows() {
        return isWindows(name());
    }

    public static boolean isMac() {
        return isMac(name());
    }

    public static boolean isLinux() {
        return isLinux(name());
    }

    /**
     * Windows 的 os.name 均以 Windows 开头；不使用 contains("win")，避免把 Darwin 误判为 Windows
     */
    public static boolean isWindows(String osName) {
        return lower(osName).startsWith("windows");
    }

    /**
     * 同时识别 macOS（Mac OS X）与 Darwin 命名
     */
    public static boolean isMac(String osName) {
        String name = lower(osName);
        return name.contains("mac") || name.contains("darwin");
    }

    /**
     * 判断 os.name 是否属于 Linux 家族
     */
    public static boolean isLinux(String osName) {
        return lower(osName).contains("linux");
    }

    /**
     * 返回当前 os.name 原文（读不到时为空串，每次现读不缓存）
     */
    public static String name() {
        return System.getProperty("os.name", "");
    }

    private static String lower(String osName) {
        return osName == null ? "" : osName.toLowerCase(Locale.ROOT);
    }
}
