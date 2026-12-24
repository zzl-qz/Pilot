package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

import lombok.Getter;

/**
 * 纯 Java 回退命令链逐段安全校验器：
 * 负责剥离前置 cd、校验内联 cd/xargs、逐段策略与作用域判定及 stdout/stdin/stderr 重定向路径校验
 */
final class RunCommandSegmentValidator {

    private static final int MAX_TOKENS = 512; // 单段命令允许的最大参数个数
    private static final Set<String> DYNAMIC_EVAL_COMMANDS = Set.of("eval", "source", ".");
    private static final Set<String> DELETE_COMMANDS = Set.of("rm", "rmdir", "del", "erase", "unlink");

    @Getter
    static class LeadingCdResult {

        private final Path workdir; // 剥离前置 cd 后的工作目录
        private final String error; // 校验失败原因（成功时为 null）

        LeadingCdResult(Path workdir, String error) {
            this.workdir = workdir;
            this.error = error;
        }
    }

    @Getter
    static class FallbackCheckSummary {

        private final List<SegmentCheck> checks; // 各命令段校验结果
        private final List<Path> segmentWorkdirs; // 各段生效的工作目录快照
        private final boolean readOnly; // 整条命令链是否只读
        private final boolean trackChanges; // 是否需要追踪工作区文件变更
        private final String hostInstallReason; // 命中的宿主机安装出沙箱原因
        private final String confirmReason; // 命中的高危确认原因
        private final boolean redirected; // 是否包含任意重定向
        private final String error; // 校验失败错误（成功时为 null）

        FallbackCheckSummary(List<SegmentCheck> checks, List<Path> segmentWorkdirs, boolean readOnly,
            boolean trackChanges, String hostInstallReason, String confirmReason, boolean redirected, String error) {
            this.checks = checks;
            this.segmentWorkdirs = segmentWorkdirs;
            this.readOnly = readOnly;
            this.trackChanges = trackChanges;
            this.hostInstallReason = hostInstallReason;
            this.confirmReason = confirmReason;
            this.redirected = redirected;
            this.error = error;
        }
    }

    @Getter
    static class SegmentCheck {

        private final List<String> tokens; // 规范化后的原始段参数
        private final List<String> effectiveTokens; // 拆壳后的实际命令参数
        private final Map<String, String> env; // 命令前缀环境变量
        private final boolean readOnly; // 当前段是否只读
        private final boolean trackChanges; // 当前段是否需要追踪文件变更
        private final Path redirect; // stdout 重定向目标文件
        private final boolean append; // stdout 是否追加写入
        private final Path inputRedirect; // stdin 输入重定向源文件
        private final Path stderrRedirect; // stderr 重定向目标文件
        private final boolean stderrAppend; // stderr 是否追加写入
        private final Path cdTarget; // 非首段 cd 解析后的目录
        private final String hostInstallReason; // 宿主机安装出沙箱原因
        private final String confirmReason; // 高危二次确认原因
        private final String error; // 校验失败错误

        // 保存单段静态校验的全部产出，供后续拼脚本和聚合只读/变更追踪标记
        SegmentCheck(List<String> tokens, List<String> effectiveTokens, Map<String, String> env, boolean readOnly,
            boolean trackChanges, Path redirect, boolean append, Path inputRedirect, Path stderrRedirect,
            boolean stderrAppend, Path cdTarget, String hostInstallReason, String confirmReason, String error) {
            // 保留原命令，同时记下去掉包装命令后的参数，后面检查实际要执行的程序。
            this.tokens = tokens;
            this.effectiveTokens = effectiveTokens;
            this.env = env;
            this.readOnly = readOnly;
            this.trackChanges = trackChanges;
            this.redirect = redirect;
            this.append = append;
            this.inputRedirect = inputRedirect;
            this.stderrRedirect = stderrRedirect;
            this.stderrAppend = stderrAppend;
            this.cdTarget = cdTarget;
            this.hostInstallReason = hostInstallReason;
            this.confirmReason = confirmReason;
            this.error = error;
        }

        static SegmentCheck error(String message) {
            return new SegmentCheck(List.of(), List.of(), Map.of(), false, false, null, false, null, null, false, null,
                null, null, message);
        }
    }

    @Getter
    private static class ResolvedRedirect {

        private final Path path; // 解析后的重定向文件路径
        private final boolean tracksChanges; // 是否需要开启工作区变更追踪
        private final String error; // 校验失败原因（成功时为 null）

