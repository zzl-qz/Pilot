package com.pilot.server.results;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 结果收件箱接口：提供任务结果列表、详情核验、阅读处理回执与会话调研记录查询。
 */
@RestController
@RequestMapping("/api/results")
public class ResultInboxController {

    private final ResultInboxService service; // 结果收件箱聚合查询与标记服务

    public ResultInboxController(ResultInboxService service) {
        this.service = Checks.isNotNull(service, "ResultInboxService 不能为空");
    }

    @GetMapping
    public ResultInboxService.Page list() {
        return service.list();
    }

    @GetMapping("/{id}")
    public ResultInboxService.Detail detail(@PathVariable String id) {
        return service.detail(id);
    }

    public record Mark(String revision, String action) {
    }

    @PostMapping("/{id}/receipt")
    public ResultInboxService.Item mark(@PathVariable String id, @RequestBody Mark mark) {
        Checks.isTrue(mark != null && mark.revision() != null && mark.action() != null, "缺少结果版本或操作");
        return service.mark(id, mark.revision(), mark.action());
    }

    @GetMapping("/research/{sessionId}")
    public Object research(@PathVariable String sessionId) {
        return service.sessionResearch(sessionId);
    }
}
