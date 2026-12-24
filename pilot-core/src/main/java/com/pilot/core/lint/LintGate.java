package com.pilot.core.lint;

import com.pilot.core.util.Texts;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;

/**
 * 收尾与编辑后的规范检查门禁：关闭时零开销直通；开启时冻结仓库自带 lint 配置，
 * 仅把命中本次改动生产源码的诊断回传给模型，并拦截配置篡改与新增抑制注释
 */
public class LintGate {

    public enum FailurePolicy {
        /** 规范未通过也允许交付，结果记入最终答复 */
        PASS,
        /** 先要求修正；同一问题达到上限且测试或构建已通过时记下并放行 */
        RETRY,
        /** 规范未通过直接停止，不标记为完成 */
        STOP
    }

    public static final int SAME_FAILURE_LIMIT = 3; // 同一诊断重复达到该次数后停止补丁循环
    public static final int TOTAL_FAILURE_LIMIT = 5; // 改动后累计未通过达到该次数后停止

    private final boolean enabled; // 门禁总开关
    private final LintRunner runner; // lint 命令执行器（正式走子进程，测试可注入桩）
    private final FailurePolicy policy; // 未通过时的处置策略
    private volatile boolean shallowChecks = true; // 无仓库 lint 时是否启用内置浅检查与复制扫描
    private String releaseNote = ""; // 最近一次未通过的完整提示记录（含模型指令）
    private String releaseSummary = ""; // 面向用户的简洁提示摘要（不含内部指令）
    private int findingRounds; // 本轮累计命中规范问题的次数
    private int sameCount; // 连续命中同一诊断指纹的次数
    private String fingerprint = ""; // 上一次命中的诊断指纹
    private boolean locked; // 是否已锁定仓库 lint 发现结果与规则摘要
    private ProjectLint frozen; // 锁定时发现并冻结的项目 lint 定义
    private String definition = ""; // 锁定时采集的规则文件与脚本摘要
    private Function<String, String> originalText = path -> null; // 改动前原文读取器

    public LintGate(boolean enabled, LintRunner runner) {
        this(enabled, runner, FailurePolicy.PASS);
    }

    public LintGate(boolean enabled, LintRunner runner, FailurePolicy policy) {
        this.enabled = enabled;
        this.runner = runner == null ? ProcessLintRunner.INSTANCE : runner;
        this.policy = policy == null ? FailurePolicy.PASS : policy;
    }

    public static LintGate enabled() {
        return new LintGate(true, ProcessLintRunner.INSTANCE);
    }

    public static LintGate disabled() {
        return new LintGate(false, ProcessLintRunner.INSTANCE);
    }

    public void setOriginalText(Function<String, String> reader) {
        this.originalText = reader == null ? path -> null : reader;
    }

    /**
     * 在首次检查前锁定仓库 lint 配置与规则摘要，防止运行期间被中途修改
     */
    public void lock(Path workspace) {
        if (!enabled || locked) {
            return;
        }
        locked = true;
        frozen = ProjectLint.discover(workspace);
        definition = ProjectLint.digest(workspace, frozen);
    }

    /**
     * 控制是否启用无项目 lint 时的内置浅检查（裸数字/重复字符串）与启发式复制扫描；关闭后只执行仓库真实 lint
     */
    public LintGate withShallowChecks(boolean enabled) {
        this.shallowChecks = enabled;
        return this;
    }

    public boolean shallowChecksEnabled() {
        return enabled && shallowChecks;
    }

    /**
     * 规范未通过时是否直接终止（仅 STOP 策略终止）
     */
    public boolean stopsOnFailure() {
        return policy == FailurePolicy.STOP;
    }

    /**
     * 是否采用「先修正、次数用尽且功能验证通过再放行」策略
     */
    public boolean retriesOnFailure() {
        return policy == FailurePolicy.RETRY;
    }

    /**
     * 最近一次未通过的规范检查原始记录（含模型指令）；通过或未配置 lint 时为空
     */
    public String releaseNote() {
        return releaseNote;
    }

    /**
     * 面向用户的简洁规范检查提示摘要，不含写给模型的内部修正指令
     */
    public String releaseSummary() {
        return releaseSummary;
    }

    public LintAssessment assess(Path workspace, Collection<String> changedFiles) {
        return assess(workspace, changedFiles, true);
    }

