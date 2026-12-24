package com.pilot.server.work.files;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.pilot.core.session.SessionService;
import com.pilot.core.tool.office.DocumentRenderer;
import com.pilot.core.tool.office.FilePreviews;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.work.products.WorkProductService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 文件工作台服务：工作区里的真实 Office 文件为唯一源，只负责索引、预览、批注、快照与交付。
 * 用户可随时用本机应用原地编辑同一文件，工作台通过 sha256 感知外部改动。
 */
@Service
public class FileWorkbenchService {

    private static final String ANNOTATION_KIND = "file-annotation"; // 审阅批注在 AutomationStore 中的类别名

    public record FileAsset(String id, String sessionId, String path, String filename, String format, long bytes,
        String sha256, String modifiedAt, boolean changedExternally) {
    }

    public record PreviewInfo(String fileId, int pages, String notice) {
    }

    public record Version(long version, String sha256, String createdAt, String label) {
    }

    public record Annotation(String id, String fileId, int page, String anchor, String text, String createdAt,
        String status) {
    }

    public record OpenResult(boolean ok, String reason, String alternative) {
    }

    public record Download(String filename, String contentType, byte[] content) {
    }

    private final AutomationStore store; // 批注与版本元数据持久化存储
    private final WorkspaceToolFactory workspaces; // 会话工作区路径解析器
    private final SessionService sessions; // 会话归属查询服务
    private final PilotDataDir dataDir; // 运行期预览缓存根目录
    private final WorkProductService products; // 工作成果发布服务
    private final FileWorkbenchVersions versionStore; // 版本快照与原子回退协作者

    public FileWorkbenchService(AutomationStore store, ObjectMapper mapper, WorkspaceToolFactory workspaces,
        SessionService sessions, PilotDataDir dataDir, WorkProductService products) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        ObjectMapper checkedMapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.workspaces = Checks.isNotNull(workspaces, "WorkspaceToolFactory 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.products = Checks.isNotNull(products, "WorkProductService 不能为空");
        this.versionStore = new FileWorkbenchVersions(this.store, checkedMapper, this.dataDir);
    }

    /** 扫描会话工作区里的真实产物文件；不做复制，也不把文件内容存入数据库。 */
    public List<FileAsset> list(String sessionId) throws IOException {
        Path root = root(sessionId);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<FileAsset> assets = new ArrayList<>();
        // 先拿到每个文件最近一次快照，扫描时就能逐个比对本机有没有改动。
        Map<String, Version> latest = versionStore.latestByFile(sessionId);
        for (Path file : FileWorkbenchScanner.scan(root)) {
            String relative = FileWorkbenchScanner.relativePath(root, file);
            assets.add(
                FileWorkbenchScanner.describe(sessionId, file, relative, latest.get(FileWorkbenchScanner.assetId(relative))));
        }
        assets.sort(Comparator.comparing(FileAsset::path));
        return assets;
    }

    public FileAsset asset(String sessionId, String id) throws IOException {
        Path file = resolve(sessionId, id);
        String relative = FileWorkbenchScanner.relativePath(root(sessionId), file);
        List<Version> versions = versions(sessionId, id);
        return FileWorkbenchScanner.describe(sessionId, file, relative, versions.isEmpty() ? null : versions.getLast());
    }

    public Path resolve(String sessionId, String id) throws IOException {
        return FileWorkbenchScanner.resolve(root(sessionId), id);
    }

    /** 纯文本读回，用于内容核对；不含排版。 */
    public String inspect(String sessionId, String id) throws IOException {
        return DocumentRenderer.inspect(resolve(sessionId, id));
    }

    public PreviewInfo preview(String sessionId, String id) throws IOException {
        Path file = resolve(sessionId, id);
        Path directory = previewDirectory(sessionId, id, file);
        FilePreviews.Result result = FilePreviews.generate(file, directory);
        return new PreviewInfo(id, result.pages(), result.notice());
    }

