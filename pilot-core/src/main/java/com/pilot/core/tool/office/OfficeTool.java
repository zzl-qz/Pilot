package com.pilot.core.tool.office;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import lombok.Getter;
import lombok.Setter;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.CellValue;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.Dimension;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 内置 Office 文档工具：支持 OOXML/PDF 创建、非覆盖编辑、公式校验、结构读回与页面渲染，无外部 Office 依赖
 */
@ToolMeta(name = ToolNames.OFFICE)
public class OfficeTool extends BoundTool<OfficeTool.Args> {

    public record Args(
            @Param(desc = "生成、编辑、检查或渲染动作", enumValues = {
                    "create_xlsx", "create_pptx", "create_docx", "create_pdf",
                    "edit_xlsx", "edit_docx", "edit_pptx",
                    "inspect", "render_pptx", "render_pdf"}) String action,
            @Param(desc = "工作区内的 xlsx/pptx/docx/pdf 路径；创建与编辑都不得覆盖已有文件") String path,
            @Param(desc = "写操作必需的 JSON 规格文件；格式见工具说明", required = false) String spec_path,
            @Param(desc = "edit_* 必需的原始文件，编辑结果另存到 path", required = false) String source_path,
            @Param(desc = "仅 render_pdf：页码或范围，例如 3 或 2-5，默认全部页", required = false) String pages) {
    }

    private static final ObjectMapper JSON = Jsons.mapper(); // 规格读取与检查结果序列化器
    private static final List<String> ACTIONS = List.of(
            "create_xlsx", "create_pptx", "create_docx", "create_pdf",
            "edit_xlsx", "edit_docx", "edit_pptx",
            "inspect", "render_pptx", "render_pdf"); // 支持的动作白名单

    private final PathValidator paths; // 工作区路径边界校验器
    private final SnapshotSink snapshots; // 写前/写后文件快照接收器

    public OfficeTool(PathValidator paths, SnapshotSink snapshots) {
        super(Args.class);
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.snapshots = Checks.isNotNull(snapshots, "快照接收器不能为空");
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return args != null && "inspect".equals(args.get("action"));
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Args args) {
        List<Path> temps = new ArrayList<>();
        try {
            OfficeSupport.hardenZip();
            String action = args == null ? null : args.action();
            Checks.isTrue(action != null && ACTIONS.contains(action), "未知 office action：" + action);
            Path file = paths.resolve(args.path());

            // 1. 只读检查与页面渲染动作直接分发
            if ("inspect".equals(action)) {
                return ToolResult.text(inspect(file));
            }
            if ("render_pdf".equals(action)) {
                return OfficePdf.render(file, args.pages());
            }
            if ("render_pptx".equals(action)) {
                return renderPptx(file);
            }

            // 2. 创建或编辑动作先装配待生成清单，全部校验通过后统一原子落盘
            JsonNode spec = readSpec(args);
            List<Pending> pending = buildPending(action, file, args, spec);
            return deliver(pending, temps);
        } catch (Exception e) {
            return ToolResult.text("ERROR: Office 操作失败：" + e.getMessage());
        } finally {
            deleteTempsBestEffort(temps);
        }
    }

    // 尽力清理本次生成的临时文件，防止报错退出后工作区留一堆隐藏残留
    private static void deleteTempsBestEffort(List<Path> temps) {
        for (Path temp : temps) {
            deleteTempBestEffort(temp);
        }
    }

    private static void deleteTempBestEffort(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (Exception ignored) {
            // 临时文件清理失败不影响已交付结果
        }
    }

