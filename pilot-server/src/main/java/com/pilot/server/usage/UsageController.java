package com.pilot.server.usage;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 用量聚合接口：提供设置页成本面板的日序列、会话 Top、模型分布与汇总数据
 */
@RestController
public class UsageController {

    private final UsageService usage; // 用量聚合服务

    public UsageController(UsageService usage) {
        this.usage = Checks.isNotNull(usage, "usage 不能为空");
    }

    /** 查询指定天数窗口内的聚合用量报告 */
    @GetMapping("/api/usage")
    public UsageService.UsageReport usage(@RequestParam(defaultValue = "30") int days) {
        return usage.report(days);
    }
}
