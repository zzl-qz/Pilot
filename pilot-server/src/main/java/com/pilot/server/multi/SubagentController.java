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

import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 单会话子代理查询与控制接口：查看持久化子代理列表、子会话历史与 Worktree Diff、
 * 中止运行中子代理、实时纠偏，以及合入或丢弃独立 Worktree 分支。
 */
@RestController
@RequestMapping("/api/sessions/{id}/subagents")
public class SubagentController {

    private final SessionService sessions; // 会话存在性校验服务
    private final SubagentService subagents; // 子代理查询与编排服务

    public SubagentController(SessionService sessions, SubagentService subagents) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.subagents = Checks.isNotNull(subagents, "subagents 不能为空");
    }

    @GetMapping
    public List<SubagentService.SubagentSummary> list(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return subagents.list(id);
    }

    /** 先确认父会话存在，再在它名下找子代理，避免跨会话取到别人的记录。 */
    @GetMapping("/{agentId}")
    public SubagentService.SubagentDetail detail(@PathVariable String id, @PathVariable String agentId,
        @RequestParam(value = "full", defaultValue = "false") boolean full) {
        SessionLookup.require(sessions, id);
        return Checks.isNotNull(subagents.detail(id, agentId, full).orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有找到子代理：" + agentId));
    }

    /** 明确传入同意或拒绝才处理这次工具审批，漏传决定时让调用方补齐。 */
    @PostMapping("/{agentId}/approvals/{callId}")
    public SubagentApprovalResponse resolveApproval(@PathVariable String id, @PathVariable String agentId,
        @PathVariable String callId, @RequestBody(required = false) SubagentApprovalRequest request) {
        SessionLookup.require(sessions, id);
        Checks.isTrue(request != null && request.approved() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "body with approved=true/false is required"));
        boolean approved = Boolean.TRUE.equals(request.approved());
        try {
            SubagentService.ApprovalResolution result =
                subagents.resolveApproval(id, agentId, callId, approved, request.reason());
            return new SubagentApprovalResponse(agentId, result.callId(), approved, result.resolved(), result.agent());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    /** 关闭后重新读取状态，便于界面显示任务停下后还留下了哪些改动。 */
    @PostMapping("/{agentId}/cancel")
    public CancelResponse cancel(@PathVariable String id, @PathVariable String agentId,
        @RequestParam(value = "discardWorktree", defaultValue = "false") boolean discardWorktree) {
        SessionLookup.require(sessions, id);
        String message = subagents.closeAgent(id, agentId, discardWorktree).text();
        Checks.isTrue(!message.startsWith("ERROR:"),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, message.substring("ERROR:".length()).strip()));
        SubagentService.SubagentSummary summary =
            subagents.detail(id, agentId).map(SubagentService.SubagentDetail::agent).orElse(null);
        return new CancelResponse(agentId, message, summary);
    }

    /** 合入时带上预览版本，改动有变化或存在未允许的冲突时通知前端重新确认。 */
    @PostMapping("/{agentId}/merge")
    public SubagentService.MergeResult merge(@PathVariable String id, @PathVariable String agentId,
        @RequestBody(required = false) MergeRequest request) {
        SessionLookup.require(sessions, id);
        boolean allowConflicts = request != null && Boolean.TRUE.equals(request.allowConflicts());
        // 无冲突合入后默认删除临时 pilot/wt_* 分支，显式传 false 时保留分支供推送或提 PR
        boolean deleteBranch =
            request == null || request.deleteBranch() == null || Boolean.TRUE.equals(request.deleteBranch());
        try {
            return subagents.mergeWorktree(id, agentId, allowConflicts, deleteBranch, null,
                request == null ? null : request.expectedRevision(), null);
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    /** 丢弃前由服务检查能否清理，前端可以区分找不到任务和暂时无法删除。 */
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

    /** 这里仅给运行中的任务补充要求，任务已停止时直接提示投递失败。 */
    @PostMapping("/{agentId}/message")
    public SteerResponse message(@PathVariable String id, @PathVariable String agentId,
        @RequestBody(required = false) SteerRequest request) {
        SessionLookup.require(sessions, id);
        String text = Checks.isNotBlank(request == null ? null : request.message(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "message 不能为空"));
        boolean delivered = subagents.steerLiveAgent(id, agentId, text);
        Checks.isTrue(delivered,
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "子代理 " + agentId + " 当前未在运行，无法投递实时纠偏消息"));
        return new SteerResponse(agentId, true, "已投递实时纠偏消息，将在下一步生效");
    }

    /** 未启用消息板时返回空列表，让会话详情仍能正常展示。 */
    @GetMapping("/swarm")
    public SwarmBoardService.BoardSnapshot swarmBoard(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        SwarmBoardService board = subagents.swarmBoard();
        return board == null ? new SwarmBoardService.BoardSnapshot(id, List.of(), List.of()) : board.snapshot(id);
    }

    /** 用户从界面发出的消息统一署名为 user，消息板没启用时明确报错。 */
    @PostMapping("/swarm/messages")
    public SwarmBoardService.SwarmMessage postSwarmMessage(@PathVariable String id,
        @RequestBody(required = false) SwarmPostRequest request) {
        SessionLookup.require(sessions, id);
        SwarmBoardService board = Checks.isNotNull(subagents.swarmBoard(),
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "蜂群消息板未启用"));
        String content = Checks.isNotBlank(request == null ? null : request.content(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content 不能为空"));
        return board.post(id, "user", request.topic(), content);
    }

    public record MergeRequest(Boolean allowConflicts, Boolean deleteBranch, String expectedRevision) {
    }

    public record SteerRequest(String message) {
    }

    public record SteerResponse(String agentId, boolean delivered, String message) {
    }

    public record SwarmPostRequest(String content, String topic) {
    }

    public record CancelResponse(String agentId, String message, SubagentService.SubagentSummary agent) {
    }

    public record SubagentApprovalRequest(Boolean approved, String reason) {
        public SubagentApprovalRequest(Boolean approved) {
            this(approved, null);
        }
    }

    public record SubagentApprovalResponse(String agentId, String callId, boolean approved, boolean resolved,
        SubagentService.SubagentSummary agent) {
    }
}
