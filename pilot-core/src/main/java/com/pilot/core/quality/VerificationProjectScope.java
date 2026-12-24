package com.pilot.core.quality;

import com.pilot.kit.wire.Jsons;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 工作区项目定位、测试作用域覆盖校验与 `package.json` 脚本读取工具
 */
final class VerificationProjectScope {

    private static final long MAX_PACKAGE_JSON_BYTES = 256L * 1024; // 单次读取 package.json 的体积上限
    private static final int MAX_PACKAGE_SCAN_DIRS = 128; // 按包名扫描子目录的上限
    private static final Set<String> SKIPPED_PACKAGE_SCAN_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", "out", ".next", ".venv", "venv", ".idea", ".pilot"); // 跳过的非源码目录
    private static final Set<String> PROJECT_SELECTOR_FLAGS = Set.of(
            "--prefix", "--dir", "--cwd", "-C", "-f", "--file", "--manifest-path",
            "--workspace", "-w", "--filter", "-F"); // 带值的项目选择参数
    private static final Set<String> PACKAGE_NAME_SELECTOR_FLAGS = Set.of(
            "--workspace", "-w", "--filter", "-F"); // 支持按 package.json#name 定位的参数
    private static final Set<String> NODE_RUNNERS = Set.of(
            "npm", "pnpm", "npx", "pnpx", "yarn", "node", "bun", "bunx", "vitest", "jest", "mocha", "playwright"); // Node 生态运行器
    private static final Set<String> PYTHON_RUNNERS = Set.of("python", "python3", "pytest", "uv", "poetry"); // Python 生态运行器

    private VerificationProjectScope() {
    }

    /**
     * 生成带工作目录前缀的命令展示文本（仅用于标识执行范围，不会直接传给 shell）
     */
    static String scopedCommand(Path root, Path directory, String command) {
        if (root == null || directory == null) {
            return command;
        }
        // 目标目录就在工作区根下时直接返回原命令，无需拼多余的 cd 前缀
        Path base = root.toAbsolutePath().normalize();
        Path dir = directory.toAbsolutePath().normalize();
        if (dir.equals(base)) {
            return command;
        }
        // 子目录转成相对正斜杠路径，包含空格或特殊字符时加双引号再拼 `cd <dir> && <cmd>`
        String path = (dir.startsWith(base) ? base.relativize(dir) : dir).toString().replace('\\', '/');
        if (!path.matches("[\\p{L}\\p{N}_./-]+")) {
            path = "\"" + path.replace("\"", "\\\"") + "\"";
        }
        return "cd " + path + " && " + command;
    }

