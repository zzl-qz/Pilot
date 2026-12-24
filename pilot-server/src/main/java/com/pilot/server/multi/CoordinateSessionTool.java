package com.pilot.server.multi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.pilot.core.coordination.CoordinationClaim;
import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.CoordinationSessionView;
import com.pilot.core.coordination.CoordinationSnapshot;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.message.ToolNames;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * {@code coordinate_session}：跨会话轻量协同、路径认领与有限轮协商工具（全程非阻塞，防死锁环与无限对话）。
 */
@Slf4j
@ToolMeta(name = ToolNames.COORDINATE_SESSION, readOnly = true)
public class CoordinateSessionTool extends BoundTool<CoordinateSessionTool.Args> {

    public record Args(
        @Param(desc = "操作类型：overview 查看并发态势 | claim 认领文件/目录 | release 释放占用 | notify 提醒/协商其他会话 | respond 回应协作请求",
            enumValues = {
                "overview", "claim", "release", "notify", "respond"}) String action,
        @Param(desc = "claim/release 时指定的工作区相对或绝对路径（例如 src/auth 或 src/auth/Login.java）", required = false) String path,
        @Param(desc = "claim 时的占用粒度（默认自动按路径是否目录判定）", required = false, enumValues = {"file", "directory"}) String kind,
        @Param(desc = "release 时可按占用 ID 精准释放", required = false) String claim_id,
        @Param(desc = "notify 时目标并发会话的 sessionId", required = false) String target_session_id,
        @Param(desc = "respond 时要回应的协作请求 ID", required = false) String request_id,
        @Param(desc = "respond 时的决策：accept 同意配合 / decline 暂不让出", required = false,
            enumValues = {"accept", "decline"}) String decision,
        @Param(desc = "notify 或 respond 时附带的简短协作说明", required = false) String message) {
    }

    public static final int MAX_PAIR_NEGOTIATIONS = 3; // 任意一对会话在窗口内允许的最大自动协商次数
    private static final Duration NEGOTIATION_WINDOW = Duration.ofMinutes(5);
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    /** 向目标并发会话投递一条非阻塞实时提醒（目标运行中走 steer，否则返回 false 留在协调列表）。 */
    @FunctionalInterface
    public interface PeerNotifier {
        boolean notifyPeer(String targetSessionId, String message);
    }

    /** 进程级会话对协商频控器（跨工具实例共享，防止多轮反复 ping-pong）。 */
    public static class NegotiationGuard {
        private final ConcurrentMap<String, Deque<Instant>> history = new ConcurrentHashMap<>(); // 会话对 -> 窗口内协商时刻

        /** 两个会话共用同一份次数，轮流发消息也会触发上限。 */
        public boolean tryAcquire(String firstSessionId, String secondSessionId) {
            String key = pairKey(firstSessionId, secondSessionId);
            Instant now = Instant.now();
            Instant cutoff = now.minus(NEGOTIATION_WINDOW);
            Deque<Instant> bucket = history.computeIfAbsent(key, ignored -> new ArrayDeque<>());
            // 先剔除过期记录，再检查并占用一次机会，避免两边同时抢到最后一次。
            synchronized (bucket) {
                while (!bucket.isEmpty() && bucket.peekFirst().isBefore(cutoff)) {
                    bucket.pollFirst();
                }
                if (bucket.size() >= MAX_PAIR_NEGOTIATIONS) {
                    return false;
                }
                bucket.addLast(now);
                return true;
            }
        }

        /** 同一个会话在不同组合里可能排在前面，也可能排在后面，两侧都得查。 */
        public void resetForSession(String sessionId) {
            if (sessionId == null || sessionId.isBlank()) {
                return;
            }
            history.keySet().removeIf(key -> key.startsWith(sessionId + "|") || key.endsWith("|" + sessionId));
        }

        private static String pairKey(String a, String b) {
            return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
        }
    }

