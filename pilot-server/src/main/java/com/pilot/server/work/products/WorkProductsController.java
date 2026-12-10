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

import lombok.RequiredArgsConstructor;

/** 成果读取与人工技能审核；沿用服务统一的远程访问认证。 */
@RestController
@RequestMapping("/api/sessions/{sessionId}")
@RequiredArgsConstructor
public class WorkProductsController {
    private static final String SANDBOX_CSP = "default-src 'none'; sandbox";

    private final WorkProductService products;
    private final SkillDraftService drafts;
    private ArtifactCommentService comments;
    private WalkthroughService walkthroughs;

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

    @PostMapping("/products/walkthrough")
    public WorkProductService.Product generateWalkthrough(@PathVariable String sessionId) {
        WalkthroughService service = Checks.isNotNull(this.walkthroughs,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "走查文档生成服务未启用"));
        return service.generate(sessionId, "");
    }

    public record CommentRequest(String anchor, String quote, String body) {
    }

    @GetMapping("/products/{id}/comments")
    public List<ArtifactCommentService.ArtifactComment> listComments(@PathVariable String sessionId,
        @PathVariable String id) {
        ArtifactCommentService service = Checks.isNotNull(this.comments,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "产物评论服务未启用"));
        return service.list(sessionId, id);
    }

    @PostMapping("/products/{id}/comments")
    public ArtifactCommentService.ArtifactComment addComment(@PathVariable String sessionId, @PathVariable String id,
        @RequestBody CommentRequest request) {
        ArtifactCommentService service = Checks.isNotNull(this.comments,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "产物评论服务未启用"));
        Checks.isNotNull(request, () -> new IllegalArgumentException("评论请求体不能为空"));
        return service.add(sessionId, id, request.anchor(), request.quote(), request.body());
    }

    @DeleteMapping("/products/{id}/comments/{commentId}")
    public ResponseEntity<Void> deleteComment(@PathVariable String sessionId, @PathVariable String id,
        @PathVariable String commentId) {
        ArtifactCommentService service = Checks.isNotNull(this.comments,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "产物评论服务未启用"));
        service.delete(sessionId, id, commentId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/products/{id}/comments/submit")
    public ArtifactCommentService.SubmitResult submitComments(@PathVariable String sessionId, @PathVariable String id) {
        ArtifactCommentService service = Checks.isNotNull(this.comments,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "产物评论服务未启用"));
        return service.submitOpenComments(sessionId, id);
    }

    @GetMapping("/products/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable String sessionId, @PathVariable String id) {
        var product = products.get(sessionId, id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(WorkProductService.rawMediaType(product)))
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(product.filename(), StandardCharsets.UTF_8).build().toString())
            .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", SANDBOX_CSP).body(products.content(product));
    }

    /** 仅光栅图片允许内联返回；HTML/SVG 等其余产物透传规范 MIME，但强制附件下载与沙箱隔离，防同源脚本执行。 */
    @GetMapping("/products/{id}/raw")
    public ResponseEntity<byte[]> raw(@PathVariable String sessionId, @PathVariable String id) {
        var product = products.get(sessionId, id);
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

    private static MediaType rawContentType(String mediaType) {
        MediaType parsed = MediaType.parseMediaType(mediaType);
        if ("text".equalsIgnoreCase(parsed.getType()) || MediaType.APPLICATION_JSON.isCompatibleWith(parsed)) {
            return new MediaType(parsed.getType(), parsed.getSubtype(), StandardCharsets.UTF_8);
        }
        return parsed;
    }

    @GetMapping("/skill-drafts")
    public List<SkillDraftService.Draft> drafts(@PathVariable String sessionId) {
        return drafts.list(sessionId);
    }

    public record Decision(Long version) {
    }

    @PostMapping("/skill-drafts/{id}/{action}")
    public SkillDraftService.Draft decide(@PathVariable String sessionId, @PathVariable String id,
        @PathVariable String action, @RequestBody Decision request) {
        Checks.isTrue(request != null && request.version() != null && request.version() >= 1,
            () -> new IllegalArgumentException("请提供草稿当前版本"));
        return drafts.decide(sessionId, id, request.version(), action);
    }
}
