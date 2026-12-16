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
import java.util.UUID;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/** 周期只产生一次性任务；隔离、唤醒、预算和核验仍由 ScheduleService 负责。 */
@Service
@Slf4j
public class RecurringScheduleService {
    public record Series(String id, String name, ScheduleService.Create task, String cron, String timezone,
        String misfire, String state, Instant nextAt, String activeId, int occurrences, String message, long version,
        String sourceWorkspace, String modelProfileId, String reasoningEffort) {
        public Series {
            modelProfileId = ScheduleLimits.firstNonBlank(modelProfileId, task == null ? null : task.modelProfileId());
            reasoningEffort =
                ScheduleLimits.firstNonBlank(reasoningEffort, task == null ? null : task.reasoningEffort());
        }
    }

    public record Create(ScheduleService.Create task, String cron, String misfire, String workspace,
        String modelProfileId, String reasoningEffort) {
        public Create(ScheduleService.Create task, String cron, String misfire, String workspace) {
            this(task, cron, misfire, workspace, null, null);
        }

        public Create(ScheduleService.Create task, String cron, String misfire) {
            this(task, cron, misfire, null, null, null);
        }
    }

    public record StarterTemplate(String id, String name, String description, String cron, String misfire,
        String prompt, boolean isolated, boolean requireResearch) {
    }

    public record Template(String id, String name, long version, ScheduleService.Create task, Instant updatedAt) {
    }

    public record Times(Instant runAt, List<Instant> next, String timezone) {
    }

    /** AutomationStore 里两类文档的分类名，已落库，不能改。 */
    private static final String SERIES_KIND = "series";
    private static final String TEMPLATE_KIND = "template";
    private static final String SERIES_ID_PREFIX = "series_";
    private static final String TEMPLATE_ID_PREFIX = "template_";

    private final AutomationStore store;
    private final ObjectMapper mapper;
    private final ScheduleService schedules;
    private final SessionService sessions;
    private final Clock clock;
    private volatile boolean ready;
    private DataMaintenance maintenance = new DataMaintenance();

    @org.springframework.beans.factory.annotation.Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.maintenance = dataDir.maintenance();
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RecurringScheduleService(AutomationStore store, ObjectMapper mapper, ScheduleService schedules,
        SessionService sessions) {
        this(store, mapper, schedules, sessions, Clock.systemUTC());
    }

    public RecurringScheduleService(AutomationStore store, ObjectMapper mapper, ScheduleService schedules,
        SessionService sessions, Clock clock) {
        this.store = store;
        this.mapper = mapper;
        this.schedules = schedules;
        this.sessions = sessions;
        this.clock = clock;
    }

    public List<Series> list() {
        return store.list(SERIES_KIND).stream().map(d -> mapper.readValue(d.payload(), Series.class)).toList();
    }

    public Series get(String id) {
        return store.get(SERIES_KIND, id).map(d -> mapper.readValue(d.payload(), Series.class))
            .orElseThrow(() -> new IllegalArgumentException("周期计划不存在"));
    }

    public synchronized Series create(Create input) {
        Checks.isNotNull(input, () -> new IllegalArgumentException("缺少周期配置"));
        ScheduleService.Create resolvedTask = resolveSourceTask(input);
        validateTask(resolvedTask);
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(
            ScheduleLimits.firstNonBlank(input.modelProfileId(), resolvedTask.modelProfileId()));
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(
            ScheduleLimits.firstNonBlank(input.reasoningEffort(), resolvedTask.reasoningEffort()));
        resolvedTask = withModelOptions(resolvedTask, modelProfileId, reasoningEffort);
        ZoneId zone =
            ZoneId.of(resolvedTask.timezone() == null ? ScheduleLimits.DEFAULT_TIMEZONE : resolvedTask.timezone());
        Instant firstRunAt = resolvedTask.runAt();
        String cron;
        if (firstRunAt == null) {
            // 未显式指定首次时刻时，直接按 cron 推导下一次触发时刻，支持从模板一键创建周期任务。
            cron = validateCron(input.cron(), clock.instant(), zone);
            var next = nextTime(CronExpression.parse(cron), clock.instant().atZone(zone));
            Checks.isNotNull(next, () -> new IllegalArgumentException("表达式没有后续执行时间"));
            firstRunAt = next.toInstant();
            resolvedTask = withRunAt(resolvedTask, firstRunAt);
        } else {
            Checks.isTrue(firstRunAt.isAfter(clock.instant()), () -> new IllegalArgumentException("首次时间必须在未来"));
            Checks.isTrue(!repeatedTime(firstRunAt.atZone(zone)),
                () -> new IllegalArgumentException("夏令时重复时刻只执行第一次，请重新预览首次时间"));
            cron = validateCron(input.cron(), firstRunAt, zone);
        }
        Checks.isTrue(WireEnum.in(input.misfire(), MisfirePolicy.values()),
            () -> new IllegalArgumentException("请选择错过执行策略"));
        Series row = new Series(SERIES_ID_PREFIX + UUID.randomUUID(), resolvedTask.name(), resolvedTask, cron,
            zone.getId(), input.misfire(), SeriesState.ACTIVE.name(), firstRunAt, null, 0, "等待首次执行", 1,
            sessions.find(resolvedTask.sourceSessionId()).orElseThrow().workspace(), modelProfileId, reasoningEffort);
        Checks.isTrue(store.put(SERIES_KIND, row.id(), 0, mapper.writeValueAsString(row)),
            () -> new IllegalStateException("周期计划已存在"));
        return row;
    }

