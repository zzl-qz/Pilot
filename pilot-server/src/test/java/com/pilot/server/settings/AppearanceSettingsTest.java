package com.pilot.server.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.settings.AppearanceSettings.BackgroundPayloadTooLargeException;
import com.pilot.server.settings.AppearanceSettings.BackgroundSnapshot;
import com.pilot.server.settings.AppearanceSettings.BackgroundUpdate;
import com.pilot.server.settings.AppearanceSettings.StoredBackgroundFile;
import com.pilot.server.settings.AppearanceSettings.UploadPayload;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.JdbcSettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

/** {@link AppearanceSettings} 单元测试：持久化恢复、图片校验、边界拒收与降级。 */
class AppearanceSettingsTest {
    @TempDir
    Path tempDir;

    @Test
    void returnsDefaultSnapshotAndPersistsPresetsAcrossSqliteReopen() {
        Path dbFile = tempDir.resolve(".pilot").resolve("pilot.db");
        PilotDataDir dataDir = new PilotDataDir(tempDir.resolve(".pilot").toString());
        AppearanceSettings settings = createSqliteSettings(dbFile, dataDir);

        BackgroundSnapshot initial = settings.readSnapshot();
        assertEquals("none", initial.mode());
        assertEquals("thread", initial.scope());
        assertEquals(60, initial.opacity());
        assertEquals(0, initial.blur());
        assertFalse(initial.hasCustomImage());

        settings.updateSettings(new BackgroundUpdate("preset", "dusk-horizon", "workbench", 55, 12, null));
        BackgroundSnapshot restored = createSqliteSettings(dbFile, dataDir).readSnapshot();
        assertEquals("preset", restored.mode());
        assertEquals("dusk-horizon", restored.presetId());
        assertEquals("workbench", restored.scope());
        assertEquals(55, restored.opacity());
        assertEquals(12, restored.blur());
        assertEquals("violet", restored.recommendedAccent());
    }

    @Test
    void persistsAnimeGirlPresetsAndRecommendedAccents() {
        AppearanceSettings settings =
            new AppearanceSettings(new InMemorySettingsStore(), new PilotDataDir(tempDir.resolve(".pilot").toString()));

        BackgroundSnapshot sakura =
            settings.updateSettings(new BackgroundUpdate("preset", "sakura-breeze", null, null, null, null));
        assertEquals("preset", sakura.mode());
        assertEquals("sakura-breeze", sakura.presetId());
        assertEquals("rose", sakura.recommendedAccent());

        BackgroundSnapshot veranda =
            settings.updateSettings(new BackgroundUpdate("preset", "starlight-veranda", null, null, null, null));
        assertEquals("violet", veranda.recommendedAccent());
    }

    @Test
    void savesCustomPngAndReplacesOldFileAcrossReopen() throws IOException {
        Path pilotDir = tempDir.resolve(".pilot");
        PilotDataDir dataDir = new PilotDataDir(pilotDir.toString());
        Path dbFile = pilotDir.resolve("pilot.db");
        AppearanceSettings settings = createSqliteSettings(dbFile, dataDir);

        BackgroundSnapshot first = settings
            .saveCustomBackground(new UploadPayload(createImageBytes("png", 16, 16), "../folder/sky.png", "sky"));
        assertCustomSnapshot(first, "sky.png", "image/png", "sky");
        Path firstDiskFile = settings.resolveCustomBackgroundFile().orElseThrow().path();
        assertTrue(Files.isRegularFile(firstDiskFile));

        BackgroundSnapshot second =
            settings.saveCustomBackground(new UploadPayload(createImageBytes("jpg", 20, 20), "sunset.jpg", "amber"));
        assertCustomSnapshot(second, "sunset.jpg", "image/jpeg", "amber");
        assertFalse(Files.exists(firstDiskFile));
        assertEquals(1, Files.list(pilotDir.resolve("appearance")).count());

        BackgroundSnapshot persisted = createSqliteSettings(dbFile, dataDir).readSnapshot();
        assertCustomSnapshot(persisted, "sunset.jpg", "image/jpeg", "amber");
    }

    @Test
    void rejectsSvgInvalidBytesOversizedPayloadAndExcessiveDimensions() throws IOException {
        AppearanceSettings settings =
            new AppearanceSettings(new InMemorySettingsStore(), new PilotDataDir(tempDir.resolve(".pilot").toString()));

        byte[] svgBytes = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
            .getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
            () -> settings.saveCustomBackground(new UploadPayload(svgBytes, "bad.svg", null)));

