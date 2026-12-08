package com.pilot.server.work.products;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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

    @GetMapping("/products")
    public List<WorkProductService.Product> products(@PathVariable String sessionId) {
        return products.list(sessionId);
    }

    @GetMapping("/products/{id}/preview")
    public WorkProductService.Preview preview(@PathVariable String sessionId, @PathVariable String id) {
        return products.preview(products.get(sessionId, id));
    }

    @GetMapping("/products/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable String sessionId, @PathVariable String id) {
        var product = products.get(sessionId, id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(product.mediaType()))
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(product.filename(), StandardCharsets.UTF_8).build().toString())
            .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", SANDBOX_CSP).body(products.content(product));
    }

    /** 仅光栅图片允许内联返回；HTML 与 SVG 一律强制附件下载与沙箱隔离，防同源脚本执行。 */
    @GetMapping("/products/{id}/raw")
    public ResponseEntity<byte[]> raw(@PathVariable String sessionId, @PathVariable String id) {
        var product = products.get(sessionId, id);
        byte[] bytes = products.content(product);
        boolean inlineImage = WorkProductService.isSafeInlineImage(product.mediaType());
        String contentType = inlineImage ? product.mediaType() : MediaType.APPLICATION_OCTET_STREAM_VALUE;
        var builder = ResponseEntity.ok().contentType(MediaType.parseMediaType(contentType))
            .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", SANDBOX_CSP);
        if (!inlineImage) {
            builder.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename(product.filename(), StandardCharsets.UTF_8).build().toString());
        }
        return builder.body(bytes);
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
