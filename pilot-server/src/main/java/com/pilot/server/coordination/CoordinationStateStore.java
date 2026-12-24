package com.pilot.server.coordination;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;

import com.pilot.core.coordination.CoordinationClaim;
import com.pilot.core.coordination.CoordinationClaimKind;
import com.pilot.core.coordination.CoordinationHandoff;
import com.pilot.core.coordination.CoordinationHandoffStatus;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.CoordinationRequestStatus;
import com.pilot.core.coordination.CoordinationSnapshot;
import com.pilot.core.coordination.CoordinationSnapshotStore;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import lombok.Getter;
import lombok.Setter;
import tools.jackson.databind.ObjectMapper;

/**
 * 把文件占用、协作请求和交接记录一起存到 {@code coordination/state.json}。
 * 在线状态只跟本次连接有关，不能重启后还把旧会话当作在线。
 */
@Component
public class CoordinationStateStore implements CoordinationSnapshotStore {

    private final ObjectMapper mapper; // JSON 编解码器
    private final PilotDataDir dataDir; // 服务端数据目录

    public CoordinationStateStore(ObjectMapper mapper, PilotDataDir dataDir) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    /** 初次使用没有文件就从空记录开始，已有文件损坏时停下来，避免误放开别人的占用。 */
    @Override
    public CoordinationSnapshot load() {
        Path file = stateFile();
        if (!Files.isRegularFile(file)) {
            return CoordinationSnapshot.empty();
        }
        try {
            StatePayload payload = mapper.readValue(Files.readString(file), StatePayload.class);
            return payload == null ? CoordinationSnapshot.empty() : payload.toSnapshot();
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("协调状态损坏，拒绝继续操作: " + file.getFileName(), failure);
        }
    }

    /** 占用、请求和交接一起替换，防止服务突然退出时只留下其中一部分。 */
    @Override
    public void save(CoordinationSnapshot snapshot) {
        Checks.isNotNull(snapshot, "snapshot 不能为空");
        Path file = stateFile();
        try {
            FileTrees.writeAtomic(file, mapper.writeValueAsString(StatePayload.of(snapshot)));
        } catch (IOException failure) {
            throw new UncheckedIOException("协调状态持久化失败", failure);
        }
    }

    private Path stateFile() {
        return dataDir.file("coordination", "state.json");
    }

    @Getter
    @Setter
    private static class ClaimPayload {
        private String id; // 占用主键
        private String projectId; // 所属项目主键
        private String sessionId; // 占用会话主键
        private String path; // 占用路径
        private String kind; // 占用类型名
        private String claimedAt; // 占用时间（ISO-8601）
        private String expiresAt; // 过期时间（ISO-8601）

        ClaimPayload() {
        }

        /** 记下原来的领取和到期时间，重启不能让文件从头再占一轮。 */
        static ClaimPayload of(CoordinationClaim claim) {
            ClaimPayload payload = new ClaimPayload();
            payload.id = claim.id();
            payload.projectId = claim.projectId();
            payload.sessionId = claim.sessionId();
            payload.path = claim.path();
            payload.kind = claim.kind().name();
            payload.claimedAt = claim.claimedAt().toString();
            payload.expiresAt = claim.expiresAt().toString();
            return payload;
        }

        CoordinationClaim toClaim() {
            return new CoordinationClaim(id, projectId, sessionId, path, CoordinationClaimKind.valueOf(kind),
                Instant.parse(claimedAt), Instant.parse(expiresAt));
        }
    }

    @Getter
    @Setter
    private static class RequestPayload {
        private String id; // 请求主键
        private String projectId; // 所属项目主键
        private String fromSessionId; // 发起会话主键
        private String toSessionId; // 目标会话主键
        private String reason; // 协作原因
        private String taskId; // 关联任务标识
        private String status; // 请求状态名
        private String createdAt; // 创建时间（ISO-8601）
        private String updatedAt; // 更新时间（ISO-8601）
        private String expiresAt; // 过期时间（ISO-8601，可空）

