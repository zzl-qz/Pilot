package com.pilot.server.work.products;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.pilot.core.prompt.PromptLibrary;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.AutomationStore;

import lombok.Getter;
import tools.jackson.databind.ObjectMapper;

/**
 * 结构化产物（实施计划、走查文档、报告、HTML 等）持久化内联评论服务：
 * 支持按章节或摘录添加批注，并将待处理评论一键汇编为结构化反馈提交给 Agent 吸收修改。
 */
@Service
public class ArtifactCommentService {

    public static final String STATUS_OPEN = "open"; // 待提交状态
    public static final String STATUS_SUBMITTED = "submitted"; // 已提交给 Agent 处理状态

    private static final String KIND = "artifact-comment"; // AutomationStore 存储文档类别
    private static final int MAX_BODY_CHARS = 2_000; // 单条评论正文字符上限
    private static final int MAX_ANCHOR_CHARS = 160; // 评论位置标注字符上限
    private static final int MAX_QUOTE_CHARS = 400; // 评论原文摘录截断长度

    public record ArtifactComment(String id, String sessionId, String productId, String anchor, String quote,
        String body, String status, Instant createdAt) {
        public ArtifactComment {
            anchor = Copies.trimmed(anchor);
            quote = Copies.trimmed(quote);
            body = Copies.trimmed(body);
            status = Copies.trimmedOr(status, STATUS_OPEN);
            createdAt = createdAt == null ? Instant.now() : createdAt;
        }
    }

    public record SubmitResult(int count, String prompt, List<ArtifactComment> comments) {
    }

    private final AutomationStore store; // 评论持久化存储
    private final ObjectMapper mapper; // 评论 JSON 序列化器
    private final WorkProductService products; // 产物归属校验与元数据读取服务