        byte[] invalidBytes = "not-an-image".getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
            () -> settings.saveCustomBackground(new UploadPayload(invalidBytes, "bad.png", null)));

        byte[] tooLarge = new byte[(int)AppearanceSettings.MAX_BACKGROUND_BYTES + 1];
        assertThrows(BackgroundPayloadTooLargeException.class,
            () -> settings.saveCustomBackground(new UploadPayload(tooLarge, "huge.png", null)));

        byte[] oversizedDimensionPng = createImageBytes("png", 8193, 1);
        assertThrows(IllegalArgumentException.class,
            () -> settings.saveCustomBackground(new UploadPayload(oversizedDimensionPng, "wide.png", null)));
    }

    @Test
    void degradesGracefullyWhenDiskFileDeletedAndRejectsPathTraversalKeys() throws IOException {
        InMemorySettingsStore store = new InMemorySettingsStore();
        AppearanceSettings settings =
            new AppearanceSettings(store, new PilotDataDir(tempDir.resolve(".pilot").toString()));

        settings.saveCustomBackground(new UploadPayload(createImageBytes("png", 12, 12), "bg.png", "green"));
        Path storedPath = settings.resolveCustomBackgroundFile().orElseThrow().path();
        Files.deleteIfExists(storedPath);

        BackgroundSnapshot degraded = settings.readSnapshot();
        assertFalse(degraded.hasCustomImage());
        assertEquals("none", degraded.mode());

        store.save("appearance.background.custom.file", "../../etc/passwd");
        store.save("appearance.background.custom.mime", "image/png");
        Optional<StoredBackgroundFile> blocked = settings.resolveCustomBackgroundFile();
        assertTrue(blocked.isEmpty());
    }

    @Test
    void validatesUpdateRangesAndFullClarityBoundaries() {
        AppearanceSettings settings =
            new AppearanceSettings(new InMemorySettingsStore(), new PilotDataDir(tempDir.resolve(".pilot").toString()));

        assertThrows(IllegalArgumentException.class,
            () -> settings.updateSettings(new BackgroundUpdate("custom", null, null, null, null, null)));
        assertThrows(IllegalArgumentException.class,
            () -> settings.updateSettings(new BackgroundUpdate("preset", "missing", null, null, null, null)));
        assertThrows(IllegalArgumentException.class,
            () -> settings.updateSettings(new BackgroundUpdate(null, null, null, 9, null, null)));
        assertThrows(IllegalArgumentException.class,
            () -> settings.updateSettings(new BackgroundUpdate(null, null, null, 101, null, null)));
        assertThrows(IllegalArgumentException.class,
            () -> settings.updateSettings(new BackgroundUpdate(null, null, null, null, 25, null)));
        BackgroundSnapshot fullSharp = settings.updateSettings(new BackgroundUpdate(null, null, null, 100, 0, null));
        assertEquals(100, fullSharp.opacity());
        assertEquals(0, fullSharp.blur());
    }

    @Test
    void clearsCustomBackgroundAndDeletesDiskFile() throws IOException {
        AppearanceSettings settings =
            new AppearanceSettings(new InMemorySettingsStore(), new PilotDataDir(tempDir.resolve(".pilot").toString()));

        settings.saveCustomBackground(new UploadPayload(createImageBytes("png", 10, 10), "bg.png", "rose"));
        Path storedPath = settings.resolveCustomBackgroundFile().orElseThrow().path();
        BackgroundSnapshot cleared = settings.clearCustomBackground();
        assertEquals("none", cleared.mode());
        assertFalse(cleared.hasCustomImage());
        assertEquals("", cleared.recommendedAccent());
        assertFalse(Files.exists(storedPath));
    }

    @Test
    void rejectsNullDependenciesOnConstruction() {
        PilotDataDir dataDir = new PilotDataDir(tempDir.resolve(".pilot").toString());
        assertThrows(IllegalArgumentException.class, () -> new AppearanceSettings(null, dataDir));
        assertThrows(IllegalArgumentException.class,
            () -> new AppearanceSettings(new InMemorySettingsStore(), null));
        assertThrows(IllegalArgumentException.class, () -> new AppearanceSettingsController(null));
    }

    private static AppearanceSettings createSqliteSettings(Path dbFile, PilotDataDir dataDir) {
        return new AppearanceSettings(new JdbcSettingsStore(new SqliteStore(dbFile)), dataDir);
    }

    private static void assertCustomSnapshot(BackgroundSnapshot snapshot, String fileName, String mime, String accent) {
        assertEquals("custom", snapshot.mode());
        assertTrue(snapshot.hasCustomImage());
        assertEquals(fileName, snapshot.customImageName());
        assertEquals(mime, snapshot.customImageMime());
        assertEquals(accent, snapshot.recommendedAccent());
    }

    private static byte[] createImageBytes(String format, int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(42, 120, 210));
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, format, output);
        return output.toByteArray();
    }
}
