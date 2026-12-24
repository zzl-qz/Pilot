package com.pilot.server.work.products;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.server.validation.ValidationSnapshot;

/**
 * 成果与技能草稿控制器无容器单元测试：在所有平台（含跳过 loopback SpringBootTest 的 Windows）直接覆盖全部 11 个端点与边界分支。
 */
class WorkProductsControllerTest {

    private static WorkProductService.Product sampleProduct(String id, String filename, String mediaType) {
        return new WorkProductService.Product(id, "ses_1", "run_1", "标题", "摘要", filename, "docs/" + filename,
            mediaType, 12, "abc", List.of(), Instant.now(),
            new ValidationSnapshot(ValidationSnapshot.UNVERIFIED, "NONE", "未验证", "", "", Instant.EPOCH),
            WorkProductService.ARTIFACT_GENERAL);
    }

    @Test
    void handlesProductListingPreviewDownloadAndSafeRawHeaders() {
        WorkProductService products = mock(WorkProductService.class);
        SkillDraftService drafts = mock(SkillDraftService.class);
        WorkProductsController controller = new WorkProductsController(products, drafts);

        WorkProductService.Product png = sampleProduct("art_00000000000000000000000000000001", "shot.png", "image/png");
        WorkProductService.Product html = sampleProduct("art_00000000000000000000000000000002", "demo.html", "text/html");
        byte[] pngBytes = new byte[] {1, 2, 3};
        byte[] htmlBytes = "<p>ok</p>".getBytes(StandardCharsets.UTF_8);

        when(products.list("ses_1")).thenReturn(List.of(png, html));
        when(products.get("ses_1", png.id())).thenReturn(png);
        when(products.get("ses_1", html.id())).thenReturn(html);
        when(products.content(png)).thenReturn(pngBytes);
        when(products.content(html)).thenReturn(htmlBytes);
        when(products.preview(png)).thenReturn(new WorkProductService.Preview("image", "", false, "ok"));

        assertEquals(2, controller.products("ses_1").size());
        assertEquals("image", controller.preview("ses_1", png.id()).format());

        ResponseEntity<byte[]> download = controller.download("ses_1", html.id());
        assertEquals(HttpStatus.OK, download.getStatusCode());
        assertTrue(download.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("attachment"));
        assertEquals("default-src 'none'; sandbox", download.getHeaders().getFirst("Content-Security-Policy"));
        assertArrayEquals(htmlBytes, download.getBody());

        ResponseEntity<byte[]> rawPng = controller.raw("ses_1", png.id());
        assertTrue(rawPng.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("inline"));
        assertFalse(rawPng.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("attachment"));
        assertEquals("image/png", rawPng.getHeaders().getContentType().toString());

        ResponseEntity<byte[]> rawHtml = controller.raw("ses_1", html.id());
        assertTrue(rawHtml.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("attachment"));
        assertEquals("text/html;charset=UTF-8", rawHtml.getHeaders().getContentType().toString());
    }

    @Test
    void returnsServiceUnavailableWhenOptionalServicesDisabledAndDelegatesWhenEnabled() {
        WorkProductService products = mock(WorkProductService.class);
        SkillDraftService drafts = mock(SkillDraftService.class);
        WorkProductsController controller = new WorkProductsController(products, drafts);

        ResponseStatusException noWalkthrough =
            assertThrows(ResponseStatusException.class, () -> controller.generateWalkthrough("ses_1"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, noWalkthrough.getStatusCode());
        ResponseStatusException noComments =
            assertThrows(ResponseStatusException.class, () -> controller.listComments("ses_1", "art_1"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, noComments.getStatusCode());

        WalkthroughService walkthroughs = mock(WalkthroughService.class);
        ArtifactCommentService comments = mock(ArtifactCommentService.class);
        controller.setWalkthroughs(walkthroughs);
        controller.setComments(comments);

        WorkProductService.Product doc = sampleProduct("art_00000000000000000000000000000003", "walkthrough.md",
            "text/markdown");
        when(walkthroughs.generate("ses_1", "")).thenReturn(doc);
        assertEquals(doc, controller.generateWalkthrough("ses_1"));

        ArtifactCommentService.ArtifactComment comment =
            new ArtifactCommentService.ArtifactComment("cmt_1", "ses_1", doc.id(), "节 1", "摘录", "请补充验证",
                ArtifactCommentService.STATUS_OPEN, Instant.now());
        when(comments.list("ses_1", doc.id())).thenReturn(List.of(comment));
        when(comments.add("ses_1", doc.id(), "节 1", "摘录", "请补充验证")).thenReturn(comment);
        ArtifactCommentService.SubmitResult submitted =
            new ArtifactCommentService.SubmitResult(1, "prompt", List.of(comment));
        when(comments.submitOpenComments("ses_1", doc.id())).thenReturn(submitted);

        assertEquals(1, controller.listComments("ses_1", doc.id()).size());
        assertThrows(IllegalArgumentException.class, () -> controller.addComment("ses_1", doc.id(), null));
        assertEquals(comment,
            controller.addComment("ses_1", doc.id(), new WorkProductsController.CommentRequest("节 1", "摘录", "请补充验证")));
        assertEquals(HttpStatus.NO_CONTENT, controller.deleteComment("ses_1", doc.id(), "cmt_1").getStatusCode());
        verify(comments).delete("ses_1", doc.id(), "cmt_1");
        assertEquals(submitted, controller.submitComments("ses_1", doc.id()));
    }

    @Test
    void validatesDraftDecisionVersionAndDelegatesDraftEndpoints() {
        WorkProductService products = mock(WorkProductService.class);
        SkillDraftService drafts = mock(SkillDraftService.class);
        WorkProductsController controller = new WorkProductsController(products, drafts);

        SkillDraftService.Draft draft = new SkillDraftService.Draft("skill_1", "ses_1", "run_1", "/ws", "demo", "说明",
            "步骤", "依据", null, "absent", "hash", "APPROVED", 2, Instant.now(), Instant.now());
        when(drafts.list("ses_1")).thenReturn(List.of(draft));
        when(drafts.decide("ses_1", "skill_1", 1L, "approve")).thenReturn(draft);

        assertEquals(1, controller.drafts("ses_1").size());
        assertThrows(IllegalArgumentException.class,
            () -> controller.decide("ses_1", "skill_1", "approve", null));
        assertThrows(IllegalArgumentException.class,
            () -> controller.decide("ses_1", "skill_1", "approve", new WorkProductsController.Decision(0L)));
        assertEquals(draft,
            controller.decide("ses_1", "skill_1", "approve", new WorkProductsController.Decision(1L)));
    }
}
