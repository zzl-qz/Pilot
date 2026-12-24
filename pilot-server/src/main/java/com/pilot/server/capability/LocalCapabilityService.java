package com.pilot.server.capability;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;

import lombok.Getter;

/**
 * 本机常见运行环境只读探测服务：仅查找 PATH 与受支持的系统应用目录，从不启动被发现的程序。
 */
@Service
public class LocalCapabilityService {

    private static final List<CapabilitySpec> SPECS = List.of(
        new CapabilitySpec("java", "Java", List.of("java", "java.exe"), "运行 Pilot 与 Java 工具"),
        new CapabilitySpec("node", "Node.js", List.of("node", "node.exe"), "运行 JavaScript 工具与桌面端组件"),
        new CapabilitySpec("npm", "npm", List.of("npm", "npm.cmd"), "管理 JavaScript 项目依赖"),
        new CapabilitySpec("python", "Python", List.of("python3", "python", "python.exe", "py.exe"),
            "运行数据处理和文档自动化工具"),
        new CapabilitySpec("git", "Git", List.of("git", "git.exe"), "获取与管理项目和技能版本"),
        new CapabilitySpec("office", "Office / LibreOffice",
            List.of("libreoffice", "soffice", "winword.exe", "EXCEL.EXE", "POWERPNT.EXE"), "打开、转换或检查 Office 文档"),
        new CapabilitySpec("browser", "浏览器",
            List.of("chrome", "chrome.exe", "msedge", "msedge.exe", "firefox", "firefox.exe", "google-chrome"),
            "用于网页任务；Pilot 管理的浏览器另见工具能力状态"),
        new CapabilitySpec("docker", "Docker", List.of("docker", "docker.exe"), "在容器中运行可隔离的任务依赖"));

    private static final Map<String, String> PREPARATION_ADVICE = Map.of(
        "java", "Pilot 服务已运行，但此环境未发现 Java 命令；需要本机 Java 工具时可配置 JDK，或选择不依赖 Java 的替代方案。",
        "node", "可先使用 Pilot 自带的 Web 能力；需要 Node 工具时，可在确认来源与版本后安装 Node.js，或用已有语言实现替代。",
        "npm", "若已安装 Node.js，可检查其安装是否包含 npm；依赖应优先安装到任务隔离目录。",
        "python", "可使用现有 Java/Node 能力替代，或在批准后准备隔离的 Python 环境；不建议静默修改系统 Python。",
        "git", "可使用已有文件快照完成简单交付；需要版本管理时可在确认来源后安装 Git。",
        "office", "可直接使用内置 office 创建并检查 xlsx/pptx、渲染幻灯片；其他需求使用已有软件或 prepare_runtime 申请任务依赖。",
        "browser", "可使用 Pilot 已装配的浏览器工具（若能力面板显示可用）；否则可选择文本资料替代或经批准安装受支持浏览器。",
        "docker", "可在任务目录创建隔离虚拟环境替代；容器能力不可用时不要假设任务已获得 OS 级隔离。");

