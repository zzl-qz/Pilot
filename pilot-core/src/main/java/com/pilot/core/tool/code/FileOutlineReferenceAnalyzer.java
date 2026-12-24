package com.pilot.core.tool.code;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.code.FileOutline.GlobFilter;
import com.pilot.core.tool.code.FileOutline.Symbol;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 跨文件符号引用与影响面分析器：过滤注释与字符串后提取词边界引用，并支持光标处标识符解析
 */
final class FileOutlineReferenceAnalyzer {

    private static final int MAX_REF_DEFINITIONS = 30; // 最多展示的定义条数
    private static final int MAX_REF_TOTAL_LINES = 80; // 全部文件合计最多展示的引用行数
    private static final int MAX_REF_LINES_PER_FILE = 6; // 单文件最多展示的引用行数
    private static final int MAX_REF_LINE_CHARS = 140; // 单条引用代码行截断长度
    private static final Pattern VALID_SYMBOL_NAME = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]{1,127}$");

    /**
     * 精确命中的符号定义位置
     */
    @Getter
    private static class DefinitionHit {

        private final String path; // 相对路径
        private final int line; // 1-based 行号
        private final String kind; // 符号类型
        private final String label; // 紧凑签名

        private DefinitionHit(String path, int line, String kind, String label) {
            this.path = path;
            this.line = line;
            this.kind = kind;
            this.label = label;
        }
    }

    /**
     * 单行引用位置及源码摘要
     */
    @Getter
    private static class ReferenceLine {

        private final int line; // 1-based 行号
        private final String text; // 截断后的源码行内容

        private ReferenceLine(int line, String text) {
            this.line = line;
            this.text = text;
        }
    }

    /**
     * 单文件维度的引用聚合条目
     */
    @Getter
    private static class FileReferences {

        private final String path; // 相对路径
        private final List<ReferenceLine> lines; // 引用行列表

        private FileReferences(String path, List<ReferenceLine> lines) {
            this.path = path;
            this.lines = lines;
        }
    }

    private FileOutlineReferenceAnalyzer() {
    }

    /** 分析指定符号在工作区内的定义和引用分布，支持复用 CodeIndex 候选集跳过全盘扫描 */
    static String references(PathValidator paths, RepoMapCache cache, String symbolName, String scopePath, String glob,
                             Collection<String> indexedCandidates) {
        // 先校验符号名合法性，拦住单字符或带标点的输入防止全仓误匹配爆炸
        if (symbolName == null || symbolName.isBlank()) {
            return "ERROR: 缺少参数 query（请提供要分析引用影响面的符号名）";
        }
        String symbol = symbolName.strip();
        if (symbol.length() < 2) {
            return "ERROR: 符号名至少需要 2 个字符，避免单字符噪声匹配: " + symbol;
        }
        if (!VALID_SYMBOL_NAME.matcher(symbol).matches()) {
            return "ERROR: 非法符号名「" + symbol + "」：请传入不含空格或标点的合法标识符（如 OrderService、createOrder）";
        }

        List<Path> rootsToScan = new ArrayList<>();
        String rootError = FileOutlineSearchEngine.resolveScanRoots(paths, scopePath, rootsToScan);
        if (rootError != null) {
            return rootError;
        }
        GlobFilter globFilter;
        try {
            globFilter = GlobFilter.compile(glob);
        } catch (IllegalArgumentException e) {
            return "ERROR: 无效的 glob 表达式: " + glob;
        }

        Pattern wordPattern = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
        List<DefinitionHit> definitions = new ArrayList<>();
        List<FileReferences> refFiles = new ArrayList<>();
        AtomicInteger scannedFiles = new AtomicInteger();
        AtomicBoolean capped = new AtomicBoolean();

        // 有 CodeIndex 倒排候选集且无 glob 过滤时仅扫描候选文件，否则回退有界目录遍历
        if (indexedCandidates != null && !indexedCandidates.isEmpty() && globFilter == null
                && paths.roots().size() == 1) {
            scanIndexedCandidates(paths, cache, indexedCandidates, rootsToScan, symbol, wordPattern,
                    definitions, refFiles, scannedFiles);
        } else {
            long deadline = System.nanoTime() + FileOutlineSearchEngine.SEARCH_TIME_BUDGET_NANOS;
            FileOutlineSearchEngine.walkFiles(paths, rootsToScan, scannedFiles, capped, deadline,
                    file -> scanReferencesInFile(paths, cache, file, symbol, wordPattern, globFilter,
                            definitions, refFiles, scannedFiles));
        }
        return formatReferences(symbol, definitions, refFiles, scannedFiles.get(), capped.get());
    }

    /**
     * 读取文件指定 (1-based line, 1-based char) 处光标所在的标识符，用于 LSP 预热期即时降级定位
     */
    static String identifierAt(Path file, int oneBasedLine, int oneBasedChar) {
        // 读取目标行并把 1-based 列号转成 0-based，越界时直接返回空串
        String content = readUtf8TextFile(file);
        if (content == null || oneBasedLine < 1 || oneBasedChar < 1) {
            return "";
        }
        String[] lines = content.split("\\R", -1);
        if (oneBasedLine > lines.length) {
            return "";
        }
        String line = lines[oneBasedLine - 1];
        if (line.isEmpty()) {
            return "";
        }

        // 光标刚好停在标识符末尾后一格时（例如紧挨 '('），向左退一格兜底拾取
        int col = Math.min(oneBasedChar - 1, line.length() - 1);
        if (!isSymbolIdentChar(line.charAt(col)) && col > 0 && isSymbolIdentChar(line.charAt(col - 1))) {
            col--;
        }
        if (!isSymbolIdentChar(line.charAt(col))) {
            return "";
        }

        // 从光标位置向左右两侧扩展出完整标识符，并确认符合合法符号名格式
        int start = col;
        while (start > 0 && isSymbolIdentChar(line.charAt(start - 1))) {
            start--;
        }
        int end = col + 1;
        while (end < line.length() && isSymbolIdentChar(line.charAt(end))) {
            end++;
        }
        String token = line.substring(start, end);
        return VALID_SYMBOL_NAME.matcher(token).matches() ? token : "";
    }

    /** 只扫倒排索引命中的候选文件，仍严格复核路径边界、敏感文件保护和文件体积上限 */
    private static void scanIndexedCandidates(PathValidator paths, RepoMapCache cache,
                                              Collection<String> indexedCandidates, List<Path> rootsToScan,
                                              String symbol, Pattern wordPattern, List<DefinitionHit> definitions,
                                              List<FileReferences> refFiles, AtomicInteger scannedFiles) {
        // 先排序去重保证输出顺序稳定，再逐个校验是否在本次目录范围和允许读取的普通文件内
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        List<String> sorted = indexedCandidates.stream().filter(Objects::nonNull).distinct().sorted().toList();
        for (String rel : sorted) {
            Path file;
            try {
                file = paths.resolve(rel);
            } catch (RuntimeException e) {
                continue;
            }
            if (!isUnderAnyRoot(file, rootsToScan) || !paths.allows(file) || sensitiveGuard.isFileBlocked(file)
                    || !isScannableRegularFile(file)) {
                continue;
            }
            scanReferencesInFile(paths, cache, file, symbol, wordPattern, null, definitions, refFiles, scannedFiles);
        }
    }

    /** 不跟随软链检查是否为普通文件且未超体积上限 */
    private static boolean isScannableRegularFile(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && attrs.size() <= FileOutline.MAX_SCAN_FILE_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    /** 扫描单个文件里的定义与引用：先用缓存符号表和标识符集合快速跳过，命中的才读全文做词边界匹配 */
    private static void scanReferencesInFile(PathValidator paths, RepoMapCache cache, Path file, String symbol,
                                             Pattern wordPattern, GlobFilter globFilter,
                                             List<DefinitionHit> definitions, List<FileReferences> refFiles,
                                             AtomicInteger scannedFiles) {
        String fileName = file.getFileName().toString();

        // 只有没指定文件范围时才按默认规则过滤。用户点名要找的文件也可能是隐藏文件。
        if (globFilter == null
                && (fileName.startsWith(".") || fileName.endsWith(".min.js") || fileName.endsWith(".min.css"))) {
            return;
        }
        String display = paths.display(file).replace('\\', '/');
        String ext = FileNames.extension(display);
        if (globFilter != null) {
            if (!globFilter.matches(display, fileName)) {
                return;
            }
        } else if (!FileOutline.CODE_EXTENSIONS.contains(ext) || "md".equals(ext) || "markdown".equals(ext)) {
            return;
        }
        scannedFiles.incrementAndGet();
        RepoMapCache.ParsedFile parsed = FileOutlineSearchEngine.loadCachedParsed(cache, file, ext);
        if (parsed == null) {
            return;
        }

        // 把定义所在的行记下来，后面逐行找引用时跳过，避免把声明算成一次使用。
        boolean hasExactDef = false;
        Set<Integer> defLines = new HashSet<>();
        for (Symbol extracted : parsed.getSymbols()) {
            if (!matchesExactSymbolName(extracted.getName(), symbol)) continue;
            definitions.add(new DefinitionHit(display, extracted.getLine(), extracted.getKind(),
                    extracted.getLabel()));
            defLines.add(extracted.getLine());
            hasExactDef = true;
        }

        // 没有同名定义，缓存也能排除这个名字，就不用再读一遍正文。
        if (!hasExactDef && RepoMapBuilder.canSkipReferenceScan(parsed, symbol)) {
            return;
        }

        String content = readUtf8TextFile(file);
        if (content == null || !content.contains(symbol)) {
            return;
        }
        String[] lines = content.split("\\R", -1);
        List<ReferenceLine> refs = collectReferenceLines(ext, lines, wordPattern, defLines);
        if (!refs.isEmpty()) {
            refFiles.add(new FileReferences(display, refs));
        }
    }

    /** 剥掉注释和字符串字面量后逐行做整词匹配，并跳过已经记成定义的那几行 */
    private static List<ReferenceLine> collectReferenceLines(String ext, String[] lines, Pattern wordPattern,
                                                             Set<Integer> defLines) {
        // 先用词法掩码把注释和字符串抹空，避免把注释里的提及当成代码引用
        List<ReferenceLine> hits = new ArrayList<>();
        String lang = "pyi".equals(ext) ? "py" : ext;
        List<String> masked = CodeIndex.stripCommentsAndStrings(Arrays.asList(lines), lang);

        // 逐行按词边界匹配，排除定义行本身，命中时保留原行截断文本方便展示
        for (int i = 0; i < lines.length; i++) {
            int lineNumber = i + 1;
            if (defLines.contains(lineNumber)) {
                continue;
            }
            String candidate = i < masked.size() ? masked.get(i) : "";
            if (!candidate.isBlank() && wordPattern.matcher(candidate).find()) {
                hits.add(new ReferenceLine(lineNumber, Texts.oneLine(lines[i].strip(), MAX_REF_LINE_CHARS)));
            }
        }
        return hits;
    }

    /** 汇总定义数、引用数和受影响文件数，按引用热度排序后拼出影响面报告 */
    private static String formatReferences(String symbol, List<DefinitionHit> definitions,
                                           List<FileReferences> refFiles, int scannedFiles, boolean capped) {
        // 定义按路径+行号排，引用文件按命中次数倒序排，高频受影响文件排在最前
        definitions.sort(Comparator.comparing(DefinitionHit::getPath).thenComparingInt(DefinitionHit::getLine));
        refFiles.sort(Comparator.comparingInt((FileReferences f) -> f.getLines().size()).reversed()
                .thenComparing(FileReferences::getPath));
        int totalDefs = definitions.size();
        int totalRefs = 0;
        for (FileReferences fileRef : refFiles) {
            totalRefs += fileRef.getLines().size();
        }
        int refFileCount = refFiles.size();

        // 先写总览头；一条定义和引用都没有时直接收尾，省去空分段
        StringBuilder out = new StringBuilder();
        out.append("符号 ").append(symbol).append(" 影响面：发现 ").append(totalDefs).append(" 处定义，").append(totalRefs)
                .append(" 处引用（跨 ").append(refFileCount).append(" 个文件），已扫描 ").append(scannedFiles).append(" 个文件");
        if (capped) {
            out.append("，已达扫描上限");
        }
        if (totalDefs == 0 && totalRefs == 0) {
            out.append(capped ? "，建议指定 path 或 glob 缩小范围。" : "。");
            return out.toString();
        }

        appendDefinitionsSection(out, definitions, totalDefs);
        appendReferencesSection(out, refFiles, totalRefs, refFileCount);
        return out.toString();
    }

    /** 拼接“定义”分段，超过 MAX_REF_DEFINITIONS 时截断并说明省略条数 */
    private static void appendDefinitionsSection(StringBuilder out, List<DefinitionHit> definitions, int totalDefs) {
        out.append("\n\n定义（").append(totalDefs).append(" 处）：");
        if (definitions.isEmpty()) {
            out.append("\n（未在扫描范围内提取到同名类型或函数定义）");
            return;
        }

        // 逐条输出相对路径、行号、符号类型与签名
        int defLimit = Math.min(totalDefs, MAX_REF_DEFINITIONS);
        for (int i = 0; i < defLimit; i++) {
            DefinitionHit def = definitions.get(i);
            out.append('\n').append(def.getPath()).append(':').append(def.getLine()).append(" [")
                    .append(def.getKind()).append("] ").append(def.getLabel());
        }
        if (totalDefs > defLimit) {
            out.append("\n… 仅显示前 ").append(defLimit).append(" 处定义（其余 ").append(totalDefs - defLimit)
                    .append(" 处已省略）");
        }
    }

    /** 拼接“引用分布”分段，同时受单文件行数上限和全局总行数上限约束 */
    private static void appendReferencesSection(StringBuilder out, List<FileReferences> refFiles, int totalRefs,
                                                int refFileCount) {
        out.append("\n\n引用分布（").append(totalRefs).append(" 处，跨 ").append(refFileCount).append(" 个文件）：");
        if (refFiles.isEmpty()) {
            out.append("\n（未在扫描范围内发现其他引用）");
            return;
        }

        // 按文件逐个展开引用行，全局配额耗尽后只统计被跳过的文件数和总引用数
        int shownLines = 0;
        int omittedFiles = 0;
        int omittedLinesFromSkippedFiles = 0;
        for (FileReferences fileRef : refFiles) {
            int remaining = MAX_REF_TOTAL_LINES - shownLines;
            if (remaining <= 0) {
                omittedFiles++;
                omittedLinesFromSkippedFiles += fileRef.getLines().size();
                continue;
            }
            List<ReferenceLine> lines = fileRef.getLines();
            int showCount = Math.min(lines.size(), Math.min(MAX_REF_LINES_PER_FILE, remaining));
            out.append('\n').append(fileRef.getPath()).append("（").append(lines.size()).append(" 处）：");
            for (int i = 0; i < showCount; i++) {
                ReferenceLine ref = lines.get(i);
                out.append("\n  L").append(ref.getLine()).append(": ").append(ref.getText());
            }
            shownLines += showCount;
            if (lines.size() > showCount) {
                out.append("\n  … 本文件其余 ").append(lines.size() - showCount).append(" 处引用已省略");
            }
        }
        if (omittedFiles > 0) {
            out.append("\n… 已达展示上限（").append(MAX_REF_TOTAL_LINES).append(" 条），其余 ").append(omittedFiles)
                    .append(" 个文件共 ").append(omittedLinesFromSkippedFiles).append(" 处引用已省略（可传 path 或 glob 缩小范围）");
        }
    }

    /** 判断候选文件是否落在允许扫描的任意根目录之下 */
    private static boolean isUnderAnyRoot(Path file, List<Path> roots) {
        Path normalized = file.toAbsolutePath().normalize();
        for (Path root : roots) {
            if (normalized.startsWith(root.toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSymbolIdentChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '$';
    }

    /** 按体积上限读取 UTF-8 文本文件，超限、IO 失败或二进制文件返回 null 跳过 */
    private static String readUtf8TextFile(Path file) {
        // 先检查体积再读盘，防止把超大文件拉进内存
        byte[] bytes;
        try {
            if (Files.size(file) > FileOutline.MAX_SCAN_FILE_BYTES) {
                return null;
            }
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            return null;
        }

        // 二进制文件直接跳过，不按 UTF-8 硬解
        if (Texts.isBinary(bytes)) {
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 精确比对声明名与目标符号：剥掉泛型参数，并兼容 C++/Rust（::）和嵌套类（.）后缀 */
    private static boolean matchesExactSymbolName(String declName, String target) {
        if (declName == null || declName.isEmpty()) {
            return false;
        }
        if (declName.equals(target)) {
            return true;
        }
        int generic = declName.indexOf('<');
        String bare = generic >= 0 ? declName.substring(0, generic) : declName;
        return bare.equals(target) || bare.endsWith("::" + target) || bare.endsWith("." + target);
    }
}
