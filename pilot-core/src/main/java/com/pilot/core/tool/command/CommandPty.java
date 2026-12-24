package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.pilot.core.nativebridge.PilotExecClient;
import com.pilot.core.util.HostOs;

/**
 * 跨平台伪终端（PTY）包装能力检测工具：
 * 优先使用原生 pilot-exec PTY/ConPTY；回退路径上 macOS/Linux 使用 python3 pty 或 BSD script，
 * Windows 显式回退普通交互管道并给出提示，不静默失败
 */
final class CommandPty {

    // 基于 pty.fork() 的跨 POSIX 桥接脚本：显式转发 SIGINT/SIGTERM 并以 WNOHANG 轮询退出，规避 macOS 管道 stdin 挂死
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
            + "            except OSError: break\n" + "        sys.exit(exit_code(st))\n"
            + "_,st=os.waitpid(pid,0)\n" + "sys.exit(exit_code(st))\n";

    /**
     * PTY 包装结果（跨切片及测试共享契约）
     */
    record Wrapped(List<String> command, boolean active, String note) {
    }

    private CommandPty() {
    }

    /**
     * 自动探测当前平台的 PTY 能力并包装目标命令
     */
    static Wrapped wrap(List<String> command) {
        if (command == null || command.isEmpty()) {
            return wrap(command, HostOs.isWindows(), HostOs.isMac(), System.getenv("PATH"));
        }
        Optional<List<String>> nativeWrapped = PilotExecClient.wrapRawPty(command);
        if (nativeWrapped.isPresent()) {
            return new Wrapped(nativeWrapped.get(), true, "终端：已启用原生 PTY/ConPTY 模式（pilot-exec）");
        }
        return wrap(command, HostOs.isWindows(), HostOs.isMac(), System.getenv("PATH"));
    }

    /**
     * 按给定平台标志与 PATH 环境包装 PTY 命令（无原生 PTY 时走跨平台回退策略）
     */
    static Wrapped wrap(List<String> command, boolean windows, boolean mac, String pathEnv) {
        if (command == null || command.isEmpty()) {
            return new Wrapped(List.of(), false, "");
        }
        if (windows) {
            return new Wrapped(command, false, "提示：Windows 当前使用标准交互管道模式回退（未启用 ConPTY），若程序强依赖真终端（isatty）可能走非交互分支。");
        }

        // POSIX 优先走 python3 标准库 pty.fork 桥接，避免经 shell 二次解析
        Path python3 = CommandRuntimeEnvironment.resolveOnPath("python3", pathEnv, false);
        if (python3 != null) {
            List<String> wrapped = new ArrayList<>(command.size() + 3);
            wrapped.add(python3.toAbsolutePath().toString());
            wrapped.add("-c");
            wrapped.add(PYTHON_PTY_BRIDGE);
            wrapped.addAll(command);
            return new Wrapped(List.copyOf(wrapped), true, "终端：已启用 PTY 伪终端模式（python3 pty）");
        }

        // macOS 无 python3 时回退系统自带 BSD script
        Path bsdScript = Path.of("/usr/bin/script");
        if (!mac || !Files.isExecutable(bsdScript)) {
            return new Wrapped(command, false, "提示：当前环境未找到可用的 PTY 包装器（python3 / BSD script），已回退为标准交互管道模式。");
        }
        List<String> wrapped = new ArrayList<>(command.size() + 3);
        wrapped.add(bsdScript.toString());
        wrapped.add("-q");
        wrapped.add("/dev/null");
        wrapped.addAll(command);
        return new Wrapped(List.copyOf(wrapped), true, "终端：已启用 PTY 伪终端模式（BSD script）");
    }
}