    private final SessionCoordinationService coordination; // 跨会话协同与认领服务
    private final WorkspaceOverviewService overview; // 工作区并发与 Worktree 概览服务
    private final SessionService sessions; // 会话元数据查询服务
    private final Path workspaceRoot; // 当前工作区规范化根目录
    private final String sessionId; // 当前所属会话 ID
    private final PeerNotifier notifier; // 非阻塞实时提醒投递器
    private final NegotiationGuard negotiationGuard; // 会话对协商频控器

    public CoordinateSessionTool(SessionCoordinationService coordination, WorkspaceOverviewService overview,
        SessionService sessions, Path workspaceRoot, String sessionId, PeerNotifier notifier,
        NegotiationGuard negotiationGuard) {
        super(Args.class);
        this.coordination = Checks.isNotNull(coordination, "coordination 不能为空");
        this.overview = overview;
        this.sessions = sessions;
        this.workspaceRoot = Checks.isNotNull(workspaceRoot, "workspaceRoot 不能为空").toAbsolutePath().normalize();
        this.sessionId = Checks.isNotNull(sessionId, "sessionId 不能为空");
        this.notifier = notifier == null ? (target, msg) -> false : notifier;
        this.negotiationGuard = negotiationGuard == null ? new NegotiationGuard() : negotiationGuard;
    }

