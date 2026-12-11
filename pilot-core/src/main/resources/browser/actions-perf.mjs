// 浏览器性能审计、Core Web Vitals、Lighthouse/内置 CDP 体检、堆快照与 CPU/网络节流处理器。
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { isLoopbackHost, sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';
import { sensitiveMessage, sessionDiagnostics } from './sidecar-helpers.mjs';

const DEFAULT_HEAP_MAX_BYTES = 32 * 1024 * 1024;
const MAX_HEAP_CAP_BYTES = 64 * 1024 * 1024;
const DEFAULT_TRACE_MAX_BYTES = 4 * 1024 * 1024;
const TRACE_CATEGORIES = 'devtools.timeline,disabled-by-default-devtools.timeline,v8.execute,blink.user_timing';
const INTERACTIVE_ROLES = new Set(['button', 'link', 'textbox', 'checkbox', 'radio', 'combobox']);

export const CWV_THRESHOLDS = Object.freeze({
  lcp: Object.freeze({ good: 2500, poor: 4000 }),
  cls: Object.freeze({ good: 0.1, poor: 0.25 }),
  inp: Object.freeze({ good: 200, poor: 500 }),
  fcp: Object.freeze({ good: 1800, poor: 3000 }),
  ttfb: Object.freeze({ good: 800, poor: 1800 })
});

export const THROTTLE_PRESETS = Object.freeze({
  none: Object.freeze({ offline: false, latency: 0, downloadThroughput: -1, uploadThroughput: -1 }),
  'fast-3g': Object.freeze({ offline: false, latency: 150, downloadThroughput: Math.round((1.5 * 1024 * 1024) / 8), uploadThroughput: Math.round((750 * 1024) / 8) }),
  'slow-3g': Object.freeze({ offline: false, latency: 400, downloadThroughput: Math.round((400 * 1024) / 8), uploadThroughput: Math.round((400 * 1024) / 8) }),
  offline: Object.freeze({ offline: true, latency: 0, downloadThroughput: 0, uploadThroughput: 0 })
});

export function gradeCoreWebVital(metric, value) {
  const limit = CWV_THRESHOLDS[String(metric || '').toLowerCase()];
  if (!limit || typeof value !== 'number' || !Number.isFinite(value) || value < 0) return 'unknown';
  if (value <= limit.good) return 'good';
  return value <= limit.poor ? 'needs-improvement' : 'poor';
}

export function evaluateCwvRatings(metrics = {}) {
  return {
    lcp: gradeCoreWebVital('lcp', metrics.lcpMs),
    cls: gradeCoreWebVital('cls', metrics.cls),
    inp: gradeCoreWebVital('inp', metrics.inpMs),
    fcp: gradeCoreWebVital('fcp', metrics.fcpMs),
    ttfb: gradeCoreWebVital('ttfb', metrics.ttfbMs)
  };
}

function roundMetric(value, decimals = 1) {
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) return null;
  const factor = 10 ** decimals;
  return Math.round(value * factor) / factor;
}

function resolvePage(ctx) {
  const session = ctx?.session || ctx;
  const page = typeof ctx?.pageOf === 'function' ? ctx.pageOf(session) : (session?.page || ctx?.page);
  if (!page || page.isClosed?.()) throw new Error('当前没有活动标签页，请先打开目标页面。');
  return page;
}

function resolveEvidenceDir(ctx, cmd) {
  const dir = String(cmd?.evidenceDir || ctx?.evidenceDir || join(process.cwd(), 'browser-evidence'));
  mkdirSync(dir, { recursive: true });
  return dir;
}

async function readPageMeta(page, ctx) {
  const url = typeof page.url === 'function' ? sanitizeDiagnosticUrl(page.url() || '') : '';
  let title = '';
  try {
    if (typeof ctx?.pageTitle === 'function') title = await ctx.pageTitle(page);
    else if (typeof page.title === 'function') title = sanitizeDiagnosticText((await page.title()) || '');
  } catch (err) {
    void err;
  }
  return { url, title };
}

function guardSensitivePage(page, actionLabel) {
  if (typeof page.url !== 'function') return;
  const blocked = sensitiveMessage(page, `已禁止在敏感页执行${actionLabel}`, '请由用户在普通页面执行该操作。');
  if (blocked) throw new Error(blocked);
}

