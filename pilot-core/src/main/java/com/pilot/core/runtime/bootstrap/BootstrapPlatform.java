package com.pilot.core.runtime.bootstrap;

import com.pilot.core.util.HostOs;

import java.util.Locale;

/**
 * 运行时平台与架构标识（使用实际 JVM 架构，Windows ARM64 的 x64 兼容进程按 x64 检测与验证）
 * <p>
 * 供 JEP 458 源码直启编译，须保持零外部依赖，仅使用 JDK 与 pilot-core 基础工具。
 */
public record BootstrapPlatform(String os, String arch) {

    /**
     * 读取当前 JVM 的操作系统与架构标识
     */
    public static BootstrapPlatform current() {
        return detect(HostOs.name(), System.getProperty("os.arch", ""));
    }

    /**
     * 将操作系统名与处理器架构归一化为标准平台标识
     */
    public static BootstrapPlatform detect(String name, String machine) {
        String os = HostOs.isMac(name) ? "mac"
                : HostOs.isWindows(name) ? "windows"
                : HostOs.isLinux(name) ? "linux" : "unsupported";
        String arch = switch (machine.toLowerCase(Locale.ROOT)) {
            case "x86_64", "amd64", "x64" -> "x64";
            case "aarch64", "arm64" -> "aarch64";
            default -> "unsupported";
        };
        return new BootstrapPlatform(os, arch);
    }

    public boolean windows() {
        return "windows".equals(os);
    }

    /**
     * 当前平台是否有已发布的原生手机连接桥运行库
     */
    public boolean mobileSupported() {
        return ("linux".equals(os) && !"unsupported".equals(arch))
                || ("mac".equals(os) && "aarch64".equals(arch))
                || (windows() && "x64".equals(arch));
    }

    /**
     * 选择可尝试的兼容桥接平台（Windows ARM64 -> x64、Apple Silicon Rosetta -> aarch64）；
     * 最终是否可用仍必须由实际子进程探测确认
     */
    public BootstrapPlatform bridgeCandidate(boolean appleSiliconHost) {
        if (windows() && "aarch64".equals(arch)) {
            return new BootstrapPlatform("windows", "x64");
        }
        if ("mac".equals(os) && "x64".equals(arch) && appleSiliconHost) {
            return new BootstrapPlatform("mac", "aarch64");
        }
        return this;
    }

    public String key() {
        return os + "." + arch;
    }

    public String executable(String name) {
        return windows() ? name + ".exe" : name;
    }
}
