package com.pilot.server.attachment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Attachment;

class AttachmentServiceTest {
    @TempDir
    Path root;

    @Test
    void rejectsMissingImageBytesBeforeSavingOtherFilesOrReturningInvalidPositions() {
        AttachmentService service = new AttachmentService(root);
        for (String missing : new String[] {null, "", "  "}) {
            var image = new AttachmentService.Inbound("empty.png", "image/png", missing);
            var text = new AttachmentService.Inbound("valid.txt", "text/plain", base64("valid"));
            assertThrows(IllegalArgumentException.class,
                () -> service.prepare("invalid", "说明", List.of(image, text), List.of(0)));
            assertFalse(Files.exists(service.sessionDir("invalid")));
        }
    }

    @Test
    void enforcesMobileFileCountAndSmallerConfiguredBudgets() {
        AttachmentService service = new AttachmentService(root);
        var item = new AttachmentService.Inbound("a.txt", "text/plain", base64("a"));
        var batch = Collections.nCopies(17, item);
        assertThrows(IllegalArgumentException.class, () -> service.prepare("mobile", "", batch, List.of(), true));
        service.prepare("web", "", batch, List.of(), false);
        AttachmentService smaller = new AttachmentService(root, new AttachmentLimits(3, 1, 1, 100));
        assertThrows(IllegalArgumentException.class,
            () -> smaller.prepare("small", "", List.of(item, item), List.of(), true));
        assertFalse(Files.exists(service.sessionDir("mobile")));
    }

    @Test
    void inlinesTextAttachmentIntoContent() {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_1", "看看这个类",
            List.of(new AttachmentService.Inbound("A.java", "text/plain", base64("class A {}"))));

