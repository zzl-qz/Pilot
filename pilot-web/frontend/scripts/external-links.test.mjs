// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  PILOT_GITHUB_URL,
  isSafeExternalHttpUrl,
  openExternalUrl
} from '../src/lib/external-links.ts';

test('PILOT_GITHUB_URL and isSafeExternalHttpUrl enforce safe http/https URLs', () => {
  assert.equal(PILOT_GITHUB_URL, 'https://github.com/zzl-qz/Pilot');
  assert.equal(isSafeExternalHttpUrl(PILOT_GITHUB_URL), true);
  assert.equal(isSafeExternalHttpUrl('  http://example.com/docs  '), true);
  assert.equal(isSafeExternalHttpUrl('file:///etc/passwd'), false);
  assert.equal(isSafeExternalHttpUrl('javascript:alert(1)'), false);
  assert.equal(isSafeExternalHttpUrl('https://user:pass@github.com/zzl-qz/Pilot'), false);
  assert.equal(isSafeExternalHttpUrl('not-a-valid-url'), false);
});

test('openExternalUrl prefers desktop bridge and does not invoke browser window.open', async () => {
  let browserCalled = false;
  let receivedUrl = '';
  const result = await openExternalUrl(PILOT_GITHUB_URL, {
    desktopOpen: async (url) => {
      receivedUrl = url;
      return { ok: true };
    },
    browserOpen: () => {
      browserCalled = true;
      return {};
    },
    copyText: async () => true
  });
  assert.equal(result.ok, true);
  assert.equal(result.copied, false);
  assert.equal(receivedUrl, PILOT_GITHUB_URL);
  assert.equal(browserCalled, false);
});

test('openExternalUrl opens synchronously from the user gesture and safely navigates the popup', async () => {
  let openedArgs = null;
  let navigatedTo = '';
  let disconnected = false;
  const popup = {
    opener: {},
    document: {
      createElement: () => ({ name: '', content: '' }),
      head: { append: () => {} }
    },
    location: { replace: (url) => { navigatedTo = url; } },
    close: () => {}
  };
  const result = await openExternalUrl(PILOT_GITHUB_URL, {
    browserOpen: (url, target, features) => {
      openedArgs = [url, target, features];
      return popup;
    },
    copyText: async () => true
  });
  disconnected = popup.opener === null;
  assert.equal(result.ok, true);
  assert.deepEqual(openedArgs, ['about:blank', '_blank', '']);
  assert.equal(disconnected, true);
  assert.equal(navigatedTo, PILOT_GITHUB_URL);
});

test('openExternalUrl does not attempt a browser popup after asynchronous desktop bridge failure', async () => {
  let browserCalled = false;
  let copiedText = '';
  const result = await openExternalUrl(PILOT_GITHUB_URL, {
    desktopOpen: async () => ({ ok: false, error: 'ipc error' }),
    browserOpen: () => { browserCalled = true; return null; },
    copyText: async (text) => { copiedText = text; return true; }
  });
  assert.equal(result.ok, false);
  assert.equal(result.copied, true);
  assert.equal(browserCalled, false);
  assert.equal(copiedText, PILOT_GITHUB_URL);
});

test('openExternalUrl reports popup blocking when browser refuses the synchronous window.open call', async () => {
  let copiedText = '';
  const result = await openExternalUrl(PILOT_GITHUB_URL, {
    desktopOpen: async () => { throw new Error('bridge unavailable'); },
    browserOpen: () => null,
    copyText: async (text) => {
      copiedText = text;
      return true;
    }
  });
  assert.equal(result.ok, false);
  assert.equal(result.copied, true);
  assert.equal(copiedText, PILOT_GITHUB_URL);
  assert.match(result.message, /复制/);
});

test('openExternalUrl rejects unsafe protocols without calling openers', async () => {
  let openerInvoked = false;
  const result = await openExternalUrl('javascript:alert(1)', {
    desktopOpen: async () => {
      openerInvoked = true;
      return { ok: true };
    },
    browserOpen: () => {
      openerInvoked = true;
      return {};
    },
    copyText: async () => {
      openerInvoked = true;
      return true;
    }
  });
  assert.equal(result.ok, false);
  assert.equal(result.copied, false);
  assert.equal(openerInvoked, false);
});
