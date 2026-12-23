package com.pilot.core.tool;

import java.util.Map;

/**
 * 标记只作用于隔离本机沙箱、本身不写工作区文件的操作（如在隔离浏览器中点击本机页面）
 * <p>
 * READ_ONLY 仍拒绝，ASK 逐次审批，AUTO_EDIT 直接放行。
 */
public interface LocalInteraction {

    /**
     * 本次调用是否属于本地交互操作；其余调用（如执行任意脚本）仍走常规审批
     */
    boolean localInteraction(Map<String, Object> args);
}