        private ResolvedRedirect(Path path, boolean tracksChanges, String error) {
            this.path = path;
            this.tracksChanges = tracksChanges;
            this.error = error;
        }
    }

    private RunCommandSegmentValidator() {
    }

    // 剥掉开头连续的 "cd 目录 &&"，直接折算成启动 workdir，顺手拦住越出工作区或不存在的目录
    static LeadingCdResult stripLeadingCd(PathValidator paths, List<CommandChain.Segment> segments,
        List<String> operators, Path workdir) {
        Path current = workdir;
        // 开头可能连续切换好几次目录，每一步都以上一次的结果为准。
        while (!segments.isEmpty() && "cd".equals(segments.getFirst().tokens().getFirst())) {
            List<String> cd = segments.getFirst().tokens();
            int targetIdx = ShellAstPolicyEvaluator.extractCdTargetIndex(cd);
            if (segments.size() == 1 || targetIdx < 0
                || !("&&".equals(operators.getFirst()) || ";".equals(operators.getFirst()))) {
                return new LeadingCdResult(current,
                    "ERROR: cd 只能写成命令开头的 \"cd 目录 && 命令\"；目录不会保留到下一次调用，请改用 workdir 参数");
            }
            // 逐段检查路径，不能中途走出工作区，最后再切回来。
            String cdTarget = cd.get(targetIdx);
            try {
                current = paths.resolve(current.resolve(cdTarget).toString());
            } catch (RuntimeException e) {
                return new LeadingCdResult(current, "ERROR: cd 目标无效：" + e.getMessage());
            }
            if (!Files.isDirectory(current)) {
                return new LeadingCdResult(current, "ERROR: cd 目标不是现有目录：" + cdTarget);
            }
            segments.removeFirst();
            operators.removeFirst();
        }
        return new LeadingCdResult(current, null);
    }

    // 逐段校验整条命令链，同步推进内联 cd 改变的工作目录，最后汇总只读/追踪/确认/重定向标记
    static FallbackCheckSummary checkFallbackSegments(PathValidator paths, List<CommandChain.Segment> segments,
        List<String> operators, Path workdir, boolean enforceScope) {
        List<SegmentCheck> checks = new ArrayList<>(segments.size());
        List<List<String>> effectiveSegments = new ArrayList<>(segments.size());
        List<Path> segmentWorkdirs = new ArrayList<>(segments.size());
        boolean readOnly = true;
        boolean trackChanges = false;
        String hostInstallReason = null;
        String firstConfirm = null;
        Path activeWorkdir = workdir;

        // 顺序不能乱：内联 cd 会改后续段的工作目录，xargs 校验也要看前面已通过的段
        for (int idx = 0; idx < segments.size(); idx++) {
            CommandChain.Segment segment = segments.get(idx);
            SegmentCheck check;
            if (isStandaloneCdSegment(segment)) {
                check = checkInlineCdSegment(paths, segment, idx, segments.size(), operators, activeWorkdir);
            } else {
                String xargsErr = checkFallbackXargs(paths, segment, activeWorkdir, effectiveSegments);
                check = xargsErr != null ? SegmentCheck.error(xargsErr)
                    : checkSegment(paths, segment, activeWorkdir, enforceScope);
            }
            if (check.getError() != null) {
                return new FallbackCheckSummary(List.of(), List.of(), false, false, null, null, false,
                    "ERROR: " + check.getError());
            }
            if (check.getCdTarget() != null) {
                activeWorkdir = check.getCdTarget();
            }
            checks.add(check);
            effectiveSegments.add(check.getEffectiveTokens());
            segmentWorkdirs.add(activeWorkdir);
            readOnly &= check.isReadOnly();
            trackChanges |= check.isTrackChanges();
            hostInstallReason = hostInstallReason != null ? hostInstallReason : check.getHostInstallReason();
            firstConfirm = firstConfirm != null ? firstConfirm : check.getConfirmReason();
        }

        // 单段都没撞确认项时，再做整链跨段组合风险检查（比如 curl | sh 这类拼接）
        String confirmReason =
            firstConfirm != null ? firstConfirm : CommandRiskGuard.confirmChainReason(effectiveSegments);
        readOnly &= confirmReason == null;
        boolean redirected = checks.stream()
            .anyMatch(c -> c.getRedirect() != null || c.getInputRedirect() != null || c.getStderrRedirect() != null)
            || segments.stream().anyMatch(s -> RunCommandScriptBuilder.isNullDeviceRedirect(s.redirectTo())
                || RunCommandScriptBuilder.isNullDeviceRedirect(s.redirectFrom()));
        return new FallbackCheckSummary(checks, segmentWorkdirs, readOnly, trackChanges, hostInstallReason,
            confirmReason, redirected, null);
    }

