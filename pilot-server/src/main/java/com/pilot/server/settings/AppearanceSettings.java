// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.settings;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.pilot.server.settings.AppearanceBackgroundStorage.WrittenImage;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 工作台外观与自定义背景图设置：持久化在 {@link SettingsStore} 与 {@code .pilot/appearance/} 目录，
 * 在 Web 端与桌面端之间共享。
 */
@Component
@Slf4j
public class AppearanceSettings {
    public static final long MAX_BACKGROUND_BYTES = 10L * 1024 * 1024;
    public static final int MAX_BACKGROUND_DIMENSION = 8192;
    private static final Bounds OPACITY_BOUNDS = new Bounds(10, 100, 60, "可见度");
    private static final Bounds BLUR_BOUNDS = new Bounds(0, 24, 0, "模糊度");
    private static final String KEY_MODE = "appearance.background.mode";
    private static final String KEY_PRESET = "appearance.background.preset";
    private static final String KEY_SCOPE = "appearance.background.scope";
    private static final String KEY_OPACITY = "appearance.background.opacity";
    private static final String KEY_BLUR = "appearance.background.blur";
    private static final String KEY_CUSTOM_FILE = "appearance.background.custom.file";
    private static final String KEY_CUSTOM_MIME = "appearance.background.custom.mime";
    private static final String KEY_CUSTOM_NAME = "appearance.background.custom.name";
    private static final String KEY_CUSTOM_VERSION = "appearance.background.custom.version";
    private static final String KEY_CUSTOM_ACCENT = "appearance.background.custom.recommendedAccent";
    private static final Set<String> ALLOWED_MODES = Set.of("none", "preset", "custom");
    private static final Set<String> ALLOWED_SCOPES = Set.of("thread", "workbench");
    private static final Map<String, String> PRESET_ACCENTS =
        Map.of("aurora-mist", "sky", "dusk-horizon", "violet", "forest-canopy", "green", "sakura-breeze", "rose",
            "starlight-veranda", "violet", "sunny-window", "sky", "forest-tea", "green");
    private static final Set<String> ALLOWED_ACCENTS = Set.of("sky", "blue", "violet", "green", "amber", "rose");

    private final SettingsStore store;
    private final AppearanceBackgroundStorage storage;

    public AppearanceSettings(SettingsStore store, PilotDataDir dataDir) {
        this.store = store;
        this.storage = new AppearanceBackgroundStorage(dataDir);
    }

    public record BackgroundSnapshot(String mode, String presetId, String scope, int opacity, int blur,
        boolean hasCustomImage, String customImageName, String customImageMime, String customImageVersion,
        String recommendedAccent) {
    }

    public record BackgroundUpdate(String mode, String presetId, String scope, Integer opacity, Integer blur,
        String recommendedAccent) {
    }

    public record StoredBackgroundFile(Path path, String mimeType, String version) {
    }

    public record UploadPayload(byte[] bytes, String originalFilename, String recommendedAccent) {
    }

    private record Bounds(int min, int max, int fallback, String label) {
    }

    private record ResolvedFields(String mode, String presetId, String scope, int opacity, int blur) {
    }

    /** 背景图超过大小限制时抛出，由控制器映射为 HTTP 413。 */
    public static final class BackgroundPayloadTooLargeException extends IllegalArgumentException {
        public BackgroundPayloadTooLargeException(String message) {
            super(message);
        }
    }

    /**
     * 读取当前外观背景快照；若磁盘文件已不存在则自动降级自定义图状态。
     *
     * <p>示例：{@code BackgroundSnapshot snapshot = appearanceSettings.readSnapshot();}
     */
    public synchronized BackgroundSnapshot readSnapshot() {
        Optional<StoredBackgroundFile> customFile = resolveCustomBackgroundFile();
        String mode = normalizeOrDefault(store.find(KEY_MODE).orElse("none"), ALLOWED_MODES, "none");
        String presetId = store.find(KEY_PRESET).orElse("");
        if ("preset".equals(mode) && !PRESET_ACCENTS.containsKey(presetId)) {
            mode = "none";
            presetId = "";
        }
        if ("custom".equals(mode) && customFile.isEmpty()) {
            mode = "none";
        }
        String scope = normalizeOrDefault(store.find(KEY_SCOPE).orElse("thread"), ALLOWED_SCOPES, "thread");
        int opacity = parseBoundedInt(KEY_OPACITY, OPACITY_BOUNDS);
        int blur = parseBoundedInt(KEY_BLUR, BLUR_BOUNDS);
        return buildSnapshot(new ResolvedFields(mode, presetId, scope, opacity, blur), customFile.orElse(null));
    }

