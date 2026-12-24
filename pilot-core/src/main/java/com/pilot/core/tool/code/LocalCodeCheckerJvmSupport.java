package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.function.Predicate;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.tool.code.LocalCodeChecker.CheckPlan;
import com.pilot.core.tool.code.LocalCodeChecker.DiagnosticEntry;
import com.pilot.core.tool.code.LocalCodeChecker.Kind;
import com.pilot.core.tool.file.JavaSyntaxChecker;
import com.pilot.core.util.HostOs;

/**
 * JVM 构建检查器支持工具：负责 Maven/Gradle 多模块检查计划、JDK 23+ Lombok 注解处理器兜底与主编译中止识别
 */
final class LocalCodeCheckerJvmSupport {

    static final long MAX_BUILD_CONFIG_BYTES = 512L * 1024; // 构建配置文件最大读取字节数

    private static final boolean WINDOWS = HostOs.isWindows(); // 当前宿主是否为 Windows
    private static final String MAVEN_PROC_FULL = "-Dmaven.compiler.proc=full"; // JDK 23+ 显式启用注解处理器的 Maven 参数
    private static final int JDK_IMPLICIT_PROC_OFF_MAJOR = 23; // 默认关闭隐式注解处理的起始 JDK 主版本

    private LocalCodeCheckerJvmSupport() {
    }

    /** 构造 Maven 编译检查计划：优先找多模块聚合根 + mvnw，子模块加 -pl <mod> -am 避免全仓重编 */
    static CheckPlan buildMavenPlan(Path workspace, Path moduleDir, Predicate<String> installed, boolean customRunner) {
        // 先往上找真正聚合该模块的父 POM，并优先用项目自带 mvnw
        Path rootPomDir = findMavenAggregatorRoot(workspace, moduleDir);
        Path wrapper = findWrapper(rootPomDir, WINDOWS ? "mvnw.cmd" : "mvnw");
        if (wrapper == null && !installed.test("mvn")) {
            return null;
        }

        // 用 test-compile 一次覆盖主源码和测试源码；落到子模块时补 -pl/-am 缩小编译范围
        List<String> args = new ArrayList<>();
        args.add("test-compile");
        args.add("-B");
        if (!moduleDir.equals(rootPomDir) && moduleDir.startsWith(rootPomDir)) {
            String moduleRel = rootPomDir.relativize(moduleDir).toString().replace('\\', '/');
            args.add("-pl");
            args.add(moduleRel);
            args.add("-am");
        }
        List<String> cmd = wrapper != null ? LocalCodeCheckerProcess.buildWrapperCommand(wrapper, args)
                : LocalCodeCheckerProcess.buildPathCommand("mvn", args, customRunner);
        return new CheckPlan(Kind.MAVEN, "maven", rootPomDir, cmd, LocalCodeCheckerProcess.BUILD_TIMEOUT_SECONDS);
    }