    /** 原地更新周期任务的表达式、任务指令、模型配置、工作区与错过策略，无需删除重建。 */
    public synchronized Series update(String id, long version, Create input) {
        var old = get(id);
        Checks.isTrue(old.version() == version, () -> new IllegalStateException("周期计划已变化，请刷新"));
        Checks.isTrue(!SeriesState.CANCELLED.is(old.state()), () -> new IllegalStateException("计划已取消"));
        Checks.isNotNull(input, () -> new IllegalArgumentException("缺少周期配置"));
        Checks.isNotNull(input.task(), () -> new IllegalArgumentException("请填写有效任务目标"));
        validateTaskFields(input.task());
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(
            ScheduleLimits.firstNonBlank(input.modelProfileId(), input.task().modelProfileId()));
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(
            ScheduleLimits.firstNonBlank(input.reasoningEffort(), input.task().reasoningEffort()));
        ZoneId zone = ZoneId.of(input.task().timezone() == null ? old.timezone() : input.task().timezone());
        ScheduleService.Create mergedTask = withModelOptions(input.task(), modelProfileId, reasoningEffort);
        Instant nextAt = mergedTask.runAt();
        String cron;
        if (nextAt == null) {
            cron = validateCron(input.cron(), clock.instant(), zone);
            var next = nextTime(CronExpression.parse(cron), clock.instant().atZone(zone));
            Checks.isNotNull(next, () -> new IllegalArgumentException("表达式没有后续执行时间"));
            nextAt = next.toInstant();
            mergedTask = withRunAt(mergedTask, nextAt);
        } else {
            Checks.isTrue(nextAt.isAfter(clock.instant()), () -> new IllegalArgumentException("首次时间必须在未来"));
            Checks.isTrue(!repeatedTime(nextAt.atZone(zone)),
                () -> new IllegalArgumentException("夏令时重复时刻只执行第一次，请重新预览首次时间"));
            cron = validateCron(input.cron(), nextAt, zone);
        }
        Checks.isTrue(WireEnum.in(input.misfire(), MisfirePolicy.values()),
            () -> new IllegalArgumentException("请选择错过执行策略"));
        String sourceSessionId = resolveUpdatedSourceSession(old, mergedTask, input.workspace());
        mergedTask = withSourceSession(mergedTask, sourceSessionId);
        String workspace = sessions.find(sourceSessionId).orElseThrow().workspace();
        Series updated = new Series(old.id(), mergedTask.name(), mergedTask, cron, zone.getId(), input.misfire(),
            old.state(), nextAt, old.activeId(), old.occurrences(), "周期配置已更新", old.version() + 1, workspace,
            modelProfileId, reasoningEffort);
        Checks.isTrue(store.put(SERIES_KIND, updated.id(), old.version(), mapper.writeValueAsString(updated)),
            () -> new IllegalStateException("周期计划已变化，请刷新"));
        return updated;
    }

