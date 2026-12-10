import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { buildLaunchCommand, locateJavaBinary, parseLaunchArgs } from './pilot-launch.mjs';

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

test('parseLaunchArgs and buildLaunchCommand support headless remote token mode', () => {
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
  const cmd = buildLaunchCommand(opts, { javaBin: '/opt/jre/bin/java', hasCds: false });
  assert.ok(cmd.args.includes('--server.address=0.0.0.0'));
  assert.ok(cmd.args.includes('--server.port=19999'));
  assert.ok(cmd.args.includes('--pilot.desktop.launch=false'));
  assert.ok(cmd.args.includes('--pilot.security.mode=token'));
  assert.ok(cmd.args.includes('--pilot.security.token=secret-token-123'));
});