    public ArtifactCommentService(AutomationStore store, ObjectMapper mapper, WorkProductService products) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.products = Checks.isNotNull(products, "WorkProductService 不能为空");
    }

    /** 先核对成果属于当前对话，再按发表顺序列出评论。 */
    public List<ArtifactComment> list(String sessionId, String productId) {
        products.get(sessionId, productId);
        return store.list(KIND).stream().map(row -> mapper.readValue(row.payload(), ArtifactComment.class))
            .filter(item -> item.sessionId().equals(sessionId) && item.productId().equals(productId))
            .sorted(Comparator.comparing(ArtifactComment::createdAt)).toList();
    }

    /** 新评论先留在成果下，等用户点提交时再合并成修改要求。 */
    public synchronized ArtifactComment add(String sessionId, String productId, String rawAnchor, String rawQuote,
        String rawBody) {
        products.get(sessionId, productId);
        String body = Checks.isNotBlank(rawBody, "评论内容不能为空");
        Checks.isTrue(body.length() <= MAX_BODY_CHARS, "评论内容不能超过 " + MAX_BODY_CHARS + " 字符");
        String anchor = Copies.trimmed(rawAnchor);
        Checks.isTrue(anchor.length() <= MAX_ANCHOR_CHARS, "评论位置标注不能超过 " + MAX_ANCHOR_CHARS + " 字符");
        // 评论正文和位置要完整保留，只有用作提示的原文摘录可以截短。
        String quote = Copies.trimmed(rawQuote);
        if (quote.length() > MAX_QUOTE_CHARS) {
            quote = quote.substring(0, MAX_QUOTE_CHARS) + "…";
        }

        String id = "cmt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        ArtifactComment created =
            new ArtifactComment(id, sessionId, productId, anchor, quote, body, STATUS_OPEN, Instant.now());
        store.put(KIND, id, 0, mapper.writeValueAsString(created));
        return created;
    }

    /** 评论编号是单独生成的，删除前还要核对它对应的对话和成果。 */
    public synchronized void delete(String sessionId, String productId, String commentId) {
        products.get(sessionId, productId);
        AutomationStore.Document row =
            Checks.isNotNull(store.get(KIND, commentId).orElse(null), () -> new NoSuchElementException("评论不存在"));
        ArtifactComment existing = mapper.readValue(row.payload(), ArtifactComment.class);
        Checks.isTrue(existing.sessionId().equals(sessionId) && existing.productId().equals(productId),
            () -> new NoSuchElementException("评论不属于当前产物"));
        store.delete(KIND, row.id(), row.version());
    }

    /** 将指定产物上所有未提交评论整合成结构化修改反馈，并标记为已提交。 */
    public synchronized SubmitResult submitOpenComments(String sessionId, String productId) {
        WorkProductService.Product product = products.get(sessionId, productId);
        // 保留每条待提交评论的原记录，稍后改状态还要用到各自的版本号。
        List<StoredComment> openEntries = new ArrayList<>();
        for (AutomationStore.Document row : store.list(KIND)) {
            ArtifactComment comment = mapper.readValue(row.payload(), ArtifactComment.class);
            if (comment.sessionId().equals(sessionId) && comment.productId().equals(productId)
                && STATUS_OPEN.equals(comment.status())) {
                openEntries.add(new StoredComment(row, comment));
            }
        }
        Checks.isTrue(!openEntries.isEmpty(), "当前产物没有待提交的评论");
        openEntries.sort(Comparator.comparing(entry -> entry.getComment().createdAt()));

        // 按时间顺序拼装评论列表，并逐条更新评论状态为已提交
        StringBuilder commentsText = new StringBuilder();
        List<ArtifactComment> updatedList = new ArrayList<>(openEntries.size());
        for (int i = 0; i < openEntries.size(); i++) {
            StoredComment entry = openEntries.get(i);
            ArtifactComment item = entry.getComment();
            commentsText.append(i + 1).append(". ");
            if (!item.anchor().isEmpty()) {
                commentsText.append("【位置：").append(item.anchor()).append("】");
            }
            commentsText.append(item.body()).append('\n');
            // 摘录可能横跨几行，合到一行后就不会和下一条意见混在一起。
            if (!item.quote().isEmpty()) {
                commentsText.append("   > 原文摘录：").append(item.quote().replace('\n', ' ')).append('\n');
            }
            ArtifactComment submitted = new ArtifactComment(item.id(), item.sessionId(), item.productId(),
                item.anchor(), item.quote(), item.body(), STATUS_SUBMITTED, item.createdAt());
            updatedList.add(submitted);
            AutomationStore.Document row = entry.getRow();
            store.put(KIND, row.id(), row.version(), mapper.writeValueAsString(submitted));
        }

        // 用统一模板拼装提交给 Agent 的结构化评审指令
        Map<String, String> vars = Map.of("title", Copies.text(product.title()), "kindLabel", kindLabel(product.kind()),
            "filename", Copies.text(product.filename()), "count", String.valueOf(openEntries.size()), "comments",
            commentsText.toString().stripTrailing());
        String prompt = PromptLibrary.standard().render("workbench/artifact-comment-submit", vars).strip();
        return new SubmitResult(updatedList.size(), prompt, List.copyOf(updatedList));
    }

    /** 删除对话时，待提交和已经提交的评论都一起清掉。 */
    public synchronized void deleteBySession(String sessionId) {
        for (AutomationStore.Document row : store.list(KIND)) {
            ArtifactComment comment = mapper.readValue(row.payload(), ArtifactComment.class);
            if (comment.sessionId().equals(sessionId)) {
                store.delete(KIND, row.id(), row.version());
            }
        }
    }

    private static String kindLabel(String kind) {
        return switch (WorkProductService.normalizeKind(kind)) {
            case WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN -> "实施计划";
            case WorkProductService.ARTIFACT_WALKTHROUGH -> "走查文档";
            case WorkProductService.ARTIFACT_TASK_LIST -> "任务清单";
            default -> "交付成果";
        };
    }

    @Getter
    private static class StoredComment {

        private final AutomationStore.Document row; // 底层文档记录（携带乐观锁版本号）
        private final ArtifactComment comment; // 反序列化后的评论实体

        private StoredComment(AutomationStore.Document row, ArtifactComment comment) {
            this.row = row;
            this.comment = comment;
        }
    }
}
