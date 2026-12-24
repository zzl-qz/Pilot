package com.pilot.core.verify;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import com.pilot.kit.util.Copies;

/**
 * 确定性构建与测试失败根因分类器（纯线性扫描，零回溯正则）：
 * 区分端口/已运行服务冲突、环境依赖缺口、编译语法错误、异步超时与真实代码回归
 */
public final class TestFailureClassifier {

    public static final String ENV_CONSTRAINT_TAG = "[ENV_CONSTRAINT]"; // 附加在命令失败尾部的结构化环境约束标签

    private static final List<String> PORT_BIND_MARKERS = List.of(
            "address already in use", "bindexception", "eaddrinuse", "port already in use", "was already in use",
            "failed to bind", "cannot bind", "only one usage of each socket address", "port is already allocated",
            "端口已被占用", "端口冲突"); // 端口绑定失败特征
    private static final List<String> LIVE_SERVICE_ADDRESS_MARKERS = List.of(
            "localhost:", "127.0.0.1:", "[::1]:", "0.0.0.0:", "port 80", ":80/", ":80 ",
            "gateway", "nameserver", "live server"); // 已运行本地服务地址特征
    private static final List<String> LIVE_SERVICE_COLLISION_MARKERS = List.of(
            "expected: <false> but was: <true>", "expected: <503> but was: <200>", "expected: <502> but was: <200>",
            "expected status 503", "expected status 502", "expected connection refused", "unexpectedly reachable",
            "already listening", "service already running", "already running on port", "expected unavailable"); // 本地服务意外可达断言特征
    private static final List<String> COMPILE_MARKERS = List.of(
            "compilation error", "cannot find symbol", "error ts", "syntaxerror:", "typeerror: failed to parse",
            "failed to compile", "cannot resolve symbol", "incompatible types", "error[e0", "could not compile `",
            "aborting due to", "找不到符号", "不兼容的类型", "无法将类", "找不到合适的构造器", "语法错误"); // 编译与语法错误特征
    private static final List<String> ENV_DEP_MARKERS = List.of(
            "could not resolve dependencies", "could not transfer artifact", "command not found",
            "enoent: missing binary", "no module named", "cannot find module", "permission denied",
            "operation not permitted", "cannot connect to the docker", "docker daemon is not running",
            "unknownhostexception", "npm err! code enotfound", "npm error code enotfound"); // 环境依赖与权限错误特征
    private static final List<String> TIMEOUT_MARKERS = List.of(
            "exceeded timeout of", "test timed out", "conditiontimeoutexception", "wait timeout",
            "sockettimeoutexception", "read timed out", "timed out after"); // 测试等待超时特征
    private static final List<String> PORT_PREFIXES = List.of(
            "port ", "port=", "localhost:", "127.0.0.1:", "[::1]:", "0.0.0.0:"); // 端口提取前导标记
    private static final List<String> NESTED_SANDBOX_DIRECT_MARKERS = List.of(
            "sandbox_apply: operation not permitted", "sandbox_init: operation not permitted",
            "sandbox-exec: operation not permitted", "sandbox initialization failed: operation not permitted",
            "the suid sandbox helper binary was found", "no usable sandbox", "fatal:zygote_host_impl_linux",
            "chrome-sandbox"); // 嵌套沙箱拒绝直接特征
    private static final List<String> PTY_DIRECT_MARKERS = List.of(
            "pty allocation request failed", "failed to allocate pty", "cannot open pty",
            "out of pty devices", "no more ptys", "pseudo-terminal will not be allocated"); // PTY 分配失败直接特征
    private static final List<String> PTY_API_MARKERS = List.of(
            "posix_openpt", "openpty", "grantpt", "forkpty", "/dev/ptmx"); // PTY 系统调用特征
    private static final List<String> PERMISSION_ERROR_MARKERS = List.of(
            "operation not permitted", "permission denied", "eacces", "eperm", "enoent", "failed"); // 权限/分配失败副特征
    private static final List<String> OFFLINE_DEP_DIRECT_MARKERS = List.of(
            "the repository system is offline", "has not been downloaded from it before",
            "err_pnpm_offline_no_cache", "npm err! code enocache", "npm error code enocache",
            "cache mode is 'only-if-cached'", "in offline mirror", "no cached version of"); // 离线缺包直接特征
    private static final List<String> JDK_MISMATCH_MARKERS = List.of(
            "unsupportedclassversionerror", "class file has wrong version",
            "has been compiled by a more recent version of the java runtime",
            "invalid target release:", "invalid source release:", "不支持发行版本"); // JDK 版本不匹配特征
    private static final List<String> NODE_MISMATCH_MARKERS = List.of(
            "ebadengine", "err_pnpm_unsupported_engine", "the engine \"node\" is incompatible with this module",
            "please upgrade your node", "requires a node version"); // Node 版本不匹配特征
    private static final List<String> NETWORK_ISOLATION_DIRECT_MARKERS = List.of(
            "deny(1) network-", "network is unreachable", "enetunreach", "ehostunreach", "no route to host",
            "temporary failure in name resolution", "eai_again", "could not resolve host", "unknownhostexception",
            "npm err! code enotfound", "npm error code enotfound", "proxyconnect",
            "tunneling socket could not be established", "unable to access 'https://"); // 网络隔离直接特征
    private static final List<String> REMOTE_OR_LAN_HOSTS = List.of(
            "registry.npmjs.org", "repo.maven.apache.org", "proxy", "192.168.", "10.",
            "172.16.", "172.17.", "172.18.", "172.19.", "172.20.", "172.21.", "172.22.", "172.23.",
            "172.24.", "172.25.", "172.26.", "172.27.", "172.28.", "172.29.", "172.30.", "172.31."); // 远端/局域网地址特征

