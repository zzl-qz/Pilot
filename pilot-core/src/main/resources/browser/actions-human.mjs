// 人用侧栏浏览器增强处理器：TLS 证书详情、按站点清数据、下载抽屉、图片安全保存与隔离多账号 Profile 持久化。
import { X509Certificate } from 'node:crypto';
import { chmodSync, existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { extname, join, resolve, sep } from 'node:path';
import {
  inspectDownloadSafety, isLoopbackHost, maxDownloadBytesFromEnv, publicHttps,
  sanitizeDiagnosticUrl, sanitizeDownloadFilename
} from './browser-policy.mjs';

const SITE_STORAGE_LIST = Object.freeze(['cookies', 'local_storage', 'indexeddb', 'cache_storage', 'service_workers']);
const SITE_STORAGE_TYPES = SITE_STORAGE_LIST.join(',');
const PROFILE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/;
const MAX_DOWNLOAD_HISTORY = 50;
const MAX_IMAGE_BYTES = 20 * 1024 * 1024;
const ALLOWED_IMAGE_EXTS = new Set(['.png', '.jpg', '.jpeg', '.gif', '.webp', '.svg']);
const SVG_UNSAFE_RE = /<script\b|<foreignObject\b|javascript\s*:|\bon[a-z]+\s*=/i;
const PNG_MAGIC = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
let downloadSeq = 0;

const unwrapSession = (ctx) => (ctx && typeof ctx === 'object' ? (ctx.current || ctx.session || ctx) : {});
const resolveBrowserHome = (ctx, cmd) => resolve(String(cmd?.browserHome || ctx?.browserHome || process.env.PILOT_BROWSER_HOME || process.cwd()));
const withText = (payload) => ({ ...payload, text: JSON.stringify(payload) });

function tryParseUrl(raw, base = undefined) {
  if (!raw) return null;
  try { return base ? new URL(raw, base) : new URL(raw); }
  catch (ignored) { void ignored; return null; }
}

function safeSegment(raw, fallback = 'default') {
  const cleaned = String(raw || '').trim().toLowerCase().replace(/[^a-z0-9_-]+/g, '-').replace(/^-+|-+$/g, '');
  return cleaned ? cleaned.slice(0, 48) : fallback;
}

function parseIsoTime(value) {
  if (value === null || value === undefined || value === '') return null;
  if (typeof value === 'number' && Number.isFinite(value)) {
    const d = new Date(value < 1e12 ? value * 1000 : value);
    return Number.isNaN(d.getTime()) ? null : d.toISOString();
  }
  const parsed = new Date(String(value));
  return Number.isNaN(parsed.getTime()) ? String(value) : parsed.toISOString();
}

function parseSanList(rawSan) {
  if (Array.isArray(rawSan)) return rawSan.map((v) => String(v || '').trim()).filter(Boolean).slice(0, 20);
  const text = String(rawSan || '').trim();
  return text ? text.split(',').map((p) => p.trim().replace(/^(?:DNS|IP Address|URI):/i, '').trim()).filter(Boolean).slice(0, 20) : [];
}

function parseDerCertificate(base64Der) {
  try {
    const cert = new X509Certificate(Buffer.from(String(base64Der), 'base64'));
    const dn = (raw, key) => new RegExp(`(?:^|[\\n,])\\s*${key}=([^\\n,]+)`).exec(String(raw || ''))?.[1]?.trim() || '';
    return {
      subjectName: dn(cert.subject, 'CN') || cert.subject,
      issuer: dn(cert.issuer, 'CN') || dn(cert.issuer, 'O') || cert.issuer,
      validFrom: parseIsoTime(cert.validFrom), validTo: parseIsoTime(cert.validTo),
      sanList: parseSanList(cert.subjectAltName)
    };
  } catch (ignored) { void ignored; return null; }
}

async function withCdp(session, page, task) {
  let cdp = null;
  let owned = false;
  if (typeof session?.cdp?.send === 'function') cdp = session.cdp;
  else if (typeof session?.getCdpSession === 'function') cdp = await session.getCdpSession(page);
  else if (page && typeof session?.stealthSessions?.get?.(page)?.ensureSession === 'function') {
    cdp = await session.stealthSessions.get(page).ensureSession();
  } else {
    const pageCtx = typeof page?.context === 'function' ? page.context() : session?.context;
    if (page && typeof pageCtx?.newCDPSession === 'function') {
      cdp = await pageCtx.newCDPSession(page);
      owned = true;
    }
  }
  try { return await task(cdp); }
  finally { if (owned && typeof cdp?.detach === 'function') await cdp.detach().catch(() => {}); }
}

async function querySecurityViaCdp(cdp, origin) {
  const details = { state: '', protocol: '', cipher: '', subjectName: '', issuer: '', validFrom: null, validTo: null, sanList: [] };
  if (typeof cdp?.send !== 'function') return details;
  let onVisible = null;
  const waitEvent = typeof cdp.on === 'function' ? new Promise((done) => {
    onVisible = (evt) => done(evt);
    cdp.on('Security.visibleSecurityStateChanged', onVisible);
    setTimeout(() => done(null), 120);
  }) : Promise.resolve(null);
  const enabled = await cdp.send('Security.enable').catch(() => null);
  const visibleEvent = enabled?.visibleSecurityState ? enabled : await waitEvent;
  if (onVisible && typeof cdp.off === 'function') cdp.off('Security.visibleSecurityStateChanged', onVisible);

  const vis = visibleEvent?.visibleSecurityState || visibleEvent;
  const certState = vis?.certificateSecurityState;
  if (vis?.securityState) details.state = String(vis.securityState);
  if (certState && typeof certState === 'object') {
    Object.assign(details, {
      protocol: String(certState.protocol || ''), cipher: String(certState.cipher || ''),
      subjectName: String(certState.subjectName || ''), issuer: String(certState.issuer || ''),
      validFrom: parseIsoTime(certState.validFrom), validTo: parseIsoTime(certState.validTo),
      sanList: parseSanList(certState.sanList)
    });
    const parsedDer = !details.subjectName && certState.certificate?.[0] ? parseDerCertificate(certState.certificate[0]) : null;
    if (parsedDer) Object.assign(details, parsedDer);
  }
  if (!details.subjectName || !details.issuer || !details.validTo) {
    const certResp = await cdp.send('Network.getCertificate', { origin }).catch(() => null);
    const parsed = certResp?.tableNames?.[0] ? parseDerCertificate(certResp.tableNames[0]) : null;
    if (parsed) {
      details.subjectName ||= parsed.subjectName;
      details.issuer ||= parsed.issuer;
      details.validFrom ||= parsed.validFrom;
      details.validTo ||= parsed.validTo;
      if (!details.sanList.length) details.sanList = parsed.sanList;
    }
  }
  return details;
}

function buildCertPayload(rawUrl, overrides) {
  return withText({
    ok: true, origin: '', url: sanitizeDiagnosticUrl(rawUrl), isSecure: false, state: 'neutral',
    subjectName: '', issuer: '', validFrom: null, validTo: null, protocol: '', cipher: '', sanList: [], note: '',
    ...overrides
  });
}

/** 读取当前活动页面的 TLS 证书与安全连接详情；对 http / localhost / about:blank 诚实返回非加密说明。 */
export async function handleCertInfo(ctx, cmd = {}) {
  const session = unwrapSession(ctx);
  const page = session?.page;
  const rawUrl = String(cmd?.url || (page && !page.isClosed?.() ? page.url?.() : '') || '').trim();
  const parsed = tryParseUrl(rawUrl);

  if (!parsed || (parsed.protocol !== 'http:' && parsed.protocol !== 'https:')) {
    return buildCertPayload(rawUrl, { note: '当前页面未建立 HTTPS 连接（空白页或非网页地址）。' });
  }
  if (parsed.protocol === 'http:') {
    const local = isLoopbackHost(parsed.hostname);
    return buildCertPayload(rawUrl, {
      origin: parsed.origin, state: local ? 'local-http' : 'insecure', subjectName: parsed.hostname, protocol: 'HTTP',
      note: local ? '当前为本机回环 HTTP 开发地址，未启用 TLS 证书。' : '当前为明文 HTTP 连接，未启用 TLS 加密。'
    });
  }

  const cdpInfo = await withCdp(session, page, (cdp) => querySecurityViaCdp(cdp, parsed.origin));
  let fallback = cmd?.securityDetails || session?.lastSecurityDetails || null;
  if (!fallback && typeof session?.lastMainResponse?.securityDetails === 'function') {
    fallback = await session.lastMainResponse.securityDetails().catch(() => null);
  }
  const state = cdpInfo.state || 'secure';
  const isSecure = state === 'secure' || (state !== 'insecure' && state !== 'insecure-broken');
  return buildCertPayload(rawUrl, {
    origin: parsed.origin, isSecure, state,
    subjectName: cdpInfo.subjectName || String(fallback?.subjectName || parsed.hostname),
    issuer: cdpInfo.issuer || String(fallback?.issuer || ''),
    validFrom: cdpInfo.validFrom || parseIsoTime(fallback?.validFrom),
    validTo: cdpInfo.validTo || parseIsoTime(fallback?.validTo),
    protocol: cdpInfo.protocol || String(fallback?.protocol || 'TLS'),
    cipher: cdpInfo.cipher || String(fallback?.cipher || ''),
    sanList: cdpInfo.sanList.length ? cdpInfo.sanList : parseSanList(fallback?.sanList),
    note: isSecure ? '已通过 HTTPS 加密连接。' : '当前 HTTPS 连接存在证书安全告警，请谨慎操作。'
  });
}

function cookieMatchesHost(cookieDomain, hostname) {
  const domain = String(cookieDomain || '').trim().toLowerCase().replace(/^\./, '');
  const host = String(hostname || '').trim().toLowerCase().replace(/\.$/, '');
  return Boolean(domain && host) && (host === domain || host.endsWith(`.${domain}`));
}

/** 按指定 origin 清理站点存储（Cookies / LocalStorage / IndexedDB / Cache / ServiceWorkers），绝不清整个档案。 */
export async function handleClearSiteData(ctx, cmd = {}) {
  const session = unwrapSession(ctx);
  const page = session?.page;
  const rawOrigin = String(cmd?.origin || (page && !page.isClosed?.() ? page.url?.() : '') || '').trim();
  const parsed = tryParseUrl(rawOrigin);
  if (!parsed) throw new Error('clear_site_data 需要合法的 http(s) 站点 origin。');
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error(`clear_site_data 仅支持 http/https 站点（收到：${parsed.protocol}）。`);
  }

  const origin = parsed.origin;
  const cleared = [];
  await withCdp(session, page, async (cdp) => {
    if (typeof cdp?.send === 'function') {
      await cdp.send('Storage.clearDataForOrigin', { origin, storageTypes: SITE_STORAGE_TYPES });
      cleared.push(...SITE_STORAGE_LIST);
    }
  });

  let removedCookies = 0;
  const context = session?.context;
  if (typeof context?.clearCookies === 'function') {
    const matchedDomains = new Set([parsed.hostname]);
    if (typeof context.cookies === 'function') {
      const existing = await context.cookies([origin]).catch(() => []);
      for (const cookie of existing) {
        if (cookieMatchesHost(cookie?.domain, parsed.hostname)) {
          removedCookies += 1;
          if (cookie.domain) matchedDomains.add(cookie.domain);
        }
      }
    }
    for (const domain of matchedDomains) await context.clearCookies({ domain }).catch(() => {});
    if (!cleared.includes('cookies')) cleared.push('cookies');
  }
  return withText({ ok: true, origin, cleared, removedCookies });
}

