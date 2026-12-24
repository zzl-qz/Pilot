package com.pilot.server.mobile.connection;

import java.util.Locale;

import com.pilot.core.util.HostOs;

/**
 * 连接桥启动诊断器：只归类已知故障类型，绝不留存可能包含本机路径、令牌或配对凭证的子进程输出。
 */
class BridgeStartupDiagnostics {

    private static final int MAX_LINE_LENGTH = 4096; // 单行日志参与匹配的最大字符长度

    private enum Failure {
        UNKNOWN, NATIVE_LIBRARY, JAVA_VERSION, MISSING_COMPONENT, PERMISSION
    }

    private final boolean windows; // 当前宿主机是否为 Windows 系统
    private Failure failure = Failure.UNKNOWN; // 已识别的最高优先级启动故障类型

    BridgeStartupDiagnostics(String os) {
        this.windows = HostOs.isWindows(os);
    }

    /** 消费一行连接桥标准错误输出并按优先级更新故障分类 */
    synchronized void accept(String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        // 只看行首这一段找启动失败的原因，不保留子进程的整段输出。
        String text = line.substring(0, Math.min(line.length(), MAX_LINE_LENGTH)).toLowerCase(Locale.ROOT);
        if (text.contains("unsupportedclassversionerror")) {
            failure = Failure.JAVA_VERSION;
            return;
        }
        // 找不到类可能只是连带报错，已经知道具体原因时别把它覆盖掉。
        if (text.contains("could not find or load main class") || text.contains("noclassdeffounderror")
            || text.contains("classnotfoundexception")) {
            if (failure == Failure.UNKNOWN) {
                failure = Failure.MISSING_COMPONENT;
            }
            return;
        }
        if (text.contains("unsatisfiedlinkerror") || text.contains("unable to load library")
            || text.contains("jna is already loaded")) {
            if (failure != Failure.JAVA_VERSION && failure != Failure.PERMISSION) {
                failure = Failure.NATIVE_LIBRARY;
            }
            return;
        }
        // 权限错误比加载失败更具体，但仍优先提示不兼容的 Java 版本。
        if (text.contains("accessdeniedexception") || text.contains("permission denied")
            || text.contains("read-only file system")) {
            if (failure != Failure.JAVA_VERSION) {
                failure = Failure.PERMISSION;
            }
        }
    }

    /** 返回面向用户的受控中文排障说明 */
    synchronized String message() {
        return switch (failure) {
            case JAVA_VERSION -> "手机连接组件与 Java 版本不兼容，请使用 Java 25 或更新完整安装包";
            case MISSING_COMPONENT -> "手机连接组件缺少依赖，源码运行请先执行 node scripts/mobile.mjs build-bridge；安装版请更新完整安装包";
            case NATIVE_LIBRARY -> windows ? "Windows x64 原生连接库加载失败，请检查 Microsoft Visual C++ x64 运行库、临时目录权限或安全软件拦截"
                : "原生连接库加载失败，请检查当前系统架构、临时目录权限及完整安装包";
            case PERMISSION -> "手机连接组件无法读写运行目录或加载临时文件，请检查目录权限与安全软件拦截";
            case UNKNOWN -> "手机连接组件未能启动，请检查安装包或稍后重试";
        };
    }
}
