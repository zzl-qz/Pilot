package com.pilot.server.work.products;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

/**
 * 成果读取、内联评论、走查生成与人工技能草稿审核接口；沿用服务统一的远程访问认证。
 */
@RestController
@RequestMapping("/api/sessions/{sessionId}")
public class WorkProductsController {

    private static final String SANDBOX_CSP = "default-src 'none'; sandbox"; // 产物预览与下载强制沙箱隔离策略

    private final WorkProductService products; // 成果快照读取与预览服务
    private final SkillDraftService drafts; // 技能草稿列表与审核服务
    private ArtifactCommentService comments; // 可选产物内联评论服务
    private WalkthroughService walkthroughs; // 可选走查文档生成服务

    public WorkProductsController(WorkProductService products, SkillDraftService drafts) {
        this.products = Checks.isNotNull(products, "WorkProductService 不能为空");
        this.drafts = Checks.isNotNull(drafts, "SkillDraftService 不能为空");
    }

    @Autowired(required = false)
    public void setComments(ArtifactCommentService comments) {
        this.comments = comments;
    }

    @Autowired(required = false)
    public void setWalkthroughs(WalkthroughService walkthroughs) {
        this.walkthroughs = walkthroughs;
    }

    @GetMapping("/products")
    public List<WorkProductService.Product> products(@PathVariable String sessionId) {
        return products.list(sessionId);
    }

    @GetMapping("/products/{id}/preview")
    public WorkProductService.Preview preview(@PathVariable String sessionId, @PathVariable String id) {
        return products.preview(products.get(sessionId, id));
    }

    /** 用户手动生成走查文档时，按对话当前的改动和验证记录整理。 */
    @PostMapping("/products/walkthrough")
    public WorkProductService.Product generateWalkthrough(@PathVariable String sessionId) {
        WalkthroughService service = Checks.isNotNull(walkthroughs,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "走查文档生成服务未启用"));
        return service.generate(sessionId, "");
    }

    public record CommentRequest(String anchor, String quote, String body) {
    }

    @GetMapping("/products/{id}/comments")
    public List<ArtifactCommentService.ArtifactComment> listComments(@PathVariable String sessionId,
        @PathVariable String id) {
        return requireComments().list(sessionId, id);
    }

    @PostMapping("/products/{id}/comments")
    public ArtifactCommentService.ArtifactComment addComment(@PathVariable String sessionId, @PathVariable String id,
        @RequestBody CommentRequest request) {
        Checks.isNotNull(request, "评论请求体不能为空");
        return requireComments().add(sessionId, id, request.anchor(), request.quote(), request.body());
    }

    @DeleteMapping("/products/{id}/comments/{commentId}")
    public ResponseEntity<Void> deleteComment(@PathVariable String sessionId, @PathVariable String id,
        @PathVariable String commentId) {
        requireComments().delete(sessionId, id, commentId);
        return ResponseEntity.noContent().build();
    }

    /** 把还没提交的评论合成一条修改要求，交给页面发到对话里。 */
    @PostMapping("/products/{id}/comments/submit")
    public ArtifactCommentService.SubmitResult submitComments(@PathVariable String sessionId, @PathVariable String id) {
        return requireComments().submitOpenComments(sessionId, id);
    }

    /** 下载始终返回附件，即便浏览器能直接打开也让用户保存原文件。 */
    @GetMapping("/products/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable String sessionId, @PathVariable String id) {
        WorkProductService.Product product = products.get(sessionId, id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(WorkProductService.rawMediaType(product)))
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(product.filename(), StandardCharsets.UTF_8).build().toString())
            .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", SANDBOX_CSP).body(products.content(product));
    }

    /** 仅光栅图片允许内联返回；HTML/SVG 等其余产物透传规范 MIME，但强制附件下载与沙箱隔离，防同源脚本执行。 */
    @GetMapping("/products/{id}/raw")
    public ResponseEntity<byte[]> raw(@PathVariable String sessionId, @PathVariable String id) {
        WorkProductService.Product product = products.get(sessionId, id);
        byte[] bytes = products.content(product);
        String resolvedType = WorkProductService.rawMediaType(product);
        boolean inlineImage = WorkProductService.isSafeInlineImage(resolvedType);
        ContentDisposition disposition = (inlineImage ? ContentDisposition.inline() : ContentDisposition.attachment())
            .filename(product.filename(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(rawContentType(resolvedType))
            .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", SANDBOX_CSP)
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString()).body(bytes);
    }

    @GetMapping("/skill-drafts")
    public List<SkillDraftService.Draft> drafts(@PathVariable String sessionId) {
        return drafts.list(sessionId);
    }

    public record Decision(Long version) {
    }

    /** 审核时带上页面显示的草稿版本，防止重复点击或从旧页面提交。 */
    @PostMapping("/skill-drafts/{id}/{action}")
    public SkillDraftService.Draft decide(@PathVariable String sessionId, @PathVariable String id,
        @PathVariable String action, @RequestBody Decision request) {
        Checks.isTrue(request != null && request.version() != null && request.version() >= 1, "请提供草稿当前版本");
        return drafts.decide(sessionId, id, request.version(), action);
    }

    private ArtifactCommentService requireComments() {
        return Checks.isNotNull(comments,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "产物评论服务未启用"));
    }

    /** 文本和 JSON 明确按 UTF-8 读取，图片等二进制内容保留原来的类型。 */
    private static MediaType rawContentType(String mediaType) {
        MediaType parsed = MediaType.parseMediaType(mediaType);
        if ("text".equalsIgnoreCase(parsed.getType()) || MediaType.APPLICATION_JSON.isCompatibleWith(parsed)) {
            return new MediaType(parsed.getType(), parsed.getSubtype(), StandardCharsets.UTF_8);
        }
        return parsed;
    }
}
