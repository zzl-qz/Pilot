package com.pilot.server.work.products;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import tools.jackson.databind.ObjectMapper;

/** 将工作区内已生成的交付文件保存为当前运行的独立快照。 */
@ToolMeta(name = "publish_artifact")
public final class PublishArtifactTool extends BoundTool<PublishArtifactTool.Args> {
    public record Args(@Param(required = true, desc = "工作区内已生成的交付文件路径") String path,
        @Param(required = true, desc = "交付成果标题") String title,
        @Param(required = false, desc = "可选：成果摘要") String summary,
        @Param(required = false, desc = "可选：参考来源网址列表") List<String> sources) {
    }

    private final WorkProductService products;
    private final ObjectMapper mapper;
    private final String sessionId;
    private final String runId;

    public PublishArtifactTool(WorkProductService products, ObjectMapper mapper, String sessionId, String runId) {
        super(Args.class);
        this.products = products;
        this.mapper = mapper;
        this.sessionId = sessionId;
        this.runId = runId;
    }

    @Override
    public String execute(Args args) {
        try {
            var product = products.publish(sessionId, runId, args.path(), args.title(), args.summary(), args.sources());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", product.id());
            payload.put("path", product.sourcePath());
            payload.put("filename", product.filename());
            payload.put("mediaType", product.mediaType());
            payload.put("bytes", product.bytes());
            payload.put("status", "saved");
            payload.put("title", product.title());
            payload.put("summary", product.summary());
            payload.put("verification", verdict(product));
            return mapper.writeValueAsString(payload);
        } catch (RuntimeException e) {
            return "ERROR: 保存成果失败：" + e.getMessage();
        }
    }

    /**
     * 如实回报验证结论，不写免责句。
     *
     * <p>模型需要看到「这份成果有没有证据」才能决定是继续补验证还是如实收尾；
     * 一律写「不代表内容已验证」等于什么都没告诉它，也就等于没做这件事。
     */
    private static Map<String, Object> verdict(WorkProductService.Product product) {
        var verification = product.verification();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", verification.status());
        result.put("reason", verification.reason());
        result.put("candidateHash", verification.candidateHash());
        if (!verification.evidenceId().isBlank()) {
            result.put("evidenceId", verification.evidenceId());
        }
        if (!Instant.EPOCH.equals(verification.recordedAt())) {
            result.put("recordedAt", verification.recordedAt().toString());
        }
        result.put("message", message(verification));
        return result;
    }

    private static String message(com.pilot.server.validation.ValidationSnapshot verification) {
        return switch (verification.status()) {
            case com.pilot.server.validation.ValidationSnapshot.VERIFIED -> "已验证：这条证据仍覆盖当前文件内容。";
            case com.pilot.server.validation.ValidationSnapshot.STALE ->
                "证据已过期：" + verification.reason() + "。重新运行校验后再登记。";
            default -> "未验证：" + verification.reason() + "。";
        };
    }
}
