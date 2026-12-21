package com.pilot.core.quality;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 非 JVM 工具链（Pytest / Go / Cargo）窄范围到宽范围验证覆盖判定，配合 {@link VerificationScope} 使用。
 */
final class NativeTestScope {
    private static final Set<String> PYTEST_NOISE = Set.of("-q", "--quiet", "-v", "-vv", "-vvv", "--verbose", "-s",
        "--capture=no", "-x", "--exitfirst", "--no-header", "--no-summary");
    private static final Set<String> PYTEST_NOISE_VALUE_FLAGS = Set.of("--tb", "--maxfail", "--durations", "--color");
    private static final Set<String> PYTEST_VALUE_FLAGS = Set.of("-c", "--rootdir", "-o", "--confcutdir", "--ignore",
        "--ignore-glob", "--deselect", "-n", "--junitxml", "--tb", "--maxfail", "--durations", "--color");
    private static final Set<String> GO_NOISE = Set.of("-v", "-failfast", "-count=1");
    private static final Set<String> GO_VALUE_FLAGS =
        Set.of("-tags", "-timeout", "-parallel", "-p", "-pkgdir", "-C", "-count", "-coverprofile", "-covermode");
    private static final Set<String> CARGO_NOISE = Set.of("-q", "--quiet", "-v", "-vv", "--verbose", "--no-fail-fast");
    private static final Set<String> CARGO_VALUE_FLAGS = Set.of("--features", "--manifest-path", "--target",
        "--target-dir", "--profile", "--test", "--bin", "--example", "--bench", "--color", "-j", "--jobs");
    private static final Set<String> CARGO_BIN_NOISE = Set.of("--nocapture", "--show-output");
    private static final Set<String> NODE_PKG_MANAGERS = Set.of("npm", "pnpm", "yarn", "bun");
    private static final Set<String> NODE_RUNNERS = Set.of("npx", "pnpx", "bunx");
    private static final Set<String> JS_TEST_TOOLS = Set.of("jest", "vitest", "mocha");
    private static final Set<String> JS_WATCH_OR_LIST =
        Set.of("--list", "--listtests", "--list-tests", "--watch", "-w", "--watchall");
    private static final Set<String> JS_NOISE = Set.of("--runinband", "--silent", "--verbose", "--bail",
        "--passwithnotests", "--no-cache", "--ci", "--run", "run", "--exit");
    private static final Set<String> JS_SELECTOR_FLAGS =
        Set.of("--prefix", "--dir", "--cwd", "-c", "--filter", "-f", "--workspace", "-w");

    private NativeTestScope() {
    }

    static boolean supersedes(VerificationScope.ParsedCommand passing, VerificationScope.ParsedCommand failing) {
        List<String> passPytest = unwrapPytestArgs(passing);
        List<String> failPytest = unwrapPytestArgs(failing);
        if (passPytest != null && failPytest != null) {
            return pytestSupersedes(passPytest, failPytest);
        }
        if ("go".equals(passing.executable()) && "go".equals(failing.executable())) {
            return goSupersedes(passing.args(), failing.args());
        }
        if ("cargo".equals(passing.executable()) && "cargo".equals(failing.executable())) {
            return cargoSupersedes(passing.args(), failing.args());
        }
        return nodeSupersedes(passing, failing);
    }

    /* ---------- Node / Jest / Vitest / Mocha ---------- */

    private record NodeScope(String projectSelector, String runner, boolean fullSuite, List<String> targets,
        String nameFilter) {
    }

    private static boolean nodeSupersedes(VerificationScope.ParsedCommand passing,
        VerificationScope.ParsedCommand failing) {
        NodeScope pass = parseNodeScope(passing);
        NodeScope fail = parseNodeScope(failing);
        if (pass == null || fail == null || !pass.projectSelector.equals(fail.projectSelector)) {
            return false;
        }
        if (pass.fullSuite) {
            return true;
        }
        if (fail.fullSuite || !pass.runner.equals(fail.runner)) {
            return false;
        }
        if (!pass.nameFilter.isEmpty() && !pass.nameFilter.equals(fail.nameFilter)) {
            return false;
        }
        if (pass.targets.isEmpty()) {
            return true;
        }
        return !fail.targets.isEmpty()
            && fail.targets.stream().allMatch(ft -> pass.targets.stream().anyMatch(pt -> nodeTargetCovers(pt, ft)));
    }