    /**
     * 评估本次改动的规范检查状态
     *
     * @param countStyleRound 为 false 时只看结果不扣减重试次数（功能验证未通过前使用）
     */
    public LintAssessment assess(Path workspace, Collection<String> changedFiles, boolean countStyleRound) {
        if (!enabled) {
            return LintAssessment.disabled();
        }

        // 1. 完整性守卫：优先拦截规则配置篡改与新增抑制注释
        LintAssessment guard = guard(workspace, changedFiles);
        if (guard != null) {
            return retain(guard);
        }

        // 2. 筛选改动中的生产源码，无生产源码改动直接放行
        List<String> sources = productionSources(changedFiles);
        if (sources.isEmpty()) {
            return retain(LintAssessment.clean());
        }

        // 3. 运行仓库 lint（跳过改写型格式化命令），按开关叠加内置浅检查与复制扫描
        LintAssessment merged;
        if (frozen == null || !frozen.ready() || frozen.isMutating()) {
            merged = shallowChecks
                    ? withReuse(workspace, sources, builtin(workspace, sources))
                    : LintAssessment.unconfigured();
        } else {
            LintAssessment project = run(workspace, frozen, sources);
            merged = shallowChecks ? withReuse(workspace, sources, project) : project;
        }
        return retain(countStyleRound ? account(merged) : merged);
    }

    /**
     * 写文件刚结束时的即时反馈：仅执行带 {@code {files}} 的单文件级只读命令，整仓命令留到收尾统一执行
     */
    public String feedbackAfterEdit(Path workspace, Collection<String> changedFiles) {
        if (!enabled) {
            return "";
        }
        LintAssessment guard = guard(workspace, changedFiles);
        if (guard != null) {
            return guard.prompt();
        }
        List<String> sources = productionSources(changedFiles);
        if (sources.isEmpty()) {
            return "";
        }
        if (frozen == null || !frozen.ready()) {
            LintAssessment builtin = shallowChecks
                    ? withReuse(workspace, sources, builtin(workspace, sources))
                    : LintAssessment.unconfigured();
            return builtin.needsFix() ? builtin.prompt() : "";
        }
        if (!frozen.command().contains("{files}") || frozen.isMutating()) {
            LintAssessment local = shallowChecks
                    ? account(withReuse(workspace, sources, LintAssessment.clean()))
                    : LintAssessment.clean();
            return local.needsFix() ? local.prompt() : "";
        }
        LintAssessment project = run(workspace, frozen, sources);
        LintAssessment assessment = account(shallowChecks ? withReuse(workspace, sources, project) : project);
        return assessment.needsFix() ? assessment.prompt() : "";
    }

    static String filter(String output, List<String> sources) {
        return LintOutputFilter.filter(output, sources);
    }

    /**
     * 规则文件被篡改或本次新增抑制注释时直接拦停；无问题时返回 null 交由正常检查继续
     */
    private LintAssessment guard(Path workspace, Collection<String> changedFiles) {
        lock(workspace);
        if (frozen != null && !definition.equals(ProjectLint.digest(workspace, frozen))) {
            return LintAssessment.tampered();
        }
        if (hasProtectedConfigChange(changedFiles)) return LintAssessment.tampered();
        String added = LintLocalChecks.addedSuppressions(workspace, productionSources(changedFiles), originalText);
        if (!added.isBlank()) {
            return LintAssessment.suppressed(added);
        }
        return null;
    }

    private static boolean hasProtectedConfigChange(Collection<String> changedFiles) {
        if (changedFiles == null) return false;
        for (String path : changedFiles) {
            if (ProjectLint.isProtectedConfig(path)) return true;
        }
        return false;
    }

    private LintAssessment retain(LintAssessment assessment) {
        if (assessment.kind() == LintAssessment.Kind.CLEAN || assessment.kind() == LintAssessment.Kind.DISABLED
                || assessment.kind() == LintAssessment.Kind.UNCONFIGURED) {
            releaseNote = "";
            releaseSummary = "";
            return assessment;
        }
        if (assessment.kind() == LintAssessment.Kind.FINDINGS || assessment.kind() == LintAssessment.Kind.FAILED
                || assessment.kind() == LintAssessment.Kind.BLOCKED) {
            releaseNote = assessment.prompt();
            releaseSummary = summarizeForUser(assessment);
        }
        return assessment;
    }

