package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.quality.VerificationCheck;

/**
 * Cargo 测试命令作用域解析工具：切分命令链与环境变量前缀，判断已通过测试是局部 crate 还是全仓/根集成回归。
 */
final class CargoWorkspaceCommandAnalyzer {

    private static final String MANIFEST_NAME = "Cargo.toml"; // Rust 包/工作区清单文件名
    private static final Set<String> ENV_WRAPPERS = Set.of("env", "cross-env"); // 常见环境变量包装命令
    private static final Set<String> CARGO_GLOBAL_VALUE_FLAGS = Set.of("--color", "-z", "--config", "-c"); // 后面必须跟值的 cargo 全局选项
    private static final Set<String> CARGO_SKIP_TEST_FLAGS = Set.of("--no-run", "--list"); // 只编译或列用例、不算真正跑测试的参数

    /** 单条命令对应的 Cargo 测试覆盖范围 */
    private enum CargoTestScope {
        NONE, SCOPED, WORKSPACE_OR_ROOT
    }

    private CargoWorkspaceCommandAnalyzer() {
    }

    /** 判断已通过的测试命令里，是不是只跑过局部 crate，从来没跑过全仓或根目录回归 */
    static boolean onlyRanScopedCrateTests(Path workspaceRoot, List<String> passingTestChecks) {
        boolean sawScoped = false;
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        for (String entry : passingTestChecks) {
            String command = VerificationCheck.commandKey(entry);
            if (command.isBlank()) continue;
            CargoTestScope scope = classifyCommandChain(normalizedRoot, command);
            // 只要有一条跑过全仓或根包测试，就不存在“只跑了局部测试”的缺口
            if (scope == CargoTestScope.WORKSPACE_OR_ROOT) return false;
            if (scope == CargoTestScope.SCOPED) sawScoped = true;
        }
        return sawScoped;
    }

    /** 沿着 && 命令链跟踪 cd 后的当前目录，逐段判定 cargo 测试的实际覆盖范围 */
    private static CargoTestScope classifyCommandChain(Path normalizedRoot, String command) {
        boolean sawScoped = false;
        Path cwd = normalizedRoot;

        // 按 && 切开每段命令：先处理 cd 更新 cwd，再识别 cargo 测试段
        for (String segment : splitAndSegments(command)) {
            List<String> tokens = stripEnvPrefix(tokenize(segment));
            if (tokens.isEmpty()) continue;

            // 记下 cd 切走的目录，后面就算没传 -p，在子 crate 目录里跑 cargo test 也算局部测试
            String executable = bareExecutable(tokens.getFirst());
            if ("cd".equals(executable)) {
                cwd = resolveCdTarget(cwd, tokens);
                continue;
            }
            if (!"cargo".equals(executable)) continue;

            // 同一条链里只要有一段覆盖了全仓/根目录，直接放行返回
            CargoTestScope scope = classifyCargoTestSegment(normalizedRoot, cwd, tokens);
            if (scope == CargoTestScope.WORKSPACE_OR_ROOT) return CargoTestScope.WORKSPACE_OR_ROOT;
            if (scope == CargoTestScope.SCOPED) sawScoped = true;
        }
        return sawScoped ? CargoTestScope.SCOPED : CargoTestScope.NONE;
    }

