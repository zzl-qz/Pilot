package com.pilot.core.quality;

import com.pilot.core.quality.VerificationScope.ParsedCommand;
import lombok.Getter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 非 JVM 工具链（Pytest / Go / Cargo / Node）窄范围到宽范围验证覆盖判定，配合 {@link VerificationScope} 使用
 */
final class NativeTestScope {

    private static final Set<String> PYTHON_ENV_RUNNERS = Set.of("uv", "poetry", "pipenv"); // Python 虚拟环境运行器
    private static final Set<String> PYTHON_EXECUTABLES = Set.of("python", "python3"); // Python 解释器可执行名
    private static final Set<String> PYTEST_NOISE = Set.of(
            "-q", "--quiet", "-v", "-vv", "-vvv", "--verbose", "-s",
            "--capture=no", "-x", "--exitfirst", "--no-header", "--no-summary"); // 不影响范围的 pytest 参数
    private static final Set<String> PYTEST_NOISE_VALUE_FLAGS = Set.of(
            "--tb", "--maxfail", "--durations", "--color"); // 带值但不影响范围的 pytest 选项
    private static final Set<String> PYTEST_VALUE_FLAGS = Set.of(
            "-c", "--rootdir", "-o", "--confcutdir", "--ignore", "--ignore-glob", "--deselect",
            "-n", "--junitxml", "--tb", "--maxfail", "--durations", "--color"); // 带值 pytest 选项
    private static final Set<String> GO_NOISE = Set.of("-v", "-failfast", "-count=1"); // 不影响范围的 go test 参数
    private static final Set<String> GO_VALUE_FLAGS = Set.of(
            "-tags", "-timeout", "-parallel", "-p", "-pkgdir", "-C", "-count", "-coverprofile", "-covermode"); // 带值 go test 选项
    private static final Set<String> CARGO_NOISE = Set.of(
            "-q", "--quiet", "-v", "-vv", "--verbose", "--no-fail-fast"); // 不影响范围的 cargo test 参数
    private static final Set<String> CARGO_VALUE_FLAGS = Set.of(
            "--features", "--manifest-path", "--target", "--target-dir", "--profile",
            "--test", "--bin", "--example", "--bench", "--color", "-j", "--jobs"); // 带值 cargo test 选项
    private static final Set<String> CARGO_BIN_NOISE = Set.of("--nocapture", "--show-output"); // 透传给测试二进制的输出选项

    private NativeTestScope() {
    }

    /** 按工具链分发覆盖判定：依次尝试 Pytest、Go、Cargo，最后交给 NodeTestScope */
    static boolean supersedes(ParsedCommand passing, ParsedCommand failing) {
        List<String> passPytest = unwrapPytestArgs(passing);
        List<String> failPytest = unwrapPytestArgs(failing);
        if (passPytest != null && failPytest != null) {
            return pytestSupersedes(passPytest, failPytest);
        }
        if ("go".equals(passing.getExecutable()) && "go".equals(failing.getExecutable())) {
            return goSupersedes(passing.getArgs(), failing.getArgs());
        }
        if ("cargo".equals(passing.getExecutable()) && "cargo".equals(failing.getExecutable())) {
            return cargoSupersedes(passing.getArgs(), failing.getArgs());
        }
        return NodeTestScope.supersedes(passing, failing);
    }

    /** 剥掉 uv/poetry/pipenv run 这层虚拟环境壳，再抽取真正的 pytest 参数列表 */
    private static List<String> unwrapPytestArgs(ParsedCommand cmd) {
        String exec = cmd.getExecutable();
        List<String> args = cmd.getArgs();
        if (!PYTHON_ENV_RUNNERS.contains(exec)) return extractPytestArgs(exec, args);
        if (args.size() < 2 || !"run".equals(args.getFirst())) return null;
        return extractPytestArgs(ShellCommandSupport.bare(args.get(1).toLowerCase(Locale.ROOT)),
                args.subList(2, args.size()));
    }

    /** 识别直接调 pytest 或 python -m pytest 的命令并返回其后的参数切片 */
    private static List<String> extractPytestArgs(String exec, List<String> args) {
        if ("pytest".equals(exec)) return args;
        if (PYTHON_EXECUTABLES.contains(exec) && args.size() >= 2
                && "-m".equals(args.getFirst()) && "pytest".equals(args.get(1))) {
            return args.subList(2, args.size());
        }
        return null;
    }