    private static String summarizeForUser(LintAssessment assessment) {
        if (assessment.kind() == LintAssessment.Kind.FAILED) {
            return assessment.reason().isBlank() ? "仓库规范检查命令未能执行" : assessment.reason();
        }
        String raw = assessment.fingerprint() == null ? "" : assessment.fingerprint().strip();
        if (raw.isEmpty()) {
            return assessment.reason();
        }
        List<String> lines = raw.lines()
                .map(line -> Texts.oneLine(line, 240))
                .filter(line -> !line.isEmpty())
                .toList();
        if (lines.isEmpty()) {
            return assessment.reason();
        }
        int shown = Math.min(2, lines.size());
        String joined = String.join("；", lines.subList(0, shown));
        return lines.size() > shown ? joined + "（共 " + lines.size() + " 项）" : joined;
    }

    private LintAssessment builtin(Path workspace, List<String> sources) {
        String extra = LintLocalChecks.builtinLines(workspace, sources, originalText);
        return extra.isBlank() ? LintAssessment.clean() : LintAssessment.builtin(extra);
    }

    private LintAssessment withReuse(Path workspace, List<String> sources, LintAssessment primary) {
        String reuse = LintLocalChecks.reuseText(workspace, sources, originalText);
        if (reuse.isBlank()) {
            return primary;
        }
        if (primary.kind() == LintAssessment.Kind.CLEAN || primary.kind() == LintAssessment.Kind.UNCONFIGURED) {
            return LintAssessment.reuse(reuse);
        }
        String prompt = primary.prompt().isBlank() ? reuse : primary.prompt() + "\n" + reuse;
        return new LintAssessment(primary.kind(), prompt, primary.reason(), primary.fingerprint() + "\n" + reuse);
    }

    private LintAssessment run(Path workspace, ProjectLint lint, List<String> sources) {
        String command = lint.render(sources);
        LintRunner.LintResult result = runner.run(workspace, command, lint.timeoutSeconds());
        if (!result.started()) {
            return LintAssessment.failed(command, result.output().isBlank() ? "命令没有启动" : result.output());
        }
        if (result.timedOut()) {
            return LintAssessment.failed(command, "超过 " + lint.timeoutSeconds() + " 秒被终止");
        }
        if (result.exitCode() == 0) {
            return LintAssessment.clean();
        }
        if (LintOutputFilter.isToolMissing(result)) {
            return LintAssessment.failed(command, LintOutputFilter.clipDetail(result.output()));
        }
        String relevant = LintOutputFilter.filterToNewLines(result.output(), workspace, sources, originalText);
        if (relevant.isBlank()) {
            return LintAssessment.clean();
        }
        return LintAssessment.findings(lint.source(), command, relevant);
    }

    private LintAssessment account(LintAssessment raw) {
        if (raw.kind() == LintAssessment.Kind.CLEAN) {
            sameCount = 0;
            return raw;
        }
        if (raw.kind() != LintAssessment.Kind.FINDINGS) {
            return raw;
        }
        findingRounds++;
        if (raw.fingerprint().equals(fingerprint)) {
            sameCount++;
        } else {
            fingerprint = raw.fingerprint();
            sameCount = 1;
        }
        if (sameCount < SAME_FAILURE_LIMIT && findingRounds < TOTAL_FAILURE_LIMIT) return raw;
        if (policy != FailurePolicy.RETRY) {
            return LintAssessment.blocked(sameCount, findingRounds, raw.fingerprint());
        }
        String prompt = raw.prompt() + "\n同一类问题已经到上限（相同 " + sameCount + " 次，累计 " + findingRounds
                + " 次）。测试或构建通过就记下并放行；没通过就不能当完成。不要改 lint 规则，也不要加抑制注释。";
        return new LintAssessment(
                LintAssessment.Kind.FINDINGS, prompt, "规范问题已到次数上限", raw.fingerprint(), true, false);
    }

