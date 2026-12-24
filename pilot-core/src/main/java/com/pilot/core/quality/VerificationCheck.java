package com.pilot.core.quality;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 验证命令与变更文件分类门面：为完成门禁与验证策略提供统一的命令定级、范围覆盖、交付物校验与环境噪音识别
 */
public final class VerificationCheck {

    public enum Kind {
        TEST, BUILD, STATIC_ANALYSIS, FORMAT_CHECK, OTHER;

        public boolean qualifies() {
            // 格式/空白检查只能满足 lint 门，不能证明功能正确
            return this == TEST || this == BUILD || this == STATIC_ANALYSIS;
        }
    }

    private static final Set<String> MAVEN_EXECUTABLES = Set.of("mvn", "mvnw"); // Maven 可执行名集合
    private static final Pattern BROAD_ENV_ONLY_SUITE_ERROR = Pattern.compile(
            "(?i)(?:Failed to delete temp directory|DirectoryNotEmptyException|另一个程序正在使用此文件"
                    + "|Unix domain sockets|AbstractNioByteChannel|Address already in use"
                    + "|Cannot run program \"(?:python3?|docker|podman|bash|sh)\"|CreateProcess error=2)"); // 宿主环境临时目录锁或缺失运行时错误
    private static final Pattern REAL_SUITE_FAILURE = Pattern.compile(
            "(?i)(?:Failures:\\s*[1-9]\\d*|Assertion(?:Failed)?Error|COMPILATION ERROR|Checkstyle violation"
                    + "|The following files had format violations|找不到符号|不兼容的类型)"); // 真实断言/编译/规范失败特征

    private VerificationCheck() {
    }

    /**
     * 提取归一化后的验证命令键，用于按命令维度追踪最新通过/失败状态
     */
    public static String commandKey(String checkLine) {
        if (checkLine == null || checkLine.isBlank()) {
            return "";
        }
        String text = checkLine.strip();
        int arrow = Math.max(text.lastIndexOf('→'), text.lastIndexOf(" -> "));
        String cmd = arrow >= 0 ? text.substring(0, arrow).strip() : text;
        // 保留模块、配置、路径与选择器大小写，仅折叠不影响测试范围的 Maven 输出选项
        String[] tokens = cmd.split("\\s+");
        if (tokens.length < 2
                || !MAVEN_EXECUTABLES.contains(ShellCommandSupport.bare(tokens[0].toLowerCase(Locale.ROOT)))
                || cmd.contains("&&") || cmd.contains("\"") || cmd.contains("'")) {
            return cmd;
        }
        return Arrays.stream(tokens).filter(arg -> !ShellCommandSupport.isMavenOutputOption(arg))
                .collect(Collectors.joining(" "));
    }

    /**
     * 按命令维度更新最新通过/失败状态，返回是否仍存在未恢复的失败命令
     */
    public static boolean updateCommandStatuses(Map<String, Boolean> statusByCommand, Collection<String> checks) {
        if (checks == null) return statusByCommand.values().stream().anyMatch(passed -> !passed);
        // 逐条更新每条命令的最新状态；通过的宽命令会顺手把同范围的旧失败标为已覆盖
        for (String line : checks) {
            String key = commandKey(line);
            if (key.isEmpty()) continue;
            if (isFailing(line)) {
                statusByCommand.put(key, false);
            } else if (passingKind(line).qualifies()) {
                statusByCommand.put(key, true);
                markSupersededFailures(statusByCommand, key);
            }
        }
        return statusByCommand.values().stream().anyMatch(passed -> !passed);
    }

    /** 把被这条新通过命令完整覆盖的旧失败命令翻转为通过状态 */
    private static void markSupersededFailures(Map<String, Boolean> statusByCommand, String passingKey) {
        // 后续通过的同级或更宽覆盖命令自然覆盖同范围的前序失败
        for (Map.Entry<String, Boolean> entry : statusByCommand.entrySet()) {
            if (Boolean.FALSE.equals(entry.getValue()) && supersedes(passingKey, entry.getKey())) {
                entry.setValue(true);
            }
        }
    }

    /**
     * 判断一次已通过的验证命令键是否严格覆盖先前失败的验证命令键
     */
    public static boolean supersedes(String passingKey, String failingKey) {
        return VerificationScope.supersedes(passingKey, failingKey);
    }

    /**
     * 判断任务目标是否属于纯 Git/VCS 操作，未包含编码修改或排障诊断意图
     */
    public static boolean isRoutineVcsTask(String goal) {
        return VerificationFileClassifier.isRoutineVcsTask(goal);
    }

    /**
     * 改动里是否包含需要构建/测试验证的代码文件
     */
    public static boolean touchesVerifiableCode(Collection<String> changedFiles) {
        return VerificationFileClassifier.touchesVerifiableCode(changedFiles);
    }

    public static boolean isVerifiableFile(String path) {
        return VerificationFileClassifier.isVerifiableFile(path);
    }

    /**
     * 命中隐藏暂存目录段或备份后缀时返回对应标识词
     */
    public static String scratchToken(String rawPath) {
        return VerificationFileClassifier.scratchToken(rawPath);
    }

