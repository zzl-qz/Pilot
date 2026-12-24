package com.pilot.core.lint;

import com.pilot.core.util.FileNames;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 源码路径分类工具：区分生产源码与测试源码，并排除临时目录、压缩脚本与前端哈希构建产物
 */
public final class SourceFiles {

    private static final Set<String> CODE_EXTS = Set.of(
            "java", "kt", "kts", "js", "jsx", "ts", "tsx", "mjs", "cjs",
            "py", "php", "go", "rs", "cs", "cpp", "cc", "c", "h", "swift"); // 纳入 lint 与复制扫描的常见源码扩展名
    private static final Set<String> SKIPPED_DIRS = Set.of(
            "test", "tests", "spec", "specs", "__tests__", "fixture", "fixtures",
            "target", "build", "dist", "out", "node_modules", ".pilot", "static", "public", "assets"); // 不作为生产源码统计的测试/构建/静态资源目录名
    private static final Pattern HASHED_BUNDLE = Pattern.compile(".+-[A-Za-z0-9_-]{8}\\.(?:m?js|cjs)$"); // Vite/Rollup/Webpack 哈希产物

    private SourceFiles() {
    }

    /**
     * 判断相对路径是否属于应进入 lint 的生产源码
     */
    public static boolean isProductionSource(String path) {
        // 1. 排除空路径、临时草稿文件以及压缩/打包/声明产物（.min.js / .bundle.js / .d.ts / 带哈希产物）
        if (path == null || path.isBlank() || FileNames.scratchToken(path) != null) {
            return false;
        }
        String norm = path.replace('\\', '/');
        String lower = norm.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".min.js") || lower.endsWith(".min.mjs") || lower.endsWith(".bundle.js")
                || lower.endsWith(".d.ts")) {
            return false;
        }
        int slash = norm.lastIndexOf('/');
        String fileName = slash < 0 ? norm : norm.substring(slash + 1);
        if (HASHED_BUNDLE.matcher(fileName).matches()) {
            return false;
        }

        // 2. 扩展名必须是受支持的源码语言，且不能落在测试/构建/资源目录里
        if (!CODE_EXTS.contains(FileNames.extension(norm))) {
            return false;
        }
        return !isTestPath(norm);
    }

    /**
     * 判断相对路径是否属于测试源码（目录名或文件名符合测试约定），供收尾检查核对测试覆盖
     */
    public static boolean isTestSource(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String norm = path.replace('\\', '/');
        if (!CODE_EXTS.contains(FileNames.extension(norm))) {
            return false;
        }

        // 文件名命中测试前后缀，或者任意祖先目录属于 test/tests/spec/__tests__ 即判为测试源码
        String[] parts = norm.split("/");
        if (isTestFile(parts[parts.length - 1])) {
            return true;
        }
        for (int i = 0; i < parts.length - 1; i++) {
            String name = parts[i].toLowerCase(Locale.ROOT);
            if (name.equals("test") || name.equals("tests") || name.equals("spec") || name.equals("specs")
                    || name.equals("__tests__")) {
                return true;
            }
        }
        return false;
    }

    /** 判断规范化路径是否落在需跳过目录（测试/产物/资源）或命中测试文件命名约定 */
    static boolean isTestPath(String norm) {
        String[] parts = norm.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (SKIPPED_DIRS.contains(parts[i].toLowerCase(Locale.ROOT))) {
                return true;
            }
            if (i == parts.length - 1 && isTestFile(parts[i])) {
                return true;
            }
        }
        return false;
    }

    /** 按 Java/JS/TS/Go/Python 常见命名习惯识别测试文件名（*Test / *IT / *.spec / test_* 等） */
    static boolean isTestFile(String filename) {
        int dot = filename.lastIndexOf('.');
        String stem = dot < 0 ? filename : filename.substring(0, dot);
        String lower = stem.toLowerCase(Locale.ROOT);
        return stem.endsWith("Test") || stem.endsWith("Tests") || stem.endsWith("IT") || stem.endsWith("Spec")
                || stem.endsWith("Specs") || lower.endsWith(".test") || lower.endsWith(".spec")
                || lower.endsWith("_test") || lower.startsWith("test_");
    }
}
