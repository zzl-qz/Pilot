package com.pilot.core.browser;

/**
 * 浏览器证据记录回调：由宿主机在工具执行边界记录真实结果，不依赖模型复述。
 */
@FunctionalInterface
public interface BrowserEvidenceRecorder {
    void record(BrowserEvidenceRecord record);

    // 返回什么都不做的空记录器，测试或无落盘场景占位用
    static BrowserEvidenceRecorder none() {
        return record -> {
        };
    }
}
