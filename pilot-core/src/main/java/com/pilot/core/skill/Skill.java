package com.pilot.core.skill;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 一个已索引的可用技能：元数据清单立即可用，正文（{@link #body()}）与附属资源清单（{@link #files()}）
 * 支持渐进式延迟按需加载。
 *
 * <p>平时目录扫描仅暴露元数据（name / description / command），不把完整正文或递归文件树灌入提示词；
 * 仅在任务相关通过 {@code use_skill} 或快捷指令显式激活时才按需加载正文与 {@code scripts/}/{@code references/} 资源。
 */
public final class Skill {
    private final SkillManifest manifest;
    private final Supplier<String> bodyLoader;
    private final Supplier<List<String>> filesLoader;
    private volatile String cachedBody;
    private volatile List<String> cachedFiles;

    public Skill(SkillManifest manifest, String body, List<String> files) {
        this.manifest = Objects.requireNonNull(manifest, "manifest must not be null");
        this.cachedBody = body == null ? "" : body;
        this.cachedFiles = files == null ? List.of() : List.copyOf(files);
        this.bodyLoader = () -> this.cachedBody;
        this.filesLoader = () -> this.cachedFiles;
    }

    private Skill(SkillManifest manifest, Supplier<String> bodyLoader, Supplier<List<String>> filesLoader) {
        this.manifest = Objects.requireNonNull(manifest, "manifest must not be null");
        this.bodyLoader = Objects.requireNonNull(bodyLoader, "bodyLoader must not be null");
        this.filesLoader = Objects.requireNonNull(filesLoader, "filesLoader must not be null");
    }

    /** 渐进式延迟加载构造器：目录扫描阶段只保留元数据，首次访问 body()/files() 时才按需加载并缓存。 */
    public static Skill lazy(SkillManifest manifest, Supplier<String> bodyLoader, Supplier<List<String>> filesLoader) {
        return new Skill(manifest, bodyLoader, filesLoader);
    }

    public SkillManifest manifest() {
        return manifest;
    }

    public String body() {
        String value = cachedBody;
        if (value == null) {
            synchronized (this) {
                value = cachedBody;
                if (value == null) {
                    String loaded = bodyLoader.get();
                    value = loaded == null ? "" : loaded;
                    cachedBody = value;
                }
            }
        }
        return value;
    }

    public List<String> files() {
        List<String> value = cachedFiles;
        if (value == null) {
            synchronized (this) {
                value = cachedFiles;
                if (value == null) {
                    List<String> loaded = filesLoader.get();
                    value = loaded == null ? List.of() : List.copyOf(loaded);
                    cachedFiles = value;
                }
            }
        }
        return value;
    }

    /** 诊断辅助：附属资源清单是否已被按需展开加载（验证渐进式加载未提前扫描全目录树）。 */
    public boolean isFilesLoaded() {
        return cachedFiles != null;
    }

    /** 诊断辅助：技能正文是否已被按需加载。 */
    public boolean isBodyLoaded() {
        return cachedBody != null;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Skill that)) {
            return false;
        }
        return Objects.equals(manifest, that.manifest) && Objects.equals(body(), that.body())
            && Objects.equals(files(), that.files());
    }

    @Override
    public int hashCode() {
        return Objects.hash(manifest, body(), files());
    }

    @Override
    public String toString() {
        return "Skill[manifest=" + manifest + "]";
    }
}
