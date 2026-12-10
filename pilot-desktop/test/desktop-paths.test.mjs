// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  resolveBrowserHome,
  resolveDefaultEndpointFile,
  resolveStateDirectory
} from '../desktop-paths.mjs';

test('resolveBrowserHome resolves relative env overrides and detects repo root across win32 and posix', () => {
  const fromRelativeEnv = resolveBrowserHome({
    env: { pilot_browser_home: 'custom\\browser' },
    cwd: 'D:\\Pilot',
    platform: 'win32'
  });
  assert.equal(fromRelativeEnv, 'D:\\Pilot\\custom\\browser');

  const files = new Set(['/repo/pom.xml', '/repo/pilot-server/pom.xml']);
  const fromRepo = resolveBrowserHome({
    env: {},
    cwd: '/repo/pilot-desktop',
    moduleDir: '/repo/pilot-desktop',
    platform: 'linux',
    hasFile: (candidate) => files.has(candidate)
  });
  assert.equal(fromRepo, '/repo/.pilot/browser');
});

test('resolveStateDirectory reports fallback error and rejects invalid options', () => {
  const reported = [];
  const resolved = resolveStateDirectory({
    env: {},
    getUserDataDir: () => { throw new Error('app not ready'); },
    fallbackDir: '/fallback/state',
    onFallback: (caught) => reported.push(caught.message)
  });
  assert.equal(resolved, '/fallback/state');
  assert.deepEqual(reported, ['app not ready']);
  assert.throws(() => resolveStateDirectory(null), /expected plain options object/);
});

test('resolveDefaultEndpointFile matches Windows case-insensitive LocalAppData, macOS, and Linux', () => {
  const windowsPath = resolveDefaultEndpointFile({
    platform: 'win32',
    env: { LocalAppData: 'C:\\Users\\Alice\\AppData\\Local' },
    homeDirectory: 'C:\\Users\\Alice'
  });
  assert.equal(windowsPath, 'C:\\Users\\Alice\\AppData\\Local\\Pilot\\run\\desktop-browser.json');
  assert.equal(
    resolveDefaultEndpointFile({ platform: 'darwin', env: {}, homeDirectory: '/Users/alice' }),
    '/Users/alice/.pilot/run/desktop-browser.json'
  );
  assert.equal(
    resolveDefaultEndpointFile({ platform: 'linux', env: {}, homeDirectory: '/home/alice' }),
    '/home/alice/.pilot/run/desktop-browser.json'
  );
  assert.throws(
    () => resolveDefaultEndpointFile({ platform: 'linux', env: {}, homeDirectory: '' }),
    /expected non-empty path string/
  );
});
