import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { buildPlan, detectJava25Home, parseArgs, parseJavaMajor } from './dev-verify.mjs';

test('parseArgs 解析默认模式、指定模式与非法参数', () => {
  assert.deepEqual(parseArgs([]), { mode: 'quick', dryRun: false, help: false });
  assert.deepEqual(parseArgs(['--all', '--dry-run']), { mode: 'all', dryRun: true, help: false });
  assert.deepEqual(parseArgs(['--help']), { mode: 'quick', dryRun: false, help: true });
  assert.throws(() => parseArgs(['--unknown']), /未知参数/);
});

test('parseJavaMajor 兼容 properties 与 version 输出', () => {
  assert.equal(parseJavaMajor('    java.specification.version = 25\n'), 25);
  assert.equal(parseJavaMajor('openjdk version "25.0.5" 2026-01-01'), 25);
  assert.equal(parseJavaMajor('openjdk version "17.0.19"'), 17);
  assert.equal(parseJavaMajor(''), 0);
});

test('detectJava25Home 优先选择可用的 JDK 25 目录并跳过低版本', () => {
  const root = mkdtempSync(join(tmpdir(), 'pilot-dev-verify-'));
  try {
    const jdk17 = join(root, 'jdk-17');
    const jdk25 = join(root, '.pilot', 'bootstrap', 'jdk25-linux');
    mkdirSync(join(jdk17, 'bin'), { recursive: true });
    mkdirSync(join(jdk25, 'bin'), { recursive: true });
    writeFileSync(join(jdk17, 'bin', 'java'), '');
    writeFileSync(join(jdk17, 'bin', 'javac'), '');
    writeFileSync(join(jdk25, 'bin', 'java'), '');
    writeFileSync(join(jdk25, 'bin', 'javac'), '');

    const found = detectJava25Home({
      env: { JAVA_HOME: jdk17 },
      platform: 'linux',
      repoRoot: root,
      probeJava: (bin) => (bin.includes('jdk25') ? 25 : 17),
      probeCommand: () => ''
    });
    assert.equal(found, jdk25);

    const missing = detectJava25Home({
      env: { JAVA_HOME: jdk17 },
      platform: 'linux',
      repoRoot: root,
      probeJava: () => 17,
      probeCommand: () => ''
    });
    assert.equal(missing, null);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('buildPlan 按平台生成跨平台 Maven 与 npm 命令', () => {
  const winPlan = buildPlan('backend', { platform: 'win32', repoRoot: 'C:\\pilot', nodeExec: 'node.exe' });
  assert.equal(winPlan.length, 1);
  assert.match(winPlan[0].cmd, /mvnw\.cmd$/);
  assert.deepEqual(winPlan[0].args, ['-B', '-ntp', 'verify']);

  const unixQuick = buildPlan('quick', { platform: 'darwin', repoRoot: '/repo', nodeExec: 'node' });
  assert.equal(unixQuick.length, 6);
  assert.equal(unixQuick.at(-1).cmd, 'sh');
  assert.equal(unixQuick.at(-1).needsJava, true);
});
