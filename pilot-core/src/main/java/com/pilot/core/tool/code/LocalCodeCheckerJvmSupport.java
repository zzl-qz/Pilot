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

    static CheckPlan buildMavenPlan(Path workspace, Path moduleDir, Predicate<String> installed, boolean customRunner) {
        Path rootPomDir = findMavenAggregatorRoot(workspace, moduleDir);
        Path wrapper = findWrapper(rootPomDir, WINDOWS ? "mvnw.cmd" : "mvnw");
        if (wrapper == null && !installed.test("mvn")) {
            return null;
        }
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

    static CheckPlan buildGradlePlan(Path workspace, Path moduleDir, Path target, Predicate<String> installed,
            boolean customRunner) {
        Path settingsDir = findAncestorWithAny(workspace, moduleDir, List.of("settings.gradle.kts", "settings.gradle"));
        Path rootDir = settingsDir != null ? settingsDir : moduleDir;
        Path wrapper = findWrapper(rootDir, WINDOWS ? "gradlew.bat" : "gradlew");
        if (wrapper == null && !installed.test("gradle")) {
            return null;
        }
        boolean kotlinTarget = target != null && target.getFileName() != null
                && (target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kt")
                        || target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kts"));
        String baseTask = kotlinTarget ? "compileTestKotlin" : "compileTestJava";
        String task = baseTask;
        if (!moduleDir.equals(rootDir) && moduleDir.startsWith(rootDir)) {
            String rel = rootDir.relativize(moduleDir).toString().replace('\\', '/');
            if (!rel.isBlank()) {
                task = ":" + rel.replace('/', ':') + ":" + baseTask;
            }
        }
        List<String> args = List.of(task, "--console=plain");
        List<String> cmd = wrapper != null ? LocalCodeCheckerProcess.buildWrapperCommand(wrapper, args)
                : LocalCodeCheckerProcess.buildPathCommand("gradle", args, customRunner);
        return new CheckPlan(Kind.GRADLE, "gradle", rootDir, cmd, LocalCodeCheckerProcess.BUILD_TIMEOUT_SECONDS);
    }

    /**
     * 启动检查器前对齐项目 JDK、开启增量保护，并在 JDK 23+ 遇无显式处理器路径的 Lombok Maven 工程时附加 -Dmaven.compiler.proc=full
     */
    static List<String> prepareProcessEnvironmentAndCommand(Path directory, List<String> command,
            Map<String, String> environment) {
        BuildToolEnvironment.applyTo(environment, command, directory);
        BuildToolEnvironment.applyMavenIncrementalGuard(environment, command, directory);
        if (directory == null || command == null || command.isEmpty() || !isMavenCommand(command)) {
            return command;
        }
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

    static boolean mainCompileAbortedBeforeTestCompile(Kind kind, String output, List<DiagnosticEntry> parsed) {
        if (kind != Kind.MAVEN && kind != Kind.GRADLE) {
            return false;
        }
        boolean hasMainError = parsed.stream().anyMatch(entry -> !isJvmTestSource(entry.path()));
        if (!hasMainError) {
            return false;
        }
        String text = output == null ? "" : output;
        if (kind == Kind.MAVEN) {
            boolean ranTestCompile = text.contains("testCompile") || text.contains("default-testCompile")
                    || text.contains("/test-classes") || text.contains("\\test-classes");
            return !ranTestCompile;
        }
        boolean ranTestCompile = text.contains("compileTestJava") || text.contains("compileTestKotlin");
        return !ranTestCompile || text.contains(":compileJava FAILED") || text.contains(":compileKotlin FAILED");
    }

    static String detectLombokJdkMismatchNotice(CheckPlan plan, List<DiagnosticEntry> parsed, String output) {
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
        boolean lombokSymptom = parsed.stream()
                .anyMatch(e -> e.message().contains("cannot find symbol") || e.message().contains("找不到符号")
                        || e.message().contains("TypeTag"))
                || (output != null && (output.contains("TypeTag :: UNKNOWN") || output.contains("lombok")));
        if (!lombokSymptom) {
            return "";
        }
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

    static Path findAncestorWithAny(Path workspace, Path startDir, List<String> fileNames) {
        Path cursor = startDir;
        while (cursor != null && cursor.startsWith(workspace)) {
            for (String fileName : fileNames) {
                if (Files.exists(cursor.resolve(fileName))) {
                    return cursor;
                }
            }
            if (cursor.equals(workspace)) {
                break;
            }
            cursor = cursor.getParent();
        }
        return null;
    }

    /**
     * 向上查找真正通过 modules 声明聚合当前模块的顶层父 POM，避免把无关祖先 POM 误当聚合根
     */
    private static Path findMavenAggregatorRoot(Path workspace, Path moduleDir) {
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

    private static boolean pomDeclaresModule(Path pomFile, Path pomDir, Path childDir) {
        try {
            if (!Files.isRegularFile(pomFile) || Files.size(pomFile) > MAX_BUILD_CONFIG_BYTES) {
                return false;
            }
            String xml = JavaSyntaxChecker.stripXmlComments(Files.readString(pomFile));
            int modulesStart = xml.indexOf("<modules>");
            if (modulesStart < 0) {
                return false;
            }
            Path normalizedChild = childDir.toAbsolutePath().normalize();
            int pos = modulesStart;
            while (pos < xml.length()) {
                int open = xml.indexOf("<module>", pos);
                if (open < 0) {
                    break;
                }
                int valueStart = open + "<module>".length();
                int close = xml.indexOf("</module>", valueStart);
                if (close < 0) {
                    break;
                }
                String declared = xml.substring(valueStart, close).strip().replace('\\', '/');
                if (!declared.isEmpty()) {
                    Path candidate = pomDir.resolve(declared).toAbsolutePath().normalize();
                    if (normalizedChild.equals(candidate) || normalizedChild.startsWith(candidate)) {
                        return true;
                    }
                }
                pos = close + "</module>".length();
            }
            return false;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static Path findWrapper(Path rootDir, String fileName) {
        Path candidate = rootDir.resolve(fileName);
        return Files.isRegularFile(candidate) ? candidate : null;
    }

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

    private static List<Path> candidateMavenPoms(Path directory, List<String> command) {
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
        for (int i = 0; i < command.size(); i++) {
            String tok = command.get(i);
            String modArg = null;
            if (("-pl".equals(tok) || "--projects".equals(tok)) && i + 1 < command.size()) {
                modArg = command.get(i + 1);
            } else if (tok != null && (tok.startsWith("-pl=") || tok.startsWith("--projects="))) {
                modArg = tok.substring(tok.indexOf('=') + 1);
            }
            if (modArg == null) {
                continue;
            }
            for (String mod : modArg.split(",")) {
                String clean = mod.strip();
                if (!clean.isEmpty()) {
                    Path subPom = directory.resolve(clean).resolve("pom.xml").normalize();
                    if (subPom.startsWith(directory) && Files.isRegularFile(subPom)) {
                        poms.add(subPom);
                    }
                }
            }
        }
        return poms;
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
