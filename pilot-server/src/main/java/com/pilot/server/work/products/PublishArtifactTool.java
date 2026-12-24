package com.pilot.server.work.products;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.server.validation.ValidationSnapshot;

import tools.jackson.databind.ObjectMapper;

/**
 * 成果发布工具：将工作区交付文件或结构化内联产物（实施计划、走查文档等）保存为独立快照。
 */
@ToolMeta(name = "publish_artifact")
public class PublishArtifactTool extends BoundTool<PublishArtifactTool.Args> {

    public record Args(@Param(required = false, desc = "工作区内已生成的交付文件路径；若直接传 content 发布实施计划/走查文档可省略") String path,
        @Param(required = true, desc = "交付成果标题") String title,
        @Param(required = false, desc = "可选：成果摘要") String summary,
        @Param(required = false, desc = "可选：参考来源网址列表") List<String> sources,
        @Param(required = false, desc = "可选：产物类型（implementation_plan / walkthrough / task_list / general）") String kind,
        @Param(required = false, desc = "可选：直接发布结构化 Markdown 正文（不向工作区写未跟踪文件）") String content) {
    }

    private final WorkProductService products; // 成果快照存储与验证服务
    private final ObjectMapper mapper; // 工具回执序列化器
    private final String sessionId; // 当前所属会话标识
    private final String runId; // 当前所属运行标识

    public PublishArtifactTool(WorkProductService products, ObjectMapper mapper, String sessionId, String runId) {
        super(Args.class);
        this.products = Checks.isNotNull(products, "WorkProductService 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.sessionId = sessionId;
        this.runId = runId;
    }

    /** 内联发布实施计划、任务清单或走查文档不触碰用户工作区源码，在规划/只读模式中允许放行。 */
    @Override
    public boolean readOnly(Map<String, Object> args) {
        if (args == null) {
            return false;
        }
        Object path = args.get("path");
        if (path != null && !String.valueOf(path).isBlank()) {
            return false;
        }
        Object content = args.get("content");
        return content != null && !String.valueOf(content).isBlank();
    }

    /** 路径和正文同时传入时，以工作区实际文件为准。 */
    @Override
    public String execute(Args args) {
        try {
            boolean hasPath = args.path() != null && !args.path().isBlank();
            boolean hasContent = args.content() != null && !args.content().isBlank();
            WorkProductService.Product product = !hasPath && hasContent
                ? products.publishInline(sessionId, runId, null, args.title(), args.summary(), args.kind(),
                    args.content())
                : products.publish(sessionId, runId, args.path(), args.title(), args.summary(), args.sources(),
                    args.kind());

            // 编号和文件名放前面，即使页面只展示摘要也能认出是哪份成果。
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", product.id());
            payload.put("kind", product.kind());
            payload.put("path", product.sourcePath());
            payload.put("filename", product.filename());
            payload.put("mediaType", product.mediaType());
            payload.put("bytes", product.bytes());
            payload.put("status", "saved");
            payload.put("title", product.title());
            payload.put("summary", product.summary());
            // 保存成功和验证通过是两件事，验证结果要单独告诉模型。
            payload.put("verification", verdict(product));
            return mapper.writeValueAsString(payload);
        } catch (RuntimeException e) {
            return "ERROR: 保存成果失败：" + e.getMessage();
        }
    }

    // 如实回报验证结论，便于模型决定补充验证还是直接收尾
    private static Map<String, Object> verdict(WorkProductService.Product product) {
        ValidationSnapshot verification = product.verification();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", verification.status());
        result.put("reason", verification.reason());
        result.put("candidateHash", verification.candidateHash());
        if (!verification.evidenceId().isBlank()) {
            result.put("evidenceId", verification.evidenceId());
        }
        // 还没做过验证时记录时间是占位值，返回给页面会被显示成 1970 年。
        if (!Instant.EPOCH.equals(verification.recordedAt())) {
            result.put("recordedAt", verification.recordedAt().toString());
        }
        result.put("message", message(verification));
        return result;
    }

    private static String message(ValidationSnapshot verification) {
        return switch (verification.status()) {
            case ValidationSnapshot.VERIFIED -> "已验证：这条证据仍覆盖当前文件内容。";
            case ValidationSnapshot.STALE -> "证据已过期：" + verification.reason() + "。重新运行校验后再登记。";
            default -> "未验证：" + verification.reason() + "。";
        };
    }
}