    /** 判断通过的 pytest 命令是否完整覆盖失败命令的额外参数、-k/-m 过滤表达式与目标节点 */
    private static boolean pytestSupersedes(List<String> passingArgs, List<String> failingArgs) {
        PytestScope passing = parsePytestScope(passingArgs);
        PytestScope failing = parsePytestScope(failingArgs);
        if (passing == null || failing == null || !passing.getExtraOptions().equals(failing.getExtraOptions())) {
            return false;
        }

        // 通过命令如果自己还带着 -k 或 -m 过滤，就必须和失败命令完全一致，否则算缩小了范围
        if (!passing.getKExpr().isEmpty() && !passing.getKExpr().equals(failing.getKExpr())) {
            return false;
        }
        if (!passing.getMExpr().isEmpty() && !passing.getMExpr().equals(failing.getMExpr())) {
            return false;
        }

        // 不带具体路径的整仓 pytest 直接覆盖任意目标，否则逐个核对失败目标是否被包含
        if (passing.getTargets().isEmpty()) {
            return true;
        }
        return !failing.getTargets().isEmpty() && failing.getTargets().stream()
                .allMatch(ft -> passing.getTargets().stream().anyMatch(pt -> pytestTargetCovers(pt, ft)));
    }

    /** 解析 pytest 参数：剔除噪音项、拒认 --collect-only，分别收集 -k/-m/额外选项与测试目标 */
    private static PytestScope parsePytestScope(List<String> args) {
        List<String> targets = new ArrayList<>();
        Set<String> extra = new HashSet<>();
        String kExpr = "";
        String mExpr = "";

        // 顺序扫一遍参数：只收集不执行的 --collect-only 直接作废，其余按选项与测试目标分拣
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            if ("--collect-only".equals(tok) || "--co".equals(tok)) return null;
            if (isPytestNoise(tok)) continue;
            if (("-k".equals(tok) || "-m".equals(tok) || PYTEST_VALUE_FLAGS.contains(tok)) && i + 1 >= args.size()) {
                return null;
            }
            if ("-k".equals(tok)) kExpr = args.get(++i).strip();
            else if ("-m".equals(tok)) mExpr = args.get(++i).strip();
            else if (tok.startsWith("-k=")) kExpr = tok.substring(3).strip();
            else if (tok.startsWith("-m=")) mExpr = tok.substring(3).strip();
            else if (PYTEST_VALUE_FLAGS.contains(tok)) recordPytestValueFlag(tok, args.get(++i), extra);
            else if (tok.startsWith("-")) extra.add(tok);
            else targets.add(normalizePytestTarget(tok));
        }
        return new PytestScope(List.copyOf(targets), kExpr, mExpr, Set.copyOf(extra));
    }

    /** 记录会影响测试语义的带值参数，纯输出格式类噪音选项直接忽略 */
    private static void recordPytestValueFlag(String tok, String value, Set<String> extra) {
        if (!PYTEST_NOISE_VALUE_FLAGS.contains(tok)) extra.add(tok + "=" + value);
    }

    private static boolean isPytestNoise(String tok) {
        return PYTEST_NOISE.contains(tok) || tok.startsWith("--tb=") || tok.startsWith("--maxfail=")
                || tok.startsWith("--durations=") || tok.startsWith("--color=");
    }

    /** 规整 pytest 路径::类::用例 节点，只规范 :: 前面的文件路径部分 */
    private static String normalizePytestTarget(String raw) {
        int nodeSep = raw.indexOf("::");
        return nodeSep >= 0 ? VerificationScope.normalizeRelPath(raw.substring(0, nodeSep)) + raw.substring(nodeSep)
                : VerificationScope.normalizeRelPath(raw);
    }

    /** 判断通过目标（目录/文件/类）是否包含失败目标（文件/类/具体用例） */
    private static boolean pytestTargetCovers(String passTarget, String failTarget) {
        if (passTarget.equals(failTarget) || ".".equals(passTarget)) {
            return true;
        }
        return passTarget.contains("::") ? failTarget.startsWith(passTarget + "::")
                : failTarget.startsWith(passTarget + "/") || failTarget.startsWith(passTarget + "::");
    }

    /** 判断通过的 go test 命令是否完整覆盖失败命令的选项、-run 过滤器与目标包列表 */
    private static boolean goSupersedes(List<String> passingArgs, List<String> failingArgs) {
        GoScope passing = parseGoScope(passingArgs);
        GoScope failing = parseGoScope(failingArgs);
        if (passing == null || failing == null || !passing.getExtraOptions().equals(failing.getExtraOptions())) {
            return false;
        }
        if (!passing.getRunFilter().isEmpty() && !passing.getRunFilter().equals(failing.getRunFilter())) {
            return false;
        }
        return failing.getPackages().stream()
                .allMatch(fp -> passing.getPackages().stream().anyMatch(pp -> goPackageCovers(pp, fp)));
    }

    /** 解析 go test 参数：拒认只列用例/只编译的 -list/-c 与空匹配 -run ^$，缺省包路径补 "." */
    private static GoScope parseGoScope(List<String> args) {
        if (args.isEmpty() || !"test".equals(args.getFirst())) {
            return null;
        }

        // 逐个拆出 -run 过滤正则、语义选项和包路径；只列不跑或只编不跑的命令直接拒认
        List<String> packages = new ArrayList<>();
        Set<String> extra = new HashSet<>();
        String runFilter = "";
        for (int i = 1; i < args.size(); i++) {
            String tok = args.get(i);
            if ("-list".equals(tok) || tok.startsWith("-list=") || "-c".equals(tok)) return null;
            if (GO_NOISE.contains(tok)) continue;
            if (("-run".equals(tok) || GO_VALUE_FLAGS.contains(tok)) && i + 1 >= args.size()) return null;
            if ("-run".equals(tok)) runFilter = args.get(++i).strip();
            else if (tok.startsWith("-run=")) runFilter = tok.substring("-run=".length()).strip();
            else if (GO_VALUE_FLAGS.contains(tok)) recordGoValueFlag(tok, args.get(++i), extra);
            else if (tok.startsWith("-")) extra.add(tok);
            else packages.add(VerificationScope.normalizeRelPath(tok));
        }

        // -run ^$ 是 Go 常用的“跳过全部单测只编测试包”技巧，不能当真测试放行
        if ("^$".equals(runFilter)) {
            return null;
        }
        if (packages.isEmpty()) {
            packages.add(".");
        }
        return new GoScope(List.copyOf(packages), runFilter, Set.copyOf(extra));
    }

    /** 记录带值 go test 选项；-count=1 只是禁缓存不影响测试范围，不计入差异 */
    private static void recordGoValueFlag(String tok, String value, Set<String> extra) {
        if (!"-count".equals(tok) || !"1".equals(value)) extra.add(tok + "=" + value);
    }

    /** 判断 Go 包通配符（如 ./... 或 pkg/...）是否覆盖目标失败包 */
    private static boolean goPackageCovers(String passPkg, String failPkg) {
        if (passPkg.equals(failPkg)) {
            return true;
        }
        if ("...".equals(passPkg)) {
            return !failPkg.startsWith("/");
        }
        if (passPkg.endsWith("/...")) {
            String base = passPkg.substring(0, passPkg.length() - 4);
            return failPkg.equals(base) || failPkg.startsWith(base + "/");
        }
        return false;
    }

    /** 判断通过的 cargo test 命令是否完整覆盖失败命令的 crate 范围、测试名前缀与二进制参数 */
    private static boolean cargoSupersedes(List<String> passingArgs, List<String> failingArgs) {
        CargoScope passing = parseCargoScope(passingArgs);
        CargoScope failing = parseCargoScope(failingArgs);
        if (passing == null || failing == null || !passing.getExtraOptions().equals(failing.getExtraOptions())
                || !passing.getBinaryArgs().equals(failing.getBinaryArgs())) {
            return false;
        }
        boolean packagesCovered = passing.isWorkspaceAll()
                || (passing.getPackages().isEmpty() && !failing.isWorkspaceAll())
                || (!failing.getPackages().isEmpty() && passing.getPackages().containsAll(failing.getPackages()));
        return packagesCovered && (passing.getFilter().isEmpty() || passing.getFilter().equals(failing.getFilter())
                || failing.getFilter().startsWith(passing.getFilter() + "::"));
    }

    /** 按 `--` 把 cargo test 参数切成 cargo 自身选项与透传给测试二进制的参数分别解析 */
    private static CargoScope parseCargoScope(List<String> args) {
        if (args.isEmpty() || !"test".equals(args.getFirst())) {
            return null;
        }

        // 先消费 `--` 之前的 cargo 参数（workspace/-p/测试过滤前缀等）
        CargoBuilder b = new CargoBuilder();
        int sep = args.indexOf("--");
        int cargoEnd = sep >= 0 ? sep : args.size();
        for (int i = 1; i < cargoEnd; i++) {
            int next = consumeCargoToken(args, i, cargoEnd, b);
            if (next < 0) {
                return null;
            }
            i = next;
        }

        // 再消费 `--` 之后透传给测试可执行文件的参数（若含 --list 说明只列不跑，直接作废）
        if (sep >= 0 && !consumeCargoBinaryArgs(args.subList(sep + 1, args.size()), b.binaryArgs)) {
            return null;
        }
        return new CargoScope(b.workspaceAll, Set.copyOf(b.packages), b.filter,
                Set.copyOf(b.extraOptions), Set.copyOf(b.binaryArgs));
    }

    /** 消费 `--` 之前的单个 cargo test 参数，处理 --workspace/-p 并拒认 --no-run/--list */
    private static int consumeCargoToken(List<String> args, int i, int end, CargoBuilder b) {
        String tok = args.get(i);

        // --no-run 只编不测、--list 只列不测，均直接拒认；纯日志和配色噪音跳过
        if ("--no-run".equals(tok) || "--list".equals(tok)) {
            return -1;
        }
        if (CARGO_NOISE.contains(tok) || tok.startsWith("--color=")) {
            return i;
        }

        // 识别全 workspace 开关以及 -p/--package 指定 crate 的两种写法
        if ("--workspace".equals(tok) || "--all".equals(tok)) {
            b.workspaceAll = true;
            return i;
        }
        if ("-p".equals(tok) || "--package".equals(tok)) {
            if (i + 1 >= end) {
                return -1;
            }
            b.packages.add(args.get(i + 1).strip());
            return i + 1;
        }
        if (tok.startsWith("-p=") || tok.startsWith("--package=")) {
            b.packages.add(tok.substring(tok.indexOf('=') + 1).strip());
            return i;
        }
        return consumeCargoExtraOrFilter(args, i, end, tok, b);
    }

    /** 处理剩余的 cargo 选项或单个位置测试名过滤前缀；出现多个位置过滤参数时保守放弃 */
    private static int consumeCargoExtraOrFilter(List<String> args, int i, int end, String tok, CargoBuilder b) {
        // 先处理带值选项（忽略纯视觉的 --color），避免把选项值误认成测试过滤器
        if (CARGO_VALUE_FLAGS.contains(tok)) {
            if (i + 1 >= end) {
                return -1;
            }
            String value = args.get(i + 1);
            if (!"--color".equals(tok)) {
                b.extraOptions.add(tok + "=" + value);
            }
            return i + 1;
        }
        if (tok.startsWith("-")) {
            b.extraOptions.add(tok);
            return i;
        }

        // 首个非选项参数记为测试名过滤前缀，出现第二个则保守放弃
        if (!b.filter.isEmpty()) {
            return -1;
        }
        b.filter = tok.strip();
        return i;
    }

    /** 校验并收集 `--` 之后传给测试二进制的参数，遇到 --list 立即拒认 */
    private static boolean consumeCargoBinaryArgs(List<String> args, Set<String> binaryArgs) {
        for (String tok : args) {
            if ("--list".equals(tok)) {
                return false;
            }
            if (!CARGO_BIN_NOISE.contains(tok)) {
                binaryArgs.add(tok);
            }
        }
        return true;
    }

    @Getter
    private static class PytestScope {

        private final List<String> targets; // 测试路径或节点集合
        private final String kExpr; // -k 关键字表达式
        private final String mExpr; // -m 标记表达式
        private final Set<String> extraOptions; // 其余影响语义的参数集合

        PytestScope(List<String> targets, String kExpr, String mExpr, Set<String> extraOptions) {
            this.targets = targets;
            this.kExpr = kExpr;
            this.mExpr = mExpr;
            this.extraOptions = extraOptions;
        }
    }

    @Getter
    private static class GoScope {

        private final List<String> packages; // 测试包路径列表
        private final String runFilter; // -run 正则过滤条件
        private final Set<String> extraOptions; // 其余影响语义的参数集合

        GoScope(List<String> packages, String runFilter, Set<String> extraOptions) {
            this.packages = packages;
            this.runFilter = runFilter;
            this.extraOptions = extraOptions;
        }
    }

    @Getter
    private static class CargoScope {

        private final boolean workspaceAll; // 是否覆盖整个 workspace
        private final Set<String> packages; // -p/--package 选中的包集合
        private final String filter; // 测试名过滤前缀
        private final Set<String> extraOptions; // 其余 cargo 参数集合
        private final Set<String> binaryArgs; // 透传给测试二进制的参数集合

        CargoScope(boolean workspaceAll, Set<String> packages, String filter, Set<String> extraOptions,
                Set<String> binaryArgs) {
            this.workspaceAll = workspaceAll;
            this.packages = packages;
            this.filter = filter;
            this.extraOptions = extraOptions;
            this.binaryArgs = binaryArgs;
        }
    }

    private static class CargoBuilder {

        boolean workspaceAll;
        final Set<String> packages = new HashSet<>();
        final Set<String> extraOptions = new HashSet<>();
        final Set<String> binaryArgs = new HashSet<>();
        String filter = "";
    }
}
