package com.pilot.server.multi;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;

/**
 * {@code coordinate_session}：跨会话轻量协同、路径认领与有限轮协商工具（全程非阻塞，防死锁与防无限对话）。
 *
 * <p>关键护栏：
 * <ul>
 *   <li>全部动作均为即时非阻塞（绝不持锁等待对方）；</li>
 *   <li>发起协作请求前通过 {@link SessionCoordinationService#wouldCreateWaitCycle} 拦截互等死锁环；</li>
 *   <li>任意一对会话在 5 分钟滑动窗口内最多自动协商 {@value #MAX_PAIR_NEGOTIATIONS} 次，超限后强制收口，
 *       避免两个 LLM 互相 ping-pong 烧 Token。</li>
 * </ul>
 */
public final class CoordinateSessionTool implements Tool {
    /** 任意一对会话在窗口内允许的最大自动提醒/协商次数。 */
    public static final int MAX_PAIR_NEGOTIATIONS = 3;
    private static final Duration NEGOTIATION_WINDOW = Duration.ofMinutes(5);
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    /** 向目标并发会话投递一条非阻塞实时提醒（目标运行中走 steer，否则返回 false 留在协调列表）。 */
    @FunctionalInterface
    public interface PeerNotifier {
        boolean notifyPeer(String targetSessionId, String message);
    }

    /** 进程级会话对协商频控器（跨工具实例共享，防止多轮反复 ping-pong）。 */
    public static final class NegotiationGuard {
        private final ConcurrentMap<String, Deque<Instant>> history = new ConcurrentHashMap<>();