/** 记录单条下载抽屉条目，同时强制保留 Pilot 的扩展名 + MIME + 魔数安全审查。 */
export function recordDownloadEvent(ctx, entry = {}) {
  const session = unwrapSession(ctx);
  session.downloads ||= [];
  const filename = sanitizeDownloadFilename(entry.filename || entry.name || 'download', 'download');
  const mime = String(entry.mime || entry.mimeType || '').split(';')[0].trim().toLowerCase();
  const bytes = Math.max(0, Number(entry.bytes ?? entry.sizeBytes) || 0);
  const maxBytes = ctx?.MAX_DOWNLOAD_BYTES || maxDownloadBytesFromEnv();

  let securityStatus = String(entry.securityStatus || '').trim().toLowerCase();
  let securityReason = String(entry.securityReason || entry.basis || '').trim();
  if (securityStatus !== 'blocked') {
    const safety = inspectDownloadSafety({
      filename, mimeType: mime, headBytes: entry.headBytes || null, sizeBytes: bytes > 0 ? bytes : null, maxBytes
    });
    if (!safety.allowed) {
      securityStatus = 'blocked';
      securityReason = safety.reason;
    } else if (!securityStatus) {
      securityStatus = 'allowed';
      securityReason = securityReason || safety.basis;
    }
  }
  const rawState = String(entry.state || '').trim().toLowerCase();
  let state = securityStatus === 'blocked' ? 'blocked' : 'completed';
  if (['completed', 'blocked', 'failed', 'in_progress'].includes(rawState)) state = rawState;

  const record = {
    id: String(entry.id || `dl-${Date.now()}-${++downloadSeq}`),
    filename, url: sanitizeDiagnosticUrl(entry.url || ''), savedPath: String(entry.savedPath || entry.path || ''),
    bytes, mime, state, securityStatus, securityReason,
    timestamp: entry.timestamp ? String(entry.timestamp) : new Date().toISOString()
  };
  session.downloads.unshift(record);
  if (session.downloads.length > MAX_DOWNLOAD_HISTORY) session.downloads.length = MAX_DOWNLOAD_HISTORY;
  return record;
}

