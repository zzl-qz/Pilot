package com.pilot.core.tool;

import com.pilot.core.message.ToolCall;

/**
 * 会改动工作区文件的工具实现该接口，执行器据此汇总变更路径到 run.completed.changedFiles
 */
public interface WritesFiles {

    /**
     * 返回展示用相对路径，未改动文件时返回 null
     */
    String changedPath(ToolCall call);
}
