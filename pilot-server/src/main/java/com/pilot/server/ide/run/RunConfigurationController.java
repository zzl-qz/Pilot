package com.pilot.server.ide.run;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

/**
 * JetBrains 风格 IDE Run Configurations HTTP 接口：探测列表、自定义增删改与运行/调试/重启/停止控制。
 */
@RestController
@RequestMapping("/api/sessions/{id}/ide/run-configs")
@RequiredArgsConstructor
public class RunConfigurationController {
    private final RunConfigurationService service;

    @GetMapping
    public RunConfigurationService.RunConfigsSnapshot list(@PathVariable String id) {
        return service.list(id);
    }

    @PostMapping
    public RunConfiguration save(@PathVariable String id,
        @RequestBody(required = false) RunConfigurationService.SaveRequest request) {
        return service.save(id, request);
    }

    @DeleteMapping("/{configId}")
    public RunConfigurationService.DeleteResult delete(@PathVariable String id, @PathVariable String configId,
        @RequestParam(defaultValue = "false") boolean hide) {
        return service.delete(id, configId, hide);
    }

    @PostMapping("/{configId}/start")
    public RunConfigurationService.StartRunResult start(@PathVariable String id, @PathVariable String configId,
        @RequestBody(required = false) RunConfigurationService.StartRequest request) {
        return service.start(id, configId, request);
    }

    @PostMapping("/{configId}/restart")
    public RunConfigurationService.StartRunResult restart(@PathVariable String id, @PathVariable String configId,
        @RequestBody(required = false) RunConfigurationService.StartRequest request) {
        return service.restart(id, configId, request);
    }

    @PostMapping("/{configId}/stop")
    public RunConfigurationService.StopRunResult stop(@PathVariable String id, @PathVariable String configId) {
        return service.stop(id, configId);
    }
}
