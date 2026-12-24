package com.pilot.server.multi;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

/**
 * 工作区看板只读接口：按目录路径返回同一协调范围内全部相关会话的当前状态。
 */
@RestController
@RequestMapping("/api/workspaces")
public class WorkspaceOverviewController {

    private final WorkspaceOverviewService overviews; // 工作区聚合查询服务

    public WorkspaceOverviewController(WorkspaceOverviewService overviews) {
        this.overviews = Checks.isNotNull(overviews, "overviews 不能为空");
    }

    @GetMapping("/overview")
    public WorkspaceOverviewService.Overview overview(@RequestParam String path) {
        try {
            return overviews.overview(path);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }
}
