import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';

import {
  createHumanHandlers,
  handleCertInfo,
  handleClearSiteData,
  handleExportProfileState,
  handleImportProfileState,
  handleListDownloads,
  handleSaveImage,
  recordDownloadEvent
} from '../../main/resources/browser/actions-human.mjs';

const VALID_PNG = Buffer.from([
  0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
  0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
  0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01
]);
const VALID_JPEG = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46]);
const SPOOFED_PE_EXE = Buffer.from([0x4d, 0x5a, 0x90, 0x00, 0x03, 0x00, 0x00, 0x00]);

function mockResponse(bodyBytes, { ok = true, status = 200, contentType = 'image/png', url = '' } = {}) {
  const buf = Buffer.isBuffer(bodyBytes) ? bodyBytes : Buffer.from(bodyBytes);
  return {
    ok,
    status,
    url,
    headers: { get: (name) => (String(name).toLowerCase() === 'content-type' ? contentType : null) },
    arrayBuffer: async () => buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength)
  };
}

test('handleCertInfo 对空白页与 http/localhost 诚实返回非加密状态，对 https 解析 CDP 证书详情', async () => {
  const blankRes = await handleCertInfo({ page: { url: () => 'about:blank' } });
  assert.equal(blankRes.ok, true);
  assert.equal(blankRes.isSecure, false);
  assert.equal(blankRes.state, 'neutral');

  const localRes = await handleCertInfo({ page: { url: () => 'http://localhost:5173/dashboard' } });
  assert.equal(localRes.ok, true);
  assert.equal(localRes.isSecure, false);
  assert.equal(localRes.state, 'local-http');
  assert.equal(localRes.origin, 'http://localhost:5173');

  const plainHttp = await handleCertInfo({ page: { url: () => 'http://legacy.example.com/' } });
  assert.equal(plainHttp.isSecure, false);
  assert.equal(plainHttp.state, 'insecure');

  const listeners = new Map();
  const mockCdp = {
    on(event, fn) {
      listeners.set(event, fn);
    },
    off(event) {
      listeners.delete(event);
    },
    async send(method) {
      if (method === 'Security.enable') {
        const cb = listeners.get('Security.visibleSecurityStateChanged');
        if (cb) {
          cb({
            visibleSecurityState: {
              securityState: 'secure',
              certificateSecurityState: {
                protocol: 'TLS 1.3',
                cipher: 'AES_128_GCM',
                subjectName: '*.example.com',
                issuer: 'Let\'s Encrypt R11',
                validFrom: 1735689600,
                validTo: 1767225600,
                sanList: ['example.com', '*.example.com']
              }
            }
          });
        }
        return {};
      }
      return {};
    }
  };
  const httpsRes = await handleCertInfo({
    page: { url: () => 'https://app.example.com/settings?token=secret123' },
    cdp: mockCdp
  });
  assert.equal(httpsRes.ok, true);
  assert.equal(httpsRes.isSecure, true);
  assert.equal(httpsRes.state, 'secure');
  assert.equal(httpsRes.origin, 'https://app.example.com');
  assert.equal(httpsRes.subjectName, '*.example.com');
  assert.equal(httpsRes.issuer, 'Let\'s Encrypt R11');
  assert.equal(httpsRes.protocol, 'TLS 1.3');
  assert.equal(httpsRes.cipher, 'AES_128_GCM');
  assert.deepEqual(httpsRes.sanList, ['example.com', '*.example.com']);
  assert.equal(httpsRes.validFrom, '2025-01-01T00:00:00.000Z');
  assert.equal(httpsRes.validTo, '2026-01-01T00:00:00.000Z');
  assert.doesNotMatch(httpsRes.url, /secret123/);
  assert.equal(JSON.parse(httpsRes.text).subjectName, '*.example.com');
});

test('handleClearSiteData 按站点 origin 调用 CDP 清理并仅删除匹配域名的 Cookie，拒绝非法源', async () => {
  const cdpCalls = [];
  const clearedCookieFilters = [];
  const ctx = {
    page: { url: () => 'https://app.example.com/account' },
    cdp: {
      async send(method, params) {
        cdpCalls.push({ method, params });
        return {};
      }
    },
    context: {
      async cookies() {
        return [
          { name: 'sid', domain: '.example.com' },
          { name: 'app', domain: 'app.example.com' },
          { name: 'other', domain: 'unrelated.org' }
        ];
      },
      async clearCookies(filter) {
        clearedCookieFilters.push(filter);
      }
    }
  };

  const res = await handleClearSiteData(ctx, { origin: 'https://app.example.com/path?a=1' });
  assert.equal(res.ok, true);
  assert.equal(res.origin, 'https://app.example.com');
  assert.deepEqual(cdpCalls, [{
    method: 'Storage.clearDataForOrigin',
    params: {
      origin: 'https://app.example.com',
      storageTypes: 'cookies,local_storage,indexeddb,cache_storage,service_workers'
    }
  }]);
  assert.equal(res.removedCookies, 2);
  assert.equal(clearedCookieFilters.some((f) => f && f.domain === 'app.example.com'), true);
  assert.equal(clearedCookieFilters.some((f) => f && f.domain === '.example.com'), true);
  assert.equal(clearedCookieFilters.some((f) => f && f.domain === 'unrelated.org'), false);
  assert.equal(clearedCookieFilters.every((f) => Boolean(f && f.domain)), true);

  await assert.rejects(() => handleClearSiteData(ctx, { origin: 'file:///etc/passwd' }), /仅支持 http\/https/);
  await assert.rejects(() => handleClearSiteData(ctx, { origin: '*' }), /合法的 http\(s\) 站点 origin/);
});

