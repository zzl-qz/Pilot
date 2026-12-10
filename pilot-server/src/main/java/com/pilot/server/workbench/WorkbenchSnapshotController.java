// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.workbench;

import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.server.security.AccessControl;

/**
 * 工作台首屏聚合接口：通过单次 {@code GET /api/workbench/snapshot} 替代启动期多次瀑布拉取。
 */
@RestController
@RequestMapping("/api/workbench")
public class WorkbenchSnapshotController {
    private final WorkbenchSnapshotService snapshotService;

    /**
     * 构造工作台聚合快照控制器。
     *
     * <p>示例：{@code WorkbenchSnapshotController controller = new WorkbenchSnapshotController(service);}
     */
    public WorkbenchSnapshotController(WorkbenchSnapshotService snapshotService) {
        this.snapshotService = Objects.requireNonNull(snapshotService,
            "snapshotService null is invalid: expected WorkbenchSnapshotService");
    }

    /**
     * 返回包含健康状态、配置设置、项目列表与会话列表的首屏聚合快照；无法识别来源时按远程处理（失败关闭）。
     *
     * <p>示例：{@code WorkbenchSnapshotResponse response = controller.getSnapshot(httpRequest);}
     */
    @GetMapping("/snapshot")
    public WorkbenchSnapshotResponse getSnapshot(HttpServletRequest request) {
        boolean isLoopbackClient = request != null && AccessControl.isLoopback(request.getRemoteAddr());
        return snapshotService.captureSnapshot(isLoopbackClient);
    }
}
