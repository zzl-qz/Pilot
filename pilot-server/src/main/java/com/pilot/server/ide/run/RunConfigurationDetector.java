package com.pilot.server.ide.run;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Service;

import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;

import lombok.extern.slf4j.Slf4j;

/**
 * 零配置多语言运行配置自动探测器：编排 Maven / Gradle / Java 与 Node / Python / Go / Rust 扫描器，
 * 并负责同名启动类消歧、全栈与多模块 Compound 建议生成以及默认展示排序。
 */
@Service
@Slf4j
public class RunConfigurationDetector {

    private static final int MAX_SCAN_FILES = 2_000; // 单次探测允许扫描的最大源码文件预算

    static final Set<String> IGNORED_DIRS = Set.of(".git", ".pilot", ".idea", ".vscode", "node_modules", "target",
        "build", "dist", "out", ".gradle", ".mvn", "__pycache__", ".venv", "venv", ".tox", ".mypy_cache",
        ".pytest_cache", "vendor", ".cargo", ".next", ".nuxt", ".turbo", "coverage"); // 探测时跳过的构建与缓存目录

    /** 按当前宿主操作系统自动探测工作区内的全部可执行运行配置。 */
    public List<RunConfiguration> detect(Path workspace) {
        return detect(workspace, HostOs.isWindows());
    }

    /** 显式传入平台标记，便于在任意操作系统上确定性验证 Windows 与 POSIX 命令生成。 */
    public List<RunConfiguration> detect(Path workspace, boolean windows) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        PathValidator validator;
        try {
            validator = new PathValidator(workspace);
        } catch (RuntimeException error) {
            log.warn("工作区无法初始化运行配置探测：{}", error.getMessage());
            return List.of();
        }

        // 1. 依次执行 JVM 构建系统与多语言项目扫描
        Path root = validator.root();
        Map<String, RunConfiguration> configs = new LinkedHashMap<>();
        AtomicInteger scanBudget = new AtomicInteger(MAX_SCAN_FILES);

        // 先探测 Maven，把结果带给 Gradle，避免为同一个启动类添加两份配置。
        boolean hasMaven =
            JavaRunConfigurationScanner.detectMaven(root, validator, windows, IGNORED_DIRS, scanBudget, configs);
        JavaRunConfigurationScanner.detectGradle(root, validator, hasMaven, windows, IGNORED_DIRS, scanBudget, configs);
        PolyglotRunConfigurationScanner.detectNodeProjects(root, IGNORED_DIRS, configs);
        PolyglotRunConfigurationScanner.detectPython(root, windows, configs);
        PolyglotRunConfigurationScanner.detectGoAndRust(root, configs);

