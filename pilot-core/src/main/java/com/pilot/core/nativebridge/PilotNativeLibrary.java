package com.pilot.core.nativebridge;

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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 基于 JDK 25 Foreign Function &amp; Memory (FFM) API 的进程内 Rust 动态库桥接。
 *
 * <p>只绑定 3 个 C ABI 符号（{@code pilot_native_version} / {@code pilot_native_call} /
 * {@code pilot_native_free}），对加载成功与加载失败均按路径缓存（负缓存避免热路径重复加锁与重复映射），
 * 每次调用使用受限 {@link Arena} 分配入参并在 {@code finally} 中释放 Rust 侧返回的字符串指针。
 */
public final class PilotNativeLibrary {
    private static final Logger LOG = LoggerFactory.getLogger(PilotNativeLibrary.class);
    private static final long MAX_C_STRING_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_REQUEST_BYTES = 48 * 1024 * 1024;
    private static final Object INIT_LOCK = new Object();
    private static final Set<Path> WARNED_LOAD_FAILURES = ConcurrentHashMap.newKeySet();

    private static volatile LoadAttempt cachedAttempt;

    private record LoadedHandle(Path path, String version, MethodHandle callHandle, MethodHandle freeHandle) {
    }

    private record LoadAttempt(String configKey, Path path, LoadedHandle handle) {
    }

    private PilotNativeLibrary() {
    }

    /** 当前进程内原生动态库是否可用且已启用。 */
    public static boolean isAvailable() {
        return resolveHandle() != null;
    }

    /** 返回已加载的原生库版本号；不可用时返回空串。 */
    public static String version() {
        LoadedHandle handle = resolveHandle();
        return handle == null ? "" : handle.version();
    }

    /** 重置缓存（仅用于测试切换显式路径或开关）。 */
    public static void resetForTests() {
        synchronized (INIT_LOCK) {
            cachedAttempt = null;
            WARNED_LOAD_FAILURES.clear();
        }
        PilotNativeLocator.resetForTests();
    }

    /**
     * 通过 FFM 进程内调用原生能力并返回解包后的 {@code data} 节点。
     * 库不可用、关闭或原生返回错误时返回 {@link Optional#empty()}，由调用方优雅回退。
     */
    public static Optional<JsonNode> call(String op, Object request) {
        if (op == null || op.isBlank() || op.indexOf('\0') >= 0) {
            return Optional.empty();
        }
        LoadedHandle handle = resolveHandle();
        if (handle == null) {
            return Optional.empty();
        }
        String reqJson;
        try {
            reqJson = request == null ? "{}" : Jsons.toJson(request);
        } catch (RuntimeException e) {
            LOG.debug("序列化原生调用 {} 请求失败：{}", op, e.getMessage());
            return Optional.empty();
        }
        if (reqJson.indexOf('\0') >= 0 || exceedsUtf8ByteLimit(reqJson, MAX_REQUEST_BYTES)) {
            LOG.debug("原生调用 {} 请求载荷超限（UTF-8 上限 {} 字节）或包含非法 NUL 字节（len={}）", op, MAX_REQUEST_BYTES, reqJson.length());
            return Optional.empty();
        }
        String rawResponse = invokeRaw(handle, op, reqJson);
        if (rawResponse == null || rawResponse.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = Jsons.readTree(rawResponse);
            if (root == null || !root.path("ok").asBoolean(false)) {
                String error = root == null ? "empty response" : root.path("error").asString("");
                LOG.debug("原生能力 {} 返回非成功态：{}", op, error);
                return Optional.empty();
            }
            return Optional.ofNullable(root.get("data"));
        } catch (RuntimeException e) {
            LOG.debug("解析原生能力 {} 响应失败：{}", op, e.getMessage());
            return Optional.empty();
        }
    }