async function acquirePerfCdp(ctx, page) {
  const target = ctx?.session || ctx;
  if (target?.perfCdp && target.perfCdpPage === page) return target.perfCdp;
  if (target?.context && typeof target.context.newCDPSession === 'function') {
    const cdp = await target.context.newCDPSession(page);
    target.perfCdp = cdp;
    target.perfCdpPage = page;
    page.once?.('close', () => {
      if (target.perfCdp === cdp) { target.perfCdp = null; target.perfCdpPage = null; }
    });
    return cdp;
  }
  if (target?.cdp && typeof target.cdp.send === 'function') return target.cdp;
  if (ctx?.cdp && typeof ctx.cdp.send === 'function') return ctx.cdp;
  throw new Error('当前浏览器后端不支持 CDP 性能调试会话。');
}

function detachListener(emitter, event, fn) {
  if (typeof emitter?.off === 'function') emitter.off(event, fn);
  else if (typeof emitter?.removeListener === 'function') emitter.removeListener(event, fn);
}

async function readCdpPerformanceMetrics(cdp) {
  const map = {};
  try {
    await cdp.send('Performance.enable').catch((err) => { void err; });
    const res = await cdp.send('Performance.getMetrics');
    for (const item of res?.metrics || []) {
      if (item && typeof item.name === 'string' && typeof item.value === 'number') map[item.name] = item.value;
    }
  } catch (err) {
    void err;
  }
  return map;
}

async function readInPagePerformance(page) {
  if (typeof page.evaluate !== 'function') return {};
  try {
    return await page.evaluate(() => {
      const entriesOf = (type) => {
        try { return typeof performance?.getEntriesByType === 'function' ? performance.getEntriesByType(type) : []; }
        catch (err) { void err; return []; }
      };
      const nav = entriesOf('navigation')[0] || null;
      const fcp = entriesOf('paint').find((e) => e?.name === 'first-contentful-paint');
      const lcpList = entriesOf('largest-contentful-paint');
      const lastLcp = lcpList.length ? lcpList[lcpList.length - 1] : null;
      let cls = 0;
      let hasShift = false;
      for (const s of entriesOf('layout-shift')) {
        if (s && !s.hadRecentInput && typeof s.value === 'number') { cls += s.value; hasShift = true; }
      }
      let inp = null;
      for (const ev of entriesOf('event')) {
        if (ev && typeof ev.duration === 'number' && (ev.interactionId > 0 || inp === null) && (inp === null || ev.duration > inp)) {
          inp = ev.duration;
        }
      }
      const mem = performance && typeof performance === 'object' ? performance.memory : null;
      return {
        lcpMs: lastLcp ? (lastLcp.renderTime || lastLcp.loadTime || lastLcp.startTime || null) : null,
        cls: hasShift ? cls : 0,
        inpMs: inp,
        fcpMs: fcp ? fcp.startTime : null,
        ttfbMs: nav && nav.responseStart > 0 ? Math.max(0, nav.responseStart - (nav.requestStart || nav.startTime || 0)) : null,
        domContentLoadedMs: nav && nav.domContentLoadedEventEnd > 0 ? Math.max(0, nav.domContentLoadedEventEnd - (nav.startTime || 0)) : null,
        loadMs: nav && nav.loadEventEnd > 0 ? Math.max(0, nav.loadEventEnd - (nav.startTime || 0)) : null,
        jsHeapUsedBytes: mem?.usedJSHeapSize ?? null,
        jsHeapTotalBytes: mem?.totalJSHeapSize ?? null,
        nodes: typeof document?.getElementsByTagName === 'function' ? document.getElementsByTagName('*').length : null
      };
    });
  } catch (err) {
    void err;
    return {};
  }
}