    @Override
    public String description() {
        return PROMPTS.render("tools/coordinate_session", Map.of()).strip();
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 把协作结果直接回给模型，遇到路径占用时告诉它该找谁协商。 */
    @Override
    public ToolResult executeResult(Args args) {
        String action = args == null || args.action() == null ? "" : args.action().strip().toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            return ToolResult.text("ERROR: action 不能为空（可选：overview / claim / release / notify / respond）");
        }
        try {
            // 只查看概览时不用传路径或请求编号，具体参数留给各操作检查。
            return switch (action) {
                case "overview" -> ToolResult.text(renderOverview());
                case "claim" -> ToolResult.text(handleClaim(args));
                case "release" -> ToolResult.text(handleRelease(args));
                case "notify" -> ToolResult.text(handleNotify(args));
                case "respond" -> ToolResult.text(handleRespond(args));
                default -> ToolResult.text("ERROR: 不支持的 action=" + action);
            };
        } catch (CoordinationRefusedException e) {
            return ToolResult.text(formatRefusal(e));
        } catch (RuntimeException e) {
            return ToolResult
                .text("ERROR: 跨会话协作操作失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 把其他会话、各自的分支和正在等回复的请求放在一起，便于动手前避开冲突。 */
    private String renderOverview() {
        CoordinationSnapshot snap = coordination.snapshot(sessionId);
        StringBuilder out = new StringBuilder("同工作区并发会话协同态势：\n");
        appendPeersSection(out, snap.sessions());
        appendWorktreesSection(out);
        appendClaimsSection(out, snap.claims());
        appendOpenRequestsSection(out, snap.requests());
        return out.toString().strip();
    }

    private void appendPeersSection(StringBuilder out, List<CoordinationSessionView> allSessions) {
        // 快照里也有自己，这一栏只需要列出其他会话。
        List<CoordinationSessionView> peers =
            allSessions.stream().filter(s -> !sessionId.equals(s.sessionId())).toList();
        if (peers.isEmpty()) {
            out.append("- 其他并发会话：无\n");
            return;
        }
        out.append("- 其他会话：\n");
        for (CoordinationSessionView peer : peers) {
            out.append("  - ").append(peer.title()).append("（").append(peer.sessionId()).append("）状态：")
                .append(peer.status()).append(peer.online() ? " [在线]" : "");
            if (peer.workspace() != null && !peer.workspace().isBlank()) out.append(" | 目录：").append(peer.workspace());
            out.append('\n');
        }
    }

    private void appendWorktreesSection(StringBuilder out) {
        // 独立工作树只是补充信息，查不到也要继续显示占用和请求。
        if (overview == null) return;
        try {
            WorkspaceOverviewService.Overview ov = overview.overview(workspaceRoot.toString());
            if (ov.worktrees().isEmpty()) return;
            out.append("- 活跃 Worktree：\n");
            for (WorkspaceOverviewService.WorktreeView wt : ov.worktrees()) {
                out.append("  - ").append(wt.worktreeBranch()).append("（owner=")
                    .append(wt.sessionTitle().isBlank() ? wt.sessionId() : wt.sessionTitle()).append("，改动文件：")
                    .append(wt.changedFiles()).append("）\n");
            }
        } catch (RuntimeException e) {
            log.debug("获取工作区 Worktree 概览失败，跳过该分段: {}", e.getMessage());
        }
    }

    /** 连同占用编号一起列出，释放自己的路径时可以直接传编号。 */
    private void appendClaimsSection(StringBuilder out, List<CoordinationClaim> claims) {
        if (claims.isEmpty()) {
            out.append("- 当前路径占用：无\n");
            return;
        }
        out.append("- 当前路径占用：\n");
        for (CoordinationClaim c : claims) {
            out.append("  - [").append(c.id()).append("] ").append(displayPath(c.path())).append("（")
                .append(c.kind()).append("）← ")
                .append(sessionId.equals(c.sessionId()) ? "本会话" : sessionLabel(c.sessionId())).append('\n');
        }
    }

    /** 双方都能看见同一条请求，标清方向才能分辨这次该谁回复。 */
    private void appendOpenRequestsSection(StringBuilder out, List<CoordinationRequest> requests) {
        List<CoordinationRequest> openRequests = requests.stream().filter(r -> r.status().open()).toList();
        if (openRequests.isEmpty()) return;
        out.append("- 待处理协作请求：\n");
        for (CoordinationRequest req : openRequests) {
            String dir = sessionId.equals(req.toSessionId()) ? "发给本会话" : "我方发出";
            out.append("  - [").append(req.id()).append("]（").append(dir).append("）")
                .append(sessionLabel(req.fromSessionId())).append(" → ").append(sessionLabel(req.toSessionId()))
                .append("：").append(req.reason()).append('\n');
        }
    }

    /** 目录还没创建时也能先认领，路径末尾的斜杠或显式指定的类型都算数。 */
    private String handleClaim(Args args) {
        String rawPath = args == null || args.path() == null ? "" : args.path().strip();
        if (rawPath.isEmpty()) {
            return "ERROR: claim 必须指定 path";
        }
        Path resolved = resolveTargetPath(rawPath);
        String rawKind = args == null || args.kind() == null ? "" : args.kind().strip().toLowerCase(Locale.ROOT);
        CoordinationClaimKind kind = "directory".equals(rawKind) || rawPath.endsWith("/") || rawPath.endsWith("\\")
            || Files.isDirectory(resolved) ? CoordinationClaimKind.DIRECTORY : CoordinationClaimKind.FILE;
        CoordinationClaim claim = coordination.claimOrRenew(sessionId, resolved.toString(), kind, null);
        return "已认领路径 " + displayPath(claim.path()) + "（claim_id: " + claim.id() + "，类型：" + claim.kind()
            + "，运行结束后自动释放）。";
    }

    /** 指定编号就只释放这一项，其次按路径找，两项都没传才释放本会话的全部占用。 */
    private String handleRelease(Args args) {
        String claimId = args == null || args.claim_id() == null ? "" : args.claim_id().strip();
        String rawPath = args == null || args.path() == null ? "" : args.path().strip();
        List<String> released;
        if (!claimId.isEmpty()) {
            CoordinationClaim done = coordination.release(sessionId, claimId);
            released = List.of(done.path());
        } else if (!rawPath.isEmpty()) {
            Path resolved = resolveTargetPath(rawPath);
            String target = resolved.toString();
            String normalizedRaw = rawPath.replace('\\', '/');
            CoordinationSnapshot snap = coordination.snapshot(sessionId);
            // 可直接传概览里的相对路径，但只在自己的占用记录中查找。
            CoordinationClaim match = snap.claims().stream()
                .filter(c -> c.ownedBy(sessionId)
                    && (c.path().equals(target) || displayPath(c.path()).equals(normalizedRaw)))
                .findFirst().orElse(null);
            if (match == null) {
                return "本会话当前未持有路径 " + rawPath + " 的占用。";
            }
            coordination.release(sessionId, match.id());
            released = List.of(match.path());
        } else {
            released = coordination.releaseBySession(sessionId);
        }
        if (released.isEmpty()) {
            return "本会话当前没有需要释放的路径占用。";
        }
        // 确认有路径腾出来以后，再告诉等待的会话可以继续了。
        String display = released.stream().map(this::displayPath).reduce((a, b) -> a + "、" + b).orElse("");
        notifyWaitingRequesters("会话「" + sessionTitle(sessionId) + "」已释放路径占用（" + display + "），你现在可以继续相关修改。");
        return "已释放路径占用：" + display + "（并已提醒等待中的并发会话）。";
    }

    /** 先把协作请求记下来，再尝试实时提醒，对方空闲时也能在看板上找到。 */
    private String handleNotify(Args args) {
        String targetId = args == null || args.target_session_id() == null ? "" : args.target_session_id().strip();
        String message = args == null || args.message() == null ? "" : args.message().strip();
        if (targetId.isEmpty() || message.isEmpty()) {
            return "ERROR: notify 必须同时提供 target_session_id 与 message";
        }
        if (targetId.equals(sessionId)) {
            return "ERROR: 不能向自己发送跨会话提醒";
        }
        // 防死锁第一道防线：禁止形成互等闭环
        if (coordination.wouldCreateWaitCycle(sessionId, targetId)) {
            return "DEADLOCK_PREVENTED: 目标会话 " + sessionLabel(targetId) + " 当前已有指向本会话的未处理协作请求，继续互等会形成死锁环。"
                + "请直接处理对方待决请求、释放不再需要的路径占用，或先完成无冲突部分后交由用户裁决。";
        }
        // 防无限对话第二道防线：每对会话 5 分钟内最多自动协商 3 次
        if (!negotiationGuard.tryAcquire(sessionId, targetId)) {
            return "NEGOTIATION_CAP_REACHED: 本会话与 " + sessionLabel(targetId) + " 近期自动协商已达到上限（" + MAX_PAIR_NEGOTIATIONS
                + " 次）。为避免互相循环消耗，请停止继续向对方发消息：先完成无冲突部分，并在最终回复中明确提示用户需要裁决的重叠改动。";
        }
        String taskKey = "collab_" + Integer.toUnsignedString(message.hashCode());
        CoordinationRequest created = coordination.request(sessionId, targetId, message, taskKey);
        boolean deliveredLive = notifier.notifyPeer(targetId,
            "[跨会话协作提醒] 来自并发会话「" + sessionTitle(sessionId) + "」(" + sessionId + ") [request_id=" + created.id() + "]："
                + message + "（请评估后通过 coordinate_session(action=\"respond\", request_id=\"" + created.id()
                + "\", ...) 回应或释放相关路径，切勿互等死锁）");
        return "已向 " + sessionLabel(targetId) + " 发送协作提醒（request_id=" + created.id() + "，"
            + (deliveredLive ? "对方正在运行，已实时注入其下一步上下文" : "对方当前空闲，已写入共享协作看板") + "）。请继续推进无冲突的工作，不要阻塞死等。";
    }

    /** 回复只表明是否同意配合，实际让出路径还得另行释放。 */
    private String handleRespond(Args args) {
        String requestId = args == null || args.request_id() == null ? "" : args.request_id().strip();
        String decision = args == null || args.decision() == null ? "" : args.decision().strip().toLowerCase(Locale.ROOT);
        String reply = args == null || args.message() == null ? "" : args.message().strip();
        if (requestId.isEmpty() || (!"accept".equals(decision) && !"decline".equals(decision))) {
            return "ERROR: respond 必须提供 request_id 与 decision（accept 或 decline）";
        }
        // 先记下决定，从更新后的请求取出发起人，避免把回复发错会话。
        CoordinationRequest updated = "accept".equals(decision) ? coordination.acceptRequest(sessionId, requestId)
            : coordination.declineRequest(sessionId, requestId);
        String verb = "accept".equals(decision) ? "同意配合" : "暂不让出";
        String notice = "[跨会话协作回应] 会话「" + sessionTitle(sessionId) + "」(" + sessionId + ") 对请求 " + requestId + " 回应："
            + verb + (reply.isEmpty() ? "" : " — " + reply);
        boolean delivered = notifier.notifyPeer(updated.fromSessionId(), notice);
        return "已回应请求 " + requestId + "（" + verb + "），" + (delivered ? "已实时通知发起会话。" : "已记录到协作状态。");
    }

    /** 同一会话可能发来好几条未处理的请求，释放路径后提醒一次就够了。 */
    private void notifyWaitingRequesters(String message) {
        try {
            CoordinationSnapshot snap = coordination.snapshot(sessionId);
            snap.requests().stream().filter(req -> req.status().open() && sessionId.equals(req.toSessionId()))
                .map(CoordinationRequest::fromSessionId).distinct()
                .forEach(requesterId -> notifier.notifyPeer(requesterId, "[跨会话协作通知] " + message));
        } catch (RuntimeException e) {
            log.debug("通知等待协作的会话失败（sessionId={}）: {}", sessionId, e.getMessage());
        }
    }

    /** 相对路径从本工作区算起，先消去路径里的 .. 再判断是否越界。 */
    private Path resolveTargetPath(String rawPath) {
        Path p = Path.of(rawPath.strip());
        Path resolved = (p.isAbsolute() ? p : workspaceRoot.resolve(p)).toAbsolutePath().normalize();
        Checks.isTrue(resolved.startsWith(workspaceRoot),
            () -> new CoordinationRefusedException(CoordinationRefusedException.OUT_OF_SCOPE, null, resolved.toString(),
                "路径超出当前工作区：" + rawPath));
        return resolved;
    }

    /** 展示时用相对路径，工作区本身写成点号，便于把结果直接用于后续操作。 */
    private String displayPath(String absPath) {
        try {
            Path p = Path.of(absPath).toAbsolutePath().normalize();
            if (p.startsWith(workspaceRoot)) {
                String rel = workspaceRoot.relativize(p).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : rel;
            }
        } catch (RuntimeException e) {
            log.debug("格式化相对路径失败，回退原路径（path={}）: {}", absPath, e.getMessage());
        }
        return absPath;
    }

    /** 被其他会话占用时一并给出对方的编号，方便下一步直接发请求。 */
    private String formatRefusal(CoordinationRefusedException e) {
        if (CoordinationRefusedException.CLAIMED.equals(e.code())) {
            return "CLAIMED_BY_PEER: 路径 " + displayPath(e.resource()) + " 正被并发会话 " + sessionLabel(e.ownerSessionId())
                + " 占用。请先处理其他不重叠的文件，或调用 coordinate_session(action=\"notify\", target_session_id=\"" + e.ownerSessionId()
                + "\", message=\"...\") 与对方协商。";
        }
        return "ERROR: " + e.getMessage();
    }

    private String sessionLabel(String id) {
        if (id == null || id.isBlank()) {
            return "其他会话";
        }
        return "「" + sessionTitle(id) + "」(" + id + ")";
    }

    private String sessionTitle(String id) {
        if (sessions == null || id == null || id.isBlank()) {
            return id == null ? "" : id;
        }
        return sessions.find(id).map(Session::title).filter(t -> !t.isBlank()).orElse(id);
    }
}