    /**
     * 判断路径是否位于本地运行期临时配置目录（如 `.local-run/`、`.pilot-run/`）
     */
    public static boolean isLocalRuntimeConfigPath(String rawPath) {
        return VerificationFileClassifier.isLocalRuntimeConfigPath(rawPath);
    }

    /**
     * 是否属于可发布交付的独立文档或可视化成果
     */
    public static boolean isArtifactDeliverable(String path) {
        return VerificationFileClassifier.isArtifactDeliverable(path);
    }

    /**
     * 校验汇总是否构成针对指定交付成果的真实通过检查
     */
    public static boolean isPassingArtifactCheck(String summary, String artifactPath) {
        return ArtifactCheckClassifier.isPassingArtifactCheck(summary, artifactPath);
    }

    /**
     * 基于完整命令行与真实退出码判断是否通过了针对指定成果的校验
     */
    public static boolean isPassingArtifactCheck(String command, int exitCode, String artifactPath) {
        return ArtifactCheckClassifier.isPassingArtifactCheck(command, exitCode, artifactPath);
    }

    /**
     * 基于完整命令行与非 0 退出码判断是否针对指定成果运行了校验但未通过
     */
    public static boolean isFailingArtifactCheck(String command, int exitCode, String artifactPath) {
        return ArtifactCheckClassifier.isFailingArtifactCheck(command, exitCode, artifactPath);
    }

    /**
     * 校验汇总是否为针对指定成果的失败校验记录
     */
    public static boolean isFailingArtifactCheck(String summary, String artifactPath) {
        return ArtifactCheckClassifier.isFailingArtifactCheck(summary, artifactPath);
    }

    /**
     * 从命令文本或内联脚本中提取引用的交付成果相对路径（去重保序）
     */
    public static List<String> extractReferencedPaths(String command) {
        return ArtifactCheckClassifier.extractReferencedPaths(command);
    }

    /**
     * 仅当摘要以退出码 0 结束时返回其命令类型，否则返回 OTHER
     */
    public static Kind passingKind(String summary) {
        if (summary == null || summary.isBlank()) {
            return Kind.OTHER;
        }
        Matcher matcher = ShellCommandSupport.matchSummary(summary);
        if (!matcher.matches() || !"0".equals(matcher.group(2))) {
            return Kind.OTHER;
        }
        return classifyCommand(matcher.group(1));
    }

    /**
     * 生成带工作目录前缀的命令展示文本（仅用于标识执行范围，不会直接传给 shell）
     */
    public static String scopedCommand(Path root, Path directory, String command) {
        return VerificationProjectScope.scopedCommand(root, directory, command);
    }

    /**
     * 仅当工作目录、运行器和项目选择均匹配时，才复用当前代码版本的定向测试
     */
    public static boolean coversTestScope(Path workspace, Path directory, String ecosystem, String expected,
            Collection<String> passingTests) {
        return VerificationProjectScope.coversTestScope(workspace, directory, ecosystem, expected, passingTests);
    }

    /**
     * 单条 Maven 测试命令选择的模块，空列表表示当前目录下的整个反应堆
     */
    public static Optional<List<String>> mavenTestModules(String command) {
        return VerificationProjectScope.mavenTestModules(command);
    }

    /**
     * 判断摘要是否为合格验证命令的失败记录（测试报告明确失败时不允许零退出码覆盖）
     */
    public static boolean isFailing(String summary) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        if (summary.contains(" → TEST_REPORT_FAILED（")) {
            return true;
        }
        Matcher matcher = ShellCommandSupport.matchSummary(summary);
        if (!matcher.matches() || "0".equals(matcher.group(2))) {
            return false;
        }
        return classifyCommand(matcher.group(1)).qualifies();
    }

    /**
     * 从验证摘要提取命令部分并分类，不看退出码或状态后缀
     */
    public static Kind classifySummary(String summary) {
        if (summary == null || summary.isBlank()) {
            return Kind.OTHER;
        }
        String trimmed = summary.strip();
        Matcher matcher = ShellCommandSupport.matchSummary(trimmed);
        if (matcher.matches()) {
            return classifyCommand(matcher.group(1));
        }
        int arrow = trimmed.lastIndexOf(" → ");
        return classifyCommand(arrow > 0 ? trimmed.substring(0, arrow) : trimmed);
    }

    /**
     * 分类单条验证命令（不考虑退出码）
     */
    public static Kind classifyCommand(String command) {
        return VerificationCommandClassifier.classifyCommand(command, null);
    }

    /**
     * 上下文感知命令分类：提供工作目录时读取对应 `package.json` 脚本体递归判定
     */
    public static Kind classifyCommand(String command, Path workingDir) {
        return VerificationCommandClassifier.classifyCommand(command, workingDir);
    }

    /**
     * 判定宽范围全模块运行是否 0 断言/编译/Checkstyle 失败且仅因 OS 临时目录锁或 UDS 环境报错
     */
    public static boolean isBroadEnvOnlySuiteFailure(String checkCommand, String output) {
        if (checkCommand == null || checkCommand.contains("-Dtest=")
                || checkCommand.contains("--test-name-pattern")) {
            return false;
        }
        String text = output == null ? "" : output;
        return BROAD_ENV_ONLY_SUITE_ERROR.matcher(text).find() && !REAL_SUITE_FAILURE.matcher(text).find();
    }
}
