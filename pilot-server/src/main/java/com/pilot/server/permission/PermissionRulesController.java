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
 * 工作区权限规则读写接口：deny/ask 写入工作区 .pilot/settings.json，allow 隔离写入用户侧受信任的
 * ~/.pilot/workspace-allow.json，并支持会话级内存临时允许；所有放行入口均禁止记录沙箱外不可逆操作。
 */
@RestController
@RequestMapping("/api/permission-rules")
public class PermissionRulesController {

    private final WorkspaceService workspaces; // 工作区目录校验与定位服务
    private final Supplier<Path> userConfigDir; // 用户级配置目录提供者（支持测试注入）
    private final SessionPermissionMemory sessionMemory; // 会话级临时允许内存存储

    @Autowired
    public PermissionRulesController(WorkspaceService workspaces, SessionPermissionMemory sessionMemory) {
        this(workspaces, PermissionRuleStore::userConfigDir, sessionMemory);
    }

    PermissionRulesController(WorkspaceService workspaces, Supplier<Path> userConfigDir) {
        this(workspaces, userConfigDir, new SessionPermissionMemory());
    }

    PermissionRulesController(WorkspaceService workspaces, Supplier<Path> userConfigDir,
        SessionPermissionMemory sessionMemory) {
        this.workspaces = Checks.isNotNull(workspaces, "workspaces 不能为空");
        this.userConfigDir = Checks.isNotNull(userConfigDir, "userConfigDir 不能为空");
        this.sessionMemory = sessionMemory == null ? new SessionPermissionMemory() : sessionMemory;
    }

    /** 读取指定工作区当前生效的规则视图及用户级继承规则。 */
    @GetMapping
    public RulesResponse get(@RequestParam("workspace") String workspace) {
        return current(requireWorkspaceDir(workspace));
    }

    /** 全量更新工作区的 deny/ask 与用户侧受信任 allow 规则，并拒绝写入不可逆放行规则。 */
    @PutMapping
    public RulesResponse update(@RequestBody(required = false) RulesRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        Path workspace = requireWorkspaceDir(request.workspace());
        // 先把所有长期放行项检查完，别写到一半才发现有一条不能保存。
        if (request.allow() != null) {
            for (String rule : request.allow()) {
                validatePersistentAllowRule(rule);
            }
        }
        Path userDir = userConfigDir.get();
        try {
            // 拒绝和询问规则跟项目走，允许规则放到用户目录，防止项目自己给自己授权。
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
        Checks.isNotBlank(request == null ? null : request.rule(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "规则不能为空"));
        validatePersistentAllowRule(request.rule());
        Path workspace = requireWorkspaceDir(request.workspace());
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
        String cleanSessionId = Checks.isNotBlank(request.sessionId(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sessionId 不能为空"));
        Checks.isNotBlank(request.tool(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "tool 不能为空"));
        String remembered;
        try {
            remembered = sessionMemory.remember(cleanSessionId, request.tool(), request.pattern());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return new SessionAllowResponse(cleanSessionId, remembered, sessionMemory.list(cleanSessionId));
    }

    private Path requireWorkspaceDir(String rawWorkspace) {
        try {
            return workspaces.requireDirectory(rawWorkspace);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 有些操作每次都要单独确认，不能因为写入规则就永远放行。 */
    private static void validatePersistentAllowRule(String rawRule) {
        if (rawRule == null || rawRule.isBlank()) {
            return;
        }
        PermissionTier tier = PermissionTier.classifyRule(rawRule);
        Checks.isTrue(tier.allowsBatchOrAutoAllow(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "沙箱外不可逆操作（" + tier.label() + "）禁止写入永久放行规则：" + rawRule.strip()));
    }

    /** 把当前工作区的规则和继承自用户的只读规则分开返回，方便页面区分哪些能改。 */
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
     * 工作区权限规则响应载荷（file 存 deny/ask，allowFile 存受信任 allow，inherited 为只读用户级规则）。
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
