package com.pilot.server.work.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import com.pilot.core.session.SessionService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.work.products.WorkProductService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 文档工作台与文件工作台控制器直调单元测试，覆盖构造空参守卫、端点委托及错误状态映射。
 */
class DocumentAndWorkbenchControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void constructorsRejectNullDependenciesWithChineseMessages() {
        AutomationStore store = new AutomationStore((SqliteStore)null);
        PilotDataDir dataDir = new PilotDataDir(temp.toString());
        WorkspaceToolFactory workspaces = mock(WorkspaceToolFactory.class);
        SessionService sessions = new SessionService();
        WorkProductService products = mock(WorkProductService.class);

        assertThrows(IllegalArgumentException.class, () -> new DocumentController(null));
        assertThrows(IllegalArgumentException.class, () -> new FileWorkbenchController(null));
        assertThrows(IllegalArgumentException.class, () -> new DocumentService(null, dataDir, products));
        assertThrows(IllegalArgumentException.class, () -> new DocumentService(store, null, products));
        assertThrows(IllegalArgumentException.class,
            () -> new FileWorkbenchService(null, JSON, workspaces, sessions, dataDir, products));
        assertThrows(IllegalArgumentException.class,
            () -> new FileWorkbenchService(store, null, workspaces, sessions, dataDir, products));
        assertThrows(IllegalArgumentException.class,
            () -> new FileWorkbenchService(store, JSON, null, sessions, dataDir, products));
        assertThrows(IllegalArgumentException.class,
            () -> new FileWorkbenchService(store, JSON, workspaces, null, dataDir, products));
        assertThrows(IllegalArgumentException.class,
            () -> new FileWorkbenchService(store, JSON, workspaces, sessions, null, products));
        assertThrows(IllegalArgumentException.class,
            () -> new FileWorkbenchService(store, JSON, workspaces, sessions, dataDir, null));