test('recordDownloadEvent 与 handleListDownloads 维护有界历史并强制执行下载安全审查', async () => {
  const session = { id: 'sess-dl' };
  const safe = recordDownloadEvent(session, {
    filename: 'report.pdf',
    url: 'https://docs.example.com/report.pdf',
    savedPath: '/tmp/report.pdf',
    bytes: 2048,
    mime: 'application/pdf',
    headBytes: Buffer.from('%PDF-1.7')
  });
  assert.equal(safe.securityStatus, 'allowed');
  assert.equal(safe.state, 'completed');

  const blockedExe = recordDownloadEvent(session, {
    filename: 'installer.exe',
    url: 'https://bad.example.com/installer.exe',
    bytes: 512,
    mime: 'application/octet-stream',
    headBytes: SPOOFED_PE_EXE
  });
  assert.equal(blockedExe.securityStatus, 'blocked');
  assert.equal(blockedExe.state, 'blocked');
  assert.match(blockedExe.securityReason, /危险文件类型|伪装/);

  const blockedSpoof = recordDownloadEvent(session, {
    filename: 'invoice.txt',
    url: 'https://bad.example.com/invoice.txt',
    bytes: 512,
    mime: 'text/plain',
    headBytes: SPOOFED_PE_EXE
  });
  assert.equal(blockedSpoof.securityStatus, 'blocked');
  assert.equal(blockedSpoof.state, 'blocked');

  const list = await handleListDownloads(session);
  assert.equal(list.ok, true);
  assert.equal(list.count, 3);
  assert.equal(list.downloads[0].filename, 'invoice.txt');
});

