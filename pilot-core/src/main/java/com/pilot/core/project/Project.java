package com.pilot.core.project;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import com.pilot.core.exec.SandboxMode;
import com.pilot.kit.util.Checks;

/**
 * 项目实体：对话的上级容器，绑定一个或多个本地文件夹（首个为默认工作区，其余以绝对路径开放读写）并记录基线与默认安全预设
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

    /** 紧凑构造校验：兜底必填字段，规整目录列表并把空白权限模式折成 null 表示继承全局 */
    public Project {
        Checks.isNotBlank(id, "id 不能为空");
        name = Checks.isNotBlank(name, "name 不能为空");
        Checks.isNotNull(createdAt, "createdAt 不能为空");
        Checks.isNotNull(updatedAt, "updatedAt 不能为空");
        folders = normalize(folders);
        permissionMode = permissionMode == null || permissionMode.isBlank() ? null : permissionMode.strip();
    }

    /** 新建对话时的默认工作区；未绑定任何文件夹时返回 null */
    public String primaryFolder() {
        return folders.isEmpty() ? null : folders.getFirst();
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

    /** 兼容旧调用方：布尔预设映射为工作区可写或完全访问 */
    public Project withSecurityPreset(String newPermissionMode, Boolean newSandboxEnabled, Instant now) {
        SandboxMode mode = newSandboxEnabled == null ? null
            : newSandboxEnabled ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        return withSecurityPreset(newPermissionMode, mode, now);
    }

    /** 兼容旧调用方：null 表示继承；仅完全访问视为未启用沙箱 */
    public Boolean sandboxEnabled() {
        return sandboxMode == null ? null : sandboxMode.sandboxed();
    }

    /** 去空、去重并保持用户给定的目录顺序 */
    private static List<String> normalize(List<String> folders) {
        if (folders == null || folders.isEmpty()) {
            return List.of();
        }

        // 用 LinkedHashSet 保序去重，确保首个目录始终是用户指定的主工作区
        LinkedHashSet<String> unique = new LinkedHashSet<>();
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
}
