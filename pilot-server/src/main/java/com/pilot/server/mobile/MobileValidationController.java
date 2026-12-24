package com.pilot.server.mobile;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.validation.ValidationReason;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.ValidationStatusService;

/**
 * 移动端任务验证结论接口：与桌面端共享同一份账本与指纹，仅返回验证结论与指纹摘要，不泄露本机工作区路径和命令正文。
 */
@RestController
@RequestMapping("/api/mobile/sessions/{id}/validation")
public class MobileValidationController {

    private final SessionService sessions; // 会话元数据查询服务
    private final ValidationStatusService validations; // 产物指纹与验证状态服务

    public MobileValidationController(SessionService sessions, ValidationStatusService validations) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.validations = Checks.isNotNull(validations, "validations 不能为空");
    }

    /** 手机端展示当前工作区的验证结果，任务找不到时不能沿用上次的通过状态。 */
    @GetMapping
    public View validation(@PathVariable String id) {
        Session session = sessions.find(id).orElse(null);
        if (session == null) {
            return new View(ValidationSnapshot.UNVERIFIED, ValidationReason.NO_EVIDENCE, "任务不存在", "", "", "");
        }
        ValidationSnapshot snapshot = validations.snapshot(id, SessionLookup.workspaceOf(session), null);
        return new View(snapshot.status(), snapshot.code(), snapshot.reason(), snapshot.candidateHash(),
            snapshot.evidenceId(), snapshot.recordedAt().toString());
    }

    /** 移动端验证结论视图（candidateHash 为完整指纹，recordedAt 无证据时为纪元起点）。 */
    public record View(String status, String code, String reason, String candidateHash, String evidenceId,
        String recordedAt) {
    }
}
