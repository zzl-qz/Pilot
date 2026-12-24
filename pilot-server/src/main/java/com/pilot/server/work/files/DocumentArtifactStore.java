package com.pilot.server.work.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import com.pilot.core.tool.office.DocumentRenderer;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 文档工作台派生产物渲染、下载安全校验与目录生命周期协作者。
 */
@Slf4j
class DocumentArtifactStore {

    private static final String ARTIFACT_KIND = "studio-artifact"; // 派生产物在 AutomationStore 中的类别名
    private static final int MAX_EXPORT_FORMATS = 4; // 单次批量导出允许的最大格式数
    private static final int MAX_IMPORT_BLOCKS = 200; // 导入已有成果时提取的最大段落数
    private static final int MAX_INSPECT_CHARS = 2_000; // 读回核验文本截断长度

    private final AutomationStore store; // 产物元数据持久化存储
    private final PilotDataDir dataDir; // 产物导出文件根目录
    private final ObjectMapper json; // 元数据与 spec JSON 编解码器

    DocumentArtifactStore(AutomationStore store, PilotDataDir dataDir, ObjectMapper json) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.json = Checks.isNotNull(json, "ObjectMapper 不能为空");
    }

    /** 整批先校验再渲染并登记派生产物；中途失败时撤回本次全部已生成记录与文件。 */
    DocumentService.RenderResult render(DocumentService.Document document, JsonNode body) {
        List<String> requested = validateFormats(body);
        JsonNode spec = parseSpec(document.spec());
        Path directory = documentDir(document);
        List<DocumentService.Artifact> artifacts = new ArrayList<>();
        List<Path> temps = new ArrayList<>();
        try {
            validateDocumentDirectory(document, true);
            Path realDirectory = directory.toRealPath();
            PathValidator paths = new PathValidator(realDirectory);
            for (String format : requested) {
                artifacts.add(
                    renderSingleFormat(document, spec, body, directory, realDirectory, paths, temps, format));
            }
            return new DocumentService.RenderResult(document, artifacts);
        } catch (Exception e) {
            // 本次已登记和已落盘的产物全部撤回，重试不会留下两份同版本文件
            for (DocumentService.Artifact artifact : artifacts) {
                String key = artifact.id();
                store.get(ARTIFACT_KIND, key).ifPresent(row -> store.delete(ARTIFACT_KIND, key, row.version()));
                deleteFileQuietly(directory.resolve(artifact.filename()));
            }
            throw new IllegalStateException("导出失败：" + e.getMessage(), e);
        } finally {
            // 有的格式还没来得及登记就失败了，临时文件得另外清理。
            for (Path temp : temps) {
                deleteFileQuietly(temp);
            }
        }
    }

    List<DocumentService.Artifact> list(String documentId) {
        return store.list(ARTIFACT_KIND).stream().map(row -> json.readValue(row.payload(), DocumentService.Artifact.class))
            .filter(item -> item.documentId().equals(documentId))
            .sorted(Comparator.comparing(DocumentService.Artifact::createdAt).reversed()).toList();
    }

    /** 校验产物归属、文件名一致性与非符号链接目录边界后返回下载句柄。 */
    DocumentService.Download download(DocumentService.Document document, String artifactId) {
        Checks.isTrue(DocumentService.isSafeId(artifactId), "产物标识非法");
        DocumentService.Artifact artifact = store.get(ARTIFACT_KIND, artifactId)
            .map(row -> json.readValue(row.payload(), DocumentService.Artifact.class))
            .filter(item -> item.documentId().equals(document.id()))
            .orElseThrow(() -> new IllegalArgumentException("产物不存在"));
        // 只认导出时按编号和格式拼出的文件名，记录里夹了路径也不能照着读。
        Checks.isTrue(
            DocumentRenderer.isRenderable(artifact.filename())
                && artifact.filename().equals(artifactId + "." + artifact.format()),
            "产物文件名与记录不一致");
        try {
            Path directory = validateDocumentDirectory(document, false);
            Path realDirectory = directory.toRealPath();
            Path file = directory.resolve(artifact.filename()).normalize();
            // 文件导出后可能被替换成链接，下载时再看一次它实际指向哪里。
            Checks.isTrue(
                file.startsWith(directory) && !Files.isSymbolicLink(file) && Files.isRegularFile(file)
                    && file.toRealPath().startsWith(realDirectory),
                "产物文件已丢失，请重新导出");
            return new DocumentService.Download(file, artifact.filename(), mediaType(artifact.format()));
        } catch (IOException e) {
            throw new IllegalArgumentException("产物文件已丢失，请重新导出", e);
        }
    }

    /** 将已有 Office 成果写入临时目录并提取纯文本段落（不含原排版）。 */
    List<String> importTextBlocks(byte[] bytes, String filename) {
        Checks.isTrue(DocumentRenderer.isRenderable(filename), "该成果不是可导入的 Office 文件");
        Path directory = dataDir.file("studio", "imports");
        Path temp = directory.resolve(".import-" + UUID.randomUUID() + FileNames.dotExtension(filename));
        try {
            Files.createDirectories(directory);
            Files.write(temp, bytes);
            return extractTextBlocks(DocumentRenderer.inspect(temp));
        } catch (IOException e) {
            throw new IllegalStateException("读取成果失败：" + e.getMessage(), e);
        } finally {
            deleteFileQuietly(temp);
        }
    }

    /** 每种格式都从同一份文档生成，检查通过后才放到下载目录的正式文件名下。 */
    private DocumentService.Artifact renderSingleFormat(DocumentService.Document document, JsonNode spec, JsonNode body,
        Path directory, Path realDirectory, PathValidator paths, List<Path> temps, String format) throws Exception {
        Path temp = directory.resolve(".tmp-" + UUID.randomUUID() + "." + format);
        temps.add(temp);
        String verification = DocumentRenderer.render(temp, format, spec, paths);
        // 先做完 PDF 的页面调整，再读回核对、计算大小和摘要。
        verification += applyPdfOperations(temp, format, body, directory, realDirectory, paths, temps);
        verification += "；读回：" + truncate(DocumentRenderer.inspect(temp));
        byte[] bytes = Files.readAllBytes(temp);
        String artifactId = DocumentService.newId("sta");
        String filename = artifactId + "." + format;
        Path target = directory.resolve(filename);
        Files.move(temp, target);
        DocumentService.Artifact artifact = new DocumentService.Artifact(artifactId, document.id(),
            document.version(), format, filename, bytes.length, Sha256.hex(bytes), verification,
            Instant.now().toString());
        // 文件已经改了名，登记冲突时得单独删，外层只知道临时文件名。
        if (!store.put(ARTIFACT_KIND, artifactId, 0, json.writeValueAsString(artifact))) {
            deleteFileQuietly(target);
            throw new IllegalStateException("产物标识冲突，请重试");
        }
        return artifact;
    }

    /** 先把修改结果写到另一个文件，成功后再替换刚导出的 PDF。 */
    private String applyPdfOperations(Path temp, String format, JsonNode body, Path directory, Path realDirectory,
        PathValidator paths, List<Path> temps) throws Exception {
        if (!"pdf".equals(format)) return "";
        JsonNode operations = body.path("pdf_operations");
        if (!operations.isObject() || operations.size() == 0) return "";
        Path edited = directory.resolve(".tmp-" + UUID.randomUUID() + ".pdf");
        temps.add(edited);
        String summary = "；" + DocumentRenderer.editPdf(temp, edited, operations, paths, realDirectory);
        Files.move(edited, temp, StandardCopyOption.REPLACE_EXISTING);
        return summary;
    }

    /** 按非空行拆成可编辑的段落，达到导入上限就停。 */
    private static List<String> extractTextBlocks(String text) {
        List<String> blocks = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank()) continue;
            if (blocks.size() >= MAX_IMPORT_BLOCKS) break;
            blocks.add(line.strip());
        }
        return blocks;
    }

    /** 删除指定文档下的全部派生产物记录及其磁盘导出目录。 */
    void deleteByDocument(DocumentService.Document document) {
        for (AutomationStore.Document row : store.list(ARTIFACT_KIND)) {
            DocumentService.Artifact artifact = json.readValue(row.payload(), DocumentService.Artifact.class);
            if (artifact.documentId().equals(document.id())) {
                deleteRow(ARTIFACT_KIND, row.id());
            }
        }
        deleteDirectory(documentDir(document));
    }

    /** 清理可以重试，已删掉的记录跳过，版本变了则报错。 */
    void deleteRow(String kind, String id) {
        store.get(kind, id).ifPresent(row -> Checks.isTrue(store.delete(kind, id, row.version()),
            () -> new IllegalStateException("清理文档记录失败：" + kind + "/" + id)));
    }

    private List<String> validateFormats(JsonNode body) {
        JsonNode formats = body == null ? null : body.path("formats");
        Checks.isTrue(formats != null && formats.isArray() && !formats.isEmpty() && formats.size() <= MAX_EXPORT_FORMATS,
            "formats 须为 1–4 个导出格式");
        // 整批先校验再渲染，避免首项有效、后项无效时留下半批产物
        List<String> requested = new ArrayList<>();
        for (JsonNode item : formats) {
            Checks.isTrue(item.isTextual() && DocumentRenderer.FORMATS.contains(item.asText()), "不支持的导出格式：" + item);
            String format = item.asText();
            Checks.isTrue(!requested.contains(format), "导出格式不能重复：" + format);
            requested.add(format);
        }
        return requested;
    }

    private JsonNode parseSpec(String rawSpec) {
        try {
            return json.readTree(rawSpec);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("可编辑源不是合法 JSON，无法导出");
        }
    }

    private Path documentDir(DocumentService.Document document) {
        Path studio = dataDir.file("studio").toAbsolutePath().normalize();
        Checks.isTrue(DocumentService.isSafeId(document.id()) && document.id().startsWith("doc_"), "文档标识非法");
        return studio.resolve(document.id()).normalize();
    }

    /** 导出时可以建目录，下载时目录丢了要报错。 */
    private Path validateDocumentDirectory(DocumentService.Document document, boolean create) throws IOException {
        Path studio = dataDir.file("studio").toAbsolutePath().normalize();
        if (create) {
            Files.createDirectories(studio);
        }
        Path directory = documentDir(document);
        if (create) {
            Files.createDirectories(directory);
        }
        try {
            // 目录可能已经存在，拼出来的路径看着没问题，实际却可能是指向外面的链接。
            assertStudioDirectory(studio.toRealPath(), directory);
        } catch (IOException e) {
            throw new IllegalArgumentException("文档目录不可用", e);
        }
        return directory;
    }

    /** 先核实要删的目录属于工作台，再尽量逐个删除，最后一起报告没删掉的路径。 */
    private void deleteDirectory(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        Path studio = dataDir.file("studio").toAbsolutePath().normalize();
        try {
            assertStudioDirectory(studio.toRealPath(), directory);
        } catch (IOException e) {
            throw new IllegalStateException("无法验证文档目录", e);
        }
        List<String> failures = new ArrayList<>();
        FileTrees.deleteBestEffort(directory, (path, error) -> failures.add(path + "：" + error.getMessage()));
        Checks.isTrue(failures.isEmpty(), () -> new IllegalStateException("清理文档导出目录失败：" + String.join("；", failures)));
    }

    private static void assertStudioDirectory(Path realStudio, Path directory) throws IOException {
        Path realDirectory = directory.toRealPath();
        Checks.isTrue(!Files.isSymbolicLink(directory) && realDirectory.startsWith(realStudio), "文档目录越界");
    }

    private static void deleteFileQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            // 清理失败不影响错误上报；下次导出使用新的产物标识，不会覆盖
            log.debug("清理文档临时或回滚文件失败：{}", file, ex);
        }
    }

    private static String mediaType(String format) {
        return switch (format) {
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "pdf" -> "application/pdf";
            default -> "application/octet-stream";
        };
    }

    private static String truncate(String text) {
        return text.length() > MAX_INSPECT_CHARS ? text.substring(0, MAX_INSPECT_CHARS) + "…" : text;
    }
}