        DocumentService withoutProducts = new DocumentService(store, dataDir, null);
        assertThrows(IllegalStateException.class, () -> withoutProducts.importProduct("ses_1", "art_1", "导入"));
    }

    @Test
    void documentControllerDelegatesAllEndpointsAndMapsErrors() throws Exception {
        DocumentService service = mock(DocumentService.class);
        DocumentController controller = new DocumentController(service);
        DocumentService.Document doc =
            new DocumentService.Document("doc_1", "ses_1", "周报", "blocks", "{}", "hash", 1, "human", "t1", "t1");
        DocumentService.Version version = new DocumentService.Version(1, "{}", "hash", "t1", "human");
        DocumentService.Artifact artifact =
            new DocumentService.Artifact("sta_1", "doc_1", 1, "pdf", "sta_1.pdf", 4, "sha", "ok", "t1");
        DocumentService.RenderResult rendered = new DocumentService.RenderResult(doc, List.of(artifact));

        when(service.list("ses_1")).thenReturn(List.of(doc));
        when(service.create("ses_1", "周报", "blocks", "{}", "human")).thenReturn(doc);
        when(service.importProduct("ses_1", "art_1", "导入周报")).thenReturn(doc);
        when(service.get("ses_1", "doc_1")).thenReturn(doc);
        when(service.update("ses_1", "doc_1", 1L, "周报2", "{}", "human")).thenReturn(doc);
        when(service.versions("ses_1", "doc_1")).thenReturn(List.of(version));
        when(service.rollback("ses_1", "doc_1", 2L, 1L, "human")).thenReturn(doc);
        when(service.render(eq("ses_1"), eq("doc_1"), any())).thenReturn(rendered);
        when(service.artifacts("ses_1", "doc_1")).thenReturn(List.of(artifact));

        Path pdf = Files.write(temp.resolve("sta_1.pdf"), "%PDF".getBytes(StandardCharsets.UTF_8));
        when(service.download("ses_1", "doc_1", "sta_1"))
            .thenReturn(new DocumentService.Download(pdf, "sta_1.pdf", "application/pdf"));

        assertEquals(HttpStatus.OK, controller.list("ses_1").getStatusCode());
        assertEquals(HttpStatus.OK, controller.create("ses_1",
            JSON.readTree("{\"title\":\"周报\",\"kind\":\"blocks\",\"spec\":\"{}\",\"created_by\":\"human\"}"))
            .getStatusCode());
        assertEquals(HttpStatus.OK,
            controller.importProduct("ses_1", JSON.readTree("{\"product_id\":\"art_1\",\"title\":\"导入周报\"}"))
                .getStatusCode());
        assertEquals(HttpStatus.OK, controller.get("ses_1", "doc_1").getStatusCode());
        assertEquals(HttpStatus.OK, controller.update("ses_1", "doc_1",
            JSON.readTree("{\"version\":1,\"title\":\"周报2\",\"spec\":\"{}\",\"created_by\":\"human\"}"))
            .getStatusCode());
        assertEquals(HttpStatus.OK, controller.versions("ses_1", "doc_1").getStatusCode());
        assertEquals(HttpStatus.OK, controller.rollback("ses_1", "doc_1",
            JSON.readTree("{\"version\":2,\"target_version\":1,\"created_by\":\"human\"}")).getStatusCode());
        assertEquals(HttpStatus.OK,
            controller.render("ses_1", "doc_1", JSON.readTree("{\"formats\":[\"pdf\"]}")).getStatusCode());
        assertEquals(HttpStatus.OK, controller.artifacts("ses_1", "doc_1").getStatusCode());

        ResponseEntity<?> downloadResp = controller.download("ses_1", "doc_1", "sta_1");
        assertEquals(HttpStatus.OK, downloadResp.getStatusCode());
        assertEquals(MediaType.APPLICATION_PDF, downloadResp.getHeaders().getContentType());
        assertTrue(downloadResp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("sta_1.pdf"));
        assertArrayEquals("%PDF".getBytes(StandardCharsets.UTF_8), (byte[])downloadResp.getBody());

        when(service.get("ses_1", "bad")).thenThrow(new IllegalArgumentException("文档标识非法"));
        assertEquals(HttpStatus.BAD_REQUEST, controller.get("ses_1", "bad").getStatusCode());
        when(service.download("ses_1", "doc_1", "bad")).thenThrow(new IllegalArgumentException("产物标识非法"));
        assertEquals(HttpStatus.BAD_REQUEST, controller.download("ses_1", "doc_1", "bad").getStatusCode());
    }

    @Test
    void fileWorkbenchControllerDelegatesAllEndpointsAndGuardsNullBodies() throws Exception {
        FileWorkbenchService service = mock(FileWorkbenchService.class);
        FileWorkbenchController controller = new FileWorkbenchController(service);
        FileWorkbenchService.FileAsset asset =
            new FileWorkbenchService.FileAsset("fil_1", "ses_1", "report.pdf", "report.pdf", "pdf", 12, "sha", "t", false);
        FileWorkbenchService.PreviewInfo preview = new FileWorkbenchService.PreviewInfo("fil_1", 2, "ok");
        FileWorkbenchService.Download png = new FileWorkbenchService.Download("page-1.png", "image/png", new byte[] {1, 2});
        FileWorkbenchService.Download file =
            new FileWorkbenchService.Download("季度报告.pdf", "application/pdf", new byte[] {3, 4});
        FileWorkbenchService.OpenResult open = new FileWorkbenchService.OpenResult(true, "opened", "");
        FileWorkbenchService.Version version = new FileWorkbenchService.Version(1, "sha", "t", "v1");
        FileWorkbenchService.Annotation annotation =
            new FileWorkbenchService.Annotation("ann_1", "fil_1", 1, "P1", "修正数据", "t", "OPEN");

        when(service.list("ses_1")).thenReturn(List.of(asset));
        when(service.asset("ses_1", "fil_1")).thenReturn(asset);
        when(service.inspect("ses_1", "fil_1")).thenReturn("正文");
        when(service.preview("ses_1", "fil_1")).thenReturn(preview);
        when(service.previewPage("ses_1", "fil_1", 1)).thenReturn(png);
        when(service.download("ses_1", "fil_1")).thenReturn(file);
        when(service.open("ses_1", "fil_1")).thenReturn(open);
        when(service.publish("ses_1", "fil_1", "报告", "说明")).thenReturn(Map.of("ok", true));
        when(service.versions("ses_1", "fil_1")).thenReturn(List.of(version));
        when(service.snapshot("ses_1", "fil_1", "初版")).thenReturn(version);
        when(service.revert("ses_1", "fil_1", 1L)).thenReturn(version);
        when(service.annotations("ses_1", "fil_1")).thenReturn(List.of(annotation));
        when(service.annotate("ses_1", "fil_1", 1, "P1", "修正数据")).thenReturn(annotation);
        when(service.changeRequest("ses_1", "fil_1", "ann_1")).thenReturn("prompt");
        JsonNode ops = JSON.readTree("{\"page_numbers\":true}");
        when(service.pdfOperations("ses_1", "fil_1", ops)).thenReturn(asset);

        assertEquals(HttpStatus.OK, controller.list("ses_1").getStatusCode());
        assertEquals(HttpStatus.OK, controller.asset("ses_1", "fil_1").getStatusCode());
        assertEquals(Map.of("text", "正文"), controller.text("ses_1", "fil_1").getBody());
        assertEquals(preview, controller.preview("ses_1", "fil_1").getBody());
        assertArrayEquals(new byte[] {1, 2}, controller.previewPage("ses_1", "fil_1", 1).getBody());

        ResponseEntity<byte[]> dl = controller.download("ses_1", "fil_1");
        assertEquals(MediaType.APPLICATION_PDF, dl.getHeaders().getContentType());
        assertTrue(dl.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION).contains("UTF-8''"));
        assertArrayEquals(new byte[] {3, 4}, dl.getBody());

        assertEquals(open, controller.open("ses_1", "fil_1").getBody());
        assertEquals(HttpStatus.OK,
            controller.publish("ses_1", "fil_1", JSON.readTree("{\"title\":\"报告\",\"summary\":\"说明\"}"))
                .getStatusCode());
        assertEquals(List.of(version), controller.versions("ses_1", "fil_1").getBody());
        assertEquals(version,
            controller.snapshot("ses_1", "fil_1", JSON.readTree("{\"label\":\"初版\"}")).getBody());
        assertEquals(version, controller.revert("ses_1", "fil_1", JSON.readTree("{\"version\":1}")).getBody());
        assertEquals(List.of(annotation), controller.annotations("ses_1", "fil_1").getBody());
        assertEquals(annotation, controller
            .annotate("ses_1", "fil_1", JSON.readTree("{\"page\":1,\"anchor\":\"P1\",\"text\":\"修正数据\"}")).getBody());
        assertEquals(Map.of("prompt", "prompt"), controller.changeRequest("ses_1", "fil_1", "ann_1").getBody());
        assertEquals(asset, controller.pdfOperations("ses_1", "fil_1", ops).getBody());

        verify(service).publish("ses_1", "fil_1", "报告", "说明");
        assertThrows(IllegalArgumentException.class, () -> controller.revert("ses_1", "fil_1", null));
        assertThrows(IllegalArgumentException.class, () -> controller.annotate("ses_1", "fil_1", null));
        ResponseEntity<Map<String, String>> err = controller.failure(new IllegalArgumentException("参数错误"));
        assertEquals(HttpStatus.BAD_REQUEST, err.getStatusCode());
        assertNotNull(err.getBody());
    }
}
