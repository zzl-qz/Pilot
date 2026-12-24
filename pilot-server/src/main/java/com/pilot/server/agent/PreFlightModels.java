package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.workspace.PathValidator;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * Pre-flight 预定位内部数据模型、路径分类与共享行级内容扫描辅助。
 */
final class PreFlightModels {

    static final int MAX_PROCESS_OUTPUT_BYTES = 2 * 1024 * 1024; // 子进程标准输出最大读取字节数
    static final long MAX_SCAN_FILE_BYTES = 512 * 1024L; // 单文件扫描体积上限
    static final int TIER_PATH = 100; // 路径/文件名锚点权重
    static final int TIER_IDENTIFIER = 70; // 类型/符号/路由标识符锚点权重
    static final int TIER_LITERAL = 50; // 引号字面量/界面文案锚点权重
    static final int TIER_DOMAIN_TERM = 35; // 中文领域词锚点权重

    private static final Pattern TRANSLATION_ENTRY =
        Pattern.compile("(?:^|[,{])\\s*[\"']?([a-zA-Z][\\w.-]{3,79})[\"']?\\s*[:=]\\s*[\"']?([^\"'\\r\\n,}]{2,80})");

    private PreFlightModels() {
    }

    enum AnchorKind {
        PATH, IDENTIFIER, LITERAL, DOMAIN_TERM, SCOPE_DIR
    }

    @Getter
    @EqualsAndHashCode
    static class Anchor {

        private final String text; // 锚点原文
        private final AnchorKind kind; // 锚点类别
        private final int weight; // 锚点基础权重
        private final String line; // 可选源码行号（如堆栈帧或路径后缀）
        private final String groupKey; // 语义去重分组键

        Anchor(String text, AnchorKind kind, int weight, String line) {
            this(text, kind, weight, line, text.toLowerCase(Locale.ROOT));
        }

        Anchor(String text, AnchorKind kind, int weight, String line, String groupKey) {
            this.text = text;
            this.kind = kind;
            this.weight = weight;
            this.line = line;
            this.groupKey = groupKey;
        }

        String location() {
            return line == null ? "" : " (L" + line + ")";
        }
    }

    @Getter
    static class WorkspaceScope {

        static final WorkspaceScope NONE = new WorkspaceScope(List.of(), List.of(), Set.of());

        private final List<String> targetDirs; // 用户显式点名的目标子应用目录
        private final List<String> allSubprojects; // 仓库内全部 Node 子项目相对路径
        private final Set<String> scopeTokens; // 归属于作用域的目录/短名 token（避免重复当作标识符）

        WorkspaceScope(List<String> targetDirs, List<String> allSubprojects, Set<String> scopeTokens) {
            this.targetDirs = targetDirs;
            this.allSubprojects = allSubprojects;
            this.scopeTokens = scopeTokens;
        }

        boolean isScoped() {
            return !targetDirs.isEmpty();
        }

        boolean isInTarget(String displayPath) {
            for (String dir : targetDirs) {
                if (displayPath.equals(dir) || displayPath.startsWith(dir + "/")) {
                    return true;
                }
            }
            return false;
        }

        boolean isSiblingApp(String displayPath) {
            if (!isScoped() || isInTarget(displayPath)) {
                return false;
            }
            for (String sub : allSubprojects) {
                if (displayPath.equals(sub) || displayPath.startsWith(sub + "/")) {
                    return true;
                }
            }
            return false;
        }
    }

    @Getter
    static class ScanState {

        private boolean timedOut; // 是否触发软/硬时间预算截断
        private boolean strongAnchorMatched; // 是否命中高置信路径、标识符或稀缺源码字面量
        private final Map<String, Integer> scores = new LinkedHashMap<>(); // 候选路径累计得分表
        private final Map<String, LinkedHashSet<String>> reasons = new LinkedHashMap<>(); // 候选路径命中理由表

        void markTimedOut() {
            this.timedOut = true;
        }

        void markStrongAnchorMatched() {
            this.strongAnchorMatched = true;
        }
    }

    @Getter
    static class ScanContext {

        private final Path root; // 规范化后的工作区根目录
        private final PathValidator validator; // 工作区路径权限与边界校验器
        private final Set<String> excluded; // 本轮需排除的已读/已改路径集合
        private final long deadline; // 当前阶段截止纳秒时刻
        private final ScanState state; // 共享扫描累计状态
        private final WorkspaceScope scope; // 解析出的 Monorepo 作用域

        ScanContext(Path root, PathValidator validator, Set<String> excluded, long deadline, ScanState state,
            WorkspaceScope scope) {
            this.root = root;
            this.validator = validator;
            this.excluded = excluded;
            this.deadline = deadline;
            this.state = state;
            this.scope = scope;
        }

        ScanContext withDeadline(long nextDeadline) {
            return new ScanContext(root, validator, excluded, nextDeadline, state, scope);
        }
    }

    @Getter
    static class ContentHit {

        private final int line; // 首次代表性命中行号
        private final String translationKey; // 若命中 i18n 文案文件，记录关联翻译键
        private final boolean structural; // 是否命中高密度结构化上下文

        ContentHit(int line, String translationKey, boolean structural) {
            this.line = line;
            this.translationKey = translationKey;
            this.structural = structural;
        }

        static ContentHit from(Anchor anchor, String path, int line, String content, boolean inDocComment) {
            boolean structural = ChineseDomainAnchors.isStructuralHit(path, content, inDocComment);
            boolean checkTranslation =
                (anchor.getKind() == AnchorKind.LITERAL || anchor.getKind() == AnchorKind.DOMAIN_TERM)
                    && isTranslationFile(path);
            if (!checkTranslation) return new ContentHit(line, "", structural);
            Matcher entry = TRANSLATION_ENTRY.matcher(content);
            while (entry.find()) {
                if (entry.group(2).strip().equals(anchor.getText())
                    && !PreFlightAnchorExtractor.isStopWord(entry.group(1))) {
                    return new ContentHit(line, entry.group(1), true);
                }
            }
            return new ContentHit(line, "", structural);
        }