    /** 用户翻页时文件可能刚被替换，按当前内容生成的预览检查页码。 */
    public Download previewPage(String sessionId, String id, int page) throws IOException {
        Path file = resolve(sessionId, id);
        Path directory = previewDirectory(sessionId, id, file);
        FilePreviews.Result result = FilePreviews.generate(file, directory);
        Checks.isTrue(page >= 1 && page <= result.pages(), "页码超出范围：1.." + result.pages());
        Path image = directory.resolve("page-" + page + ".png");
        Checks.isTrue(Files.isRegularFile(image), () -> new IOException("预览图片缺失，请重新生成预览"));
        return new Download("page-" + page + ".png", "image/png", Files.readAllBytes(image));
    }

    public Download download(String sessionId, String id) throws IOException {
        Path file = resolve(sessionId, id);
        String filename = file.getFileName().toString();
        return new Download(filename, FileWorkbenchScanner.contentType(filename), Files.readAllBytes(file));
    }

    /** 调用本机默认应用打开文件；桌面能力不足时返回明确原因与下载替代方案。 */
    public OpenResult open(String sessionId, String id) throws IOException {
        Path file = resolve(sessionId, id);
        if (!BrowserRuntime.desktopAvailable() || !Desktop.isDesktopSupported()) {
            return new OpenResult(false, "当前没有可用的图形桌面或系统文件关联，无法调用本机应用。",
                "请点「下载文件」保存到本机，再用 Word / Excel / PowerPoint 打开编辑。");
        }
        try {
            Desktop.getDesktop().open(file.toFile());
            return new OpenResult(true, "已在系统默认应用中打开 " + file.getFileName(), "");
        } catch (IOException | UnsupportedOperationException e) {
            return new OpenResult(false, "系统没有为 " + FileNames.dotExtension(file) + " 关联可用的应用：" + e.getMessage(),
                "请点「下载文件」保存到本机，再手动选择打开方式。");
        }
    }

    /** 将工作区真实文件直接登记为成果快照。 */
    public Object publish(String sessionId, String id, String title, String summary) throws IOException {
        FileAsset asset = asset(sessionId, id);
        return products.publish(sessionId, null, asset.path(), Copies.trimmedOr(title, asset.filename()),
            Copies.trimmedOr(summary, "从文件工作台发布的 " + asset.filename()), List.of());
    }

    public List<Version> versions(String sessionId, String id) {
        return versionStore.list(sessionId, id);
    }

    /** 把当前内容另存为快照，工作区原文件可以继续编辑。 */
    public Version snapshot(String sessionId, String id, String label) throws IOException {
        return versionStore.snapshot(sessionId, id, label, this::resolve);
    }

    /** 回退前先保留当前版本，之后还能找回原先的内容。 */
    public Version revert(String sessionId, String id, long version) throws IOException {
        return versionStore.revert(sessionId, id, version, this::resolve);
    }

    public List<Annotation> annotations(String sessionId, String id) {
        return versionStore.readMetadata(ANNOTATION_KIND, FileWorkbenchVersions.key(sessionId, id, ""), Annotation.class)
            .values().stream().sorted(Comparator.comparing(Annotation::createdAt)).toList();
    }

