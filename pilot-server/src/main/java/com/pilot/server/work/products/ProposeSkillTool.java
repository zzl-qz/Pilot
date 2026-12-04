package com.pilot.server.work.products;

import java.util.Map;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import tools.jackson.databind.ObjectMapper;

/** 提案本身不安装、不执行技能，审核入口只提供给用户。 */
@ToolMeta(name = "propose_skill")
public final class ProposeSkillTool extends BoundTool<ProposeSkillTool.Args> {
    public record Args(@Param(required = true, desc = "技能名称") String name,
        @Param(required = true, desc = "技能简介") String description, @Param(required = true, desc = "技能正文") String body,
        @Param(required = true, desc = "提炼依据") String evidence) {
    }

    private final SkillDraftService drafts;
    private final ObjectMapper mapper;
    private final String sessionId;
    private final String runId;

    public ProposeSkillTool(SkillDraftService drafts, ObjectMapper mapper, String sessionId, String runId) {
        super(Args.class);
        this.drafts = drafts;
        this.mapper = mapper;
        this.sessionId = sessionId;
        this.runId = runId;
    }

    @Override
    public String execute(Args args) {
        try {
            var draft = drafts.propose(sessionId, runId, args.name(), args.description(), args.body(), args.evidence());
            return mapper.writeValueAsString(
                Map.of("id", draft.id(), "status", draft.status(), "message", "草稿已保存；只有用户在成果面板接受后才生效，不要自行安装或审批。"));
        } catch (RuntimeException e) {
            return "ERROR: 保存技能草稿失败：" + e.getMessage();
        }
    }
}