async function captureShortTrace(cdp, evidenceDir, cmd = {}) {
  const maxBytes = Math.min(8 * 1024 * 1024, Math.max(4096, Number(cmd.traceMaxBytes) || DEFAULT_TRACE_MAX_BYTES));
  const durationMs = Math.min(5000, Math.max(0, Number(cmd.traceDurationMs ?? 600)));
  const events = [];
  let approxBytes = 24;
  let truncated = false;
  let resolveDone;
  const donePromise = new Promise((resolve) => { resolveDone = resolve; });
  const onData = (evt) => {
    for (const item of Array.isArray(evt?.value) ? evt.value : []) {
      if (truncated) return;
      const size = Buffer.byteLength(JSON.stringify(item), 'utf8') + 1;
      if (approxBytes + size > maxBytes) { truncated = true; return; }
      approxBytes += size;
      events.push(item);
    }
  };
  const onComplete = () => resolveDone(true);
  cdp.on?.('Tracing.dataCollected', onData);
  cdp.on?.('Tracing.tracingComplete', onComplete);
  try {
    await cdp.send('Tracing.start', { transferMode: 'ReportEvents', categories: TRACE_CATEGORIES });
    if (durationMs > 0) await new Promise((resolve) => setTimeout(resolve, durationMs));
    await cdp.send('Tracing.end');
    await Promise.race([donePromise, new Promise((resolve) => setTimeout(() => resolve(false), 3000))]);
  } finally {
    detachListener(cdp, 'Tracing.dataCollected', onData);
    detachListener(cdp, 'Tracing.tracingComplete', onComplete);
  }
  const filename = `trace-${Date.now()}.json`;
  const outPath = join(evidenceDir, filename);
  const content = JSON.stringify({ traceEvents: events });
  writeFileSync(outPath, content, 'utf8');
  return { path: outPath, filename, sizeBytes: Buffer.byteLength(content, 'utf8'), eventCount: events.length, truncated };
}

async function collectPerfMetrics(ctx, page, cdp) {
  const [cdpMetrics, pageMetrics] = await Promise.all([readCdpPerformanceMetrics(cdp), readInPagePerformance(page)]);
  const diag = sessionDiagnostics(ctx?.session || ctx);
  const metrics = {
    lcpMs: roundMetric(pageMetrics.lcpMs, 1),
    cls: roundMetric(pageMetrics.cls, 4),
    inpMs: roundMetric(pageMetrics.inpMs, 1),
    fcpMs: roundMetric(pageMetrics.fcpMs, 1),
    ttfbMs: roundMetric(pageMetrics.ttfbMs, 1),
    domContentLoadedMs: roundMetric(pageMetrics.domContentLoadedMs, 1),
    loadMs: roundMetric(pageMetrics.loadMs, 1),
    jsHeapUsedBytes: Math.round(cdpMetrics.JSHeapUsedSize ?? pageMetrics.jsHeapUsedBytes ?? 0),
    jsHeapTotalBytes: Math.round(cdpMetrics.JSHeapTotalSize ?? pageMetrics.jsHeapTotalBytes ?? 0),
    nodes: Math.round(cdpMetrics.Nodes ?? pageMetrics.nodes ?? 0),
    layoutCount: Math.round(cdpMetrics.LayoutCount ?? 0),
    consoleErrors: diag.consoleErrors,
    failedRequests: diag.failedRequests
  };
  return { metrics, ratings: evaluateCwvRatings(metrics) };
}

export async function handlePerfAudit(ctx, cmd = {}) {
  const page = resolvePage(ctx);
  guardSensitivePage(page, '性能采样');
  const cdp = await acquirePerfCdp(ctx, page);
  const [{ metrics, ratings }, meta] = await Promise.all([collectPerfMetrics(ctx, page, cdp), readPageMeta(page, ctx)]);
  const trace = cmd?.trace === true ? await captureShortTrace(cdp, resolveEvidenceDir(ctx, cmd), cmd) : null;
  const target = ctx?.session || ctx;
  const payload = {
    ok: true, url: meta.url, title: meta.title, collectedAt: new Date().toISOString(),
    metrics, ratings, throttle: target?.throttle || { cpuRate: 1, networkPreset: 'none' },
    ...(trace ? { trace } : {})
  };
  return { ...payload, text: JSON.stringify(payload) };
}

function tryOfficialLighthouse(ctx, url, cmd) {
  if (cmd?.forceBuiltin === true) return null;
  if (typeof ctx?.runLighthouse === 'function') return ctx.runLighthouse(url, cmd);
  const endpoint = String(cmd?.cdpEndpoint || ctx?.EXTERNAL_CDP || ctx?.cdpEndpoint || process.env.PILOT_BROWSER_CDP || '').trim();
  if (!endpoint || !url) return null;
  let port;
  try {
    const parsed = new URL(endpoint);
    if (!isLoopbackHost(parsed.hostname) || !parsed.port) return null;
    port = parsed.port;
  } catch (err) { void err; return null; }
  const bin = process.platform === 'win32' ? 'lighthouse.cmd' : 'lighthouse';
  try {
    const raw = execFileSync(
      bin,
      [url, `--port=${port}`, '--output=json', '--quiet', '--only-categories=performance,accessibility,best-practices,seo'],
      { encoding: 'utf8', timeout: 30_000, maxBuffer: 16 * 1024 * 1024, stdio: ['ignore', 'pipe', 'ignore'] }
    );
    const lhr = JSON.parse(raw);
    const cats = lhr?.categories || {};
    const scoreOf = (key) => Math.round(Number(cats[key]?.score ?? 0) * 100);
    const diagnostics = Object.values(lhr?.audits || {})
      .filter((a) => a && typeof a.score === 'number' && a.score < 0.9 && a.title)
      .slice(0, 12)
      .map((a) => ({ id: String(a.id || ''), category: 'lighthouse', severity: a.score < 0.5 ? 'error' : 'warn', title: String(a.title), detail: String(a.displayValue || a.description || '').slice(0, 180) }));
    return {
      scores: { performance: scoreOf('performance'), accessibility: scoreOf('accessibility'), bestPractices: scoreOf('best-practices'), seo: scoreOf('seo') },
      diagnostics
    };
  } catch (err) { void err; return null; }
}

