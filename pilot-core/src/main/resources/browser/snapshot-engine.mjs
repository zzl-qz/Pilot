// DOM 快照采集、ARIA 树、SoM 标注与操作后增量观测（从 browser-sidecar 拆出）。
import { sanitizeDiagnosticText, sanitizeDiagnosticUrl, sensitivePageUrl } from './browser-policy.mjs';
import { DEEP_ELEMENT_FROM_POINT_SOURCE, WITH_HIDDEN_OVERLAY_SOURCE } from './control-overlay.mjs';
import {
  CAPTCHA_FRAME_URL_RE, MAX_SNAPSHOT_CHARS, MAX_SNAPSHOT_NODES, SENSITIVE_FIELD_SELECTOR,
  computeSnapshotDiff, describeRequest, itemsToMap, scopedDiagnosticEntries, sessionDiagnostics
} from './sidecar-helpers.mjs';
import { SNAPSHOT_SCRIPT } from './snapshot-script.mjs';
import { QUERY_ALL_DEEP_SOURCE, buildSubtreeHashes, formatFoldHint } from './trimodal-anchor.mjs';

const CAPTURE_SECRETS_FN = new Function('selector', `${QUERY_ALL_DEEP_SOURCE}
  const values = [];
  for (const el of queryAllDeep(document, selector)) {
    const v = typeof el.value === 'string' ? el.value.trim() : '';
    if (v.length >= 2) values.push(v);
  }
  for (const overlay of document.querySelectorAll('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) {
    const t = (overlay.innerText || overlay.textContent || '').trim();
    if (t.length >= 2) values.push(t);
  }
  return values;
`);

