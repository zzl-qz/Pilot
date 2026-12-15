package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.pilot.core.nativebridge.PilotExecClient;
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
    /**
     * 基于 {@code pty.fork()} 的跨 POSIX 伪终端桥接脚本：
     * 相比 {@code pty.spawn()}，显式把 {@code SIGINT}/{@code SIGTERM} 转发给子进程组，并在每轮
     * {@code select} 后以 {@code WNOHANG} 检查子进程退出，彻底规避 macOS 上管道 stdin 打开导致 {@code pty.spawn} 挂死的问题。
     */
    private static final String PYTHON_PTY_BRIDGE =
        "import os,pty,select,signal,sys\n" + "pid,fd=pty.fork()\n" + "if pid==0:\n"
            + "    os.execvp(sys.argv[1],sys.argv[1:])\n" + "def fwd(s,f):\n" + "    try: os.killpg(pid,s)\n"
            + "    except OSError:\n" + "        try: os.kill(pid,s)\n" + "        except OSError: pass\n"
            + "signal.signal(signal.SIGINT,fwd)\n" + "signal.signal(signal.SIGTERM,fwd)\n" + "def exit_code(st):\n"
            + "    return (st>>8) if (st&0xff)==0 else 128+(st&0x7f)\n" + "stdin_open=True\n" + "while True:\n"
            + "    rlist=[fd]+([0] if stdin_open else [])\n" + "    try: r,_,_=select.select(rlist,[],[],0.2)\n"
            + "    except InterruptedError: continue\n" + "    if fd in r:\n" + "        try: data=os.read(fd,4096)\n"
            + "        except OSError: break\n" + "        if not data: break\n" + "        os.write(1,data)\n"
            + "    if 0 in r:\n" + "        data=os.read(0,4096)\n" + "        if not data: stdin_open=False\n"
            + "        else:\n" + "            try: os.write(fd,data)\n" + "            except OSError: break\n"
            + "    wpid,st=os.waitpid(pid,os.WNOHANG)\n" + "    if wpid!=0:\n" + "        while True:\n"
            + "            try:\n" + "                r2,_,_=select.select([fd],[],[],0.05)\n"
            + "                if not r2: break\n" + "                d=os.read(fd,4096)\n"
            + "                if not d: break\n" + "                os.write(1,d)\n"
            + "            except OSError: break\n" + "        sys.exit(exit_code(st))\n" + "_,st=os.waitpid(pid,0)\n"
            + "sys.exit(exit_code(st))\n";

    record Wrapped(List<String> command, boolean active, String note) {
    }

    private CommandPty() {
    }

    static Wrapped wrap(List<String> command) {
        if (command != null && !command.isEmpty()) {
            var nativeWrapped = PilotExecClient.wrapRawPty(command);
            if (nativeWrapped.isPresent()) {
                return new Wrapped(nativeWrapped.get(), true, "终端：已启用原生 PTY/ConPTY 模式（pilot-exec）");
            }
        }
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
