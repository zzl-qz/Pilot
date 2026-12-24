package com.pilot.server.schedule;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.springframework.scheduling.support.CronExpression;

import com.pilot.core.session.SessionService;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 周期任务 Cron 解析、夏令时防重计算、时间预览、内置启动模板与配置校验协作者。
 */
class RecurringCronPlanner {

    private final SessionService sessions; // 来源会话查询与专用会话创建服务
    private final Clock clock; // 调度时钟

    RecurringCronPlanner(SessionService sessions, Clock clock) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    /** 校验并整理新建周期计划所需的模板任务、Cron 窗口、来源会话与模型选项。 */
    PlannedSeries prepareCreate(RecurringScheduleService.Create input) {
        Checks.isNotNull(input, "缺少周期配置");
        ScheduleService.Create rawTask = input.task();
        validateTaskFields(rawTask);

        boolean hasSource = rawTask.sourceSessionId() != null && !rawTask.sourceSessionId().isBlank();
        boolean needsDedicatedSession = !hasSource && input.workspace() != null && !input.workspace().isBlank();
        if (!needsDedicatedSession) {
            validateSourceSession(rawTask.sourceSessionId());
        }

        String modelProfileId = ScheduleLimits.normalizeModelProfileId(
            ScheduleLimits.firstNonBlank(input.modelProfileId(), rawTask.modelProfileId()));
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(
            ScheduleLimits.firstNonBlank(input.reasoningEffort(), rawTask.reasoningEffort()));
        ScheduleService.Create resolvedTask = withModelOptions(rawTask, modelProfileId, reasoningEffort);
        ZoneId zone =
            ZoneId.of(resolvedTask.timezone() == null ? ScheduleLimits.DEFAULT_TIMEZONE : resolvedTask.timezone());
        ResolvedWindow window = resolveWindow(resolvedTask, input.cron(), zone);
        Checks.isTrue(WireEnum.in(input.misfire(), MisfirePolicy.values()), "请选择错过执行策略");

        // 所有参数校验通过后再按需创建独立来源会话，避免非法参数泄漏孤立会话
        ScheduleService.Create finalTask = window.getTask();
        if (needsDedicatedSession) {
            String title = finalTask.name() == null || finalTask.name().isBlank() ? "周期任务" : finalTask.name().strip();
            var dedicated = sessions.createSession(title, input.workspace().strip());
            finalTask = withSourceSession(finalTask, dedicated.id());
        }
        String workspace = sessions.find(finalTask.sourceSessionId()).orElseThrow().workspace();
        return new PlannedSeries(finalTask, window.getCron(), zone.getId(), window.getNextAt(), workspace,
            modelProfileId, reasoningEffort);
    }

    /** 校验并整理原地更新周期计划所需的模板任务、Cron 窗口与工作区会话绑定。 */
    PlannedSeries prepareUpdate(RecurringScheduleService.Series old, RecurringScheduleService.Create input) {
        Checks.isNotNull(input, "缺少周期配置");
        Checks.isNotNull(input.task(), "请填写有效任务目标");
        validateTaskFields(input.task());

        // 周期计划上填了模型就用它，没填才沿用任务里的设置。
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(
            ScheduleLimits.firstNonBlank(input.modelProfileId(), input.task().modelProfileId()));
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(
            ScheduleLimits.firstNonBlank(input.reasoningEffort(), input.task().reasoningEffort()));
        ZoneId zone = ZoneId.of(input.task().timezone() == null ? old.timezone() : input.task().timezone());
        ScheduleService.Create mergedTask = withModelOptions(input.task(), modelProfileId, reasoningEffort);
        ResolvedWindow window = resolveWindow(mergedTask, input.cron(), zone);
        Checks.isTrue(WireEnum.in(input.misfire(), MisfirePolicy.values()), "请选择错过执行策略");

        // 最后再确定来源会话，因为换工作区可能要新建会话。
        String sourceSessionId = resolveUpdatedSourceSession(old, window.getTask(), input.workspace());
        ScheduleService.Create finalTask = withSourceSession(window.getTask(), sourceSessionId);
        String workspace = sessions.find(sourceSessionId).orElseThrow().workspace();
        return new PlannedSeries(finalTask, window.getCron(), zone.getId(), window.getNextAt(), workspace,
            modelProfileId, reasoningEffort);
    }

