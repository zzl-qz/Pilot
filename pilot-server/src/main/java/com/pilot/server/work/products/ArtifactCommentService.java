package com.pilot.server.work.products;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.AutomationStore;

import tools.jackson.databind.ObjectMapper;

/**
 * 结构化产物（实施计划、走查文档、报告、HTML 等）上的持久化内联评论服务。
 *
 * <p>对齐 Antigravity 产物评论流：用户可直接在任意产物章节或片段上添加批注，
 * 再一键把待处理评论汇编为结构化反馈消息提交给 Agent 吸收并继续修改。
 */
@Service
public class ArtifactCommentService {
    private static final String KIND = "artifact-comment";
    public static final String STATUS_OPEN = "open";
    public static final String STATUS_SUBMITTED = "submitted";
    private static final int MAX_BODY_CHARS = 2_000;
    private static final int MAX_ANCHOR_CHARS = 160;
    private static final int MAX_QUOTE_CHARS = 400;

    public record ArtifactComment(String id, String sessionId, String productId, String anchor, String quote,
        String body, String status, Instant createdAt) {
        public ArtifactComment {
            anchor = Copies.trimmed(anchor);
            quote = Copies.trimmed(quote);
            body = Copies.trimmed(body);
            status = status == null || status.isBlank() ? STATUS_OPEN : status.strip();
            createdAt = createdAt == null ? Instant.now() : createdAt;
        }
    }

    public record SubmitResult(int count, String prompt, List<ArtifactComment> comments) {
    }

    private final AutomationStore store;
    private final ObjectMapper mapper;
    private final WorkProductService products;

    public ArtifactCommentService(AutomationStore store, ObjectMapper mapper, WorkProductService products) {
        this.store = store;
        this.mapper = mapper;
        this.products = products;
    }

    public List<ArtifactComment> list(String sessionId, String productId) {
        products.get(sessionId, productId);
        return store.list(KIND).stream().map(row -> mapper.readValue(row.payload(), ArtifactComment.class))
            .filter(item -> item.sessionId().equals(sessionId) && item.productId().equals(productId))
            .sorted(Comparator.comparing(ArtifactComment::createdAt)).toList();
    }

    public synchronized ArtifactComment add(String sessionId, String productId, String rawAnchor, String rawQuote,
        String rawBody) {
        products.get(sessionId, productId);
        String body = Checks.isNotBlank(rawBody, () -> new IllegalArgumentException("评论内容不能为空")).strip();
        Checks.isTrue(body.length() <= MAX_BODY_CHARS,
            () -> new IllegalArgumentException("评论内容不能超过 " + MAX_BODY_CHARS + " 字符"));
        String anchor = Copies.trimmed(rawAnchor);
        Checks.isTrue(anchor.length() <= MAX_ANCHOR_CHARS,
            () -> new IllegalArgumentException("评论位置标注不能超过 " + MAX_ANCHOR_CHARS + " 字符"));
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

    public synchronized void delete(String sessionId, String productId, String commentId) {
        products.get(sessionId, productId);
        var row = Checks.isNotNull(store.get(KIND, commentId).orElse(null), () -> new NoSuchElementException("评论不存在"));
        ArtifactComment existing = mapper.readValue(row.payload(), ArtifactComment.class);
        Checks.isTrue(existing.sessionId().equals(sessionId) && existing.productId().equals(productId),
            () -> new NoSuchElementException("评论不属于当前产物"));
        store.delete(KIND, row.id(), row.version());
    }

    /** 将指定产物上所有未提交评论整合成结构化修改反馈，并标记为已提交。 */
    public synchronized SubmitResult submitOpenComments(String sessionId, String productId) {
        WorkProductService.Product product = products.get(sessionId, productId);
        List<AutomationStore.Document> matchedRows = new ArrayList<>();
        List<ArtifactComment> openComments = new ArrayList<>();
        for (var row : store.list(KIND)) {
            ArtifactComment comment = mapper.readValue(row.payload(), ArtifactComment.class);
            if (comment.sessionId().equals(sessionId) && comment.productId().equals(productId)
                && STATUS_OPEN.equals(comment.status())) {
                matchedRows.add(row);
                openComments.add(comment);
            }
        }
        Checks.isTrue(!openComments.isEmpty(), () -> new IllegalArgumentException("当前产物没有待提交的评论"));
        openComments.sort(Comparator.comparing(ArtifactComment::createdAt));

        StringBuilder prompt = new StringBuilder();
        prompt.append("请根据我对产物《").append(product.title()).append("》（类型：").append(kindLabel(product.kind()))
            .append("，文件：").append(product.filename()).append("）的以下 ").append(openComments.size())
            .append(" 条评审评论吸收修改并继续推进：\n\n");
        List<ArtifactComment> updatedList = new ArrayList<>();
        for (int i = 0; i < openComments.size(); i++) {
            ArtifactComment item = openComments.get(i);
            prompt.append(i + 1).append(". ");
            if (!item.anchor().isEmpty()) {
                prompt.append("【位置：").append(item.anchor()).append("】");
            }
            prompt.append(item.body()).append('\n');
            if (!item.quote().isEmpty()) {
                prompt.append("   > 原文摘录：").append(item.quote().replace('\n', ' ')).append('\n');
            }
            ArtifactComment submitted = new ArtifactComment(item.id(), item.sessionId(), item.productId(),
                item.anchor(), item.quote(), item.body(), STATUS_SUBMITTED, item.createdAt());
            updatedList.add(submitted);
        }
        prompt.append("\n请在修改并验证完成后，同步更新对应计划或走查产物并说明改动要点。");

        for (var row : matchedRows) {
            ArtifactComment original = mapper.readValue(row.payload(), ArtifactComment.class);
            ArtifactComment submitted = new ArtifactComment(original.id(), original.sessionId(), original.productId(),
                original.anchor(), original.quote(), original.body(), STATUS_SUBMITTED, original.createdAt());
            store.put(KIND, row.id(), row.version(), mapper.writeValueAsString(submitted));
        }
        return new SubmitResult(updatedList.size(), prompt.toString().strip(), List.copyOf(updatedList));
    }

    public synchronized void deleteBySession(String sessionId) {
        for (var row : store.list(KIND)) {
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
}