    private static List<String> productionSources(Collection<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String path : changedFiles) {
            if (SourceFiles.isProductionSource(path)) {
                out.add(path.replace('\\', '/'));
            }
        }
        return List.copyOf(out);
    }

    /**
     * 规范检查评估结果：携带判定类别、回传模型的修正提示、简明原因与诊断指纹
     */
    public record LintAssessment(Kind kind, String prompt, String reason, String fingerprint, boolean exhausted,
            boolean integrityViolation) {

        public enum Kind {
            DISABLED, UNCONFIGURED, CLEAN, FINDINGS, FAILED, BLOCKED
        }

        public LintAssessment(Kind kind, String prompt, String reason, String fingerprint, boolean exhausted) {
            this(kind, prompt, reason, fingerprint, exhausted, false);
        }

        public LintAssessment(Kind kind, String prompt, String reason, String fingerprint) {
            this(kind, prompt, reason, fingerprint, false, false);
        }

        public LintAssessment(Kind kind, String prompt, String reason) {
            this(kind, prompt, reason, "", false, false);
        }

        public boolean needsFix() {
            return kind == Kind.FINDINGS || kind == Kind.FAILED || kind == Kind.BLOCKED;
        }

        static LintAssessment disabled() {
            return new LintAssessment(Kind.DISABLED, "", "");
        }

        static LintAssessment unconfigured() {
            return new LintAssessment(Kind.UNCONFIGURED, "", "");
        }

        static LintAssessment clean() {
            return new LintAssessment(Kind.CLEAN, "", "");
        }

        static LintAssessment reuse(String output) {
            String prompt = "[lint 修正指令] 这次新增代码和已有实现重复，属于复制造轮子。\n" + output
                    + "\n先复用已有方法。只有职责相同且合并后更清楚时才抽公共方法，不要为两三行再包一层。到次数上限且测试通过才放行。";
            return new LintAssessment(Kind.FINDINGS, prompt, "新增代码复制了已有实现", output);
        }

        static LintAssessment builtin(String output) {
            String prompt = "[lint 修正指令] 这个仓库没有自己的 lint，已用内置通用检查。它只看裸数字和重复字符串，不理解业务。\n" + output
                    + "\n建议改的可以改；确认是一次性的值可以保留。到次数上限且测试通过才放行。";
            return new LintAssessment(Kind.FINDINGS, prompt, "仓库未配置 lint，内置通用检查未通过", output);
        }

        static LintAssessment findings(String source, String command, String output) {
            String prompt = "[lint 修正指令] 这次写入没有通过仓库 lint（" + source + "，命令：" + command + "）。\n"
                    + "下一步只改下面点名的位置。不要改 lint 配置，不要处理没有出现在下面的旧文件。\n" + output + "\n改完会立刻再跑同一条命令。";
            return new LintAssessment(Kind.FINDINGS, prompt, "仓库规范检查未通过", output);
        }

        static LintAssessment failed(String command, String detail) {
            String prompt = "准备按仓库配置运行 lint，但命令没有跑成：" + command + "。\n" + detail
                    + "\n禁止修改 lint 配置或 .pilot/settings.json，请改为直接通过项目构建与测试验证。不要把没跑成说成已通过。";
            return new LintAssessment(Kind.FAILED, prompt, "仓库 lint 命令没有跑成");
        }

        static LintAssessment suppressed(String lines) {
            String prompt = "[lint 停止] 这次改动新增了抑制注释，用来让 lint 对这段代码闭嘴：\n" + lines
                    + "\n删掉这些注释，按 lint 的诊断改代码。不能靠 eslint-disable、@ts-ignore、noqa、nolint 这类注释通过检查。这次不标成完成。";
            return new LintAssessment(Kind.BLOCKED, prompt, "新增抑制注释，已停止并标记为未完成", "", false, true);
        }

        static LintAssessment tampered() {
            String prompt = "[lint 停止] 仓库的 lint 命令或规则文件在这次运行中被改过。"
                    + "不能靠关掉检查、把命令换成 exit 0、或改规则文件来通过。这次不标成完成。";
            return new LintAssessment(Kind.BLOCKED, prompt, "lint 配置被改过，已停止并标记为未完成", "", false, true);
        }

        static LintAssessment blocked(int sameCount, int findingRounds, String output) {
            String prompt = "[lint 停止] 同一类 lint 问题已经重复 " + sameCount + " 次，累计未通过 " + findingRounds
                    + " 次。停止在这个结果上继续打补丁。最后一次诊断：\n" + output + "\n这次不标成完成，需要人看。不要宣称 lint 已通过，也不要删掉规则来换通过。";
            return new LintAssessment(Kind.BLOCKED, prompt, "同一 lint 问题重复出现，已停止并标记为未完成", output, true, false);
        }
    }
}
