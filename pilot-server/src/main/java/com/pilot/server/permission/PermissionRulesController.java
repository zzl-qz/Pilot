package com.pilot.server.permission;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.permission.PermissionTier;
import com.pilot.kit.util.Checks;
import com.pilot.server.workspace.WorkspaceService;

/**
 * 工作区权限规则的读写入口：
 * <ul>
 *   <li>{@code deny} 与 {@code ask} 写入工作区 {@code .pilot/settings.json}；</li>
 *   <li>{@code allow} 写入用户侧受信任的 {@code ~/.pilot/workspace-allow.json}（按工作区路径隔离），
 *       既保证用户点击「始终允许」或设置保存后立即在当轮生效，又阻止不可信 Git 仓库通过 {@code .pilot/settings.json} 偷渡放行规则；</li>
 *   <li>{@code POST /api/permission-rules/allow-session} 写入会话级内存临时允许，随会话结束自动失效；</li>
 *   <li>所有放行入口均禁止将 {@link PermissionTier#OUT_OF_SANDBOX_IRREVERSIBLE} 写入自动放行记忆。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/permission-rules")
public class PermissionRulesController {
    private final WorkspaceService workspaces;
    private final Supplier<Path> userConfigDir;
    private final SessionPermissionMemory sessionMemory;

    @Autowired
    public PermissionRulesController(WorkspaceService workspaces, SessionPermissionMemory sessionMemory) {
        this(workspaces, PermissionRuleStore::userConfigDir, sessionMemory);
    }

    PermissionRulesController(WorkspaceService workspaces, Supplier<Path> userConfigDir) {
        this(workspaces, userConfigDir, new SessionPermissionMemory());
    }

    PermissionRulesController(WorkspaceService workspaces, Supplier<Path> userConfigDir,
        SessionPermissionMemory sessionMemory) {
        this.workspaces = workspaces;
        this.userConfigDir = userConfigDir;
        this.sessionMemory = sessionMemory == null ? new SessionPermissionMemory() : sessionMemory;
    }

    @GetMapping
    public RulesResponse get(@RequestParam("workspace") String workspace) {
        try {
            return current(workspaces.requireDirectory(workspace));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @PutMapping
    public RulesResponse update(@RequestBody(required = false) RulesRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        Path workspace;
        try {
            workspace = workspaces.requireDirectory(request.workspace());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        if (request.allow() != null) {
            for (String rule : request.allow()) {
                validatePersistentAllowRule(rule);
            }
        }
        Path userDir = userConfigDir.get();
        try {
            PermissionRuleStore.saveWorkspaceDenyAsk(workspace, request.deny(), request.ask());
            PermissionRuleStore.saveTrustedWorkspaceAllow(userDir, workspace, request.allow());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入权限规则失败：" + e.getMessage());
        }
        return current(workspace);
    }

    /** 原子追加单条受信任放行规则，供审批卡片「本工作区始终允许」调用，禁止将不可逆操作写入永久放行。 */
    @PostMapping("/allow")
    public RulesResponse appendAllow(@RequestBody(required = false) AppendAllowRequest request) {
        Checks.isTrue(request != null && request.rule() != null && !request.rule().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "规则不能为空"));
        validatePersistentAllowRule(request.rule());
        Path workspace;
        try {
            workspace = workspaces.requireDirectory(request.workspace());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        Path userDir = userConfigDir.get();
        try {
            PermissionRuleStore.appendTrustedWorkspaceAllow(userDir, workspace, request.rule());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "写入放行规则失败：" + e.getMessage());
        }
        return current(workspace);
    }

    /** 仅在当前会话内存中临时允许某工具/命令前缀/目录；随会话结束清理，禁止记录不可逆操作。 */
    @PostMapping("/allow-session")
    public SessionAllowResponse allowForSession(@RequestBody(required = false) SessionAllowRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        Checks.isTrue(request.sessionId() != null && !request.sessionId().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sessionId 不能为空"));
        Checks.isTrue(request.tool() != null && !request.tool().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "tool 不能为空"));
        String remembered;
        try {
            remembered = sessionMemory.remember(request.sessionId(), request.tool(), request.pattern());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        String cleanSessionId = request.sessionId().strip();
        return new SessionAllowResponse(cleanSessionId, remembered, sessionMemory.list(cleanSessionId));
    }

    private static void validatePersistentAllowRule(String rawRule) {
        if (rawRule == null || rawRule.isBlank()) {
            return;
        }
        PermissionTier tier = PermissionTier.classifyRule(rawRule);
        if (!tier.allowsBatchOrAutoAllow()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "沙箱外不可逆操作（" + tier.label() + "）禁止写入永久放行规则：" + rawRule.strip());
        }
    }

    private RulesResponse current(Path workspace) {
        Path userDir = userConfigDir.get();
        PermissionRules rules = PermissionRuleStore.loadEffectiveWorkspaceView(userDir, workspace);
        PermissionRules inherited = PermissionRuleStore.loadUser(userDir);
        Path allowFile = PermissionRuleStore.workspaceAllowFile(userDir);
        return new RulesResponse(workspace.toString(), PermissionRuleStore.workspaceFile(workspace).toString(),
            allowFile == null ? "" : allowFile.toString(), rules.allowRules(), rules.denyRules(), rules.askRules(),
            rules.loadIssues(),
            new InheritedRules(inherited.allowRules(), inherited.denyRules(), inherited.askRules()));
    }

    /**
     * @param file       工作区规则文件路径（存放 deny / ask）
     * @param allowFile  用户侧受信任的工作区放行规则文件路径（存放 allow）
     * @param loadIssues 读取时遇到的问题（含工作区不可信 allow 警告）；非空时界面展示
     * @param inherited  用户级（{@code ~/.pilot/settings.json}）已生效的全局规则，只读展示
     */
    public record RulesResponse(String workspace, String file, String allowFile, List<String> allow, List<String> deny,
        List<String> ask, List<String> loadIssues, InheritedRules inherited) {
    }

    public record InheritedRules(List<String> allow, List<String> deny, List<String> ask) {
    }

    public record RulesRequest(String workspace, List<String> allow, List<String> deny, List<String> ask) {
    }

    public record AppendAllowRequest(String workspace, String rule) {
    }

    public record SessionAllowRequest(String sessionId, String tool, String pattern) {
    }

    public record SessionAllowResponse(String sessionId, String rule, List<String> rules) {
    }
}