    /**
     * 更新外观背景配置（局部字段增量更新）并持久化到 {@link SettingsStore}。
     *
     * <p>示例：{@code appearanceSettings.updateSettings(new BackgroundUpdate("preset", "aurora-mist", null, 40, null,
     *     null));}
     */
    public synchronized BackgroundSnapshot updateSettings(BackgroundUpdate update) {
        if (update == null) {
            throw new IllegalArgumentException("请求体不能为空：expected BackgroundUpdate JSON");
        }
        BackgroundSnapshot current = readSnapshot();
        Map<String, String> updates = collectSettingUpdates(update, current);
        store.saveAll(updates);
        return readSnapshot();
    }

    private Map<String, String> collectSettingUpdates(BackgroundUpdate update, BackgroundSnapshot current) {
        String nextMode = resolveUpdatedMode(update.mode(), current.mode());
        String nextPreset = resolveUpdatedPreset(update.presetId(), nextMode, current.presetId());
        int nextOpacity = resolveUpdatedRange(update.opacity(), current.opacity(), OPACITY_BOUNDS);
        int nextBlur = resolveUpdatedRange(update.blur(), current.blur(), BLUR_BOUNDS);
        Map<String, String> updates = new HashMap<>();
        updates.put(KEY_MODE, nextMode);
        updates.put(KEY_PRESET, nextPreset);
        updates.put(KEY_SCOPE, resolveAllowedChoice(update.scope(), current.scope(), ALLOWED_SCOPES, "范围"));
        updates.put(KEY_OPACITY, Integer.toString(nextOpacity));
        updates.put(KEY_BLUR, Integer.toString(nextBlur));
        if (update.recommendedAccent() != null) {
            updates.put(KEY_CUSTOM_ACCENT, validateAccentOrEmpty(update.recommendedAccent()));
        }
        return updates;
    }

    /**
     * 校验并保存用户上传的背景图片至 {@code .pilot/appearance/}，自动切换到 {@code custom} 模式。
     *
     * <p>示例：{@code appearanceSettings.saveCustomBackground(new UploadPayload(bytes, "bg.png", "sky"));}
     */
    public synchronized BackgroundSnapshot saveCustomBackground(UploadPayload payload) {
        String rawAccent = payload == null ? null : payload.recommendedAccent();
        String safeAccent = rawAccent == null ? "" : validateAccentOrEmpty(rawAccent);
        WrittenImage written = storage.writeValidatedImage(payload);
        Map<String, String> updates = new HashMap<>();
        updates.put(KEY_MODE, "custom");
        updates.put(KEY_PRESET, "");
        updates.put(KEY_CUSTOM_FILE, written.fileName());
        updates.put(KEY_CUSTOM_MIME, written.mimeType());
        updates.put(KEY_CUSTOM_NAME, written.displayName());
        updates.put(KEY_CUSTOM_VERSION, written.version());
        updates.put(KEY_CUSTOM_ACCENT, safeAccent);
        store.saveAll(updates);
        return readSnapshot();
    }

    /**
     * 移除已上传的自定义背景图片并重置背景模式为 {@code none}。
     *
     * <p>示例：{@code BackgroundSnapshot cleared = appearanceSettings.clearCustomBackground();}
     */
    public synchronized BackgroundSnapshot clearCustomBackground() {
        resolveCustomBackgroundFile().ifPresent(stored -> storage.deleteFileQuietly(stored.path()));
        Map<String, String> updates = new HashMap<>();
        updates.put(KEY_MODE, "none");
        updates.put(KEY_PRESET, "");
        updates.put(KEY_CUSTOM_FILE, "");
        updates.put(KEY_CUSTOM_MIME, "");
        updates.put(KEY_CUSTOM_NAME, "");
        updates.put(KEY_CUSTOM_VERSION, "");
        updates.put(KEY_CUSTOM_ACCENT, "");
        store.saveAll(updates);
        return readSnapshot();
    }