    /** 构造 Gradle 编译检查计划：按 settings.gradle 定位根工程，按后缀区分 compileTestKotlin / compileTestJava */
    static CheckPlan buildGradlePlan(Path workspace, Path moduleDir, Path target, Predicate<String> installed,
            boolean customRunner) {
        // 找含 settings.gradle 的工程根和 gradlew，避免在子模块里跑丢了根配置
        Path settingsDir = findAncestorWithAny(workspace, moduleDir, List.of("settings.gradle.kts", "settings.gradle"));
        Path rootDir = settingsDir != null ? settingsDir : moduleDir;
        Path wrapper = findWrapper(rootDir, WINDOWS ? "gradlew.bat" : "gradlew");
        if (wrapper == null && !installed.test("gradle")) {
            return null;
        }

        // Kotlin 文件走 compileTestKotlin，其余走 compileTestJava，子模块拼出 :sub:task 路径
        boolean kotlinTarget = target != null && target.getFileName() != null
                && (target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kt")
                        || target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kts"));
        String baseTask = kotlinTarget ? "compileTestKotlin" : "compileTestJava";
        String task = resolveGradleTask(rootDir, moduleDir, baseTask);
        List<String> args = List.of(task, "--console=plain");
        List<String> cmd = wrapper != null ? LocalCodeCheckerProcess.buildWrapperCommand(wrapper, args)
                : LocalCodeCheckerProcess.buildPathCommand("gradle", args, customRunner);
        return new CheckPlan(Kind.GRADLE, "gradle", rootDir, cmd, LocalCodeCheckerProcess.BUILD_TIMEOUT_SECONDS);
    }

    private static String resolveGradleTask(Path rootDir, Path moduleDir, String baseTask) {
        if (moduleDir.equals(rootDir) || !moduleDir.startsWith(rootDir)) return baseTask;
        String rel = rootDir.relativize(moduleDir).toString().replace('\\', '/');
        return rel.isBlank() ? baseTask : ":" + rel.replace('/', ':') + ":" + baseTask;
    }

    /**
     * 启动检查器前对齐项目 JDK、开启增量保护，并在 JDK 23+ 遇无显式处理器路径的 Lombok Maven 工程时附加 -Dmaven.compiler.proc=full
     */
    static List<String> prepareProcessEnvironmentAndCommand(Path directory, List<String> command,
            Map<String, String> environment) {
        // 1. 先对齐项目声明的 JDK 环境变量并注入 Maven 增量保护参数
        BuildToolEnvironment.applyTo(environment, command, directory);
        BuildToolEnvironment.applyMavenIncrementalGuard(environment, command, directory);
        if (directory == null || command == null || command.isEmpty() || !isMavenCommand(command)) {
            return command;
        }

        // 2. JDK 23 起默认关闭隐式注解处理器；若项目用了 Lombok 且没配 annotationProcessorPaths，自动补 -Dmaven.compiler.proc=full
        int effectiveMajor = BuildToolEnvironment.effectiveJavaMajor(environment);
        if (effectiveMajor < JDK_IMPLICIT_PROC_OFF_MAJOR) {
            return command;
        }
        if (command.stream().anyMatch(arg -> arg != null && arg.startsWith("-Dmaven.compiler.proc="))) {
            return command;
        }
        if (hasLombokDependency(directory, command) && !hasAnnotationProcessorPaths(directory, command)) {
            List<String> augmented = new ArrayList<>(command);
            augmented.add(MAVEN_PROC_FULL);
            return List.copyOf(augmented);
        }
        return command;
    }

    static boolean isJvmTestSource(String relativeSlashPath) {
        String lower = relativeSlashPath.toLowerCase(Locale.ROOT);
        return lower.startsWith("src/test/") || lower.contains("/src/test/");
    }

    /** 判断 Maven/Gradle 是否在主源码阶段就编译失败并中止，导致测试源码根本没机会被编译 */
    static boolean mainCompileAbortedBeforeTestCompile(Kind kind, String output, List<DiagnosticEntry> parsed) {
        // 只有 Maven/Gradle 且主源码确实报错时才可能拦住后续 testCompile
        if (kind != Kind.MAVEN && kind != Kind.GRADLE) {
            return false;
        }
        boolean hasMainError = parsed.stream().anyMatch(entry -> !isJvmTestSource(entry.path()));
        if (!hasMainError) {
            return false;
        }

        // 检查构建日志里有没有走到 testCompile 阶段；没走到说明测试文件压根没被校验过
        String text = output == null ? "" : output;
        if (kind == Kind.MAVEN) {
            boolean ranTestCompile = text.contains("testCompile") || text.contains("default-testCompile")
                    || text.contains("/test-classes") || text.contains("\\test-classes");
            return !ranTestCompile;
        }
        boolean ranTestCompile = text.contains("compileTestJava") || text.contains("compileTestKotlin");
        return !ranTestCompile || text.contains(":compileJava FAILED") || text.contains(":compileKotlin FAILED");
    }

    /** 识别“项目要老 JDK + 用了 Lombok，但本机只有 JDK 23+”的经典环境错配，给出明确排障提示 */
    static String detectLombokJdkMismatchNotice(CheckPlan plan, List<DiagnosticEntry> parsed, String output) {
        // 先确认是声明了老版本 JDK 且依赖 Lombok 的 Maven 工程
        if (plan.getKind() != Kind.MAVEN || plan.getWorkingDir() == null) {
            return "";
        }
        OptionalInt required = BuildToolEnvironment.detectProjectJavaMajor(plan.getWorkingDir());
        if (required.isEmpty() || required.getAsInt() >= JDK_IMPLICIT_PROC_OFF_MAJOR) {
            return "";
        }
        if (!hasLombokDependency(plan.getWorkingDir(), plan.getCommand())) {
            return "";
        }

        // 再看输出里有没有典型 Lombok 失效症状（找不到 getter/log 符号或 TypeTag :: UNKNOWN）
        boolean lombokSymptom = parsed.stream()
                .anyMatch(e -> e.message().contains("cannot find symbol") || e.message().contains("找不到符号")
                        || e.message().contains("TypeTag"))
                || (output != null && (output.contains("TypeTag :: UNKNOWN") || output.contains("lombok")));
        if (!lombokSymptom) {
            return "";
        }

        // 仅当实际跑在 JDK 23+ 且本机确实装不到目标 JDK 时才弹环境警告
        int effective = BuildToolEnvironment.effectiveJavaMajor(System.getenv());
        if (effective < JDK_IMPLICIT_PROC_OFF_MAJOR) {
            return "";
        }
        if (ProjectToolchainResolver.findInstalledJdk(required.getAsInt()).isPresent()) {
            return "";
        }
        return "WARNING: 项目声明 JDK " + required.getAsInt() + " 且依赖 Lombok，但本机未找到对应 JDK，当前以 JDK " + effective
                + " 运行（已自动尝试附加 " + MAVEN_PROC_FULL + "）；请安装 JDK " + required.getAsInt() + " 或升级 Lombok 版本。";
    }

    static Path findAncestorWith(Path workspace, Path startDir, String fileName) {
        return findAncestorWithAny(workspace, startDir, List.of(fileName));
    }

    /** 从 startDir 逐级向上找到第一个包含指定任意文件名的目录，绝不越出 workspace */
    static Path findAncestorWithAny(Path workspace, Path startDir, List<String> fileNames) {
        Path cursor = startDir;
        while (cursor != null && cursor.startsWith(workspace)) {
            if (hasAnyFile(cursor, fileNames)) return cursor;
            if (cursor.equals(workspace)) break;
            cursor = cursor.getParent();
        }
        return null;
    }

    private static boolean hasAnyFile(Path dir, List<String> fileNames) {
        for (String fileName : fileNames) {
            if (Files.exists(dir.resolve(fileName))) return true;
        }
        return false;
    }

    /**
     * 向上查找真正通过 modules 声明聚合当前模块的顶层父 POM，避免把无关祖先 POM 误当聚合根
     */
    private static Path findMavenAggregatorRoot(Path workspace, Path moduleDir) {
        // 逐级检查上层 pom.xml 的 <modules> 是否真包含当前目录，直到工作区顶层
        Path root = moduleDir;
        Path cursor = moduleDir.getParent();
        while (cursor != null && cursor.startsWith(workspace)) {
            Path pom = cursor.resolve("pom.xml");
            if (Files.isRegularFile(pom) && pomDeclaresModule(pom, cursor, root)) {
                root = cursor;
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return root;
    }

    /** 解析 pom.xml 的 <modules> 节点，判断 childDir 是否归属于其中一个声明的子模块 */
    private static boolean pomDeclaresModule(Path pomFile, Path pomDir, Path childDir) {
        // 先去掉 XML 注释，防止被注释掉的 <module> 造成误认
        String xml = readXmlWithoutComments(pomFile);
        int modulesStart = xml.indexOf("<modules>");
        if (modulesStart < 0) return false;

        // 逐个解析 <module>...</module> 路径，比对是否与目标子模块重合或其父目录
        Path normalizedChild = childDir.toAbsolutePath().normalize();
        int pos = modulesStart;
        while (pos < xml.length()) {
            int open = xml.indexOf("<module>", pos);
            if (open < 0) break;
            int valueStart = open + "<module>".length();
            int close = xml.indexOf("</module>", valueStart);
            if (close < 0) break;
            String declared = xml.substring(valueStart, close).strip().replace('\\', '/');
            pos = close + "</module>".length();
            if (declared.isEmpty()) continue;
            Path candidate = pomDir.resolve(declared).toAbsolutePath().normalize();
            if (normalizedChild.equals(candidate) || normalizedChild.startsWith(candidate)) return true;
        }
        return false;
    }

    private static Path findWrapper(Path rootDir, String fileName) {
        Path candidate = rootDir.resolve(fileName);
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    /** 判断命令行里是否包含 mvn / mvnw 可执行名 */
    private static boolean isMavenCommand(List<String> command) {
        for (String token : command) {
            if (token == null) {
                continue;
            }
            String lower = token.replace('\\', '/').toLowerCase(Locale.ROOT);
            int slash = lower.lastIndexOf('/');
            String name = slash >= 0 ? lower.substring(slash + 1) : lower;
            if ("mvn".equals(name) || "mvn.cmd".equals(name) || "mvnw".equals(name) || "mvnw.cmd".equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLombokDependency(Path directory, List<String> command) {
        for (Path pom : candidateMavenPoms(directory, command)) {
            String xml = readXmlWithoutComments(pom);
            if (xml.contains("org.projectlombok") || xml.contains("<artifactId>lombok</artifactId>")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnnotationProcessorPaths(Path directory, List<String> command) {
        for (Path pom : candidateMavenPoms(directory, command)) {
            if (readXmlWithoutComments(pom).contains("<annotationProcessorPaths>")) {
                return true;
            }
        }
        return false;
    }

    /** 收集本次 Maven 命令涉及的根目录 pom.xml 以及 -pl/--projects 指定的子模块 pom.xml */
    private static List<Path> candidateMavenPoms(Path directory, List<String> command) {
        // 先加入当前工作目录的根 pom.xml
        List<Path> poms = new ArrayList<>();
        if (directory == null) {
            return poms;
        }
        Path rootPom = directory.resolve("pom.xml");
        if (Files.isRegularFile(rootPom)) {
            poms.add(rootPom);
        }
        if (command == null) {
            return poms;
        }

        // 再把命令行 -pl / --projects 选中的子模块 pom.xml 一并纳入检查
        for (int i = 0; i < command.size(); i++) {
            String modArg = extractProjectListArg(command, i);
            if (modArg != null) addSubmodulePoms(directory, modArg, poms);
        }
        return poms;
    }

    private static String extractProjectListArg(List<String> command, int index) {
        String tok = command.get(index);
        if (("-pl".equals(tok) || "--projects".equals(tok)) && index + 1 < command.size()) {
            return command.get(index + 1);
        }
        if (tok != null && (tok.startsWith("-pl=") || tok.startsWith("--projects="))) {
            return tok.substring(tok.indexOf('=') + 1);
        }
        return null;
    }

    private static void addSubmodulePoms(Path directory, String modArg, List<Path> poms) {
        for (String mod : modArg.split(",")) {
            String clean = mod.strip();
            if (clean.isEmpty()) continue;
            Path subPom = directory.resolve(clean).resolve("pom.xml").normalize();
            if (subPom.startsWith(directory) && Files.isRegularFile(subPom)) poms.add(subPom);
        }
    }

    private static String readXmlWithoutComments(Path pom) {
        try {
            if (!Files.isRegularFile(pom) || Files.size(pom) > MAX_BUILD_CONFIG_BYTES) {
                return "";
            }
            return JavaSyntaxChecker.stripXmlComments(Files.readString(pom));
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }
}