test('handleSaveImage 校验 PNG/JPEG/SVG 魔数、拒绝伪装 EXE 与不安全 SVG 及 file/SSRF 地址', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pilot-human-img-'));
  try {
    const session = {
      id: 'sess-img',
      browserHome: dir,
      page: { url: () => 'http://localhost:5173/gallery' }
    };

    // 1. 合法同源 PNG 保存成功并记录到下载历史
    const pngRes = await handleSaveImage(session, {
      imageUrl: 'http://localhost:5173/assets/hero.png',
      fetchImpl: async () => mockResponse(VALID_PNG, { contentType: 'image/png' })
    });
    assert.equal(pngRes.ok, true);
    assert.equal(pngRes.filename, 'hero.png');
    assert.equal(pngRes.bytes, VALID_PNG.length);
    assert.equal(existsSync(pngRes.path), true);
    assert.deepEqual(readFileSync(pngRes.path), VALID_PNG);

    // 2. 合法 JPEG 保存成功
    const jpgRes = await handleSaveImage(session, {
      imageUrl: 'http://localhost:5173/assets/photo.jpeg',
      fetchImpl: async () => mockResponse(VALID_JPEG, { contentType: 'image/jpeg' })
    });
    assert.equal(jpgRes.ok, true);
    assert.equal(jpgRes.mime, 'image/jpeg');

    // 3. 伪装成 .png 的 Windows PE 可执行文件必须被拒绝且不落盘
    const beforeFiles = readdirSync(join(dir, 'downloads', 'sess-img')).length;
    await assert.rejects(() => handleSaveImage(session, {
      imageUrl: 'http://localhost:5173/assets/spoof.png',
      fetchImpl: async () => mockResponse(SPOOFED_PE_EXE, { contentType: 'image/png' })
    }), /伪装|可执行|魔数/);
    assert.equal(readdirSync(join(dir, 'downloads', 'sess-img')).length, beforeFiles);

    // 4. 扩展名与真实魔数不一致（PNG 字节声称 .jpg）必须被拒绝
    await assert.rejects(() => handleSaveImage(session, {
      imageUrl: 'http://localhost:5173/assets/mismatch.jpg',
      fetchImpl: async () => mockResponse(VALID_PNG, { contentType: 'image/jpeg' })
    }), /不一致/);

    // 5. 含 <script> 的 SVG 必须被拒绝；干净 SVG 允许保存
    await assert.rejects(() => handleSaveImage(session, {
      imageUrl: 'http://localhost:5173/assets/xss.svg',
      fetchImpl: async () => mockResponse('<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>', {
        contentType: 'image/svg+xml'
      })
    }), /脚本|事件处理器/);

    const svgRes = await handleSaveImage(session, {
      imageUrl: 'http://localhost:5173/assets/icon.svg',
      fetchImpl: async () => mockResponse('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><circle cx="8" cy="8" r="6"/></svg>', {
        contentType: 'image/svg+xml'
      })
    });
    assert.equal(svgRes.ok, true);
    assert.equal(svgRes.mime, 'image/svg+xml');

    // 6. 阻断 file:// 与跨源私网 SSRF
    await assert.rejects(() => handleSaveImage(session, {
      imageUrl: 'file:///etc/passwd',
      fetchImpl: async () => mockResponse(VALID_PNG)
    }), /非网页协议/);

    const externalPageSession = {
      id: 'sess-ext',
      browserHome: dir,
      page: { url: () => 'https://public.example.com/post' }
    };
    await assert.rejects(() => handleSaveImage(externalPageSession, {
      imageUrl: 'http://169.254.169.254/latest/meta-data',
      fetchImpl: async () => mockResponse(VALID_PNG)
    }), /跨源|私有地址/);

    const history = await handleListDownloads(session);
    assert.equal(history.downloads.some((item) => item.filename === 'spoof.png' && item.securityStatus === 'blocked'), true);
    assert.equal(history.downloads.some((item) => item.filename === 'hero.png' && item.securityStatus === 'allowed'), true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('handleExportProfileState 与 handleImportProfileState 读写隔离账号档案并阻断路径穿越与外部 Chrome', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'pilot-human-profile-'));
  try {
    const savedState = {
      cookies: [{ name: 'session_id', value: 'abc', domain: 'work.example.com', path: '/' }],
      origins: [{ origin: 'https://work.example.com', localStorage: [{ name: 'theme', value: 'dark' }] }]
    };
    const exportSession = {
      id: 's1',
      browserHome: dir,
      context: { storageState: async () => savedState }
    };

    const exported = await handleExportProfileState(exportSession, { profileId: 'work' });
    assert.equal(exported.ok, true);
    assert.equal(exported.profileId, 'work');
    assert.equal(exported.cookieCount, 1);
    assert.equal(exported.originCount, 1);
    assert.equal(exported.path, join(dir, 'profiles', 'work', 'storage-state.json'));
    assert.equal(existsSync(exported.path), true);

    const addedCookies = [];
    const initScripts = [];
    const evalCalls = [];
    const importSession = {
      id: 's2',
      browserHome: dir,
      context: {
        addCookies: async (cookies) => addedCookies.push(...cookies),
        addInitScript: async (fn, arg) => initScripts.push({ fn, arg })
      },
      page: {
        isClosed: () => false,
        evaluate: async (fn, arg) => evalCalls.push({ fn, arg })
      }
    };

    const imported = await handleImportProfileState(importSession, { profileId: 'work' });
    assert.equal(imported.ok, true);
    assert.equal(imported.loaded, true);
    assert.equal(addedCookies.length, 1);
    assert.equal(addedCookies[0].name, 'session_id');
    assert.equal(initScripts.length, 1);
    assert.equal(evalCalls.length, 1);

    // 尚未保存的档案温和返回 loaded: false
    const missing = await handleImportProfileState(importSession, { profileId: 'fresh-account' });
    assert.equal(missing.ok, true);
    assert.equal(missing.loaded, false);

    // 路径穿越与非法档案名必须拒绝
    await assert.rejects(() => handleExportProfileState(exportSession, { profileId: '../escape' }), /无效的档案标识/);
    await assert.rejects(() => handleImportProfileState(importSession, { profileId: 'a/b' }), /无效的档案标识/);

    // 外部 Chrome / 桌面会话必须拒绝导出或覆盖登录态
    await assert.rejects(
      () => handleExportProfileState({ external: true, context: { storageState: async () => ({}) } }, { profileId: 'work' }),
      /外部 Chrome/
    );
    await assert.rejects(
      () => handleImportProfileState({ desktop: true, context: {} }, { profileId: 'work' }),
      /桌面/
    );

    const wired = createHumanHandlers({ browserHome: dir });
    assert.deepEqual(
      Object.keys(wired).sort(),
      ['cert_info', 'clear_site_data', 'export_profile_state', 'import_profile_state', 'list_downloads', 'save_image']
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
