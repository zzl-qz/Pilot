package com.pilot.server.workbench;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.security.AccessControl;

/**
 * 工作台首屏聚合接口：通过单次 GET /api/workbench/snapshot 替代启动期多次瀑布拉取。
 */
@RestController
@RequestMapping("/api/workbench")
public class WorkbenchSnapshotController {

    private final WorkbenchSnapshotService snapshotService; // 首屏聚合快照采集服务

    public WorkbenchSnapshotController(WorkbenchSnapshotService snapshotService) {
        this.snapshotService = Checks.isNotNull(snapshotService,
            () -> new NullPointerException("snapshotService 不能为空"));
    }

    /** 返回包含健康状态、配置设置、项目列表与会话列表的首屏聚合快照；无法识别来源时按远程失败关闭处理。 */
    @GetMapping("/snapshot")
    public WorkbenchSnapshotResponse getSnapshot(HttpServletRequest request) {
        boolean isLoopbackClient = request != null && AccessControl.isLoopback(request.getRemoteAddr());
        return snapshotService.captureSnapshot(isLoopbackClient);
    }
}
