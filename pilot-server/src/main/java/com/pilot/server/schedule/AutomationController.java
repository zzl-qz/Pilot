package com.pilot.server.schedule;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 周期任务与模板管理接口：提供周期计划增改查控、立即运行、内置启动模板、时间预览与用户模板维护。
 */
@RestController
@RequestMapping("/api/automation")
public class AutomationController {

    private final RecurringScheduleService service; // 周期任务调度服务

    public AutomationController(RecurringScheduleService service) {
        this.service = Checks.isNotNull(service, "service 不能为空");
    }

    @GetMapping("/series")
    public Object list() {
        return service.list();
    }

    @PostMapping("/series")
    public Object create(@RequestBody RecurringScheduleService.Create input) {
        return service.create(input);
    }

    public record UpdateInput(long version, ScheduleService.Create task, String cron, String misfire, String workspace,
        String modelProfileId, String reasoningEffort) {
        public UpdateInput(long version, ScheduleService.Create task, String cron, String misfire, String workspace) {
            this(version, task, cron, misfire, workspace, null, null);
        }
    }

    @PutMapping("/series/{id}")
    public Object update(@PathVariable String id, @RequestBody UpdateInput input) {
        Checks.isNotNull(input, "缺少周期配置");
        return service.update(id, input.version(), new RecurringScheduleService.Create(input.task(), input.cron(),
            input.misfire(), input.workspace(), input.modelProfileId(), input.reasoningEffort()));
    }

    @GetMapping("/starters")
    public Object starters() {
        return service.starterTemplates();
    }

    public record Control(long version, String action) {
    }

    @PostMapping("/series/{id}")
    public Object control(@PathVariable String id, @RequestBody Control input) {
        Checks.isTrue(input != null && input.action() != null, "缺少操作");
        return service.control(id, input.version(), input.action());
    }

    @PostMapping("/series/{id}/run-now")
    public ScheduledTask runNow(@PathVariable String id) {
        return service.runNow(id);
    }

    public record TimeInput(String localTime, String timezone, String cron) {
    }

    @PostMapping("/times")
    public Object times(@RequestBody TimeInput input) {
        Checks.isNotNull(input, "请填写执行时间和时区");
        return service.times(input.localTime(), input.timezone(), input.cron());
    }

    @GetMapping("/templates")
    public Object templates() {
        return service.templates();
    }

    public record TemplateInput(String id, long version, String name, ScheduleService.Create task) {
    }

    @PostMapping("/templates")
    public Object template(@RequestBody TemplateInput input) {
        Checks.isNotNull(input, "请填写模板名称和目标");
        return service.saveTemplate(input.id(), input.version(), input.name(), input.task());
    }

    @DeleteMapping("/templates/{id}")
    public void remove(@PathVariable String id, @RequestParam long version) {
        service.deleteTemplate(id, version);
    }
}