    // 按动作类型拼出待生成任务清单：编辑动作严禁覆盖原文件，create_docx 支持顺带导出同名 PDF
    private List<Pending> buildPending(String action, Path file, Args args, JsonNode spec) throws Exception {
        List<Pending> pending = new ArrayList<>();

        // 编辑分支：先验证源文档存在且大小合规，强制另存为新路径保护原稿
        if (action.startsWith("edit_")) {
            Path source = paths.resolve(args.source_path());
            OfficeSupport.bounded(source, OfficeSupport.MAX_OFFICE_BYTES);
            Checks.isTrue(!source.equals(file), "编辑结果必须另存为新文件，不能覆盖 source_path");
            switch (action) {
                case "edit_xlsx" -> pending.add(new Pending(file, ".xlsx", t -> OfficeWorkbookRenderer.edit(source, t, spec)));
                case "edit_docx" -> pending.add(new Pending(file, ".docx", t -> OfficeDocx.edit(source, t, spec)));
                case "edit_pptx" -> pending.add(new Pending(file, ".pptx", t -> OfficePresentationRenderer.edit(source, t, spec)));
                default -> throw new IllegalArgumentException("未知编辑动作：" + action);
            }
            return pending;
        }

        // 新建分支：按格式挂对应生成器；create_docx 若在规格里填了 pdf_path，就顺手把 PDF 一起算进同一批原子交付
        switch (action) {
            case "create_xlsx" -> pending.add(new Pending(file, ".xlsx", t -> OfficeWorkbookRenderer.create(spec, t)));
            case "create_pptx" -> pending.add(new Pending(file, ".pptx", t -> OfficePresentationRenderer.create(spec, t)));
            case "create_docx" -> {
                pending.add(new Pending(file, ".docx", t -> OfficeDocx.create(t, spec)));
                String pdfPath = OfficeSupport.text(spec, "pdf_path", 500, false);
                if (!pdfPath.isBlank()) {
                    pending.add(new Pending(paths.resolve(pdfPath), ".pdf", t -> OfficePdf.create(t, spec, paths)));
                }
            }
            case "create_pdf" -> pending.add(new Pending(file, ".pdf", t -> OfficePdf.create(t, spec, paths)));
            default -> throw new IllegalArgumentException("未知创建动作：" + action);
        }
        return pending;
    }

    // 读取并解析规格 JSON，限制体积上限防大文件打爆解析器
    private JsonNode readSpec(Args args) throws Exception {
        Path specFile = paths.resolve(args == null ? null : args.spec_path());
        OfficeSupport.bounded(specFile, OfficeSupport.MAX_SPEC_BYTES);
        return JSON.readTree(Files.readString(specFile));
    }

    /**
     * 先在临时文件生成全部产物并读回校验，全部通过后再依次落盘，避免失败留下半成品
     */
    private ToolResult deliver(List<Pending> pending, List<Path> temps) throws Exception {
        // 1. 先检查所有目标后缀和冲突，确认不会覆盖已有文件再动手生成
        for (Pending item : pending) {
            Checks.isTrue(item.getTarget().toString().toLowerCase(Locale.ROOT).endsWith(item.getExtension()),
                    "目标扩展名必须为 " + item.getExtension());
            Checks.isTrue(!Files.exists(item.getTarget()),
                    "目标已存在，请选择新文件名；不会覆盖原件：" + paths.display(item.getTarget()));
        }

        // 2. 全部先写进同目录临时文件并独立 inspect 验一遍，有一份坏了就全员回滚不落盘
        for (Pending item : pending) {
            Files.createDirectories(item.getTarget().getParent());
            Path temp = Files.createTempFile(item.getTarget().getParent(), ".pilot-office-", item.getExtension());
            item.setTemp(temp);
            temps.add(temp);
            item.getGenerator().write(temp);
            OfficeSupport.bounded(temp, OfficeSupport.MAX_OFFICE_BYTES);
            item.setVerification(inspect(temp));
        }

        // 3. 验收全过后再逐个改名就位并记前后快照，PPTX/PDF 额外提醒走视觉渲染验收
        List<String> changed = new ArrayList<>();
        List<String> checks = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        for (Pending item : pending) {
            Path target = item.getTarget();
            snapshots.beforeWrite(target);
            Files.move(item.getTemp(), target);
            snapshots.afterWrite(target);

            String display = paths.display(target);
            changed.add(display);
            checks.add("office inspect " + display + " → exit 0");
            out.append("已生成并重新解析 ").append(display).append('\n').append(item.getVerification()).append('\n');
            if (".pptx".equals(item.getExtension())) {
                out.append("尚需 render_pptx 查看每页图片，结构通过不代表视觉验收。\n");
            }
            if (".pdf".equals(item.getExtension())) {
                out.append("尚需 render_pdf 查看每页图片，结构通过不代表视觉验收。\n");
            }
        }
        return new ToolResult(out.toString().strip(), changed, checks);
    }