    /** 内置常用研发周期任务模板，可直接实例化为工作区 Cron 任务。 */
    static List<RecurringScheduleService.StarterTemplate> starterTemplates() {
        // 这些模板都跳过错过的轮次，避免服务重启后集中补跑一批旧任务。
        return List.of(
            new RecurringScheduleService.StarterTemplate("daily-issue-triage", "每日 Issue 与待办分拣",
                "每个工作日早上扫描仓库未解决的问题、TODO/FIXME 与最近失败记录，按优先级与模块输出分拣摘要。", "0 9 * * 1-5", MisfirePolicy.SKIP.name(),
                "请扫描当前工作区最近的变更、未处理的 TODO/FIXME 与错误日志（如仓库配置了 gh/git 历史也一并检查），按 P0/P1/P2 优先级分拣并输出今日待处理清单。", false, false),
            new RecurringScheduleService.StarterTemplate("daily-pr-draft", "每日变更汇总与 PR 草稿",
                "每个工作日傍晚汇总当日提交与改动，运行核心验证并生成结构化 PR 描述草稿与风险检查项。", "0 18 * * 1-5", MisfirePolicy.SKIP.name(),
                "请检查当前分支自上次同步以来的变更与测试状态，运行核心构建/测试验证，输出一份可直接用于提交的 PR 描述草稿（包含背景、改动清单、测试结果与潜在风险）。", true, false),
            new RecurringScheduleService.StarterTemplate("nightly-regression", "夜间回归测试与修复建议",
                "每日凌晨在隔离工作区执行构建与自动化回归测试，归类失败用例并给出根因分析与修复建议。", "0 2 * * *", MisfirePolicy.SKIP.name(),
                "请在隔离工作区执行仓库的构建与核心测试套件；若全部通过请汇报简洁摘要，若有失败请提取报错流、定位根因并给出具体修复方案。", true, false),
            new RecurringScheduleService.StarterTemplate("multi-session-patrol", "多会话看门狗与项目健康定时巡检",
                "每 30 分钟触发一次多会话看门狗巡检，汇总活跃委派会话状态与停滞/失败/待审批告警，必要时发起纠偏或提醒用户。", "*/30 * * * *", MisfirePolicy.SKIP.name(),
                "请先调用 delegate_session(action=\"patrol\") 与 delegate_session(action=\"status\") 巡检全部活跃委派会话与看门狗告警，识别停滞、失败或待审批任务并按需纠偏或汇总提醒用户；如无进展或已达上限请停止重试并明确告知阻塞原因，严禁重复无进展重试。",
                false, false));
    }

    /** 兼容标准 5 段 Unix cron（自动前置秒字段 0）与 Spring 6 段 cron，并禁止短于一分钟或每秒触发。 */
    static String validateCron(String cron, Instant start, ZoneId zone) {
        Checks.isTrue(cron != null && !cron.isBlank() && cron.length() <= ScheduleLimits.MAX_CRON_CHARS,
            "请填写 5 段或 6 段 cron 表达式");
        String normalized = normalizeCron(cron);
        var expression = CronExpression.parse(normalized);
        var first = nextTime(expression, start.atZone(zone));
        var second = first == null ? null : nextTime(expression, first);
        Checks.isTrue(first != null && second != null, "表达式没有后续执行时间");
        Checks.isTrue(Duration.between(first, second).getSeconds() >= ScheduleLimits.MIN_PERIOD_SECONDS, "周期不能短于一分钟");
        // 限制秒字段为固定单值，避免复杂表达式局部出现每秒触发
        Checks.isTrue(normalized.split("\\s+")[0].matches("[0-5]?[0-9]"), "秒字段须为一个固定值（0–59）");
        return normalized;
    }

