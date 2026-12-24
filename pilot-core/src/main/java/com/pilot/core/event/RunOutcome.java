package com.pilot.core.event;

import java.util.Locale;

/**
 * 单次运行的终态语义（区分真正的基础设施失败与部分交付、阻塞、等待输入等可继续状态）
 */
public enum RunOutcome {

    COMPLETED, // 目标完成，计划与验证证据齐全
    PARTIAL, // 有阶段交付，但仍有未完成、未验证或被阻塞步骤
    BLOCKED, // 环境、权限、依赖或外部条件阻塞，需要人工介入
    NEED_INPUT, // 缺少必要用户输入
    WAITING, // 等待外部事件（后台任务、预约、审批等）
    PAUSED, // 用户或系统暂停
    CANCELLED, // 用户取消
    BUDGET_LIMITED, // 预算用尽
    NO_PROGRESS, // 多轮无有效进展
    REVIEW_UNAVAILABLE, // 核验器不可用
    VERIFICATION_FAILED, // 验证策略未通过
    FAILED; // 基础设施错误（模型接口、持久化、未捕获异常等）

    /**
     * 从历史失败码或任务状态反推终态语义，兼容旧事件回放
     */
    public static RunOutcome fromCode(String code) {
        if (code == null || code.isBlank()) {
            return COMPLETED;
        }

        // 把历史旧名字（如 TASK_INCOMPLETE / BUDGET_EXHAUSTED）归一到统一枚举，不认识的兜底算 FAILED
        return switch (code.strip().toUpperCase(Locale.ROOT)) {
            case "COMPLETED" -> COMPLETED;
            case "TASK_INCOMPLETE", "PARTIAL" -> PARTIAL;
            case "BLOCKED" -> BLOCKED;
            case "NEED_INPUT" -> NEED_INPUT;
            case "WAITING" -> WAITING;
            case "PAUSED" -> PAUSED;
            case "CANCELLED" -> CANCELLED;
            case "BUDGET_LIMITED", "BUDGET_EXHAUSTED" -> BUDGET_LIMITED;
            case "NO_PROGRESS" -> NO_PROGRESS;
            case "REVIEW_UNAVAILABLE" -> REVIEW_UNAVAILABLE;
            case "VERIFICATION_FAILED" -> VERIFICATION_FAILED;
            default -> FAILED;
        };
    }

    /**
     * 仅基础设施错误视为失败，其余均属于可继续或待处理状态
     */
    public boolean failure() {
        return this == FAILED;
    }

    /**
     * 是否允许在同一会话内继续推进
     */
    public boolean resumable() {
        return this != COMPLETED && this != FAILED;
    }

    /**
     * 映射到任务合同落库状态名
     */
    public String taskStatus() {
        return switch (this) {
            case COMPLETED -> "COMPLETED";
            case PARTIAL -> "AWAITING_REVIEW";
            case FAILED -> "FAILED";
            default -> name();
        };
    }

    /**
     * 映射到运行检查点状态（仅 COMPLETED / PAUSED / FAILED 为终态，其余标记为可恢复）
     */
    public String checkpointStatus() {
        return switch (this) {
            case COMPLETED -> "COMPLETED";
            case PAUSED -> "PAUSED";
            case FAILED -> "FAILED";
            default -> "INTERRUPTED";
        };
    }

    /**
     * 映射到 runs 表运行状态（部分交付记为 INTERRUPTED，避免误统计为失败）
     */
    public String runStatus() {
        return switch (this) {
            case COMPLETED -> "COMPLETED";
            case FAILED -> "FAILED";
            default -> "INTERRUPTED";
        };
    }
}