        public boolean tryAcquire(String firstSessionId, String secondSessionId) {
            String key = pairKey(firstSessionId, secondSessionId);
            Instant now = Instant.now();
            Instant cutoff = now.minus(NEGOTIATION_WINDOW);
            Deque<Instant> bucket = history.computeIfAbsent(key, ignored -> new ArrayDeque<>());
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

    private final SessionCoordinationService coordination;
    private final WorkspaceOverviewService overview;
    private final SessionService sessions;
    private final Path workspaceRoot;
    private final String sessionId;
    private final PeerNotifier notifier;
    private final NegotiationGuard negotiationGuard;

    public CoordinateSessionTool(SessionCoordinationService coordination, WorkspaceOverviewService overview,
        SessionService sessions, Path workspaceRoot, String sessionId, PeerNotifier notifier,
        NegotiationGuard negotiationGuard) {
        this.coordination = Objects.requireNonNull(coordination, "coordination must not be null");
        this.overview = overview;
        this.sessions = sessions;
        this.workspaceRoot =
            Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null").toAbsolutePath().normalize();
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
        this.notifier = notifier == null ? (target, msg) -> false : notifier;
        this.negotiationGuard = negotiationGuard == null ? new NegotiationGuard() : negotiationGuard;
    }

    @Override
    public String name() {
        return ToolNames.COORDINATE_SESSION;
    }

    @Override
    public String description() {
        return PROMPTS.render("tools/coordinate_session", Map.of()).strip();
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("action",
            Map.of("type", "string", "enum", List.of("overview", "claim", "release", "notify", "respond"),
                "description",
                "操作类型：overview 查看并发态势 | claim 认领文件/目录 | release 释放占用 | notify 提醒/协商其他会话 | respond 回应协作请求"));
        props.put("path", ToolSchemas.string("claim/release 时指定的工作区相对或绝对路径（例如 src/auth 或 src/auth/Login.java）"));
        props.put("kind", Map.of("type", "string", "enum", List.of("file", "directory"), "description",
            "claim 时的占用粒度（默认自动按路径是否目录判定）"));
        props.put("claim_id", ToolSchemas.string("release 时可按占用 ID 精准释放"));
        props.put("target_session_id", ToolSchemas.string("notify 时目标并发会话的 sessionId"));
        props.put("request_id", ToolSchemas.string("respond 时要回应的协作请求 ID"));
        props.put("decision", Map.of("type", "string", "enum", List.of("accept", "decline"), "description",
            "respond 时的决策：accept 同意配合 / decline 暂不让出"));
        props.put("message", ToolSchemas.string("notify 或 respond 时附带的简短协作说明（写清接口/文件路径与建议方案）"));
        return ToolSchemas.object(props, List.of("action"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public boolean parallelSafe() {
        return false;
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        String action = args == null ? "" : SubagentSupport.text(args.get("action")).toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            return ToolResult.text("ERROR: action 不能为空（可选：overview / claim / release / notify / respond）");
        }
        try {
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

    private String renderOverview() {
        CoordinationSnapshot snap = coordination.snapshot(sessionId);
        StringBuilder out = new StringBuilder("同工作区并发会话协同态势：\n");
        List<CoordinationSessionView> peers =
            snap.sessions().stream().filter(s -> !sessionId.equals(s.sessionId())).toList();
        if (peers.isEmpty()) {
            out.append("- 其他并发会话：无\n");
        } else {
            out.append("- 其他会话：\n");
            for (CoordinationSessionView peer : peers) {
                out.append("  - ").append(peer.title()).append("（").append(peer.sessionId()).append("）状态：")
                    .append(peer.status()).append(peer.online() ? " [在线]" : "");
                if (peer.workspace() != null && !peer.workspace().isBlank()) {
                    out.append(" | 目录：").append(peer.workspace());
                }
                out.append('\n');
            }
        }
        if (overview != null) {
            try {
                var ov = overview.overview(workspaceRoot.toString());
                if (!ov.worktrees().isEmpty()) {
                    out.append("- 活跃 Worktree：\n");
                    for (var wt : ov.worktrees()) {
                        out.append("  - ").append(wt.worktreeBranch()).append("（owner=")
                            .append(wt.sessionTitle().isBlank() ? wt.sessionId() : wt.sessionTitle()).append("，改动文件：")
                            .append(wt.changedFiles()).append("）\n");
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (snap.claims().isEmpty()) {
            out.append("- 当前路径占用：无\n");
        } else {
            out.append("- 当前路径占用：\n");
            for (CoordinationClaim c : snap.claims()) {
                out.append("  - [").append(c.id()).append("] ").append(displayPath(c.path())).append("（")
                    .append(c.kind()).append("）← ")
                    .append(sessionId.equals(c.sessionId()) ? "本会话" : sessionLabel(c.sessionId())).append('\n');
            }
        }
        List<CoordinationRequest> openRequests = snap.requests().stream().filter(r -> r.status().open()).toList();
        if (!openRequests.isEmpty()) {
            out.append("- 待处理协作请求：\n");
            for (CoordinationRequest req : openRequests) {
                String dir = sessionId.equals(req.toSessionId()) ? "发给本会话" : "我方发出";
                out.append("  - [").append(req.id()).append("]（").append(dir).append("）")
                    .append(sessionLabel(req.fromSessionId())).append(" → ").append(sessionLabel(req.toSessionId()))
                    .append("：").append(req.reason()).append('\n');
            }
        }
        return out.toString().strip();
    }

    private String handleClaim(Map<String, Object> args) {
        String rawPath = SubagentSupport.text(args.get("path"));
        if (rawPath.isEmpty()) {
            return "ERROR: claim 必须指定 path";
        }
        Path resolved = resolveTargetPath(rawPath);
        String rawKind = SubagentSupport.text(args.get("kind")).toLowerCase(Locale.ROOT);
        CoordinationClaimKind kind =
            "directory".equals(rawKind) || rawPath.endsWith("/") || java.nio.file.Files.isDirectory(resolved)
                ? CoordinationClaimKind.DIRECTORY : CoordinationClaimKind.FILE;
        CoordinationClaim claim = coordination.claimOrRenew(sessionId, resolved.toString(), kind, null);
        return "已认领路径 " + displayPath(claim.path()) + "（claim_id: " + claim.id() + "，类型：" + claim.kind()
            + "，运行结束后自动释放）。";
    }

    private String handleRelease(Map<String, Object> args) {
        String claimId = SubagentSupport.text(args.get("claim_id"));
        String rawPath = SubagentSupport.text(args.get("path"));
        List<String> released;
        if (!claimId.isEmpty()) {
            CoordinationClaim done = coordination.release(sessionId, claimId);
            released = List.of(done.path());
        } else if (!rawPath.isEmpty()) {
            Path resolved = resolveTargetPath(rawPath);
            String target = resolved.toString();
            CoordinationSnapshot snap = coordination.snapshot(sessionId);
            CoordinationClaim match = snap.claims().stream()
                .filter(c -> c.ownedBy(sessionId) && (c.path().equals(target) || displayPath(c.path()).equals(rawPath)))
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
        String display = released.stream().map(this::displayPath).reduce((a, b) -> a + "、" + b).orElse("");
        notifyWaitingRequesters("会话「" + sessionTitle(sessionId) + "」已释放路径占用（" + display + "），你现在可以继续相关修改。");
        return "已释放路径占用：" + display + "（并已提醒等待中的并发会话）。";
    }

    private String handleNotify(Map<String, Object> args) {
        String targetId = SubagentSupport.text(args.get("target_session_id"));
        String message = SubagentSupport.text(args.get("message"));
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
        String taskKey = "collab_" + Math.abs(message.hashCode());
        CoordinationRequest created = coordination.request(sessionId, targetId, message, taskKey);
        boolean deliveredLive = notifier.notifyPeer(targetId,
            "[跨会话协作提醒] 来自并发会话「" + sessionTitle(sessionId) + "」(" + sessionId + ") [request_id=" + created.id() + "]："
                + message + "（请评估后通过 coordinate_session(action=\"respond\", request_id=\"" + created.id()
                + "\", ...) 回应或释放相关路径，切勿互等死锁）");
        return "已向 " + sessionLabel(targetId) + " 发送协作提醒（request_id=" + created.id() + "，"
            + (deliveredLive ? "对方正在运行，已实时注入其下一步上下文" : "对方当前空闲，已写入共享协作看板") + "）。请继续推进无冲突的工作，不要阻塞死等。";
    }

    private String handleRespond(Map<String, Object> args) {
        String requestId = SubagentSupport.text(args.get("request_id"));
        String decision = SubagentSupport.text(args.get("decision")).toLowerCase(Locale.ROOT);
        String reply = SubagentSupport.text(args.get("message"));
        if (requestId.isEmpty() || (!"accept".equals(decision) && !"decline".equals(decision))) {
            return "ERROR: respond 必须提供 request_id 与 decision（accept 或 decline）";
        }
        CoordinationRequest updated = "accept".equals(decision) ? coordination.acceptRequest(sessionId, requestId)
            : coordination.declineRequest(sessionId, requestId);
        String verb = "accept".equals(decision) ? "同意配合" : "暂不让出";
        String notice = "[跨会话协作回应] 会话「" + sessionTitle(sessionId) + "」(" + sessionId + ") 对请求 " + requestId + " 回应："
            + verb + (reply.isEmpty() ? "" : " — " + reply);
        boolean delivered = notifier.notifyPeer(updated.fromSessionId(), notice);
        return "已回应请求 " + requestId + "（" + verb + "），" + (delivered ? "已实时通知发起会话。" : "已记录到协作状态。");
    }

    private void notifyWaitingRequesters(String message) {
        try {
            CoordinationSnapshot snap = coordination.snapshot(sessionId);
            snap.requests().stream().filter(req -> req.status().open() && sessionId.equals(req.toSessionId()))
                .map(CoordinationRequest::fromSessionId).distinct()
                .forEach(requesterId -> notifier.notifyPeer(requesterId, "[跨会话协作通知] " + message));
        } catch (RuntimeException ignored) {
        }
    }

    private Path resolveTargetPath(String rawPath) {
        Path p = Path.of(rawPath.strip());
        Path resolved = (p.isAbsolute() ? p : workspaceRoot.resolve(p)).toAbsolutePath().normalize();
        if (!resolved.startsWith(workspaceRoot)) {
            throw new CoordinationRefusedException(CoordinationRefusedException.OUT_OF_SCOPE, null, resolved.toString(),
                "路径超出当前工作区：" + rawPath);
        }
        return resolved;
    }

    private String displayPath(String absPath) {
        try {
            Path p = Path.of(absPath).toAbsolutePath().normalize();
            if (p.startsWith(workspaceRoot)) {
                String rel = workspaceRoot.relativize(p).toString().replace('\\', '/');
                return rel.isEmpty() ? "." : rel;
            }
        } catch (RuntimeException ignored) {
        }
        return absPath;
    }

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
