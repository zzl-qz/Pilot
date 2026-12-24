package com.pilot.core.nativebridge;

import com.pilot.kit.wire.Jsons;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 JDK 25 Foreign Function &amp; Memory (FFM) API 的进程内 Rust 动态库桥接
 * <p>
 * 只绑定 3 个 C ABI 符号（pilot_native_version / pilot_native_call / pilot_native_free），
 * 对加载成功与加载失败均按路径缓存（负缓存避免热路径重复加锁与重复映射），
 * 每次调用使用受限 Arena 分配入参并在 finally 中释放 Rust 侧返回的字符串指针。
 */
@Slf4j
public final class PilotNativeLibrary {

    private static final long MAX_C_STRING_BYTES = 64L * 1024L * 1024L; // C 响应串读取硬上限（64 MiB）
    private static final int MAX_REQUEST_BYTES = 48 * 1024 * 1024; // 单次请求 UTF-8 载荷上限（48 MiB）
    private static final Object INIT_LOCK = new Object(); // 动态库加载与缓存初始化锁
    private static final Set<Path> WARNED_LOAD_FAILURES = ConcurrentHashMap.newKeySet(); // 已打印告警的失败库路径

    private static volatile LoadAttempt cachedAttempt; // 最近一次按配置指纹缓存的加载结果

    @Getter
    private static class LoadedHandle {
        private final Path path; // 已加载动态库路径
        private final String version; // 原生库版本号
        private final MethodHandle callHandle; // pilot_native_call 句柄
        private final MethodHandle freeHandle; // pilot_native_free 句柄

        private LoadedHandle(Path path, String version, MethodHandle callHandle, MethodHandle freeHandle) {
            this.path = path;
            this.version = version;
            this.callHandle = callHandle;
            this.freeHandle = freeHandle;
        }
    }

    @Getter
    private static class LoadAttempt {
        private final String configKey; // 触发本次加载的配置指纹
        private final Path path; // 解析出的库路径（未找到时为 null）
        private final LoadedHandle handle; // 成功句柄（失败或缺失时为 null，用作负缓存）

        private LoadAttempt(String configKey, Path path, LoadedHandle handle) {
            this.configKey = configKey;
            this.path = path;
            this.handle = handle;
        }
    }

    private PilotNativeLibrary() {
    }

    /**
     * 当前进程内原生动态库是否可用且已启用
     */
    public static boolean isAvailable() {
        return resolveHandle() != null;
    }

    /**
     * 返回已加载的原生库版本号；不可用时返回空串
     */
    public static String version() {
        LoadedHandle handle = resolveHandle();
        return handle == null ? "" : handle.getVersion();
    }

    /**
     * 重置缓存（仅用于测试切换显式路径或开关）
     */
    public static void resetForTests() {
        synchronized (INIT_LOCK) {
            cachedAttempt = null;
            WARNED_LOAD_FAILURES.clear();
        }
        PilotNativeLocator.resetForTests();
    }