    private static NodeScope parseNodeScope(VerificationScope.ParsedCommand cmd) {
        String exec = cmd.executable();
        List<String> args = cmd.args();
        if ("node".equals(exec)) {
            return parseNodeBuiltinTest(args);
        }
        if (JS_TEST_TOOLS.contains(exec)) {
            return parseJsRunnerScope("", exec, args);
        }
        if (NODE_RUNNERS.contains(exec)) {
            if (args.isEmpty()) {
                return null;
            }
            String tool = VerificationCheck.bare(args.getFirst().toLowerCase(Locale.ROOT));
            return JS_TEST_TOOLS.contains(tool) ? parseJsRunnerScope("", tool, args.subList(1, args.size())) : null;
        }
        return NODE_PKG_MANAGERS.contains(exec) && !args.isEmpty() ? parsePackageManagerNodeScope(args) : null;
    }

    private static NodeScope parsePackageManagerNodeScope(List<String> args) {
        String[] projectHolder = {""};
        int idx = consumePackageManagerPrefix(args, projectHolder);
        if (idx >= args.size()) {
            return null;
        }
        String project = projectHolder[0];
        List<String> rest = args.subList(idx, args.size());
        String first = rest.getFirst().toLowerCase(Locale.ROOT);
        if ("exec".equals(first) && rest.size() >= 2) {
            String tool = VerificationCheck.bare(rest.get(1).toLowerCase(Locale.ROOT));
            return JS_TEST_TOOLS.contains(tool) ? parseJsRunnerScope(project, tool, rest.subList(2, rest.size()))
                : null;
        }
        if (JS_TEST_TOOLS.contains(first)) {
            return parseJsRunnerScope(project, first, rest.subList(1, rest.size()));
        }
        int scriptIdx = "run".equals(first) ? 1 : 0;
        if (scriptIdx >= rest.size() || !"test".equals(rest.get(scriptIdx).toLowerCase(Locale.ROOT))) {
            return null;
        }
        NodeScope parsed = parseJsRunnerScope(project, "pkg-test", rest.subList(scriptIdx + 1, rest.size()));
        if (parsed == null) {
            return null;
        }
        boolean isFull = parsed.targets.isEmpty() && parsed.nameFilter.isEmpty();
        return new NodeScope(project, isFull ? "pkg-test" : parsed.runner, isFull, parsed.targets, parsed.nameFilter);
    }

    private static int consumePackageManagerPrefix(List<String> args, String[] projectHolder) {
        int idx = 0;
        while (idx < args.size()) {
            String tok = args.get(idx);
            String lower = tok.toLowerCase(Locale.ROOT);
            if (JS_SELECTOR_FLAGS.contains(lower) && idx + 1 < args.size()) {
                projectHolder[0] = args.get(idx + 1).strip();
                idx += 2;
            } else if (isEqualsSelectorFlag(lower)) {
                projectHolder[0] = tok.substring(tok.indexOf('=') + 1).strip();
                idx++;
            } else if ("-s".equals(lower) || "--silent".equals(lower) || "--if-present".equals(lower)) {
                idx++;
            } else {
                break;
            }
        }
        return idx;
    }

    private static boolean isEqualsSelectorFlag(String lower) {
        return lower.startsWith("--prefix=") || lower.startsWith("--filter=") || lower.startsWith("--workspace=")
            || lower.startsWith("--dir=") || lower.startsWith("--cwd=");
    }