async function readAxTreeIssues(cdp) {
  try {
    const res = await cdp.send('Accessibility.getFullAXTree', { depth: 6 });
    const nodes = Array.isArray(res?.nodes) ? res.nodes : [];
    let unlabeledInteractive = 0;
    for (const node of nodes) {
      if (node?.ignored) continue;
      const role = String(node?.role?.value || '').toLowerCase();
      if (INTERACTIVE_ROLES.has(role) && !String(node?.name?.value || '').trim()) unlabeledInteractive += 1;
    }
    return { available: true, axNodeCount: nodes.length, unlabeledInteractive };
  } catch (err) { void err; return { available: false, axNodeCount: 0, unlabeledInteractive: 0 }; }
}

async function readDomAuditFacts(page) {
  if (typeof page.evaluate !== 'function') return {};
  try {
    return await page.evaluate(() => {
      const imgs = [...document.querySelectorAll('img')];
      const links = [...document.querySelectorAll('a[href]')];
      const isHttps = location.protocol === 'https:';
      return {
        protocol: location.protocol, hostname: location.hostname,
        lang: (document.documentElement?.getAttribute('lang') || '').trim(),
        title: (document.title || '').trim(),
        metaDescription: (document.querySelector('meta[name="description"]')?.getAttribute('content') || '').trim(),
        metaViewport: (document.querySelector('meta[name="viewport"]')?.getAttribute('content') || '').trim(),
        hasMain: Boolean(document.querySelector('main,[role="main"]')),
        h1Count: document.querySelectorAll('h1').length,
        hasDoctype: Boolean(document.doctype),
        missingAlt: imgs.filter((img) => !img.hasAttribute('alt')).length,
        emptyLinks: links.filter((a) => !(a.textContent || '').trim() && !a.getAttribute('aria-label')).length,
        unsafeBlank: links.filter((a) => a.getAttribute('target') === '_blank' && !/noopener/i.test(a.getAttribute('rel') || '')).length,
        mixedContent: isHttps ? [...document.querySelectorAll('img[src^="http://"],script[src^="http://"],link[href^="http://"]')].length : 0
      };
    });
  } catch (err) { void err; return {}; }
}

