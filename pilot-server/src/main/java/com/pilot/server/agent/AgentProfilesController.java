package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.multi.profile.AgentProfileCatalog;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 列表里能看到不同来源的代理，编辑和删除只针对用户目录里的那一份。
 */
@RestController
@RequestMapping("/api/agents")
public class AgentProfilesController {

    private static final String SOURCE_PROJECT = "project"; // 项目级角色来源标记
    private static final String SOURCE_USER = "user"; // 用户级角色来源标记
    private static final String SOURCE_BUILTIN = "builtin"; // 内置角色来源标记

    private final AgentProfileService profiles; // 子代理角色目录装配服务
    private final SessionService sessions; // 会话工作区查询服务

    public AgentProfilesController(AgentProfileService profiles, SessionService sessions) {
        this.profiles = Checks.isNotNull(profiles, "profiles 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    /** 返回当前会话能用的代理，也告诉编辑器每一份定义来自哪里。 */
    @GetMapping
    public ProfilesResponse list(@RequestParam(name = "sessionId", required = false) String sessionId) {
        String workspace = SessionLookup.workspaceOrNull(sessions, sessionId);
        Path projectRoot = profiles.projectRootFor(workspace);
        Path userRoot = profiles.userRoot();
        boolean rootsOverlap = projectRoot.equals(userRoot);
        // 总表能看到最终生效的定义。再分开查一遍，才能知道同名的用户配置还在不在。
        AgentProfileCatalog all = profiles.catalogFor(workspace);
        AgentProfileCatalog project = AgentProfileCatalog.scan(List.of(projectRoot));
        AgentProfileCatalog user = AgentProfileCatalog.scan(List.of(userRoot));
        List<ProfilePayload> result = all.profiles().values().stream().map(profile -> {
            String source = resolveSource(profile.name(), project, user, rootsOverlap);
            String content = readContent(source, profile.name(), projectRoot, userRoot);
            boolean hasUserOverride = user.find(profile.name()).isPresent();
            return ProfilePayload.of(profile, source, content, hasUserOverride);
        }).sorted(Comparator.comparing(ProfilePayload::name)).toList();
        return new ProfilesResponse(result, all.invalid(), projectRoot.toString(), userRoot.toString());
    }

    /** 在用户目录保存副本，项目里的同名文件保持原样。 */
    @PutMapping("/{name}")
    public ProfilePayload save(@PathVariable String name, @RequestBody(required = false) ProfileRequest request) {
        validateName(name);
        Checks.isTrue(request != null && request.content() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "代理定义不能为空"));
        // 先确认这份 Markdown 能解析，写坏了就不能再用原来的配置了。
        AgentProfile profile = AgentProfileCatalog.parseProfile(name, request.content());
        Path root = profiles.userRoot().toAbsolutePath().normalize();
        Path target = resolveProfileFile(root, name);
        try {
            Files.createDirectories(root);
            // 即使文件名合法，链接也可能指到目录外。
            Checks.isTrue(!Files.isSymbolicLink(target),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不允许覆盖符号链接代理"));
            Files.writeString(target, request.content(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存用户级代理失败", e);
        }
        return ProfilePayload.of(profile, SOURCE_USER, request.content(), true);
    }

    /** 只删用户这一份，删掉后同名的内置定义还能显示。 */
    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name) {
        validateName(name);
        Path root = profiles.userRoot().toAbsolutePath().normalize();
        Path target = resolveProfileFile(root, name);
        try {
            Checks.isTrue(!Files.isSymbolicLink(target),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不允许删除符号链接代理"));
            boolean deleted = Files.deleteIfExists(target);
            Checks.isTrue(deleted, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "用户级代理不存在：" + name));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "删除用户级代理失败", e);
        }
        return ResponseEntity.noContent().build();
    }

    /** 两个目录重合时按用户配置显示，编辑和删除才能找到同一份文件。 */
    private static String resolveSource(String name, AgentProfileCatalog project, AgentProfileCatalog user,
        boolean rootsOverlap) {
        if (!rootsOverlap && project.find(name).isPresent()) {
            return SOURCE_PROJECT;
        }
        if (user.find(name).isPresent()) {
            return SOURCE_USER;
        }
        return SOURCE_BUILTIN;
    }

    private static String readContent(String source, String name, Path projectRoot, Path userRoot) {
        if (SOURCE_PROJECT.equals(source)) {
            return readMarkdown(projectRoot, name);
        }
        if (SOURCE_USER.equals(source)) {
            return readMarkdown(userRoot, name);
        }
        return AgentProfileCatalog.readBuiltinContent(name);
    }

    /** 单个代理的原文读不到时，列表里仍然能看到其他代理。 */
    private static String readMarkdown(Path root, String name) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path target = normalizedRoot.resolve(name + ".md").normalize();
        // 只读这个目录下一层的普通文件，既不跟链接也不往上找。
        if (!normalizedRoot.equals(target.getParent())) {
            return "";
        }
        try {
            if (Files.isRegularFile(target) && !Files.isSymbolicLink(target)) {
                return Files.readString(target, StandardCharsets.UTF_8);
            }
            return "";
        } catch (IOException e) {
            return "";
        }
    }

    /** 规范化以后再看父目录，防止名称把写入位置带到别处。 */
    private static Path resolveProfileFile(Path normalizedRoot, String name) {
        Path target = normalizedRoot.resolve(name + ".md").normalize();
        Checks.isTrue(normalizedRoot.equals(target.getParent()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "代理名称无效"));
        return target;
    }

    private static void validateName(String name) {
        Checks.isTrue(name != null && AgentProfileCatalog.VALID_NAME.matcher(name).matches(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "代理名称必须匹配 ^[a-z][a-z0-9-]{0,63}$"));
    }

    public record ProfileRequest(String content) {
    }

    public record ProfilesResponse(List<ProfilePayload> available, List<AgentProfileCatalog.AgentProblem> invalid,
        String projectRoot, String userRoot) {
    }

    public record ProfilePayload(String name, String description, List<String> tools, List<String> files,
        List<String> denyFiles, List<String> commands, List<String> denyCommands, boolean writable, String model,
        String isolation, int maxSteps, String source, String content, boolean hasUserOverride) {
        static ProfilePayload of(AgentProfile p, String source, String content, boolean hasUserOverride) {
            return new ProfilePayload(p.name(), p.description(), p.tools(), p.files(), p.denyFiles(), p.commands(),
                p.denyCommands(), p.writable(), p.model(), p.isolation(), p.maxSteps(), source, content,
                hasUserOverride);
        }
    }
}
