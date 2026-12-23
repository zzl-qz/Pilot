package com.pilot.core.edit;

/**
 * 行指纹补丁支持的三种原子编辑动作
 */
public enum EditAction {
    REPLACE_RANGE, // 替换连续闭区间行
    INSERT_AFTER, // 在锚点行之后插入新内容
    DELETE_RANGE // 删除连续闭区间行
}