function scoreBuiltinAudit(metrics, ratings, dom, ax) {
  const diagnostics = [];
  const add = (id, category, severity, title, detail) => diagnostics.push({ id, category, severity, title, detail });
  const clamp = (val) => Math.max(0, Math.min(100, Math.round(val)));
  let perf = 100;
  for (const [key, [warnPen, poorPen]] of Object.entries({ lcp: [15, 32], cls: [12, 25], inp: [12, 25], fcp: [10, 20], ttfb: [8, 18] })) {
    if (ratings[key] === 'needs-improvement') { perf -= warnPen; add(`cwv-${key}`, 'performance', 'warn', `${key.toUpperCase()} 有优化空间`, '建议压缩首屏关键资源或减少主线程长任务。'); }
    else if (ratings[key] === 'poor') { perf -= poorPen; add(`cwv-${key}`, 'performance', 'error', `${key.toUpperCase()} 评级较差`, '该核心指标超出推荐阈值，严重影响用户体验。'); }
  }
  if (metrics.loadMs !== null && metrics.loadMs > 4000) perf -= 10;

  let a11y = 100;
  if (!dom.lang) { a11y -= 15; add('html-lang', 'accessibility', 'warn', '缺少 html lang 属性', '请在 <html> 标签添加 lang 属性以辅助屏幕阅读器。'); }
  if (!dom.hasMain) { a11y -= 10; add('landmark-main', 'accessibility', 'info', '缺少 main 语义地标', '建议包裹主内容区域于 <main> 或 role="main"。'); }
  if (dom.missingAlt > 0) { a11y -= Math.min(30, dom.missingAlt * 8); add('image-alt', 'accessibility', 'error', `${dom.missingAlt} 张图片缺少 alt 属性`, '请为内容图片补充替代文本。'); }
  if (ax.unlabeledInteractive > 0) { a11y -= Math.min(25, ax.unlabeledInteractive * 6); add('ax-unlabeled', 'accessibility', 'warn', `${ax.unlabeledInteractive} 个交互控件缺少可访问名称`, '请补充按钮/链接文案或 aria-label。'); }

  let bp = 100;
  if (metrics.consoleErrors > 0) { bp -= Math.min(30, metrics.consoleErrors * 10); add('console-errors', 'bestPractices', 'error', `检测到 ${metrics.consoleErrors} 条控制台报错`, '请排查页面运行时异常与未捕获 Promise 错误。'); }
  if (metrics.failedRequests > 0) { bp -= Math.min(25, metrics.failedRequests * 8); add('failed-requests', 'bestPractices', 'error', `检测到 ${metrics.failedRequests} 个失败网络请求`, '请检查 HTTP 4xx/5xx 响应或断链资源。'); }
  if (dom.protocol && dom.protocol !== 'https:' && !isLoopbackHost(dom.hostname)) { bp -= 20; add('is-on-https', 'bestPractices', 'warn', '未使用 HTTPS 协议', '非本地回环站点应启用 HTTPS。'); }
  if (dom.mixedContent > 0) { bp -= 20; add('mixed-content', 'bestPractices', 'error', `存在 ${dom.mixedContent} 处混合内容资源`, 'HTTPS 页面内不应加载明文 HTTP 子资源。'); }
  if (dom.hasDoctype === false) { bp -= 10; add('doctype', 'bestPractices', 'warn', '缺少标准 DOCTYPE', '建议在文档首行添加 <!DOCTYPE html>。'); }
  if (dom.unsafeBlank > 0) { bp -= 8; add('external-anchors', 'bestPractices', 'info', `${dom.unsafeBlank} 个新窗口链接缺少 noopener`, '建议为 target="_blank" 添加 rel="noopener noreferrer"。'); }

  let seo = 100;
  if (!dom.title) { seo -= 25; add('document-title', 'seo', 'error', '缺少页面 <title>', '请为页面设置简洁准确的标题。'); }
  if (!dom.metaDescription) { seo -= 15; add('meta-description', 'seo', 'warn', '缺少 meta description', '建议添加描述摘要以提升搜索展现质量。'); }
  if (!dom.metaViewport) { seo -= 20; add('meta-viewport', 'seo', 'warn', '缺少 viewport 元标签', '请添加 <meta name="viewport" content="width=device-width, initial-scale=1">。'); }
  if (dom.emptyLinks > 0) { seo -= Math.min(15, dom.emptyLinks * 5); add('link-text', 'seo', 'warn', `${dom.emptyLinks} 个链接缺少可读文本`, '请为超链接提供清晰描述文字。'); }
  if (dom.h1Count === 0) { seo -= 10; add('heading-h1', 'seo', 'info', '页面未检测到 <h1> 主标题', '建议使用一个语义化 <h1> 明确页面主题。'); }

  return { scores: { performance: clamp(perf), accessibility: clamp(a11y), bestPractices: clamp(bp), seo: clamp(seo) }, diagnostics };
}

export async function handleLighthouseAudit(ctx, cmd = {}) {
  const page = resolvePage(ctx);
  guardSensitivePage(page, '页面体检');
  const meta = await readPageMeta(page, ctx);
  const official = await tryOfficialLighthouse(ctx, meta.url, cmd);
  if (official?.scores) {
    const payload = {
      ok: true, engine: 'lighthouse', url: meta.url, title: meta.title, collectedAt: new Date().toISOString(),
      scores: official.scores, diagnostics: Array.isArray(official.diagnostics) ? official.diagnostics : [],
      note: '已由本机官方 Lighthouse 完成审计。'
    };
    return { ...payload, text: JSON.stringify(payload) };
  }
  const cdp = await acquirePerfCdp(ctx, page);
  const [{ metrics, ratings }, ax, dom] = await Promise.all([collectPerfMetrics(ctx, page, cdp), readAxTreeIssues(cdp), readDomAuditFacts(page)]);
  const builtin = scoreBuiltinAudit(metrics, ratings, dom, ax);
  const payload = {
    ok: true, engine: 'builtin-cdp-audit', url: meta.url, title: meta.title, collectedAt: new Date().toISOString(),
    scores: builtin.scores, diagnostics: builtin.diagnostics,
    note: '未检测到可用 Lighthouse CLI 或独立 CDP 调试端口，当前结果由内置 CDP 审计引擎生成（非官方 Lighthouse）。'
  };
  return { ...payload, text: JSON.stringify(payload) };
}

