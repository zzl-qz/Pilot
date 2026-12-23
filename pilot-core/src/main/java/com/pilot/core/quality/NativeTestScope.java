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

    private static List<String> unwrapPytestArgs(ParsedCommand cmd) {
        String exec = cmd.getExecutable();
        List<String> args = cmd.getArgs();
        if (PYTHON_ENV_RUNNERS.contains(exec)) {
            if (args.size() < 2 || !"run".equals(args.getFirst())) {
                return null;
            }
            exec = ShellCommandSupport.bare(args.get(1).toLowerCase(Locale.ROOT));
            args = args.subList(2, args.size());
        }
        if ("pytest".equals(exec)) {
            return args;
        }
        if (PYTHON_EXECUTABLES.contains(exec) && args.size() >= 2
                && "-m".equals(args.getFirst()) && "pytest".equals(args.get(1))) {
            return args.subList(2, args.size());
        }
        return null;
    }

    private static boolean pytestSupersedes(List<String> passingArgs, List<String> failingArgs) {
        PytestScope passing = parsePytestScope(passingArgs);
        PytestScope failing = parsePytestScope(failingArgs);
        if (passing == null || failing == null || !passing.getExtraOptions().equals(failing.getExtraOptions())) {
            return false;
        }
        if (!passing.getKExpr().isEmpty() && !passing.getKExpr().equals(failing.getKExpr())) {
            return false;
        }
        if (!passing.getMExpr().isEmpty() && !passing.getMExpr().equals(failing.getMExpr())) {
            return false;
        }
        if (passing.getTargets().isEmpty()) {
            return true;
        }
        return !failing.getTargets().isEmpty() && failing.getTargets().stream()
                .allMatch(ft -> passing.getTargets().stream().anyMatch(pt -> pytestTargetCovers(pt, ft)));
    }

    private static PytestScope parsePytestScope(List<String> args) {
        List<String> targets = new ArrayList<>();
        Set<String> extra = new HashSet<>();
        String kExpr = "";
        String mExpr = "";
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            if ("--collect-only".equals(tok) || "--co".equals(tok)) {
                return null;
            }
            if (isPytestNoise(tok)) {
                continue;
            }
            if ("-k".equals(tok) || "-m".equals(tok)) {
                if (i + 1 >= args.size()) {
                    return null;
                }
                if ("-k".equals(tok)) {
                    kExpr = args.get(++i).strip();
                } else {
                    mExpr = args.get(++i).strip();
                }
            } else if (tok.startsWith("-k=")) {
                kExpr = tok.substring(3).strip();
            } else if (tok.startsWith("-m=")) {
                mExpr = tok.substring(3).strip();
            } else if (PYTEST_VALUE_FLAGS.contains(tok)) {
                if (i + 1 >= args.size()) {
                    return null;
                }
                String value = args.get(++i);
                if (!PYTEST_NOISE_VALUE_FLAGS.contains(tok)) {
                    extra.add(tok + "=" + value);
                }
            } else if (tok.startsWith("-")) {
                extra.add(tok);
            } else {
                targets.add(normalizePytestTarget(tok));
            }
        }
        return new PytestScope(List.copyOf(targets), kExpr, mExpr, Set.copyOf(extra));
    }

    private static boolean isPytestNoise(String tok) {
        return PYTEST_NOISE.contains(tok) || tok.startsWith("--tb=") || tok.startsWith("--maxfail=")
                || tok.startsWith("--durations=") || tok.startsWith("--color=");
    }

    private static String normalizePytestTarget(String raw) {
        int nodeSep = raw.indexOf("::");
        return nodeSep >= 0 ? VerificationScope.normalizeRelPath(raw.substring(0, nodeSep)) + raw.substring(nodeSep)
                : VerificationScope.normalizeRelPath(raw);
    }

    private static boolean pytestTargetCovers(String passTarget, String failTarget) {
        if (passTarget.equals(failTarget) || ".".equals(passTarget)) {
            return true;
        }
        return passTarget.contains("::") ? failTarget.startsWith(passTarget + "::")
                : failTarget.startsWith(passTarget + "/") || failTarget.startsWith(passTarget + "::");
    }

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

    private static GoScope parseGoScope(List<String> args) {
        if (args.isEmpty() || !"test".equals(args.getFirst())) {
            return null;
        }
        List<String> packages = new ArrayList<>();
        Set<String> extra = new HashSet<>();
        String runFilter = "";
        for (int i = 1; i < args.size(); i++) {
            String tok = args.get(i);
            if ("-list".equals(tok) || tok.startsWith("-list=") || "-c".equals(tok)) {
                return null;
            }
            if (GO_NOISE.contains(tok)) {
                continue;
            }
            if ("-run".equals(tok)) {
                if (i + 1 >= args.size()) {
                    return null;
                }
                runFilter = args.get(++i).strip();
            } else if (tok.startsWith("-run=")) {
                runFilter = tok.substring("-run=".length()).strip();
            } else if (GO_VALUE_FLAGS.contains(tok)) {
                if (i + 1 >= args.size()) {
                    return null;
                }
                String value = args.get(++i);
                if (!"-count".equals(tok) || !"1".equals(value)) {
                    extra.add(tok + "=" + value);
                }
            } else if (tok.startsWith("-")) {
                extra.add(tok);
            } else {
                packages.add(VerificationScope.normalizeRelPath(tok));
            }
        }
        if ("^$".equals(runFilter)) {
            return null;
        }
        if (packages.isEmpty()) {
            packages.add(".");
        }
        return new GoScope(List.copyOf(packages), runFilter, Set.copyOf(extra));
    }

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

    private static CargoScope parseCargoScope(List<String> args) {
        if (args.isEmpty() || !"test".equals(args.getFirst())) {
            return null;
        }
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
        if (sep >= 0 && !consumeCargoBinaryArgs(args.subList(sep + 1, args.size()), b.binaryArgs)) {
            return null;
        }
        return new CargoScope(b.workspaceAll, Set.copyOf(b.packages), b.filter,
                Set.copyOf(b.extraOptions), Set.copyOf(b.binaryArgs));
    }

    private static int consumeCargoToken(List<String> args, int i, int end, CargoBuilder b) {
        String tok = args.get(i);
        if ("--no-run".equals(tok) || "--list".equals(tok)) {
            return -1;
        }
        if (CARGO_NOISE.contains(tok) || tok.startsWith("--color=")) {
            return i;
        }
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

    private static int consumeCargoExtraOrFilter(List<String> args, int i, int end, String tok, CargoBuilder b) {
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
        if (!b.filter.isEmpty()) {
            return -1;
        }
        b.filter = tok.strip();
        return i;
    }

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
