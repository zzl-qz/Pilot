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