export async function handleHeapSnapshot(ctx, cmd = {}) {
  const page = resolvePage(ctx);
  guardSensitivePage(page, '堆快照采集');
  const cdp = await acquirePerfCdp(ctx, page);
  const maxBytes = Math.min(MAX_HEAP_CAP_BYTES, Math.max(1024, Number(cmd?.maxBytes) || DEFAULT_HEAP_MAX_BYTES));
  const chunks = [];
  let sizeBytes = 0;
  let truncated = false;
  const onChunk = (evt) => {
    const text = typeof evt?.chunk === 'string' ? evt.chunk : '';
    if (!text || truncated) return;
    const buf = Buffer.from(text, 'utf8');
    const remaining = maxBytes - sizeBytes;
    if (buf.length > remaining) {
      if (remaining > 0) { chunks.push(buf.subarray(0, remaining)); sizeBytes += remaining; }
      truncated = true;
      return;
    }
    chunks.push(buf);
    sizeBytes += buf.length;
  };
  cdp.on?.('HeapProfiler.addHeapSnapshotChunk', onChunk);
  try {
    await cdp.send('HeapProfiler.enable').catch((err) => { void err; });
    await cdp.send('HeapProfiler.takeHeapSnapshot', { reportProgress: false, treatGlobalObjectsAsRoots: true });
  } finally {
    detachListener(cdp, 'HeapProfiler.addHeapSnapshotChunk', onChunk);
  }
  const outPath = join(resolveEvidenceDir(ctx, cmd), `heap-${Date.now()}.heapsnapshot`);
  writeFileSync(outPath, Buffer.concat(chunks));
  const payload = { ok: true, path: outPath, filename: basename(outPath), sizeBytes, truncated };
  return { ...payload, text: JSON.stringify(payload) };
}

export async function handleEmulateThrottle(ctx, cmd = {}) {
  const page = resolvePage(ctx);
  const cdp = await acquirePerfCdp(ctx, page);
  const target = ctx?.session || ctx;
  const presetKey = String(cmd?.networkPreset ?? target?.throttle?.networkPreset ?? 'none').trim().toLowerCase();
  const preset = THROTTLE_PRESETS[presetKey];
  if (!preset) throw new Error(`不支持的网络节流预设：${presetKey}（可选：${Object.keys(THROTTLE_PRESETS).join(', ')}）`);
  const rawCpu = cmd?.cpuRate !== undefined ? Number(cmd.cpuRate) : Number(target?.throttle?.cpuRate ?? 1);
  const cpuRate = Number.isFinite(rawCpu) ? Math.min(20, Math.max(1, Math.round(rawCpu * 10) / 10)) : 1;
  await cdp.send('Emulation.setCPUThrottlingRate', { rate: cpuRate });
  await cdp.send('Network.enable').catch((err) => { void err; });
  await cdp.send('Network.emulateNetworkConditions', preset);
  if (target && typeof target === 'object') target.throttle = { cpuRate, networkPreset: presetKey };
  const payload = { ok: true, cpuRate, networkPreset: presetKey };
  return { ...payload, text: JSON.stringify(payload) };
}

export function createPerfHandlers(sidecarCtx) {
  const wrapCtx = (current) => ({ session: current, EXTERNAL_CDP: sidecarCtx?.EXTERNAL_CDP, pageOf: sidecarCtx?.pageOf, pageTitle: sidecarCtx?.pageTitle });
  return {
    perf_audit: (args, current) => handlePerfAudit(wrapCtx(current), args),
    lighthouse_audit: (args, current) => handleLighthouseAudit(wrapCtx(current), args),
    heap_snapshot: (args, current) => handleHeapSnapshot(wrapCtx(current), args),
    emulate_throttle: (args, current) => handleEmulateThrottle(wrapCtx(current), args)
  };
}
