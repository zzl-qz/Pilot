package com.pilot.core.project;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

import com.pilot.core.exec.SandboxMode;
import com.pilot.kit.util.Checks;

/**
 * 项目：对话的上级容器，绑定一个或多个本地文件夹。
 *
 * <p>一个项目下可以有很多对话；每个对话保留一个默认工作区——{@link #primaryFolder()}
 * 是新建对话时的默认值，命令和相对路径都从它出发。项目绑定的其余文件夹对同一对话
 * 开放读写，模型用绝对路径访问，这样前端/后端/文档分散在多个目录时仍能共用一套对话。
 *
 * @param folders        绑定的绝对路径，按用户给的顺序；第一个是默认工作区
 * @param baseCommit     建项目时记录的仓库基线；沙箱与变更审阅都应以它为起点
 * @param permissionMode 项目级默认权限档位（可空，空表示继承全局默认）
 * @param sandboxMode 项目级默认 OS 沙箱模式（可空，空表示继承全局默认）
 */
public record Project(String id, String name, List<String> folders, String baseCommit, Instant createdAt,
    Instant updatedAt, String permissionMode, SandboxMode sandboxMode) {
    public Project(String id, String name, List<String> folders, Instant createdAt, Instant updatedAt) {
        this(id, name, folders, null, createdAt, updatedAt, null, null);
    }

    public Project(String id, String name, List<String> folders, String baseCommit, Instant createdAt,
        Instant updatedAt) {
        this(id, name, folders, baseCommit, createdAt, updatedAt, null, null);
    }

    public Project {
        Checks.isNotBlank(id, () -> new IllegalArgumentException("id must not be blank"));
        Checks.isNotBlank(name, () -> new IllegalArgumentException("name must not be blank"));
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        name = name.strip();
        folders = normalize(folders);
        permissionMode = permissionMode == null || permissionMode.isBlank() ? null : permissionMode.strip();
    }

    /** 去空、去重、保持顺序：同一路径绑两次没有意义。 */
    private static List<String> normalize(List<String> folders) {
        if (folders == null || folders.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<String>();
        for (String folder : folders) {
            if (folder == null) {
                continue;
            }
            String text = folder.strip();
            if (!text.isEmpty()) {
                unique.add(text);
            }
        }
        return List.copyOf(new ArrayList<>(unique));
    }

    /** 新建对话时的默认工作区；没有绑定任何文件夹时为 {@code null}。 */
    public String primaryFolder() {
        return folders.isEmpty() ? null : folders.get(0);
    }

    public Project rename(String newName, Instant now) {
        return new Project(id, newName, folders, baseCommit, createdAt, now, permissionMode, sandboxMode);
    }

    public Project withFolders(List<String> newFolders, Instant now) {
        return new Project(id, name, newFolders, baseCommit, createdAt, now, permissionMode, sandboxMode);
    }

    public Project withBaseCommit(String commit, Instant now) {
        return new Project(id, name, folders, commit, createdAt, now, permissionMode, sandboxMode);
    }

    public Project withSecurityPreset(String newPermissionMode, SandboxMode newSandboxMode, Instant now) {
        return new Project(id, name, folders, baseCommit, createdAt, now, newPermissionMode, newSandboxMode);
    }

    /** 兼容旧调用方：布尔预设映射成工作区可写 / 完全访问。 */
    public Project withSecurityPreset(String newPermissionMode, Boolean newSandboxEnabled, Instant now) {
        SandboxMode mode = newSandboxEnabled == null ? null
            : newSandboxEnabled ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        return withSecurityPreset(newPermissionMode, mode, now);
    }

    /** 兼容旧调用方：null 表示继承；只有完全访问算未启用沙箱。 */
    public Boolean sandboxEnabled() {
        return sandboxMode == null ? null : sandboxMode.sandboxed();
    }
}
