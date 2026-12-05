package com.pilot.server.multi;

import java.util.List;
import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;

/**
 * 单会话子代理查询与控制接口：查看持久化的子代理列表、子会话完整历史与 Worktree Diff、
 * 中止运行中的子代理、以及三方合入或丢弃独立 Worktree 分支。
 */
@RestController
@RequestMapping("/api/sessions/{id}/subagents")
@RequiredArgsConstructor
public class SubagentController {
    private final SessionService sessions;
    private final SubagentService subagents;

    @GetMapping
    public List<SubagentService.SubagentSummary> list(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return subagents.list(id);
    }

    @GetMapping("/{agentId}")
    public SubagentService.SubagentDetail detail(@PathVariable String id, @PathVariable String agentId) {
        SessionLookup.require(sessions, id);
        return Checks.isNotNull(subagents.detail(id, agentId).orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有找到子代理：" + agentId));
    }

    @PostMapping("/{agentId}/cancel")
    public CancelResponse cancel(@PathVariable String id, @PathVariable String agentId,
        @RequestParam(value = "discardWorktree", defaultValue = "false") boolean discardWorktree) {
        SessionLookup.require(sessions, id);
        String message = subagents.closeAgent(id, agentId, discardWorktree).text();
        Checks.isTrue(!(message.startsWith("ERROR:")),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, message.substring("ERROR:".length()).strip()));
        SubagentService.SubagentSummary summary =
            subagents.detail(id, agentId).map(SubagentService.SubagentDetail::agent).orElse(null);
        return new CancelResponse(agentId, message, summary);
    }

    @PostMapping("/{agentId}/merge")
    public SubagentService.MergeResult merge(@PathVariable String id, @PathVariable String agentId,
        @RequestBody(required = false) MergeRequest request) {
        SessionLookup.require(sessions, id);
        boolean allowConflicts = request != null && Boolean.TRUE.equals(request.allowConflicts());
        // 无冲突合入后默认删除多余的临时 pilot/wt_* 分支（显式传 false 可保留分支用于推送/提 PR）
        boolean deleteBranch =
            request == null || request.deleteBranch() == null || Boolean.TRUE.equals(request.deleteBranch());
        try {
            return subagents.mergeWorktree(id, agentId, allowConflicts, deleteBranch);
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @PostMapping("/{agentId}/discard")
    public SubagentService.SubagentSummary discard(@PathVariable String id, @PathVariable String agentId) {
        SessionLookup.require(sessions, id);
        try {
            return subagents.discardWorktree(id, agentId);
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    public record MergeRequest(Boolean allowConflicts, Boolean deleteBranch) {
    }

    public record CancelResponse(String agentId, String message, SubagentService.SubagentSummary agent) {
    }
}
