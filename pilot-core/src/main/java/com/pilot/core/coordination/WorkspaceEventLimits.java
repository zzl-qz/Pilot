package com.pilot.core.coordination;

import com.pilot.kit.util.Checks;

/**
 * 工作区事件流的容量与背压上限：约束历史条数、历史字节数、单条事件大小、订阅数、队列长度与回放页大小
 */
public record WorkspaceEventLimits(int maxEvents, long maxBytes, int maxEventBytes, int maxSubscribers, int queueItems,
    int replayPageSize) {

    public WorkspaceEventLimits {
        Checks.isTrue(maxEvents >= 1 && maxBytes >= 1 && maxEventBytes >= 128 && maxSubscribers >= 1 && queueItems >= 1
            && replayPageSize >= 1, "工作区事件上限必须为正数，且单条事件上限至少 128 字节");
    }

    /**
     * 默认上限：2000 条 / 4 MiB 历史，单条 8 KiB，256 个订阅，每个队列 512 条，回放每页 256 条
     */
    public static WorkspaceEventLimits defaults() {
        return new WorkspaceEventLimits(2000, 4L * 1024 * 1024, 8 * 1024, 256, 512, 256);
    }
}
