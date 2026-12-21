import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
  buildLaunchCommand,
  detectNativeDir,
  launchChildProcess,
  locateJavaBinary,
  parseLaunchArgs,
  verifyJavaVersion,
} from './pilot-launch.mjs';

test('parseLaunchArgs parses flags, default cds path, and extra args', () => {
  const parsed = parseLaunchArgs(['--jar', '/app/pilot-server.jar', '--port', '18080', '--dry-run', '--', '--foo=bar']);
  assert.equal(parsed.jar, path.resolve('/app/pilot-server.jar'));
  assert.equal(parsed.cds, path.resolve('/app/pilot-server.jsa'));
  assert.equal(parsed.port, '18080');
  assert.equal(parsed.dryRun, true);
  assert.deepEqual(parsed.extraArgs, ['--foo=bar']);
});

test('locateJavaBinary handles bundled runtime and cross-platform executable names', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-launch-test-'));
  try {
    const binDir = path.join(tmp, 'bin');
    fs.mkdirSync(binDir, { recursive: true });
    fs.writeFileSync(path.join(binDir, 'java'), '');
    fs.writeFileSync(path.join(binDir, 'java.exe'), '');
    assert.equal(locateJavaBinary({ runtimeDir: tmp, platform: 'linux' }), path.join(binDir, 'java'));
    assert.equal(locateJavaBinary({ runtimeDir: tmp, platform: 'win32' }), path.join(binDir, 'java.exe'));
    assert.equal(locateJavaBinary({ javaHome: '/opt/jdk25', platform: 'linux' }), '/opt/jdk25/bin/java');
    assert.match(locateJavaBinary({ javaHome: 'C:\\jdk25', platform: 'win32' }), /java\.exe$/);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('buildLaunchCommand toggles AppCDS flag cleanly', () => {
  const opts = parseLaunchArgs(['--jar', '/opt/pilot/app.jar', '--port', '9000']);
  const withCds = buildLaunchCommand(opts, { javaBin: '/opt/jre/bin/java', hasCds: true });
  assert.ok(withCds.args.includes(`-XX:SharedArchiveFile=${opts.cds}`));
  assert.ok(withCds.args.includes('--server.port=9000'));

  const withoutCds = buildLaunchCommand({ ...opts, noCds: true }, { javaBin: '/opt/jre/bin/java', hasCds: true });
  assert.ok(!withoutCds.args.some(a => a.startsWith('-XX:SharedArchiveFile=')));
});

test('detectNativeDir and buildLaunchCommand export PILOT_NATIVE_DIR automatically', () => {
  const bundledNative = path.join('/opt/pilot', 'native', 'darwin-arm64');
  const found = detectNativeDir({
    jarPath: '/opt/pilot/app/pilot-server.jar',
    baseEnv: {},
    platform: 'darwin',
    arch: 'arm64',
    existsFn: (p) => p === bundledNative,
  });
  assert.equal(found, bundledNative);

  const opts = parseLaunchArgs(['--jar', '/opt/pilot/app/pilot-server.jar', '--native-dir', '/custom/native']);
  const cmd = buildLaunchCommand(opts, { javaBin: '/opt/jre/bin/java', baseEnv: {} });
  assert.equal(cmd.env.PILOT_NATIVE_DIR, path.resolve('/custom/native'));
});

test('parseLaunchArgs and buildLaunchCommand pass security token via env instead of JVM argv', () => {
  const opts = parseLaunchArgs([
    '--jar', '/opt/pilot/app.jar',
    '--headless',
    '--host', '0.0.0.0',
    '--port', '19999',
    '--token', 'secret-token-123',
  ]);
  assert.equal(opts.headless, true);
  assert.equal(opts.host, '0.0.0.0');
  assert.equal(opts.token, 'secret-token-123');
  const cmd = buildLaunchCommand(opts, { javaBin: '/opt/jre/bin/java', hasCds: false, baseEnv: {} });
  assert.ok(cmd.args.includes('--server.address=0.0.0.0'));
  assert.ok(cmd.args.includes('--server.port=19999'));
  assert.ok(cmd.args.includes('--pilot.desktop.launch=false'));
  assert.ok(cmd.args.includes('--pilot.security.mode=token'));
  assert.equal(cmd.args.some((arg) => arg.includes('pilot.security.token') || arg.includes('secret-token-123')), false);
  assert.equal(cmd.env.PILOT_SECURITY_TOKEN, 'secret-token-123');

  // 也支持仅通过环境变量 PILOT_SECURITY_TOKEN 启用令牌模式
  const envOpts = parseLaunchArgs(['--jar', '/opt/pilot/app.jar', '--headless', '--host', '0.0.0.0']);
  const envCmd = buildLaunchCommand(envOpts, {
    javaBin: '/opt/jre/bin/java',
    hasCds: false,
    baseEnv: { PILOT_SECURITY_TOKEN: 'env-secret-456' },
  });
  assert.ok(envCmd.args.includes('--pilot.security.mode=token'));
  assert.equal(envCmd.args.some((arg) => arg.includes('env-secret-456')), false);
  assert.equal(envCmd.env.PILOT_SECURITY_TOKEN, 'env-secret-456');
});

test('verifyJavaVersion reads stderr or stdout via spawnSync and rejects old JDKs', () => {
  const fromStderr = verifyJavaVersion('/opt/jdk25/bin/java', {
    minMajor: 25,
    spawnSyncFn: () => ({ status: 0, stdout: '', stderr: 'openjdk version "25.0.1" 2025-10-21\n' }),
  });
  assert.equal(fromStderr, 25);

  const fromStdout = verifyJavaVersion('C:\\jdk25\\bin\\java.exe', {
    minMajor: 25,
    spawnSyncFn: () => ({ status: 0, stdout: 'openjdk version "25.0.2" 2026-01-20\r\n', stderr: '' }),
  });
  assert.equal(fromStdout, 25);

  assert.throws(
    () => verifyJavaVersion('/opt/jdk21/bin/java', {
      minMajor: 25,
      spawnSyncFn: () => ({ status: 0, stdout: '', stderr: 'openjdk version "21.0.5" 2024-10-15\n' }),
    }),
    /需要 JDK 25\+/,
  );

  assert.throws(
    () => verifyJavaVersion('/missing/java', {
      minMajor: 25,
      spawnSyncFn: () => ({ error: new Error('spawnSync /missing/java ENOENT') }),
    }),
    /无法执行 Java/,
  );
});

test('launchChildProcess forwards SIGTERM to child process and escalates to SIGKILL on hang', async (t) => {
  if (process.platform === 'win32') {
    t.skip('POSIX 信号转发测试仅在 Unix 平台运行');
    return;
  }
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-launch-sig-'));
  const readyFile = path.join(tmp, 'ready');
  const caughtFile = path.join(tmp, 'caught');
  try {
    // 1. 优雅转发 SIGTERM：子进程捕获 SIGTERM 后写入标记文件并退出
    const proc1 = new EventEmitter();
    const gracefulScript = [
      "const fs = require('node:fs');",
      `process.on('SIGTERM', () => { fs.writeFileSync(${JSON.stringify(caughtFile)}, 'SIGTERM'); process.exit(0); });`,
      `fs.writeFileSync(${JSON.stringify(readyFile)}, 'ok');`,
      'setInterval(() => {}, 1000);',
    ].join(' ');
    const run1 = launchChildProcess(
      { javaBin: process.execPath, args: ['-e', gracefulScript], env: process.env },
      { proc: proc1, forceKillMs: 2000 },
    );
    const deadline1 = Date.now() + 3000;
    while (!fs.existsSync(readyFile) && Date.now() < deadline1) {
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.equal(fs.existsSync(readyFile), true);
    proc1.emit('SIGTERM');
    const code1 = await run1;
    assert.equal(code1, 0);
    assert.equal(fs.readFileSync(caughtFile, 'utf8'), 'SIGTERM');

    // 2. 子进程忽略 SIGTERM 时，超时后自动升级为 SIGKILL 避免孤儿进程
    fs.rmSync(readyFile, { force: true });
    const proc2 = new EventEmitter();
    const stubbornScript = [
      "const fs = require('node:fs');",
      "process.on('SIGTERM', () => {});",
      `fs.writeFileSync(${JSON.stringify(readyFile)}, 'ok');`,
      'setInterval(() => {}, 1000);',
    ].join(' ');
    const run2 = launchChildProcess(
      { javaBin: process.execPath, args: ['-e', stubbornScript], env: process.env },
      { proc: proc2, forceKillMs: 120 },
    );
    const deadline2 = Date.now() + 3000;
    while (!fs.existsSync(readyFile) && Date.now() < deadline2) {
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.equal(fs.existsSync(readyFile), true);
    proc2.emit('SIGTERM');
    const code2 = await run2;
    assert.notEqual(code2, 0);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
