package com.pilot.server.ide.run;

import static com.pilot.server.ide.run.BuildModuleScanner.MAX_CONFIG_FILE_BYTES;
import static com.pilot.server.ide.run.BuildModuleScanner.firstExistingFile;
import static com.pilot.server.ide.run.BuildModuleScanner.isRegularNonLink;
import static com.pilot.server.ide.run.BuildModuleScanner.readBoundedUtf8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.workspace.PathValidator;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Maven / Gradle 与 Java 入口扫描器：负责多模块构建根探测、跨平台包装脚本解析以及 Spring Boot / Java Main 入口识别。
 */
@Slf4j
final class JavaRunConfigurationScanner {

    private static final int MAX_JAVA_SCAN_DEPTH = 16; // Java 源码树最大扫描目录深度
    private static final int MAX_JAVA_MAINS_PER_MODULE = 12; // 单模块最多收录的 Java 主入口数
    private static final int MAX_JAVA_FILE_BYTES = 256 * 1024; // 单文件源码读取上限 256 KiB
    private static final String SPRING_BOOT_GRADLE_PLUGIN = "org.springframework.boot"; // Gradle Spring Boot 插件标识

    private static final Pattern PACKAGE_DECL =
        Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)\\s*;"); // Java 包声明匹配
    private static final Pattern SPRING_BOOT_ANNOTATION =
        Pattern.compile("@(?:org\\.springframework\\.boot\\.autoconfigure\\.)?SpringBootApplication\\b"); // Spring Boot 注解匹配
    private static final Pattern JAVA_MAIN_METHOD = Pattern
        .compile("\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String(?:\\s*\\[\\s*\\]|\\s*\\.\\.\\.)\\s+\\w+\\s*\\)"
            + "|\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String\\s+\\w+\\s*\\[\\s*\\]\\s*\\)"); // 标准 main 方法签名匹配

    private JavaRunConfigurationScanner() {
    }

    /** 探测 Maven 工程（含嵌套子模块与一级子目录兜底），返回是否发现 Maven 工程。 */
    static boolean detectMaven(Path root, PathValidator validator, boolean windows, Set<String> ignoredDirs,
        AtomicInteger scanBudget, Map<String, RunConfiguration> configs) {
        List<Path> mavenRoots = BuildModuleScanner.findMavenRoots(root, ignoredDirs);
        if (mavenRoots.isEmpty()) {
            return false;
        }
        for (Path projectDir : mavenRoots) {
            String workdirRel = RunConfiguration.normalizeRelativePath(root.relativize(projectDir).toString());
            // 命令从 Maven 项目根目录执行，子模块通过 -pl 指定。
            String mvn = resolveWrapper(projectDir, windows, "mvnw.cmd", "./mvnw", "mvnw", "mvn");
            for (String subMod : BuildModuleScanner.collectMavenModules(projectDir, validator, ignoredDirs)) {
                Path modDir = subMod.isEmpty() ? projectDir : projectDir.resolve(subMod);
                String fullMod = RunConfigurationDetector.joinRel(workdirRel, subMod);
                scanMavenEntries(new MavenTarget(root, modDir, workdirRel, subMod, fullMod, mvn), scanBudget, configs);
            }
            // 入口要按模块找，测试和编译则给每个 Maven 项目各留一份。
            String prefix = workdirRel.isEmpty() ? "auto:maven" : "auto:maven:" + RunConfiguration.slug(workdirRel);
            String suffix = workdirRel.isEmpty() ? "" : " (" + workdirRel + ")";
            String src = RunConfigurationDetector.joinRel(workdirRel, "pom.xml");
            RunConfigurationDetector.addAuto(configs, prefix + ":test", "Maven Test" + suffix,
                RunConfiguration.KIND_MAVEN, mvn + " test", workdirRel, src);
            RunConfigurationDetector.addAuto(configs, prefix + ":compile", "Maven Compile" + suffix,
                RunConfiguration.KIND_MAVEN, mvn + " compile", workdirRel, src);
        }
        return true;
    }

    /** 探测 Gradle 工程（含多项目 settings.gradle 子模块与跨平台 gradlew 包装器）。 */
    static void detectGradle(Path root, PathValidator validator, boolean hasMaven, boolean windows,
        Set<String> ignoredDirs, AtomicInteger scanBudget, Map<String, RunConfiguration> configs) {
        for (Path projectDir : BuildModuleScanner.findGradleRoots(root, ignoredDirs)) {
            String workdirRel = RunConfiguration.normalizeRelativePath(root.relativize(projectDir).toString());
            String sourceFile = firstExistingFile(projectDir,
                List.of("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle"));
            if (sourceFile.isEmpty()) {
                continue;
            }
            String gradle = resolveWrapper(projectDir, windows, "gradlew.bat", "./gradlew", "gradlew", "gradle");
            boolean rootBoot = readBoundedUtf8(projectDir.resolve(sourceFile), MAX_CONFIG_FILE_BYTES)
                .contains(SPRING_BOOT_GRADLE_PLUGIN);

            // 若当前工作区无 Maven 工程，避免重复注册的同时探测 Gradle 子模块中的 Spring Boot 入口
            detectGradleSpringBootEntries(root, projectDir, validator, workdirRel, gradle, hasMaven, scanBudget,
                configs);

            String prefix = workdirRel.isEmpty() ? "auto:gradle" : "auto:gradle:" + RunConfiguration.slug(workdirRel);
            String suffix = workdirRel.isEmpty() ? "" : " (" + workdirRel + ")";
            // Spring Boot 用 bootRun，普通 Gradle 项目走 run，调试参数也不一样。
            String runCmd = gradle + (rootBoot ? " bootRun" : " run");
            String dbgCmd = rootBoot ? runCmd + " \"-Dspring-boot.run.jvmArguments=" + RunConfiguration.JDWP_ARG + "\""
                : runCmd + " --debug-jvm";
            String relSrc = RunConfigurationDetector.joinRel(workdirRel, sourceFile);
            configs.putIfAbsent(prefix + ":run",
                RunConfiguration.builder().id(prefix + ":run").name("Gradle Run" + suffix)
                    .kind(RunConfiguration.KIND_GRADLE).command(runCmd).debugCommand(dbgCmd).workdir(workdirRel)
                    .modulePath(workdirRel).sourceFile(relSrc).debugKind(RunConfiguration.DEBUG_JAVA_JDI)
                    .autoDetected(true).build());
            RunConfigurationDetector.addAuto(configs, prefix + ":test", "Gradle Test" + suffix,
                RunConfiguration.KIND_GRADLE, gradle + " test", workdirRel, relSrc);
        }
    }

    /** 工作区同时带着 Maven 和 Gradle 时，Spring Boot 入口只从 Maven 那边添加。 */
    private static void detectGradleSpringBootEntries(Path root, Path projectDir, PathValidator validator,
        String workdirRel, String gradle, boolean hasMaven, AtomicInteger scanBudget,
        Map<String, RunConfiguration> configs) {
        if (hasMaven) return;
        for (String subMod : BuildModuleScanner.collectGradleModules(projectDir, validator)) {
            Path modDir = subMod.isEmpty() ? projectDir : projectDir.resolve(subMod);
            String taskPrefix = subMod.isEmpty() ? "" : ":" + subMod.replace('/', ':') + ":";
            String fullMod = RunConfigurationDetector.joinRel(workdirRel, subMod);
            scanJavaEntries(root, modDir, scanBudget).stream().filter(JavaEntry::isSpringBoot)
                .forEach(entry -> addSpringBootConfig(configs, workdirRel, fullMod, entry,
                    gradle + " " + taskPrefix + "bootRun", ""));
        }
    }

    /** 每个模块找自己的启动类，工作区里所有模块共用扫描文件数的上限。 */
    static List<JavaEntry> scanJavaEntries(Path root, Path moduleDir, AtomicInteger scanBudget) {
        Path javaRoot = moduleDir.resolve("src").resolve("main").resolve("java");
        if (!Files.isDirectory(javaRoot) || Files.isSymbolicLink(javaRoot) || scanBudget.get() <= 0) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(javaRoot, MAX_JAVA_SCAN_DEPTH)) {
            walk.filter(path -> path.toString().endsWith(".java") && isRegularNonLink(path)).forEach(path -> {
                if (scanBudget.getAndDecrement() > 0) {
                    files.add(path);
                }
            });
        } catch (IOException | RuntimeException error) {
            log.warn("扫描 Java 源码目录失败（{}）：{}", javaRoot, error.getMessage());
        }
        // 先排好文件顺序再限制入口个数，减少目录遍历顺序对结果的影响。
        files.sort(Comparator.comparing(Path::toString));

        List<JavaEntry> entries = new ArrayList<>();
        for (Path javaFile : files) {
            if (entries.size() >= MAX_JAVA_MAINS_PER_MODULE) {
                break;
            }
            JavaEntry parsed = parseJavaEntry(root, javaFile);
            if (parsed != null) {
                entries.add(parsed);
            }
        }
        // 把 Spring Boot 应用放前面，同类入口按完整类名排。
        entries.sort(
            Comparator.comparing((JavaEntry item) -> !item.isSpringBoot()).thenComparing(JavaEntry::getMainClass));
        return entries;
    }

    /** 优先用项目自带的构建脚本，当前平台没有对应脚本时才找系统命令。 */
    static String resolveWrapper(Path root, boolean windows, String winFile, String posixCmd, String posixFile,
        String fallback) {
        if (windows) {
            return isRegularNonLink(root.resolve(winFile)) ? winFile : fallback;
        }
        return isRegularNonLink(root.resolve(posixFile)) ? posixCmd : fallback;
    }

    /** 根据入口类型生成运行和调试命令，子模块还要先把依赖准备好。 */
    private static void scanMavenEntries(MavenTarget target, AtomicInteger scanBudget,
        Map<String, RunConfiguration> configs) {
        List<JavaEntry> entries = scanJavaEntries(target.getRoot(), target.getModuleDir(), scanBudget);
        long bootCount = entries.stream().filter(JavaEntry::isSpringBoot).count();
        String subMod = target.getSubMod();
        // 带空格的模块名要当成 -pl 的一个完整参数。
        String quotedSub = subMod.contains(" ") ? "\"" + subMod + "\"" : subMod;
        String moduleFlag = subMod.isEmpty() ? "" : " -pl " + quotedSub;
        String compileBefore = target.getMvn() + (subMod.isEmpty() ? "" : " -pl " + quotedSub + " -am")
            + " -DskipTests compile";
        String bootBefore = subMod.isEmpty() ? "" : target.getMvn() + " -pl " + quotedSub + " -am -DskipTests install";

        for (JavaEntry entry : entries) {
            if (entry.isSpringBoot()) {
                // 同一模块有多个启动类时，才需要告诉插件具体运行哪个。
                String mainFlag = bootCount > 1 ? " \"-Dspring-boot.run.main-class=" + entry.getMainClass() + "\"" : "";
                addSpringBootConfig(configs, target.getWorkdirRel(), target.getFullMod(), entry,
                    target.getMvn() + moduleFlag + " spring-boot:run" + mainFlag, bootBefore);
                continue;
            }
            String id = RunConfigurationDetector.autoScopedId("auto:java_main", target.getFullMod(),
                entry.getMainClass());
            String runCmd = target.getMvn() + moduleFlag + " exec:java \"-Dexec.mainClass=" + entry.getMainClass()
                + "\"";
            // 调试时单独启动 Java 进程，让调试器连到应用本身。
            String dbgCmd = target.getMvn() + moduleFlag + " exec:exec \"-Dexec.executable=java\" \"-Dexec.args="
                + RunConfiguration.JDWP_ARG + " -classpath %classpath " + entry.getMainClass() + "\"";
            configs.putIfAbsent(id,
                RunConfiguration.builder().id(id).name("Java Main: " + entry.getSimpleName())
                    .kind(RunConfiguration.KIND_JAVA_MAIN).command(runCmd).debugCommand(dbgCmd)
                    .workdir(target.getWorkdirRel()).beforeLaunchCommand(compileBefore).mainClass(entry.getMainClass())
                    .modulePath(target.getFullMod()).sourceFile(entry.getSourceFile())
                    .debugKind(RunConfiguration.DEBUG_JAVA_JDI).autoDetected(true).build());
        }
    }

    /** 同名启动类可能分布在不同模块，配置 ID 要把模块路径也算进去。 */
    private static void addSpringBootConfig(Map<String, RunConfiguration> configs, String workdirRel, String moduleRel,
        JavaEntry entry, String runCommand, String beforeLaunchCommand) {
        String id = RunConfigurationDetector.autoScopedId("auto:spring_boot", moduleRel, entry.getMainClass());
        String dbgCmd = runCommand + " \"-Dspring-boot.run.jvmArguments=" + RunConfiguration.JDWP_ARG + "\"";
        configs.putIfAbsent(id,
            RunConfiguration.builder().id(id).name("Spring Boot: " + entry.getSimpleName())
                .kind(RunConfiguration.KIND_SPRING_BOOT).command(runCommand).debugCommand(dbgCmd).workdir(workdirRel)
                .beforeLaunchCommand(beforeLaunchCommand).mainClass(entry.getMainClass()).modulePath(moduleRel)
                .sourceFile(entry.getSourceFile()).debugKind(RunConfiguration.DEBUG_JAVA_JDI).autoDetected(true)
                .build());
    }

    /** 根据入口注解或 main 方法判断这份源码能不能直接运行。 */
    private static JavaEntry parseJavaEntry(Path root, Path javaFile) {
        String raw = readBoundedUtf8(javaFile, MAX_JAVA_FILE_BYTES);
        if (raw.isBlank()) {
            return null;
        }
        // 注释和字符串里可能放了完整的示例代码，先去掉再匹配。
        String code = JavaSourceStripper.stripCommentsAndStrings(raw);
        boolean isSpringBoot = SPRING_BOOT_ANNOTATION.matcher(code).find();
        if (!isSpringBoot && !JAVA_MAIN_METHOD.matcher(code).find()) {
            return null;
        }
        String fileName = javaFile.getFileName().toString();
        String simpleName = fileName.substring(0, fileName.length() - ".java".length());
        // 启动命令需要包名和类名，编辑器跳转则需要实际的相对路径。
        Matcher pkgMatcher = PACKAGE_DECL.matcher(code);
        String fqcn = pkgMatcher.find() ? pkgMatcher.group(1) + "." + simpleName : simpleName;
        String sourceFile = RunConfiguration.normalizeRelativePath(root.relativize(javaFile).toString());
        return new JavaEntry(simpleName, fqcn, sourceFile, isSpringBoot);
    }

    @Getter
    static class MavenTarget {
        private final Path root; // 工作区根目录
        private final Path moduleDir; // 当前子模块绝对路径
        private final String workdirRel; // Maven 工程相对工作区的目录
        private final String subMod; // 相对 Maven 工程的子模块路径
        private final String fullMod; // 相对工作区的完整模块路径
        private final String mvn; // 跨平台 Maven 命令或包装脚本

        MavenTarget(Path root, Path moduleDir, String workdirRel, String subMod, String fullMod, String mvn) {
            this.root = root;
            this.moduleDir = moduleDir;
            this.workdirRel = workdirRel;
            this.subMod = subMod;
            this.fullMod = fullMod;
            this.mvn = mvn;
        }
    }

    @Getter
    static class JavaEntry {
        private final String simpleName; // 类简单名
        private final String mainClass; // 完整类名（含包名）
        private final String sourceFile; // 源码相对路径
        private final boolean springBoot; // 是否标注 @SpringBootApplication

        JavaEntry(String simpleName, String mainClass, String sourceFile, boolean springBoot) {
            this.simpleName = simpleName;
            this.mainClass = mainClass;
            this.sourceFile = sourceFile;
            this.springBoot = springBoot;
        }
    }
}
