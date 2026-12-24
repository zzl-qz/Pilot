package com.pilot.server.skill;

import java.util.List;
import java.util.Locale;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillProblem;
import com.pilot.core.skill.SkillSource;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 技能目录查询与管理 HTTP 接口：提供清单浏览、详情查看、启停/置顶切换、卸载及来源预览安装。
 */
@RestController
@RequestMapping("/api/skills")
public class SkillsController {

    private final SkillService skills; // 技能目录扫描与偏好管理服务
    private final SkillInstallService installer; // 技能来源预览与安装服务
    private final SessionService sessions; // 会话查询服务（解析工作区）

    public SkillsController(SkillService skills, SkillInstallService installer, SessionService sessions) {
        this.skills = Checks.isNotNull(skills, "skills 不能为空");
        this.installer = Checks.isNotNull(installer, "installer 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    /** 按会话工作区列出全部技能（含已禁用项与校验失败列表）及项目/用户安装根目录。 */
    @GetMapping
    public SkillsResponse list(@RequestParam(name = "sessionId", required = false) String sessionId) {
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        var catalog = skills.rawCatalogFor(workspace);
        var prefs = skills.preferences();
        List<SkillPayload> available = catalog.list().stream().map(
            manifest -> SkillPayload.of(manifest, skills.isEnabled(manifest, prefs), skills.isEager(manifest, prefs)))
            .toList();
        return new SkillsResponse(available, catalog.invalid(), skills.projectRootFor(workspace).toString(),
            skills.userRootOf().toString());
    }

    /** 查看单个技能的正文与附属文件清单（含已禁用技能，供设置页预览）。 */
    @GetMapping("/detail")
    public SkillDetailResponse detail(@RequestParam(name = "name", required = false) String name,
        @RequestParam(name = "sessionId", required = false) String sessionId) {
        String trimmed =
            Checks.isNotBlank(name, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "技能名不能为空"));
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        Skill skill = skills.rawCatalogFor(workspace).find(trimmed)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到技能：" + trimmed));
        SkillManifest manifest = skill.manifest();
        var prefs = skills.preferences();
        return new SkillDetailResponse(manifest.name(), manifest.description(), manifest.command(),
            manifest.source().name().toLowerCase(Locale.ROOT), directoryOf(manifest), skills.isEnabled(manifest, prefs),
            skills.isEager(manifest, prefs), skill.body(), skill.files());
    }

    /** 更新技能启用状态与内置技能常驻预加载状态；非内置技能自动忽略 eager。 */
    @PutMapping("/state")
    public SkillsResponse updateState(@RequestBody(required = false) SkillStateRequest request) {
        String trimmed = Checks.isNotBlank(request == null ? null : request.name(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "技能名不能为空"));
        String workspace = SessionLookup.workspaceOrNull(sessions, request.sessionId());
        Skill skill = skills.rawCatalogFor(workspace).find(trimmed)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到技能：" + trimmed));
        Boolean effectiveEager = skill.manifest().source() == SkillSource.BUILTIN ? request.eager() : null;
        skills.skillState(skill.manifest().name(), request.enabled(), effectiveEager);
        return list(request.sessionId());
    }

    /** 卸载 project 或 user 来源技能目录；内置技能不可卸载，应通过 state 接口禁用。 */
    @DeleteMapping
    public DeleteResponse delete(@RequestParam(name = "name", required = false) String name,
        @RequestParam(name = "source", required = false) String source,
        @RequestParam(name = "sessionId", required = false) String sessionId) {
        String trimmedName =
            Checks.isNotBlank(name, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "技能名不能为空"));
        // 项目和用户目录可能有同名技能，先确定要卸载的是哪一份。
        String normalizedSource = source == null ? "" : source.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue("project".equals(normalizedSource) || "user".equals(normalizedSource),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅支持卸载 project 或 user 来源的技能（内置技能不可卸载，可改为禁用）"));
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        boolean deleted;
        try {
            deleted = skills.uninstall(workspace, trimmedName, normalizedSource);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        // 目录里已经没有这份技能时明确返回未找到，不能显示卸载成功。
        Checks.isTrue(deleted, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到可卸载的技能：" + trimmedName));
        return new DeleteResponse(trimmedName, normalizedSource, true);
    }

    /** 预览安装来源并暂存候选技能，返回 10 分钟内可用于 install 的 token。 */
    @PostMapping("/preview")
    public ResponseEntity<PreviewResponse> preview(@RequestBody(required = false) PreviewRequest request) {
        var preview = installer.preview(request == null ? null : request.source(),
            SessionLookup.workspaceOrNull(sessions, request == null ? null : request.sessionId()),
            request == null ? null : request.ref(), request == null ? null : request.path());
        return ResponseEntity.ok(new PreviewResponse(preview.token(), preview.kind(), preview.message(),
            preview.candidates().stream().map(candidate -> new CandidatePayload(candidate.name(),
                candidate.description(), candidate.command(), candidate.valid(), candidate.reason())).toList()));
    }

    /** 安装预览中选中的技能，逐技能返回 installed / conflict / invalid / error 结果。 */
    @PostMapping("/install")
    public ResponseEntity<InstallResponse> install(@RequestBody(required = false) InstallRequest request) {
        Checks.isTrue(request != null && request.skills() != null && !request.skills().isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择要安装的技能"));
        Checks.isTrue("project".equals(request.target()) || "user".equals(request.target()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "target 只能是 project 或 user"));
        boolean project = "project".equals(request.target());
        var result = installer.install(request.token(), request.skills(), project,
            SessionLookup.workspaceOrNull(sessions, request.sessionId()), Boolean.TRUE.equals(request.overwrite()));
        return ResponseEntity.ok(new InstallResponse(result.results().stream()
            .map(outcome -> new OutcomePayload(outcome.name(), outcome.status(), outcome.reason())).toList()));
    }

    private static String directoryOf(SkillManifest manifest) {
        return manifest.source() == SkillSource.BUILTIN ? "builtin/" + manifest.name()
            : manifest.directory().toString();
    }

    public record SkillPayload(String name, String description, String command, String argumentHint,
        List<String> allowedTools, String source, String directory, boolean enabled, boolean eager) {
        static SkillPayload of(SkillManifest manifest, boolean enabled, boolean eager) {
            return new SkillPayload(manifest.name(), manifest.description(), manifest.command(),
                manifest.argumentHint(), manifest.allowedTools(), manifest.source().name().toLowerCase(Locale.ROOT),
                directoryOf(manifest), enabled, eager);
        }
    }

    public record SkillsResponse(List<SkillPayload> available, List<SkillProblem> invalid, String projectRoot,
        String userRoot) {
    }

    public record SkillDetailResponse(String name, String description, String command, String source, String directory,
        boolean enabled, boolean eager, String body, List<String> files) {
    }

    public record SkillStateRequest(String name, Boolean enabled, Boolean eager, String sessionId) {
    }

    public record DeleteResponse(String name, String source, boolean deleted) {
    }

    public record PreviewRequest(String source, String sessionId, String ref, String path) {
        public PreviewRequest(String source, String sessionId) {
            this(source, sessionId, null, null);
        }
    }

    public record PreviewResponse(String token, String kind, String message, List<CandidatePayload> candidates) {
    }

    public record CandidatePayload(String name, String description, String command, boolean valid, String reason) {
    }

    public record InstallRequest(String token, List<String> skills, String target, String sessionId,
        Boolean overwrite) {
    }

    public record OutcomePayload(String name, String status, String reason) {
    }

    public record InstallResponse(List<OutcomePayload> results) {
    }
}