    /** 解析单条 cargo test / cargo nextest run 的参数，区分全仓测试和局部 crate 测试 */
    private static CargoTestScope classifyCargoTestSegment(Path root, Path cwd, List<String> tokens) {
        // 先定位到 test / nextest run 后面的参数起点，不是测试命令直接跳过
        int argsStart = findCargoTestArgsStart(tokens);
        if (argsStart < 0) {
            return CargoTestScope.NONE;
        }

        // 扫描传给 cargo 本身的参数（遇到 -- 后就是传给测试二进制的参数，不再解析）
        boolean workspaceWide = false;
        boolean scopedPackage = false;
        boolean memberManifest = false;
        for (int i = argsStart; i < tokens.size(); i++) {
            String arg = tokens.get(i);
            if ("--".equals(arg)) {
                break;
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            // --no-run / --list 根本没执行断言，不能算有效测试覆盖
            if (CARGO_SKIP_TEST_FLAGS.contains(lower)) {
                return CargoTestScope.NONE;
            }
            if ("--workspace".equals(lower) || "--all".equals(lower)) {
                workspaceWide = true;
            } else if ("-p".equals(lower) || "--package".equals(lower)) {
                scopedPackage = true;
                i++;
            } else if (isInlinePackageFlag(lower)) {
                scopedPackage = true;
            } else if ("--manifest-path".equals(lower) && i + 1 < tokens.size()) {
                memberManifest |= isNonRootManifest(root, cwd, tokens.get(++i));
            } else if (lower.startsWith("--manifest-path=")) {
                memberManifest |= isNonRootManifest(root, cwd, arg.substring("--manifest-path=".length()));
            }
        }

        // 显式带了 --workspace/--all 优先级最高；否则只要指定了单包、子清单或不在根目录跑，都算局部测试
        if (workspaceWide) {
            return CargoTestScope.WORKSPACE_OR_ROOT;
        }
        return (scopedPackage || memberManifest || !cwd.equals(root)) ? CargoTestScope.SCOPED
            : CargoTestScope.WORKSPACE_OR_ROOT;
    }

    /** 找到 cargo test 或 cargo nextest run 后面第一个参数的下标，不是测试子命令返回 -1 */
    private static int findCargoTestArgsStart(List<String> tokens) {
        int subIndex = findCargoSubcommandIndex(tokens);
        if (subIndex < 0) {
            return -1;
        }
        String sub = tokens.get(subIndex).toLowerCase(Locale.ROOT);
        if ("test".equals(sub)) {
            return subIndex + 1;
        }
        if ("nextest".equals(sub) && subIndex + 1 < tokens.size() && "run".equalsIgnoreCase(tokens.get(subIndex + 1))) {
            return subIndex + 2;
        }
        return -1;
    }

    /** 判断是否是粘连写法的包过滤参数，比如 --package=foo、-p=foo 或 -pfoo */
    private static boolean isInlinePackageFlag(String lower) {
        return lower.startsWith("--package=") || lower.startsWith("-p=")
            || (lower.startsWith("-p") && lower.length() > 2 && !lower.startsWith("--"));
    }

    /** 跳过 +toolchain 和全局选项，定位 cargo 真正的子命令下标 */
    private static int findCargoSubcommandIndex(List<String> tokens) {
        int i = 1;
        // 像 cargo +nightly test 这种工具链覆盖要先跨过去
        if (i < tokens.size() && tokens.get(i).startsWith("+")) {
            i++;
        }

        // 跳过子命令前的全局 flag，带值的 flag（如 --color always）要连它的值一起跳过
        while (i < tokens.size() && tokens.get(i).startsWith("-")) {
            String lower = tokens.get(i).toLowerCase(Locale.ROOT);
            if (CARGO_GLOBAL_VALUE_FLAGS.contains(lower) && i + 1 < tokens.size()) {
                i += 2;
            } else {
                i++;
            }
        }
        return i < tokens.size() ? i : -1;
    }

    /** 判断 --manifest-path 指向的是不是成员 crate 的 Cargo.toml，而非根目录那份 */
    private static boolean isNonRootManifest(Path root, Path cwd, String rawManifest) {
        String normalized = rawManifest.strip().replace('\\', '/');
        if (normalized.isEmpty()) {
            return false;
        }
        try {
            Path resolved = cwd.resolve(normalized).normalize();
            return !resolved.equals(root.resolve(MANIFEST_NAME));
        } catch (RuntimeException ignored) {
            return !MANIFEST_NAME.equalsIgnoreCase(normalized) && !("./" + MANIFEST_NAME).equalsIgnoreCase(normalized);
        }
    }

    /** 根据 cd 参数推算切换后的目录，非法路径时保守停留在原 cwd */
    private static Path resolveCdTarget(Path cwd, List<String> tokens) {
        if (tokens.size() < 2) {
            return cwd;
        }
        String raw = tokens.get(1).replace('\\', '/');
        try {
            return cwd.resolve(raw).normalize();
        } catch (RuntimeException ignored) {
            return cwd;
        }
    }

    /** 按顶层 && 切分命令链，引号内部出现的 && 原样保留不误切 */
    private static List<String> splitAndSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        // 顺序扫描字符：遇到引号整段抄进去，遇到顶层 && 就收口一段
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '\'' || ch == '"') {
                current.append(ch);
                i = consumeQuotedKeep(command, i + 1, ch, current);
            } else if (ch == '&' && i + 1 < command.length() && command.charAt(i + 1) == '&') {
                segments.add(current.toString().strip());
                current.setLength(0);
                i++;
            } else {
                current.append(ch);
            }
        }

        // 收尾最后一段残留文本
        if (!current.isEmpty()) segments.add(current.toString().strip());
        return segments;
    }

    /** 原样抄录引号内容直到闭合，给切分阶段保留完整引号结构 */
    private static int consumeQuotedKeep(String text, int start, char quote, StringBuilder current) {
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            current.append(ch);
            if (ch == quote) return i;
        }
        return text.length();
    }

    /** 把单段命令按空白拆成参数列表，同时剥掉成对引号 */
    private static List<String> tokenize(String segment) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inToken = false;

        // 引号内的空格不当分隔符，空引号也要算作一个已开始的 token
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (ch == '\'' || ch == '"') {
                i = consumeQuotedStrip(segment, i + 1, ch, current);
                inToken = true;
            } else if (Character.isWhitespace(ch)) {
                inToken = flushToken(inToken, current, tokens);
            } else {
                current.append(ch);
                inToken = true;
            }
        }

        // 把末尾正在拼的最后一个 token 刷进结果表
        flushToken(inToken, current, tokens);
        return tokens;
    }

    /** 读取引号内字符并去掉外层引号 */
    private static int consumeQuotedStrip(String text, int start, char quote, StringBuilder current) {
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == quote) return i;
            current.append(ch);
        }
        return text.length();
    }

    /** 若当前正在拼 token 就收口入表并重置缓冲 */
    private static boolean flushToken(boolean inToken, StringBuilder current, List<String> tokens) {
        if (!inToken) return false;
        tokens.add(current.toString());
        current.setLength(0);
        return false;
    }

    /** 剥掉命令开头的 env/cross-env 包装和 KEY=VAL 环境变量赋值，露出真正的可执行命令 */
    private static List<String> stripEnvPrefix(List<String> tokens) {
        int i = 0;
        if (i < tokens.size() && ENV_WRAPPERS.contains(bareExecutable(tokens.get(i)))) {
            i++;
        }
        while (i < tokens.size() && isEnvAssignment(tokens.get(i))) {
            i++;
        }
        return tokens.subList(i, tokens.size());
    }

    /** 判断 token 是否是合法的环境变量赋值（如 RUST_BACKTRACE=1），避免把普通参数误认成 env */
    private static boolean isEnvAssignment(String token) {
        int eq = token.indexOf('=');
        if (eq <= 0) {
            return false;
        }

        // 等号左边必须符合标准变量名规则：首字符不能是数字，其余只允许字母数字和下划线
        for (int i = 0; i < eq; i++) {
            char ch = token.charAt(i);
            boolean valid =
                (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_' || (i > 0 && ch >= '0' && ch <= '9');
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    /** 提取可执行文件的纯名字（去掉路径前缀和 Windows 的 .exe 后缀，并统一小写） */
    private static String bareExecutable(String raw) {
        String normalized = raw.replace('\\', '/').toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return leaf.endsWith(".exe") ? leaf.substring(0, leaf.length() - 4) : leaf;
    }
}