    // 按扩展名把文档读回成结构化 JSON 摘要，过长时截断防止塞爆对话窗口
    private String inspect(Path file) throws Exception {
        OfficeSupport.bounded(file, OfficeSupport.MAX_OFFICE_BYTES);
        String result = switch (OfficeSupport.extension(file)) {
            case ".xlsx" -> spreadsheetInspect(file);
            case ".pptx" -> presentationInspect(file);
            case ".docx" -> OfficeDocx.inspect(file);
            case ".pdf" -> OfficePdf.inspect(file);
            default -> throw new IllegalArgumentException("仅支持 xlsx/pptx/docx/pdf 的检查");
        };
        return result.length() > OfficeSupport.MAX_INSPECT_CHARS
                ? result.substring(0, OfficeSupport.MAX_INSPECT_CHARS) + "\n（展示已截断，不能当作完整 JSON）"
                : result;
    }

    // 检查工作簿：拦截外部引用，逐表求值并抽样返回单元格结果
    private static String spreadsheetInspect(Path file) throws Exception {
        List<Object> items = new ArrayList<>();
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); XSSFWorkbook book = new XSSFWorkbook(in)) {
            Checks.isTrue(book.getExternalLinksTable().isEmpty(), "工作簿含外部引用，不自动计算");
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            FormulaEvaluator evaluator = book.getCreationHelper().createFormulaEvaluator();
            int[] count = {0};
            for (Sheet sheet : book) {
                items.add(inspectSheet(sheet, formatter, evaluator, count));
            }
        }
        return JSON.writeValueAsString(Map.of("parsed", true, "format", "xlsx", "items", items));
    }

    // 汇总单张工作表的行数与最多 200 个抽样单元格
    private static Map<String, Object> inspectSheet(Sheet sheet, DataFormatter formatter, FormulaEvaluator evaluator,
                                                    int[] count) {
        List<Object> values = new ArrayList<>();
        for (Row row : sheet) {
            inspectRow(row, formatter, evaluator, count, values);
        }
        return Map.of(
                "name", sheet.getSheetName(),
                "rows", sheet.getLastRowNum() + 1,
                "sample_cells", values);
    }

    private static void inspectRow(Row row, DataFormatter formatter, FormulaEvaluator evaluator, int[] count,
                                   List<Object> values) {
        for (Cell cell : row) {
            Checks.isTrue(++count[0] <= 50_000, "超过 50000 单元格检查上限");
            inspectCell(cell, formatter, evaluator, values);
        }
    }

    // 逐格求值并校验不能算成 #REF!/#DIV/0! 等公式错误；前 200 格收入抽样列表
    private static void inspectCell(Cell cell, DataFormatter formatter, FormulaEvaluator evaluator,
                                    List<Object> values) {
        // 先跑公式求值，遇到 POI 不支持的函数或循环引用栈溢出时记失败但不中断检查
        CellValue computed = null;
        boolean evaluationFailed = false;
        try {
            computed = evaluator.evaluate(cell);
        } catch (RuntimeException | StackOverflowError failure) {
            evaluationFailed = true;
        }
        Checks.isTrue(computed == null || computed.getCellType() != CellType.ERROR,
                () -> new IllegalArgumentException("单元格计算错误：" + cell.getAddress()));

        // 每张表只采样前 200 个单元格，公式求值失败时退回展示公式原文
        if (values.size() >= 200) return;
        String rendered = evaluationFailed && cell.getCellType() == CellType.FORMULA
                ? "=" + cell.getCellFormula()
                : OfficeSupport.safeCellText(cell, formatter, evaluator);
        values.add(Map.of(
                "cell", cell.getAddress().formatAsString(),
                "value", rendered,
                "formula", cell.getCellType() == CellType.FORMULA ? cell.getCellFormula() : ""));
    }

    // 检查 PPTX 结构：卡住 40 页上限，逐页抽出所有文本框文字供核对
    private static String presentationInspect(Path file) throws Exception {
        List<Object> items = new ArrayList<>();
        OfficeSupport.hardenZip();

        // 打开演示文稿并按页收集文本内容
        try (InputStream in = Files.newInputStream(file); XMLSlideShow deck = new XMLSlideShow(in)) {
            Checks.isTrue(deck.getSlides().size() <= 40, "超过 40 页检查上限");
            for (XSLFSlide slide : deck.getSlides()) {
                String text = slide.getShapes().stream()
                        .filter(XSLFTextShape.class::isInstance)
                        .map(XSLFTextShape.class::cast)
                        .map(XSLFTextShape::getText)
                        .collect(Collectors.joining("\n"));
                items.add(Map.of("slide", slide.getSlideNumber(), "text", text));
            }
        }
        return JSON.writeValueAsString(Map.of("parsed", true, "format", "pptx", "items", items));
    }

    // 把 PPTX 逐页渲染成 PNG 落到独立预览目录，并附前四页图片给模型肉眼自检
    private ToolResult renderPptx(Path file) throws Exception {
        OfficeSupport.bounded(file, OfficeSupport.MAX_OFFICE_BYTES);
        OfficeSupport.ensureCjkFontRegistered();
        Checks.isTrue(".pptx".equals(OfficeSupport.extension(file)), "需要 pptx 文件");

        // 每次渲染用带随机后缀的新目录，避免撞上旧预览图；中途报错也把已画出的页带回方便排障
        Path directory = paths.resolve(paths.display(file) + ".preview-" + UUID.randomUUID());
        List<Attachment> images = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); XMLSlideShow deck = new XMLSlideShow(in)) {
            Checks.isTrue(!deck.getSlides().isEmpty() && deck.getSlides().size() <= 40, "页数必须为 1–40");
            Dimension size = deck.getPageSize();
            Checks.isTrue(size.width >= 1 && size.height >= 1 && size.width <= 2000 && size.height <= 2000,
                    "页面尺寸超过渲染上限");
            Files.createDirectory(directory);
            for (XSLFSlide slide : deck.getSlides()) {
                renderSingleSlide(slide, size, directory, changed, images);
            }
        } catch (Exception failure) {
            return new ToolResult(
                    "ERROR: 渲染未完成：" + failure.getMessage() + "；已生成 " + changed.size() + " 页，目录="
                            + paths.display(directory),
                    changed, List.of(), images);
        }
        return new ToolResult(
                "已渲染 " + changed.size() + " 页，图片目录：" + paths.display(directory)
                        + "。仅附前四页，其余请 read_file 逐页检查；字体依赖本机，须检查缺字、重叠和裁切。",
                changed, List.of("office render_pptx " + paths.display(file) + " → exit 0"), images);
    }

    // 渲染单页幻灯片并落盘记快照，最多只把前四页挂进返回附件
    private void renderSingleSlide(XSLFSlide slide, Dimension size, Path directory, List<String> changed,
                                   List<Attachment> images) throws Exception {
        BufferedImage image = FilePreviews.renderSlide(slide, size);
        Path png = directory.resolve("slide-" + slide.getSlideNumber() + ".png");
        snapshots.beforeWrite(png);
        ImageIO.write(image, "png", png.toFile());
        changed.add(paths.display(png));
        snapshots.afterWrite(png);
        if (images.size() < 4) {
            images.add(new Attachment(png.getFileName().toString(), "image/png", png.toString()));
        }
    }

    @FunctionalInterface
    private interface Generator {
        void write(Path temp) throws Exception;
    }

    @Getter
    private static class Pending {

        private final Path target; // 目标落盘路径
        private final String extension; // 要求的目标文件扩展名
        private final Generator generator; // 临时文件写入回调
        @Setter
        private Path temp; // 待验收临时文件路径
        @Setter
        private String verification; // 读回验收 JSON 摘要

        private Pending(Path target, String extension, Generator generator) {
            this.target = target;
            this.extension = extension;
            this.generator = generator;
        }
    }
}
