// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LspPoolTest {
    @Test
    void rejectsNonPositiveCapacityWithClearError() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> new LspPool(0));
        assertEquals("Invalid maxCached \"0\": expected integer >= 1", error.getMessage());
    }

    @Test
    void reusesCachedManagerAndEvictsEldestBeyondCapacity(@TempDir Path tempDir) {
        try (LspPool pool = new LspPool(2)) {
            Path firstRoot = tempDir.resolve("workspace-a");
            Path secondRoot = tempDir.resolve("workspace-b");
            Path thirdRoot = tempDir.resolve("workspace-c");

            LspManager firstManager = pool.acquireCachedManager(firstRoot);
            assertSame(firstManager, pool.acquireCachedManager(firstRoot));
            pool.acquireCachedManager(secondRoot);
            pool.acquireCachedManager(thirdRoot);
            assertEquals(2, pool.countCachedManagers());
            assertNull(pool.findCachedManager(firstRoot));
            assertNotNull(pool.findCachedManager(secondRoot));
            assertNotNull(pool.findCachedManager(thirdRoot));
        }
    }

    @Test
    void releasesTransientManagersAndRejectsAcquireAfterClose(@TempDir Path tempDir) {
        LspPool pool = new LspPool(2);
        LspManager transientOne = pool.createTransientManager(tempDir.resolve("wt-1"));
        assertEquals(1, pool.countTransientManagers());
        pool.releaseTransientManager(transientOne);
        assertEquals(0, pool.countTransientManagers());

        pool.close();
        assertThrows(IllegalStateException.class, () -> pool.acquireCachedManager(tempDir.resolve("after-close")));
        assertThrows(IllegalStateException.class, () -> pool.createTransientManager(tempDir.resolve("after-close")));
    }
}
