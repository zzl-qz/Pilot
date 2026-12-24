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

    static UniversalFilePreviewService.StructuredPreview parseDocx(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_OFFICE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("docx", "Word 文档超过 30 MB，请使用「系统打开」或「下载」查看。");
        }
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); XWPFDocument doc = new XWPFDocument(in)) {
            return readDocxBlocks(doc);
        }
    }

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

    static UniversalFilePreviewService.StructuredPreview parseXlsx(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_OFFICE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("xlsx", "Excel 表格超过 30 MB，请使用「系统打开」或「下载」查看。");
        }
        List<UniversalFilePreviewService.SheetData> sheets = new ArrayList<>();
        boolean truncated = false;
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); Workbook workbook = WorkbookFactory.create(in)) {
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            int count = workbook.getNumberOfSheets();
            if (count > MAX_SHEETS) {
                truncated = true;
            }
            for (int s = 0; s < Math.min(count, MAX_SHEETS); s++) {
                UniversalFilePreviewService.SheetData parsed = readSheet(workbook.getSheetAt(s), formatter, evaluator);
                truncated |= parsed.truncated();
                sheets.add(parsed);
            }
        }
        return new UniversalFilePreviewService.StructuredPreview("xlsx", truncated, null, null, sheets, null, null);
    }

    static UniversalFilePreviewService.StructuredPreview parsePptx(Path file, long size) throws IOException {
        if (size > UniversalFilePreviewService.MAX_OFFICE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("pptx", "PPT 演示文稿超过 30 MB，请使用「系统打开」或「下载」查看。");
        }
        List<UniversalFilePreviewService.SlideData> slides = new ArrayList<>();
        boolean truncated;
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(file); XMLSlideShow ppt = new XMLSlideShow(in)) {
            List<XSLFSlide> allSlides = ppt.getSlides();
            truncated = allSlides.size() > MAX_SLIDES;
            int limit = Math.min(allSlides.size(), MAX_SLIDES);
            for (int i = 0; i < limit; i++) {
                slides.add(readSlide(allSlides.get(i), i + 1));
            }
        }
        return new UniversalFilePreviewService.StructuredPreview("pptx", truncated, null, null, null, slides, null);
    }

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
            truncated = entries.hasMoreElements();
        }
        return new UniversalFilePreviewService.StructuredPreview("archive", truncated, null, null, null, null, items);
    }

    static UniversalFilePreviewService.StructuredPreview parseSqlite(Path file, long size)
        throws IOException, SQLException {
        if (!hasSqliteMagic(file)) return null;
        if (size > UniversalFilePreviewService.MAX_SQLITE_BYTES) {
            return UniversalFilePreviewService.StructuredPreview.error("sqlite",
                "SQLite 数据库超过 100 MB，请使用「系统打开」或下载后用专业工具查看。");
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(2000);
        String url = "jdbc:sqlite:" + file.toAbsolutePath().normalize();
        List<UniversalFilePreviewService.SheetData> tables = new ArrayList<>();
        boolean truncated;
        try (Connection conn = DriverManager.getConnection(url, config.toProperties())) {
            List<String> tableNames = new ArrayList<>();
            truncated = readSqliteTableNames(conn, tableNames);
            for (String tableName : tableNames) {
                UniversalFilePreviewService.SheetData sheet = readSqliteTable(conn, tableName);
                truncated |= sheet.truncated();
                tables.add(sheet);
            }
        }
        return new UniversalFilePreviewService.StructuredPreview("sqlite", truncated, null, null, tables, null, null);
    }

    private static boolean readSqliteTableNames(Connection conn, List<String> tableNames) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' ORDER BY type, name");
            ResultSet rs = ps.executeQuery()) {
            return collectTableNames(rs, tableNames);
        }
    }

    private static boolean collectTableNames(ResultSet rs, List<String> tableNames) throws SQLException {
        while (rs.next()) {
            if (tableNames.size() >= MAX_SQLITE_TABLES) return true;
            String name = rs.getString(1);
            if (name != null && !name.isBlank()) tableNames.add(name);
        }
        return false;
    }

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

    private static UniversalFilePreviewService.SheetData readSheet(Sheet sheet, DataFormatter formatter,
        FormulaEvaluator evaluator) {
        List<List<String>> rows = new ArrayList<>();
        int maxCol = 0;
        boolean sheetTruncated = false;
        int totalRows = 0;
        for (Row row : sheet) {
            totalRows++;
            if (rows.size() >= MAX_SHEET_ROWS) {
                sheetTruncated = true;
                continue;
            }
            int lastCell = Math.min(Math.max(0, (int)row.getLastCellNum()), MAX_SHEET_COLS);
            if (row.getLastCellNum() > MAX_SHEET_COLS) {
                sheetTruncated = true;
            }
            List<String> values = new ArrayList<>(lastCell);
            for (int c = 0; c < lastCell; c++) {
                Cell cell = row.getCell(c);
                values.add(cell == null ? "" : OfficeSupport.safeCellText(cell, formatter, evaluator));
            }
            maxCol = Math.max(maxCol, values.size());
            rows.add(values);
        }
        for (List<String> row : rows) {
            while (row.size() < maxCol) {
                row.add("");
            }
        }
        return new UniversalFilePreviewService.SheetData(sheet.getSheetName(), rows, totalRows, sheetTruncated);
    }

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

    private static boolean hasSqliteMagic(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] header = in.readNBytes(SQLITE_MAGIC.length);
            return Arrays.equals(header, SQLITE_MAGIC);
        }
    }

    private static UniversalFilePreviewService.SheetData readSqliteTable(Connection conn, String tableName)
        throws SQLException {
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
        try (Statement st = conn.createStatement();
            ResultSet rs = st.executeQuery("SELECT * FROM " + quoted + " LIMIT " + (MAX_SQLITE_ROWS + 1))) {
            ResultSetMetaData meta = rs.getMetaData();
            int totalCols = meta.getColumnCount();
            int colLimit = Math.min(totalCols, MAX_SQLITE_COLS);
            if (totalCols > MAX_SQLITE_COLS) {
                tableTruncated = true;
            }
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
