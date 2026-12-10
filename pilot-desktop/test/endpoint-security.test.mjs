// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import { createDesktopClipboardBridge } from '../clipboard-bridge.mjs';
import { canEnableRemoteDebugging, restrictEndpointPermissions } from '../endpoint-security.mjs';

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
  assert.equal(recordedCalls[0].commandArgs[3], 'DOMAIN\\alice:(R,W)');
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