    /**
     * 解析当前磁盘上的自定义背景图片文件，校验文件名与父目录以防止路径穿越。
     *
     * <p>示例：{@code Optional<StoredBackgroundFile> stored = appearanceSettings.resolveCustomBackgroundFile();}
     */
    public synchronized Optional<StoredBackgroundFile> resolveCustomBackgroundFile() {
        String fileName = store.find(KEY_CUSTOM_FILE).orElse("");
        String mimeType = store.find(KEY_CUSTOM_MIME).orElse("");
        String version = store.find(KEY_CUSTOM_VERSION).orElse("");
        return storage.resolveStoredFile(fileName, mimeType, version);
    }

    private BackgroundSnapshot buildSnapshot(ResolvedFields fields, StoredBackgroundFile customFile) {
        boolean hasCustom = customFile != null;
        String customName = hasCustom ? store.find(KEY_CUSTOM_NAME).orElse("") : "";
        String customMime = hasCustom ? customFile.mimeType() : "";
        String customVersion = hasCustom ? customFile.version() : "";
        String accent = resolveEffectiveAccent(fields.mode(), fields.presetId(), hasCustom);
        return new BackgroundSnapshot(fields.mode(), fields.presetId(), fields.scope(), fields.opacity(), fields.blur(),
            hasCustom, customName, customMime, customVersion, accent);
    }

    private String resolveEffectiveAccent(String mode, String presetId, boolean hasCustom) {
        if ("preset".equals(mode)) {
            return PRESET_ACCENTS.getOrDefault(presetId, "");
        }
        if ("custom".equals(mode) && hasCustom) {
            return normalizeOrDefault(store.find(KEY_CUSTOM_ACCENT).orElse(""), ALLOWED_ACCENTS, "");
        }
        return "";
    }

    private String resolveUpdatedMode(String rawMode, String currentMode) {
        String nextMode = resolveAllowedChoice(rawMode, currentMode, ALLOWED_MODES, "背景模式");
        if ("custom".equals(nextMode) && resolveCustomBackgroundFile().isEmpty()) {
            throw new IllegalArgumentException("尚未上传自定义背景图，无法切换到 custom 模式");
        }
        return nextMode;
    }

    private String resolveUpdatedPreset(String rawPreset, String nextMode, String currentPreset) {
        if (!"preset".equals(nextMode)) {
            return "";
        }
        String candidate = rawPreset != null ? rawPreset.strip().toLowerCase(Locale.ROOT) : currentPreset;
        if (!PRESET_ACCENTS.containsKey(candidate)) {
            throw new IllegalArgumentException("无效内置壁纸 \"" + candidate + "\"：期望值为 " + PRESET_ACCENTS.keySet());
        }
        return candidate;
    }

    private static String resolveAllowedChoice(String raw, String fallback, Set<String> allowed, String label) {
        if (raw == null) {
            return fallback;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException("无效" + label + " \"" + raw + "\"：期望值为 " + allowed);
        }
        return normalized;
    }

    private static int resolveUpdatedRange(Integer candidate, int fallback, Bounds bounds) {
        if (candidate == null) {
            return fallback;
        }
        if (candidate < bounds.min() || candidate > bounds.max()) {
            throw new IllegalArgumentException(
                bounds.label() + " " + candidate + " 超出范围：期望在 " + bounds.min() + " 到 " + bounds.max() + " 之间");
        }
        return candidate;
    }

    private static String validateAccentOrEmpty(String rawAccent) {
        String normalized = rawAccent.strip().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return "";
        }
        if (!ALLOWED_ACCENTS.contains(normalized)) {
            throw new IllegalArgumentException("无效强调色 \"" + rawAccent + "\"：期望值为 " + ALLOWED_ACCENTS);
        }
        return normalized;
    }

    private int parseBoundedInt(String key, Bounds bounds) {
        String raw = store.find(key).orElse("");
        if (raw.isBlank()) {
            return bounds.fallback();
        }
        try {
            int parsed = Integer.parseInt(raw.strip());
            return Math.max(bounds.min(), Math.min(bounds.max(), parsed));
        } catch (NumberFormatException numberError) {
            log.warn("外观数值配置 {}={} 非法，回退默认 {}", key, raw, bounds.fallback());
            return bounds.fallback();
        }
    }

    private static String normalizeOrDefault(String raw, Set<String> allowed, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        return allowed.contains(normalized) ? normalized : fallback;
    }
}