    /** 确定性环境限制描述：记录限制类型、原因及可直接落地的替代动作 */
    public record EnvironmentConstraint(String kind, String reason, String alternativeAction) {

        /** 构造时统一裁掉各文本字段前后空白 */
        public EnvironmentConstraint {
            kind = Copies.trimmed(kind);
            reason = Copies.trimmed(reason);
            alternativeAction = Copies.trimmed(alternativeAction);
        }

        /**
         * 格式化为附在命令/测试输出尾部的结构化环境约束提示块
         */
        public String formatBlock() {
            return ENV_CONSTRAINT_TAG + " kind=" + kind + " | " + reason + "\n替代动作: " + alternativeAction;
        }
    }

    /** 失败根因五大分类：端口冲突、环境依赖、编译语法、异步超时与真实代码回归 */
    public enum Category {
        PORT_OR_SERVICE_COLLISION, ENVIRONMENT_OR_DEPENDENCY, COMPILATION_OR_SYNTAX, TIMEOUT_OR_FLAKY_ASYNC,
        CODE_REGRESSION
    }

    /** 分类结论：包含根因类别、说明、处置建议及提取出的冲突端口列表 */
    public record Classification(Category category, String reason, String guidance, List<Integer> conflictingPorts) {

        /** 构造时兜底默认分类为 CODE_REGRESSION 并不可变拷贝端口列表 */
        public Classification {
            category = category == null ? Category.CODE_REGRESSION : category;
            reason = Copies.trimmed(reason);
            guidance = Copies.trimmed(guidance);
            conflictingPorts = Copies.list(conflictingPorts);
        }

        public boolean isPortCollision() {
            return category == Category.PORT_OR_SERVICE_COLLISION;
        }

        public boolean isEnvironmentConflict() {
            return category == Category.PORT_OR_SERVICE_COLLISION || category == Category.ENVIRONMENT_OR_DEPENDENCY;
        }
    }

    private TestFailureClassifier() {
    }

