package com.pilot.core.coordination;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 协调范围解析器：统一将会话或目录入口换算为只读的 ProjectCoordinationScope，
 * 供聚合查询、冲突检测与事件订阅共享同一套工作区边界判定
 */
@Slf4j
public class CoordinationScopeResolver {

    private final ProjectRepository projects; // 项目仓储（只读查询）
    private final boolean caseInsensitive; // 路径比较是否忽略大小写

    /** 按当前操作系统默认大小写语义构造范围解析器 */
    public CoordinationScopeResolver(ProjectRepository projects) {
        this(projects, ProjectCoordinationScope.windowsFileSystem());
    }

    /** 显式指定路径大小写语义的构造器，方便单测模拟 Windows/POSIX 行为 */
    public CoordinationScopeResolver(ProjectRepository projects, boolean caseInsensitive) {
        this.projects = projects;
        this.caseInsensitive = caseInsensitive;
    }

    /**
     * 解析单个会话的协调范围：主工作区与所属项目绑定的全部文件夹；项目已被删除时保留项目标识以维持隔离
     */
    public ProjectCoordinationScope resolve(Session session) {
        // 先把会话自己的主工作区放进候选目录，个人无项目会话直接按这个单目录返回
        Checks.isNotNull(session, "session 不能为空");
        List<Path> folders = new ArrayList<>();
        addPath(folders, session.workspace());

        String projectId = session.projectId();
        if (projectId == null) {
            return ProjectCoordinationScope.of(null, folders, caseInsensitive);
        }

        // 挂在项目下的会话要把项目绑定的全部文件夹一并纳入；项目已被删时仍保留 projectId 维持隔离
        Project project = projects.find(projectId).orElse(null);
        if (project == null) {
            return ProjectCoordinationScope.of(projectId, folders, caseInsensitive);
        }
        project.folders().forEach(folder -> addPath(folders, folder));
        return ProjectCoordinationScope.of(project.id(), folders, caseInsensitive);
    }

    /**
     * 以目录为入口解析协调范围：优先匹配主工作区落在该目录的会话，其次匹配绑定该目录的项目
     */
    public ProjectCoordinationScope scopeForWorkspace(String workspace, List<Session> sessions) {
        // 先把入口目录归一化成规范比较键，兼容符号链接与大小写差异
        String cleanWorkspace = Checks.isNotBlank(workspace, "workspace 不能为空");
        Path target = toPath(cleanWorkspace);
        String targetKey = ProjectCoordinationScope.directoryKey(ProjectCoordinationScope.canonical(target),
            caseInsensitive);

        // 优先复用主工作区正好落在该目录的已有会话，这样可以沿用它挂接的项目范围
        for (Session session : sessions) {
            if (sameDirectory(session.workspace(), targetKey)) {
                return resolve(session);
            }
        }

        // 没有对应会话时再查绑定了该目录的项目；实在都找不到就退化为无项目单目录范围
        for (Project project : projects.list()) {
            if (project.folders().stream().anyMatch(folder -> sameDirectory(folder, targetKey))) {
                List<Path> folders = new ArrayList<>();
                project.folders().forEach(folder -> addPath(folders, folder));
                return ProjectCoordinationScope.of(project.id(), folders, caseInsensitive);
            }
        }
        return ProjectCoordinationScope.of(null, List.of(target), caseInsensitive);
    }

    /** 判断候选目录字符串归一化后是否与目标目录键一致 */
    private boolean sameDirectory(String candidate, String targetKey) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        Path path = toPath(candidate.strip());
        return ProjectCoordinationScope.directoryKey(ProjectCoordinationScope.canonical(path), caseInsensitive)
            .equals(targetKey);
    }

    /** 容错解析并追加一个目录路径；个别历史脏路径解析失败只记 debug 日志，不中断其余目录 */
    private void addPath(List<Path> folders, String folder) {
        if (folder == null || folder.isBlank()) {
            return;
        }
        String text = folder.strip();
        try {
            folders.add(toPath(text));
        } catch (InvalidPathException e) {
            log.debug("跳过无法解析的项目目录 {}：{}", text, e.getMessage());
        }
    }

    private Path toPath(String text) {
        return Path.of(text);
    }
}
