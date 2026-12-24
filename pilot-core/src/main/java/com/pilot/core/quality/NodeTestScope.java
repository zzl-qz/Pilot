package com.pilot.core.quality;

import com.pilot.core.quality.VerificationScope.ParsedCommand;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Node / Jest / Vitest / Mocha 验证命令窄范围到宽范围覆盖判定工具，配合 {@link NativeTestScope} 使用
 */
final class NodeTestScope {

    private static final Set<String> NODE_PKG_MANAGERS = Set.of("npm", "pnpm", "yarn", "bun"); // JS 包管理器
    private static final Set<String> NODE_RUNNERS = Set.of("npx", "pnpx", "bunx"); // JS 临时执行器
    private static final Set<String> JS_TEST_TOOLS = Set.of("jest", "vitest", "mocha"); // JS 测试工具
    private static final Set<String> JS_WATCH_OR_LIST = Set.of(
            "--list", "--listtests", "--list-tests", "--watch", "-w", "--watchall"); // 监听或仅列举参数
    private static final Set<String> JS_NOISE = Set.of(
            "--runinband", "--silent", "--verbose", "--bail", "--passwithnotests",
            "--no-cache", "--ci", "--run", "run", "--exit"); // 不改变测试范围的 JS 标志
    private static final Set<String> JS_SELECTOR_FLAGS = Set.of(
            "--prefix", "--dir", "--cwd", "-c", "--filter", "-f", "--workspace", "-w"); // 包管理器工作区选择参数
    private static final Set<String> JS_RUNNER_VALUE_FLAGS = Set.of(
            "-c", "--config", "--reporter", "--testPathPattern", "--maxWorkers"); // JS 运行器带值选项

    private NodeTestScope() {
    }

    /** 判断通过的 JS/Node 测试命令是否覆盖失败命令（工作区选择器、运行器、用例过滤和目标路径都需兼容） */
    static boolean supersedes(ParsedCommand passing, ParsedCommand failing) {
        NodeScope pass = parseNodeScope(passing);
        NodeScope fail = parseNodeScope(failing);
        if (pass == null || fail == null || !pass.getProjectSelector().equals(fail.getProjectSelector())) {
            return false;
        }

        // 同工作区下跑通全量 npm/pnpm/yarn test 直接覆盖该工作区之前的单测失败
        if (pass.isFullSuite()) {
            return true;
        }

        // 局部运行之间必须同一测试运行器且名称过滤不缩窄，最后按目录/文件前缀核对目标覆盖
        if (fail.isFullSuite() || !pass.getRunner().equals(fail.getRunner())) {
            return false;
        }
        if (!pass.getNameFilter().isEmpty() && !pass.getNameFilter().equals(fail.getNameFilter())) {
            return false;
        }
        if (pass.getTargets().isEmpty()) {
            return true;
        }
        return !fail.getTargets().isEmpty() && fail.getTargets().stream()
                .allMatch(ft -> pass.getTargets().stream().anyMatch(pt -> nodeTargetCovers(pt, ft)));
    }

    /** 按可执行入口分发解析：node --test / 直接调用 jest|vitest|mocha / npx 等运行器 / 包管理器 */
    private static NodeScope parseNodeScope(ParsedCommand cmd) {
        String exec = cmd.getExecutable();
        List<String> args = cmd.getArgs();
        if ("node".equals(exec)) {
            return parseNodeBuiltinTest(args);
        }
        if (JS_TEST_TOOLS.contains(exec)) {
            return parseJsRunnerScope("", exec, args);
        }
        if (NODE_RUNNERS.contains(exec)) return parseNodeRunnerScope(args);
        return NODE_PKG_MANAGERS.contains(exec) && !args.isEmpty() ? parsePackageManagerNodeScope(args) : null;
    }

    /** 解析 npx/pnpx/bunx 后紧跟的 JS 测试工具参数 */
    private static NodeScope parseNodeRunnerScope(List<String> args) {
        if (args.isEmpty()) return null;
        String tool = ShellCommandSupport.bare(args.getFirst().toLowerCase(Locale.ROOT));
        return JS_TEST_TOOLS.contains(tool) ? parseJsRunnerScope("", tool, args.subList(1, args.size())) : null;
    }

    /** 解析 npm/pnpm/yarn/bun 命令：先剥工作区选择器，再区分 exec/直接工具名/run test */
    private static NodeScope parsePackageManagerNodeScope(List<String> args) {
        // 先吃掉 --prefix / --filter / --workspace 等前缀，确定它跑在哪个子包
        String[] projectHolder = {""};
        int idx = consumePackageManagerPrefix(args, projectHolder);
        if (idx >= args.size()) {
            return null;
        }

        // 优先识别 `pnpm exec vitest ...` 或 `yarn jest ...` 这种显式测试运行器
        String project = projectHolder[0];
        List<String> rest = args.subList(idx, args.size());
        String first = rest.getFirst().toLowerCase(Locale.ROOT);
        if ("exec".equals(first) && rest.size() >= 2) {
            String tool = ShellCommandSupport.bare(rest.get(1).toLowerCase(Locale.ROOT));
            return JS_TEST_TOOLS.contains(tool)
                    ? parseJsRunnerScope(project, tool, rest.subList(2, rest.size())) : null;
        }
        if (JS_TEST_TOOLS.contains(first)) {
            return parseJsRunnerScope(project, first, rest.subList(1, rest.size()));
        }

        // 兜底识别 `npm [run] test`，既没传目标文件也没传用例名过滤时才认定为全量套件
        int scriptIdx = "run".equals(first) ? 1 : 0;
        if (scriptIdx >= rest.size() || !"test".equals(rest.get(scriptIdx).toLowerCase(Locale.ROOT))) {
            return null;
        }
        NodeScope parsed = parseJsRunnerScope(project, "pkg-test", rest.subList(scriptIdx + 1, rest.size()));
        if (parsed == null) {
            return null;
        }
        boolean isFull = parsed.getTargets().isEmpty() && parsed.getNameFilter().isEmpty();
        return new NodeScope(project, isFull ? "pkg-test" : parsed.getRunner(), isFull,
                parsed.getTargets(), parsed.getNameFilter());
    }

