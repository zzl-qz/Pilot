package com.pilot.server.schedule;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 周期任务调度服务：周期计划仅负责按 Cron 派生一次性任务与管理模板，
 * 隔离、唤醒、预算与核验继续由 {@link ScheduleService} 负责，Cron 解析与校验委托给 {@link RecurringCronPlanner}。
 */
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

    // AutomationStore 中已落库的文档分类名，不可变更
    private static final String SERIES_KIND = "series";
    private static final String TEMPLATE_KIND = "template";
    private static final String SERIES_ID_PREFIX = "series_";
    private static final String TEMPLATE_ID_PREFIX = "template_";

    private final AutomationStore store; // 周期计划与模板持久化存储
    private final ObjectMapper mapper; // JSON 编解码器
    private final ScheduleService schedules; // 一次性任务派生与回收门面
    private final SessionService sessions; // 来源会话核对服务
    private final Clock clock; // 调度时钟
    private final RecurringCronPlanner planner; // Cron 规划、时间预览与校验协作者
    private volatile boolean ready; // 应用就绪标记
    private DataMaintenance maintenance = new DataMaintenance(); // 数据维护窗口守卫

    @Autowired
    public RecurringScheduleService(AutomationStore store, ObjectMapper mapper, ScheduleService schedules,
        SessionService sessions) {
        this(store, mapper, schedules, sessions, Clock.systemUTC());
    }

    public RecurringScheduleService(AutomationStore store, ObjectMapper mapper, ScheduleService schedules,
        SessionService sessions, Clock clock) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.schedules = Checks.isNotNull(schedules, "schedules 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.planner = new RecurringCronPlanner(this.sessions, this.clock);
    }

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.maintenance = Checks.isNotNull(dataDir, "dataDir 不能为空").maintenance();
    }

    public List<Series> list() {
        return store.list(SERIES_KIND).stream().map(d -> mapper.readValue(d.payload(), Series.class)).toList();
    }

    public Series get(String id) {
        return store.get(SERIES_KIND, id).map(d -> mapper.readValue(d.payload(), Series.class))
            .orElseThrow(() -> new IllegalArgumentException("周期计划不存在"));
    }

    /** 新建时只记下下一次触发时间，到点再创建这一轮的执行任务。 */
    public synchronized Series create(Create input) {
        RecurringCronPlanner.PlannedSeries planned = planner.prepareCreate(input);
        Series row = new Series(SERIES_ID_PREFIX + UUID.randomUUID(), planned.getTask().name(), planned.getTask(),
            planned.getCron(), planned.getTimezone(), input.misfire(), SeriesState.ACTIVE.name(), planned.getNextAt(),
            null, 0, "等待首次执行", 1, planned.getSourceWorkspace(), planned.getModelProfileId(),
            planned.getReasoningEffort());
        Checks.isTrue(store.put(SERIES_KIND, row.id(), 0, mapper.writeValueAsString(row)),
            () -> new IllegalStateException("周期计划已存在"));
        return row;
    }

    /** 原地更新周期任务的表达式、任务指令、模型配置、工作区与错过策略，无需删除重建。 */
    public synchronized Series update(String id, long version, Create input) {
        var old = get(id);
        Checks.isTrue(old.version() == version, () -> new IllegalStateException("周期计划已变化，请刷新"));
        Checks.isTrue(!SeriesState.CANCELLED.is(old.state()), () -> new IllegalStateException("计划已取消"));

        RecurringCronPlanner.PlannedSeries planned = planner.prepareUpdate(old, input);
        Series updated = new Series(old.id(), planned.getTask().name(), planned.getTask(), planned.getCron(),
            planned.getTimezone(), input.misfire(), old.state(), planned.getNextAt(), old.activeId(), old.occurrences(),
            "周期配置已更新", old.version() + 1, planned.getSourceWorkspace(), planned.getModelProfileId(),
            planned.getReasoningEffort());
        Checks.isTrue(store.put(SERIES_KIND, updated.id(), old.version(), mapper.writeValueAsString(updated)),
            () -> new IllegalStateException("周期计划已变化，请刷新"));
        return updated;
    }

    public List<StarterTemplate> starterTemplates() {
        return RecurringCronPlanner.starterTemplates();
    }

    static String validateCron(String cron, Instant start, ZoneId zone) {
        return RecurringCronPlanner.validateCron(cron, start, zone);
    }

    static String normalizeCron(String raw) {
        return RecurringCronPlanner.normalizeCron(raw);
    }

    public Times times(String localTime, String timezone, String cron) {
        return RecurringCronPlanner.previewTimes(localTime, timezone, cron);
    }

    /** 立刻为活跃周期计划生成并派发一次即时任务，保留原 Cron 下次计划时间不变。 */
    public synchronized ScheduledTask runNow(String seriesId) {
        return triggerImmediate(get(seriesId));
    }

    /** 先核对页面拿到的版本，避免旧页面的暂停操作盖掉后来改过的计划。 */
    public synchronized Series control(String id, long version, String action) {
        var old = get(id);
        Checks.isTrue(old.version() == version, () -> new IllegalStateException("周期计划已变化，请刷新"));
        Checks.isTrue(!SeriesState.CANCELLED.is(old.state()), () -> new IllegalStateException("计划已取消"));
        Checks.isNotNull(action, "缺少操作");
        ScheduleAction parsed = ScheduleAction.parse(action);
        if (parsed == ScheduleAction.RUN_NOW) {
            triggerImmediate(old);
            return get(id);
        }
        SeriesState state = switch (parsed) {
            case PAUSE -> SeriesState.PAUSED;
            case RESUME -> SeriesState.ACTIVE;
            case CANCEL -> SeriesState.CANCELLED;
            // 周期计划不支持改时间，按不支持的操作拒绝
            default -> throw new IllegalArgumentException("不支持的操作");
        };
        // 控制仅作用于未来轮次，不中止当前已派发轮次
        return replace(old, state, old.nextAt(), old.activeId(), old.occurrences(),
            state == SeriesState.ACTIVE ? "已恢复；按错过策略继续" : "未来轮次已" + (state == SeriesState.PAUSED ? "暂停" : "取消"));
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

    /** 各计划分开处理，一条配置有误不能挡住同一轮的其他计划。 */
    public void tick() {
        for (var row : list()) {
            try {
                advance(row);
            } catch (IllegalArgumentException e) {
                recordSeriesError(row, e.getMessage());
            } catch (RuntimeException e) {
                // 轮次可能已经落库，保留稳定 ID 由下次扫描恢复，不把暂时故障变成永久停调
                log.warn("周期计划 {} 暂时不可用，保留轮次后重试", row.id(), e);
            }
        }
    }

    /** 只把错误记在出错的那个版本上，用户已经改好就别再标成失败。 */
    private void recordSeriesError(Series row, String reason) {
        try {
            var latest = get(row.id());
            if (latest.version() != row.version()) return;
            replace(latest, SeriesState.ERROR, latest.nextAt(), latest.activeId(), latest.occurrences(),
                "创建轮次失败：" + reason);
        } catch (RuntimeException failure) {
            log.warn("周期计划 {} 无法保存错误状态，稍后重试", row.id(), failure);
        }
    }

    public List<Template> templates() {
        return store.list(TEMPLATE_KIND).stream().map(d -> mapper.readValue(d.payload(), Template.class)).toList();
    }

    /** 模板保留要做的事和执行方式，重新使用时再指定在哪里、何时执行。 */
    public synchronized Template saveTemplate(String id, long version, String name, ScheduleService.Create task) {
        Checks.isTrue(task != null && task.content() != null && !task.content().isBlank()
            && task.content().length() <= ScheduleLimits.MAX_CONTENT_CHARS && name != null && !name.isBlank()
            && name.length() <= ScheduleLimits.MAX_NAME_CHARS, "请填写模板名称和目标");
        String modelProfileId = ScheduleLimits.normalizeModelProfileId(task.modelProfileId());
        String reasoningEffort = ScheduleLimits.normalizeReasoningEffort(task.reasoningEffort());
        if (id == null) {
            Checks.isTrue(version == 0, "新模板版本应为 0");
            id = TEMPLATE_ID_PREFIX + UUID.randomUUID();
        }
        // 模板只保存内容与策略，不绑定来源会话或旧执行时间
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

    /** 手动多跑一轮仍要等上一轮结束，但不占用下一次定时执行的名额。 */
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
        Checks.isTrue(Objects.equals(source.workspace(), row.sourceWorkspace()), "来源工作区已改变，请核对后重建周期计划");

        Instant now = clock.instant();
        String key = row.id() + "_manual_" + UUID.randomUUID();
        var created = schedules.createOccurrence(new ScheduleService.Create(task.name(), task.sourceSessionId(),
            task.content(), now, row.timezone(), task.requirements(), task.skill(), task.fullAccess(), task.isolated(),
            task.requireResearch(), row.modelProfileId(), row.reasoningEffort()), key, true);
        var dispatched = schedules.runNow(created.id());
        // 保持原 nextAt 不变，确保手动触发绝不打乱 Cron 周期排期
        replace(row, SeriesState.ACTIVE, row.nextAt(), dispatched.id(), row.occurrences() + 1,
            "已立即触发第 " + (row.occurrences() + 1) + " 轮；下次计划时间不变");
        return dispatched;
    }

    /** 到期后最多补建一轮，同一计划始终等上一轮结束再往下走。 */
    private synchronized void advance(Series snapshot) {
        // 列表读出来后用户可能暂停或删除了计划，先重新确认状态。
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

        // 从现在往后算下次时间，不逐轮追赶停机期间错过的所有时间点。
        ZoneId zone = ZoneId.of(row.timezone());
        var next = RecurringCronPlanner.nextTime(CronExpression.parse(row.cron()), now.atZone(zone));
        if (next == null) {
            replace(row, SeriesState.ERROR, row.nextAt(), row.activeId(), row.occurrences(), "没有后续执行时间");
            return;
        }

        // 用计划编号和原定时刻认出同一轮，中途重启也不会再建一份任务。
        String key = row.id() + "_" + row.nextAt().toEpochMilli();
        var existing = schedules.findOccurrence(key);
        if (existing.isPresent()) {
            replace(row, SeriesState.ACTIVE, next.toInstant(), key, row.occurrences() + 1, "已恢复已创建的轮次，未重复投递");
            return;
        }
        // 夏令时回拨重复的钟点和已经错过的执行时间分别判断。
        if (RecurringCronPlanner.repeatedTime(row.nextAt().atZone(zone))) {
            replace(row, SeriesState.ACTIVE, next.toInstant(), row.activeId(), row.occurrences(), "已跳过夏令时重复时刻");
            return;
        }
        if (MisfirePolicy.SKIP.is(row.misfire())
            && Duration.between(row.nextAt(), now).getSeconds() > ScheduleLimits.MISFIRE_GRACE_SECONDS) {
            replace(row, SeriesState.ACTIVE, next.toInstant(), row.activeId(), row.occurrences(), "已跳过错过的轮次");
            return;
        }

        // 创建前再核对来源目录，防止按旧指令在用户刚切换的项目里执行。
        var task = row.task();
        var source = sessions.find(task.sourceSessionId()).orElseThrow(() -> new IllegalArgumentException("来源对话已删除"));
        Checks.isTrue(Objects.equals(source.workspace(), row.sourceWorkspace()), "来源工作区已改变，请核对后重建周期计划");
        var job = schedules.createOccurrence(new ScheduleService.Create(task.name(), task.sourceSessionId(),
            task.content(), now.plusSeconds(1), row.timezone(), task.requirements(), task.skill(), task.fullAccess(),
            task.isolated(), task.requireResearch(), row.modelProfileId(), row.reasoningEffort()), key, true);
        replace(row, SeriesState.ACTIVE, next.toInstant(), job.id(), row.occurrences() + 1,
            "已创建第 " + (row.occurrences() + 1) + " 轮；同一计划不重叠执行");
    }

    /** 写入时核对原版本，调度和用户修改撞在一起时只能有一方成功。 */
    private Series replace(Series old, SeriesState state, Instant next, String active, int count, String message) {
        var row = new Series(old.id(), old.name(), old.task(), old.cron(), old.timezone(), old.misfire(), state.name(),
            next, active, count, message, old.version() + 1, old.sourceWorkspace(), old.modelProfileId(),
            old.reasoningEffort());
        Checks.isTrue(store.put(SERIES_KIND, row.id(), old.version(), mapper.writeValueAsString(row)),
            () -> new IllegalStateException("周期计划已变化，请刷新"));
        return row;
    }
}