    private static NodeScope parseNodeBuiltinTest(List<String> args) {
        if (!args.contains("--test")) {
            return null;
        }
        List<String> targets = new ArrayList<>();
        String nameFilter = "";
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            if ("--test".equals(tok) || "--".equals(tok)) {
                continue;
            }
            if ("--test-name-pattern".equals(tok)) {
                if (i + 1 >= args.size()) {
                    return null;
                }
                nameFilter = args.get(++i).strip();
            } else if (tok.startsWith("--test-name-pattern=")) {
                nameFilter = tok.substring("--test-name-pattern=".length()).strip();
            } else if (!tok.startsWith("-")) {
                targets.add(VerificationScope.normalizeRelPath(tok));
            }
        }
        return new NodeScope("", "node-test", false, List.copyOf(targets), nameFilter);
    }

    private static NodeScope parseJsRunnerScope(String project, String runner, List<String> args) {
        List<String> targets = new ArrayList<>();
        String nameFilter = "";
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            String lower = tok.toLowerCase(Locale.ROOT);
            if ("--".equals(tok) || JS_NOISE.contains(lower)) {
                continue;
            }
            if (JS_WATCH_OR_LIST.contains(lower) || ("vitest".equals(runner) && "list".equals(lower))) {
                return null;
            }
            if ("-t".equals(tok) || "--testNamePattern".equals(tok) || "--grep".equals(tok) || "-g".equals(tok)) {
                if (i + 1 >= args.size()) {
                    return null;
                }
                nameFilter = args.get(++i).strip();
            } else if (tok.startsWith("--testNamePattern=") || tok.startsWith("--grep=")) {
                nameFilter = tok.substring(tok.indexOf('=') + 1).strip();
            } else if (Set.of("-c", "--config", "--reporter", "--testPathPattern", "--maxWorkers").contains(tok)
                && i + 1 < args.size()) {
                if ("--testPathPattern".equals(tok)) {
                    targets.add(args.get(++i).strip());
                } else {
                    i++;
                }
            } else if (!tok.startsWith("-")) {
                targets.add(VerificationScope.normalizeRelPath(tok));
            }
        }
        return new NodeScope(project, runner, false, List.copyOf(targets), nameFilter);
    }

    private static boolean nodeTargetCovers(String passTarget, String failTarget) {
        return passTarget.equals(failTarget) || ".".equals(passTarget) || failTarget.startsWith(passTarget + "/");
    }

    /* ---------- Pytest ---------- */

    private static List<String> unwrapPytestArgs(VerificationScope.ParsedCommand cmd) {
        String exec = cmd.executable();
        List<String> args = cmd.args();
        if (Set.of("uv", "poetry", "pipenv").contains(exec)) {
            if (args.size() < 2 || !"run".equals(args.getFirst())) {
                return null;
            }
            exec = VerificationCheck.bare(args.get(1).toLowerCase(Locale.ROOT));
            args = args.subList(2, args.size());
        }
        if ("pytest".equals(exec)) {
            return args;
        }
        if (Set.of("python", "python3").contains(exec) && args.size() >= 2 && "-m".equals(args.getFirst())
            && "pytest".equals(args.get(1))) {
            return args.subList(2, args.size());
        }
        return null;
    }

    private record PytestScope(List<String> targets, String kExpr, String mExpr, Set<String> extraOptions) {
    }

    private static boolean pytestSupersedes(List<String> passingArgs, List<String> failingArgs) {
        PytestScope passing = parsePytestScope(passingArgs);
        PytestScope failing = parsePytestScope(failingArgs);
        if (passing == null || failing == null || !passing.extraOptions.equals(failing.extraOptions)) {
            return false;
        }
        if (!passing.kExpr.isEmpty() && !passing.kExpr.equals(failing.kExpr)) {
            return false;
        }
        if (!passing.mExpr.isEmpty() && !passing.mExpr.equals(failing.mExpr)) {
            return false;
        }
        if (passing.targets.isEmpty()) {
            return true;
        }
        return !failing.targets.isEmpty() && failing.targets.stream()
            .allMatch(ft -> passing.targets.stream().anyMatch(pt -> pytestTargetCovers(pt, ft)));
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

    /* ---------- Go ---------- */

    private record GoScope(List<String> packages, String runFilter, Set<String> extraOptions) {
    }

    private static boolean goSupersedes(List<String> passingArgs, List<String> failingArgs) {
        GoScope passing = parseGoScope(passingArgs);
        GoScope failing = parseGoScope(failingArgs);
        if (passing == null || failing == null || !passing.extraOptions.equals(failing.extraOptions)) {
            return false;
        }
        if (!passing.runFilter.isEmpty() && !passing.runFilter.equals(failing.runFilter)) {
            return false;
        }
        return failing.packages.stream()
            .allMatch(fp -> passing.packages.stream().anyMatch(pp -> goPackageCovers(pp, fp)));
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

    /* ---------- Cargo ---------- */

    private record CargoScope(boolean workspaceAll, Set<String> packages, String filter, Set<String> extraOptions,
        Set<String> binaryArgs) {
    }

    private static final class CargoBuilder {
        boolean workspaceAll;
        final Set<String> packages = new HashSet<>();
        final Set<String> extraOptions = new HashSet<>();
        final Set<String> binaryArgs = new HashSet<>();
        String filter = "";
    }

    private static boolean cargoSupersedes(List<String> passingArgs, List<String> failingArgs) {
        CargoScope passing = parseCargoScope(passingArgs);
        CargoScope failing = parseCargoScope(failingArgs);
        if (passing == null || failing == null || !passing.extraOptions.equals(failing.extraOptions)
            || !passing.binaryArgs.equals(failing.binaryArgs)) {
            return false;
        }
        boolean packagesCovered = passing.workspaceAll || (passing.packages.isEmpty() && !failing.workspaceAll)
            || (!failing.packages.isEmpty() && passing.packages.containsAll(failing.packages));
        return packagesCovered && (passing.filter.isEmpty() || passing.filter.equals(failing.filter)
            || failing.filter.startsWith(passing.filter + "::"));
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
        return new CargoScope(b.workspaceAll, Set.copyOf(b.packages), b.filter, Set.copyOf(b.extraOptions),
            Set.copyOf(b.binaryArgs));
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
}
