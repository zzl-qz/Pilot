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

test('openExternalUrl falls back to browser window.open when desktop bridge fails', async () => {
  let openedArgs = null;
  const result = await openExternalUrl(PILOT_GITHUB_URL, {
    desktopOpen: async () => ({ ok: false, error: 'ipc error' }),
    browserOpen: (url, target, features) => {
      openedArgs = [url, target, features];
      return { closed: false };
    },
    copyText: async () => true
  });
  assert.equal(result.ok, true);
  assert.deepEqual(openedArgs, [PILOT_GITHUB_URL, '_blank', 'noopener,noreferrer']);
});

test('openExternalUrl copies link to clipboard and warns user when browser blocks popup', async () => {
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
