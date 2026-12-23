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

    public CoordinationScopeResolver(ProjectRepository projects) {
        this(projects, ProjectCoordinationScope.windowsFileSystem());
    }

    public CoordinationScopeResolver(ProjectRepository projects, boolean caseInsensitive) {
        this.projects = projects;
        this.caseInsensitive = caseInsensitive;
    }

    /**
     * 解析单个会话的协调范围：主工作区与所属项目绑定的全部文件夹；项目已被删除时保留项目标识以维持隔离
     */
    public ProjectCoordinationScope resolve(Session session) {
        Checks.isNotNull(session, "session 不能为空");
        List<Path> folders = new ArrayList<>();
        addPath(folders, session.workspace());

        String projectId = session.projectId();
        if (projectId == null) {
            return ProjectCoordinationScope.of(null, folders, caseInsensitive);
        }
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
        String cleanWorkspace = Checks.isNotBlank(workspace, "workspace 不能为空");
        Path target = toPath(cleanWorkspace);
        String targetKey = ProjectCoordinationScope.directoryKey(ProjectCoordinationScope.canonical(target),
            caseInsensitive);

        for (Session session : sessions) {
            if (sameDirectory(session.workspace(), targetKey)) {
                return resolve(session);
            }
        }
        for (Project project : projects.list()) {
            if (project.folders().stream().anyMatch(folder -> sameDirectory(folder, targetKey))) {
                List<Path> folders = new ArrayList<>();
                project.folders().forEach(folder -> addPath(folders, folder));
                return ProjectCoordinationScope.of(project.id(), folders, caseInsensitive);
            }
        }
        return ProjectCoordinationScope.of(null, List.of(target), caseInsensitive);
    }

    private boolean sameDirectory(String candidate, String targetKey) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        Path path = toPath(candidate.strip());
        return ProjectCoordinationScope.directoryKey(ProjectCoordinationScope.canonical(path), caseInsensitive)
            .equals(targetKey);
    }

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
