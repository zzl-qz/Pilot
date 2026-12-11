package com.pilot.server.schedule;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/schedules")
@RequiredArgsConstructor
public class ScheduleController {
    private final ScheduleService schedules;

    @GetMapping
    public List<ScheduledTask> list() {
        return schedules.list();
    }

    @PostMapping
    public ScheduledTask create(@RequestBody ScheduleService.Create request) {
        return schedules.create(request);
    }

    @PutMapping("/{id}")
    public ScheduledTask update(@PathVariable String id, @RequestBody ScheduleService.Update request) {
        return schedules.update(id, request);
    }

    @PostMapping("/{id}/run-now")
    public ScheduledTask runNow(@PathVariable String id) {
        return schedules.runNow(id);
    }

    @GetMapping("/{id}/handoff")
    public Object handoffPreview(@PathVariable String id) {
        return schedules.handoffPreview(id);
    }

    public record Handoff(String revision) {
    }

    @PostMapping("/{id}/handoff")
    public ScheduledTask handoff(@PathVariable String id, @RequestBody Handoff body) {
        return schedules.handoff(id, body == null ? null : body.revision());
    }

    public record Control(String action, Instant runAt) {
    }

    @PostMapping("/{id}/control")
    public ScheduledTask control(@PathVariable String id, @RequestBody Control body) {
        Checks.isTrue(body != null && body.action() != null, () -> new IllegalArgumentException("缺少操作"));
        return schedules.control(id, body.action(), body.runAt());
    }
}
