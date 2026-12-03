package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.pilot.core.util.HostOs;

/**
 * 跨平台伪终端（PTY）包装能力检测：
 * <ul>
 *   <li>macOS / Linux：优先使用本机 {@code python3} 标准库 {@code pty.spawn}（三方依赖为零且不经 shell 二次解析），
 *       在 macOS 无 python3 时回退 BSD {@code /usr/bin/script -q /dev/null}；</li>
 *   <li>Windows：JDK 标准进程通道暂未内建 ConPTY，显式回退普通交互管道并附带清晰提示，不静默失败。</li>
 * </ul>
 */
final class CommandPty {
    private static final String PYTHON_PTY_BRIDGE =
        "import pty,sys; code=pty.spawn(sys.argv[1:]); sys.exit((code >> 8) if (code & 0xff)==0 else 128+(code & 0x7f))";

    record Wrapped(List<String> command, boolean active, String note) {
    }

    private CommandPty() {
    }

    static Wrapped wrap(List<String> command) {
        return wrap(command, HostOs.isWindows(), HostOs.isMac(), System.getenv("PATH"));
    }

    static Wrapped wrap(List<String> command, boolean windows, boolean mac, String pathEnv) {
        if (command == null || command.isEmpty()) {
            return new Wrapped(List.of(), false, "");
        }
        if (windows) {
            return new Wrapped(command, false, "提示：Windows 当前使用标准交互管道模式回退（未启用 ConPTY），若程序强依赖真终端（isatty）可能走非交互分支。");
        }
        Path python3 = CommandRuntimeEnvironment.resolveOnPath("python3", pathEnv, false);
        if (python3 != null) {
            List<String> wrapped = new ArrayList<>(command.size() + 3);
            wrapped.add(python3.toAbsolutePath().toString());
            wrapped.add("-c");
            wrapped.add(PYTHON_PTY_BRIDGE);
            wrapped.addAll(command);
            return new Wrapped(List.copyOf(wrapped), true, "终端：已启用 PTY 伪终端模式（python3 pty）");
        }
        Path bsdScript = Path.of("/usr/bin/script");
        if (mac && Files.isExecutable(bsdScript)) {
            List<String> wrapped = new ArrayList<>(command.size() + 3);
            wrapped.add(bsdScript.toString());
            wrapped.add("-q");
            wrapped.add("/dev/null");
            wrapped.addAll(command);
            return new Wrapped(List.copyOf(wrapped), true, "终端：已启用 PTY 伪终端模式（BSD script）");
        }
        return new Wrapped(command, false, "提示：当前环境未找到可用的 PTY 包装器（python3 / BSD script），已回退为标准交互管道模式。");
    }
}