    private String resolveUpdatedSourceSession(Series old, ScheduleService.Create task, String requestedWorkspace) {
        String requested = requestedWorkspace == null ? "" : requestedWorkspace.strip();
        String explicitSource = task.sourceSessionId() == null ? "" : task.sourceSessionId().strip();
        String candidateId = explicitSource.isEmpty() ? old.task().sourceSessionId() : explicitSource;
        if (requested.isEmpty()) {
            validateSourceSession(candidateId);
            return candidateId;
        }
        var existing = sessions.find(candidateId);
        if (existing.isPresent() && !existing.get().isSide() && Objects.equals(existing.get().workspace(), requested)) {
            return candidateId;
        }
        String title = task.name() == null || task.name().isBlank() ? "周期任务" : task.name().strip();
        return sessions.createSession(title, requested).id();
    }

    /** 内置常用研发周期任务模板（如每日分拣 issue、起草 PR、夜间回归、多会话巡检），可直接实例化为工作区 Cron 任务。 */
    public List<StarterTemplate> starterTemplates() {
        return List.of(
            new StarterTemplate("daily-issue-triage", "每日 Issue 与待办分拣",
                "每个工作日早上扫描仓库未解决的问题、TODO/FIXME 与最近失败记录，按优先级与模块输出分拣摘要。", "0 9 * * 1-5", MisfirePolicy.SKIP.name(),
                "请扫描当前工作区最近的变更、未处理的 TODO/FIXME 与错误日志（如仓库配置了 gh/git 历史也一并检查），按 P0/P1/P2 优先级分拣并输出今日待处理清单。", false, false),
            new StarterTemplate("daily-pr-draft", "每日变更汇总与 PR 草稿", "每个工作日傍晚汇总当日提交与改动，运行核心验证并生成结构化 PR 描述草稿与风险检查项。",
                "0 18 * * 1-5", MisfirePolicy.SKIP.name(),
                "请检查当前分支自上次同步以来的变更与测试状态，运行核心构建/测试验证，输出一份可直接用于提交的 PR 描述草稿（包含背景、改动清单、测试结果与潜在风险）。", true, false),
            new StarterTemplate("nightly-regression", "夜间回归测试与修复建议", "每日凌晨在隔离工作区执行构建与自动化回归测试，归类失败用例并给出根因分析与修复建议。",
                "0 2 * * *", MisfirePolicy.SKIP.name(), "请在隔离工作区执行仓库的构建与核心测试套件；若全部通过请汇报简洁摘要，若有失败请提取报错流、定位根因并给出具体修复方案。",
                true, false),
            new StarterTemplate("multi-session-patrol", "多会话看门狗与项目健康定时巡检",
                "每 30 分钟触发一次多会话看门狗巡检，汇总活跃委派会话状态与停滞/失败/待审批告警，必要时发起纠偏或提醒用户。", "*/30 * * * *", MisfirePolicy.SKIP.name(),
                "请先调用 delegate_session(action=\"patrol\") 与 delegate_session(action=\"status\") 巡检全部活跃委派会话与看门狗告警，识别停滞、失败或待审批任务并按需纠偏或汇总提醒用户；如无进展或已达上限请停止重试并明确告知阻塞原因，严禁重复无进展重试。",
                false, false));
    }

