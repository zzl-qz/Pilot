package com.pilot.server.observability;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.maintenance.RetentionService;

/**
 * 进程内运行指标接口：暴露运行成功率、失败码分布、压缩与工具调用次数。
 */
@RestController
@RequestMapping("/api/metrics")
public class MetricsController {

    private final RunMetrics metrics; // 进程内运行指标聚合器
    private final RetentionService retention; // 数据保留策略服务

    public MetricsController(RunMetrics metrics, RetentionService retention) {
        this.metrics = Checks.isNotNull(metrics, "metrics 不能为空");
        this.retention = Checks.isNotNull(retention, "retention 不能为空");
    }

    @GetMapping
    public MetricsResponse metrics() {
        return new MetricsResponse(metrics.snapshot(), retention.retentionDays());
    }

    public record MetricsResponse(RunMetrics.Snapshot metrics, int retentionDays) {
    }
}