/** 返回当前会话的下载抽屉历史。 */
export async function handleListDownloads(ctx) {
  const session = unwrapSession(ctx);
  const downloads = Array.isArray(session.downloads) ? [...session.downloads] : [];
  return withText({ ok: true, downloads, count: downloads.length });
}

function detectImageKind(buf) {
  if (!buf || buf.length < 4) return null;
  if (buf.length >= 8 && buf.subarray(0, 8).equals(PNG_MAGIC)) return { ext: '.png', mime: 'image/png', aliases: ['.png'] };
  if (buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return { ext: '.jpg', mime: 'image/jpeg', aliases: ['.jpg', '.jpeg'] };
  const head6 = buf.subarray(0, 6).toString('ascii');
  if (head6 === 'GIF87a' || head6 === 'GIF89a') return { ext: '.gif', mime: 'image/gif', aliases: ['.gif'] };
  if (buf.length >= 12 && buf.subarray(0, 4).toString('ascii') === 'RIFF' && buf.subarray(8, 12).toString('ascii') === 'WEBP') {
    return { ext: '.webp', mime: 'image/webp', aliases: ['.webp'] };
  }
  const stripped = buf.subarray(0, Math.min(buf.length, 4096)).toString('utf8').replace(/^\uFEFF/, '')
    .trimStart().replace(/^(?:<\?xml[\s\S]*?\?>|<!DOCTYPE[\s\S]*?>|<!--[\s\S]*?-->|\s)+/i, '');
  if (/^<svg[\s>]/i.test(stripped)) {
    return SVG_UNSAFE_RE.test(buf.toString('utf8'))
      ? { unsafeSvg: true, reason: 'SVG 图片包含脚本或事件处理器，已拒绝保存。' }
      : { ext: '.svg', mime: 'image/svg+xml', aliases: ['.svg'] };
  }
  return null;
}

async function assertSafeImageUrl(rawSrc, pageUrl, cmd) {
  const parsed = tryParseUrl(rawSrc, pageUrl || undefined);
  if (!parsed) throw new Error('save_image 需要有效的 http(s) 图片地址。');
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') throw new Error(`已阻止非网页协议图片下载（${parsed.protocol}）。`);
  if (parsed.username || parsed.password) throw new Error('已阻止包含认证凭据的图片 URL。');
  const pageOrigin = tryParseUrl(pageUrl)?.origin || '';
  if (pageOrigin && parsed.origin === pageOrigin) return parsed;
  if (!await publicHttps(parsed.toString(), cmd?.resolveDns, cmd?.hostRules)) {
    throw new Error(`已阻止跨源或内网/私有地址图片下载（${sanitizeDiagnosticUrl(parsed.toString())}）。`);
  }
  return parsed;
}

function rejectImage(session, filename, url, bytes, mime, reason) {
  recordDownloadEvent(session, { filename, url, bytes, mime, state: 'blocked', securityStatus: 'blocked', securityReason: reason });
  throw new Error(reason);
}

/** 校验来源并安全保存页面图片：阻断 file:// 与 SSRF，强制两阶段安全审查与图片魔数一致性校验。 */
export async function handleSaveImage(ctx, cmd = {}) {
  const session = unwrapSession(ctx);
  const page = session?.page;
  const rawSrc = String(cmd?.imageUrl || cmd?.src || cmd?.url || '').trim();
  if (!rawSrc) throw new Error('save_image 需要 imageUrl。');
  const pageUrl = String(cmd?.pageUrl || (page && !page.isClosed?.() ? page.url?.() : '') || '').trim();
  const targetUrl = await assertSafeImageUrl(rawSrc, pageUrl, cmd);

  const fetchImpl = cmd?.fetchImpl || ctx?.fetchImpl || globalThis.fetch;
  if (typeof fetchImpl !== 'function') throw new Error('当前运行时缺少 fetch 能力。');
  const response = await fetchImpl(targetUrl.toString(), { method: 'GET', redirect: 'follow' });
  if (!response?.ok) throw new Error(`图片下载失败（HTTP ${response?.status ?? 'unknown'}）。`);
  if (response.url && response.url !== targetUrl.toString()) await assertSafeImageUrl(response.url, pageUrl, cmd);

  const maxBytes = Math.min(ctx?.MAX_DOWNLOAD_BYTES || maxDownloadBytesFromEnv(), MAX_IMAGE_BYTES);
  const contentType = String(response.headers?.get?.('content-type') || '').split(';')[0].trim().toLowerCase();
  const buffer = Buffer.from(await response.arrayBuffer());
  if (buffer.length === 0) throw new Error('图片内容为空。');

  const leaf = decodeURIComponent(targetUrl.pathname.split('/').filter(Boolean).pop() || 'image');
  let filename = sanitizeDownloadFilename(cmd?.filename || leaf, 'image');
  const stage1 = inspectDownloadSafety({ filename, mimeType: contentType, headBytes: buffer.subarray(0, 512), sizeBytes: buffer.length, maxBytes });
  if (!stage1.allowed) rejectImage(session, filename, targetUrl.toString(), buffer.length, contentType, stage1.reason);

  const detected = detectImageKind(buffer);
  if (!detected || detected.unsafeSvg) {
    rejectImage(session, filename, targetUrl.toString(), buffer.length, contentType,
      detected?.reason || `图片内容魔数校验失败，已阻止保存伪装文件：${filename}`);
  }
  const currentExt = extname(filename).toLowerCase();
  if (currentExt && (!ALLOWED_IMAGE_EXTS.has(currentExt) || !detected.aliases.includes(currentExt))) {
    rejectImage(session, filename, targetUrl.toString(), buffer.length, contentType || detected.mime,
      `图片扩展名（${currentExt}）与真实内容类型（${detected.mime}）不一致，已阻止保存。`);
  }
  if (!currentExt) filename = sanitizeDownloadFilename(`${filename}${detected.ext}`, `image${detected.ext}`);

  const downloadsDir = resolve(String(
    cmd?.downloadsDir || session?.downloadsDir || join(resolveBrowserHome(ctx, cmd), 'downloads', safeSegment(session?.id))
  ));
  mkdirSync(downloadsDir, { recursive: true });
  const destPath = join(downloadsDir, `${Date.now()}-${++downloadSeq}-${filename}`);
  writeFileSync(destPath, buffer);

  const stage2 = inspectDownloadSafety({ filename, mimeType: detected.mime, headBytes: buffer.subarray(0, 512), sizeBytes: buffer.length, maxBytes });
  if (!stage2.allowed) {
    rmSync(destPath, { force: true });
    rejectImage(session, filename, targetUrl.toString(), buffer.length, detected.mime, stage2.reason);
  }
  recordDownloadEvent(session, {
    filename, url: targetUrl.toString(), savedPath: destPath, bytes: buffer.length,
    mime: detected.mime, state: 'completed', securityStatus: 'allowed', securityReason: stage2.basis
  });
  return withText({ ok: true, path: destPath, filename, bytes: buffer.length, mime: detected.mime });
}

function requireIsolatedProfile(ctx, cmd) {
  const session = unwrapSession(ctx);
  if (session?.external || session?.desktop) {
    throw new Error('多账号档案仅支持隔离的内置浏览器会话，禁止导出或覆盖用户桌面/外部 Chrome 登录态。');
  }
  const profileId = String(cmd?.profileId || 'default').trim().toLowerCase();
  if (!PROFILE_ID_RE.test(profileId)) throw new Error('无效的档案标识（仅允许小写字母、数字、下划线或连字符，长度 1-32）。');
  const profilesRoot = resolve(resolveBrowserHome(ctx, cmd), 'profiles');
  const profileDir = resolve(profilesRoot, profileId);
  if (!profileDir.startsWith(`${profilesRoot}${sep}`)) throw new Error('档案路径越界，已拒绝操作。');
  return { session, profileId, profileDir, statePath: join(profileDir, 'storage-state.json') };
}

/** 导出当前隔离会话的 storageState 到 <browserHome>/profiles/<profileId>/storage-state.json。 */
export async function handleExportProfileState(ctx, cmd = {}) {
  const { session, profileId, profileDir, statePath } = requireIsolatedProfile(ctx, cmd);
  if (typeof session?.context?.storageState !== 'function') throw new Error('当前会话未就绪，无法导出账号档案状态。');
  mkdirSync(profileDir, { recursive: true });
  const state = await session.context.storageState();
  const tmpPath = `${statePath}.${process.pid}.${Date.now()}.tmp`;
  writeFileSync(tmpPath, JSON.stringify(state ?? { cookies: [], origins: [] }, null, 2), 'utf8');
  renameSync(tmpPath, statePath);
  if (process.platform !== 'win32') {
    try { chmodSync(statePath, 0o600); } catch (ignored) { void ignored; }
  }
  return withText({
    ok: true, profileId, path: statePath,
    cookieCount: Array.isArray(state?.cookies) ? state.cookies.length : 0,
    originCount: Array.isArray(state?.origins) ? state.origins.length : 0
  });
}

/** 从 <browserHome>/profiles/<profileId>/storage-state.json 恢复隔离账号档案的 cookies 与 localStorage。 */
export async function handleImportProfileState(ctx, cmd = {}) {
  const { session, profileId, statePath } = requireIsolatedProfile(ctx, cmd);
  if (!session?.context) throw new Error('当前会话未就绪，无法导入账号档案状态。');
  if (!existsSync(statePath)) return withText({ ok: true, profileId, loaded: false, path: statePath, cookieCount: 0, originCount: 0 });
  const parsed = JSON.parse(readFileSync(statePath, 'utf8'));
  const cookies = Array.isArray(parsed?.cookies) ? parsed.cookies : [];
  const origins = Array.isArray(parsed?.origins) ? parsed.origins : [];
  if (cookies.length > 0 && typeof session.context.addCookies === 'function') await session.context.addCookies(cookies);
  if (origins.length > 0) {
    const restoreStorage = (savedOrigins) => {
      for (const item of savedOrigins) {
        if (item?.origin === window.location.origin && Array.isArray(item.localStorage)) {
          for (const kv of item.localStorage) {
            try { window.localStorage.setItem(kv.name, kv.value); } catch (ignored) { void ignored; }
          }
        }
      }
    };
    if (typeof session.context.addInitScript === 'function') await session.context.addInitScript(restoreStorage, origins);
    if (session.page && !session.page.isClosed?.() && typeof session.page.evaluate === 'function') {
      await session.page.evaluate(restoreStorage, origins).catch(() => {});
    }
  }
  return withText({ ok: true, profileId, loaded: true, path: statePath, cookieCount: cookies.length, originCount: origins.length });
}

/** 生成可注册进 browser-sidecar handlers 表的动作映射。 */
export function createHumanHandlers(sidecarCtx = {}) {
  const bind = (fn) => (args, current) => fn({ current, browserHome: sidecarCtx.browserHome, MAX_DOWNLOAD_BYTES: sidecarCtx.MAX_DOWNLOAD_BYTES }, args);
  return {
    cert_info: bind(handleCertInfo), clear_site_data: bind(handleClearSiteData),
    list_downloads: bind(handleListDownloads), save_image: bind(handleSaveImage),
    export_profile_state: bind(handleExportProfileState), import_profile_state: bind(handleImportProfileState)
  };
}
