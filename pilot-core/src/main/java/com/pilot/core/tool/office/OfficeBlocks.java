package com.pilot.core.tool.office;

import com.pilot.kit.util.Checks;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * docx 与 pdf 共用的内容块模型与解析器；同一份 spec 可产出两种格式文档
 */
final class OfficeBlocks {

    /**
     * 单个文档内容块（标题、段落、列表项、表格或分页符）
     */
    @Getter
    static class Block {

        private final String type; // 内容块类型（heading/paragraph/bullet/table/page_break）
        private final String text; // 块文本内容
        private final int level; // 标题级别（1..3）
        private final List<List<String>> rows; // 表格二维行数据

        Block(String type, String text, int level, List<List<String>> rows) {
            this.type = type;
            this.text = text;
            this.level = level;
            this.rows = rows;
        }
    }

    private OfficeBlocks() {
    }

    // 把规格 JSON 里的 blocks/append 数组解析成强类型内容块，顺手卡住块数、字数和总单元格数上限
    static List<Block> parse(JsonNode spec, String field) {
        JsonNode items = spec.path(field);
        OfficeSupport.requireArray(items, 1, OfficeSupport.MAX_BLOCKS, field);

        List<Block> blocks = new ArrayList<>();
        int cells = 0;

        // 逐块校验类型与字段，累计全文档表格单元格数防止超大图谱打爆排版
        for (JsonNode item : items) {
            String type = OfficeSupport.text(item, "type", 32, true);
            switch (type) {
                case "heading" -> {
                    int level = item.path("level").isNumber() ? item.path("level").asInt() : 1;
                    Checks.isTrue(level >= 1 && level <= 3, "heading level 须为 1–3");
                    String text = OfficeSupport.text(item, "text", OfficeSupport.MAX_TEXT_LENGTH, true);
                    blocks.add(new Block(type, text, level, List.of()));
                }
                case "paragraph", "bullet" -> {
                    String text = OfficeSupport.text(item, "text", OfficeSupport.MAX_TEXT_LENGTH, true);
                    blocks.add(new Block(type, text, 1, List.of()));
                }
                case "table" -> {
                    List<List<String>> values = parseTableRows(item.path("rows"));
                    cells += values.stream().mapToInt(List::size).sum();
                    Checks.isTrue(cells <= OfficeSupport.MAX_TABLE_CELLS,
                            "表格单元格总数超过 " + OfficeSupport.MAX_TABLE_CELLS);
                    blocks.add(new Block(type, "", 1, values));
                }
                case "page_break" -> blocks.add(new Block(type, "", 1, List.of()));
                default -> throw new IllegalArgumentException("不支持的块类型：" + type);
            }
        }
        return blocks;
    }

    // 解析二维表格的所有行，单表限制最多 500 行
    private static List<List<String>> parseTableRows(JsonNode rows) {
        OfficeSupport.requireArray(rows, 1, 500, "table.rows");
        List<List<String>> values = new ArrayList<>();
        for (JsonNode row : rows) {
            values.add(parseTableRow(row));
        }
        return values;
    }

    // 解析单行表格单元格，限制列数和单个单元格字数
    private static List<String> parseTableRow(JsonNode row) {
        OfficeSupport.requireArray(row, 1, 32, "table.row");
        List<String> cellsInRow = new ArrayList<>();
        for (JsonNode cell : row) {
            Checks.isTrue(cell.isString() && cell.asString().length() <= 2_000,
                    "表格单元格必须是字符串且不超过 2000 字符");
            cellsInRow.add(cell.asString());
        }
        return cellsInRow;
    }

    // 把标题、正文块和表格文本拼成一串，专供 PDF 字体探测判断是否含非 ASCII 字符
    static String allText(String title, List<Block> blocks) {
        StringBuilder out = new StringBuilder(title == null ? "" : title);
        for (Block block : blocks) {
            out.append(block.getText());
            for (List<String> row : block.getRows()) {
                out.append(String.join(" ", row));
            }
        }
        return out.toString();
    }
}
