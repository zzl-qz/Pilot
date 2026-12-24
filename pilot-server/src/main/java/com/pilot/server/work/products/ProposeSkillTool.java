package com.pilot.server.work.products;

import java.util.Map;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 技能草稿提案工具：仅提交待审草稿，不自动安装或执行技能，审核入口只面向用户。
 */
@ToolMeta(name = "propose_skill")
public class ProposeSkillTool extends BoundTool<ProposeSkillTool.Args> {

    public record Args(@Param(required = true, desc = "技能名称") String name,
        @Param(required = true, desc = "技能简介") String description, @Param(required = true, desc = "技能正文") String body,
        @Param(required = true, desc = "提炼依据") String evidence) {
    }

    private final SkillDraftService drafts; // 技能草稿持久化与审核服务
    private final ObjectMapper mapper; // 工具回执序列化器
    private final String sessionId; // 当前所属会话标识
    private final String runId; // 当前所属运行标识

    public ProposeSkillTool(SkillDraftService drafts, ObjectMapper mapper, String sessionId, String runId) {
        super(Args.class);
        this.drafts = Checks.isNotNull(drafts, "SkillDraftService 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.sessionId = sessionId;
        this.runId = runId;
    }

    /** 模型只能提议并拿到草稿编号，写入项目要等用户接受。 */
    @Override
    public String execute(Args args) {
        try {
            SkillDraftService.Draft draft =
                drafts.propose(sessionId, runId, args.name(), args.description(), args.body(), args.evidence());
            return mapper.writeValueAsString(
                Map.of("id", draft.id(), "status", draft.status(), "message", "草稿已保存；只有用户在成果面板接受后才生效，不要自行安装或审批。"));
        } catch (RuntimeException e) {
            return "ERROR: 保存技能草稿失败：" + e.getMessage();
        }
    }
}