    /**
     * 单个命令段的全部静态校验，通过后返回规范化参数与只读/变更追踪属性
     */
    static SegmentCheck checkSegment(PathValidator paths, CommandChain.Segment segment, Path workdir,
        boolean enforceScope) {
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(segment.tokens());
        if (prefix.error() != null) {
            return SegmentCheck.error(prefix.error());
        }
        List<String> tokens = prefix.tokens();
        if (tokens.size() > MAX_TOKENS) {
            return SegmentCheck.error("参数过多（上限 " + MAX_TOKENS + " 个）");
        }
        String assignError = checkEnvAssignmentPrefix(tokens);
        if (assignError != null) return SegmentCheck.error(assignError);
        String executable = CommandPolicy.leaf(tokens.get(0));
        if (executable.indexOf('(') >= 0 || executable.indexOf(')') >= 0) {
            return SegmentCheck.error("不支持括号，它会被当成子 shell");
        }
        boolean hasSeparator = tokens.get(0).indexOf('/') >= 0 || tokens.get(0).indexOf('\\') >= 0;
        boolean wrapper = "mvnw".equals(executable) || "gradlew".equals(executable);
        if (wrapper || (!hasSeparator && !executable.equals(tokens.get(0)))) {
            tokens = new ArrayList<>(tokens);
            tokens.set(0, executable);
        }

        // 1. 拆解 env/nice 等包装器并解析生效工作目录
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(tokens);
        if (unwrapped.error() != null) {
            return SegmentCheck.error(unwrapped.error());
        }
        CommandPolicy.ChdirResolution chdir =
            CommandPolicy.resolveEnvChdirs(unwrapped.chdirs(), workdir, paths, Map.of());
        if (chdir.error() != null) {
            return SegmentCheck.error(chdir.error());
        }
        Path effectiveWorkdir = chdir.workdir();
        List<String> effectiveTokens = unwrapped.tokens().isEmpty() ? tokens : unwrapped.tokens();
        String effectiveExecutable = CommandPolicy.leaf(effectiveTokens.getFirst());
        if (DYNAMIC_EVAL_COMMANDS.contains(effectiveExecutable)) {
            return SegmentCheck.error("禁止通过 " + effectiveExecutable + " 动态求值或加载脚本");
        }

        // 2. 校验安全红线、自保护、敏感重定向与确认/禁用策略
        String stdinText = segment.stdinText();
        String blocked = CommandPolicy.blocked(effectiveTokens, effectiveWorkdir, paths, stdinText);
        if (blocked != null) {
            return SegmentCheck.error(blocked);
        }
        String selfProtection = SelfProtection.check(effectiveTokens, stdinText);
        if (selfProtection != null) {
            return SegmentCheck.error(selfProtection);
        }
        String hostInstallReason = CommandPolicy.hostInstallEscalationReason(effectiveTokens);
        String confirmReason = resolveConfirmReason(effectiveTokens, stdinText, segment);
        String forbidden = confirmReason == null ? CommandPolicy.forbidden(effectiveTokens) : null;
        if (forbidden != null) return SegmentCheck.error(forbidden);

        // 3. 校验子代理作用域、包管理器目录参数与参数边界
        AgentScope scope = enforceScope ? paths.scope() : null;
        String scopeError = checkScopeAndArgs(paths, scope, tokens, effectiveTokens, effectiveWorkdir, segment);
        if (scopeError != null) {
            return SegmentCheck.error(scopeError);
        }

        // 4. 判定变更追踪与 git/文件写权限边界
        boolean trackChanges = !(tokens.size() == 2 && CommandPolicy.INSPECTION_FLAGS.contains(tokens.get(1))
            && CommandPolicy.isSafeInspectionFlagCall(tokens.getFirst(), executable, tokens.get(1)));
        if (CommandPolicy.INSPECTION.contains(executable) || "curl".equals(executable)) {
            trackChanges = false;
        }
        if ("git".equals(effectiveExecutable) && isGitReadOnlySubcommand(effectiveTokens)) {
            trackChanges = false;
        } else if ("git".equals(effectiveExecutable)) {
            String gitError = checkGitWriteSegment(effectiveTokens, scope, effectiveWorkdir, paths);
            if (gitError != null) return SegmentCheck.error(gitError);
        }
        if (scope != null && !scope.writable() && (CommandPolicy.FILE_MUTATORS.contains(effectiveExecutable)
            || DELETE_COMMANDS.contains(effectiveExecutable))) {
            return SegmentCheck.error("只读任务不允许 " + effectiveExecutable + "，改动请通过沙箱写工具提交");
        }

        // 5. 解析并校验 stdout/stdin/stderr 重定向路径
        return finalizeSegmentRedirects(paths, segment, workdir, tokens, effectiveTokens, prefix.env(), trackChanges,
            hostInstallReason, confirmReason);
    }

