package com.pilot.core.plan;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.Set;

/**
 * 计划清单项（除待办/进行中/完成外，支持 blocked 与 skipped 并强制说明原因）
 */
public record PlanItem(String step, String status, String note, String verification) {

    public static final String PENDING = "pending";
    public static final String IN_PROGRESS = "in_progress";
    public static final String COMPLETED = "completed";
    public static final String BLOCKED = "blocked";
    public static final String SKIPPED = "skipped";

    private static final Set<String> STATUSES = Set.of(PENDING, IN_PROGRESS, COMPLETED, BLOCKED, SKIPPED);

    /**
     * 规范化字段并校验状态合法性：blocked/skipped 必须在 note 里写清原因，不能静默跳过
     */
    public PlanItem {
        step = Checks.isNotBlank(step, "step 不能为空");
        status = Copies.trimmedOr(status, PENDING);
        Checks.isTrue(STATUSES.contains(status),
                "status 必须是 pending / in_progress / completed / blocked / skipped：" + status);
        note = Copies.trimmed(note);
        verification = Copies.trimmed(verification);
        Checks.isTrue(!((BLOCKED.equals(status) || SKIPPED.equals(status)) && note.isBlank()),
                "blocked/skipped 必须在 note 中写明原因");
    }

    /**
     * 兼容仅有 step/status 的历史调用与旧事件
     */
    public PlanItem(String step, String status) {
        this(step, status, "", "");
    }

    /**
     * 兼容仅有 step/status/note 的历史调用
     */
    public PlanItem(String step, String status, String note) {
        this(step, status, note, "");
    }

    public boolean done() {
        return COMPLETED.equals(status);
    }

    /**
     * 是否仍需继续执行（blocked/skipped 不计入待办集合）
     */
    public boolean open() {
        return PENDING.equals(status) || IN_PROGRESS.equals(status);
    }

    public boolean blocked() {
        return BLOCKED.equals(status);
    }

    public boolean skipped() {
        return SKIPPED.equals(status);
    }
}
