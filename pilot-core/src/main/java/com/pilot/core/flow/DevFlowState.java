// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.flow;

import java.util.List;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 研发状态机的不可变对外快照，供前端面板与恢复逻辑直接消费。
 */
public record DevFlowState(String flowId, DevTrack track, DevStage currentStage, List<DevStage> completedStages,
    String pauseReason, List<String> changedFiles) {
    public DevFlowState {
        String rawFlowId = flowId;
        flowId = Checks.isNotBlank(rawFlowId,
            () -> new IllegalArgumentException("Flow id \"" + rawFlowId + "\" is invalid: expected non-blank id"));
        Checks.isTrue(track != null && currentStage != null,
            () -> new IllegalArgumentException("Track or stage is null: expected non-null DevTrack and DevStage"));
        completedStages = Copies.list(completedStages);
        pauseReason = Copies.trimmed(pauseReason);
        changedFiles = Copies.list(changedFiles);
    }

    /**
     * 判断当前状态机是否正处于等待人类程序员接管或确认的暂停态。
     *
     * <p>示例：{@code boolean isPaused = state.isPausedForUser();}
     */
    public boolean isPausedForUser() {
        return currentStage == DevStage.PAUSED_FOR_USER;
    }
}
