package com.pilot.server.project;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.project.Project;
import com.pilot.kit.util.Checks;
import com.pilot.server.project.ProjectController.AgentsFile;
import com.pilot.server.workspace.ProjectRulesFile;
import com.pilot.server.workspace.WorkspaceService;

/**
 * 项目工作区协作器：负责绑定目录校验、轻量 .git/HEAD 基线读取与项目根目录 AGENTS.md 读写。
 */
class ProjectWorkspaceSupport {

    private static final int MAX_FOLDERS = 12; // 单项目最多绑定的目录数
    private static final int GIT_SEARCH_MAX_DEPTH = 6; // 向上查找 .git 目录的最大层数
    private static final String GIT_REF_PREFIX = "ref: "; // .git/HEAD 符号引用前缀

    private final WorkspaceService workspaces; // 本地工作区目录校验服务

    ProjectWorkspaceSupport(WorkspaceService workspaces) {
        this.workspaces = Checks.isNotNull(workspaces, "workspaces 不能为空");
    }

    /** 校验并去重项目绑定的目录列表；任一目录不合法时拒绝整个请求，避免建出不可用的项目。 */
    List<String> resolveFolders(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Checks.isTrue(raw.size() <= MAX_FOLDERS,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "一个项目最多绑定 " + MAX_FOLDERS + " 个文件夹"));
        List<String> resolved = new ArrayList<>();
        for (String folder : raw) {
            if (folder == null || folder.isBlank()) continue;
            String text = requireDirectoryText(folder);
            if (!resolved.contains(text)) resolved.add(text);
        }
        return List.copyOf(resolved);
    }

    /** 读取仓库当前 HEAD 作为项目基线：直接读 .git/HEAD 与 ref 文件，避免建项目同步请求 fork git 进程。 */
    String readGitHead(String folder) {
        try {
            Path dotGit = findGitDir(Path.of(folder));
            if (dotGit == null) return null;
            String head = Files.readString(dotGit.resolve("HEAD"), StandardCharsets.UTF_8).strip();
            if (!head.startsWith(GIT_REF_PREFIX)) return head.isEmpty() ? null : head;
            Path ref = dotGit.resolve(head.substring(GIT_REF_PREFIX.length()));
            return Files.isRegularFile(ref) ? Files.readString(ref, StandardCharsets.UTF_8).strip() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 项目可能只绑定了仓库里的一个子目录，需要往上找 Git 记录。 */
    private static Path findGitDir(Path start) {
        Path root = start;
        Path dotGit = root.resolve(".git");
        for (int depth = 0; depth < GIT_SEARCH_MAX_DEPTH && !Files.isDirectory(dotGit); depth++) {
            root = root.getParent();
            if (root == null) return null;
            dotGit = root.resolve(".git");
        }
        return Files.isDirectory(dotGit) ? dotGit : null;
    }

    /** 读取指定根目录下的 AGENTS.md 预览内容；文件不存在时返回空文本。 */
    AgentsFile readAgents(String folder) {
        Path file = agentsFile(folder);
        try {
            var preview = ProjectRulesFile.read(file);
            return new AgentsFile(file.getParent().toString(), preview.text(), preview.truncated(),
                ProjectRulesFile.MAX_CHARS);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "读不了 AGENTS.md：" + e.getMessage());
        }
    }

    /** 写入项目根目录的 AGENTS.md；空白内容视为删除，拒绝写入符号链接或超长文本。 */
    void writeAgents(String folder, String text) {
        Path file = agentsFile(folder);
        Checks.isTrue(!Files.isSymbolicLink(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "AGENTS.md 是符号链接，请在仓库里直接改"));
        String body = text == null ? "" : text.replace("\r\n", "\n");
        // 提交空白内容表示移除约定，不是保留一个空文件。
        if (body.strip().isEmpty()) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "删不掉 AGENTS.md：" + e.getMessage());
            }
            return;
        }
        // 页面保存的上限和模型读取的上限一致，不能让用户写了却不生效。
        Checks.isTrue(body.length() <= ProjectRulesFile.MAX_CHARS,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "AGENTS.md 最多 " + ProjectRulesFile.MAX_CHARS + " 字，这和模型读到的上限一致"));
        try {
            Files.writeString(file, body, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "写不了 AGENTS.md：" + e.getMessage());
        }
    }

    /** 获取项目绑定的第一个主目录；未绑定任何目录时返回 400。 */
    String requirePrimaryFolder(Project project) {
        Checks.isTrue(!project.folders().isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目还没有文件夹"));
        return project.folders().get(0);
    }

    private String requireDirectoryText(String folder) {
        try {
            return workspaces.requireDirectory(folder).toString();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 先确认项目绑定目录可访问，再在这个目录下定位主约定文件。 */
    private Path agentsFile(String folder) {
        try {
            return ProjectRulesFile.path(workspaces.requireDirectory(folder));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }
}
