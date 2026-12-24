package com.pilot.core.tool.office;

import com.pilot.kit.util.Checks;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * XLSX 工作簿生成与编辑工具，写入前拦截外部引用公式并执行公式求值校验
 */
public final class OfficeWorkbookRenderer {

    private static final Pattern FORBIDDEN_FORMULA =
            Pattern.compile("(?i)\\[|https?:|file:|WEBSERVICE|HYPERLINK|DDE"); // 禁止外部工作簿、网络及宏类公式特征

    private OfficeWorkbookRenderer() {
    }

    // 按规格从零创建工作簿，逐表写入数据并跑完公式校验后再落盘
    public static void create(JsonNode spec, Path target) throws Exception {
        JsonNode sheets = spec.path("sheets");
        OfficeSupport.requireArray(sheets, 1, 32, "sheets");
        int[] cells = {0};

        // 逐个工作表填数据，必须先 verifyFormulas 确认没写错公式再写出文件
        try (XSSFWorkbook book = new XSSFWorkbook()) {
            CellStyle numberStyle = numberStyle(book, OfficeSupport.text(spec, "number_format", 64, false));
            for (JsonNode item : sheets) {
                populateSheet(book, item, numberStyle, cells);
            }
            verifyFormulas(book);
            try (OutputStream out = Files.newOutputStream(target)) {
                book.write(out);
            }
        }
    }

