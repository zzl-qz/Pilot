import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Writable } from 'node:stream';
import test from 'node:test';
import {
  buildDaemonLaunchArgs,
  isProcessAlive,
  readDaemonState,
  runDaemonCommand,
  terminateProcess,
  writeDaemonState,
} from './pilot-daemon.mjs';

function captureStream() {
  let text = '';
  const stream = new Writable({
    write(chunk, _enc, cb) {
      text += chunk.toString('utf8');
      cb();
    },
  });
  return { stream, text: () => text };
}

test('buildDaemonLaunchArgs never places security token on command line', () => {
  const args = buildDaemonLaunchArgs({
    host: '0.0.0.0',
    port: 19999,
    token: 'top-secret-token',
    dataDir: '/tmp/pilot-data',
    jar: '/opt/pilot.jar',
  });
  assert.ok(args.includes('--headless'));
  assert.ok(args.includes('--host'));
  assert.ok(args.includes('0.0.0.0'));
  assert.equal(args.includes('--token'), false);
  assert.equal(args.some((arg) => arg.includes('top-secret-token')), false);
});

test('terminateProcess uses taskkill /T /F on Windows and process group with pid fallback on POSIX', () => {
  const calls = [];
  terminateProcess(54321, 'SIGTERM', {
    platform: 'win32',
    spawnSyncFn: (bin, args, opts) => {
      calls.push({ bin, args, windowsHide: opts.windowsHide });
      return { status: 0, stdout: 'SUCCESS', stderr: '' };
    },
  });
  assert.deepEqual(calls, [{ bin: 'taskkill', args: ['/PID', '54321', '/T', '/F'], windowsHide: true }]);

  // Windows taskkill exit code 128 表示进程已不存在，视为成功
  assert.doesNotThrow(() => terminateProcess(54321, 'SIGTERM', {
    platform: 'win32',
    spawnSyncFn: () => ({ status: 128, stdout: '', stderr: 'ERROR: process not found' }),
  }));

  // POSIX 优先发给进程组 -pid
  const posixCalls = [];
  terminateProcess(9876, 'SIGTERM', {
    platform: 'linux',
    killFn: (target, sig) => {
      posixCalls.push([target, sig]);
    },
  });
  assert.deepEqual(posixCalls, [[-9876, 'SIGTERM']]);

  // POSIX 进程组返回 ESRCH 时自动回退到单进程 pid
  const fallbackCalls = [];
  terminateProcess(9876, 'SIGKILL', {
    platform: 'darwin',
    killFn: (target, sig) => {
      fallbackCalls.push([target, sig]);
      if (target < 0) {
        const err = new Error('ESRCH');
        err.code = 'ESRCH';
        throw err;
      }
    },
  });
  assert.deepEqual(fallbackCalls, [[-9876, 'SIGKILL'], [9876, 'SIGKILL']]);
});

test('daemon stop escalates to SIGKILL after graceful timeout and keeps daemon.json if process survives', async () => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-daemon-stop-'));
  try {
    // 1. 忽略 SIGTERM，升级 SIGKILL 后退出 -> 删除 daemon.json
    writeDaemonState(dataDir, { pid: 33333, host: '127.0.0.1', port: 9999, url: 'http://127.0.0.1:9999' });
    let alive = true;
    const signals = [];
    const out1 = captureStream();
    const code1 = await runDaemonCommand(
      { daemonAction: 'stop', dataDir, json: true },
      {
        stdout: out1.stream,
        stderr: captureStream().stream,
        isAlive: () => alive,
        killProcess: (_pid, sig) => {
          signals.push(sig);
          if (sig === 'SIGKILL') alive = false;
        },
        stopWaitMs: 60,
        forceWaitMs: 60,
        stopPollMs: 10,
      },
    );
    assert.equal(code1, 0);
    assert.deepEqual(signals, ['SIGTERM', 'SIGKILL']);
    assert.deepEqual(JSON.parse(out1.text()), { stopped: true, pid: 33333, forced: true });
    assert.equal(readDaemonState(dataDir), null);

    // 2. 进程在 SIGTERM 和 SIGKILL 后仍存活 -> 返回非零且绝不删除 daemon.json
    writeDaemonState(dataDir, { pid: 44444, host: '127.0.0.1', port: 9999, url: 'http://127.0.0.1:9999' });
    const out2 = captureStream();
    const signals2 = [];
    const code2 = await runDaemonCommand(
      { daemonAction: 'stop', dataDir, json: true },
      {
        stdout: out2.stream,
        stderr: captureStream().stream,
        isAlive: () => true,
        killProcess: (_pid, sig) => signals2.push(sig),
        stopWaitMs: 50,
        forceWaitMs: 50,
        stopPollMs: 10,
      },
    );
    assert.equal(code2, 1);
    assert.deepEqual(signals2, ['SIGTERM', 'SIGKILL']);
    assert.deepEqual(JSON.parse(out2.text()), { stopped: false, pid: 44444, reason: 'still_running' });
    assert.equal(readDaemonState(dataDir)?.pid, 44444);
  } finally {
    fs.rmSync(dataDir, { recursive: true, force: true });
  }
});