    private static boolean isStandaloneCdSegment(CommandChain.Segment segment) {
        return !segment.tokens().isEmpty() && "cd".equals(segment.tokens().getFirst());
    }

    // 校验命令链中间的 cd 段：禁管道、禁放末尾、禁切出工作区或指到普通文件
    private static SegmentCheck checkInlineCdSegment(PathValidator paths, CommandChain.Segment segment, int index,
        int totalSegments, List<String> operators, Path activeWorkdir) {
        List<String> tokens = segment.tokens();
        // cd 只影响本次调用后面的命令，单独放在末尾或接到管道里都不能按预期切换目录。
        int targetIdx = ShellAstPolicyEvaluator.extractCdTargetIndex(tokens);
        if (targetIdx < 0 || segment.redirectTo() != null || segment.redirectFrom() != null
            || segment.stderrRedirectTo() != null) {
            return SegmentCheck.error("cd 必须写成 \"cd 目录\"，不能带重定向或多余参数");
        }
        if ((index > 0 && "|".equals(operators.get(index - 1)))
            || (index < operators.size() && "|".equals(operators.get(index)))) {
            return SegmentCheck.error("cd 不能与管道 | 混用，请改用 && 或 ; 连接");
        }
        if (index == totalSegments - 1) {
            return SegmentCheck.error("cd 不能放在命令末尾；目录不会保留到下一次调用");
        }
        // 减号和波浪号会让 shell 自己选目录，无法在执行前确认目的地。
        String rawTarget = tokens.get(targetIdx);
        if (rawTarget.isBlank() || "-".equals(rawTarget) || rawTarget.startsWith("~")) {
            return SegmentCheck.error("cd 目标必须在工作区内：" + rawTarget);
        }
        Path resolved;
        try {
            resolved = paths.resolve(activeWorkdir.resolve(rawTarget).toString());
        } catch (RuntimeException e) {
            return SegmentCheck.error("cd 目标无效：" + e.getMessage());
        }
        if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
            return SegmentCheck.error("cd 目标不是目录：" + rawTarget);
        }
        return new SegmentCheck(tokens, tokens, Map.of(), true, false, null, false, null, null, false, resolved, null,
            null, null);
    }

    // 回退路径下提前拆壳检查 xargs，结合上游管道输出判断会不会拼出高危命令
    private static String checkFallbackXargs(PathValidator paths, CommandChain.Segment segment, Path workdir,
        List<List<String>> priorSegments) {
        // 即使前面有环境变量、env 或 nice，也得找到真正执行的 xargs。
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(segment.tokens());
        if (prefix.error() != null || prefix.tokens().isEmpty()) {
            return null;
        }
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(prefix.tokens());
        if (unwrapped.error() != null) {
            return unwrapped.error();
        }
        CommandPolicy.ChdirResolution chdir =
            CommandPolicy.resolveEnvChdirs(unwrapped.chdirs(), workdir, paths, Map.of());
        if (chdir.error() != null) {
            return chdir.error();
        }
        return CommandPolicy.checkXargs(unwrapped, chdir.workdir(), paths, priorSegments);
    }

    // 汇总本段是否需要人工二次确认：先看命令本身风险，再看三个重定向有没有碰敏感凭据文件
    private static String resolveConfirmReason(List<String> effectiveTokens, String stdinText,
        CommandChain.Segment segment) {
        // 命令本身无需确认时，还要看重定向会读写哪些文件。
        String confirmReason = CommandPolicy.confirmReason(effectiveTokens, stdinText);
        if (confirmReason == null && segment.redirectTo() != null
            && SensitiveFileGuard.isSensitivePath(segment.redirectTo())) {
            confirmReason = "高危命令需二次确认：重定向输出目标属于疑似敏感凭据或密钥文件（" + segment.redirectTo() + "）";
        }
        if (confirmReason == null && segment.redirectFrom() != null
            && SensitiveFileGuard.isSensitivePath(segment.redirectFrom())) {
            confirmReason = "高危命令需二次确认：输入重定向源文件属于疑似敏感凭据或密钥文件（" + segment.redirectFrom() + "）";
        }
        if (confirmReason == null && segment.stderrRedirectTo() != null
            && SensitiveFileGuard.isSensitivePath(segment.stderrRedirectTo())) {
            confirmReason = "高危命令需二次确认：标准错误重定向目标属于疑似敏感凭据或密钥文件（" + segment.stderrRedirectTo() + "）";
        }
        return confirmReason;
    }

    // 校验子代理读写作用域（禁只读任务重定向写文件）、包管理器目标目录和通用参数安全边界
    private static String checkScopeAndArgs(PathValidator paths, AgentScope scope, List<String> tokens,
        List<String> effectiveTokens, Path effectiveWorkdir, CommandChain.Segment segment) {
        // 只读时允许把输出丢进空设备，不能借重定向写入普通文件。
        if (scope != null && !scope.writable()
            && ((segment.redirectTo() != null && !RunCommandScriptBuilder.isNullDeviceRedirect(segment.redirectTo()))
                || segment.stderrRedirectTo() != null)) {
            return "只读任务不允许输出重定向写文件";
        }
        if (scope != null && (!scope.allowsCommandArgs(tokens) || !scope.allowsCommandArgs(effectiveTokens))) {
            return scope.commandHint(String.join(" ", tokens));
        }
        String selectorProblem = RunCommandArgChecks.checkPackageDirectory(effectiveTokens, effectiveWorkdir, paths);
        if (selectorProblem != null) {
            return selectorProblem;
        }
        return CommandPolicy.arguments(effectiveTokens, effectiveWorkdir, paths);
    }

    // 统一解析 stdout/stdin/stderr 三个重定向并折算本段最终的只读与文件变更追踪标记
    private static SegmentCheck finalizeSegmentRedirects(PathValidator paths, CommandChain.Segment segment,
        Path workdir, List<String> tokens, List<String> effectiveTokens, Map<String, String> env,
        boolean trackChanges, String hostInstallReason, String confirmReason) {
        ResolvedRedirect stdout = resolveStdoutRedirect(paths, workdir, segment.redirectTo()); // 依次校验三个方向重定向
        if (stdout.getError() != null) return SegmentCheck.error(stdout.getError());
        ResolvedRedirect stdin = resolveStdinRedirect(paths, workdir, segment.redirectFrom());
        if (stdin.getError() != null) return SegmentCheck.error(stdin.getError());
        ResolvedRedirect stderr = resolveStderrRedirect(paths, workdir, segment.stderrRedirectTo());
        if (stderr.getError() != null) return SegmentCheck.error(stderr.getError());

        // 只要写了文件或命中二次确认就不算只读；确认纯只读后关掉变更追踪省开销
        boolean effectiveTrack = trackChanges || stdout.isTracksChanges() || stderr.isTracksChanges();
        boolean segmentReadOnly = stdout.getPath() == null && stderr.getPath() == null && confirmReason == null
            && CommandPolicy.readOnly(tokens) && CommandPolicy.readOnly(effectiveTokens);
        if (segmentReadOnly) effectiveTrack = false;
        return new SegmentCheck(tokens, effectiveTokens, env, segmentReadOnly, effectiveTrack, stdout.getPath(),
            segment.append(), stdin.getPath(), stderr.getPath(), segment.stderrAppend(), null, hostInstallReason,
            confirmReason, null);
    }

    // 拦住通过 FOO=bar 或 $env:FOO=bar 前缀偷偷覆盖危险环境变量（如 PATH/LD_PRELOAD）
    private static String checkEnvAssignmentPrefix(List<String> tokens) {
        if (!RunCommandScriptBuilder.isEnvironmentAssignment(tokens)) return null;
        String assignToken = tokens.getFirst();
        String rawName = assignToken.substring(0, assignToken.indexOf('='));
        String envName = rawName.regionMatches(true, 0, "$env:", 0, 5) ? rawName.substring(5) : rawName;
        return CommandPolicy.isBlockedPrefixEnv(envName) ? "禁止通过命令前缀覆盖或设置 " + envName : null;
    }

    // 判断 git 子命令是否属于纯只读查询
    private static boolean isGitReadOnlySubcommand(List<String> effectiveTokens) {
        int subIndex = CommandRiskGuard.gitSubcommandIndex(effectiveTokens);
        String sub = subIndex > 0 ? effectiveTokens.get(subIndex).toLowerCase(Locale.ROOT) : "";
        return CommandPolicy.GIT_READONLY.contains(sub);
    }

    // 校验非只读 git 子命令：只读任务直接拒，写类子命令再细查参数边界
    private static String checkGitWriteSegment(List<String> effectiveTokens, AgentScope scope, Path effectiveWorkdir,
        PathValidator paths) {
        int subIndex = CommandRiskGuard.gitSubcommandIndex(effectiveTokens);
        String sub = subIndex > 0 ? effectiveTokens.get(subIndex).toLowerCase(Locale.ROOT) : "";
        if (scope != null && !scope.writable()) return "只读任务不允许 git " + sub + "，改动请通过沙箱写工具提交";
        if (!CommandPolicy.GIT_WRITE.contains(sub)) return null;
        return RunCommandArgChecks.checkGitWrite(effectiveTokens, sub, subIndex, effectiveWorkdir, paths);
    }

    // 校验 stdout 重定向：/dev/null 直接放行，其余必须落在工作区可写文件且不能是目录
    private static ResolvedRedirect resolveStdoutRedirect(PathValidator paths, Path workdir, String rawOut) {
        if (rawOut == null || RunCommandScriptBuilder.isNullDeviceRedirect(rawOut)) {
            return new ResolvedRedirect(null, false, null);
        }
        Path redirect;
        try {
            redirect = paths.resolveWritable(workdir.resolve(rawOut).toString());
        } catch (RuntimeException e) {
            return new ResolvedRedirect(null, false, "输出重定向必须写在工作区内：" + rawOut);
        }
        if (Files.isDirectory(redirect)) return new ResolvedRedirect(null, false, "输出重定向目标不能是目录：" + rawOut);
        return new ResolvedRedirect(redirect, true, null);
    }

    // 校验 stdin 重定向：允许读安全临时文件或工作区内文件，禁止拿目录当输入
    private static ResolvedRedirect resolveStdinRedirect(PathValidator paths, Path workdir, String rawInput) {
        if (rawInput == null || RunCommandScriptBuilder.isNullDeviceRedirect(rawInput)) {
            return new ResolvedRedirect(null, false, null);
        }
        Path inputRedirect;
        // 允许读指定的临时文件，其他输入路径都要重新检查是否在工作区内。
        if (CurlCommandPolicy.isSafeTempFile(rawInput)) {
            inputRedirect = Path.of(rawInput.strip()).toAbsolutePath().normalize();
        } else {
            try {
                inputRedirect = paths.resolve(workdir.resolve(rawInput).toString());
            } catch (RuntimeException e) {
                return new ResolvedRedirect(null, false, "输入重定向源文件必须在工作区或临时目录内：" + rawInput);
            }
        }
        if (Files.isDirectory(inputRedirect)) return new ResolvedRedirect(null, false, "输入重定向源文件不能是目录：" + rawInput);
        return new ResolvedRedirect(inputRedirect, false, null);
    }

    // 校验 stderr 重定向：允许写安全临时文件（不追踪）或工作区内文件（开启变更追踪）
    private static ResolvedRedirect resolveStderrRedirect(PathValidator paths, Path workdir, String rawErr) {
        if (rawErr == null) return new ResolvedRedirect(null, false, null);
        Path stderrRedirect;
        boolean track = false;
        // 临时文件不计入工作区变更，写进项目里的错误日志才需要跟踪。
        if (CurlCommandPolicy.isSafeTempFile(rawErr)) {
            stderrRedirect = Path.of(rawErr.strip()).toAbsolutePath().normalize();
        } else {
            try {
                stderrRedirect = paths.resolveWritable(workdir.resolve(rawErr).toString());
            } catch (RuntimeException e) {
                return new ResolvedRedirect(null, false, "标准错误重定向目标必须在工作区或临时目录内：" + rawErr);
            }
            track = true;
        }
        if (Files.isDirectory(stderrRedirect)) return new ResolvedRedirect(null, false, "标准错误重定向目标不能是目录：" + rawErr);
        return new ResolvedRedirect(stderrRedirect, track, null);
    }
}