    /** 消费包管理器前置选项，把工作区选择器存进 projectHolder 并返回子命令起始下标 */
    private static int consumePackageManagerPrefix(List<String> args, String[] projectHolder) {
        int idx = 0;

        // 连续吃掉 --prefix/--filter/--workspace 和静默开关，直到碰到真正的子命令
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

    /** 判断是否为 `flag=value` 形式的包管理器目录/工作区选择器 */
    private static boolean isEqualsSelectorFlag(String lower) {
        return lower.startsWith("--prefix=") || lower.startsWith("--filter=") || lower.startsWith("--workspace=")
                || lower.startsWith("--dir=") || lower.startsWith("--cwd=");
    }

    /** 解析 Node 内置 `node --test` 的文件路径与 --test-name-pattern 过滤条件 */
    private static NodeScope parseNodeBuiltinTest(List<String> args) {
        if (!args.contains("--test")) {
            return null;
        }

        // 收集 --test-name-pattern 过滤器和位置测试文件路径
        List<String> targets = new ArrayList<>();
        String nameFilter = "";
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            if ("--test".equals(tok) || "--".equals(tok)) continue;
            if ("--test-name-pattern".equals(tok) && i + 1 >= args.size()) return null;
            if ("--test-name-pattern".equals(tok)) nameFilter = args.get(++i).strip();
            else if (tok.startsWith("--test-name-pattern=")) {
                nameFilter = tok.substring("--test-name-pattern=".length()).strip();
            } else if (!tok.startsWith("-")) {
                targets.add(VerificationScope.normalizeRelPath(tok));
            }
        }
        return new NodeScope("", "node-test", false, List.copyOf(targets), nameFilter);
    }

    /** 解析 jest/vitest/mocha 参数：遇到 watch 或 list 直接拒认，抽取出用例名过滤和路径目标 */
    private static NodeScope parseJsRunnerScope(String project, String runner, List<String> args) {
        List<String> targets = new ArrayList<>();
        String nameFilter = "";

        // 顺序扫一遍参数：监听/列举模式不算一次确定性验证直接返回 null，其余提取过滤名与路径
        for (int i = 0; i < args.size(); i++) {
            String tok = args.get(i);
            String lower = tok.toLowerCase(Locale.ROOT);
            if ("--".equals(tok) || JS_NOISE.contains(lower)) continue;
            if (JS_WATCH_OR_LIST.contains(lower) || ("vitest".equals(runner) && "list".equals(lower))) return null;
            boolean isNameFlag = "-t".equals(tok) || "--testNamePattern".equals(tok)
                    || "--grep".equals(tok) || "-g".equals(tok);
            if (isNameFlag && i + 1 >= args.size()) return null;
            if (isNameFlag) nameFilter = args.get(++i).strip();
            else if (tok.startsWith("--testNamePattern=") || tok.startsWith("--grep=")) {
                nameFilter = tok.substring(tok.indexOf('=') + 1).strip();
            } else if ("--testPathPattern".equals(tok) && i + 1 < args.size()) {
                targets.add(args.get(++i).strip());
            } else if (JS_RUNNER_VALUE_FLAGS.contains(tok) && i + 1 < args.size()) {
                i++;
            } else if (!tok.startsWith("-")) {
                targets.add(VerificationScope.normalizeRelPath(tok));
            }
        }
        return new NodeScope(project, runner, false, List.copyOf(targets), nameFilter);
    }

    /** 判断通过的测试目录或文件目标是否包含失败目标 */
    private static boolean nodeTargetCovers(String passTarget, String failTarget) {
        return passTarget.equals(failTarget) || ".".equals(passTarget) || failTarget.startsWith(passTarget + "/");
    }

    @Getter
    private static class NodeScope {

        private final String projectSelector; // 工作区或目录选择器
        private final String runner; // 测试运行器标识
        private final boolean fullSuite; // 是否为全量 pkg-test 套件
        private final List<String> targets; // 指定测试文件或目录列表
        private final String nameFilter; // 用例名称过滤表达式

        NodeScope(String projectSelector, String runner, boolean fullSuite, List<String> targets, String nameFilter) {
            this.projectSelector = projectSelector;
            this.runner = runner;
            this.fullSuite = fullSuite;
            this.targets = targets;
            this.nameFilter = nameFilter;
        }
    }
}