    /**
     * 通过 FFM 进程内调用原生能力并返回解包后的 data 节点；库不可用、关闭或原生返回错误时返回空以供回退
     */
    public static Optional<JsonNode> call(String op, Object request) {
        if (op == null || op.isBlank() || op.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        LoadedHandle handle = resolveHandle();
        if (handle == null) {
            return Optional.empty();
        }

        // 序列化请求并做 NUL 与 UTF-8 字节硬上限保护
        String reqJson;
        try {
            reqJson = request == null ? "{}" : Jsons.toJson(request);
        } catch (RuntimeException e) {
            log.debug("序列化原生调用 {} 请求失败：{}", op, e.getMessage());
            return Optional.empty();
        }
        if (reqJson.indexOf('\0') >= 0 || exceedsUtf8ByteLimit(reqJson, MAX_REQUEST_BYTES)) {
            log.debug("原生调用 {} 请求载荷超限（UTF-8 上限 {} 字节）或包含非法 NUL 字节（len={}）", op, MAX_REQUEST_BYTES,
                    reqJson.length());
            return Optional.empty();
        }

        // 跨 FFM 边界执行调用并解析统一响应信封
        String rawResponse = invokeRaw(handle, op, reqJson);
        if (rawResponse == null || rawResponse.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = Jsons.readTree(rawResponse);
            if (root == null || !root.path("ok").asBoolean(false)) {
                String error = root == null ? "empty response" : root.path("error").asString("");
                log.debug("原生能力 {} 返回非成功态：{}", op, error);
                return Optional.empty();
            }
            return Optional.ofNullable(root.get("data"));
        } catch (RuntimeException e) {
            log.debug("解析原生能力 {} 响应失败：{}", op, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 零分配校验字符串 UTF-8 编码后是否超过字节上限（防多字节中文载荷按 char 长度误放行超过 C ABI 限制）
     */
    static boolean exceedsUtf8ByteLimit(String text, int maxBytes) {
        // 先走两个 O(1) 快速通道：按最坏 3 字节/char 都不超肯定安全，char 数已超上限则必定超限
        int len = text.length();
        if (len <= maxBytes / 3) {
            return false;
        }
        if (len > maxBytes) {
            return true;
        }

        // 中间地带逐字符累加真实 UTF-8 字节数（代理对 4 字节、BMP 汉字 3 字节），一超上限立刻早退
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch < 0x80) {
                bytes += 1;
            } else if (ch < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
            if (bytes > maxBytes) {
                return true;
            }
        }
        return false;
    }

    // 用受限 Arena 分配 C 字符串入参并调用 pilot_native_call，finally 里必须回调 Rust free 防堆内存泄漏
    private static String invokeRaw(LoadedHandle handle, String op, String reqJson) {
        MemorySegment respPtr = MemorySegment.NULL;
        try (Arena arena = Arena.ofConfined()) {
            // 入参随 confined Arena 自动释放；返回的裸指针由 Rust 侧分配，需受限 reinterpret 拷贝成 Java 字符串
            MemorySegment opSeg = arena.allocateFrom(op);
            MemorySegment reqSeg = arena.allocateFrom(reqJson);
            respPtr = (MemorySegment) handle.getCallHandle().invokeExact(opSeg, reqSeg);
            if (respPtr == null || respPtr.equals(MemorySegment.NULL)) {
                return null;
            }
            return respPtr.reinterpret(MAX_C_STRING_BYTES).getString(0);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            log.debug("FFM 调用 {} 异常：{}", op, t.getMessage());
            return null;
        } finally {
            freePointer(handle.getFreeHandle(), respPtr);
        }
    }

    // 调用 Rust 侧 pilot_native_free 释放原生返回的 C 字符串指针（绝不吞 VirtualMachineError）
    private static void freePointer(MethodHandle freeHandle, MemorySegment ptr) {
        if (ptr == null || ptr.equals(MemorySegment.NULL)) {
            return;
        }
        try {
            freeHandle.invokeExact(ptr);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            log.debug("释放原生返回指针时忽略异常：{}", t.getMessage());
        }
    }

    // 按配置指纹双重检查加载动态库；同一路径无论成败都缓存结果，避免热路径反复 stat 和报错
    private static LoadedHandle resolveHandle() {
        if (!PilotNativeLocator.isNativeEnabled()) {
            return null;
        }
        String configKey = PilotNativeLocator.libraryConfigKey();
        LoadAttempt existing = cachedAttempt;
        if (existing != null && configKey.equals(existing.getConfigKey())) {
            return existing.getHandle();
        }

        // 配置变化时进锁定位库路径；如果解析到的还是同一个文件路径，直接沿用旧句柄（或负缓存）避免重复 dlopen
        synchronized (INIT_LOCK) {
            LoadAttempt current = cachedAttempt;
            if (current != null && configKey.equals(current.getConfigKey())) {
                return current.getHandle();
            }
            Optional<Path> located = PilotNativeLocator.findSharedLibrary();
            if (located.isEmpty()) {
                cachedAttempt = new LoadAttempt(configKey, null, null);
                return null;
            }
            Path target = located.get();
            if (current != null && target.equals(current.getPath())) {
                cachedAttempt = new LoadAttempt(configKey, target, current.getHandle());
                return current.getHandle();
            }
            LoadedHandle loaded = tryLoad(target);
            cachedAttempt = new LoadAttempt(configKey, target, loaded);
            return loaded;
        }
    }

    // 真正通过 FFM 加载动态库并绑定 3 个 C ABI 符号，加载失败只对每个路径打一次 warn 方便排障
    private static LoadedHandle tryLoad(Path libraryPath) {
        try {
            // 使用全局 Arena：动态库随 JVM 生命周期常驻，避免卸载后悬垂符号
            SymbolLookup lookup = SymbolLookup.libraryLookup(libraryPath, Arena.global());
            Linker linker = Linker.nativeLinker();

            MethodHandle versionHandle = linker.downcallHandle(lookup.findOrThrow("pilot_native_version"),
                    FunctionDescriptor.of(ValueLayout.ADDRESS));
            MethodHandle callHandle = linker.downcallHandle(lookup.findOrThrow("pilot_native_call"),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle freeHandle = linker.downcallHandle(lookup.findOrThrow("pilot_native_free"),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

            String version = readVersion(versionHandle, freeHandle);
            log.info("已通过 JDK 25 FFM 加载原生加速库 {} (v{})", libraryPath.getFileName(), version);
            return new LoadedHandle(libraryPath, version, callHandle, freeHandle);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            if (WARNED_LOAD_FAILURES.add(libraryPath)) {
                log.warn("无法加载原生加速库 {}（平台 {}，已回退纯 Java 实现；请检查 --enable-native-access=ALL-UNNAMED、架构匹配或系统运行库）：{}",
                        libraryPath, PilotNativeLocator.platformTriple(), t.getMessage());
            } else {
                log.debug("无法加载原生加速库 {}，已记录负缓存并回退纯 Java 实现：{}", libraryPath, t.getMessage());
            }
            return null;
        }
    }

    // 调用 pilot_native_version 读取版本号并及时释放 Rust 侧分配的 C 字符串
    private static String readVersion(MethodHandle versionHandle, MethodHandle freeHandle) {
        MemorySegment ptr = MemorySegment.NULL;
        try {
            // 版本号很短，reinterpret 上限收紧到 128 字节就够了
            ptr = (MemorySegment) versionHandle.invokeExact();
            if (ptr == null || ptr.equals(MemorySegment.NULL)) {
                return "unknown";
            }
            return ptr.reinterpret(128).getString(0);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            return "unknown";
        } finally {
            freePointer(freeHandle, ptr);
        }
    }
}