        RequestPayload() {
        }

        static RequestPayload of(CoordinationRequest request) {
            RequestPayload payload = new RequestPayload();
            payload.id = request.id();
            payload.projectId = request.projectId();
            payload.fromSessionId = request.fromSessionId();
            payload.toSessionId = request.toSessionId();
            payload.reason = request.reason();
            payload.taskId = request.taskId();
            payload.status = request.status().name();
            payload.createdAt = request.createdAt().toString();
            payload.updatedAt = request.updatedAt().toString();
            payload.expiresAt = request.expiresAt() == null ? null : request.expiresAt().toString();
            return payload;
        }

        /** 旧请求可能没写到期时间，空值保持原样。 */
        CoordinationRequest toRequest() {
            return new CoordinationRequest(id, projectId, fromSessionId, toSessionId, reason, taskId,
                CoordinationRequestStatus.valueOf(status), Instant.parse(createdAt), Instant.parse(updatedAt),
                expiresAt == null || expiresAt.isBlank() ? null : Instant.parse(expiresAt));
        }
    }

    @Getter
    @Setter
    private static class HandoffPayload {
        private String id; // 交接主键
        private String projectId; // 所属项目主键
        private String fromSessionId; // 发起会话主键
        private String toSessionId; // 目标会话主键
        private String taskId; // 关联任务标识
        private String summary; // 交接摘要
        private String status; // 交接状态名
        private String createdAt; // 创建时间（ISO-8601）
        private String updatedAt; // 更新时间（ISO-8601）
        private String expiresAt; // 过期时间（ISO-8601）

        HandoffPayload() {
        }

        /** 连同交给谁、交接说明和截止时间一起保存，重启后接收方才能接着处理。 */
        static HandoffPayload of(CoordinationHandoff handoff) {
            HandoffPayload payload = new HandoffPayload();
            payload.id = handoff.id();
            payload.projectId = handoff.projectId();
            payload.fromSessionId = handoff.fromSessionId();
            payload.toSessionId = handoff.toSessionId();
            payload.taskId = handoff.taskId();
            payload.summary = handoff.summary();
            payload.status = handoff.status().name();
            payload.createdAt = handoff.createdAt().toString();
            payload.updatedAt = handoff.updatedAt().toString();
            payload.expiresAt = handoff.expiresAt().toString();
            return payload;
        }

        CoordinationHandoff toHandoff() {
            return new CoordinationHandoff(id, projectId, fromSessionId, toSessionId, taskId, summary,
                CoordinationHandoffStatus.valueOf(status), Instant.parse(createdAt), Instant.parse(updatedAt),
                Instant.parse(expiresAt));
        }
    }

    @Getter
    @Setter
    private static class StatePayload {
        private List<ClaimPayload> claims; // 占用列表
        private List<RequestPayload> requests; // 协作请求列表
        private List<HandoffPayload> handoffs; // 交接记录列表

        StatePayload() {
        }

        static StatePayload of(CoordinationSnapshot snapshot) {
            StatePayload payload = new StatePayload();
            payload.claims = snapshot.claims().stream().map(ClaimPayload::of).toList();
            payload.requests = snapshot.requests().stream().map(RequestPayload::of).toList();
            payload.handoffs = snapshot.handoffs().stream().map(HandoffPayload::of).toList();
            return payload;
        }

        /** 恢复文件里的协作记录，谁在线要等本次连接重新登记。 */
        CoordinationSnapshot toSnapshot() {
            return new CoordinationSnapshot(null, List.of(),
                claims == null ? List.of() : claims.stream().map(ClaimPayload::toClaim).toList(),
                requests == null ? List.of() : requests.stream().map(RequestPayload::toRequest).toList(),
                handoffs == null ? List.of() : handoffs.stream().map(HandoffPayload::toHandoff).toList());
        }
    }
}
