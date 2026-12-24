package com.pilot.server.schedule;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.kit.util.Checks;
import com.pilot.server.run.TaskControlService;

/**
 * 定时计划与周期计划共用的边界常量、默认值与输入归一化工具。
 */
final class ScheduleLimits {

    static final String POLL_DELAY = "${pilot.schedules.poll-ms:2000}"; // 调度器默认扫描间隔，支持配置覆盖
    static final String DEFAULT_TIMEZONE = "UTC"; // 请求未显式指定时区时的默认值

    static final int MAX_CONTENT_CHARS = 100_000; // 任务目标最大字符数
    static final int MAX_NAME_CHARS = 120; // 计划与模板名称最大字符数
    static final int MAX_MODEL_PROFILE_ID_CHARS = 120; // 模型预设 ID 最大字符数
    static final int DEFAULT_NAME_CHARS = 40; // 未填写名称时从任务目标截取的默认长度
    static final Set<String> REASONING_EFFORTS = Set.of("low", "medium", "high", "max"); // 允许显式指定的推理力度档位

    static final int MAX_WAKE_ATTEMPTS = 100; // 单个计划允许唤醒的最大次数
    static final int MAX_RECOVERY_ATTEMPTS = 3; // 中断后自动恢复重试上限
    static final long RECOVERY_DELAY_SECONDS = 30; // 中断首次重试退避秒数（按次翻倍）
    static final long WAITING_DELAY_SECONDS = 60; // 任务主动进入等待后的默认复查间隔
    static final long MIN_WAIT_SECONDS = 30; // wait_until 工具允许预约的最短等待秒数
    static final Duration TOTAL_EXECUTION_LIMIT = Duration.ofHours(24); // 从首次派发算起的总执行时限

    static final int MAX_CRON_CHARS = 200; // Cron 表达式最大字符数
    static final long MIN_PERIOD_SECONDS = 60; // 相邻两轮周期触发的最短间隔
    static final long MISFIRE_GRACE_SECONDS = 60; // SKIP 策略下允许迟到的宽限秒数
    static final int PREVIEW_OCCURRENCES = 4; // 时间预览在首次时刻之后额外展示的轮次数

    private ScheduleLimits() {
    }

    /** 没选预设就跟随当前模型，填了编号则先排除过长或带控制字符的值。 */
    static String normalizeModelProfileId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.strip();
        Checks.isTrue(normalized.length() <= MAX_MODEL_PROFILE_ID_CHARS,
            "模型预设标识最多 " + MAX_MODEL_PROFILE_ID_CHARS + " 个字符");
        Checks.isTrue(normalized.chars().noneMatch(Character::isISOControl), "模型预设标识包含非法字符");
        return normalized;
    }

    /** 推理强度留空表示不单独指定，提供了值就按支持的档位核对。 */
    static String normalizeReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(REASONING_EFFORTS.contains(normalized), "不支持的推理力度，可选值：low、medium、high、max");
        return normalized;
    }

    static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.strip();
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback.strip();
        }
        return null;
    }

    /** 新一轮沿用约束和验收要求，不能把上一次已验收的勾选也带过来。 */
    static TaskControlService.Requirements buildRequirements(ScheduleService.Create request, String occurrenceId) {
        var req = request.requirements() == null ? new TaskControlService.Requirements(List.of(), List.of())
            : request.requirements();
        boolean requireResearch = request.requireResearch() != null ? request.requireResearch()
            : req.automation() != null && req.automation().requireResearch();
        return new TaskControlService.Requirements(req.constraints(),
            req.acceptance().stream().map(a -> new TaskControlService.Acceptance(a.text(), false, "")).toList(),
            new TaskControlService.Automation(occurrenceId, !Boolean.FALSE.equals(request.fullAccess()),
                requireResearch));
    }
}