        assertTrue(prepared.content().contains("看看这个类"));
        assertTrue(prepared.content().contains("[附件 A.java"));
        assertTrue(prepared.content().contains("class A {}"));
        assertTrue(prepared.content().contains("已保存到"), "文本原件也应保留为可下载附件");
        Path saved = Path.of(prepared.content().split("已保存到 ")[1].split("，")[0].trim());
        assertTrue(Files.exists(saved), "文本附件原件应落盘");
        assertTrue(prepared.attachments().isEmpty(), "文本附件内联即可，不需要再交给模型编码");
    }

    @Test
    void storesImageAttachmentOnDisk() throws IOException {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_1", "看图",
            List.of(new AttachmentService.Inbound("shot.png", "image/png", validOpaquePngBase64(8, 8))));

        assertEquals(1, prepared.attachments().size());
        Attachment attachment = prepared.attachments().get(0);
        assertEquals("shot.png", attachment.name());
        assertEquals("image/jpeg", attachment.mimeType());
        assertTrue(attachment.path().endsWith("-shot.jpg"), attachment.path());
        assertTrue(Files.exists(Path.of(attachment.path())), "图片应落盘而不是塞进对话记忆");
        assertTrue(ImageIO.read(Path.of(attachment.path()).toFile()) != null);
    }

    @Test
    void imagePositionsCountOnlyImageAttachments() throws IOException {
        AttachmentService service = new AttachmentService(root);
        AttachmentService.Prepared prepared = service.prepare("ses_1", "beforeafter",
            List.of(new AttachmentService.Inbound("shot.png", "image/png", validOpaquePngBase64(4, 4)),
                new AttachmentService.Inbound("notes.txt", "text/plain", base64("note"))),
            List.of(6));

        assertEquals(1, prepared.attachments().size());
        assertEquals(List.of(6), prepared.imagePositions());
        assertTrue(prepared.content().contains("notes.txt"));
    }

    @Test
    void acceptsDataUrlPrefixedPayload() {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_1", "", List.of(
            new AttachmentService.Inbound("A.java", "text/plain", "data:text/plain;base64," + base64("int a = 1;"))));

        assertTrue(prepared.content().contains("int a = 1;"));
    }

    @Test
    void inventsPromptWhenOnlyImageHasNoText() throws IOException {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_1", "  ",
            List.of(new AttachmentService.Inbound("shot.png", "image/png", validOpaquePngBase64(4, 4))));

        assertTrue(prepared.content().contains("请看随消息附上的文件"));
        assertTrue(prepared.content().contains("shot.png"));
    }

    @Test
    void inventsPromptWhenOnlyImageHasTextPositions() throws IOException {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_1", "",
            List.of(new AttachmentService.Inbound("shot.png", "image/png", validOpaquePngBase64(4, 4))), List.of(0));

        assertTrue(prepared.content().contains("请看随消息附上的文件"));
        assertTrue(prepared.content().contains("shot.png"));
        assertEquals(List.of(0), prepared.imagePositions());
    }

    @Test
    void rejectsTooManyAttachments() {
        AttachmentService service = new AttachmentService(root);
        List<AttachmentService.Inbound> many = new ArrayList<>();
        for (int i = 0; i < AttachmentLimits.defaults().maxFiles() + 1; i++) {
            many.add(new AttachmentService.Inbound("f" + i + ".png", "image/png", base64("png")));
        }

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_1", "hi", many));
        assertTrue(error.getMessage().contains("最多"), error.getMessage());
    }

    @Test
    void acceptsSixtyFourImageAttachments() throws IOException {
        AttachmentService service = new AttachmentService(root);
        String png = validOpaquePngBase64(4, 4);
        List<AttachmentService.Inbound> many = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            many.add(new AttachmentService.Inbound("f" + i + ".png", "image/png", png));
        }

        AttachmentService.Prepared prepared = service.prepare("ses_1", "看这些图", many);

        assertEquals(64, prepared.attachments().size());
    }

    @Test
    void rejectsOversizeAttachment() {
        AttachmentService service = new AttachmentService(root);
        byte[] big = new byte[AttachmentLimits.defaults().maxFileBytes() + 1];

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_1",
            "hi",
            List.of(new AttachmentService.Inbound("big.bin", "image/png", Base64.getEncoder().encodeToString(big)))));
        assertTrue(error.getMessage().contains("超过"), error.getMessage());
        assertTrue(error.getMessage().contains("单文件上限"), error.getMessage());
        assertTrue(error.getMessage().contains("MB"), "提示应给出可读的大小单位：" + error.getMessage());
    }

    @Test
    void rejectsEmptyFileWithItsOwnReason() {
        AttachmentService service = new AttachmentService(root);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_1",
            "hi", List.of(new AttachmentService.Inbound("empty.bin", "application/octet-stream", ""))));
        assertTrue(error.getMessage().contains("空") || error.getMessage().contains("内容为空"), error.getMessage());
        assertFalse(Files.exists(service.sessionDir("ses_1")), "预检失败不能留下目录");
    }

    @Test
    void rejectsCumulativeAttachmentSizeOverTotalBudget() {
        AttachmentService service = new AttachmentService(root, new AttachmentLimits(64, 2 * 1024 * 1024, 150, 20_000));
        byte[] file = new byte[100];

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class,
                () -> service.prepare("ses_1", "hi", List.of(
                    new AttachmentService.Inbound("a.bin", "image/png", Base64.getEncoder().encodeToString(file)),
                    new AttachmentService.Inbound("b.bin", "image/png", Base64.getEncoder().encodeToString(file)))));
        assertTrue(error.getMessage().contains("总大小"), error.getMessage());
        assertTrue(error.getMessage().contains("单条消息上限"), error.getMessage());
    }

    @Test
    void rejectsOversizedEncodedLengthBeforeDecoding() {
        AttachmentService service = new AttachmentService(root, new AttachmentLimits(64, 1000, 1024 * 1024, 20_000));
        String oversized = "A".repeat(3000);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_1",
            "hi", List.of(new AttachmentService.Inbound("a.txt", "text/plain", oversized))));
        assertTrue(error.getMessage().contains("超过"), error.getMessage());
    }

    @Test
    void compressesOverlongTextInsteadOfTruncatingAway() throws IOException {
        AttachmentService service =
            new AttachmentService(root, new AttachmentLimits(64, 2 * 1024 * 1024, 25 * 1024 * 1024, 100));
        String body = "HEAD" + "x".repeat(200) + "TAIL";

        AttachmentService.Prepared prepared = service.prepare("ses_1", "看日志",
            List.of(new AttachmentService.Inbound("log.txt", "text/plain", base64(body))));

        assertTrue(prepared.content().contains("HEAD"), "保留头部");
        assertTrue(prepared.content().contains("TAIL"), "保留尾部");
        assertTrue(prepared.content().contains("省略中段"), "明确省略标记");
        assertTrue(prepared.content().contains("共 208 字符"), prepared.content());
        Path saved = Path.of(prepared.content().split("已保存到 ")[1].split("，")[0].trim());
        assertTrue(Files.exists(saved), "原件应落盘");
        assertEquals(body, Files.readString(saved), "原件完整可恢复");
    }

    @Test
    void keepsShortTextFullyInlinedWithoutCompression() {
        AttachmentService service =
            new AttachmentService(root, new AttachmentLimits(64, 2 * 1024 * 1024, 25 * 1024 * 1024, 1000));

        AttachmentService.Prepared prepared = service.prepare("ses_1", "看这个类",
            List.of(new AttachmentService.Inbound("A.java", "text/plain", base64("class A {}"))));

        assertTrue(prepared.content().contains("class A {}"));
        assertFalse(prepared.content().contains("省略中段"), "未超预算不应压缩");
    }

    @Test
    void inlinesPdfTextIntoTheMessage() throws IOException {
        Path pdf = root.resolve("invoice.pdf");
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(50, 700);
                stream.showText("Invoice total 42");
                stream.endText();
            }
            document.save(pdf.toFile());
        }
        AttachmentService service = new AttachmentService(root);
        AttachmentService.Prepared prepared =
            service.prepare("ses_pdf", "看这份合同", List.of(new AttachmentService.Inbound("invoice.pdf", "application/pdf",
                Base64.getEncoder().encodeToString(Files.readAllBytes(pdf)))));

        assertTrue(prepared.content().contains("Invoice total 42"), prepared.content());
        assertTrue(prepared.attachments().isEmpty(), "有文字层的 PDF 不需要再走图片通道");
    }

    @Test
    void storesBinaryAndPointsToItsPath() throws IOException {
        AttachmentService service = new AttachmentService(root);
        byte[] pdf = {'%', 'P', 'D', 'F', '-', '1', '.', '7', 0, 1, 2};

        AttachmentService.Prepared prepared = service.prepare("ses_1", "帮我看看这份文档", List
            .of(new AttachmentService.Inbound("doc.pdf", "application/pdf", Base64.getEncoder().encodeToString(pdf))));

        assertTrue(prepared.content().contains("doc.pdf"));
        assertTrue(prepared.content().contains("已保存到"));
        assertTrue(prepared.content().contains("read_attachment"), "保存提示应指到会话附件读取工具");
        assertTrue(prepared.attachments().isEmpty(), "二进制不该走多模态附件通道");
        Path saved = Path.of(prepared.content().split("已保存到 ")[1].split("，")[0].trim());
        assertTrue(Files.exists(saved), "二进制应落盘");
    }

    @Test
    void acceptsMultimegabyteOfficeDocumentWithDefaultLimits() throws IOException {
        // 带图片的 docx 动辄数 MB；默认限额不能把正常文档挡在门外（历史上是 2MB）
        AttachmentService service = new AttachmentService(root);
        byte[] docx = new byte[5 * 1024 * 1024];
        docx[0] = 'P';
        docx[1] = 'K';

        AttachmentService.Prepared prepared = service.prepare("ses_big", "",
            List.of(new AttachmentService.Inbound("材料.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                Base64.getEncoder().encodeToString(docx))));

        assertTrue(prepared.content().contains("材料.docx"));
        assertTrue(prepared.content().contains("read_attachment"));
        Path saved = Path.of(prepared.content().split("已保存到 ")[1].split("，")[0].trim());
        assertEquals(docx.length, Files.size(saved));
    }

    @Test
    void truncatesLongNamesButKeepsExtension() throws IOException {
        AttachmentService service = new AttachmentService(root);
        String longName = "很长的文档名称".repeat(20) + ".docx";
        AttachmentService.Prepared prepared =
            service.prepare("ses_long", "", List.of(new AttachmentService.Inbound(longName, "application/octet-stream",
                Base64.getEncoder().encodeToString(new byte[] {'P', 'K', 3, 4, 1}))));

        String saved = prepared.content().split("已保存到 ")[1].split("，")[0].trim();
        String stored = Path.of(saved).getFileName().toString();
        assertTrue(stored.endsWith(".docx"), stored);
        // UUID 前缀 + 连字符 + 60 个码点
        assertTrue(stored.codePointCount(0, stored.length()) <= 37 + 60, stored);
        assertTrue(Files.isRegularFile(Path.of(saved)));
    }

    @Test
    void normalizesAliasImageMimeTypesSoPositionsLineUp() throws IOException {
        AttachmentService service = new AttachmentService(root);
        // 浏览器可能给 image/jpg：必须和多模态支持的 image/jpeg 视为同一类
        AttachmentService.Prepared prepared = service.prepare("ses_mime", "看图",
            List.of(new AttachmentService.Inbound("shot.jpg", "image/jpg", validJpegBase64(4, 4))), List.of(1));

        assertEquals(1, prepared.attachments().size());
        assertEquals("image/jpeg", prepared.attachments().getFirst().mimeType());
        assertEquals(List.of(1), prepared.imagePositions());
    }

    @Test
    void keepsChineseFilenameOnDiskAndStripsPathSeparators() throws IOException {
        AttachmentService service = new AttachmentService(root);
        AttachmentService.Prepared prepared =
            service.prepare("ses_name", "", List.of(new AttachmentService.Inbound("材料.docx", "application/octet-stream",
                Base64.getEncoder().encodeToString(new byte[] {'P', 'K', 3, 4, 0, 1}))));

        String saved = prepared.content().split("已保存到 ")[1].split("，")[0].trim();
        assertTrue(saved.endsWith("-材料.docx"), saved);
        assertTrue(Files.isRegularFile(Path.of(saved)));

        // 路径分隔符不能逃出会话目录
        AttachmentService.Prepared escaped =
            service.prepare("ses_name", "", List.of(new AttachmentService.Inbound("../../evil.bin",
                "application/octet-stream", Base64.getEncoder().encodeToString(new byte[] {1, 2, 3}))));
        String escapedPath = escaped.content().split("已保存到 ")[1].split("，")[0].trim();
        assertEquals(service.sessionDir("ses_name").toAbsolutePath().normalize(),
            Path.of(escapedPath).getParent().toAbsolutePath().normalize());
    }

    @Test
    void acceptsBinaryOnlyAndRejectsInvalidOrEmptyInput() {
        AttachmentService service = new AttachmentService(root);
        var prepared = service.prepare("ses_1", "", List.of(new AttachmentService.Inbound("doc.pdf", "application/pdf",
            Base64.getEncoder().encodeToString(new byte[] {'%', 'P', 'D', 'F', 0}))));
        assertTrue(prepared.content().contains("read_attachment"));
        for (String invalid : List.of(" ", "====", "A", "a===", "YW!Jj", "data:text/plain,abc")) {
            assertThrows(IllegalArgumentException.class, () -> service.prepare("bad", "",
                List.of(new AttachmentService.Inbound("bad.txt", "text/plain", invalid))));
        }
        assertFalse(Files.exists(service.sessionDir("bad")));
    }

    @Test
    void acceptsExactBudgetAndRejectsWholeBatchBeforeSaving() throws Exception {
        AttachmentService service = new AttachmentService(root, new AttachmentLimits(2, 3, 4, 100));
        service.prepare("exact", "", List.of(new AttachmentService.Inbound("a.txt", "text/plain", "YWI="),
            new AttachmentService.Inbound("b.txt", "text/plain", "Y2Q")));
        try (var files = Files.list(service.sessionDir("exact"))) {
            assertEquals(2, files.count());
        }
        assertThrows(IllegalArgumentException.class,
            () -> service.prepare("over", "", List.of(new AttachmentService.Inbound("a.txt", "text/plain", "YWJj"),
                new AttachmentService.Inbound("b.txt", "text/plain", "Y2Q="))));
        assertFalse(Files.exists(service.sessionDir("over")));
        assertThrows(IllegalArgumentException.class, () -> service.prepare("prefix", "", List
            .of(new AttachmentService.Inbound("a.txt", "text/plain", "data:" + "x".repeat(2000) + ";base64,YQ=="))));
    }

    @Test
    void deleteBySessionRemovesAttachmentDirectory() throws IOException {
        AttachmentService service = new AttachmentService(root);
        service.prepare("ses_1", "hi", List.of(new AttachmentService.Inbound("doc.pdf", "application/pdf",
            Base64.getEncoder().encodeToString(new byte[] {'%', 'P', 'D', 'F'}))));
        Path dir = root.resolve("ses_1");
        assertTrue(Files.isDirectory(dir));

        service.deleteBySession("ses_1");

        assertFalse(Files.exists(dir), "会话删除后附件目录应回收");
    }

    @Test
    void purgeRemovesOrphansAndKeepsLiveSessionAttachments() throws IOException {
        AttachmentService service = new AttachmentService(root);
        Path liveOld = attachment(root.resolve("ses_1"), "old.png");
        Path liveNew = attachment(root.resolve("ses_1"), "new.txt");
        Path orphan = attachment(root.resolve("ses_gone"), "gone.pdf");
        Files.setLastModifiedTime(liveOld, FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));

        AttachmentService.PurgeStats stats = service.purge(List.of("ses_1"));

        assertEquals(1, stats.files(), "只清除孤儿文件");
        assertEquals(1, stats.dirs(), "孤儿目录");
        assertFalse(Files.exists(orphan), "孤儿整目录回收");
        assertTrue(Files.exists(liveOld), "在册会话的历史消息可能仍引用旧附件");
        assertTrue(Files.exists(liveNew), "未过期文件保留");
    }

    @Test
    void purgePreservesCountsWhenLinksPointToDirectoriesBeingPurged() throws IOException {
        AttachmentService service = new AttachmentService(root);
        Path orphan = Files.createDirectory(root.resolve("ses_gone"));
        Path target = Files.createDirectory(orphan.resolve("z-target"));
        try {
            for (int i = 0; i < 12; i++) {
                Files.createSymbolicLink(orphan.resolve("a-link-" + i), target);
            }
            Files.createSymbolicLink(orphan.resolve("zz-link"), target);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("此系统或当前用户不能创建符号链接");
        }

        assertEquals(new AttachmentService.PurgeStats(12, 3), service.purge(List.of()));
        assertFalse(Files.exists(orphan, LinkOption.NOFOLLOW_LINKS));
    }

    private static Path attachment(Path dir, String name) throws IOException {
        Files.createDirectories(dir);
        return Files.writeString(dir.resolve("12345678-1234-1234-1234-123456789abc-" + name), "content");
    }

    @Test
    void resolvesOnlyRegularAttachmentsOwnedByTheSession() throws IOException {
        AttachmentService service = new AttachmentService(root);
        Path directory = root.resolve("ses_1");
        Files.createDirectories(directory);
        String fileName = "12345678-1234-1234-1234-123456789abc-report.docx";
        Path saved = Files.writeString(directory.resolve(fileName), "docx");

        assertEquals(saved, service.resolveAttachment("ses_1", fileName));
        assertThrows(IllegalArgumentException.class, () -> service.resolveAttachment("ses_2", fileName));
        assertThrows(IllegalArgumentException.class, () -> service.resolveAttachment("ses_1", "../" + fileName));
    }

    @Test
    void sniffsUnknownTypeAsText() {
        AttachmentService service = new AttachmentService(root);
        byte[] csv = "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8);

        AttachmentService.Prepared prepared =
            service.prepare("ses_1", "看数据", List.of(new AttachmentService.Inbound("data.unknownext",
                "application/octet-stream", Base64.getEncoder().encodeToString(csv))));

        assertTrue(prepared.content().contains("a,b"), "可解码文本应内联");
    }

    @Test
    void rejectsInvalidBase64() {
        AttachmentService service = new AttachmentService(root);

        assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_1", "hi",
            List.of(new AttachmentService.Inbound("a.txt", "text/plain", "!!!not-base64!!!"))));
    }

    @Test
    void invalidLaterAttachmentDoesNotLeaveEarlierFiles() throws IOException {
        AttachmentService service = new AttachmentService(root);

        assertThrows(IllegalArgumentException.class,
            () -> service.prepare("ses_1", "hi",
                List.of(new AttachmentService.Inbound("image.png", "image/png", validOpaquePngBase64(4, 4)),
                    new AttachmentService.Inbound("broken.png", "image/png", "!!!not-base64!!!"))));

        Path sessionDir = root.resolve("ses_1");
        assertFalse(Files.exists(sessionDir), "验证失败时不应写入任何附件");
    }

    @Test
    void correctsDeclaredImageMimeFromMagicBytesWhileKeepingPositions() throws IOException {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_sniff", "看图",
            List.of(new AttachmentService.Inbound("misnamed.png", "image/png", validJpegBase64(4, 4))), List.of(1));

        assertEquals(1, prepared.attachments().size());
        assertEquals("image/jpeg", prepared.attachments().getFirst().mimeType());
        assertTrue(prepared.attachments().getFirst().path().endsWith("-misnamed.jpg"));
        assertEquals(List.of(1), prepared.imagePositions());
    }

    @Test
    void normalizesOpaquePngToCleanJpegAndCapsResolution() throws IOException {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_norm", "看高清图",
            List.of(new AttachmentService.Inbound("wide.png", "image/png", validOpaquePngBase64(2400, 1200))));

        assertEquals(1, prepared.attachments().size());
        Attachment saved = prepared.attachments().getFirst();
        assertEquals("wide.png", saved.name());
        assertEquals("image/jpeg", saved.mimeType());
        assertTrue(saved.path().endsWith("-wide.jpg"), saved.path());
        BufferedImage decoded = ImageIO.read(Path.of(saved.path()).toFile());
        assertEquals(2048, decoded.getWidth());
        assertEquals(1024, decoded.getHeight());
    }

    @Test
    void preservesTransparentPngAsCleanPng() throws IOException {
        AttachmentService service = new AttachmentService(root);

        AttachmentService.Prepared prepared = service.prepare("ses_trans", "看透明图",
            List.of(new AttachmentService.Inbound("logo.png", "image/png", validTransparentPngBase64(16, 16))));

        assertEquals(1, prepared.attachments().size());
        Attachment saved = prepared.attachments().getFirst();
        assertEquals("image/png", saved.mimeType());
        assertTrue(saved.path().endsWith("-logo.png"), saved.path());
        BufferedImage decoded = ImageIO.read(Path.of(saved.path()).toFile());
        assertEquals(0, (decoded.getRGB(0, 0) >>> 24) & 0xFF);
    }

    @Test
    void rejectsCorruptedOrTruncatedImageAtomicallyBeforeSavingAnyFiles() throws IOException {
        AttachmentService service = new AttachmentService(root);
        byte[] png = Base64.getDecoder().decode(validOpaquePngBase64(16, 16));
        byte[] truncated = Arrays.copyOf(png, png.length - 8);

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class,
            () -> service.prepare("ses_corrupt", "hi",
                List.of(new AttachmentService.Inbound("valid.txt", "text/plain", base64("hello")),
                    new AttachmentService.Inbound("broken.png", "image/png",
                        Base64.getEncoder().encodeToString(truncated)))));

        assertTrue(err.getMessage().contains("已损坏") || err.getMessage().contains("不完整"), err.getMessage());
        assertFalse(Files.exists(service.sessionDir("ses_corrupt")), "任一图片失败时不得在磁盘写入同批其他附件");
    }

    @Test
    void allowsStandaloneBinaryDocumentsAndRejectsPureEmptyMessage() throws IOException {
        AttachmentService service = new AttachmentService(root);

        IllegalArgumentException emptyErr =
            assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_empty", "   ", List.of()));
        assertTrue(emptyErr.getMessage().contains("不能同时为空"), emptyErr.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.prepare("ses_empty", "", null));

        byte[] xlsxBytes = new byte[] {'P', 'K', 3, 4, 0, 1, 2, 3};
        AttachmentService.Prepared prepared = service.prepare("ses_xlsx", "  ",
            List.of(new AttachmentService.Inbound("报表.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                Base64.getEncoder().encodeToString(xlsxBytes))));

        assertTrue(prepared.content().startsWith("请查看并处理随附文件：报表.xlsx"), prepared.content());
        assertTrue(prepared.content().contains("已保存到"), prepared.content());
        assertTrue(prepared.content().contains("read_attachment"), prepared.content());
        Path saved = Path.of(prepared.content().split("已保存到 ")[1].split("，")[0].trim());
        assertTrue(Files.isRegularFile(saved));
        assertEquals(xlsxBytes.length, Files.size(saved));
    }

    @Test
    void rejectsOversizedWhitespacePaddedAndCumulativeEncodedBatchesBeforeDecoding() {
        AttachmentService service = new AttachmentService(root, new AttachmentLimits(4, 100, 150, 20_000));
        // 超过单文件字节上限（即使嵌入大量空白换行）必须在解码前拦截
        String padded = "AAAA\n".repeat(40);
        IllegalArgumentException singleErr = assertThrows(IllegalArgumentException.class, () -> service
            .prepare("ses_pre", "检查", List.of(new AttachmentService.Inbound("big.txt", "text/plain", padded))));
        assertTrue(singleErr.getMessage().contains("单文件上限"), singleErr.getMessage());
        assertFalse(Files.exists(service.sessionDir("ses_pre")));

        // 多文件累计超过总字节上限，整批在解码前拦截且零落盘
        String chunk = Base64.getEncoder().encodeToString(new byte[80]);
        IllegalArgumentException totalErr = assertThrows(IllegalArgumentException.class,
            () -> service.prepare("ses_batch", "检查",
                List.of(new AttachmentService.Inbound("a.bin", "application/octet-stream", chunk),
                    new AttachmentService.Inbound("b.bin", "application/octet-stream", chunk))));
        assertTrue(totalErr.getMessage().contains("总大小"), totalErr.getMessage());
        assertFalse(Files.exists(service.sessionDir("ses_batch")));
    }

    @Test
    void truncatedLongTextPreservesCompleteOriginalFileAndMentionsReadTools() throws IOException {
        AttachmentService service =
            new AttachmentService(root, new AttachmentLimits(64, 2 * 1024 * 1024, 10 * 1024 * 1024, 80));
        String middle = "UNIQUE_MIDDLE_TOKEN_987654321";
        String fullText = "START_PART_" + "a".repeat(120) + middle + "b".repeat(120) + "_END_PART";

        AttachmentService.Prepared prepared = service.prepare("ses_longtxt", "",
            List.of(new AttachmentService.Inbound("trace.log", "text/plain", base64(fullText))));

        assertTrue(prepared.content().startsWith("请查看并处理随附文件：trace.log"), prepared.content());
        assertFalse(prepared.content().contains(middle), "中段应被省略");
        assertTrue(prepared.content().contains("read_file"), "截断提示应指引可用 read_file 回查原件：" + prepared.content());
        Path saved = Path.of(prepared.content().split("已保存到 ")[1].split("，")[0].trim());
        assertEquals(fullText, Files.readString(saved, StandardCharsets.UTF_8), "落盘原件必须完整保留被截断中段");
    }

    private static String validOpaquePngBase64(int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var g = img.createGraphics();
        try {
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", out));
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static String validTransparentPngBase64(int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var g = img.createGraphics();
        try {
            g.setComposite(AlphaComposite.Clear);
            g.fillRect(0, 0, width, height);
            g.setComposite(AlphaComposite.SrcOver);
            g.setColor(Color.RED);
            g.fillRect(4, 4, Math.max(1, width / 2), Math.max(1, height / 2));
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", out));
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static String validJpegBase64(int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "jpeg", out));
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