    /**
     * 判断当前版本的已通过测试命令是否覆盖指定目录与生态的定向测试范围
     */
    static boolean coversTestScope(Path workspace, Path directory, String ecosystem, String expected,
            Collection<String> passingTests) {
        // 先抽出期望测试命令里的 Maven 模块清单，方便下面跨多条通过命令累计拼齐覆盖
        Path root = workspace.toAbsolutePath().normalize();
        Path targetDir = directory.toAbsolutePath().normalize();
        Set<String> remaining = new HashSet<>(selectedModules(ShellCommandSupport.tokenizeQuoted(expected)));

        // 逐条核对已通过的测试命令：完全一致直接放行，否则按工作目录、生态和模块包含关系判定
        for (String check : passingTests) {
            String command = VerificationCheck.commandKey(check);
            if (scopedCommand(root, directory, expected).equals(command)) {
                return true;
            }
            if ("custom".equals(ecosystem) || command.contains(" … ")) {
                continue;
            }
            if (commandCoversScope(root, targetDir, ecosystem, command, remaining)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 提取单条 Maven 测试命令选中的模块列表；空列表表示当前目录下的整个反应堆
     */
    static Optional<List<String>> mavenTestModules(String command) {
        // 只接受单段 Maven TEST 命令（不含 &&），剥掉 env 和 bash/sh 包装后抽 -pl 模块
        if (command == null || command.contains("&&")
                || VerificationCommandClassifier.classifyCommand(command, null) != VerificationCheck.Kind.TEST) {
            return Optional.empty();
        }
        List<String> args = ShellCommandSupport.stripEnvPrefix(
                ShellCommandSupport.tokenizeQuoted(command.replace('\\', '/')));
        if (args.isEmpty()) {
            return Optional.empty();
        }
        String executable = ShellCommandSupport.bare(args.getFirst().toLowerCase(Locale.ROOT));
        if (ShellCommandSupport.isShellWrapper(executable) && args.size() > 1) {
            executable = ShellCommandSupport.bare(args.get(1).toLowerCase(Locale.ROOT));
        }
        return matchesRunner("maven", executable) ? Optional.of(selectedModules(args)) : Optional.empty();
    }

    /** 解析命令中 --prefix/--cwd/--workspace/--filter 等选项指向的实际子项目目录 */
    static Path selectedProject(Path cwd, List<String> tokens) {
        if (cwd == null) {
            return null;
        }

        // 顺着参数表更新目标项目目录（支持分离参数与 flag=value 两种形式，workspace/filter 支持按包名反查）
        Path project = cwd.toAbsolutePath().normalize();
        for (int i = 1; i < tokens.size(); i++) {
            String flag = tokens.get(i);
            String selector = null;
            boolean packageNameCapable = false;
            if (PROJECT_SELECTOR_FLAGS.contains(flag) && i + 1 < tokens.size()) {
                selector = tokens.get(++i);
                packageNameCapable = PACKAGE_NAME_SELECTOR_FLAGS.contains(flag);
            } else if (flag.startsWith("--prefix=") || flag.startsWith("--workspace=") || flag.startsWith("--filter=")
                    || flag.startsWith("--file=") || flag.startsWith("--dir=") || flag.startsWith("--cwd=")) {
                selector = flag.substring(flag.indexOf('=') + 1);
                packageNameCapable = flag.startsWith("--workspace=") || flag.startsWith("--filter=");
            }
            if (selector != null && !selector.isBlank()) {
                project = resolveProjectSelector(cwd, selector, packageNameCapable);
            }
        }
        return project;
    }

    /** 安全读取指定项目 package.json 中 scripts.<scriptName> 的实际命令体（受体积上限保护） */
    @SuppressWarnings("unchecked")
    static String readPackageJsonScript(Path projectDir, String scriptName) {
        if (projectDir == null || scriptName == null || scriptName.isBlank()) {
            return "";
        }

        // 限制文件体积防大文件拖慢，读失败或非合法 JSON 时安全返回空串回退到脚本名推断
        Path packageJson = projectDir.resolve("package.json");
        try {
            if (!Files.isRegularFile(packageJson) || Files.size(packageJson) > MAX_PACKAGE_JSON_BYTES) {
                return "";
            }
            Map<String, Object> root = Jsons.mapper()
                    .readValue(Files.readString(packageJson, StandardCharsets.UTF_8), Map.class);
            Object scriptsObj = root == null ? null : root.get("scripts");
            if (!(scriptsObj instanceof Map<?, ?> scripts)) return "";
            return findScriptValue(scripts, scriptName);
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    /** 从 scripts 映射里查找脚本正文，优先精确匹配，找不到再忽略大小写兜底 */
    private static String findScriptValue(Map<?, ?> scripts, String scriptName) {
        Object val = scripts.get(scriptName);
        if (val != null) return String.valueOf(val).strip();
        for (Map.Entry<?, ?> entry : scripts.entrySet()) {
            if (scriptName.equalsIgnoreCase(String.valueOf(entry.getKey()))) {
                return entry.getValue() == null ? "" : String.valueOf(entry.getValue()).strip();
            }
        }
        return "";
    }

    /** 沿 && 链回放单条通过命令的目录变化与测试段，核对其是否命中目标目录、生态和剩余 Maven 模块 */
    private static boolean commandCoversScope(Path root, Path targetDir, String ecosystem, String command,
            Set<String> remaining) {
        Path cwd = root;

        // 逐段跟踪 cd 切换，只有真正属于目标生态的 TEST 段且命中 targetDir 才算覆盖（Maven 还需消掉全部待测模块）
        for (String segment : ShellCommandSupport.splitAndChain(command).orElse(List.of())) {
            if (cwd == null) break;
            List<String> tokens = ShellCommandSupport.stripEnvPrefix(
                    ShellCommandSupport.tokenizeQuoted(segment.replace('\\', '/')));
            if (tokens.isEmpty()) break;
            String executable = ShellCommandSupport.bare(tokens.getFirst().toLowerCase(Locale.ROOT));
            if ("cd".equals(executable)) {
                cwd = tokens.size() == 2 ? resolveCdSafely(cwd, tokens.get(1)) : null;
                continue;
            }
            if (VerificationCommandClassifier.classifyCommand(segment, cwd) != VerificationCheck.Kind.TEST) continue;
            if (ShellCommandSupport.isShellWrapper(executable) && tokens.size() > 1) {
                executable = ShellCommandSupport.bare(tokens.get(1).toLowerCase(Locale.ROOT));
            }
            if (!matchesRunner(ecosystem, executable)) continue;
            Path selected = selectedProjectSafely(cwd, tokens);
            if (selected == null) break;
            if (!selected.equals(targetDir)) continue;
            if (!"maven".equals(ecosystem)) return true;
            List<String> actual = selectedModules(tokens);
            if (actual.isEmpty()) return true;
            if (!remaining.isEmpty() && remaining.removeAll(actual) && remaining.isEmpty()) return true;
        }
        return false;
    }

    /** 安全解析 cd 切换后的目录，非法路径返回 null */
    private static Path resolveCdSafely(Path cwd, String target) {
        try {
            return cwd.resolve(target).normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static Path selectedProjectSafely(Path cwd, List<String> tokens) {
        try {
            return selectedProject(cwd, tokens);
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    /** 从参数里抽出 -pl/--projects 指定的 Maven 模块清单；空列表表示全反应堆 */
    private static List<String> selectedModules(List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            String arg = tokens.get(i);
            if ("-pl".equals(arg) || "--projects".equals(arg)) {
                return i + 1 < tokens.size() ? List.of(tokens.get(i + 1).split(",")) : List.of("?");
            }
            if (arg.startsWith("-pl=") || arg.startsWith("--projects=")) {
                return List.of(arg.substring(arg.indexOf('=') + 1).split(","));
            }
        }
        return List.of();
    }

    /** 判定可执行文件是否属于预期项目生态（maven/gradle/node/python/rust/ruby 等） */
    private static boolean matchesRunner(String ecosystem, String executable) {
        return switch (ecosystem) {
            case "maven" -> "mvn".equals(executable) || "mvnw".equals(executable);
            case "gradle" -> "gradle".equals(executable) || "gradlew".equals(executable);
            case "node" -> NODE_RUNNERS.contains(executable);
            case "python" -> PYTHON_RUNNERS.contains(executable);
            case "rust" -> "cargo".equals(executable);
            case "ruby" -> "bundle".equals(executable) || "rspec".equals(executable);
            case "unknown" -> true;
            default -> ecosystem.equals(executable);
        };
    }

    /** 把项目选择器解析成实际目录：路径不存在且允许按包名查找时，再扫描子目录匹配 package.json#name */
    private static Path resolveProjectSelector(Path cwd, String rawSelector, boolean allowPackageNameLookup) {
        String selector = stripPackageEllipsis(rawSelector.strip(), allowPackageNameLookup);
        Path direct = cwd.resolve(selector).toAbsolutePath().normalize();
        if (!allowPackageNameLookup || Files.isDirectory(direct)) {
            return direct;
        }
        Path matchedByName = findWorkspacePackageByName(cwd, selector);
        return matchedByName != null ? matchedByName : direct;
    }

    /** 剥掉 pnpm filter 常用的前导/尾随 `...` 依赖图修饰符，还原真实包名 */
    private static String stripPackageEllipsis(String selector, boolean allowPackageNameLookup) {
        if (!allowPackageNameLookup) return selector;
        String trimmed = selector.endsWith("...") ? selector.substring(0, selector.length() - 3) : selector;
        return trimmed.startsWith("...") ? trimmed.substring(3) : trimmed;
    }

    /** 在工作区前两层子目录中按 package.json#name 查找匹配的子包目录 */
    private static Path findWorkspacePackageByName(Path root, String packageName) {
        if (root == null || packageName == null || packageName.isBlank() || !Files.isDirectory(root)) {
            return null;
        }
        if (matchesPackageName(root, packageName)) {
            return root.toAbsolutePath().normalize();
        }
        int[] checked = {0};
        return scanPackagesInDir(root, packageName, 2, checked);
    }

    /** 有界深度与目录数上限的递归扫描，防止在超大 monorepo 里全盘遍历卡死 */
    private static Path scanPackagesInDir(Path dir, String packageName, int remainingDepth, int[] checked) {
        if (remainingDepth <= 0 || checked[0] >= MAX_PACKAGE_SCAN_DIRS) {
            return null;
        }

        // 按字典序遍历可见子目录，命中 package.json#name 立即返回，否则向下一层递归
        for (Path child : listEligibleSubdirs(dir)) {
            if (checked[0]++ >= MAX_PACKAGE_SCAN_DIRS) {
                return null;
            }
            if (matchesPackageName(child, packageName)) {
                return child.toAbsolutePath().normalize();
            }
            Path nested = scanPackagesInDir(child, packageName, remainingDepth - 1, checked);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    /** 列出当前目录下可扫描的非隐藏子目录，跳过 node_modules/target/.git 等无关目录 */
    private static List<Path> listEligibleSubdirs(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isDirectory).filter(p -> {
                String name = p.getFileName().toString();
                return !SKIPPED_PACKAGE_SCAN_DIRS.contains(name) && !name.startsWith(".");
            }).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static boolean matchesPackageName(Path dir, String packageName) {
        Path pkg = dir.resolve("package.json");
        return Files.isRegularFile(pkg) && packageName.equals(readPackageJsonName(pkg));
    }

    /** 读取 package.json 的 name 字段；文件过大或格式异常时返回空串 */
    @SuppressWarnings("unchecked")
    private static String readPackageJsonName(Path packageJson) {
        try {
            if (!Files.isRegularFile(packageJson) || Files.size(packageJson) > MAX_PACKAGE_JSON_BYTES) {
                return "";
            }
            Map<String, Object> root = Jsons.mapper()
                    .readValue(Files.readString(packageJson, StandardCharsets.UTF_8), Map.class);
            Object val = root == null ? null : root.get("name");
            return val == null ? "" : String.valueOf(val).strip();
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }
}