        boolean betterThan(ContentHit other) {
            if (other == null) {
                return true;
            }
            if (!translationKey.isEmpty() && other.translationKey.isEmpty()) {
                return true;
            }
            return structural && !other.structural;
        }
    }

    @Getter
    static class AnchorHits {

        private final int documentFrequency; // 锚点有效命中文档频次（DF）
        private final Map<String, ContentHit> files; // 命中文件到代表性行命中的映射

        AnchorHits(int documentFrequency, Map<String, ContentHit> files) {
            this.documentFrequency = documentFrequency;
            this.files = files;
        }
    }

    static int maxFilesForAnchor(Anchor anchor) {
        return anchor.getKind() == AnchorKind.DOMAIN_TERM ? PreFlightLocator.MAX_FILES_PER_DOMAIN_TERM
            : PreFlightLocator.MAX_FILES_PER_ANCHOR;
    }

    static int effectiveDocumentFrequency(Set<String> matchedPaths, WorkspaceScope scope) {
        int scopedDf = scopedDocumentFrequency(matchedPaths, scope);
        if (scopedDf > 0) return scopedDf;
        long codeHits = matchedPaths.stream().filter(path -> !isDocOrReportPath(path)).count();
        return (int)(codeHits > 0 ? codeHits : matchedPaths.size());
    }

    private static int scopedDocumentFrequency(Set<String> matchedPaths, WorkspaceScope scope) {
        if (scope == null || !scope.isScoped()) return 0;
        long nonSiblingCode =
            matchedPaths.stream().filter(path -> !scope.isSiblingApp(path) && !isDocOrReportPath(path)).count();
        if (nonSiblingCode > 0) return (int)nonSiblingCode;
        return (int)matchedPaths.stream().filter(path -> !scope.isSiblingApp(path)).count();
    }

    static void scanFileLinesForAnchors(String display, String content, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        boolean inDocComment = false;
        boolean inXmlComment = false;
        int lineNo = 0;
        int pos = 0;
        int length = content.length();
        while (pos <= length) {
            int nextNl = content.indexOf('\n', pos);
            int end = nextNl < 0 ? length : nextNl;
            String line = content.substring(pos, end);
            lineNo++;
            boolean structuralBlock = inDocComment || inXmlComment || line.contains("/**") || line.contains("<!--");
            recordAnchorLineHits(display, lineNo, line, structuralBlock, anchors, hitsByAnchor);
            inDocComment = nextBlockCommentState(inDocComment, line, "/**", "*/");
            inXmlComment = nextBlockCommentState(inXmlComment, line, "<!--", "-->");
            if (nextNl < 0) break;
            pos = nextNl + 1;
        }
    }

    private static void recordAnchorLineHits(String display, int lineNo, String line, boolean structuralBlock,
        List<Anchor> anchors, Map<String, Map<String, ContentHit>> hitsByAnchor) {
        for (Anchor anchor : anchors) {
            if (!line.contains(anchor.getText())) continue;
            ContentHit hit = ContentHit.from(anchor, display, lineNo, line, structuralBlock);
            Map<String, ContentHit> fileMap =
                hitsByAnchor.computeIfAbsent(anchor.getText(), ignored -> new LinkedHashMap<>());
            if (hit.betterThan(fileMap.get(display))) fileMap.put(display, hit);
        }
    }

    static boolean isTranslationFile(String path) {
        return path.endsWith(".json") || path.endsWith(".properties") || path.contains("/i18n/")
            || path.startsWith("i18n/") || path.contains("/locales/") || path.startsWith("locales/");
    }

    static String parentDirOf(String displayPath) {
        int slash = displayPath.lastIndexOf('/');
        return slash > 0 ? displayPath.substring(0, slash) : "";
    }

    static boolean isSensitivePath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String name = slash < 0 ? lower : lower.substring(slash + 1);
        return SensitiveFileGuard.isSensitivePath(displayPath) || name.equals(".env") || name.startsWith(".env.")
            || name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12") || name.endsWith(".pfx")
            || name.endsWith(".jks") || name.equals("id_rsa") || name.equals("id_ed25519")
            || name.contains("credential") || name.contains("secret");
    }

    static String stripLeadingDotSlash(String path) {
        String current = path;
        while (current.startsWith("./")) {
            current = current.substring(2);
        }
        return current;
    }

    static boolean shouldSkipDirectory(String name) {
        return SearchTool.SKIPPED_DIRECTORIES.contains(name) || (name.startsWith(".") && !".github".equals(name));
    }

    static boolean isDocOrReportPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        return lower.startsWith("openspec/") || lower.startsWith("evaluation/") || lower.startsWith("docs/")
            || lower.startsWith("docs-public/") || lower.endsWith(".md");
    }

    static boolean isTestPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        return lower.contains("/test/") || lower.endsWith("test.java") || lower.endsWith(".test.ts")
            || lower.endsWith(".test.tsx") || lower.endsWith(".spec.ts");
    }

    static boolean isTestOrDocPath(String displayPath) {
        return isDocOrReportPath(displayPath) || isTestPath(displayPath);
    }

    private static boolean nextBlockCommentState(boolean current, String line, String open, String close) {
        int openIdx = line.lastIndexOf(open);
        int closeIdx = line.lastIndexOf(close);
        if (openIdx >= 0 && openIdx > closeIdx) {
            return true;
        }
        if (closeIdx >= 0) {
            return false;
        }
        return current;
    }
}
