// 页面观测、快照、布局审计、截图、控制台/网络与录屏处理器（从 browser-sidecar 拆出）。
import { mkdirSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { resolveBrowserDataDir, sanitizeDiagnosticText, sanitizeDiagnosticUrl, sensitivePageUrl } from './browser-policy.mjs';
import { PAGE_TEXT_FN, TARGET_PROBE_FN } from './control-overlay.mjs';
import { INSPECT_ELEMENT_FN, formatNetworkDetail, normalizeElementProbe } from './devtools-probes.mjs';
import { auditPageLayout, collectRuntimeAudit, summarizeLayoutAudit } from './layout-audit.mjs';
import { buildDiagnosticTail } from './settle-engine.mjs';
import { AGENT_OVERLAY_STYLE, DEFAULT_VIEWPORT, MAX_AUDIT_ISSUES_PER_CATEGORY, MAX_AUDIT_NODES, MAX_SCREENSHOT_BYTES, SENSITIVE_MASK_COLOR, activePageTabId, scopedDiagnosticEntries, sensitiveMessage, sessionDiagnostics } from './sidecar-helpers.mjs';
import { QUERY_ALL_DEEP_SOURCE } from './trimodal-anchor.mjs';

const INSPECT_OVERVIEW_FN = new Function(`${QUERY_ALL_DEEP_SOURCE}
  const candidates = queryAllDeep(document, 'main,aside,header,footer,nav,[role="main"],[data-pilot-ref],button,input,textarea,select')
    .filter((el) => !el.closest?.('[data-pilot-agent-overlay]'));
  const visible = candidates.filter((el) => {
    const rect = el.getBoundingClientRect();
    return rect.width > 0 && rect.height > 0 && getComputedStyle(el).visibility !== 'hidden';
  });
  return {
    timeOrigin: performance.timeOrigin,
    viewport: { width: innerWidth, height: innerHeight, devicePixelRatio, scrollX, scrollY,
      scrollWidth: document.documentElement.scrollWidth, scrollHeight: document.documentElement.scrollHeight },
    elements: visible.slice(0, 30).map((el) => {
      const rect = el.getBoundingClientRect();
      return { tag: el.tagName.toLowerCase(), id: el.id, ref: el.getAttribute('data-pilot-ref'),
        label: (el.getAttribute('aria-label') || el.getAttribute('placeholder') || (el.matches('button,a') ? el.textContent : '') || '').trim().slice(0, 80),
        rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height } };
    }),
    truncated: visible.length > 30
  };
`);

const DEEP_LINKS_FN = new Function(`${QUERY_ALL_DEEP_SOURCE}
  return queryAllDeep(document, 'a[href]', 200).slice(0, 80).map((node) => ({
    text: (node.innerText || node.textContent || '').replace(/\\s+/g, ' ').trim().slice(0, 80),
    href: node.href
  }));
`);

export function createObserveHandlers(ctx) {
  const { PICK_FN, SENSITIVE_RULES } = ctx;
  const captureRecordingFrame = (...a) => ctx.captureRecordingFrame(...a);
  const clearSomMarks = (...a) => ctx.clearSomMarks(...a);
  const describePage = (...a) => ctx.describePage(...a);
  const detectHumanGate = (...a) => ctx.detectHumanGate(...a);
  const drawSomMarks = (...a) => ctx.drawSomMarks(...a);
  const locatorFor = (...a) => ctx.locatorFor(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const pageTitle = (...a) => ctx.pageTitle(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh?.(...a);
  const screenshotMasks = (...a) => ctx.screenshotMasks(...a);
  const sessionLogPath = (...a) => ctx.sessionLogPath(...a);
  const snapshot = (...a) => ctx.snapshot(...a);
  const snapshotData = (...a) => ctx.snapshotData(...a);

  // 清除 SoM 调试编号后等待浏览器完成两帧干净重绘，再通过时间窗口拦住任何在标注期间入队的异步 CDP screencast 帧，
  // 杜绝 e1..e10 内部编号闪现到实时画布或回放录像里。
  async function finishSomCapture(current, page) {
    await clearSomMarks(page);
    await page.evaluate(() => new Promise((resolve) => {
      const timer = setTimeout(resolve, 60);
      requestAnimationFrame(() => requestAnimationFrame(() => {
        clearTimeout(timer);
        resolve();
      }));
    })).catch(() => {});
    const clearedAt = Date.now();
    current.somClearedAt = clearedAt;
    current.suppressMirrorUntil = clearedAt + 120;
    current.suppressMirrorCapture = false;
    if (current.mirror && current.capture !== false) {
      scheduleMirrorRefresh(current, 130);
    }
  }

  async function captureWithRetry(fn, attempts = 2) {
    let lastErr;
    for (let i = 0; i < attempts; i += 1) {
      try {
        return await fn();
      } catch (err) {
        lastErr = err;
        if (i + 1 < attempts) {
          await new Promise((resolve) => setTimeout(resolve, 180));
        }
      }
    }
    throw lastErr;
  }

  return {
  async snapshot(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏页面内容');
    const gate = await detectHumanGate(page);
    return {
      text: blocked || sanitizeDiagnosticText(await snapshot(current, args?.aria === true, args?.viewportOnly === true, args?.diff === true, { scope: args?.scope, root: args?.root })),
      url: page.url(),
      title: await pageTitle(page),
      gate,
      ...sessionDiagnostics(current)
    };
  },

  async observe(args, current) {
    if (!args.path) throw new Error('observe 需要 path。');
    const page = pageOf(current);
    const tabId = activePageTabId(current);
    const blocked = sensitiveMessage(page, '已隐藏页面内容');
    const gate = await detectHumanGate(page);
    const sensitive = Boolean(blocked);
    let snapText = blocked;
    let marks = [];
    if (!sensitive) {
      const snap = await snapshotData(current, {
        includeAria: args?.aria === true,
        viewportOnly: args?.viewportOnly !== false,
        diff: args?.diff === true,
        scope: args?.scope,
        root: args?.root
      });
      snapText = sanitizeDiagnosticText(snap.text);
      marks = snap.raw?.marks || [];
    }
    mkdirSync(dirname(args.path), { recursive: true });
    let shotPath = String(args.path);
    const masks = sensitive ? [page.locator('body')] : await screenshotMasks(page);
    const shotOpts = {
      path: shotPath,
      type: 'png',
      fullPage: Boolean(args.fullPage),
      mask: masks,
      maskColor: SENSITIVE_MASK_COLOR,
      style: AGENT_OVERLAY_STYLE
    };
    const drawMarks = !sensitive && args.annotate !== false && marks.length > 0;
    try {
      if (drawMarks) {
        current.suppressMirrorCapture = true;
        await drawSomMarks(page, marks);
      }
      await captureWithRetry(() => page.screenshot(shotOpts));
      if (statSync(shotPath).size > MAX_SCREENSHOT_BYTES) {
        shotPath = shotPath.replace(/\.png$/i, '') + '.jpg';
        await captureWithRetry(() => page.screenshot({ ...shotOpts, path: shotPath, type: 'jpeg', quality: 72 }));
      }
    } finally {
      if (drawMarks) {
        await finishSomCapture(current, page);
      }
    }
    const somHint = drawMarks
      ? `\n[视觉标注] 截图已用彩色编号标出视口内 ${marks.length} 个可交互元素（e1..e${marks.length}），编号与下方 [ref=eN] 一一对应。`
      : '';
    const scopedCurrent = { ...current, page };
    const diagTail = sensitive ? { text: '', summary: null } : buildDiagnosticTail(scopedCurrent);
    return {
      text: `${snapText}${somHint}${gate ? `\n门控提示：${gate.reason}` : ''}${diagTail.text}`,
      screenshot: shotPath,
      tabId,
      url: page.url(),
      title: await pageTitle(page),
      sensitive,
      gate,
      ...(diagTail.summary ? { diagnostics: diagTail.summary } : {}),
      ...sessionDiagnostics(scopedCurrent)
    };
  },

  async inspect(args, current) {
    const page = pageOf(current);
    const tabId = activePageTabId(current);
    const initialUrl = page.url();
    const documentStart = page.__pilotDiagSince;
    const blocked = sensitiveMessage(page, '已隐藏布局和元素信息');
    if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(initialUrl), tabId, sensitive: true };
    const overview = await page.evaluate(INSPECT_OVERVIEW_FN);
    let element = null;
    if (args.ref || args.selector || args.role || args.targetText) {
      const target = locatorFor(current, args);
      element = await target.evaluate(el => {
        const rect = el.getBoundingClientRect(), style = getComputedStyle(el);
        const properties = ['display', 'visibility', 'position', 'z-index', 'overflow', 'overflow-x', 'overflow-y',
          'text-overflow', 'color', 'background-color', 'font-size', 'line-height', 'padding', 'margin', 'transform'];
        return { tag: el.tagName.toLowerCase(), rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height },
          focused: el.matches(':focus'), disabled: el.matches(':disabled') || el.getAttribute('aria-disabled') === 'true',
          style: Object.fromEntries(properties.map(key => [key, style.getPropertyValue(key)])) };
      });
      const hit = await target.evaluate(TARGET_PROBE_FN);
      element.hitTest = { ok: hit.ok === true, offscreen: Boolean(hit.offscreen), occludedBy: hit.occludedBy || '' };
    }
    const cleanUrl = sanitizeDiagnosticUrl(initialUrl);
    const cleanTitle = await pageTitle(page);
    const { timeOrigin, ...details } = overview;
    const payload = {
      url: cleanUrl,
      title: cleanTitle,
      ...details,
      element
    };
    const evidence = { tabId };
    if (args.layout === true) {
      const rawAudit = await page.evaluate(auditPageLayout, {
        maxNodes: MAX_AUDIT_NODES,
        maxPerCategory: MAX_AUDIT_ISSUES_PER_CATEGORY
      });
      // 先在内存中遮挡敏感字段并截图。遇到跳转、视口变化或停止控制时，不落盘也不关联旧审计。
      let image;
      let path = args.observePath;
      let captureError = '截图失败';
      if (args.observeAfter && path && page.url() === initialUrl && !current.controlAborted) {
        try {
          const options = { mask: await screenshotMasks(page), maskColor: SENSITIVE_MASK_COLOR, style: AGENT_OVERLAY_STYLE };
          image = await page.screenshot({ ...options, type: 'png' });
          if (image.length > MAX_SCREENSHOT_BYTES) {
            path = path.replace(/\.png$/i, '') + '.jpg';
            image = await page.screenshot({ ...options, type: 'jpeg', quality: 70 });
          }
        } catch {
          image = null;
        }
      }
      const sameView = await page.evaluate(({ timeOrigin, viewport: v }) =>
        performance.timeOrigin === timeOrigin && innerWidth === v.width && innerHeight === v.height
        && devicePixelRatio === v.devicePixelRatio && scrollX === v.scrollX && scrollY === v.scrollY,
      { timeOrigin, viewport: overview.viewport }).catch(() => false);
      if (current.controlAborted) throw new Error('用户已停止自动控制，已放弃本次审计。');
      if (!sameView || current.page !== page || page.url() !== initialUrl || page.__pilotDiagSince !== documentStart
        || activePageTabId(current) !== tabId) {
        throw new Error('检查期间页面或视口已变化，已丢弃本次结果。请等待页面稳定后重新 inspect。');
      }
      if (image?.length) {
        try {
          mkdirSync(dirname(path), { recursive: true });
          writeFileSync(path, image);
          evidence.screenshot = path;
        } catch {
          captureError = '截图失败（无法写入文件）';
        }
      }
      const { summary, layoutAudit } = summarizeLayoutAudit(rawAudit, collectRuntimeAudit(current));
      const labels = { overflow: '水平溢出', clippedText: '文本截断', overlap: '元素重叠', brokenImages: '图片失效',
        zeroContainers: '空容器', lowContrast: '对比度不足', consoleErrors: '控制台错误', pageErrors: '页面异常', failedRequests: '请求失败' };
      const problems = Object.entries(layoutAudit.counts).filter(([, count]) => count > 0)
        .map(([key, count]) => labels[key] + ' ' + count);
      let verdict = layoutAudit.pass ? '通过' : '未通过';
      if (layoutAudit.truncated) verdict = '未完成（扫描已截断）';
      const { width, height } = overview.viewport;
      evidence.layoutPass = layoutAudit.pass;
      evidence.observationFailed = Boolean(args.observeAfter && !evidence.screenshot);
      evidence.layoutSummary = [width + '×' + height + ' DOM 和运行时检查' + verdict,
        ...problems, evidence.observationFailed && captureError, '未做视觉核验'].filter(Boolean).join('，');
      Object.assign(evidence, sessionDiagnostics(current));
      payload.summary = summary;
      payload.layoutAudit = layoutAudit;
      payload.evidence = evidence.layoutSummary;
      payload.hint = (layoutAudit.pass ? '' : '按 issues 排查并在相同视口复查。')
        + (evidence.screenshot ? '请查看所附截图，另行核对视觉效果和业务结果。'
          : '使用 inspect(layout=true, observeAfter=true) 重新获取同视口截图，另行核对视觉效果和业务结果。');
    } else {
      payload.hint = '需要具体元素的计算样式时继续 inspect(ref 或 selector)；位置和尺寸不需要 evaluate。';
    }
    return {
      ...evidence,
      text: JSON.stringify(payload),
      url: cleanUrl,
      title: cleanTitle
    };
  },

  async inspect_element(args, current) {
    if (args?.expression !== undefined || args?.script !== undefined) {
      throw new Error('inspect_element 为纯只读探针，不接受任意脚本参数（expression / script）。');
    }
    const page = pageOf(current);
    const tabId = activePageTabId(current);
    const initialUrl = page.url();
    const blocked = sensitiveMessage(page, '已隐藏元素几何与样式信息');
    if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(initialUrl), tabId, sensitive: true };
    if (!args?.ref && !args?.selector && !args?.role && !args?.targetText) {
      throw new Error('inspect_element 需要 ref（来自 snapshot）或 selector（也支持 targetText / role）。');
    }
    const target = locatorFor(current, args);
    const raw = await target.evaluate(INSPECT_ELEMENT_FN);
    const element = normalizeElementProbe(raw, { fallbackRef: args.ref || '' });
    const hit = await target.evaluate(TARGET_PROBE_FN).catch(() => null);
    const payload = {
      ...element,
      url: sanitizeDiagnosticUrl(initialUrl),
      ...(hit && typeof hit === 'object' ? { hitTest: { ok: hit.ok === true, offscreen: Boolean(hit.offscreen), occludedBy: hit.occludedBy || '' } } : {})
    };
    return {
      text: JSON.stringify(payload),
      element,
      tabId,
      url: sanitizeDiagnosticUrl(initialUrl),
      title: await pageTitle(page)
    };
  },

  async text(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏页面文本');
    if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(page.url()) };
    const text = await page.evaluate(PAGE_TEXT_FN).catch(() => '');
    const clipped = text.length > 8000 ? text.slice(0, 8000) + '\n…（已截断）' : text;
    return { text: sanitizeDiagnosticText(clipped || '页面没有可读文本'), url: sanitizeDiagnosticUrl(page.url()), title: await pageTitle(page) };
  },

  async links(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏链接');
    if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(page.url()) };
    const links = await page.evaluate(DEEP_LINKS_FN);
    const lines = links.map((link) => `${sanitizeDiagnosticText(link.text) || '(无文本)'}  ${sanitizeDiagnosticUrl(link.href)}`);
    return { text: lines.length ? lines.join('\n') : '页面上没有链接', url: sanitizeDiagnosticUrl(page.url()), title: await pageTitle(page) };
  },

  async pick(args, current) {
    const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
    const blocked = sensitiveMessage(page, '已隐藏元素详情', '');
    if (blocked) throw new Error(blocked);
    const info = await page.evaluate(PICK_FN, { x: Math.round(Number(args.x) || 0), y: Math.round(Number(args.y) || 0) });
    if (!info) throw new Error('这个位置没有取到元素');
    const attrs = Object.entries(info.attrs || {}).map(([name, value]) => `${name}=${JSON.stringify(value)}`).join(' ');
    const lines = [
      `页面元素：${info.tag}${info.role ? `（role=${info.role}）` : ''}${info.text ? ` 文本 ${JSON.stringify(info.text)}` : ''}`,
      `选择器：${info.selector}`
    ];
    if (info.rect) lines.push(`位置与尺寸：(${info.rect.x}, ${info.rect.y}) ${info.rect.w}×${info.rect.h}`);
    if (attrs) lines.push(`属性：${attrs}`);
    return { text: lines.join('\n') };
  },

  async screenshot(args, current) {
    if (!args.path) throw new Error('screenshot 需要 path。');
    const page = pageOf(current);
    const tabId = activePageTabId(current);
    mkdirSync(dirname(args.path), { recursive: true });
    let path = String(args.path);
    const sensitive = sensitivePageUrl(page.url(), SENSITIVE_RULES);
    const masks = sensitive
      ? [page.locator('body'), ...(args.ref || args.selector ? [locatorFor(current, args)] : [])]
      : await screenshotMasks(page);
    const options = { path, type: 'png', fullPage: Boolean(args.fullPage), mask: masks,
      maskColor: SENSITIVE_MASK_COLOR, style: AGENT_OVERLAY_STYLE };
    const capture = (opts) => {
      if (args.ref || args.selector || args.targetText || args.role) {
        const { fullPage: _ignored, ...elementOpts } = opts;
        return locatorFor(current, args).screenshot(elementOpts);
      }
      return page.screenshot(opts);
    };
    const drawMarks = Boolean(args.annotate) && !sensitive && !args.ref && !args.selector && !args.targetText && !args.role;
    let markCount = 0;
    try {
      if (drawMarks) {
        const snap = await snapshotData(current, { includeAria: false, viewportOnly: true });
        const marks = snap.raw?.marks || [];
        markCount = marks.length;
        if (markCount > 0) {
          current.suppressMirrorCapture = true;
          await drawSomMarks(page, marks);
        }
      }
      await captureWithRetry(() => capture(options));
      if (statSync(path).size > MAX_SCREENSHOT_BYTES) {
        path = path.replace(/\.png$/i, '') + '.jpg';
        await captureWithRetry(() => capture({ ...options, path, type: 'jpeg', quality: 70 }));
      }
    } finally {
      if (drawMarks && markCount > 0) {
        await finishSomCapture(current, page);
      }
    }
    let shotNote = '';
    if (sensitive) shotNote = '（敏感登录/支付页已整页遮挡）';
    else if (markCount > 0) shotNote = `（已叠加 ${markCount} 个元素编号标注）`;
    return {
      text: `已截图${shotNote}\n${await describePage(current)}`,
      screenshot: path,
      tabId,
      url: page.url(),
      title: await pageTitle(page),
      sensitive,
      ...sessionDiagnostics({ ...current, page })
    };
  },

  async console(args, current) {
    const diag = sessionDiagnostics(current);
    const entries = scopedDiagnosticEntries(current, current.console, args.clear);
    const filtered = args.level ? entries.filter((entry) => entry.type === args.level) : entries;
    const file = sessionLogPath(current);
    if (filtered.length === 0) return { text: `控制台没有记录。\n完整日志: ${file}`, ...diag };
    const shown = filtered.slice(-100);
    return {
      text: `控制台记录 ${filtered.length} 条（显示最近 ${shown.length} 条）。完整日志: ${file}\n`
        + shown.map((entry) => `[${entry.type}] ${sanitizeDiagnosticText(entry.text)}${entry.at ? ' @ ' + sanitizeDiagnosticUrl(entry.at) : ''}`).join('\n'),
      ...diag
    };
  },

  async network_detail(args, current) {
    const diag = sessionDiagnostics(current);
    const page = current?.page && !current.page.isClosed?.() ? current.page : null;
    if (page) {
      const blocked = sensitiveMessage(page, '已隐藏网络请求详情');
      if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(page.url()), sensitive: true, ...diag };
    }
    const requestId = String(args?.requestId || '').trim();
    if (!requestId) {
      throw new Error('network_detail 需要 requestId（如 req-1，来自 network 列表）。');
    }
    const scoped = scopedDiagnosticEntries(current, current.network, false);
    let entry = scoped.find((item) => item && String(item.id || '') === requestId);
    if (!entry && Array.isArray(current.network)) {
      entry = current.network.find((item) => item && (!page || !item.page || item.page === page) && String(item.id || '') === requestId);
    }
    if (!entry) {
      return { text: `未找到编号为 ${requestId} 的网络请求（请先调用 network 查看当前可用请求 ID）。`, ...diag };
    }
    if (entry.__bodyPromise) {
      await Promise.race([entry.__bodyPromise, new Promise((resolve) => setTimeout(resolve, 300))]);
    }
    const { text, detail } = formatNetworkDetail(entry, { maxBodyChars: args?.maxBodyChars });
    return { text, detail, ...diag };
  },

  async network(args, current) {
    if (args?.requestId) {
      return this.network_detail(args, current);
    }
    const diag = sessionDiagnostics(current);
    let entries = scopedDiagnosticEntries(current, current.network, args.clear);
    const method = String(args.method || '').trim().toUpperCase();
    if (method && method !== '*') entries = entries.filter(entry => entry.method === method);
    if (args.failedOnly) entries = entries.filter((entry) => entry.failure || (entry.status && entry.status >= 400));
    if (args.filter) {
      const needle = String(args.filter).toLowerCase();
      entries = entries.filter((entry) => entry.url.toLowerCase().includes(needle));
    }
    const includeBody = Boolean(args.includeBody);
    const file = sessionLogPath(current);
    if (entries.length === 0) return { text: `没有匹配的网络请求。\n完整日志: ${file}`, ...diag };
    const shown = entries.slice(-100);
    if (includeBody) {
      const pendingBodies = shown.map((entry) => entry.__bodyPromise).filter(Boolean);
      if (pendingBodies.length > 0) {
        await Promise.race([Promise.allSettled(pendingBodies), new Promise((resolve) => setTimeout(resolve, 300))]);
      }
    }
    return {
      text: `网络请求 ${entries.length} 条（显示最近 ${shown.length} 条；可用 network_detail(requestId="...") 查看单条脱敏详情）。完整日志: ${file}\n`
        + shown.map((entry) => {
          const timing = entry.durationMs != null ? ` ${entry.durationMs}ms` : '';
          let status = entry.status;
          if (entry.failure) status = 'FAILED ' + sanitizeDiagnosticText(entry.failure);
          else if (entry.status === null) status = '(等待响应)';
          const idPrefix = entry.id ? `[${entry.id}] ` : '';
          const line = `${idPrefix}${entry.method} ${sanitizeDiagnosticUrl(entry.url)} → ${status}${timing} [${entry.type}]`;
          return includeBody && entry.bodyPreview ? `${line}\n    body: ${entry.bodyPreview}` : line;
        }).join('\n'),
      ...diag
    };
  },

  async record(args, current) {
    const mode = String(args.mode || 'status').toLowerCase();
    const page = current.page && !current.page.isClosed() ? current.page : null;
    if (mode === 'start') {
      const vp = page?.viewportSize() || DEFAULT_VIEWPORT;
      current.recording = {
        startedAt: Date.now(),
        width: vp.width,
        height: vp.height,
        quality: Math.min(80, Math.max(35, Math.round(Number(args.quality) || 65))),
        maxFrames: 240,
        minIntervalMs: 120,
        lastFrameAt: 0,
        capturing: false,
        frames: [],
        actions: []
      };
      // 跳过尚未打开任何页面的 about:blank 首帧，避免录像回放开场白屏。
      const initialUrl = page ? String(page.url() || '') : '';
      if (page && initialUrl && initialUrl !== 'about:blank') {
        await captureRecordingFrame(current, 'record-start', true);
      }
      return {
        text: '已开始录制浏览器操作过程。',
        url: page ? page.url() : '',
        title: page ? await pageTitle(page) : ''
      };
    }
    if (mode === 'stop') {
      const rec = current.recording;
      if (!rec) {
        return { text: '当前没有进行中的浏览器录屏。' };
      }
      for (let wait = 0; wait < 16 && rec.capturing; wait += 1) {
        await new Promise((resolve) => setTimeout(resolve, 30));
      }
      if (page) {
        await captureRecordingFrame(current, 'record-stop', true);
      }
      current.recording = null;
      const endedAt = Date.now();
      let frames = rec.frames.slice();
      // 若录像开头残留空白导航过渡帧且后续已有真实页面帧，自动裁去开头空白帧，保证回放首屏即有效画面。
      const firstRealIdx = frames.findIndex((f) => f && f.url && f.url !== 'about:blank');
      if (firstRealIdx > 0) {
        frames = frames.slice(firstRealIdx);
      }
      const buildPayload = (frameList) => JSON.stringify({
        version: 1,
        startedAt: rec.startedAt,
        endedAt,
        durationMs: Math.max(0, endedAt - rec.startedAt),
        viewport: { width: rec.width, height: rec.height },
        frames: frameList,
        actions: rec.actions
      });
      let serialized = buildPayload(frames);
      while (Buffer.byteLength(serialized, 'utf8') > 8 * 1024 * 1024 && frames.length > 2) {
        frames = frames.filter((_, idx) => idx === 0 || idx === frames.length - 1 || idx % 2 === 0);
        serialized = buildPayload(frames);
      }
      const outPath = args.path ? String(args.path) : join(resolveBrowserDataDir('browser-recordings'), `rec-${rec.startedAt}.replay.json`);
      mkdirSync(dirname(outPath), { recursive: true });
      writeFileSync(outPath, serialized, 'utf8');
      return {
        text: `已保存过程录像（${frames.length} 帧，${rec.actions.length} 条动作，耗时 ${Math.max(0, endedAt - rec.startedAt)}ms）\n录像文件: ${outPath}`,
        recording: {
          path: outPath,
          frames: frames.length,
          actions: rec.actions.length,
          durationMs: Math.max(0, endedAt - rec.startedAt)
        },
        url: page ? page.url() : '',
        title: page ? await pageTitle(page) : '',
        ...sessionDiagnostics(current)
      };
    }
    if (!current.recording) {
      return { text: '当前未在录制过程录像。' };
    }
    const rec = current.recording;
    return { text: `正在录制中（已采集 ${rec.frames.length} 帧，${rec.actions.length} 条动作）` };
  }
  };
}
