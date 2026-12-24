package com.pilot.core.tool.file;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.List;

/**
 * 补丁文本逐行语法解析器（Codex V4A 规范）
 */
class PatchParser {

    enum Kind {
        ADD, DELETE, UPDATE
    }

    record Line(char mark, String text) {
    }

    /**
     * ordered 保留 hunk 内原始行序：上下文行落盘时沿用文件原文，不被补丁版本改写
     */
    record Hunk(String header, List<String> oldLines, int newLineCount, List<Line> ordered, boolean endOfFile) {
    }

    record Operation(Kind kind, String path, String moveTo, List<String> addLines, List<Hunk> hunks) {
    }

    private static final int MAX_OPERATIONS = 64; // 单份补丁允许的最大文件操作数
    private static final String ADD_FILE = "*** Add File: ";
    private static final String DELETE_FILE = "*** Delete File: ";
    private static final String UPDATE_FILE = "*** Update File: ";
    private static final String MOVE_TO = "*** Move to: ";

    private final List<String> lines; // 补丁原始文本行
    private final int end; // *** End Patch 行索引（不含）
    private int index; // 当前解析行游标

    /** 校验补丁首尾必须分别由 *** Begin Patch 与 *** End Patch 包裹，并把游标停在正文首行。 */
    PatchParser(String patch) {
        // 跳过首尾纯空行，再验证起止定界头完整存在
        lines = patch.lines().toList();
        int begin = 0;
        while (begin < lines.size() && lines.get(begin).isBlank()) {
            begin++;
        }
        int last = lines.size() - 1;
        while (last >= 0 && lines.get(last).isBlank()) {
            last--;
        }

        // 严格校验头尾标记，避免截断或半成品补丁被静默部分应用
        Checks.isTrue(begin < lines.size() && lines.get(begin).strip().equals("*** Begin Patch"),
                "第一行必须是 *** Begin Patch");
        Checks.isTrue(last > begin && lines.get(last).strip().equals("*** End Patch"),
                "最后一行必须是 *** End Patch");
        index = begin + 1;
        end = last;
    }

    /** 逐段解析补丁里的全部文件操作（新增/删除/修改），并拦截空补丁和超上限批次。 */
    List<Operation> parse() {
        List<Operation> operations = new ArrayList<>();

        // 按操作头关键字分发到对应子解析器，遇到未知行直接报出行号
        while (index < end) {
            String line = lines.get(index++);
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith(ADD_FILE)) {
                operations.add(readAdd(line.substring(ADD_FILE.length()).strip()));
            } else if (line.startsWith(DELETE_FILE)) {
                operations.add(new Operation(
                        Kind.DELETE, line.substring(DELETE_FILE.length()).strip(), null, List.of(), List.of()));
            } else if (line.startsWith(UPDATE_FILE)) {
                operations.add(readUpdate(line.substring(UPDATE_FILE.length()).strip()));
            } else {
                throw new IllegalArgumentException("无法识别的行（第 " + index + " 行）：" + Texts.oneLine(line, 80));
            }
        }

        // 限制单次补丁至少 1 项且不超过 64 个文件操作
        Checks.isTrue(!operations.isEmpty(), "补丁没有任何文件操作");
        Checks.isTrue(operations.size() <= MAX_OPERATIONS, "单个补丁最多 " + MAX_OPERATIONS + " 个文件操作");
        return operations;
    }

    /** 读取 *** Add File 块的正文行，要求所有非空内容行都以 '+' 开头，直到下一个 *** 指令。 */
    private Operation readAdd(String path) {
        List<String> content = new ArrayList<>();

        // 逐行收集新增文件内容，空行直接按空字符串保留，其余行剥掉前导 '+'
        while (index < end && !lines.get(index).startsWith("*** ")) {
            String added = lines.get(index++);
            if (added.isEmpty()) {
                content.add("");
                continue;
            }
            if (!added.startsWith("+")) {
                throw new IllegalArgumentException("新增文件 " + path + " 的内容行必须以 + 开头（第 " + index + " 行）");
            }
            content.add(added.substring(1));
        }
        return new Operation(Kind.ADD, path, null, content, List.of());
    }

    /** 读取 *** Update File 块的可选 *** Move to 目标与全部 hunk；既无重命名也无 hunk 时报错。 */
    private Operation readUpdate(String path) {
        // 如果紧跟 *** Move to: 行，记录重命名目标路径
        String moveTo = null;
        if (index < end && lines.get(index).startsWith(MOVE_TO)) {
            moveTo = lines.get(index++).substring(MOVE_TO.length()).strip();
        }

        // 连续解析该文件下的所有 hunk，直到遇到下一个文件操作指令或补丁结束
        List<Hunk> hunks = new ArrayList<>();
        while (hasUpdateLine()) {
            Hunk hunk = readHunk(path);
            if (hunk != null) {
                hunks.add(hunk);
            }
        }
        Checks.isTrue(!hunks.isEmpty() || moveTo != null, "修改 " + path + " 没有任何 hunk");
        return new Operation(Kind.UPDATE, path, moveTo, List.of(), hunks);
    }

    /** 读取单个 @@ hunk，按行首 ' '/'-'/'+' 区分上下文、删除和新增行并检查非法空 hunk。 */
    private Hunk readHunk(String path) {
        String header = null;
        if (lines.get(index).startsWith("@@")) {
            header = lines.get(index++).substring(2).strip();
        }
        List<String> oldLines = new ArrayList<>();
        int newLineCount = 0;
        List<Line> ordered = new ArrayList<>();
        boolean eof = false;

        while (hasUpdateLine() && !lines.get(index).startsWith("@@")) {
            String hunkLine = lines.get(index++);
            if (hunkLine.equals("*** End of File")) {
                eof = true;
                continue;
            }
            char mark = hunkLine.isEmpty() ? ' ' : hunkLine.charAt(0);
            String text = hunkLine.isEmpty() ? "" : hunkLine.substring(1);
            switch (mark) {
                case ' ' -> {
                    oldLines.add(text);
                    newLineCount++;
                }
                case '-' -> oldLines.add(text);
                case '+' -> newLineCount++;
                default -> throw new IllegalArgumentException("修改 " + path + " 的第 " + index + " 行必须以空格、+、- 或 @@ 开头");
            }
            ordered.add(new Line(mark, text));
        }

        if (!ordered.isEmpty()) return new Hunk(header, oldLines, newLineCount, ordered, eof);
        // 单独出现的文件末尾标记不构成 hunk
        if (header == null) return null;
        // 允许连续符号定位头逐层缩窄作用域；裸 @@ 或悬空 @@ 立即报错
        boolean chainedScopeHeader = !header.isBlank() && hasUpdateLine() && lines.get(index).startsWith("@@");
        Checks.isTrue(chainedScopeHeader, "修改 " + path + " 存在空 hunk（缺少上下文或 +/- 变更行）");
        return new Hunk(header, oldLines, newLineCount, ordered, eof);
    }

    private boolean hasUpdateLine() {
        if (index >= end) {
            return false;
        }
        String line = lines.get(index);
        return !line.startsWith(ADD_FILE) && !line.startsWith(DELETE_FILE) && !line.startsWith(UPDATE_FILE);
    }
}
