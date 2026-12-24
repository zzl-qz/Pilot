package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.sqlite.SQLiteConfig;

import com.pilot.core.tool.office.OfficeSupport;

/**
 * 纯 Java 结构化文件预览解析器：支持 Word(.docx)、Excel(.xlsx/.xls)、PowerPoint(.pptx)、ZIP 归档与只读 SQLite 数据库。
 */
final class UniversalFilePreviewParsers {

    private static final int MAX_DOCX_BLOCKS = 600; // Word 最多提取的段落与表格块数
    private static final int MAX_SHEETS = 20; // Excel 最多读取的工作表数量
    private static final int MAX_SHEET_ROWS = 300; // 单工作表最多读取的行数
    private static final int MAX_SHEET_COLS = 40; // 单工作表最多读取的列数
    private static final int MAX_SQLITE_TABLES = 20; // SQLite 最多展示的表/视图数量
    private static final int MAX_SQLITE_ROWS = 200; // SQLite 单表最多读取的行数
    private static final int MAX_SQLITE_COLS = 40; // SQLite 单表最多读取的列数
    private static final int MAX_SLIDES = 120; // PPT 最多读取的幻灯片页数
    private static final int MAX_ARCHIVE_ENTRIES = 500; // 压缩包最多列出的条目数
    private static final byte[] SQLITE_MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII); // SQLite 文件头魔数
    private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+"); // 幻灯片备注页码行

    private UniversalFilePreviewParsers() {
    }

    /** 先检查文件大小再解开 Word 文档，太大时引导用户下载原件。 */
    static UniversalFilePreviewService.StructuredPreview parseDocx(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_OFFICE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("docx", "Word 文档超过 30 MB，请使用「系统打开」或「下载」查看。");
        }
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); XWPFDocument doc = new XWPFDocument(in)) {
            return readDocxBlocks(doc);
        }
    }

    /** 按文档中实际出现的顺序取段落和表格，不把两种内容拆开重排。 */
    private static UniversalFilePreviewService.StructuredPreview readDocxBlocks(XWPFDocument doc) {
        List<UniversalFilePreviewService.DocBlock> blocks = new ArrayList<>();
        boolean truncated = false;
        for (IBodyElement element : doc.getBodyElements()) {
            if (blocks.size() >= MAX_DOCX_BLOCKS) {
                truncated = true;
                break;
            }
            UniversalFilePreviewService.DocBlock block = toDocxBlock(element);
            if (block != null) blocks.add(block);
        }
        return new UniversalFilePreviewService.StructuredPreview("docx", truncated, null, blocks, null, null, null);
    }

    /** 正文保留标题级别，表格保留行列，空内容无需占用预览名额。 */
    private static UniversalFilePreviewService.DocBlock toDocxBlock(IBodyElement element) {
        if (element instanceof XWPFParagraph paragraph) {
            String text = paragraph.getText() == null ? "" : paragraph.getText().strip();
            return text.isEmpty() ? null
                : new UniversalFilePreviewService.DocBlock("paragraph", headingLevel(paragraph.getStyle()), text, null);
        }
        if (element instanceof XWPFTable table) {
            List<List<String>> rows = readDocxTable(table);
            return rows.isEmpty() ? null : new UniversalFilePreviewService.DocBlock("table", 0, "", rows);
        }
        return null;
    }

    /** 按工作表分别读取 Excel，并告诉界面有没有省略数据。 */
    static UniversalFilePreviewService.StructuredPreview parseXlsx(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_OFFICE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("xlsx", "Excel 表格超过 30 MB，请使用「系统打开」或「下载」查看。");
        }
        List<UniversalFilePreviewService.SheetData> sheets = new ArrayList<>();
        boolean truncated = false;
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); Workbook workbook = WorkbookFactory.create(in)) {
            // 整个工作簿共用公式计算器，公式引用别的工作表时也能取到值。
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            int count = workbook.getNumberOfSheets();
            if (count > MAX_SHEETS) {
                truncated = true;
            }
            for (int s = 0; s < Math.min(count, MAX_SHEETS); s++) {
                UniversalFilePreviewService.SheetData parsed = readSheet(workbook.getSheetAt(s), formatter, evaluator);
                // 漏掉整张表或只省略表里的一部分都要标明。
                truncated |= parsed.truncated();
                sheets.add(parsed);
            }
        }
        return new UniversalFilePreviewService.StructuredPreview("xlsx", truncated, null, null, sheets, null, null);
    }

    /** 按原来的页码预览幻灯片，文件过大时保留打开原件的入口。 */
    static UniversalFilePreviewService.StructuredPreview parsePptx(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_OFFICE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("pptx", "PPT 演示文稿超过 30 MB，请使用「系统打开」或「下载」查看。");
        }
        List<UniversalFilePreviewService.SlideData> slides = new ArrayList<>();
        boolean truncated;
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); XMLSlideShow ppt = new XMLSlideShow(in)) {
            List<XSLFSlide> allSlides = ppt.getSlides();
            // 超出展示上限的页不再提取内容，界面仍要提示还有后续页面。
            truncated = allSlides.size() > MAX_SLIDES;
            int limit = Math.min(allSlides.size(), MAX_SLIDES);
            for (int i = 0; i < limit; i++) {
                slides.add(readSlide(allSlides.get(i), i + 1));
            }
        }
        return new UniversalFilePreviewService.StructuredPreview("pptx", truncated, null, null, null, slides, null);
    }

    /** 压缩包只列目录和文件大小，不把内容解到工作区。 */
    static UniversalFilePreviewService.StructuredPreview parseArchive(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_ARCHIVE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("archive", "压缩包超过 200 MB，请使用「系统打开」查看。");
        }
        List<UniversalFilePreviewService.ArchiveItem> items = new ArrayList<>();
        boolean truncated;
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements() && items.size() < MAX_ARCHIVE_ENTRIES) {
                ZipEntry entry = entries.nextElement();
                items.add(new UniversalFilePreviewService.ArchiveItem(entry.getName(), entry.isDirectory(),
                    Math.max(0L, entry.getSize()), Math.max(0L, entry.getCompressedSize())));
            }
            // 恰好列到上限不代表被截断，还得看后面是否真有条目。
            truncated = entries.hasMoreElements();
        }
        return new UniversalFilePreviewService.StructuredPreview("archive", truncated, null, null, null, null, items);
    }

    /** 先看文件头确认是 SQLite，再只读打开，避免把普通 .db 文件当成数据库。 */
    static UniversalFilePreviewService.StructuredPreview parseSqlite(Path file, long size)
        throws IOException, SQLException {
        if (!hasSqliteMagic(file)) return null;
        if (size > UniversalFilePreviewService.MAX_SQLITE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("sqlite",
                "SQLite 数据库超过 100 MB，请使用「系统打开」或下载后用专业工具查看。");
        }
        SQLiteConfig config = new SQLiteConfig();
        // 预览不能修改用户的数据，遇到其他程序占用也不长时间等待。
        config.setReadOnly(true);
        config.setBusyTimeout(2000);
        String url = "jdbc:sqlite:" + file.toAbsolutePath().normalize();
        List<UniversalFilePreviewService.SheetData> tables = new ArrayList<>();
        boolean truncated;
        try (Connection conn = DriverManager.getConnection(url, config.toProperties())) {
            List<String> tableNames = new ArrayList<>();
            // 每张表当作一个工作表展示，表太多或行列超限都算预览不完整。
            truncated = readSqliteTableNames(conn, tableNames);
            for (String tableName : tableNames) {
                UniversalFilePreviewService.SheetData sheet = readSqliteTable(conn, tableName);
                truncated |= sheet.truncated();
                tables.add(sheet);
            }
        }
        return new UniversalFilePreviewService.StructuredPreview("sqlite", truncated, null, null, tables, null, null);
    }

    /** 列出用户的表和视图，跳过 SQLite 自己维护的表。 */
    private static boolean readSqliteTableNames(Connection conn, List<String> tableNames) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' ORDER BY type, name");
            ResultSet rs = ps.executeQuery()) {
            return collectTableNames(rs, tableNames);
        }
    }

    /** 多读到一个表名才算超出上限，返回值用来提示还有表没显示。 */
    private static boolean collectTableNames(ResultSet rs, List<String> tableNames) throws SQLException {
        while (rs.next()) {
            if (tableNames.size() >= MAX_SQLITE_TABLES) return true;
            String name = rs.getString(1);
            if (name != null && !name.isBlank()) tableNames.add(name);
        }
        return false;
    }

    /** 按原位置保留空单元格，避免后面的文字挪到前一列。 */
    private static List<List<String>> readDocxTable(XWPFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell cell : row.getTableCells()) {
                cells.add(cell.getText() == null ? "" : cell.getText().strip());
            }
            rows.add(cells);
        }
        return rows;
    }

    /** 从中英文样式名里找标题级别，没写具体级别的标题按二级展示。 */
    private static int headingLevel(String style) {
        if (style == null || style.isBlank()) return 0;
        String lower = style.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("heading") && !lower.startsWith("标题")) return "title".equals(lower) ? 1 : 0;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c >= '1' && c <= '6') return c - '0';
        }
        return 2;
    }

    /** 预览只取前面几行几列，同时保留这张表实际读到的总行数。 */
    private static UniversalFilePreviewService.SheetData readSheet(Sheet sheet, DataFormatter formatter,
        FormulaEvaluator evaluator) {
        List<List<String>> rows = new ArrayList<>();
        int maxCol = 0;
        boolean sheetTruncated = false;
        int totalRows = 0;
        for (Row row : sheet) {
            totalRows++;
            // 超过预览上限后只计数，不再逐格取值。
            if (rows.size() >= MAX_SHEET_ROWS) {
                sheetTruncated = true;
                continue;
            }
            int lastCell = Math.min(Math.max(0, (int)row.getLastCellNum()), MAX_SHEET_COLS);
            if (row.getLastCellNum() > MAX_SHEET_COLS) {
                sheetTruncated = true;
            }
            List<String> values = new ArrayList<>(lastCell);
            // 按列号取值，跳过空单元格会让后面的数据错列。
            for (int c = 0; c < lastCell; c++) {
                Cell cell = row.getCell(c);
                values.add(cell == null ? "" : OfficeSupport.safeCellText(cell, formatter, evaluator));
            }
            maxCol = Math.max(maxCol, values.size());
            rows.add(values);
        }
        // 等知道最宽的一行有多少列，再给较短的行补齐末尾空格子。
        for (List<String> row : rows) {
            while (row.size() < maxCol) {
                row.add("");
            }
        }
        return new UniversalFilePreviewService.SheetData(sheet.getSheetName(), rows, totalRows, sheetTruncated);
    }

    /** 一页里的标题、正文、表格和演讲者备注分开交给预览页。 */
    private static UniversalFilePreviewService.SlideData readSlide(XSLFSlide slide, int index) {
        String title = slide.getTitle() == null ? "" : slide.getTitle().strip();
        List<String> paragraphs = new ArrayList<>();
        List<List<List<String>>> tables = new ArrayList<>();
        for (XSLFShape shape : slide.getShapes()) {
            if (shape instanceof XSLFTextShape textShape) {
                collectSlideText(textShape, title, paragraphs);
            } else if (shape instanceof XSLFTable table) {
                collectSlideTable(table, tables);
            }
        }
        String notes = readSlideNotes(slide.getNotes());
        return new UniversalFilePreviewService.SlideData(index, title, paragraphs, tables, notes);
    }

    /** 标题已在页面顶部单独显示，同一段文字别再放进正文。 */
    private static void collectSlideText(XSLFTextShape textShape, String title, List<String> paragraphs) {
        for (XSLFTextParagraph p : textShape.getTextParagraphs()) {
            String line = p.getText() == null ? "" : p.getText().strip();
            if (!line.isEmpty() && !line.equals(title)) paragraphs.add(line);
        }
    }

    private static void collectSlideTable(XSLFTable table, List<List<List<String>>> tables) {
        List<List<String>> rows = readSlideTable(table);
        if (!rows.isEmpty()) tables.add(rows);
    }

    /** 空单元格也要保留位置，否则它右边的内容会错列。 */
    private static List<List<String>> readSlideTable(XSLFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XSLFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XSLFTableCell cell : row.getCells()) {
                cells.add(cell.getText() == null ? "" : cell.getText().strip());
            }
            rows.add(cells);
        }
        return rows;
    }

    /** 把演讲者备注里的各段文字分行保留，和幻灯片正文分开展示。 */
    private static String readSlideNotes(XSLFNotes notes) {
        if (notes == null) return "";
        StringBuilder out = new StringBuilder();
        for (XSLFShape shape : notes.getShapes()) {
            if (!(shape instanceof XSLFTextShape textShape)) continue;
            String text = textShape.getText() == null ? "" : textShape.getText().strip();
            if (text.isEmpty() || DIGITS_ONLY.matcher(text).matches()) continue;
            if (!out.isEmpty()) out.append('\n');
            out.append(text);
        }
        return out.toString();
    }

    /** 后缀为 db 的文件不一定是数据库，只取开头几个字节确认格式。 */
    private static boolean hasSqliteMagic(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] header = in.readNBytes(SQLITE_MAGIC.length);
            return Arrays.equals(header, SQLITE_MAGIC);
        }
    }

    /** 先查总行数，给页面的只有表头和受限的几行示例。 */
    private static UniversalFilePreviewService.SheetData readSqliteTable(Connection conn, String tableName)
        throws SQLException {
        // 表名不能用普通查询参数代替，先把名字内部的双引号转义。
        String quoted = "\"" + tableName.replace("\"", "\"\"") + "\"";
        int totalRows = 0;
        try (Statement st = conn.createStatement();
            ResultSet countRs = st.executeQuery("SELECT COUNT(*) FROM " + quoted)) {
            if (countRs.next()) {
                totalRows = Math.max(0, countRs.getInt(1));
            }
        }
        List<List<String>> rows = new ArrayList<>();
        boolean tableTruncated = false;
        // 多取一行用来判断是否有更多数据，不把这一行放进预览。
        try (Statement st = conn.createStatement();
            ResultSet rs = st.executeQuery("SELECT * FROM " + quoted + " LIMIT " + (MAX_SQLITE_ROWS + 1))) {
            ResultSetMetaData meta = rs.getMetaData();
            int totalCols = meta.getColumnCount();
            int colLimit = Math.min(totalCols, MAX_SQLITE_COLS);
            if (totalCols > MAX_SQLITE_COLS) {
                tableTruncated = true;
            }
            // 第一行放列名，即使表里没有数据也能看出有哪些列。
            List<String> headers = new ArrayList<>(colLimit);
            for (int c = 1; c <= colLimit; c++) {
                String label = meta.getColumnLabel(c);
                headers.add(label == null || label.isEmpty() ? ("col_" + c) : label);
            }
            rows.add(headers);
            tableTruncated |= collectSqliteRows(rs, colLimit, rows);
        }
        return new UniversalFilePreviewService.SheetData(tableName, rows, Math.max(totalRows, Math.max(0, rows.size() - 1)),
            tableTruncated);
    }

    /** 表头不算数据行，每条记录只保留允许展示的列数。 */
    private static boolean collectSqliteRows(ResultSet rs, int colLimit, List<List<String>> rows) throws SQLException {
        int fetched = 0;
        while (rs.next()) {
            if (fetched >= MAX_SQLITE_ROWS) return true;
            rows.add(readSqliteRecord(rs, colLimit));
            fetched++;
        }
        return false;
    }

    private static List<String> readSqliteRecord(ResultSet rs, int colLimit) throws SQLException {
        List<String> record = new ArrayList<>(colLimit);
        for (int c = 1; c <= colLimit; c++) {
            record.add(formatSqliteValue(rs.getObject(c)));
        }
        return record;
    }

    /** 二进制字段只显示长度，不尝试把原始内容转成文字。 */
    private static String formatSqliteValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof byte[] bytes) {
            return "<BLOB " + bytes.length + " bytes>";
        }
        return String.valueOf(value);
    }
}