test('daemon stop terminates detached POSIX process group including child process cleanly', async (t) => {
  if (process.platform === 'win32') {
    t.skip('POSIX 进程组集成测试仅在 Unix 平台运行');
    return;
  }
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-daemon-pg-'));
  const childPidFile = path.join(dataDir, 'grandchild.pid');
  let launcher = null;
  let grandchildPid = 0;
  try {
    // 模拟 detached launcher + 忽略 SIGTERM 的子进程，验证进程组 SIGKILL 兜底不留孤儿
    const launcherScript = [
      "const { spawn } = require('node:child_process');",
      "const fs = require('node:fs');",
      `const sub = spawn(process.execPath, ['-e', "process.on('SIGTERM', () => {}); setInterval(() => {}, 1000);"], { stdio: 'ignore' });`,
      `fs.writeFileSync(${JSON.stringify(childPidFile)}, String(sub.pid));`,
      "process.on('SIGTERM', () => {});",
      'setInterval(() => {}, 1000);',
    ].join(' ');
    launcher = spawn(process.execPath, ['-e', launcherScript], {
      detached: true,
      stdio: 'ignore',
    });
    const deadline = Date.now() + 3000;
    while (!fs.existsSync(childPidFile) && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 20));
    }
    grandchildPid = Number(fs.readFileSync(childPidFile, 'utf8').trim());
    assert.ok(isProcessAlive(launcher.pid));
    assert.ok(isProcessAlive(grandchildPid));

    writeDaemonState(dataDir, { pid: launcher.pid, host: '127.0.0.1', port: 9999, url: 'http://127.0.0.1:9999' });
    const out = captureStream();
    const exitCode = await runDaemonCommand(
      { daemonAction: 'stop', dataDir, json: true },
      {
        stdout: out.stream,
        stderr: captureStream().stream,
        stopWaitMs: 80,
        forceWaitMs: 1000,
        stopPollMs: 20,
      },
    );
    assert.equal(exitCode, 0);
    assert.equal(readDaemonState(dataDir), null);
    assert.equal(isProcessAlive(launcher.pid), false);

    // 等待子进程被系统回收
    const reapDeadline = Date.now() + 1000;
    while (isProcessAlive(grandchildPid) && Date.now() < reapDeadline) {
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.equal(isProcessAlive(grandchildPid), false);
  } finally {
    if (launcher?.pid && isProcessAlive(launcher.pid)) {
      try {
        process.kill(-launcher.pid, 'SIGKILL');
      } catch (err) {
        if (err?.code !== 'ESRCH') throw err;
      }
    }
    if (grandchildPid > 0 && isProcessAlive(grandchildPid)) {
      try {
        process.kill(grandchildPid, 'SIGKILL');
      } catch (err) {
        if (err?.code !== 'ESRCH') throw err;
      }
    }
    fs.rmSync(dataDir, { recursive: true, force: true });
  }
});