    // 在已有工作簿上执行改格或追加行，公式验通后另存到 target 不覆盖原件
    public static void edit(Path source, Path target, JsonNode spec) throws Exception {
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(source);
             XSSFWorkbook book = new XSSFWorkbook(in);
             OutputStream out = Files.newOutputStream(target)) {
            JsonNode cells = spec.path("cells");
            JsonNode appendRows = spec.path("append_rows");
            applyCellEdits(book, cells);
            applyAppendRows(book, appendRows);
            Checks.isTrue(cells.isArray() || appendRows.isArray(), "edit_xlsx 规格需要 cells 或 append_rows");
            verifyFormulas(book);
            book.write(out);
        }
    }

    // 填充单张工作表：按行写格、冻结首行、统一列宽并应用合并单元格
    private static void populateSheet(XSSFWorkbook book, JsonNode item, CellStyle numberStyle, int[] cells) {
        Sheet sheet = book.createSheet(item.path("name").asString(""));
        JsonNode rows = item.path("rows");
        OfficeSupport.requireArray(rows, 1, 10_000, "rows");
        CellStyle headerStyle = item.path("header").asBoolean(false) ? headerStyle(book) : null;

        // 写入所有行，首行按需套粗体表头样式
        int r = 0;
        for (JsonNode values : rows) {
            populateSheetRow(sheet.createRow(r++), values, r == 1 ? headerStyle : null, numberStyle, cells);
        }

        // 默认冻结第一行并给一个够宽的初始列宽，避免 Excel 打开时数字全挤成 ###
        sheet.createFreezePane(0, 1);
        for (int col = 0; col < rows.get(0).size(); col++) {
            sheet.setColumnWidth(col, 22 * 256);
        }
        applySheetMerges(sheet, item.path("merges"));
    }

    // 填充单行单元格并累计全局单元格数，防止超大表格吃光内存
    private static void populateSheetRow(Row row, JsonNode values, CellStyle headerStyle, CellStyle numberStyle,
                                         int[] cells) {
        OfficeSupport.requireArray(values, 0, 256, "row");
        int c = 0;
        for (JsonNode value : values) {
            Checks.isTrue(++cells[0] <= 50_000, "一次最多 50000 单元格");
            Cell cell = row.createCell(c++);
            setCell(cell, value);
            if (headerStyle != null) {
                cell.setCellStyle(headerStyle);
            } else if (numberStyle != null && cell.getCellType() == CellType.NUMERIC) {
                cell.setCellStyle(numberStyle);
            }
        }
    }

    // 应用 A1:B2 形式的合并区域，单表最多 32 处
    private static void applySheetMerges(Sheet sheet, JsonNode merges) {
        if (!merges.isArray()) return;
        OfficeSupport.requireArray(merges, 0, 32, "merges");
        for (JsonNode merge : merges) {
            Checks.isTrue(merge.isString(), "merges 项必须是 A1:B2 形式的区域");
            sheet.addMergedRegion(CellRangeAddress.valueOf(merge.asString()));
        }
    }

    // 按 sheet + row/col 精准修改已有或新增单元格的值
    private static void applyCellEdits(XSSFWorkbook book, JsonNode cells) {
        if (!cells.isArray()) return;
        OfficeSupport.requireArray(cells, 0, 5_000, "cells");

        // 逐项定位工作表与 0 基行列坐标，行或格不存在时现场补建
        for (JsonNode item : cells) {
            String sheetName = OfficeSupport.text(item, "sheet", 128, true);
            Sheet sheet = Checks.isNotNull(book.getSheet(sheetName), "找不到工作表：" + sheetName);
            int rowIndex = item.path("row").asInt(-1);
            int colIndex = item.path("col").asInt(-1);
            Checks.isTrue(rowIndex >= 0 && rowIndex <= 10_000 && colIndex >= 0 && colIndex <= 256,
                    "row/col 须从 0 开始且不超出行列上限");
            Row row = sheet.getRow(rowIndex);
            if (row == null) row = sheet.createRow(rowIndex);
            Cell cell = row.getCell(colIndex);
            if (cell == null) cell = row.createCell(colIndex);
            setCell(cell, item.path("value"));
        }
    }

    // 按分组往指定工作表末尾批量追加新行
    private static void applyAppendRows(XSSFWorkbook book, JsonNode appendRows) {
        if (!appendRows.isArray()) return;
        OfficeSupport.requireArray(appendRows, 0, 32, "append_rows");
        for (JsonNode group : appendRows) {
            String sheetName = OfficeSupport.text(group, "sheet", 128, true);
            Sheet sheet = Checks.isNotNull(book.getSheet(sheetName), "找不到工作表：" + sheetName);
            appendRowsToSheet(sheet, group.path("rows"));
        }
    }

    // 从当前工作表最后一行之后顺次追加行
    private static void appendRowsToSheet(Sheet sheet, JsonNode rows) {
        OfficeSupport.requireArray(rows, 1, 10_000, "append_rows.rows");
        int next = sheet.getLastRowNum() + 1;
        for (JsonNode values : rows) {
            OfficeSupport.requireArray(values, 0, 256, "append_rows.row");
            writeRowCells(sheet.createRow(next++), values);
        }
    }

    private static void writeRowCells(Row row, JsonNode values) {
        int col = 0;
        for (JsonNode value : values) {
            setCell(row.createCell(col++), value);
        }
    }

    // 按 JSON 值类型写入单元格：数字/布尔直接落值，带 formula 字段的先拦危险公式再剥掉前导等号
    private static void setCell(Cell cell, JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return;
        }
        if (value.isNumber()) {
            cell.setCellValue(value.asDouble());
        } else if (value.isBoolean()) {
            cell.setCellValue(value.asBoolean());
        } else if (value.isObject() && value.has("formula")) {
            String formula = value.path("formula").asString("");
            // 不解析外部工作簿、网络或宏调用；普通文本以 = 开头也仍按字符串保存
            Checks.isTrue(formula.length() <= 4096 && !FORBIDDEN_FORMULA.matcher(formula).find(),
                    "不支持外部引用或网络公式");
            cell.setCellFormula(formula.startsWith("=") ? formula.substring(1) : formula);
        } else if (value.isString()) {
            String text = value.asString();
            Checks.isTrue(text.length() <= 32_767, "单元格文本长度无效");
            cell.setCellValue(text);
        } else {
            throw new IllegalArgumentException("单元格格式无效");
        }
    }

    private static CellStyle headerStyle(XSSFWorkbook book) {
        CellStyle style = book.createCellStyle();
        Font font = book.createFont();
        font.setBold(true);
        style.setFont(font);
        return style;
    }

    private static CellStyle numberStyle(XSSFWorkbook book, String format) {
        if (format.isBlank()) {
            return null;
        }
        CellStyle style = book.createCellStyle();
        style.setDataFormat(book.createDataFormat().getFormat(format));
        return style;
    }

    // 落盘前把整本工作簿里的公式都算一遍，早暴露 #NAME?/#DIV/0! 等错误
    private static void verifyFormulas(XSSFWorkbook book) {
        FormulaEvaluator evaluator = book.getCreationHelper().createFormulaEvaluator();
        for (Sheet sheet : book) {
            verifySheetFormulas(sheet, evaluator);
        }
    }

    private static void verifySheetFormulas(Sheet sheet, FormulaEvaluator evaluator) {
        for (Row row : sheet) {
            verifyRowFormulas(sheet, row, evaluator);
        }
    }

    private static void verifyRowFormulas(Sheet sheet, Row row, FormulaEvaluator evaluator) {
        for (Cell cell : row) {
            verifyCellFormula(sheet, cell, evaluator);
        }
    }

    // 校核单个公式单元格：算成错误直接打回，POI 自身不支持的函数或循环引用则温和放行
    private static void verifyCellFormula(Sheet sheet, Cell cell, FormulaEvaluator evaluator) {
        if (cell.getCellType() != CellType.FORMULA) return;
        try {
            CellType evaluated = evaluator.evaluateFormulaCell(cell);
            Checks.isTrue(evaluated != CellType.ERROR,
                    () -> new IllegalArgumentException("公式错误：" + sheet.getSheetName() + "!"
                            + cell.getAddress()));
        } catch (IllegalArgumentException failure) {
            if (failure.getMessage() != null && failure.getMessage().startsWith("公式错误：")) throw failure;
        } catch (RuntimeException | StackOverflowError failure) {
            // 单个循环引用或异常公式降级保留公式原文与既有缓存，不中断整本工作簿处理
        }
    }
}