    /** 常见的五段式 cron 从分钟写起，交给解析器前补上第零秒。 */
    static String normalizeCron(String raw) {
        String trimmed = raw.trim();
        String[] parts = trimmed.split("\\s+");
        if (parts.length == 5) {
            return "0 " + String.join(" ", parts);
        }
        return trimmed;
    }

    /** 同一个本地时刻只取较早偏移；预览、在线调度和离线恢复共用此规则。 */
    static ZonedDateTime nextTime(CronExpression expression, ZonedDateTime after) {
        var next = expression.next(after);
        while (next != null && repeatedTime(next)) {
            next = expression.next(next);
        }
        return next;
    }

    static boolean repeatedTime(ZonedDateTime time) {
        return !time.getOffset().equals(time.withEarlierOffsetAtOverlap().getOffset());
    }

    /** 按用户选择的时区预览，夏令时跳过的钟点不能当成一次有效执行。 */
    static RecurringScheduleService.Times previewTimes(String localTime, String timezone, String cron) {
        Checks.isTrue(localTime != null && !localTime.isBlank() && timezone != null && !timezone.isBlank(),
            "请填写执行时间和时区");
        ZoneId zone = ZoneId.of(timezone);
        LocalDateTime local = LocalDateTime.parse(localTime);
        var offsets = zone.getRules().getValidOffsets(local);
        Checks.isTrue(!offsets.isEmpty(), "该时区在夏令时切换中不存在此时间，请选择其他时间");

        // 同一个钟点出现两次时只取第一次，和真正调度时保持一致。
        Instant first = local.atOffset(offsets.getFirst()).toInstant();
        if (cron == null || cron.isBlank()) {
            return new RecurringScheduleService.Times(first, List.of(first), timezone);
        }
        // 首次执行时间由用户填写，后续时间才按表达式往后推。
        List<Instant> next = new ArrayList<>();
        next.add(first);
        var expr = CronExpression.parse(validateCron(cron, first, zone));
        var at = first.atZone(zone);
        for (int i = 0; i < ScheduleLimits.PREVIEW_OCCURRENCES; i++) {
            at = nextTime(expr, at);
            if (at == null) break;
            next.add(at.toInstant());
        }
        return new RecurringScheduleService.Times(first, List.copyOf(next), timezone);
    }

    /** 分清用户已指定首次时间和只给了周期表达式这两种情况。 */
    private ResolvedWindow resolveWindow(ScheduleService.Create task, String rawCron, ZoneId zone) {
        Instant targetAt = task.runAt();
        if (targetAt == null) {
            // 未显式指定首次时刻时，直接按 cron 推导下一次触发时刻，支持从模板一键创建周期任务
            String cron = validateCron(rawCron, clock.instant(), zone);
            var next = nextTime(CronExpression.parse(cron), clock.instant().atZone(zone));
            Checks.isNotNull(next, "表达式没有后续执行时间");
            Instant nextAt = next.toInstant();
            return new ResolvedWindow(withRunAt(task, nextAt), cron, nextAt);
        }
        Checks.isTrue(targetAt.isAfter(clock.instant()), "首次时间必须在未来");
        Checks.isTrue(!repeatedTime(targetAt.atZone(zone)), "夏令时重复时刻只执行第一次，请重新预览首次时间");
        String cron = validateCron(rawCron, targetAt, zone);
        return new ResolvedWindow(task, cron, targetAt);
    }

    /** 修改计划时尽量复用来源会话，切换目录不能连带改变旧会话的工作区。 */
    private String resolveUpdatedSourceSession(RecurringScheduleService.Series old, ScheduleService.Create task,
        String requestedWorkspace) {
        String requested = requestedWorkspace == null ? "" : requestedWorkspace.strip();
        String explicitSource = task.sourceSessionId() == null ? "" : task.sourceSessionId().strip();
        String candidateId = explicitSource.isEmpty() ? old.task().sourceSessionId() : explicitSource;
        // 只改计划不换目录时，也要确认来源会话还在。
        if (requested.isEmpty()) {
            validateSourceSession(candidateId);
            return candidateId;
        }
        // 旁支会话或目录不同的会话都不能直接拿来当新来源。
        var existing = sessions.find(candidateId);
        if (existing.isPresent() && !existing.get().isSide() && Objects.equals(existing.get().workspace(), requested)) {
            return candidateId;
        }
        String title = task.name() == null || task.name().isBlank() ? "周期任务" : task.name().strip();
        return sessions.createSession(title, requested).id();
    }