        // 2. 重名消歧、自动合成多服务/全栈复合配置并按展示优先级排序
        disambiguateDuplicateNames(configs);
        suggestFullstackCompound(configs);
        List<RunConfiguration> ordered = new ArrayList<>(configs.values());
        ordered.sort(Comparator.comparingInt(RunConfiguration::displayPriority));
        return List.copyOf(ordered);
    }

    /** 两条探测路径认出同一个入口时，保留先发现的那一份。 */
    static void addAuto(Map<String, RunConfiguration> configs, String id, String name, String kind, String command,
        String workdir, String sourceFile) {
        configs.putIfAbsent(id,
            RunConfiguration.builder().id(id).name(name).kind(kind).command(command).workdir(workdir)
                .modulePath(workdir).sourceFile(sourceFile).debugKind(RunConfiguration.DEBUG_NONE).autoDetected(true)
                .build());
    }

    static String joinRel(String parent, String child) {
        if (parent.isEmpty()) {
            return child;
        }
        return child.isEmpty() ? parent : parent + "/" + child;
    }

    /** 同名脚本在不同目录里执行的是不同项目，给 ID 加上所在目录。 */
    static String autoScopedId(String prefix, String scope, String item) {
        return scope.isEmpty() ? prefix + ":" + RunConfiguration.slug(item)
            : prefix + ":" + RunConfiguration.slug(scope) + ":" + RunConfiguration.slug(item);
    }

    /** 多模块仓库若存在同名启动类（例如多个模块都叫 Application），自动追加模块路径后缀消歧。 */
    private static void disambiguateDuplicateNames(Map<String, RunConfiguration> configs) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (RunConfiguration cfg : configs.values()) {
            counts.merge(cfg.name(), 1, Integer::sum);
        }
        // 统计时用原名，改显示名时只加目录，不动组合配置引用的 ID。
        for (Map.Entry<String, RunConfiguration> entry : configs.entrySet()) {
            RunConfiguration cfg = entry.getValue();
            String scope = !cfg.modulePath().isEmpty() ? cfg.modulePath() : cfg.workdir();
            if (counts.getOrDefault(cfg.name(), 0) <= 1 || scope.isEmpty() || cfg.name().contains("(" + scope + ")")) {
                continue;
            }
            entry.setValue(RunConfiguration.builder().id(cfg.id()).name(cfg.name() + " (" + scope + ")")
                .kind(cfg.kind()).command(cfg.command()).debugCommand(cfg.debugCommand()).workdir(cfg.workdir())
                .env(cfg.env()).mainClass(cfg.mainClass()).modulePath(cfg.modulePath())
                .compoundIds(cfg.compoundIds()).autoDetected(cfg.autoDetected()).sourceFile(cfg.sourceFile())
                .debugKind(cfg.debugKind()).beforeLaunchCommand(cfg.beforeLaunchCommand()).build());
        }
    }

    /** 项目里能一起启动的服务，额外提供一个组合入口。 */
    private static void suggestFullstackCompound(Map<String, RunConfiguration> configs) {
        // 给可能存在的前端留一个位置，避免组合超过子项上限。
        List<RunConfiguration> bootServices =
            configs.values().stream().filter(c -> RunConfiguration.KIND_SPRING_BOOT.equals(c.kind()))
                .limit(RunConfiguration.MAX_COMPOUND_CHILDREN - 1).toList();
        RunConfiguration primaryBackend = bootServices.isEmpty() ? pickBackendCandidate(configs) : bootServices.get(0);
        RunConfiguration frontend = pickFrontendCandidate(configs, primaryBackend);

        // 有多个后端时即使找不到前端，也可以单独提供一键启动后端的入口。
        if (bootServices.size() >= 2) {
            List<String> bootIds = bootServices.stream().map(RunConfiguration::id).toList();
            configs.putIfAbsent("auto:compound:all-services",
                RunConfiguration.builder().id("auto:compound:all-services")
                    .name("全部后端服务（" + bootServices.size() + " 个模块）").kind(RunConfiguration.KIND_COMPOUND)
                    .compoundIds(bootIds).debugKind(RunConfiguration.DEBUG_NONE).autoDetected(true).build());
            if (frontend == null) return;
            List<String> fullstackIds = new ArrayList<>(bootIds);
            fullstackIds.add(frontend.id());
            configs.putIfAbsent("auto:compound:fullstack",
                RunConfiguration.builder().id("auto:compound:fullstack")
                    .name("全栈联调（" + bootServices.size() + " 后端 + 前端）").kind(RunConfiguration.KIND_COMPOUND)
                    .compoundIds(List.copyOf(fullstackIds)).debugKind(RunConfiguration.DEBUG_NONE)
                    .autoDetected(true).build());
            return;
        }
        // 只有一个服务时，凑齐前后端才值得另建组合。
        if (primaryBackend == null || frontend == null) {
            return;
        }
        configs.putIfAbsent("auto:compound:fullstack",
            RunConfiguration.builder().id("auto:compound:fullstack").name("全栈联调（后端 + 前端）")
                .kind(RunConfiguration.KIND_COMPOUND).compoundIds(List.of(primaryBackend.id(), frontend.id()))
                .debugKind(RunConfiguration.DEBUG_NONE).autoDetected(true).build());
    }

    private static RunConfiguration pickBackendCandidate(Map<String, RunConfiguration> configs) {
        return configs.values().stream().filter(c -> RunConfiguration.KIND_SPRING_BOOT.equals(c.kind())).findFirst()
            .orElseGet(() -> configs.values().stream().filter(RunConfigurationDetector::isRunnableBackendFallback)
                .findFirst().orElse(null));
    }

    /** 从其他语言选后端时只选能启动应用的配置，排除编译和测试。 */
    private static boolean isRunnableBackendFallback(RunConfiguration config) {
        return switch (config.kind()) {
            case RunConfiguration.KIND_JAVA_MAIN, RunConfiguration.KIND_NODE -> true;
            case RunConfiguration.KIND_GRADLE -> config.id().endsWith(":run");
            case RunConfiguration.KIND_GO -> "auto:go:run".equals(config.id());
            case RunConfiguration.KIND_RUST -> "auto:rust:run".equals(config.id());
            case RunConfiguration.KIND_PYTHON -> !"auto:python:pytest".equals(config.id());
            default -> false;
        };
    }

    /** 前端优先选 dev，找不到再按顺序选它的变体或 start。 */
    private static RunConfiguration pickFrontendCandidate(Map<String, RunConfiguration> configs,
        RunConfiguration backend) {
        RunConfiguration devVariant = null;
        RunConfiguration startFallback = null;
        for (RunConfiguration config : configs.values()) {
            if ((backend != null && backend.id().equals(config.id()))
                || !RunConfiguration.KIND_NPM.equals(config.kind())) {
                continue;
            }
            // 标准 dev 可以直接返回，其他候选得等搜完了再决定。
            if (config.id().endsWith(":dev")) {
                return config;
            }
            if (devVariant == null && config.id().contains(":dev-")) {
                devVariant = config;
            } else if (startFallback == null && (config.id().endsWith(":start") || config.id().contains(":start-"))) {
                startFallback = config;
            }
        }
        return devVariant != null ? devVariant : startFallback;
    }
}
