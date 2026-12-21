// 文件上传下载、设备仿真、存储态与路由拦截处理器（从 browser-sidecar 拆出）。
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { inspectDownloadSafety, resolveBrowserDataDir, sanitizeDiagnosticUrl, sanitizeDownloadFilename } from './browser-policy.mjs';
import { ACTION_TIMEOUT_MS, DEVICE_VIEWPORTS, elementMissing, healNote, readHeadBytes, sensitiveMessage } from './sidecar-helpers.mjs';

export function createTransferHandlers(ctx) {
  const { MAX_DOWNLOAD_BYTES } = ctx;
  const handlers = new Proxy({}, { get: (_t, prop) => ctx.handlers[prop] });
  let downloadSequence = 0;
  const attachObserveAfter = (...a) => ctx.attachObserveAfter(...a);
  const describePage = (...a) => ctx.describePage(...a);
  const ensureActivePage = (...a) => ctx.ensureActivePage(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const pageTitle = (...a) => ctx.pageTitle(...a);
  const prepareTarget = (...a) => ctx.prepareTarget(...a);
  const publishSnapshot = (...a) => ctx.publishSnapshot(...a);
  const refuseOffAllowlist = (...a) => ctx.refuseOffAllowlist(...a);
  const resolveTargetLocator = (...a) => ctx.resolveTargetLocator(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const settle = (...a) => ctx.settle(...a);
  const stopIfPageGone = (...a) => ctx.stopIfPageGone(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);

  return {
  async download(args, current) {
    refuseOffAllowlist(current);
    if (!args.path) throw new Error('download 需要 path。');
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已限制自动下载', '请由用户接管后自行检查下载。');
    if (blocked) throw new Error(blocked);
    const { locator, hitPosition, recovered } = await prepareTarget(current, args, 'download', { requireHitTest: true });
    const clickOpts = { timeout: ACTION_TIMEOUT_MS };
    if (hitPosition) clickOpts.position = hitPosition;
    const [download] = await Promise.all([
      page.waitForEvent('download', { timeout: ACTION_TIMEOUT_MS }),
      stopIfPageGone(page, () => locator.click(clickOpts), current)
    ]);
    const suggested = sanitizeDownloadFilename(download.suggestedFilename(), 'download');

    const downloadUrl = download.url();
    const responseMeta = current.downloadResponses?.get(downloadUrl);
    let mimeType = responseMeta?.contentType || '';
    if (!mimeType && /^data:/i.test(downloadUrl)) {
      const match = /^data:([^;,]+)/i.exec(downloadUrl);
      if (match) mimeType = match[1];
    }
    const redirects = responseMeta?.redirects && responseMeta.redirects.length > 1 ? responseMeta.redirects : [];

    let tempPath = null;
    let headBytes = null;
    let sizeBytes = null;
    try {
      tempPath = await download.path().catch(() => null);
      if (tempPath && existsSync(tempPath)) {
        sizeBytes = statSync(tempPath).size;
        headBytes = readHeadBytes(tempPath, 512);
      }
    } catch (ignored) { /* 流模式暂未落盘时，saveAs 后再次复查 */ void ignored; }

    const safety = inspectDownloadSafety({
      filename: suggested,
      mimeType,
      headBytes,
      sizeBytes,
      maxBytes: MAX_DOWNLOAD_BYTES
    });
    if (!safety.allowed) {
      await download.cancel().catch(() => {});
      await download.delete().catch(() => {});
      throw new Error(safety.reason);
    }

    const destPath = join(dirname(String(args.path)), `${Date.now()}-${++downloadSequence}-${suggested}`);
    mkdirSync(dirname(destPath), { recursive: true });
    await download.saveAs(destPath);

    const savedSize = existsSync(destPath) ? statSync(destPath).size : (sizeBytes ?? 0);
    const savedHead = existsSync(destPath) ? readHeadBytes(destPath, 512) : headBytes;
    const postSafety = inspectDownloadSafety({
      filename: suggested,
      mimeType,
      headBytes: savedHead,
      sizeBytes: savedSize,
      maxBytes: MAX_DOWNLOAD_BYTES
    });
    if (!postSafety.allowed) {
      rmSync(destPath, { force: true });
      throw new Error(postSafety.reason);
    }

    const source = sanitizeDiagnosticUrl(page.url());
    const lines = [
      `已下载文件：${suggested}${healNote(recovered)}`,
      `文件大小：${savedSize} 字节`,
      `安全审查依据：${postSafety.basis}`,
      `来源页面：${source}`,
      `保存位置：${destPath}`
    ];
    if (redirects.length) lines.push(`重定向链：${redirects.join(' → ')}`);
    return {
      text: lines.join('\n'),
      url: source,
      title: await pageTitle(page),
      download: {
        name: suggested,
        path: destPath,
        mimeType: postSafety.mimeType || mimeType,
        sizeBytes: savedSize,
        basis: postSafety.basis,
        redirects
      }
    };
  },

  async upload(args, current) {
    refuseOffAllowlist(current);
    const files = Array.isArray(args.files) ? args.files.map(String) : [];
    if (files.length === 0) throw new Error('upload 需要 files（绝对路径）。');
    for (const file of files) {
      if (!existsSync(file)) throw new Error(`文件不存在：${file}`);
    }
    const page = pageOf(current);
    const { locator, recovered: initialRecovered } = await resolveTargetLocator(current, args);
    const isFileInput = await locator.evaluate((el) => el.tagName === 'INPUT' && String(el.type || '').toLowerCase() === 'file')
      .catch(() => false);
    let recovered = Boolean(initialRecovered);
    try {
      if (isFileInput) {
        const prepared = await prepareTarget(current, args, 'upload', { skipVisibility: true });
        recovered = recovered || Boolean(prepared.recovered);
        await stopIfPageGone(page, () => prepared.locator.setInputFiles(files, { timeout: ACTION_TIMEOUT_MS }), current);
      } else {
        const prepared = await prepareTarget(current, args, 'upload', { requireHitTest: true });
        recovered = recovered || Boolean(prepared.recovered);
        const clickOpts = { timeout: ACTION_TIMEOUT_MS };
        if (prepared.hitPosition) clickOpts.position = prepared.hitPosition;
        const [chooser] = await Promise.all([
          page.waitForEvent('filechooser', { timeout: ACTION_TIMEOUT_MS }),
          stopIfPageGone(page, () => prepared.locator.click(clickOpts), current)
        ]);
        await chooser.setFiles(files);
      }
    } catch (error) {
      throw await elementMissing(error, args);
    }
    await settle(page, current);
    return { text: `已向 ${args.ref || args.selector} 上传 ${files.length} 个文件${healNote(recovered)}\n${await describePage(current)}` };
  },

  async emulate(args, current) {
    const { current: active, page } = await ensureActivePage(current);
    const applied = [];
    const mediaOpts = {};

    if (args.colorScheme !== undefined && args.colorScheme !== null && args.colorScheme !== '') {
      const scheme = String(args.colorScheme).trim().toLowerCase();
      if (!['dark', 'light', 'no-preference'].includes(scheme)) {
        throw new Error(`emulate 的 colorScheme 必须是 dark、light 或 no-preference（收到：${args.colorScheme}）。`);
      }
      mediaOpts.colorScheme = scheme;
      applied.push(`colorScheme=${scheme}`);
    }
    if (args.reducedMotion !== undefined && args.reducedMotion !== null && args.reducedMotion !== '') {
      const motion = String(args.reducedMotion).trim().toLowerCase();
      if (!['reduce', 'no-preference'].includes(motion)) {
        throw new Error(`emulate 的 reducedMotion 必须是 reduce 或 no-preference（收到：${args.reducedMotion}）。`);
      }
      mediaOpts.reducedMotion = motion;
      applied.push(`reducedMotion=${motion}`);
    }
    if (Object.keys(mediaOpts).length > 0) {
      await page.emulateMedia(mediaOpts);
    }

    if (typeof args.offline === 'boolean') {
      if (active.external || active.desktop) {
        applied.push('offline 仅支持隔离本地会话（已跳过）');
      } else {
        await active.context.setOffline(args.offline);
        applied.push(`offline=${args.offline}`);
      }
    }

    if (args.device !== undefined && args.device !== null && args.device !== '') {
      const device = String(args.device).trim().toLowerCase();
      const preset = DEVICE_VIEWPORTS[device];
      if (!preset) {
        throw new Error(`emulate 的 device 必须是 desktop、tablet 或 mobile（收到：${args.device}）。`);
      }
      await handlers.resize({ width: preset.width, height: preset.height }, active);
      applied.push(`device=${device}(${preset.width}×${preset.height})`);
    }

    if (applied.length === 0) {
      throw new Error('emulate 至少需要指定 colorScheme、reducedMotion、offline 或 device 之一。');
    }

    await publishSnapshot(active);
    scheduleMirrorRefresh(active);
    await settle(page, active);
    return attachObserveAfter(active, args, {
      text: `已应用环境模拟：${applied.join('，')}\n${await describePage(active)}`
    });
  },

  async storage_state(args, current) {
    if (current.external || current.desktop) {
      throw new Error('storage_state 仅支持隔离的本地浏览器会话，不能导出/覆盖用户桌面或外部 Chrome 登录态。');
    }
    const mode = String(args.mode || 'list').toLowerCase();
    const rawName = String(args.name || 'default').trim();
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(rawName)) {
      throw new Error('storage_state 的 name 只允许 1-64 位字母、数字、下划线或连字符。');
    }
    const stateDir = resolveBrowserDataDir('browser-states');
    mkdirSync(stateDir, { recursive: true });
    const filePath = join(stateDir, `${rawName}.json`);
    if (mode === 'list') {
      const names = readdirSync(stateDir).filter((f) => f.endsWith('.json')).map((f) => f.slice(0, -5)).sort();
      return { text: names.length ? `已保存的浏览器状态（${names.length} 份）：\n${names.map((n) => `- ${n}`).join('\n')}` : '当前没有已保存的浏览器状态。' };
    }
    if (mode === 'clear') {
      if (existsSync(filePath)) rmSync(filePath, { force: true });
      return { text: `已清理浏览器状态：${rawName}` };
    }
    if (mode === 'save') {
      await current.context.storageState({ path: filePath });
      return { text: `已保存浏览器会话状态（storageState）：${rawName}` };
    }
    if (mode === 'load') {
      if (!existsSync(filePath)) {
        throw new Error(`找不到已保存的浏览器状态：${rawName}`);
      }
      const parsed = JSON.parse(readFileSync(filePath, 'utf8'));
      if (Array.isArray(parsed?.cookies) && parsed.cookies.length > 0) {
        await current.context.addCookies(parsed.cookies);
      }
      if (Array.isArray(parsed?.origins) && parsed.origins.length > 0) {
        const origins = parsed.origins;
        await current.context.addInitScript((savedOrigins) => {
          for (const item of savedOrigins) {
            if (item && item.origin === window.location.origin && Array.isArray(item.localStorage)) {
              for (const kv of item.localStorage) {
                try { window.localStorage.setItem(kv.name, kv.value); } catch (ignored) { /* ignore */ void ignored; }
              }
            }
          }
        }, origins);
        const page = current.page;
        if (page && !page.isClosed()) {
          await page.evaluate((savedOrigins) => {
            for (const item of savedOrigins) {
              if (item && item.origin === window.location.origin && Array.isArray(item.localStorage)) {
                for (const kv of item.localStorage) {
                  try { window.localStorage.setItem(kv.name, kv.value); } catch (ignored) { /* ignore */ void ignored; }
                }
              }
            }
          }, origins).catch(() => {});
        }
      }
      return { text: `已加载浏览器会话状态（storageState）：${rawName}` };
    }
    throw new Error(`未知 storage_state mode：${mode}（支持 save / load / clear / list）`);
  },

  async mock_route(args, current) {
    if (current.external || current.desktop || current.externalOrigin) {
      throw new Error('mock_route 仅支持本机回环隔离会话，不能拦截外部网站或共享浏览器请求。');
    }
    const mode = String(args.mode || 'list').toLowerCase();
    current.mockRoutes ||= [];
    if (mode === 'list') {
      if (current.mockRoutes.length === 0) return { text: '当前没有活动的本地网络 Mock 规则。' };
      return {
        text: `已配置 ${current.mockRoutes.length} 条本地网络 Mock：\n`
          + current.mockRoutes.map((r, i) => `${i + 1}. [${r.method}] ${r.urlPattern} → HTTP ${r.status} (${r.contentType})`).join('\n')
      };
    }
    if (mode === 'clear') {
      current.mockRoutes.length = 0;
      return { text: '已清空全部本地网络 Mock 规则。' };
    }
    if (mode === 'add') {
      const urlPattern = String(args.urlPattern || '').trim();
      if (!urlPattern) throw new Error('mock_route(add) 需要 urlPattern（URL 子串或含 * 的通配模式）。');
      const status = Math.min(599, Math.max(100, Math.round(Number(args.status) || 200)));
      const method = String(args.method || '*').trim().toUpperCase();
      const contentType = String(args.contentType || 'application/json; charset=utf-8').trim();
      const body = args.body == null ? '' : String(args.body);
      const regex = urlPattern.includes('*')
        ? new RegExp('^' + urlPattern.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*') + '$')
        : null;
      current.mockRoutes.push({ urlPattern, regex, method, status, contentType, body });
      if (current.mockRoutes.length > 32) current.mockRoutes.shift();
      return { text: `已添加本地网络 Mock：[${method}] ${urlPattern} → HTTP ${status}` };
    }
    throw new Error(`未知 mock_route mode：${mode}（支持 add / clear / list）`);
  }
  };
}
