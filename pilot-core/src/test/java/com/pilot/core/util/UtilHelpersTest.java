package com.pilot.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UtilHelpersTest {
    @Test
    void listenerListDeduplicatesRemovesAndIsolatesFailures() {
        ListenerList<Runnable> listeners = new ListenerList<>();
        AtomicInteger hits = new AtomicInteger();
        Runnable good = hits::incrementAndGet;
        Runnable bad = () -> {
            throw new IllegalStateException("listener boom");
        };

        listeners.add(null);
        listeners.add(bad);
        listeners.add(good);
        listeners.add(good);
        listeners.broadcast(Runnable::run);
        assertEquals(1, hits.get(), "重复注册应去重且异常监听器不能阻断后续通知");

        listeners.remove(good);
        listeners.broadcast(Runnable::run);
        assertEquals(1, hits.get());
    }

    @Test
    void fileTreesAtomicVariantsWriteSyncPreservePermissionsAndLeaveNoTempFiles(@TempDir Path temp) throws Exception {
        Path nested = temp.resolve("a/b/state.txt");
        FileTrees.writeAtomicSync(nested, "v1".getBytes(StandardCharsets.UTF_8), true);
        assertEquals("v1", Files.readString(nested));

        // 覆盖写入并尝试验证 POSIX 权限保留（Windows 上自动跳过 POSIX 断言）
        boolean posix = false;
        try {
            Files.setPosixFilePermissions(nested,
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            posix = true;
        } catch (UnsupportedOperationException ignored) {
        }
        FileTrees.writeAtomicSync(nested, "v2".getBytes(StandardCharsets.UTF_8), true);
        assertEquals("v2", Files.readString(nested));
        if (posix) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(nested));
        }

        Path strict = temp.resolve("strict.txt");
        FileTrees.writeAtomicStrict(strict, "strict-ok".getBytes(StandardCharsets.UTF_8), Set.of());
        assertEquals("strict-ok", Files.readString(strict));

        Path receipt = temp.resolve("receipt.json");
        FileTrees.writeAtomicSyncNewOrFail(receipt, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), "unsupported");
        assertEquals("{\"ok\":true}", Files.readString(receipt));

        List<String> leftovers = new ArrayList<>();
        try (var stream = Files.walk(temp)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".tmp")).map(Path::toString).forEach(leftovers::add);
        }
        assertTrue(leftovers.isEmpty(), "不应残留临时文件: " + leftovers);
        assertFalse(Files.isDirectory(strict));
    }

    @Test
    void textsGuardsHandleUnicodeWhitespaceDefaultsAndClamping() {
        assertTrue(Texts.isBlank(null));
        assertTrue(Texts.isBlank(" \t\u3000\n "));
        assertFalse(Texts.isBlank(" pilot "));

        assertEquals("", Texts.clean(null));
        assertEquals("pilot", Texts.clean("\u3000 pilot \n"));
        assertEquals("fallback", Texts.cleanOr(" \u3000 ", "fallback"));
        assertEquals("ok", Texts.cleanOr(" ok ", "fallback"));
        assertEquals("ok", Texts.requireNonBlank(" ok ", "必填"));
        assertEquals("缺少名称",
            assertThrows(IllegalArgumentException.class, () -> Texts.requireNonBlank("  ", "缺少名称")).getMessage());

        assertEquals(1, Texts.clamp(-5, 1, 10));
        assertEquals(10, Texts.clamp(99, 1, 10));
        assertEquals(5, Texts.clamp(5, 1, 10));
        assertEquals(100L, Texts.clamp(500L, 10L, 100L));
        assertThrows(IllegalArgumentException.class, () -> Texts.clamp(1, 5, 2));
    }
}
