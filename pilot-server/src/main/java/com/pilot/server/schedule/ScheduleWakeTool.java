package com.pilot.server.schedule;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Tool;
import com.pilot.kit.util.Checks;

/**
 * {@code wait_until} 唤醒工具封装：供模型在外部条件未就绪时保存进度并预约下次唤醒时刻。
 */
class ScheduleWakeTool implements Tool {

    private final ScheduleService service; // 定时任务调度门面
    private final String sessionId; // 当前执行会话 ID

    ScheduleWakeTool(ScheduleService service, String sessionId) {
        this.service = Checks.isNotNull(service, "service 不能为空");
        this.sessionId = Checks.isNotNull(sessionId, "sessionId 不能为空");
    }

    @Override
    public String name() {
        return ToolNames.WAIT_UNTIL;
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public String description() {
        return "外部条件尚未就绪时，保存进度并预约下次唤醒。调用后本轮停止，不要 sleep 或反复轮询。时间为带时区的 ISO 8601；最少等待 " + ScheduleLimits.MIN_WAIT_SECONDS
            + " 秒。";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of("type", "object", "properties",
            Map.of("run_at", Map.of("type", "string"), "reason", Map.of("type", "string")), "required",
            List.of("run_at", "reason"));
    }

    @Override
    public String execute(Map<String, Object> args) {
        return service.waitUntil(sessionId, Instant.parse(Objects.toString(args.get("run_at"), "")),
            Objects.toString(args.get("reason"), ""));
    }
}