export function createSnapshotEngine(ctx) {
  const SENSITIVE_RULES = ctx.SENSITIVE_RULES;
  const pageOf = (...a) => ctx.pageOf(...a);
  const frameScopeFor = (...a) => ctx.frameScopeFor(...a);
  const resolveCrossFrame = (...a) => ctx.resolveCrossFrame(...a);
  const handlers = new Proxy({}, { get: (_t, prop) => ctx.handlers[prop] });

  const PICK_FN = new Function('arg', `
    const { x, y } = arg;
    const INTERACTIVE = new Set(['A', 'BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'SUMMARY', 'LABEL', 'OPTION']);
    const ROLES = new Set(['button', 'link', 'checkbox', 'radio', 'tab', 'menuitem', 'switch',
      'textbox', 'combobox', 'option', 'slider', 'searchbox']);
    const clean = (value, max = 160) => String(value || '').replace(/\\s+/g, ' ').trim().slice(0, max);
    const interactive = (el) => INTERACTIVE.has(el.tagName)
      || ROLES.has((el.getAttribute('role') || '').toLowerCase())
      || el.isContentEditable;
    const label = (el) => clean(el.getAttribute('aria-label')
      || (el.labels && el.labels[0] ? el.labels[0].textContent : '')
      || el.innerText || el.value || el.getAttribute('placeholder') || '', 80);
    const part = (el) => {
      const tag = el.tagName.toLowerCase();
      const id = el.id ? '#' + el.id : '';
      const cls = Array.from(el.classList || []).slice(0, 2).map((name) => '.' + name).join('');
      return tag + id + cls;
    };
    const path = (el) => {
      const parts = [];
      let node = el;
      for (let i = 0; i < 4 && node && node.nodeType === 1; i++) {
        parts.unshift(part(node));
        node = node.parentElement;
        if (node === document.body) {
          parts.unshift('body');
          break;
        }
      }
      return parts.join(' > ');
    };
    ${WITH_HIDDEN_OVERLAY_SOURCE}
    ${DEEP_ELEMENT_FROM_POINT_SOURCE}
    const hit = withHiddenOverlay(() => deepElementFromPoint(document, x, y, false));
    if (!hit) return null;
    let target = hit;
    // 点到的是按钮里的文字/图标：往上找一个真正可交互、或者有意义的容器
    for (let i = 0; i < 4 && target.parentElement && !interactive(target); i++) {
      target = target.parentElement;
    }
    // 点在页面空白处只会命中 body：这种引用没有意义，交给前端提示换个位置
    if (target === document.body || target === document.documentElement) return null;
    const rect = target.getBoundingClientRect();
    const attrs = {};
    for (const name of ['type', 'name', 'href', 'placeholder', 'aria-label', 'role', 'value', 'data-testid']) {
      const value = target.getAttribute(name);
      if (value) attrs[name] = clean(value, 80);
    }
    return {
      tag: target.tagName.toLowerCase(),
      role: (target.getAttribute('role') || '').toLowerCase() || null,
      text: label(target),
      selector: path(target),
      rect: { x: Math.round(rect.x), y: Math.round(rect.y), w: Math.round(rect.width), h: Math.round(rect.height) },
      attrs
    };
  `);

  async function captureAriaTree(page) {
    try {
      if (typeof page.locator === 'function') {
        const locator = page.locator('body');
        if (typeof locator.ariaSnapshot === 'function') {
          const raw = await locator.ariaSnapshot({ timeout: 3000 });
          if (typeof raw === 'string' && raw.trim()) {
            let masked = raw.trim();
            const secrets = await page.evaluate(CAPTURE_SECRETS_FN, SENSITIVE_FIELD_SELECTOR).catch(() => []);
            for (const secret of secrets) {
              if (secret) masked = masked.split(secret).join('[已遮挡]');
            }
            masked = masked.split('\n')
              .filter((line) => !line.includes('停止控制') && !line.includes('Pilot 正在控制') && !line.includes('Pilot 正在操作'))
              .join('\n');
            const clean = sanitizeDiagnosticText(masked);
            return clean.length > 8000 ? clean.slice(0, 8000) + '\n…（ARIA 树已截断）' : clean;
          }
        }
      }
    } catch (ignored) { /* 某些旧版页面或刚卸载帧可能不支持 ariaSnapshot，安全回退到 DOM 快照 */ void ignored; }
    return '';
  }

  async function drawSomMarks(page, marks) {
    if (!page || page.isClosed() || !Array.isArray(marks) || marks.length === 0) return;
    await page.evaluate((items) => {
      document.querySelectorAll('[data-pilot-som-overlay]').forEach((n) => n.remove());
      const root = document.documentElement || document.body;
      if (!root) return;
      const container = document.createElement('div');
      container.dataset.pilotSomOverlay = 'true';
      container.setAttribute('aria-hidden', 'true');
      container.style.cssText = 'position:fixed;inset:0;z-index:2147483646;pointer-events:none;user-select:none;overflow:hidden';
      const palette = {
        action: { border: '#2563eb', bg: '#1d4ed8' },
        input: { border: '#059669', bg: '#047857' },
        pointer: { border: '#d97706', bg: '#b45309' }
      };
      const placedLabels = [];
      for (const item of items) {
        if (!item || item.width <= 0 || item.height <= 0) continue;
        const colors = palette[item.category] || palette.action;
        const box = document.createElement('div');
        box.style.cssText = [
          'position:fixed',
          `left:${Math.max(0, item.x)}px`,
          `top:${Math.max(0, item.y)}px`,
          `width:${Math.max(4, item.width)}px`,
          `height:${Math.max(4, item.height)}px`,
          `border:1.5px dashed ${colors.border}`,
          'border-radius:3px',
          'box-sizing:border-box',
          'background:rgba(37,99,235,0.04)'
        ].join(';');
        container.appendChild(box);

        let lx = Math.max(2, Math.min((innerWidth || 1280) - 34, item.x));
        let ly = item.y >= 16 ? item.y - 16 : Math.max(1, item.y - 12);
        for (const prev of placedLabels) {
          if (Math.abs(prev.x - lx) < 28 && Math.abs(prev.y - ly) < 15) {
            ly = Math.min((innerHeight || 800) - 18, ly + 16);
          }
        }
        placedLabels.push({ x: lx, y: ly });

        const badge = document.createElement('span');
        badge.textContent = item.ref;
        badge.style.cssText = [
          'position:fixed',
          `left:${lx}px`,
          `top:${ly}px`,
          `background:${colors.bg}`,
          'color:#ffffff',
          'font:700 11px/1.2 ui-monospace,SFMono-Regular,Menlo,monospace',
          'padding:1px 4px',
          'border-radius:3px',
          'box-shadow:0 1px 3px rgba(0,0,0,0.45), 0 0 0 1px rgba(255,255,255,0.85)',
          'white-space:nowrap'
        ].join(';');
        container.appendChild(badge);
      }
      root.appendChild(container);
    }, marks.slice(0, 80)).catch(() => {});
  }

  async function clearSomMarks(page) {
    if (!page || page.isClosed()) return;
    await page.evaluate(() => {
      document.querySelectorAll('[data-pilot-som-overlay]').forEach((n) => n.remove());
    }).catch(() => {});
  }


  async function evaluateFrameWithTimeout(frame, expression, timeoutMs = 1500) {
    let timer;
    try {
      return await Promise.race([
        frame.evaluate(expression).catch(() => null),
        new Promise((resolve) => {
          timer = setTimeout(() => resolve(null), timeoutMs);
          timer.unref?.();
        })
      ]);
    } finally {
      if (timer) clearTimeout(timer);
    }
  }

  async function snapshotData(current, { includeAria = false, viewportOnly = false, diff = false, scope = '', root = '' } = {}) {
    const page = pageOf(current);
    const requestedScope = String(scope || '').toLowerCase();
    let normalizedScope = viewportOnly ? 'viewport' : 'full_page';
    if (['viewport', 'subtree', 'full_page'].includes(requestedScope)) normalizedScope = requestedScope;
    const effectiveViewportOnly = normalizedScope === 'viewport';
    const snapToken = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;

    // scope="subtree" + root="f1" / "x1" 时直接定向扫描该子帧，免去全页展开开销
    const cleanRoot = String(root || '').trim().replace(/^@/, '');
    if (normalizedScope === 'subtree' && cleanRoot && (/^x\d+$/.test(cleanRoot) || /^f\d+(?:>f\d+)*$/.test(cleanRoot))) {
      let sub = null;
      if (/^x\d+$/.test(cleanRoot)) {
        const targetFrame = resolveCrossFrame(current, cleanRoot);
        sub = await evaluateFrameWithTimeout(targetFrame, `(${SNAPSHOT_SCRIPT})`.concat(`(${JSON.stringify({
          nodes: MAX_SNAPSHOT_NODES, chars: MAX_SNAPSHOT_CHARS, viewportOnly: false, frameId: cleanRoot, snapToken
        })})`));
      } else {
        const frameLoc = frameScopeFor(current, { frame: cleanRoot });
        sub = await frameLoc.locator(':root').evaluate((_el, opts) => {
          // eslint-disable-next-line no-eval
          return (0, eval)(`(${opts.script})`)(opts.args);
        }, { script: SNAPSHOT_SCRIPT, args: { nodes: MAX_SNAPSHOT_NODES, chars: MAX_SNAPSHOT_CHARS, viewportOnly: false, frameId: cleanRoot, snapToken } }).catch(() => null);
      }
      if (sub) {
        current.refPage = page;
        current.refFrames = { ...(current.refFrames || {}), ...(sub.refFrames || {}) };
        current.refFingerprints = { ...(current.refFingerprints || {}), ...(sub.refFingerprints || {}) };
        const lines = Array.isArray(sub.lines) ? sub.lines : [];
        const header = [`子树快照 [frame=${cleanRoot}]`, `可交互元素: ${Number(sub.interactive) || 0}`];
        return { text: header.concat('', lines).join('\n'), raw: sub, diffApplied: false };
      }
    }

    const result = await page.evaluate(`(${SNAPSHOT_SCRIPT})`.concat(`(${JSON.stringify({
      nodes: MAX_SNAPSHOT_NODES,
      chars: MAX_SNAPSHOT_CHARS,
      viewportOnly: effectiveViewportOnly,
      snapToken
    })})`));

    result.lines ||= [];
    result.marks ||= [];
    result.items ||= [];
    result.modals ||= [];
    result.refFrames ||= {};
    result.refFingerprints ||= {};
    result.occludedInteractive = Number(result.occludedInteractive) || 0;

    // 补充扫描未被同源 contentDocument 覆盖的已加载跨源/动态子帧（跳过敏感页与人机验证帧）。
    const crossFrames = {};
    const allFrames = typeof page.frames === 'function' ? page.frames() : [];
    const mainFrame = typeof page.mainFrame === 'function' ? page.mainFrame() : null;
    let crossIndex = 0;
    let nextCounter = Number(result.nextCounter ?? result.interactive) || 0;
    let remainNodes = Math.max(0, MAX_SNAPSHOT_NODES - result.lines.length);
    let remainChars = Math.max(0, MAX_SNAPSHOT_CHARS - result.lines.reduce((acc, l) => acc + l.length + 1, 0));

    for (const frame of allFrames) {
      if (!frame || frame === mainFrame || frame.isDetached?.()) continue;
      if (remainNodes <= 5 || remainChars <= 200) break;
      const fUrl = String(typeof frame.url === 'function' ? frame.url() : '').trim();
      if (!fUrl || fUrl === 'about:blank' || fUrl.startsWith('javascript:')) continue;
      if (sensitivePageUrl(fUrl, SENSITIVE_RULES) || CAPTCHA_FRAME_URL_RE.test(fUrl)) continue;
      const candidateId = `x${crossIndex + 1}`;
      const sub = await evaluateFrameWithTimeout(frame, `(${SNAPSHOT_SCRIPT})`.concat(`(${JSON.stringify({
        nodes: Math.min(120, remainNodes),
        chars: Math.min(4000, remainChars),
        viewportOnly: Boolean(viewportOnly),
        startCounter: nextCounter,
        frameId: candidateId,
        snapToken,
        skipIfTokenMatches: true
      })})`));
      if (!sub || sub.skipped) continue;
      const subInteractive = Number(sub.interactive) || 0;
      const subLines = Array.isArray(sub.lines) ? sub.lines : [];
      if (subInteractive === 0 && subLines.length === 0) continue;

      crossIndex += 1;
      const fName = typeof frame.name === 'function' ? String(frame.name() || '') : '';
      crossFrames[candidateId] = { id: candidateId, url: fUrl, name: fName };
      nextCounter = Number(sub.nextCounter) || (nextCounter + subInteractive);
      result.interactive += subInteractive;
      result.inViewInteractive = (Number(result.inViewInteractive) || 0) + (Number(sub.inViewInteractive) || 0);
      result.occludedInteractive += Number(sub.occludedInteractive) || 0;
      result.offscreenInteractive = (Number(result.offscreenInteractive) || 0) + (Number(sub.offscreenInteractive) || 0);
      result.empty = result.interactive === 0;
      Object.assign(result.refFrames, sub.refFrames || {});
      Object.assign(result.refFingerprints, sub.refFingerprints || {});
      if (Array.isArray(sub.items) && sub.items.length > 0) {
        result.items.push(...sub.items);
      }
      if (Array.isArray(sub.modals)) {
        for (const m of sub.modals) {
          if (m && !result.modals.includes(m)) result.modals.push(m);
        }
      }
      const headerLine = `- iframe [frame=${candidateId}]${fName ? ` ${JSON.stringify(fName)}` : ''} ${JSON.stringify(sanitizeDiagnosticUrl(fUrl))}`;
      result.lines.push(headerLine);
      remainNodes -= 1;
      remainChars -= headerLine.length + 1;
      for (const line of subLines) {
        const indented = `  ${line}`;
        result.lines.push(indented);
        remainNodes -= 1;
        remainChars -= indented.length + 1;
      }
      if (Array.isArray(sub.marks) && sub.marks.length > 0 && result.marks.length < 80) {
        const frameEl = typeof frame.frameElement === 'function' ? await frame.frameElement().catch(() => null) : null;
        const fBox = frameEl ? await frameEl.boundingBox().catch(() => null) : null;
        if (fBox && fBox.width > 0 && fBox.height > 0) {
          for (const m of sub.marks) {
            if (result.marks.length >= 80) break;
            result.marks.push({
              ...m,
              x: Math.round(fBox.x + m.x),
              y: Math.round(fBox.y + m.y),
              cx: Math.round(fBox.x + m.cx),
              cy: Math.round(fBox.y + m.cy)
            });
          }
        }
      }
    }

    current.refPage = page;
    current.refFrames = result.refFrames;
    current.refFingerprints = result.refFingerprints;
    current.crossFrames = crossFrames;

    const currentUrl = String(result.url || page.url() || '');
    const prevUrl = current.lastSnapshotUrl;
    const prevItems = current.lastSnapshotItems;
    const currentItemsMap = itemsToMap(result.items);
    let diffResult = null;
    if (diff && prevUrl && prevUrl === currentUrl && prevItems) {
      diffResult = computeSnapshotDiff(prevItems, currentItemsMap);
    }
    current.lastSnapshotUrl = currentUrl;
    current.lastSnapshotItems = currentItemsMap;
    current.lastSubtreeHashes = buildSubtreeHashes(result.items);

    const scroll = result.scroll || {};
    const remainBelow = Math.max(0, (scroll.height || 0) - ((scroll.y || 0) + (scroll.viewportHeight || 0)));
    const scrollInfo = scroll.viewportWidth
      ? `视口: ${scroll.viewportWidth}×${scroll.viewportHeight} | 滚动: ${scroll.percent ?? 100}% (y=${scroll.y || 0}/${scroll.height || 0}px${remainBelow > 24 ? `，下方还有 ${remainBelow}px 可滚` : ''})`
      : '';
    const diag = sessionDiagnostics(current);
    const diagParts = [];
    if (diag.consoleErrors > 0) diagParts.push(`控制台错误=${diag.consoleErrors}`);
    if (diag.pageErrors > 0) diagParts.push(`页面异常=${diag.pageErrors}`);
    if (diag.failedRequests > 0) diagParts.push(`失败请求=${diag.failedRequests}`);
    const interactiveBreakdown = [
      `视口内 ${result.inViewInteractive ?? result.interactive}`,
      ...(result.occludedInteractive ? [`被遮挡 ${result.occludedInteractive}`] : []),
      ...(result.offscreenInteractive ? [`视口外 ${result.offscreenInteractive}`] : [])
    ].join('，');
    const header = [
      `页面: ${result.title || '(无标题)'}`,
      `地址: ${result.url}`,
      ...(scrollInfo ? [scrollInfo + (diagParts.length ? ` | ${diagParts.join('，')}` : '')] : []),
      ...(result.modals.length > 0 ? [`活动模态框: ${result.modals.map((m) => JSON.stringify(m)).join('、')}（底层页面元素可能被遮挡，优先操作模态框内元素）`] : []),
      `可交互元素: ${result.interactive}（${interactiveBreakdown}；用 [ref=eN]、targetText 或 @(x,y) 操作）`
    ];
    if (result.empty) {
      header.push('这个页面没有可点击元素。不要重复打开同一地址做验收；说明缺了什么并结束这一步。');
    }
    if (result.freshTask) {
      header.push('这是没有工作区和附件的新任务页。要验收缩略图或删除，先在页面上选好工作区并放入附件，不要回到源码里把同一文件再读一遍。');
    }

    const bodyLines = diffResult && !diffResult.fallback ? diffResult.diffLines : result.lines;
    const foldHint = formatFoldHint({
      scroll,
      offscreenInteractive: result.offscreenInteractive,
      scope: normalizedScope
    });
    const sections = header.concat('', bodyLines, ...(foldHint ? ['', foldHint] : []));
    if (includeAria) {
      const aria = await captureAriaTree(page);
      if (aria) {
        sections.push('', '[无障碍结构树 (ARIA)]', aria);
      }
    }
    return { text: sections.join('\n'), raw: result, diffApplied: Boolean(diffResult && !diffResult.fallback), subtreeHashes: current.lastSubtreeHashes };
  }

  async function snapshot(current, includeAria = false, viewportOnly = false, diff = false, extra = {}) {
    const { text } = await snapshotData(current, { includeAria, viewportOnly, diff, scope: extra.scope, root: extra.root });
    return text;
  }

  async function captureActionBaseline(current) {
    const page = current?.page;
    const diag = sessionDiagnostics(current);
    let tabCount = 0;
    if (current?.tabs) tabCount = [...current.tabs.values()].filter((p) => p && !p.isClosed()).length;
    else if (page && !page.isClosed()) tabCount = 1;
    let scrollY = null;
    if (page && !page.isClosed()) {
      scrollY = await page.evaluate(() => Math.round(window.scrollY || document.documentElement?.scrollTop || 0)).catch(() => null);
    }
    return {
      url: page && !page.isClosed() ? page.url() : '',
      consoleErrors: diag.consoleErrors,
      failedRequests: diag.failedRequests,
      // 同一毫秒也可能有多个请求，日志有条数上限且会滚动，按条目身份划分动作前后。
      previousRequests: new Set(current?.network),
      previousConsole: new Set(current?.console),
      dialogCount: scopedDiagnosticEntries(current, current?.dialogs).length,
      tabCount,
      activeTabId: current?.activeTabId || null,
      scrollY
    };
  }

  async function buildActionDelta(current, baseline) {
    if (!baseline || !current?.page || current.page.isClosed()) return '';
    const page = current.page;
    const notes = [];
    const nextUrl = page.url();
    if (baseline.url && nextUrl && nextUrl !== baseline.url) {
      notes.push(`页面跳转: ${sanitizeDiagnosticUrl(baseline.url)} → ${sanitizeDiagnosticUrl(nextUrl)}`);
    }
    const openTabs = current?.tabs
      ? [...current.tabs.values()].filter((p) => p && !p.isClosed()).length
      : 1;
    if (typeof baseline.tabCount === 'number' && openTabs > baseline.tabCount) {
      notes.push(`新开标签 ${current.activeTabId || `共 ${openTabs} 个`}`);
    } else if (baseline.activeTabId && current.activeTabId && current.activeTabId !== baseline.activeTabId) {
      notes.push(`切换标签 ${baseline.activeTabId} → ${current.activeTabId}`);
    }
    if (sensitivePageUrl(nextUrl, SENSITIVE_RULES) || sensitivePageUrl(baseline.url, SENSITIVE_RULES)) {
      notes.push('涉及敏感页面，已隐藏页面内容和请求明细。请由用户完成验证后重新观察。');
      return '\n[动作变化] ' + notes.join('；');
    }
    const requests = scopedDiagnosticEntries(current, current.network).filter(e => !baseline.previousRequests.has(e));
    const writes = requests.filter(e => ['POST', 'PUT', 'PATCH', 'DELETE'].includes(e.method)
      && ['fetch', 'xhr', 'document'].includes(e.type));
    if (writes.length) {
      const detail = writes.slice(0, 4).map(describeRequest).join('、');
      notes.push(`动作期间当前标签新发写请求 ${writes.length} 条（${detail}${writes.length > 4 ? '，其余见 network' : ''}）`);
    }
    const errors = scopedDiagnosticEntries(current, current.console)
      .filter(e => !baseline.previousConsole.has(e) && (e.type === 'error' || e.type === 'pageerror'));
    if (errors.length) notes.push(`新增控制台报错 +${errors.length}（${sanitizeDiagnosticText(errors.at(-1).text).slice(0, 100)}）`);
    const failures = requests.filter(e => e.failure || e.status >= 400);
    if (failures.length) {
      const latest = failures.at(-1);
      notes.push(`新增失败请求 +${failures.length}${writes.slice(0, 4).includes(latest) ? '' : `（${describeRequest(latest)}）`}`);
    }
    const dialogs = scopedDiagnosticEntries(current, current?.dialogs);
    if (dialogs.length > baseline.dialogCount) {
      const latestDlg = dialogs[dialogs.length - 1];
      notes.push(`捕获弹窗 [${latestDlg.type}] ${latestDlg.handled}：${latestDlg.message.slice(0, 80)}`);
    }
    const domState = await page.evaluate(new Function(`${QUERY_ALL_DEEP_SOURCE}
      const isVisible = (el) => {
        if (!el || el.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) return false;
        const st = getComputedStyle(el);
        if (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0) return false;
        const r = el.getBoundingClientRect();
        return r.width > 0 && r.height > 0;
      };
      const clean = (v, max = 60) => String(v || '').replace(/\\s+/g, ' ').trim().slice(0, max);
      let modalHint = '';
      const modal = queryAllDeep(document, '[role="dialog"]:not([hidden]), dialog[open], [aria-modal="true"]:not([hidden])', 20).find(isVisible);
      if (modal) modalHint = clean(modal.getAttribute('aria-label') || modal.querySelector('h1,h2,h3,h4')?.textContent || modal.innerText, 60);
      const alerts = [], seenAlerts = new Set();
      for (const el of queryAllDeep(document, '[role="alert"], [role="status"], [aria-live="assertive"], .ant-message-notice, .el-message, [aria-invalid="true"]', 60)) {
        if (alerts.length >= 3 || !isVisible(el)) continue;
        let msg = '';
        if (el.getAttribute('aria-invalid') === 'true') {
          const errId = el.getAttribute('aria-errormessage') || el.getAttribute('aria-describedby') || '';
          const errNode = errId ? document.getElementById(errId.split(' ')[0]) : null;
          const fieldName = clean(el.getAttribute('aria-label') || el.getAttribute('name') || el.getAttribute('placeholder') || el.tagName.toLowerCase(), 32);
          const errText = clean(errNode?.textContent || el.validationMessage || '', 60);
          msg = errText ? fieldName + ': ' + errText : fieldName + ' 校验失败';
        } else { msg = clean(el.innerText || el.textContent, 80); }
        if (msg && !seenAlerts.has(msg)) { seenAlerts.add(msg); alerts.push(msg); }
      }
      const optionSet = new Set();
      const optionSelectors = '[role="listbox"] [role="option"], .ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option, .el-select-dropdown .el-select-dropdown__item';
      for (const opt of queryAllDeep(document, optionSelectors, 120)) { if (isVisible(opt)) optionSet.add(opt); }
      let active = document.activeElement;
      while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
      let focused = null;
      if (active && active !== document.body && active !== document.documentElement && !active.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) {
        const tag = String(active.tagName || '').toLowerCase();
        const role = String(active.getAttribute?.('role') || '').toLowerCase();
        const label = clean(active.getAttribute?.('aria-label') || (active.labels && active.labels[0]?.textContent) || active.getAttribute?.('placeholder') || active.getAttribute?.('name') || (['button', 'a'].includes(tag) ? active.innerText : ''), 40);
        focused = { tag, role, label };
      }
      const scrollY = Math.round(window.scrollY || document.documentElement?.scrollTop || 0);
      return { modalHint, alerts, dropdownOptionCount: optionSet.size, focused, scrollY };
    `)).catch(() => null);

    if (domState) {
      if (domState.modalHint) notes.push(`当前活动弹窗: "${sanitizeDiagnosticText(domState.modalHint)}"`);
      if (domState.alerts?.length) {
        notes.push(`页面提示/校验: ${domState.alerts.map((a) => JSON.stringify(sanitizeDiagnosticText(a))).join('、')}`);
      }
      if (domState.dropdownOptionCount > 0) {
        notes.push(`已展开下拉选项 ${domState.dropdownOptionCount} 项`);
      }
      if (domState.focused) {
        const fKind = domState.focused.role || domState.focused.tag;
        const fLabel = domState.focused.label ? ` "${sanitizeDiagnosticText(domState.focused.label)}"` : '';
        notes.push(`当前聚焦: ${fKind}${fLabel}`);
      }
      if (baseline.scrollY != null && domState.scrollY != null && Math.abs(domState.scrollY - baseline.scrollY) >= 24) {
        notes.push(`滚动变化: y=${baseline.scrollY} → ${domState.scrollY}px`);
      }
    }
    return notes.length ? '\n[动作变化] ' + notes.join('；') : '';
  }

  async function attachObserveAfter(current, args, baseReply) {
    if (!args?.observeAfter || !args?.observePath) return baseReply;
    let observed;
    try {
      observed = await handlers.observe({
        path: args.observePath,
        viewportOnly: true,
        aria: false
      }, current);
    } catch (error) {
      if (current.controlAborted) throw error;
    }
    if (!observed?.screenshot) {
      return {
        ...baseReply,
        observationFailed: true,
        text: `${baseReply.text}\n[动作已执行，追加观察失败。请单独 observe 核对结果，不要重放原动作。]`
      };
    }
    return {
      ...baseReply,
      text: `${baseReply.text}\n\n--- 操作后最新视口观察 ---\n${observed.text}`,
      screenshot: observed.screenshot || baseReply.screenshot,
      tabId: observed.tabId,
      url: observed.url || baseReply.url,
      title: observed.title || baseReply.title,
      sensitive: observed.sensitive,
      gate: observed.gate,
      consoleErrors: observed.consoleErrors,
      pageErrors: observed.pageErrors,
      failedRequests: observed.failedRequests,
      blockedOrigins: observed.blockedOrigins,
      ...(observed.diagnostics ? { diagnostics: observed.diagnostics } : {})
    };
  }

  async function screenshotMasks(page) {
    const masks = [page.locator(SENSITIVE_FIELD_SELECTOR)];
    const mainOrigin = new URL(page.url()).origin;
    const frames = await page.frames();
    const childFrames = frames.filter(frame => frame.parentFrame() === page.mainFrame());
    const crossOriginFrames = new Set(childFrames.map(frame => frame.url()).filter(url => {
        try { return new URL(url).origin !== mainOrigin; }
        catch { return true; }
      }));
    const framesByName = new Map(childFrames.filter(frame => frame.name()).map(frame => [frame.name(), frame.url()]));
    const iframes = await page.locator('iframe').evaluateAll(elements => elements.map(el => ({
      src: el.src || '', name: el.name || '', srcdoc: el.hasAttribute('srcdoc')
    })));
    iframes.forEach((frame, index) => {
      const frameUrl = framesByName.get(frame.name) || (childFrames.length === iframes.length
        ? childFrames[index].url() : frame.src);
      if (frame.srcdoc || crossOriginFrames.has(frameUrl)) masks.push(page.locator('iframe').nth(index));
    });
    return masks;
  }

  return {
    PICK_FN, captureAriaTree, drawSomMarks, clearSomMarks, evaluateFrameWithTimeout,
    snapshotData, snapshot, captureActionBaseline, buildActionDelta, attachObserveAfter, screenshotMasks
  };
}
