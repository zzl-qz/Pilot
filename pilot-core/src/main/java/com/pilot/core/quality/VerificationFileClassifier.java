package com.pilot.core.quality;

import com.pilot.core.util.FileNames;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 改动文件路径与任务目标分类器：区分需构建/测试校验的源码、独立文档/资源产物、本地运行期配置及纯 VCS 任务
 */
final class VerificationFileClassifier {

    private static final Set<String> DOC_SUFFIXES = Set.of(
            ".md", ".txt", ".rst", ".adoc", ".docx", ".xlsx", ".pptx", ".pdf"); // 纯文档或办公/PDF 交付物后缀
    private static final Set<String> HTML_SUFFIXES = Set.of(".html", ".htm"); // HTML 后缀
    private static final Set<String> SOURCE_CODE_DIRS = Set.of(
            "src", "test", "tests", "e2e", "spec", "specs", "__tests__", "templates", "views"); // 工程源码与模板视图目录段
    private static final Set<String> DOC_HTML_DIRS = Set.of(
            "docs", "doc", "documentation", "reports", "report", "artifacts", "artifact", "examples", "notes"); // 文档与报告目录段
    private static final Set<String> ASSET_SUFFIXES = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".avif", ".ico", ".svg", ".woff", ".woff2",
            ".ttf", ".otf", ".map", ".lock", ".snap", ".csv", ".tsv", ".log", ".example", ".sample"); // 图片/字体/锁文件等非代码资源
    private static final Set<String> RUNTIME_DATA_JSON_DIRS = Set.of(
            "data", "fixtures", "fixture", "mock", "mocks", "seed", "seeds"); // 运行期数据与测试夹具目录段
    private static final Set<String> VERIFIABLE_JSON_CONFIG_NAMES = Set.of(
            "package.json", "package-lock.json", "tsconfig.json", "jsconfig.json", "biome.json",
            "settings.json", "schema.json", "composer.json", "manifest.json", "config.json"); // 工程配置或契约清单 JSON
    private static final Set<String> META_FILE_NAMES = Set.of(
            ".gitignore", ".gitattributes", ".editorconfig", ".dockerignore", ".npmignore",
            "license", "license.txt", "notice", "authors", "changelog"); // 纯仓库元信息文件
    private static final Set<String> ARTIFACT_DELIVERABLE_SUFFIXES = Set.of(
            ".html", ".htm", ".svg", ".md", ".txt", ".csv", ".json", ".pdf", ".docx", ".xlsx", ".pptx"); // 可发布独立交付成果后缀
    private static final Pattern ROUTINE_VCS_GOAL = Pattern.compile(
            "(?:提交(?:代码|改动|变更)|(?:把|将)?(?:代码|改动|变更).{0,10}(?:提交|推送)"
                    + "|按(?:照)?功能.{0,8}(?:拆分.{0,4})?提交|拆分.{0,8}提交|提交.{0,6}推送"
                    + "|推送.{0,12}(?:分支|远程|master|dev|代码|上去|一下)|合并分支|切换分支|拉取(?:代码|最新)|整理提交"
                    + "|git\\s*(?:提交|推送|拉取|合并|变基|切分支)"
                    + "|\\bgit\\s+(?:commit|push|pull|merge|rebase|cherry-pick|branch|tag|stash|reset|checkout)\\b"
                    + "|\\b(?:commit\\s+(?:and\\s+)?push|split\\s+commits?|push\\s+(?:to\\s+)?(?:origin|remote|master|main|dev))\\b)",
            Pattern.CASE_INSENSITIVE); // 纯 Git/VCS 提交推送意图
    private static final Pattern VCS_CODING_OR_DIAGNOSTIC_OVERRIDE = Pattern.compile(
            "(?:修复|实现|新增|重构|开发|改造|优化|添加|增加|补全|完善|编写|升级|排查|根因|架构|选型|复盘|事故|诊断"
                    + "|\\b(?:fix|implement|refactor|debug|optimize|upgrade|root\\s*cause|architecture|incident|postmortem|bug)\\b)",
            Pattern.CASE_INSENSITIVE); // 叠加编码修改或排障意图的覆盖词

    private VerificationFileClassifier() {
    }

    /**
     * 判断任务目标是否属于纯 Git/VCS 操作，且未混入编码修改或排障诊断意图
     */
    static boolean isRoutineVcsTask(String goal) {
        if (goal == null || goal.isBlank()) {
            return false;
        }
        return ROUTINE_VCS_GOAL.matcher(goal).find()
                && !VCS_CODING_OR_DIAGNOSTIC_OVERRIDE.matcher(goal).find();
    }

    /**
     * 改动集合里是否包含需要构建或测试验证的代码文件
     */
    static boolean touchesVerifiableCode(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return false;
        }
        return changedFiles.stream().anyMatch(VerificationFileClassifier::isVerifiableFile);
    }

    /**
     * 判断单个路径是否属于需校验的工程代码或配置；纯文档、元信息、静态资源、独立展示 HTML 与临时文件返回 false
     */
    static boolean isVerifiableFile(String path) {
        // 先剔除空路径、临时草稿文件和 .pilot/workflows、.pilot/e2e、本地运行配置目录
        if (path == null || path.isBlank() || scratchToken(path) != null) {
            return false;
        }
        String normalized = normalizeArtifactPath(path);
        if (normalized.isEmpty() || normalized.startsWith(".pilot/workflows/")
                || normalized.contains("/.pilot/workflows/") || normalized.startsWith(".pilot/e2e/")
                || normalized.contains("/.pilot/e2e/") || isLocalRuntimeConfigPath(normalized)) {
            return false;
        }

        // 再排除纯仓库元信息、纯文档和图片字体等静态资源
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (META_FILE_NAMES.contains(leaf)) {
            return false;
        }
        if (DOC_SUFFIXES.stream().anyMatch(normalized::endsWith)
                || ASSET_SUFFIXES.stream().anyMatch(normalized::endsWith)) {
            return false;
        }

        // HTML 和 JSON 要结合目录区分“独立展示文档/测试夹具数据”与“真正参与构建的源码/配置”
        if (HTML_SUFFIXES.stream().anyMatch(normalized::endsWith)) {
            return !isStandaloneDocHtml(normalized, slash, leaf);
        }
        return !isRuntimeDataJson(normalized, slash, leaf);
    }

    /**
     * 命中隐藏暂存目录段或备份后缀时返回对应标识词
     */
    static String scratchToken(String rawPath) {
        return FileNames.scratchToken(rawPath);
    }

    /**
     * 判断路径是否位于本地运行期临时配置目录（如 `.local-run/`、`.pilot-run/`）
     */
    static boolean isLocalRuntimeConfigPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        String normalized = rawPath.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String segment : normalized.split("/")) {
            if (segment.equals(".local-run") || segment.startsWith(".local-run-") || segment.equals(".local_run")
                    || segment.equals(".pilot-run") || segment.startsWith(".pilot-run-")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否属于可发布交付的独立文档或可视化成果
     */
    static boolean isArtifactDeliverable(String path) {
        if (path == null || path.isBlank() || scratchToken(path) != null) {
            return false;
        }
        String normalized = normalizeArtifactPath(path);
        return ARTIFACT_DELIVERABLE_SUFFIXES.stream().anyMatch(normalized::endsWith);
    }

    /** 统一为小写正斜杠并去掉前导 ./，供交付物和文件类型比对使用 */
    static String normalizeArtifactPath(String raw) {
        String normalized = raw == null ? "" : raw.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    static String leafName(String normalizedPath) {
        int slash = normalizedPath.lastIndexOf('/');
        return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
    }

    /** 区分数据/夹具目录下的纯数据 JSON 与 package.json/tsconfig 等需要校验的工程配置 JSON */
    private static boolean isRuntimeDataJson(String normalized, int lastSlash, String leaf) {
        if (lastSlash < 0 || !normalized.endsWith(".json") || isVerifiableJsonConfig(leaf)) {
            return false;
        }
        for (String segment : normalized.substring(0, lastSlash).split("/")) {
            if (RUNTIME_DATA_JSON_DIRS.contains(segment)) {
                return true;
            }
        }
        return false;
    }

    /** 判断是否为工程配置或 Schema 契约类 JSON 文件 */
    private static boolean isVerifiableJsonConfig(String leaf) {
        return VERIFIABLE_JSON_CONFIG_NAMES.contains(leaf) || leaf.startsWith("tsconfig.")
                || leaf.startsWith("jsconfig.") || leaf.startsWith(".") || leaf.endsWith(".config.json")
                || leaf.endsWith(".schema.json");
    }

    /** 判断 HTML 是否属于独立展示文档/报告而非前端源码（src/templates 下的一律算代码） */
    private static boolean isStandaloneDocHtml(String normalized, int lastSlash, String leaf) {
        if (lastSlash < 0) {
            // 根目录下的 index.html / index.htm 常见为前端工程入口；其余根目录独立 HTML 视为展示文档产物
            return !"index.html".equals(leaf) && !"index.htm".equals(leaf);
        }
        for (String segment : normalized.substring(0, lastSlash).split("/")) {
            if (SOURCE_CODE_DIRS.contains(segment)) {
                return false;
            }
            if (DOC_HTML_DIRS.contains(segment)) {
                return true;
            }
        }
        return false;
    }
}
