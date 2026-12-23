package com.pilot.core.plugin;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 已安装的插件五件套目录包快照：聚合清单、安装位置、启停态、安装来源与六类组件清点结果
 */
public record PluginBundle(
        PluginManifest manifest,
        Path rootDir,
        String scope,
        boolean enabled,
        Instant installedAt,
        String sourcePath,
        ComponentInventory components) {

    public static final String SCOPE_USER = "user";
    public static final String SCOPE_WORKSPACE = "workspace";

    /**
     * 插件包内已发现的实际组件清单（均为规范化绝对路径，仅含安全限域内的有效文件或目录）
     */
    public record ComponentInventory(
            List<Path> skillDirs,
            List<Path> agentFiles,
            List<Path> ruleFiles,
            List<Path> mcpConfigFiles,
            List<Path> hookFiles,
            List<Path> toolDirs,
            int skillCount) {

        public static final ComponentInventory EMPTY = new ComponentInventory(List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), 0);

        public ComponentInventory {
            skillDirs = Copies.list(skillDirs);
            agentFiles = Copies.list(agentFiles);
            ruleFiles = Copies.list(ruleFiles);
            mcpConfigFiles = Copies.list(mcpConfigFiles);
            hookFiles = Copies.list(hookFiles);
            toolDirs = Copies.list(toolDirs);
            skillCount = Math.max(0, skillCount);
        }

        public int agentCount() {
            return agentFiles.size();
        }

        public int ruleCount() {
            return ruleFiles.size();
        }

        public int mcpCount() {
            return mcpConfigFiles.size();
        }

        public int hookCount() {
            return hookFiles.size();
        }

        public int toolCount() {
            return toolDirs.size();
        }

        public int totalCount() {
            return skillCount + agentCount() + ruleCount() + mcpCount() + hookCount() + toolCount();
        }
    }

    public PluginBundle {
        manifest = Checks.isNotNull(manifest, "manifest 不能为空");
        rootDir = Checks.isNotNull(rootDir, "rootDir 不能为空").toAbsolutePath().normalize();
        scope = Copies.trimmedOr(scope, SCOPE_USER);
        sourcePath = Copies.trimmed(sourcePath);
        components = components == null ? ComponentInventory.EMPTY : components;
    }

    public String id() {
        return manifest.id();
    }

    /**
     * 活跃代理定义所在的父目录列表（去重，供 AgentProfileCatalog.scan 扫描）
     */
    public List<Path> agentDirs() {
        return components.agentFiles().stream().map(Path::getParent).filter(Objects::nonNull).distinct().toList();
    }
}
