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

    /**
     * 立即加载版构造：正文和附属文件清单已经在手头，直接缓存下来，不再额外触发延迟加载
     */
    public Skill(SkillManifest manifest, String body, List<String> files) {
        this.manifest = Checks.isNotNull(manifest, "manifest 不能为空");
        this.cachedBody = body == null ? "" : body;
        this.cachedFiles = files == null ? List.of() : List.copyOf(files);
        this.bodyLoader = () -> this.cachedBody;
        this.filesLoader = () -> this.cachedFiles;
    }

    /**
     * 延迟加载内部构造：只把 loader 存起来，等真正用到正文或文件清单时再读盘
     */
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

    /**
     * 获取技能正文；首次调用才触发按需加载，之后走缓存
     */
    public String body() {
        // 先走无锁快路径，已经加载过就直接返回
        String value = cachedBody;
        if (value != null) return value;

        // 双重检查加锁，保证并发首次读取只加载一次
        synchronized (this) {
            if (cachedBody != null) return cachedBody;
            String loaded = bodyLoader.get();
            cachedBody = loaded == null ? "" : loaded;
            return cachedBody;
        }
    }

    /**
     * 获取附属资源文件清单；首次调用才去遍历目录或读索引，之后走缓存
     */
    public List<String> files() {
        // 先走无锁快路径，已加载过直接返回缓存
        List<String> value = cachedFiles;
        if (value != null) return value;

        // 双重检查加锁，保证并发首次读取只遍历一次目录
        synchronized (this) {
            if (cachedFiles != null) return cachedFiles;
            List<String> loaded = filesLoader.get();
            cachedFiles = loaded == null ? List.of() : List.copyOf(loaded);
            return cachedFiles;
        }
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

    /**
     * 按清单、正文和附属文件三项比对技能是否等价（注意会触发延迟加载）
     */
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