    /** 零分配校验字符串 UTF-8 编码后是否超过字节上限（防多字节中文载荷按 char 长度误放行超过 C ABI 限制）。 */
    static boolean exceedsUtf8ByteLimit(String text, int maxBytes) {
        int len = text.length();
        if (len <= maxBytes / 3) {
            return false;
        }
        if (len > maxBytes) {
            return true;
        }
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

    private static String invokeRaw(LoadedHandle handle, String op, String reqJson) {
        MemorySegment respPtr = MemorySegment.NULL;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment opSeg = arena.allocateFrom(op);
            MemorySegment reqSeg = arena.allocateFrom(reqJson);
            respPtr = (MemorySegment)handle.callHandle().invokeExact(opSeg, reqSeg);
            if (respPtr == null || respPtr.equals(MemorySegment.NULL)) {
                return null;
            }
            return respPtr.reinterpret(MAX_C_STRING_BYTES).getString(0);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            LOG.debug("FFM 调用 {} 异常：{}", op, t.getMessage());
            return null;
        } finally {
            freePointer(handle.freeHandle(), respPtr);
        }
    }

    private static void freePointer(MethodHandle freeHandle, MemorySegment ptr) {
        if (ptr == null || ptr.equals(MemorySegment.NULL)) {
            return;
        }
        try {
            freeHandle.invokeExact(ptr);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            LOG.debug("释放原生返回指针时忽略异常：{}", t.getMessage());
        }
    }

    private static LoadedHandle resolveHandle() {
        if (!PilotNativeLocator.isNativeEnabled()) {
            return null;
        }
        String configKey = PilotNativeLocator.libraryConfigKey();
        LoadAttempt existing = cachedAttempt;
        if (existing != null && configKey.equals(existing.configKey())) {
            return existing.handle();
        }
        synchronized (INIT_LOCK) {
            LoadAttempt current = cachedAttempt;
            if (current != null && configKey.equals(current.configKey())) {
                return current.handle();
            }
            Optional<Path> located = PilotNativeLocator.findSharedLibrary();
            if (located.isEmpty()) {
                cachedAttempt = new LoadAttempt(configKey, null, null);
                return null;
            }
            Path target = located.get();
            if (current != null && target.equals(current.path())) {
                cachedAttempt = new LoadAttempt(configKey, target, current.handle());
                return current.handle();
            }
            LoadedHandle loaded = tryLoad(target);
            cachedAttempt = new LoadAttempt(configKey, target, loaded);
            return loaded;
        }
    }

    private static LoadedHandle tryLoad(Path libraryPath) {
        try {
            // 使用全局 Arena：动态库随 JVM 生命周期常驻，避免卸载后悬垂符号。
            SymbolLookup lookup = SymbolLookup.libraryLookup(libraryPath, Arena.global());
            Linker linker = Linker.nativeLinker();

            MethodHandle versionHandle = linker.downcallHandle(lookup.findOrThrow("pilot_native_version"),
                FunctionDescriptor.of(ValueLayout.ADDRESS));
            MethodHandle callHandle = linker.downcallHandle(lookup.findOrThrow("pilot_native_call"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle freeHandle = linker.downcallHandle(lookup.findOrThrow("pilot_native_free"),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

            String version = readVersion(versionHandle, freeHandle);
            LOG.info("已通过 JDK 25 FFM 加载原生加速库 {} (v{})", libraryPath.getFileName(), version);
            return new LoadedHandle(libraryPath, version, callHandle, freeHandle);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            if (WARNED_LOAD_FAILURES.add(libraryPath)) {
                LOG.warn("无法加载原生加速库 {}（平台 {}，已回退纯 Java 实现；请检查 --enable-native-access=ALL-UNNAMED、架构匹配或系统运行库）：{}",
                    libraryPath, PilotNativeLocator.platformTriple(), t.getMessage());
            } else {
                LOG.debug("无法加载原生加速库 {}，已记录负缓存并回退纯 Java 实现：{}", libraryPath, t.getMessage());
            }
            return null;
        }
    }

    private static String readVersion(MethodHandle versionHandle, MethodHandle freeHandle) {
        MemorySegment ptr = MemorySegment.NULL;
        try {
            ptr = (MemorySegment)versionHandle.invokeExact();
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
