package com.pilot.core.skill;

import com.pilot.kit.util.Checks;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 已索引的可用技能：元数据清单立即可用，正文（body）与附属资源清单（files）支持渐进式延迟按需加载
 * <p>
 * 目录扫描阶段仅暴露元数据（name / description / command），仅在通过 use_skill 或快捷指令激活时
 * 才按需加载正文与 scripts/、references/ 资源。
 */
public class Skill {

    private final SkillManifest manifest; // 技能元数据清单
    private final Supplier<String> bodyLoader; // 正文按需加载器
    private final Supplier<List<String>> filesLoader; // 附属资源清单按需加载器
    private volatile String cachedBody; // 已加载的正文缓存
    private volatile List<String> cachedFiles; // 已加载的附属资源清单缓存

    public Skill(SkillManifest manifest, String body, List<String> files) {
        this.manifest = Checks.isNotNull(manifest, "manifest 不能为空");
        this.cachedBody = body == null ? "" : body;
        this.cachedFiles = files == null ? List.of() : List.copyOf(files);
        this.bodyLoader = () -> this.cachedBody;
        this.filesLoader = () -> this.cachedFiles;
    }

    private Skill(SkillManifest manifest, Supplier<String> bodyLoader, Supplier<List<String>> filesLoader) {
        this.manifest = Checks.isNotNull(manifest, "manifest 不能为空");
        this.bodyLoader = Checks.isNotNull(bodyLoader, "bodyLoader 不能为空");
        this.filesLoader = Checks.isNotNull(filesLoader, "filesLoader 不能为空");
    }

    /**
     * 渐进式延迟加载构造器：目录扫描阶段只保留元数据，首次访问 body()/files() 时才按需加载并缓存
     */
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

    /**
     * 附属资源清单是否已被按需加载（用于诊断渐进式加载未提前遍历子树）
     */
    public boolean isFilesLoaded() {
        return cachedFiles != null;
    }

    /**
     * 技能正文是否已被按需加载
     */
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
        return Objects.equals(manifest, that.manifest)
                && Objects.equals(body(), that.body())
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
