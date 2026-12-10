// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir, userInfo } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { promisify } from 'node:util';
import { createDesktopClipboardBridge } from '../clipboard-bridge.mjs';
import { writeFileAtomic } from '../desktop-shell.mjs';
import { canEnableRemoteDebugging, restrictEndpointPermissions, writeSecuredEndpointFile } from '../endpoint-security.mjs';

const execFileAsync = promisify(execFile);

function createMockClipboard() {
  let storedPayload = null;
  let isCleared = false;
  return {
    wasCleared: () => isCleared,
    clipboard: {
      readText: () => storedPayload?.text || '',
      readHTML: () => storedPayload?.html || '',
      readRTF: () => storedPayload?.rtf || '',
      readImage: () => ({ isEmpty: () => true }),
      write: (payload) => { storedPayload = payload; },
      clear: () => { storedPayload = null; isCleared = true; }
    }
  };
}

test('canEnableRemoteDebugging disables CDP by default and respects opt-in/disable', () => {
  assert.equal(canEnableRemoteDebugging({}), false);
  assert.equal(canEnableRemoteDebugging({ PILOT_DESKTOP_ENABLE_CDP: '1' }), true);
  assert.equal(canEnableRemoteDebugging({ PILOT_DESKTOP_CDP_PORT: '43210' }), true);
  assert.equal(canEnableRemoteDebugging({ PILOT_DESKTOP_ENABLE_CDP: '1', PILOT_DESKTOP_DISABLE_CDP: '1' }), false);
  assert.throws(() => canEnableRemoteDebugging(null), /expected plain key-value object/);
});

test('restrictEndpointPermissions applies icacls with principal on Windows and skips POSIX', async () => {
  const recordedCalls = [];
  const runMock = async (executable, commandArgs) => recordedCalls.push({ executable, commandArgs });
  assert.equal(await restrictEndpointPermissions('/tmp/ep.json', { platform: 'darwin', runCommand: runMock }), false);
  const isApplied = await restrictEndpointPermissions('C:\\Pilot\\ep.json', {
    platform: 'win32',
    principal: 'DOMAIN\\alice',
    runCommand: runMock
  });
  assert.equal(isApplied, true);
  assert.equal(recordedCalls[0].commandArgs[3], 'DOMAIN\\alice:F');
});

test('writeSecuredEndpointFile recovers from Windows EPERM by repairing ACL and retrying', async () => {
  const events = [];
  let writeAttempts = 0;
  await writeSecuredEndpointFile('C:\\Pilot\\ep.json', '{"ok":true}', {
    platform: 'win32',
    principal: 'DOMAIN\\alice',
    writeAtomic: async () => {
      writeAttempts += 1;
      events.push(`write:${writeAttempts}`);
      if (writeAttempts === 1) {
        const error = new Error('operation not permitted');
        error.code = 'EPERM';
        throw error;
      }
    },
    runCommand: async (_exe, args) => events.push(`acl:${args[3]}`)
  });
  assert.deepEqual(events, ['write:1', 'acl:DOMAIN\\alice:F', 'write:2', 'acl:DOMAIN\\alice:F']);
});

test('writeSecuredEndpointFile real Windows NTFS self-heals legacy (R,W) file and allows overwrite and delete', { skip: process.platform !== 'win32' }, async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pilot-endpoint-acl-'));
  const filePath = join(dir, 'desktop-browser.json');
  try {
    writeFileSync(filePath, '{"stale":true}', 'utf8');
    const domain = process.env.USERDOMAIN;
    const principal = domain ? `${domain}\\${userInfo().username}` : userInfo().username;
    await execFileAsync('icacls.exe', [filePath, '/inheritance:r', '/grant:r', `${principal}:(R,W)`], { windowsHide: true });

    await writeSecuredEndpointFile(filePath, '{"pid":1}', { writeAtomic: writeFileAtomic });
    assert.equal(readFileSync(filePath, 'utf8'), '{"pid":1}');

    await writeSecuredEndpointFile(filePath, '{"pid":2}', { writeAtomic: writeFileAtomic });
    assert.equal(readFileSync(filePath, 'utf8'), '{"pid":2}');

    rmSync(filePath, { force: true });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('restrictEndpointPermissions reports icacls failures and rejects blank filePath', async () => {
  const diagnostics = [];
  const isApplied = await restrictEndpointPermissions('C:\\Pilot\\ep.json', {
    platform: 'win32',
    principal: 'DOMAIN\\alice',
    runCommand: async () => { throw new Error('access denied'); },
    onDiagnostic: (kind, detail) => diagnostics.push({ kind, detail })
  });
  assert.equal(isApplied, false);
  assert.equal(diagnostics[0].kind, 'endpoint-acl-failed');
  await assert.rejects(() => restrictEndpointPermissions('  '), /expected non-empty endpoint file path/);
});

test('createDesktopClipboardBridge reads, writes, clears, and reports invalid PNG', async () => {
  const mock = createMockClipboard();
  const diagnostics = [];
  const bridge = createDesktopClipboardBridge({
    clipboard: mock.clipboard,
    nativeImage: { createFromBuffer: () => { throw new Error('bad png'); } },
    onDiagnostic: (kind, detail) => diagnostics.push({ kind, detail })
  });
  await bridge.clipboardWrite({ text: 'hello', html: '<b>hello</b>' });
  assert.equal((await bridge.clipboardRead()).text, 'hello');
  await bridge.clipboardRestore({ imagePng: 'invalid' });
  assert.equal(mock.wasCleared(), true);
  assert.equal(diagnostics[0].kind, 'clipboard-image-invalid');
});