    /** 探测当前宿主机上的全部声明能力（先查 PATH，再回退到系统常见安装目录） */
    public List<LocalCapability> discover() {
        boolean windows = HostOs.isWindows();
        List<Path> pathEntries = ExecutablePath.directories(ExecutablePath.inherited(System.getenv())).toList();
        Path home = Path.of(System.getProperty("user.home", "."));
        return SPECS.stream().map(spec -> {
            LocalCapability found = discover(spec, windows, pathEntries);
            if (found.available()) {
                return found;
            }
            // 桌面应用经常不在 PATH 里，再去常见安装目录找一次。
            for (Path candidate : applicationCandidates(spec.getId(), HostOs.name(), System.getenv(), home)) {
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return new LocalCapability(spec.getId(), spec.getLabel(), true, candidate.toString(),
                        "在系统应用目录发现程序；未启动或验证任务能力。", spec.getPurpose(), "可按任务需要使用；路径发现不等于能力验收。");
                }
            }
            return found;
        }).toList();
    }

    static List<Path> applicationCandidates(String id, String os, Map<String, String> environment, Path home) {
        if (HostOs.isMac(os)) return macCandidates(id, home);
        if (HostOs.isWindows(os)) return windowsCandidates(id, environment);
        return List.of();
    }

    /** .app 是目录，要检查的是里面实际启动的程序。 */
    private static List<Path> macCandidates(String id, Path home) {
        List<String> names = switch (id) {
            case "browser" -> List.of("Google Chrome.app/Contents/MacOS/Google Chrome",
                "Microsoft Edge.app/Contents/MacOS/Microsoft Edge", "Firefox.app/Contents/MacOS/firefox");
            case "office" -> List.of("LibreOffice.app/Contents/MacOS/soffice",
                "Microsoft Excel.app/Contents/MacOS/Microsoft Excel",
                "Microsoft PowerPoint.app/Contents/MacOS/Microsoft PowerPoint",
                "Microsoft Word.app/Contents/MacOS/Microsoft Word");
            default -> List.of();
        };
        if (names.isEmpty()) return List.of();
        List<Path> result = new ArrayList<>();
        // 系统安装和当前用户自己安装的应用可能在两个地方。
        for (Path root : List.of(Path.of("/Applications"), home.resolve("Applications"))) {
            for (String name : names) {
                result.add(root.resolve(name));
            }
        }
        return result;
    }

    /** 按应用的默认安装位置拼路径，盘符由机器上的环境变量决定。 */
    private static List<Path> windowsCandidates(String id, Map<String, String> environment) {
        List<String> names = switch (id) {
            case "browser" -> List.of("Google/Chrome/Application/chrome.exe",
                "Microsoft/Edge/Application/msedge.exe", "Mozilla Firefox/firefox.exe");
            case "office" -> List.of("LibreOffice/program/soffice.exe", "Microsoft Office/root/Office16/EXCEL.EXE",
                "Microsoft Office/root/Office16/WINWORD.EXE", "Microsoft Office/root/Office16/POWERPNT.EXE");
            default -> List.of();
        };
        if (names.isEmpty()) return List.of();
        List<Path> result = new ArrayList<>();
        // 32 位程序和只给当前用户安装的程序也要找。
        for (String variable : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
            appendCandidates(result, environment.get(variable), names);
        }
        return result;
    }

    private static void appendCandidates(List<Path> result, String base, List<String> names) {
        if (base == null || base.isBlank()) return;
        try {
            Path root = Path.of(base);
            for (String name : names) {
                result.add(root.resolve(name));
            }
        } catch (InvalidPathException ignored) {
            // 单个安装目录无效不影响其余候选
        }
    }

    static LocalCapability discoverForTest(String id, String name, List<String> commands, List<Path> pathEntries,
        boolean windows) {
        CapabilitySpec spec = new CapabilitySpec(id, name, commands, "测试能力");
        return discover(spec, windows, pathEntries);
    }

    /** 一个工具可能有几个启动命令，按清单顺序取第一个能用的。 */
    private static LocalCapability discover(CapabilitySpec spec, boolean windows, List<Path> pathEntries) {
        for (String command : spec.getCommands()) {
            String lowerCommand = command.toLowerCase(Locale.ROOT);
            // 在其他系统上跳过 Windows 专用的启动文件。
            if (!windows && (lowerCommand.endsWith(".cmd") || lowerCommand.endsWith(".exe"))) {
                continue;
            }
            Optional<Path> match = find(command, pathEntries, windows);
            if (match.isPresent()) {
                return new LocalCapability(spec.getId(), spec.getLabel(), true, match.get().toString(),
                    "已发现本机程序；未启动它来读取版本或验证能力。", spec.getPurpose(), "可按任务需要使用此程序；发现路径不代表已验证任务能力。");
            }
        }
        return new LocalCapability(spec.getId(), spec.getLabel(), false, "",
            "未在 PATH 或受支持的系统应用目录中发现程序；不代表本机未安装", spec.getPurpose(), preparationAdvice(spec.getId(), windows));
    }

    /** 沿用 PATH 的查找顺序，碰到无权访问的目录就接着找。 */
    private static Optional<Path> find(String command, List<Path> entries, boolean windows) {
        return ExecutablePath.executableCandidates(entries.stream(), command, windows).flatMap(path -> {
            try {
                Path normalized = path.toAbsolutePath().normalize();
                if (!Files.isRegularFile(normalized)) {
                    return Stream.empty();
                }
                // Windows 商店可能只放了个同名的空文件，不能当成工具已装好。
                if (windows) {
                    return !isWindowsAppsStub(normalized) && hasExecutableOnWindows(normalized) ? Stream.of(normalized)
                        : Stream.empty();
                }
                return Files.isExecutable(normalized) ? Stream.of(normalized) : Stream.empty();
            } catch (SecurityException | InvalidPathException ignored) {
                return Stream.empty();
            }
        }).findFirst();
    }

    /** 有些文件系统查不到执行权限，Windows 下还可以按启动文件的后缀判断。 */
    private static boolean hasExecutableOnWindows(Path path) {
        try {
            if (Files.isExecutable(path)) {
                return true;
            }
            String lower = path.toString().toLowerCase(Locale.ROOT);
            return lower.endsWith(".exe") || lower.endsWith(".cmd") || lower.endsWith(".bat");
        } catch (SecurityException e) {
            return false;
        }
    }

    /** WindowsApps 下的空文件可能只是商店入口，读不到大小时也不算找到。 */
    private static boolean isWindowsAppsStub(Path path) {
        if (!path.toString().toLowerCase(Locale.ROOT).replace('\\', '/').contains("/windowsapps/")) {
            return false;
        }
        try {
            return Files.size(path) == 0;
        } catch (IOException e) {
            return true;
        }
    }

    private static String preparationAdvice(String id, boolean windows) {
        String platform = windows ? "Windows" : System.getProperty("os.name", "本机");
        return platform + "：" + PREPARATION_ADVICE.getOrDefault(id, "检查任务是否可使用已安装工具替代；安装前需用户授权。");
    }

    @Getter
    private static class CapabilitySpec {
        private final String id; // 能力标识
        private final String label; // 展示名称
        private final List<String> commands; // 候选可执行文件名
        private final String purpose; // 适用场景说明

        CapabilitySpec(String id, String label, List<String> commands, String purpose) {
            this.id = id;
            this.label = label;
            this.commands = commands;
            this.purpose = purpose;
        }
    }

    /** 本机运行环境探测结果（受 schema-types.json 契约保护） */
    public record LocalCapability(String id, String name, boolean available, String executable, String reason,
        String purpose, String preparationAdvice) {
    }
}
