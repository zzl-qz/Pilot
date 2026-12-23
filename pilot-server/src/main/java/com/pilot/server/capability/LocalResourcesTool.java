package com.pilot.server.capability;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.wire.Jsons;

/** 将本机资源发现能力接入模型工具表，供任务规划与替代方案选择使用 */
@ToolMeta(name = "local_resources",
    description = "列出本机 PATH 资源及未发现时的替代方案；发现程序不等于已验证运行。内置 office 不依赖本机 Office，额外 Python 包可通过 prepare_runtime 计划和授权准备。",
    readOnly = true)
public class LocalResourcesTool extends BoundTool.ReadOnly<BoundTool.EmptyArgs> {

    public LocalResourcesTool() {
        super(EmptyArgs.class);
    }

    @Override
    public String execute(EmptyArgs args) {
        return Jsons.toJson(new LocalCapabilityService().discover());
    }
}
