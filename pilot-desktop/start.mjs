import { spawn } from 'node:child_process';
import { desktopRoot } from './brand-host.mjs';
import { terminateProcessTree } from './desktop-shell.mjs';
import { prepareDesktopRuntime } from './prepare-runtime.mjs';

try {
  const runtime = await prepareDesktopRuntime();
  if (!runtime.ready) throw new Error(runtime.message);
  const env = { ...process.env };
  delete env.ELECTRON_RUN_AS_NODE;
  // POSIX 下建立独立进程组，便于中断时整棵进程树清理；Windows 启动 GUI 可执行文件保持 windowsHide: false，防止首个窗口隐藏。
  const child = spawn(runtime.binary, [desktopRoot, ...process.argv.slice(2)], {
    cwd: desktopRoot,
    env,
    stdio: 'inherit',
    detached: process.platform !== 'win32',
    windowsHide: false
  });
  let terminating = false;
  let exited = false;
  const forwardSignal = () => {
    if (terminating || exited || !child.pid) return;
    terminating = true;
    void terminateProcessTree(child.pid, { graceMs: 4000 }).catch(() => {});
  };
  const signals = process.platform === 'win32' ? ['SIGINT', 'SIGTERM', 'SIGBREAK'] : ['SIGINT', 'SIGTERM', 'SIGHUP'];
  for (const signal of signals) process.on(signal, forwardSignal);
  child.on('error', (error) => {
    exited = true;
    console.error(error.message);
    process.exitCode = 1;
  });
  child.on('exit', (code, signal) => {
    exited = true;
    for (const sig of signals) process.removeListener(sig, forwardSignal);
    if (code !== null) process.exitCode = code;
    else if (signal) process.exitCode = 128;
    else process.exitCode = 1;
  });
} catch (error) {
  console.error('启动 Pilot 失败：' + error.message);
  process.exitCode = 1;
}