    /** 按“端口冲突 -> 确定性环境约束 -> 编译错误 -> 命令缺失 -> 环境依赖 -> 异步超时 -> 代码回归”顺序归类失败根因 */
    public static Classification classify(String adapter, String checkSummary, String rawOutput,
            List<TestFailureDetail> failures) {
        String lower = buildCombinedText(checkSummary, rawOutput, failures).toLowerCase(Locale.ROOT);

        // 1. 优先识别端口或已运行服务冲突，阻断仅跑窄测跳过整模块回归
        if (isPortOrServiceCollision(lower)) {
            List<Integer> ports = extractPorts(lower);
            String portDesc = ports.isEmpty() ? "" : "（涉及端口：" + joinPorts(ports) + "）";
            return new Classification(Category.PORT_OR_SERVICE_COLLISION, "疑似本机端口或已运行服务冲突" + portDesc,
                    "严禁仅跑单个无关用例而静默跳过整模块回归：请先确认并暂停冲突的本机服务后重跑完整模块测试，确认零代码回归后再恢复服务；"
                            + "若确属外部环境限制无法释放端口，必须在最终交付中明确列出未通过用例名与冲突端口。",
                    ports);
        }

        // 2. 识别确定性环境约束（嵌套沙箱、离线缺包、JDK/Node 版本错配、网络隔离）
        Optional<EnvironmentConstraint> envConstraint = detectEnvironmentConstraintLower(lower);
        if (envConstraint.isPresent()) {
            EnvironmentConstraint constraint = envConstraint.get();
            return new Classification(Category.ENVIRONMENT_OR_DEPENDENCY, constraint.reason(), constraint.formatBlock(),
                    List.of());
        }

        // 3. 依次区分编译语法、命令缺失、一般环境依赖、异步超时与真实代码回归
        if (containsAny(lower, COMPILE_MARKERS)) {
            return new Classification(Category.COMPILATION_OR_SYNTAX, "编译、类型或语法错误",
                    "请先修复编译/类型/语法错误，再重新运行完整模块测试。", List.of());
        }
        if (isMissingExecutableFailure(lower)) {
            return new Classification(Category.ENVIRONMENT_OR_DEPENDENCY, "命令或可执行文件缺失（当前环境未安装或 PATH 未命中）",
                    "该失败属于命令/工具未安装或路径缺失而非业务代码回归，请先检查工作区本地工具链（如 .venv/bin、.venv\\Scripts、node_modules/.bin、mvnw/gradlew）或改用已安装命令，勿原样重试或误改业务代码。",
                    List.of());
        }
        if (containsAny(lower, ENV_DEP_MARKERS)) {
            return new Classification(Category.ENVIRONMENT_OR_DEPENDENCY, "测试环境依赖、网络或权限受阻",
                    "该失败属于环境/依赖问题而非业务断言回归，请先检查依赖缓存、工具链或权限；勿盲目改动业务代码或伪造通过结论。", List.of());
        }
        if (containsAny(lower, TIMEOUT_MARKERS)) {
            return new Classification(Category.TIMEOUT_OR_FLAKY_ASYNC, "测试等待超时或异步就绪异常",
                    "请排查预期事件/服务为何未在窗口内触发，修通后重跑整类与所属模块回归，勿仅调大超时掩盖问题。", List.of());
        }
        return new Classification(Category.CODE_REGRESSION, "代码断言或运行逻辑回归",
                "请定位根因并修复；通过单测后必须重跑所属完整模块测试，确保零未决回归。", List.of());
    }