    /** 先检查目标、名称和时区，避免创建了会话才发现配置没法执行。 */
    private void validateTaskFields(ScheduleService.Create task) {
        Checks.isTrue(
            task != null && task.content() != null && !task.content().isBlank()
                && task.content().length() <= ScheduleLimits.MAX_CONTENT_CHARS,
            "请填写有效任务目标");
        Checks.isTrue(
            task.name() != null && !task.name().isBlank() && task.name().length() <= ScheduleLimits.MAX_NAME_CHARS,
            "任务名称为 1–" + ScheduleLimits.MAX_NAME_CHARS + " 字");
        ZoneId.of(task.timezone() == null ? ScheduleLimits.DEFAULT_TIMEZONE : task.timezone());
    }

    private void validateSourceSession(String sourceSessionId) {
        var source = sessions.find(Objects.toString(sourceSessionId, ""))
            .orElseThrow(() -> new IllegalArgumentException("来源对话不存在"));
        Checks.isTrue(!source.isSide(), "请从主对话创建计划");
    }

    private static ScheduleService.Create withSourceSession(ScheduleService.Create task, String sourceSessionId) {
        return new ScheduleService.Create(task.name(), sourceSessionId, task.content(), task.runAt(), task.timezone(),
            task.requirements(), task.skill(), task.fullAccess(), task.isolated(), task.requireResearch(),
            task.modelProfileId(), task.reasoningEffort());
    }

    private static ScheduleService.Create withRunAt(ScheduleService.Create task, Instant runAt) {
        return new ScheduleService.Create(task.name(), task.sourceSessionId(), task.content(), runAt, task.timezone(),
            task.requirements(), task.skill(), task.fullAccess(), task.isolated(), task.requireResearch(),
            task.modelProfileId(), task.reasoningEffort());
    }

    private static ScheduleService.Create withModelOptions(ScheduleService.Create task, String modelProfileId,
        String reasoningEffort) {
        return new ScheduleService.Create(task.name(), task.sourceSessionId(), task.content(), task.runAt(),
            task.timezone(), task.requirements(), task.skill(), task.fullAccess(), task.isolated(),
            task.requireResearch(), modelProfileId, reasoningEffort);
    }

    @Getter
    static class PlannedSeries {
        private final ScheduleService.Create task; // 规范化后的模板任务配置
        private final String cron; // 规范化后的 6 段 cron 表达式
        private final String timezone; // 生效时区 ID
        private final Instant nextAt; // 首次或下一次触发时刻
        private final String sourceWorkspace; // 来源会话对应的工作区路径
        private final String modelProfileId; // 模型预设 ID
        private final String reasoningEffort; // 推理力度档位

        PlannedSeries(ScheduleService.Create task, String cron, String timezone, Instant nextAt, String sourceWorkspace,
            String modelProfileId, String reasoningEffort) {
            this.task = task;
            this.cron = cron;
            this.timezone = timezone;
            this.nextAt = nextAt;
            this.sourceWorkspace = sourceWorkspace;
            this.modelProfileId = modelProfileId;
            this.reasoningEffort = reasoningEffort;
        }
    }

    @Getter
    private static class ResolvedWindow {
        private final ScheduleService.Create task; // 回填首次时刻后的任务配置
        private final String cron; // 校验并规范化后的 cron 表达式
        private final Instant nextAt; // 计算出的下次触发时刻

        ResolvedWindow(ScheduleService.Create task, String cron, Instant nextAt) {
            this.task = task;
            this.cron = cron;
            this.nextAt = nextAt;
        }
    }
}
