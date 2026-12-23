package com.pilot.server.ide.run;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;

/**
 * JetBrains 风格 IDE Run Configurations HTTP 接口：探测列表、自定义增删改、端口冲突释放与运行/调试/重启/停止控制。
 */
@RestController
@RequestMapping("/api/sessions/{id}/ide/run-configs")
public class RunConfigurationController {

    private final RunConfigurationService service; // 运行配置业务编排服务
    private final PortConflictResolver portResolver; // 本机端口冲突探测与释放服务

    public RunConfigurationController(RunConfigurationService service, PortConflictResolver portResolver) {
        this.service = Checks.isNotNull(service, "service 不能为空");
        this.portResolver = Checks.isNotNull(portResolver, "portResolver 不能为空");
    }

    /** 列出工作区运行配置与当前活跃任务 */
    @GetMapping
    public RunConfigurationService.RunConfigsSnapshot list(@PathVariable String id) {
        return service.list(id);
    }

    /** 查询指定本地 TCP 端口的占用进程信息 */
    @GetMapping("/port/{port}")
    public Map<String, Object> inspectPort(@PathVariable String id, @PathVariable int port) {
        service.list(id);
        return portResolver.inspectPort(port)
            .<Map<String, Object>>map(occ -> Map.of("occupied", true, "port", occ.port(), "pid", occ.pid(),
                "processName", occ.processName(), "selfProcess", occ.selfProcess()))
            .orElseGet(() -> Map.of("occupied", false, "port", port));
    }

    /** 安全释放占用指定本地 TCP 端口的外部进程 */
    @PostMapping("/port/{port}/release")
    public PortConflictResolver.PortReleaseResult releasePort(@PathVariable String id, @PathVariable int port) {
        service.list(id);
        return portResolver.releasePort(port);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> onBadRequest(IllegalArgumentException error) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, error.getMessage() == null ? "非法请求参数" : error.getMessage());
    }

    /** 新增或覆盖自定义运行配置 */
    @PostMapping
    public RunConfiguration save(@PathVariable String id,
        @RequestBody(required = false) RunConfigurationService.SaveRequest request) {
        return service.save(id, request);
    }

    /** 删除自定义配置、恢复自动探测项或隐藏自动探测项 */
    @DeleteMapping("/{configId}")
    public RunConfigurationService.DeleteResult delete(@PathVariable String id, @PathVariable String configId,
        @RequestParam(defaultValue = "false") boolean hide) {
        return service.delete(id, configId, hide);
    }

    /** 启动单个或复合运行配置（普通运行或调试模式） */
    @PostMapping("/{configId}/start")
    public RunConfigurationService.StartRunResult start(@PathVariable String id, @PathVariable String configId,
        @RequestBody(required = false) RunConfigurationService.StartRequest request) {
        return service.start(id, configId, request);
    }

    /** 停止旧进程并重新启动目标运行配置 */
    @PostMapping("/{configId}/restart")
    public RunConfigurationService.StartRunResult restart(@PathVariable String id, @PathVariable String configId,
        @RequestBody(required = false) RunConfigurationService.StartRequest request) {
        return service.restart(id, configId, request);
    }

    /** 停止目标运行配置关联的全部活跃进程 */
    @PostMapping("/{configId}/stop")
    public RunConfigurationService.StopRunResult stop(@PathVariable String id, @PathVariable String configId) {
        return service.stop(id, configId);
    }
}