    private ScheduleService.Create resolveSourceTask(Create input) {
        var task = input.task();
        if (task == null) {
            return null;
        }
        boolean hasSource = task.sourceSessionId() != null && !task.sourceSessionId().isBlank();
        if (hasSource || input.workspace() == null || input.workspace().isBlank()) {
            return task;
        }
        String title = task.name() == null || task.name().isBlank() ? "周期任务" : task.name().strip();
        var dedicated = sessions.createSession(title, input.workspace().strip());
        return withSourceSession(task, dedicated.id());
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

    private void validateTask(ScheduleService.Create task) {
        validateTaskFields(task);
        validateSourceSession(task.sourceSessionId());
    }

    private void validateTaskFields(ScheduleService.Create task) {
        Checks.isTrue(
            task != null && task.content() != null && !task.content().isBlank()
                && task.content().length() <= ScheduleLimits.MAX_CONTENT_CHARS,
            () -> new IllegalArgumentException("请填写有效任务目标"));
        Checks.isTrue(
            task.name() != null && !task.name().isBlank() && task.name().length() <= ScheduleLimits.MAX_NAME_CHARS,
            () -> new IllegalArgumentException("任务名称为 1–" + ScheduleLimits.MAX_NAME_CHARS + " 字"));
        ZoneId.of(task.timezone() == null ? ScheduleLimits.DEFAULT_TIMEZONE : task.timezone());
    }

    private void validateSourceSession(String sourceSessionId) {
        var source = sessions.find(Objects.toString(sourceSessionId, ""))
            .orElseThrow(() -> new IllegalArgumentException("来源对话不存在"));
        Checks.isTrue(!source.isSide(), () -> new IllegalArgumentException("请从主对话创建计划"));
    }

    /** 兼容标准 5 段 Unix cron（自动前置秒字段 0）与 Spring 6 段 cron，并禁止短于一分钟或每秒触发。 */
    static String validateCron(String cron, Instant start, ZoneId zone) {
        Checks.isTrue(cron != null && !cron.isBlank() && cron.length() <= ScheduleLimits.MAX_CRON_CHARS,
            () -> new IllegalArgumentException("请填写 5 段或 6 段 cron 表达式"));
        String normalized = normalizeCron(cron);
        var expression = CronExpression.parse(normalized);
        var first = nextTime(expression, start.atZone(zone));
        var second = first == null ? null : nextTime(expression, first);
        Checks.isTrue(first != null && second != null, () -> new IllegalArgumentException("表达式没有后续执行时间"));
        Checks.isTrue(Duration.between(first, second).getSeconds() >= ScheduleLimits.MIN_PERIOD_SECONDS,
            () -> new IllegalArgumentException("周期不能短于一分钟"));
        // 限制秒字段，避免复杂表达式局部出现每秒触发。
        Checks.isTrue(normalized.split("\\s+")[0].matches("[0-5]?[0-9]"),
            () -> new IllegalArgumentException("秒字段须为一个固定值（0–59）"));
        return normalized;
    }

    static String normalizeCron(String raw) {
        String trimmed = raw.trim();
        String[] parts = trimmed.split("\\s+");
        if (parts.length == 5) {
            return "0 " + String.join(" ", parts);
        }
        return trimmed;
    }

    /** 同一个本地时刻只取较早偏移；预览、在线调度和离线恢复共用此规则。 */
    private static ZonedDateTime nextTime(CronExpression expression, ZonedDateTime after) {
        var next = expression.next(after);
        while (next != null && repeatedTime(next)) {
            next = expression.next(next);
        }
        return next;
    }

    private static boolean repeatedTime(ZonedDateTime time) {
        return !time.getOffset().equals(time.withEarlierOffsetAtOverlap().getOffset());
    }

    public Times times(String localTime, String timezone, String cron) {
        Checks.isTrue(localTime != null && !localTime.isBlank() && timezone != null && !timezone.isBlank(),
            () -> new IllegalArgumentException("请填写执行时间和时区"));
        ZoneId zone = ZoneId.of(timezone);
        LocalDateTime local = LocalDateTime.parse(localTime);
        var offsets = zone.getRules().getValidOffsets(local);
        Checks.isTrue(!offsets.isEmpty(), () -> new IllegalArgumentException("该时区在夏令时切换中不存在此时间，请选择其他时间"));
        Instant first = local.atOffset(offsets.getFirst()).toInstant();
        List<Instant> next = new ArrayList<>();
        next.add(first);
        if (cron != null && !cron.isBlank()) {
            var expr = CronExpression.parse(validateCron(cron, first, zone));
            var at = first.atZone(zone);
            for (int i = 0; i < ScheduleLimits.PREVIEW_OCCURRENCES; i++) {
                at = nextTime(expr, at);
                if (at == null) {
                    break;
                }
                next.add(at.toInstant());
            }
        }
        return new Times(first, List.copyOf(next), timezone);
    }

    /** 立刻为活跃周期计划生成并派发一次即时任务；绝不打乱原 Cron 下次计划时间。 */
    public synchronized ScheduledTask runNow(String seriesId) {
        return triggerImmediate(get(seriesId));
    }

    public synchronized Series control(String id, long version, String action) {
        var old = get(id);
        Checks.isTrue(old.version() == version, () -> new IllegalStateException("周期计划已变化，请刷新"));
        Checks.isTrue(!SeriesState.CANCELLED.is(old.state()), () -> new IllegalStateException("计划已取消"));
        Checks.isNotNull(action, () -> new IllegalArgumentException("缺少操作"));
        ScheduleAction parsed = ScheduleAction.parse(action);
        if (parsed == ScheduleAction.RUN_NOW) {
            triggerImmediate(old);
            return get(id);
        }
        SeriesState state = switch (parsed) {
            case PAUSE -> SeriesState.PAUSED;
            case RESUME -> SeriesState.ACTIVE;
            case CANCEL -> SeriesState.CANCELLED;
            // 周期计划不支持改时间，和不认识的操作一样拒绝。
            default -> throw new IllegalArgumentException("不支持的操作");
        };
        // 控制未来轮次，不中止当前任务；当前轮次在定时任务列表单独暂停/取消。
        return replace(old, state, old.nextAt(), old.activeId(), old.occurrences(),
            state == SeriesState.ACTIVE ? "已恢复；按错过策略继续" : "未来轮次已" + (state == SeriesState.PAUSED ? "暂停" : "取消"));
    }

    private ScheduledTask triggerImmediate(Series row) {
        Checks.isTrue(!SeriesState.CANCELLED.is(row.state()), () -> new IllegalStateException("计划已取消"));
        Checks.isTrue(SeriesState.ACTIVE.is(row.state()), () -> new IllegalStateException("只有启用的周期计划可以立即运行"));
        if (row.activeId() != null && !schedules.occurrenceFinished(row.activeId())) {
            throw new IllegalStateException("该周期计划已有正在执行的轮次，请等待当前轮次结束");
        }
        if (row.activeId() != null) {
            schedules.cleanupOccurrenceWorkspace(row.activeId());
        }
        var task = row.task();
        var source = sessions.find(task.sourceSessionId()).orElseThrow(() -> new IllegalArgumentException("来源对话已删除"));
        Checks.isTrue(Objects.equals(source.workspace(), row.sourceWorkspace()),
            () -> new IllegalArgumentException("来源工作区已改变，请核对后重建周期计划"));
        Instant now = clock.instant();
        String key = row.id() + "_manual_" + UUID.randomUUID();
        var created = schedules.createOccurrence(new ScheduleService.Create(task.name(), task.sourceSessionId(),
            task.content(), now, row.timezone(), task.requirements(), task.skill(), task.fullAccess(), task.isolated(),
            task.requireResearch(), row.modelProfileId(), row.reasoningEffort()), key, true);
        var dispatched = schedules.runNow(created.id());
        // 保留原 nextAt 不变，确保手动触发绝不打乱 Cron 周期排期。
        replace(row, SeriesState.ACTIVE, row.nextAt(), dispatched.id(), row.occurrences() + 1,
            "已立即触发第 " + (row.occurrences() + 1) + " 轮；下次计划时间不变");
        return dispatched;
    }

    private Series replace(Series old, SeriesState state, Instant next, String active, int count, String message) {
        var row = new Series(old.id(), old.name(), old.task(), old.cron(), old.timezone(), old.misfire(), state.name(),
            next, active, count, message, old.version() + 1, old.sourceWorkspace(), old.modelProfileId(),
            old.reasoningEffort());
        Checks.isTrue(store.put(SERIES_KIND, row.id(), old.version(), mapper.writeValueAsString(row)),
            () -> new IllegalStateException("周期计划已变化，请刷新"));
        return row;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        ready = true;
    }

    @Scheduled(fixedDelayString = ScheduleLimits.POLL_DELAY)
    public void poll() {
        if (ready) {
            maintenance.whenAvailable(this::tick);
        }
    }

    public void tick() {
        for (var row : list()) {
            try {
                advance(row);
            } catch (IllegalArgumentException e) {
                try {
                    var latest = get(row.id());
                    if (latest.version() == row.version()) {
                        replace(latest, SeriesState.ERROR, latest.nextAt(), latest.activeId(), latest.occurrences(),
                            "创建轮次失败：" + e.getMessage());
                    }
                } catch (RuntimeException failure) {
                    log.warn("周期计划 {} 无法保存错误状态，稍后重试", row.id(), failure);
                }
            } catch (RuntimeException e) {
                // 轮次可能已经落库。保留稳定 ID，下一次扫描恢复该轮，不能把暂时故障变成永久停调。
                log.warn("周期计划 {} 暂时不可用，保留轮次后重试", row.id(), e);
            }
        }
    }

    private synchronized void advance(Series snapshot) {
        var row =
            store.get(SERIES_KIND, snapshot.id()).map(d -> mapper.readValue(d.payload(), Series.class)).orElse(null);
        if (row == null || !SeriesState.ACTIVE.is(row.state())) {
            return;
        }
        Instant now = clock.instant();
        if (row.nextAt().isAfter(now)) {
            return;
        }
        if (row.activeId() != null && !schedules.occurrenceFinished(row.activeId())) {
            return;
        }
        if (row.activeId() != null) {
            schedules.cleanupOccurrenceWorkspace(row.activeId());
        }
        ZoneId zone = ZoneId.of(row.timezone());
        var next = nextTime(CronExpression.parse(row.cron()), now.atZone(zone));
        if (next == null) {
            replace(row, SeriesState.ERROR, row.nextAt(), row.activeId(), row.occurrences(), "没有后续执行时间");
            return;
        }
        String key = row.id() + "_" + row.nextAt().toEpochMilli();
        var existing = schedules.findOccurrence(key);
        if (existing.isPresent()) {
            replace(row, SeriesState.ACTIVE, next.toInstant(), key, row.occurrences() + 1, "已恢复已创建的轮次，未重复投递");
            return;
        }
        if (repeatedTime(row.nextAt().atZone(zone))) {
            replace(row, SeriesState.ACTIVE, next.toInstant(), row.activeId(), row.occurrences(), "已跳过夏令时重复时刻");
            return;
        }
        if (MisfirePolicy.SKIP.is(row.misfire())
            && Duration.between(row.nextAt(), now).getSeconds() > ScheduleLimits.MISFIRE_GRACE_SECONDS) {
            replace(row, SeriesState.ACTIVE, next.toInstant(), row.activeId(), row.occurrences(), "已跳过错过的轮次");
            return;
        }
        var task = row.task();
        var source = sessions.find(task.sourceSessionId()).orElseThrow(() -> new IllegalArgumentException("来源对话已删除"));
        Checks.isTrue(Objects.equals(source.workspace(), row.sourceWorkspace()),
            () -> new IllegalArgumentException("来源工作区已改变，请核对后重建周期计划"));
        var job = schedules.createOccurrence(new ScheduleService.Create(task.name(), task.sourceSessionId(),
            task.content(), now.plusSeconds(1), row.timezone(), task.requirements(), task.skill(), task.fullAccess(),
            task.isolated(), task.requireResearch(), row.modelProfileId(), row.reasoningEffort()), key, true);
        replace(row, SeriesState.ACTIVE, next.toInstant(), job.id(), row.occurrences() + 1,
            "已创建第 " + (row.occurrences() + 1) + " 轮；同一计划不重叠执行");
    }

    public List<Template> templates() {
        return store.list(TEMPLATE_KIND).stream().map(d -> mapper.readValue(d.payload(), Template.class)).toList();
    }

    public synchronized Template saveTemplate(String id, long version, String name, ScheduleService.Create task) {
        Checks.isTrue(task != null && task.content() != null && !task.content().isBlank()
            && task.content().length() <= ScheduleLimits.MAX_CONTENT_CHARS && name != null && !name.isBlank()
            && name.length() <= ScheduleLimits.MAX_NAME_CHARS, () -> new IllegalArgumentException("请填写模板名称和目标"));
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(task.modelProfileId());
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(task.reasoningEffort());
        if (id == null) {
            Checks.isTrue(version == 0, () -> new IllegalArgumentException("新模板版本应为 0"));
            id = TEMPLATE_ID_PREFIX + UUID.randomUUID();
        }
        // 模板只保存内容和策略，不绑定来源会话或旧执行时间。
        var payload = new ScheduleService.Create(task.name(), null, task.content(), null, task.timezone(),
            task.requirements(), task.skill(), task.fullAccess(), task.isolated(), task.requireResearch(),
            modelProfileId, reasoningEffort);
        var row = new Template(id, name, version + 1, payload, clock.instant());
        Checks.isTrue(store.put(TEMPLATE_KIND, id, version, mapper.writeValueAsString(row)),
            () -> new IllegalStateException("模板已更新，请刷新后重试"));
        return row;
    }

    public void deleteTemplate(String id, long version) {
        Checks.isTrue(store.delete(TEMPLATE_KIND, id, version), () -> new IllegalStateException("模板已变化，请刷新"));
    }
}
