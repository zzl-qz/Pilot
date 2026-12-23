package com.pilot.core.permission;

/**
 * 权限档位
 * <p>
 * <ul>
 *   <li>{@link #READ_ONLY}：只读模式，仅允许只读操作，写入与有状态命令直接拒绝</li>
 *   <li>{@link #ASK}：逐次审批模式，只读放行，改文件和每条命令均需批准</li>
 *   <li>{@link #AUTO_EDIT}：自动编辑模式，改文件直接生效，命令仍需批准</li>
 *   <li>{@link #AUTO}：完全权限模式，工作区内写入与命令直接执行，显式要求确认的动作仍须确认</li>
 * </ul>
 */
public enum PermissionMode {
    READ_ONLY, ASK, AUTO_EDIT, AUTO
}
