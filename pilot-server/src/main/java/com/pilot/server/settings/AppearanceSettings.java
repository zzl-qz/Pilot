package com.pilot.server.settings;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.server.settings.AppearanceBackgroundStorage.WrittenImage;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SettingsStore;

import lombok.Getter;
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

    private static final Bounds OPACITY_BOUNDS = new Bounds(10, 100, 60, "可见度"); // 背景可见度合法范围与默认值
    private static final Bounds BLUR_BOUNDS = new Bounds(0, 24, 0, "模糊度"); // 背景模糊度合法范围与默认值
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
    private static final Set<String> ALLOWED_MODES = Set.of("none", "preset", "custom"); // 支持的背景模式集合
    private static final Set<String> ALLOWED_SCOPES = Set.of("thread", "workbench"); // 支持的背景作用范围集合
    private static final Map<String, String> PRESET_ACCENTS =
        Map.of("aurora-mist", "sky", "dusk-horizon", "violet", "forest-canopy", "green", "sakura-breeze", "rose",
            "starlight-veranda", "violet", "sunny-window", "sky", "forest-tea", "green"); // 内置壁纸对应的推荐强调色
    private static final Set<String> ALLOWED_ACCENTS = Set.of("sky", "blue", "violet", "green", "amber", "rose"); // 允许的强调色集合

    private final SettingsStore store; // 键值持久化存储
    private final AppearanceBackgroundStorage storage; // 自定义背景图片磁盘存储

    public AppearanceSettings(SettingsStore store, PilotDataDir dataDir) {
        this.store = Checks.isNotNull(store, "SettingsStore 不能为空");
        Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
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

    @Getter
    private static class Bounds {
        private final int min; // 允许下界
        private final int max; // 允许上界
        private final int fallback; // 缺省或非法时的回退默认值
        private final String label; // 错误提示展示名

        Bounds(int min, int max, int fallback, String label) {
            this.min = min;
            this.max = max;
            this.fallback = fallback;
            this.label = label;
        }
    }

    @Getter
    private static class ResolvedFields {
        private final String mode; // 归一化后的背景模式
        private final String presetId; // 归一化后的内置壁纸标识
        private final String scope; // 归一化后的显示范围
        private final int opacity; // 钳制后的可见度
        private final int blur; // 钳制后的模糊度

        ResolvedFields(String mode, String presetId, String scope, int opacity, int blur) {
            this.mode = mode;
            this.presetId = presetId;
            this.scope = scope;
            this.opacity = opacity;
            this.blur = blur;
        }
    }

    /** 背景图超过大小限制时抛出，由控制器映射为 HTTP 413。 */
    public static class BackgroundPayloadTooLargeException extends IllegalArgumentException {

        public BackgroundPayloadTooLargeException(String message) {
            super(message);
        }
    }

    /** 读取当前外观背景快照；若磁盘文件已不存在则自动降级自定义图状态。 */
    public synchronized BackgroundSnapshot readSnapshot() {
        Optional<StoredBackgroundFile> customFile = resolveCustomBackgroundFile();
        String mode = normalizeOrDefault(store.find(KEY_MODE).orElse("none"), ALLOWED_MODES, "none");
        String presetId = store.find(KEY_PRESET).orElse("");
        // 内置图片下架或自定义文件被删时，页面退回到无背景模式。
        if ("preset".equals(mode) && !PRESET_ACCENTS.containsKey(presetId)) {
            mode = "none";
            presetId = "";
        }
        if ("custom".equals(mode) && customFile.isEmpty()) {
            mode = "none";
        }
        // 范围、透明度和模糊度独立读取，图片失效不影响这些设置。
        String scope = normalizeOrDefault(store.find(KEY_SCOPE).orElse("thread"), ALLOWED_SCOPES, "thread");
        int opacity = parseBoundedInt(KEY_OPACITY, OPACITY_BOUNDS);
        int blur = parseBoundedInt(KEY_BLUR, BLUR_BOUNDS);
        return buildSnapshot(new ResolvedFields(mode, presetId, scope, opacity, blur), customFile.orElse(null));
    }

    /** 更新外观背景配置（局部字段增量更新）并持久化到 {@link SettingsStore}。 */
    public synchronized BackgroundSnapshot updateSettings(BackgroundUpdate update) {
        Checks.isNotNull(update, "请求体不能为空：expected BackgroundUpdate JSON");
        BackgroundSnapshot current = readSnapshot();
        Map<String, String> updates = collectSettingUpdates(update, current);
        store.saveAll(updates);
        return readSnapshot();
    }

    /** 校验并保存用户上传的背景图片至 {@code .pilot/appearance/}，自动切换到 {@code custom} 模式。 */
    public synchronized BackgroundSnapshot saveCustomBackground(UploadPayload payload) {
        String rawAccent = payload == null ? null : payload.recommendedAccent();
        String safeAccent = rawAccent == null ? "" : validateAccentOrEmpty(rawAccent);
        // 先检查颜色再写图片，避免颜色填错了却已经替换掉原图。
        WrittenImage written = storage.writeValidatedImage(payload);

        // 文件写成功后才切换成自定义模式，并清掉之前的内置图片选择。
        Map<String, String> updates = new HashMap<>();
        updates.put(KEY_MODE, "custom");
        updates.put(KEY_PRESET, "");
        updates.put(KEY_CUSTOM_FILE, written.getFileName());
        updates.put(KEY_CUSTOM_MIME, written.getMimeType());
        updates.put(KEY_CUSTOM_NAME, written.getDisplayName());
        updates.put(KEY_CUSTOM_VERSION, written.getVersion());
        updates.put(KEY_CUSTOM_ACCENT, safeAccent);
        store.saveAll(updates);
        return readSnapshot();
    }

    /** 移除已上传的自定义背景图片并重置背景模式为 {@code none}。 */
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

    /** 解析当前磁盘上的自定义背景图片文件，校验文件名与父目录以防止路径穿越。 */
    public synchronized Optional<StoredBackgroundFile> resolveCustomBackgroundFile() {
        String fileName = store.find(KEY_CUSTOM_FILE).orElse("");
        String mimeType = store.find(KEY_CUSTOM_MIME).orElse("");
        String version = store.find(KEY_CUSTOM_VERSION).orElse("");
        return storage.resolveStoredFile(fileName, mimeType, version);
    }

    /** 把本次传入的选项和原值合起来检查，允许只调一项。 */
    private Map<String, String> collectSettingUpdates(BackgroundUpdate update, BackgroundSnapshot current) {
        String nextMode = resolveUpdatedMode(update.mode(), current.mode());
        // 内置图片编号是否需要保留，取决于这次选完之后的背景模式。
        String nextPreset = resolveUpdatedPreset(update.presetId(), nextMode, current.presetId());
        int nextOpacity = resolveUpdatedRange(update.opacity(), current.opacity(), OPACITY_BOUNDS);
        int nextBlur = resolveUpdatedRange(update.blur(), current.blur(), BLUR_BOUNDS);

        Map<String, String> updates = new HashMap<>();
        updates.put(KEY_MODE, nextMode);
        updates.put(KEY_PRESET, nextPreset);
        updates.put(KEY_SCOPE, resolveAllowedChoice(update.scope(), current.scope(), ALLOWED_SCOPES, "范围"));
        updates.put(KEY_OPACITY, Integer.toString(nextOpacity));
        updates.put(KEY_BLUR, Integer.toString(nextBlur));
        // 没传推荐颜色就不改，传空字符串才是清除。
        if (update.recommendedAccent() != null) {
            updates.put(KEY_CUSTOM_ACCENT, validateAccentOrEmpty(update.recommendedAccent()));
        }
        return updates;
    }

    /** 自定义图片的信息以实际文件为准，文件缺失时不返回旧名字和版本。 */
    private BackgroundSnapshot buildSnapshot(ResolvedFields fields, StoredBackgroundFile customFile) {
        boolean hasCustom = customFile != null;
        String customName = hasCustom ? store.find(KEY_CUSTOM_NAME).orElse("") : "";
        String customMime = hasCustom ? customFile.mimeType() : "";
        String customVersion = hasCustom ? customFile.version() : "";
        String accent = resolveEffectiveAccent(fields.getMode(), fields.getPresetId(), hasCustom);
        return new BackgroundSnapshot(fields.getMode(), fields.getPresetId(), fields.getScope(), fields.getOpacity(),
            fields.getBlur(), hasCustom, customName, customMime, customVersion, accent);
    }

    /** 内置背景用预设色，自定义图片只有文件还在时才沿用保存的颜色。 */
    private String resolveEffectiveAccent(String mode, String presetId, boolean hasCustom) {
        if ("preset".equals(mode)) {
            return PRESET_ACCENTS.getOrDefault(presetId, "");
        }
        if ("custom".equals(mode) && hasCustom) {
            return normalizeOrDefault(store.find(KEY_CUSTOM_ACCENT).orElse(""), ALLOWED_ACCENTS, "");
        }
        return "";
    }

    /** 切到自定义背景前还要确认图片仍在，磁盘上的文件可能已被移走。 */
    private String resolveUpdatedMode(String rawMode, String currentMode) {
        String nextMode = resolveAllowedChoice(rawMode, currentMode, ALLOWED_MODES, "背景模式");
        Checks.isTrue(!"custom".equals(nextMode) || resolveCustomBackgroundFile().isPresent(),
            "尚未上传自定义背景图，无法切换到 custom 模式");
        return nextMode;
    }

    /** 切出内置背景时清掉图片编号，留在内置模式才检查它是否有效。 */
    private String resolveUpdatedPreset(String rawPreset, String nextMode, String currentPreset) {
        if (!"preset".equals(nextMode)) {
            return "";
        }
        String candidate = rawPreset != null ? rawPreset.strip().toLowerCase(Locale.ROOT) : currentPreset;
        Checks.isTrue(PRESET_ACCENTS.containsKey(candidate),
            "无效内置壁纸 \"" + candidate + "\"：期望值为 " + PRESET_ACCENTS.keySet());
        return candidate;
    }

    /** 没传就沿用原选项，明确提交了不支持的值要给用户报错。 */
    private static String resolveAllowedChoice(String raw, String fallback, Set<String> allowed, String label) {
        if (raw == null) {
            return fallback;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(allowed.contains(normalized), "无效" + label + " \"" + raw + "\"：期望值为 " + allowed);
        return normalized;
    }

    /** 用户输入超出滑块范围时直接提示，不能悄悄改成另一个数。 */
    private static int resolveUpdatedRange(Integer candidate, int fallback, Bounds bounds) {
        if (candidate == null) {
            return fallback;
        }
        Checks.isTrue(candidate >= bounds.getMin() && candidate <= bounds.getMax(),
            bounds.getLabel() + " " + candidate + " 超出范围：期望在 " + bounds.getMin() + " 到 " + bounds.getMax() + " 之间");
        return candidate;
    }

    /** 空字符串表示不指定强调色，其他颜色只能从可选项里挑。 */
    private static String validateAccentOrEmpty(String rawAccent) {
        String normalized = rawAccent.strip().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return "";
        }
        Checks.isTrue(ALLOWED_ACCENTS.contains(normalized), "无效强调色 \"" + rawAccent + "\"：期望值为 " + ALLOWED_ACCENTS);
        return normalized;
    }

    /** 读取旧配置时把越界值拉回有效范围，连数字都读不出才用默认值。 */
    private int parseBoundedInt(String key, Bounds bounds) {
        String raw = store.find(key).orElse("");
        if (raw.isBlank()) {
            return bounds.getFallback();
        }
        try {
            int parsed = Integer.parseInt(raw.strip());
            return Math.clamp(parsed, bounds.getMin(), bounds.getMax());
        } catch (NumberFormatException numberError) {
            log.warn("外观数值配置 {}={} 非法，回退默认 {}", key, raw, bounds.getFallback());
            return bounds.getFallback();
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