    /**
     * 确定性识别高频环境限制（嵌套沙箱/Electron/PTY、离线缺包、JDK/Node 版本不匹配、LAN/网络隔离）
     */
    public static Optional<EnvironmentConstraint> detectEnvironmentConstraint(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return Optional.empty();
        }
        return detectEnvironmentConstraintLower(rawOutput.toLowerCase(Locale.ROOT));
    }

    /**
     * 线性扫描提取常见端口字面量（1..65535），避免任何回溯正则
     */
    static List<Integer> extractPorts(String lowerText) {
        if (lowerText == null || lowerText.isEmpty()) return List.of();
        Set<Integer> ports = new LinkedHashSet<>();
        for (String prefix : PORT_PREFIXES) {
            collectPortsForPrefix(lowerText, prefix, ports);
        }
        return new ArrayList<>(ports);
    }

    /** 在小写文本中查找某个端口前导标记后面紧跟的合法端口号，最多收集 6 个防噪声 */
    private static void collectPortsForPrefix(String lowerText, String prefix, Set<Integer> ports) {
        int pos = 0;
        while (ports.size() < 6) {
            int idx = lowerText.indexOf(prefix, pos);
            if (idx < 0) return;
            int start = idx + prefix.length();
            int port = parsePortAt(lowerText, start);
            if (port > 0) ports.add(port);
            pos = start;
        }
    }

    /** 把检查摘要、原始输出与结构化失败明细拼成一段待扫描文本 */
    private static String buildCombinedText(String checkSummary, String rawOutput, List<TestFailureDetail> failures) {
        StringBuilder sb = new StringBuilder();
        if (checkSummary != null && !checkSummary.isBlank()) sb.append(checkSummary).append('\n');
        if (rawOutput != null && !rawOutput.isBlank()) sb.append(rawOutput).append('\n');
        if (failures == null) return sb.toString();
        for (TestFailureDetail item : failures) {
            if (item != null) sb.append(item.formatSummary()).append('\n');
        }
        return sb.toString();
    }

    /** 判断是否端口绑定失败，或本地已运行服务导致“期望不可达却连上了”的冲突 */
    private static boolean isPortOrServiceCollision(String lower) {
        if (containsAny(lower, PORT_BIND_MARKERS)) {
            return true;
        }
        return containsAny(lower, LIVE_SERVICE_ADDRESS_MARKERS) && containsAny(lower, LIVE_SERVICE_COLLISION_MARKERS);
    }

    /** 判断是否属于可执行命令不存在（含 shell 127 退出码、Windows 未识别命令与 execvp ENOENT） */
    private static boolean isMissingExecutableFailure(String lower) {
        if (lower.contains("command not found") || lower.contains("enoent: missing binary")
                || lower.contains("is not recognized as an internal or external command")
                || lower.contains("is not recognized as the name of a cmdlet")
                || (lower.contains("execvp()") && lower.contains("no such file"))
                || (lower.contains("spawn ") && lower.contains(" enoent"))) {
            return true;
        }
        if (lower.contains("→ exit 127") || lower.contains("exit=127") || lower.contains("退出码: 127")) {
            return true;
        }
        return (lower.contains("→ exit 71") || lower.contains("exit=71") || lower.contains("退出码: 71"))
                && (lower.contains("execvp") || lower.contains("no such file"));
    }

    /** 按优先级依次识别嵌套沙箱/PTY、离线缺包、JDK/Node 版本错配、网络隔离四类硬环境限制 */
    private static Optional<EnvironmentConstraint> detectEnvironmentConstraintLower(String lower) {
        // 1. 嵌套沙箱 / Electron Helper / PTY 分配受限：原样重试必挂，必须切替代路径
        if (isNestedSandboxOrPtyFailure(lower)) {
            return Optional.of(new EnvironmentConstraint("nested-sandbox", "嵌套 OS 沙箱、Electron Helper 沙箱或 PTY 分配受限",
                    "禁止原样重试嵌套沙箱、Electron 或 PTY 命令；改跑无嵌套沙箱的定向单测、为 Electron/Chromium 附加 --no-sandbox 或改用非 PTY 批处理模式，并在交付中说明外层沙箱限制。"));
        }

        // 2. 离线构建缺少本地缓存包
        if (isOfflineDependencyMissing(lower)) {
            return Optional.of(new EnvironmentConstraint("offline-dependency", "离线模式缺少本地依赖缓存（Maven -o / npm offline）",
                    "离线缓存缺少该依赖包，原样重跑离线构建不会恢复；请检查本机依赖缓存目录（~/.m2、pnpm/npm cache）、切回在线拉取或改跑已有缓存的定向模块测试，勿误改业务代码。"));
        }

        // 3. 宿主机 JDK 或 Node 版本与工程要求不匹配
        if (isRuntimeVersionMismatch(lower)) {
            return Optional.of(new EnvironmentConstraint("runtime-version-mismatch", "JDK 或 Node 运行时版本与项目要求不匹配",
                    "该失败属于宿主机 JDK/Node 版本不匹配而非业务代码缺陷；请核对 java -version / JAVA_HOME 或 node -v，切换到项目要求的工具链版本后再验证，勿原样重试或误改业务代码。"));
        }

        // 4. 沙箱/容器禁用外网或 LAN 网络隔离
        if (isNetworkOrLanIsolated(lower)) {
            return Optional.of(new EnvironmentConstraint("network-isolation", "LAN 或外网网络隔离受限",
                    "当前环境处于网络/LAN 隔离受限状态，原样重连不会恢复；请改用离线模式、本地镜像/Mock 或工作区内已有依赖验证，确需受控访问请说明受限地址与原因。"));
        }
        return Optional.empty();
    }

    /** 检测嵌套沙箱或伪终端（PTY）分配受限特征 */
    private static boolean isNestedSandboxOrPtyFailure(String lower) {
        if (containsAny(lower, NESTED_SANDBOX_DIRECT_MARKERS) || containsAny(lower, PTY_DIRECT_MARKERS)) {
            return true;
        }
        return isOsSandboxNestedBlocked(lower) || isElectronOrPtyBlocked(lower);
    }

    /** 识别 macOS sandbox-exec、Linux bwrap 与 Chromium namespace 嵌套沙箱拒绝 */
    private static boolean isOsSandboxNestedBlocked(String lower) {
        boolean seatbelt = lower.contains("sandbox-exec") && (lower.contains("operation not permitted")
                || lower.contains("sandbox_apply") || lower.contains("sandbox_init"));
        boolean bwrap = lower.contains("bwrap:")
                && (lower.contains("operation not permitted") || lower.contains("no permissions to creating new namespace")
                        || lower.contains("setting up uid map") || lower.contains("permission denied"));
        boolean chromium = (lower.contains("failed to initialize sandbox")
                || lower.contains("failed to move to new namespace")) && lower.contains("operation not permitted");
        return seatbelt || bwrap || chromium;
    }

    /** 识别 Electron Helper 沙箱崩溃以及 posix_openpt/openpty 等 PTY 系统调用权限报错 */
    private static boolean isElectronOrPtyBlocked(String lower) {
        boolean electronHelper = lower.contains("electron") && lower.contains("helper") && (lower.contains("sandbox")
                || lower.contains("operation not permitted") || lower.contains("sigtrap") || lower.contains("sigabrt"));
        boolean ptyApi = containsAny(lower, PTY_API_MARKERS) && containsAny(lower, PERMISSION_ERROR_MARKERS);
        return electronHelper || ptyApi;
    }

    /** 识别 Maven/npm/pnpm/Cargo 离线模式下本地缓存缺包报错 */
    private static boolean isOfflineDependencyMissing(String lower) {
        if (containsAny(lower, OFFLINE_DEP_DIRECT_MARKERS)) {
            return true;
        }
        if (lower.contains("in offline mode") && (lower.contains("cannot access") || lower.contains("artifact")
                || lower.contains("could not resolve") || lower.contains("not available"))) {
            return true;
        }
        return lower.contains("offline")
                && (lower.contains("not in cache") || lower.contains("cannot update the crates.io index")
                        || lower.contains("requires an internet connection"));
    }

    /** 综合判断是否属于 JDK 或 Node 版本不匹配 */
    private static boolean isRuntimeVersionMismatch(String lower) {
        return isJdkVersionMismatch(lower) || isNodeVersionMismatch(lower);
    }

    /** 识别字节码版本不兼容、maven-enforcer 校验失败及 javac --release/source/target 不支持等 JDK 错配 */
    private static boolean isJdkVersionMismatch(String lower) {
        // 先匹配直白错误文案（UnsupportedClassVersionError、无效发行版本等）
        if (containsAny(lower, JDK_MISMATCH_MARKERS)) {
            return true;
        }

        // 再匹配 Maven enforcer 插件的 requireJavaVersion 校验报错
        if (lower.contains("maven-enforcer-plugin") && lower.contains("requirejavaversion")) {
            return true;
        }
        if (lower.contains("detected jdk version") && lower.contains("not in the allowed range")) {
            return true;
        }

        // 最后匹配 javac 对 --release / -source / -target 不支持的组合报错
        if (lower.contains("release version") && lower.contains("not supported")) {
            return true;
        }
        return (lower.contains("source option") || lower.contains("target option"))
                && lower.contains("is no longer supported");
    }

    /** 识别 EBADENGINE、pnpm unsupported engine 等 Node 运行时版本错配 */
    private static boolean isNodeVersionMismatch(String lower) {
        if (containsAny(lower, NODE_MISMATCH_MARKERS)) {
            return true;
        }
        if (lower.contains("unsupported engine")
                && (lower.contains("node") || lower.contains("wanted:") || lower.contains("current:"))) {
            return true;
        }
        return lower.contains("node.js version")
                && (lower.contains("is not supported") || lower.contains("required") || lower.contains("expected"));
    }

    /** 识别沙箱禁网、DNS 不可达、访问远端仓库/私网被拒等网络隔离报错 */
    private static boolean isNetworkOrLanIsolated(String lower) {
        if (containsAny(lower, NETWORK_ISOLATION_DIRECT_MARKERS)) {
            return true;
        }
        boolean refusedRemote = (lower.contains("econnrefused") || lower.contains("connection refused"))
                && containsAny(lower, REMOTE_OR_LAN_HOSTS);
        boolean lanBlocked = lower.contains("lan") && (lower.contains("blocked") || lower.contains("isolated")
                || lower.contains("restricted") || lower.contains("unreachable"));
        return refusedRemote || lanBlocked;
    }

    /** 线性判断文本是否包含候选特征列表里的任意一条 */
    private static boolean containsAny(String haystack, List<String> needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** 从指定下标向前读最多 5 位数字并校验合法端口范围（1..65535），紧跟字母数字的假端口一律丢弃 */
    private static int parsePortAt(String text, int start) {
        int end = start;
        while (end < text.length() && end - start < 5 && Character.isDigit(text.charAt(end))) {
            end++;
        }
        if (end == start) {
            return -1;
        }
        if (end < text.length() && Character.isLetterOrDigit(text.charAt(end))) {
            return -1;
        }
        int value = Integer.parseInt(text.substring(start, end));
        return value >= 1 && value <= 65535 ? value : -1;
    }

    /** 把端口列表拼成 `:8080, :5173` 形式用于提示文案 */
    private static String joinPorts(List<Integer> ports) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ports.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(':').append(ports.get(i));
        }
        return sb.toString();
    }
}
