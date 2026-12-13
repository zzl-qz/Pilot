package com.pilot.core.project;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.pilot.core.exec.SandboxMode;

/** 项目存储端口。 */
public interface ProjectRepository {

    Project create(String id, String name, List<String> folders, String baseCommit, Instant now);

    /** 兼容调用：不记录基线。 */
    default Project create(String id, String name, List<String> folders, Instant now) {
        return create(id, name, folders, null, now);
    }

    Optional<Project> find(String id);

    /** 按更新时间倒序返回全部项目。 */
    List<Project> list();

    boolean rename(String id, String name, Instant now);

    /** 整体替换绑定文件夹列表。 */
    boolean updateFolders(String id, List<String> folders, Instant now);

    /** 更新项目级默认安全预设（权限档位 / 沙箱模式，null 表示继承全局）。 */
    default boolean updateSecurityPreset(String id, String permissionMode, SandboxMode sandboxMode, Instant now) {
        return false;
    }

    /** 兼容旧调用方：布尔预设映射成工作区可写 / 完全访问。 */
    default boolean updateSecurityPreset(String id, String permissionMode, Boolean sandboxEnabled, Instant now) {
        SandboxMode mode = sandboxEnabled == null ? null
            : sandboxEnabled ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        return updateSecurityPreset(id, permissionMode, mode, now);
    }

    /** 删除项目记录；项目下的对话由调用方决定是否级联删除。 */
    boolean delete(String id);
}
