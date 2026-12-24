package com.pilot.server.work.products;

import com.pilot.core.util.WireEnum;

/**
 * 技能草稿状态；枚举名同时作为持久化记录与接口协议字符串。
 */
public enum SkillDraftStatus implements WireEnum {

    PENDING, // 待人工审核
    APPROVING, // 已记下接受意图，正在写入技能文件；重启后按内容指纹收敛
    APPROVED, // 已接受并写入项目技能目录
    REVERTING, // 已记下撤回意图，正在恢复原文件
    REVERTED, // 已撤回并恢复至修改前状态
    REJECTED, // 已人工拒绝
    CONFLICT // 技能文件被外部改动，草稿不再自动应用
}