    /** 批注单独存，页码超出范围就放在最接近的那一页。 */
    public Annotation annotate(String sessionId, String id, int page, String anchor, String text) throws IOException {
        String trimmedText = Checks.isNotBlank(text, "批注内容不能为空");
        PreviewInfo preview = preview(sessionId, id);
        int boundedPage = Math.max(1, Math.min(page, Math.max(1, preview.pages())));
        String annotationId = "ann_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Annotation annotation = new Annotation(annotationId, id, boundedPage, Copies.trimmed(anchor), trimmedText,
            Instant.now().toString(), "OPEN");
        store.put(ANNOTATION_KIND, FileWorkbenchVersions.key(sessionId, id, annotation.id()), 0,
            versionStore.write(annotation));
        // 还没有快照就把当前文件留一份，以后能看出用户是否用本机应用改过。
        if (versions(sessionId, id).isEmpty()) {
            snapshot(sessionId, id, "批注前自动快照");
        }
        return annotation;
    }

    /** 把审阅批注翻译成可直接发送给模型的最小改动修订指令。 */
    public String changeRequest(String sessionId, String id, String annotationId) throws IOException {
        FileAsset asset = asset(sessionId, id);
        // 只在这个文件的批注中找，避免把另一份文档的修改要求发给模型。
        Annotation annotation = annotations(sessionId, id).stream().filter(item -> item.id().equals(annotationId))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("找不到批注：" + annotationId));
        StringBuilder prompt = new StringBuilder();
        prompt.append("请按下面的审阅批注修改工作区里的真实文件，保持最小改动范围。\n");
        prompt.append("文件：").append(asset.path()).append('\n');
        prompt.append("格式：").append(asset.format()).append('\n');
        prompt.append("位置：第 ").append(annotation.page()).append(" 页");
        if (!annotation.anchor().isBlank()) {
            prompt.append("，锚点 ").append(annotation.anchor());
        }
        prompt.append('\n').append("批注：").append(annotation.text()).append('\n');
        // 要求另存修订版，这样用户还可以拿原文件对照。
        prompt.append("要求：以该文件为 source_path，用 office 的 edit_").append(asset.format());
        prompt.append("（PDF 用页面级操作）生成修订版，只改批注指向的部分，其它内容保持原样；");
        prompt.append("按工具约定另存到同一目录的新文件名，并用 publish_artifact 交付；");
        prompt.append("完成后用 office inspect 读回核对，报告输出路径与检查结果。");
        prompt.append("文件工作台会自动索引新产物。不要把纯文本改扩展名冒充 Office 文件。\n");
        return prompt.toString();
    }

    /** PDF 页面级确定性操作：输出另存为新文件，绝不覆盖源文件。 */
    public FileAsset pdfOperations(String sessionId, String id, JsonNode operations) throws IOException {
        Path source = resolve(sessionId, id);
        Checks.isTrue(source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf"),
            "页面级操作只支持 PDF，可编辑源请用本机应用修改");
        Checks.isTrue(operations != null && operations.size() > 0, "请至少选择一个页面操作");
        Path root = root(sessionId);
        String name = FileNames.stem(source.getFileName().toString()) + "-页面操作-"
            + UUID.randomUUID().toString().substring(0, 8) + ".pdf";
        Path target = source.getParent().resolve(name).normalize();
        Checks.isTrue(target.startsWith(root), "输出路径越界");
        DocumentRenderer.editPdf(source, target, operations, new PathValidator(root), source.getParent());
        String relative = FileWorkbenchScanner.relativePath(root, target);
        return FileWorkbenchScanner.describe(sessionId, target, relative, null);
    }

    /** 会话清理时只删除运行期元数据与预览缓存，保留用户工作区中的真实文件。 */
    public void deleteBySession(String sessionId) {
        for (AutomationStore.Document document : store.list(ANNOTATION_KIND, sessionId + ":")) {
            store.delete(ANNOTATION_KIND, document.id(), document.version());
        }
        Path previewCache = dataDir.file("file-workbench", sessionId);
        if (Files.exists(previewCache)) {
            FileTrees.deleteBestEffort(previewCache);
        }
        versionStore.deleteBySession(sessionId);
    }

    /** 按内容分开存预览，同名文件在本机改过后就不会再读到旧页面。 */
    private Path previewDirectory(String sessionId, String id, Path file) throws IOException {
        return dataDir.file("file-workbench", sessionId, id, Sha256.hex(file, LinkOption.NOFOLLOW_LINKS), "pages");
    }

    private Path root(String sessionId) throws IOException {
        String workspace =
            sessions.find(sessionId).orElseThrow(() -> new IllegalArgumentException(SessionLookup.MISSING)).workspace();
        Path root = workspaces.resolve(workspace);
        return Files.isDirectory(root) ? root.toRealPath() : root.toAbsolutePath().normalize();
    }
}
