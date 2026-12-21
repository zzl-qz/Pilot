// 页面注入 DOM 工具脚本与受控覆盖层/动作提示（从 browser-sidecar 拆出）。
import { COLLECT_VISIBLE_TEXT_DEEP_SOURCE } from './trimodal-anchor.mjs';

const WITH_HIDDEN_OVERLAY_SOURCE = `const withHiddenOverlay = (fn) => {
  const overlays = Array.from(document.querySelectorAll('[data-pilot-agent-overlay], [data-pilot-som-overlay]'));
  const saved = overlays.map((node) => [node, node.style.visibility, node.style.pointerEvents]);
  for (const node of overlays) {
    node.style.visibility = 'hidden';
    node.style.pointerEvents = 'none';
  }
  try {
    return fn();
  } finally {
    for (const [node, prevVis, prevPtr] of saved) {
      node.style.visibility = prevVis;
      node.style.pointerEvents = prevPtr;
    }
  }
};`;

const DEEP_ELEMENT_FROM_POINT_SOURCE = `const deepElementFromPoint = (startRoot, px, py, pierceIframes = false) => {
  let root = startRoot;
  let gx = px;
  let gy = py;
  let hit = null;
  for (let guard = 0; guard < 12; guard += 1) {
    const next = typeof root?.elementFromPoint === 'function' ? root.elementFromPoint(gx, gy) : null;
    if (!next || next === hit) break;
    hit = next;
    if (next.shadowRoot) {
      root = next.shadowRoot;
      continue;
    }
    if (pierceIframes && String(next.tagName).toUpperCase() === 'IFRAME') {
      try {
        const childDoc = next.contentDocument;
        if (childDoc) {
          const r = next.getBoundingClientRect();
          gx -= r.left;
          gy -= r.top;
          root = childDoc;
          continue;
        }
      } catch { /* 跨域 iframe */ }
    }
    break;
  }
  return hit;
};`;

const LABEL_TEXT_SOURCE = `const LABEL_CONTROL_TAGS = new Set(['SELECT', 'OPTION', 'OPTGROUP', 'INPUT', 'TEXTAREA', 'BUTTON', 'SCRIPT', 'STYLE']);
const extractLabelText = (node) => {
  if (!node) return '';
  if (!node.childNodes || !node.childNodes.length) return String(node.innerText || node.textContent || '').replace(/\\s+/g, ' ').trim();
  const collect = (cur) => {
    if (!cur || (cur.nodeType && cur.nodeType !== 1 && cur.nodeType !== 3)) return '';
    if (cur.nodeType === 3) return String(cur.textContent || '');
    if (LABEL_CONTROL_TAGS.has(String(cur.tagName || '').toUpperCase())) return '';
    if (!cur.childNodes || !cur.childNodes.length) return String(cur.textContent || '');
    return Array.from(cur.childNodes, collect).join('');
  };
  return collect(node).replace(/\\s+/g, ' ').trim();
};`;

const ELEMENT_LABEL_SOURCE = `${LABEL_TEXT_SOURCE}
const accessibleLabel = (el, max = 48, fallbackSelector = 'button,a,[role="button"],summary') => {
  const fromLabels = el.labels ? Array.from(el.labels, (lbl) => extractLabelText(lbl)).find(Boolean) : '';
  const raw = el.getAttribute?.('aria-label') || fromLabels || el.getAttribute?.('placeholder')
    || (fallbackSelector && el.matches?.(fallbackSelector) ? el.innerText : '') || '';
  return String(raw).replace(/\\s+/g, ' ').trim().slice(0, max);
};`;

const DESCRIBE_HIT_SOURCE = `const describeHit = (node, includeRole = false) => {
  if (!node) return '';
  const tag = String(node.tagName || '').toLowerCase();
  const id = node.id ? '#' + node.id : '';
  const role = includeRole && node.getAttribute?.('role') ? '[role="' + node.getAttribute('role') + '"]' : '';
  const txt = String(node.innerText || node.getAttribute?.('aria-label') || '').replace(/\\s+/g, ' ').trim().slice(0, 32);
  return tag + id + role + (txt ? ' "' + txt + '"' : '');
};`;

const CLEAR_REFS_SOURCE = `const clearRefsInTree = (node) => {
  if (!node) return;
  if (typeof node.removeAttribute === 'function') {
    node.removeAttribute('data-pilot-ref');
    node.removeAttribute('data-pilot-frame');
  }
  if (node.tagName && String(node.tagName).toUpperCase() === 'IFRAME') {
    try {
      const childDoc = node.contentDocument;
      if (childDoc && childDoc.body) clearRefsInTree(childDoc.body);
    } catch { /* 跨域 iframe 跳过 */ }
  }
  if (node.shadowRoot && node.shadowRoot.children) {
    for (const child of node.shadowRoot.children) clearRefsInTree(child);
  }
  if (node.children) {
    for (const child of node.children) clearRefsInTree(child);
  }
};
document.querySelectorAll('[data-pilot-ref]').forEach((node) => node.removeAttribute('data-pilot-ref'));
if (document.body) clearRefsInTree(document.body);`;

const ACTION_LABEL_FN = new Function('el', `${ELEMENT_LABEL_SOURCE}\nreturn accessibleLabel(el, 48, 'button,a,[role="button"]');`);

/**
 * 快照时给每个 ref 记的身份；动作前用它确认「这个 ref 还是快照里那个元素」。
 *
 * <p>页面自己克隆/移动节点时会把 {@code data-pilot-ref} 一起带走，ref 仍然解析得到，
 * 但指向的已经是另一个元素——不校验就会静默点错位置。
 */
const REF_IDENTITY_FN = new Function('el', `
  ${ELEMENT_LABEL_SOURCE}
  const tag = String(el.tagName || '').toLowerCase();
  const explicitRole = el.getAttribute('role');
  return {
    tag,
    role: explicitRole ? String(explicitRole).toLowerCase() : tag === 'button' ? 'button' : tag === 'a' ? 'link' : '',
    label: accessibleLabel(el, 48, 'button,a,[role="button"],summary'),
    id: el.id ? String(el.id) : '',
    testId: el.getAttribute('data-testid') || '',
    name: el.getAttribute('name') || (el.name ? String(el.name) : ''),
    type: el.type ? String(el.type).toLowerCase() : (el.getAttribute('type') || '').toLowerCase(),
    placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || '')
  };
`);

const COORDINATE_HEAL_FN = new Function('arg', `
  const { px, py, ref, expected, pierceIframes } = arg;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${ELEMENT_LABEL_SOURCE}
  return withHiddenOverlay(() => {
    const hit = deepElementFromPoint(document, px, py, Boolean(pierceIframes));
    if (!hit) return false;
    const inspect = (el) => {
      const tag = String(el.tagName || '').toLowerCase();
      const explicitRole = el.getAttribute?.('role');
      return {
        tag,
        role: explicitRole ? String(explicitRole).toLowerCase() : tag === 'button' ? 'button' : tag === 'a' ? 'link' : '',
        label: accessibleLabel(el, 48, 'button,a,[role="button"],summary'),
        id: el.id ? String(el.id) : '',
        testId: el.getAttribute?.('data-testid') || '',
        name: el.getAttribute?.('name') || (el.name ? String(el.name) : ''),
        placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute?.('placeholder') || '')
      };
    };
    const labelConflict = (left, right) => {
      const a = String(left || '').replace(/\\s+/g, ' ').trim();
      const b = String(right || '').replace(/\\s+/g, ' ').trim();
      return Boolean(a && b && a !== b && a.replace(/\\s+/g, '') !== b.replace(/\\s+/g, ''));
    };
    const matches = (actual) => {
      if (!expected.tag || actual.tag !== expected.tag) return false;
      if (expected.id && actual.id && expected.id !== actual.id) return false;
      if (expected.testId && actual.testId && expected.testId !== actual.testId) return false;
      if (expected.name && actual.name && expected.name !== actual.name) return false;
      if (expected.role && actual.role !== expected.role) return false;
      if (labelConflict(expected.label, actual.label)) return false;
      return !(expected.placeholder && actual.placeholder && expected.placeholder !== actual.placeholder);
    };
    let cur = hit;
    for (let depth = 0; depth < 5 && cur && cur.nodeType === 1; depth += 1) {
      if (matches(inspect(cur))) {
        cur.setAttribute('data-pilot-ref', ref);
        return true;
      }
      cur = cur.parentElement;
    }
    return false;
  });
`);

/**
 * 同一个 ref 现在是否指向了快照之外的另一个元素。
 *
 * <p>只比两边都有的身份信息：一边缺失就算匹配，避免页面正常补全属性时误报；
 * 两边都有且不同，说明用户看到的 ref 已经不可靠，应当拒绝动作并让模型重新 snapshot。
 */
const PAGE_TEXT_FN = new Function(`${WITH_HIDDEN_OVERLAY_SOURCE}\n${COLLECT_VISIBLE_TEXT_DEEP_SOURCE}\nreturn withHiddenOverlay(() => collectVisibleTextDeep(document.body || document.documentElement));`);
const INVALIDATE_REFS_FN = new Function(CLEAR_REFS_SOURCE);
const COORDINATE_HIT_FN = new Function('arg', `
  const { px, py } = arg;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${DESCRIBE_HIT_SOURCE}
  return withHiddenOverlay(() => describeHit(deepElementFromPoint(document, px, py, true)));
`);
const TOP_OCCLUSION_FN = new Function('arg', `
  const { px, py, topFrameId } = arg;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DESCRIBE_HIT_SOURCE}
  return withHiddenOverlay(() => {
    const hit = document.elementFromPoint(px, py);
    if (!hit) return null;
    if (hit.getAttribute && hit.getAttribute('data-pilot-frame') === topFrameId) return null;
    if (hit.closest && hit.closest('iframe[data-pilot-frame="' + topFrameId + '"]')) return null;
    return describeHit(hit);
  });
`);
const TARGET_PROBE_FN = new Function('el', `
  const doc = el.ownerDocument || document;
  const win = doc.defaultView || window;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${ELEMENT_LABEL_SOURCE}
  ${DESCRIBE_HIT_SOURCE}
  return withHiddenOverlay(() => {
    const rect = el.getBoundingClientRect();
    const label = accessibleLabel(el, 48, 'button,a,[role="button"],summary');
    const visLeft = Math.max(0, rect.left);
    const visTop = Math.max(0, rect.top);
    const visRight = Math.min(win.innerWidth, rect.right);
    const visBottom = Math.min(win.innerHeight, rect.bottom);
    const visWidth = visRight - visLeft;
    const visHeight = visBottom - visTop;
    if (visWidth <= 0 || visHeight <= 0) {
      return { offscreen: true, label, rect: { left: rect.left, top: rect.top, width: rect.width, height: rect.height } };
    }
    const containsDeep = (container, node) => {
      let cur = node;
      while (cur) {
        if (cur === container) return true;
        cur = cur.parentNode || cur.host || null;
      }
      return false;
    };
    const INTERACTIVE_HOST = 'button,a,label,[role="button"],[role="checkbox"],[role="switch"],[role="radio"],[role="tab"],[role="menuitem"],[role="option"]';
    const hitBelongs = (hit) => {
      if (!hit) return false;
      if (containsDeep(el, hit)) return true;
      if (el.labels && Array.from(el.labels).some((lbl) => containsDeep(lbl, hit))) return true;
      const elHost = typeof el.closest === 'function' ? el.closest(INTERACTIVE_HOST) : null;
      const hitHost = typeof hit.closest === 'function' ? hit.closest(INTERACTIVE_HOST) : null;
      if (elHost && hitHost && elHost === hitHost) return true;
      if (el.tagName === 'INPUT' && (el.type === 'checkbox' || el.type === 'radio') && el.parentElement && containsDeep(el.parentElement, hit)) {
        const hitRect = hit.getBoundingClientRect();
        if (hitRect.width <= Math.max(rect.width * 4, 96) && hitRect.height <= Math.max(rect.height * 4, 64)) return true;
      }
      return false;
    };
    const insetX = Math.min(4, Math.max(1, visWidth * 0.15));
    const insetY = Math.min(4, Math.max(1, visHeight * 0.15));
    const cx = visLeft + visWidth / 2;
    const cy = visTop + visHeight / 2;
    const candidates = [
      [cx, cy], [visLeft + insetX, cy], [visRight - insetX, cy],
      [cx, visTop + insetY], [cx, visBottom - insetY],
      [visLeft + insetX, visTop + insetY], [visRight - insetX, visBottom - insetY]
    ];
    let firstBlocker = null;
    for (const [px, py] of candidates) {
      const hit = deepElementFromPoint(doc, px, py, false);
      if (hitBelongs(hit)) {
        return {
          ok: true, label, hitX: px, hitY: py,
          relX: Math.max(1, Math.min(Math.max(1, rect.width - 1), px - rect.left)),
          relY: Math.max(1, Math.min(Math.max(1, rect.height - 1), py - rect.top))
        };
      }
      if (!firstBlocker && hit) firstBlocker = describeHit(hit, true) || '未知元素';
    }
    return { ok: false, occludedBy: firstBlocker || '未知遮罩层', label, cx, cy };
  });
`);


export function createControlOverlay({
  readDesktop,
  desktopRequest,
  emitControlState,
  shouldRenderPageOverlay = () => true,
  scheduleMirrorRefresh = () => {}
}) {
  async function notifyDesktopControl(session) {
    if (!session || !session.desktop) return;
    const desktop = readDesktop();
    if (!desktop) return;
    await desktopRequest(desktop, '/control', {
      method: 'POST',
      body: {
        sessionId: session.id,
        agentControlled: Boolean(session.agentControlled),
        controlStatus: String(session.controlStatus || '')
      }
    }).catch(() => {});
  }

  async function removeControlOverlay(page) {
    if (!page || page.isClosed()) return;
    await page.evaluate(() => {
      document.querySelectorAll('[data-pilot-agent-overlay]').forEach((node) => node.remove());
    }).catch(() => {});
  }

  async function triggerControlStop(session, source = 'page') {
    if (!session) return;
    session.controlAborted = true;
    session.agentControlled = false;
    session.controlStatus = '';
    await removeControlOverlay(session.page);
    await notifyDesktopControl(session);
    emitControlState(session, 'control-stopped', { source });
    scheduleMirrorRefresh(session, 0);
  }

  async function ensureStopBinding(session, page) {
    if (!session || !page || page.isClosed()) return;
    session.stopBindingInstalled ||= new WeakSet();
    session.stopBindingPromises ||= new WeakMap();
    if (session.stopBindingInstalled.has(page)) return;
    if (session.stopBindingPromises.has(page)) return session.stopBindingPromises.get(page);
    const pending = (async () => {
      try {
        await page.exposeBinding('__pilotStopControl', async (_source, token) => {
          if (token !== session.controlToken) return false;
          await triggerControlStop(session, 'page');
          return true;
        });
        session.stopBindingInstalled.add(page);
      } catch (error) {
        if (/already.*registered/i.test(String(error && error.message || error))) {
          session.stopBindingInstalled.add(page);
        }
      } finally {
        session.stopBindingPromises.delete(page);
      }
    })();
    session.stopBindingPromises.set(page, pending);
    return pending;
  }

  async function moveOverlayCursor(session, page, x, y) {
    if (!session || !page || page.isClosed() || !session.agentControlled || !shouldRenderPageOverlay(session)) return;
    await page.evaluate(({ cx, cy }) => {
      const overlay = document.querySelector('[data-pilot-agent-overlay]');
      if (!overlay) return;
      const cursorEl = overlay.querySelector('[data-pilot-agent-cursor]');
      if (!cursorEl) return;
      cursorEl.style.display = 'block';
      cursorEl.style.left = `${cx}px`;
      cursorEl.style.top = `${cy}px`;
      const tagEl = cursorEl.querySelector('[data-pilot-agent-cursor-tag]');
      if (tagEl) {
        const flipX = cx > innerWidth * 0.66;
        const flipY = cy > innerHeight * 0.80;
        tagEl.style.left = flipX ? 'auto' : '18px';
        tagEl.style.right = flipX ? '14px' : 'auto';
        tagEl.style.top = flipY ? 'auto' : '16px';
        tagEl.style.bottom = flipY ? '18px' : 'auto';
      }
    }, { cx: Math.round(x), cy: Math.round(y) }).catch(() => {});
  }

  async function syncControlOverlay(session, page, cursorInfo = null) {
    if (!session || !page || page.isClosed()) return;
    if (!session.agentControlled) {
      await removeControlOverlay(page);
      return;
    }
    const status = String(cursorInfo?.status || session.controlStatus || '正在自动执行操作');
    session.controlStatus = status;
    // 无头实时镜像由前端矢量层以 60fps 独立渲染光晕、光标与悬浮停止胶囊，不往页面 DOM 烘焙低清覆层。
    if (!shouldRenderPageOverlay(session)) {
      await removeControlOverlay(page);
      return;
    }
    await ensureStopBinding(session, page);
    await page.evaluate(({ status: statusText, token, cursor }) => {
      const root = document.documentElement || document.body;
      if (!root) return;
      let overlay = document.querySelector('[data-pilot-agent-overlay]');
      if (!overlay) {
        overlay = document.createElement('div');
        overlay.dataset.pilotAgentOverlay = 'true';
        overlay.setAttribute('aria-hidden', 'true');
        overlay.style.cssText = [
          'position:fixed', 'inset:0', 'z-index:2147483647', 'pointer-events:none', 'user-select:none',
          'animation:pilotEdgeGlow 2.8s ease-in-out infinite'
        ].join(';');

        const styleEl = document.createElement('style');
        styleEl.textContent = [
          '@keyframes pilotEdgeGlow{0%,100%{box-shadow:inset 0 0 0 2px rgba(59,130,246,.72),inset 0 0 26px rgba(59,130,246,.22)}50%{box-shadow:inset 0 0 0 2.5px rgba(96,165,250,.92),inset 0 0 40px rgba(59,130,246,.34)}}',
          '@keyframes pilotRipple{0%{transform:translate(-50%,-50%) scale(.32);opacity:.92}100%{transform:translate(-50%,-50%) scale(2.45);opacity:0}}',
          '@keyframes pilotRippleInner{0%{transform:translate(-50%,-50%) scale(.2);opacity:.78}100%{transform:translate(-50%,-50%) scale(1.6);opacity:0}}',
          '@keyframes pilotDotPulse{0%,100%{box-shadow:0 0 0 3px rgba(96,165,250,.32)}50%{box-shadow:0 0 0 7px rgba(96,165,250,.08)}}',
          '@media (prefers-reduced-motion:reduce){[data-pilot-agent-overlay],[data-pilot-agent-overlay] *{animation:none!important;transition:none!important}}'
        ].join('');

        const boxEl = document.createElement('div');
        boxEl.dataset.pilotAgentTargetBox = 'true';
        boxEl.style.cssText = [
          'position:fixed', 'display:none', 'pointer-events:none',
          'border:1.5px solid rgba(59,130,246,.88)', 'background:rgba(59,130,246,.10)',
          'border-radius:8px', 'box-shadow:0 0 0 3px rgba(59,130,246,.18), 0 0 14px rgba(59,130,246,.22)',
          'transition:left 220ms cubic-bezier(.22,1,.36,1),top 220ms cubic-bezier(.22,1,.36,1),width 180ms ease,height 180ms ease'
        ].join(';');

        const rippleEl = document.createElement('div');
        rippleEl.dataset.pilotAgentRipple = 'true';
        rippleEl.style.cssText = [
          'position:fixed', 'display:none', 'width:30px', 'height:30px', 'border-radius:50%',
          'border:2px solid rgba(37,99,235,.92)', 'background:rgba(59,130,246,.18)', 'pointer-events:none'
        ].join(';');

        const rippleInnerEl = document.createElement('div');
        rippleInnerEl.dataset.pilotAgentRippleInner = 'true';
        rippleInnerEl.style.cssText = [
          'position:fixed', 'display:none', 'width:18px', 'height:18px', 'border-radius:50%',
          'border:1.5px solid rgba(96,165,250,.95)', 'pointer-events:none'
        ].join(';');

        const cursorEl = document.createElement('div');
        cursorEl.dataset.pilotAgentCursor = 'true';
        cursorEl.style.cssText = [
          'position:fixed', 'display:none', 'pointer-events:none', 'transform:translate(-3px,-2px)',
          'transition:left 220ms cubic-bezier(.22,1,.36,1),top 220ms cubic-bezier(.22,1,.36,1)',
          'filter:drop-shadow(0 3px 8px rgba(15,23,42,.34))'
        ].join(';');
        cursorEl.innerHTML = '<svg width="24" height="24" viewBox="0 0 24 24" fill="none">'
          + '<path d="M4.5 3.2L19.2 10.6L12.3 12.7L9.7 19.6L4.5 3.2Z" fill="#2563eb" stroke="#ffffff" stroke-width="1.85" stroke-linejoin="round"/>'
          + '</svg>';

        const cursorTag = document.createElement('span');
        cursorTag.dataset.pilotAgentCursorTag = 'true';
        cursorTag.style.cssText = [
          'position:absolute', 'left:18px', 'top:16px', 'display:none', 'padding:3px 10px',
          'border-radius:999px', 'background:rgba(15,23,42,.86)', 'backdrop-filter:blur(10px)',
          'color:#f8fafc', 'border:1px solid rgba(147,197,253,.45)',
          'box-shadow:0 4px 14px rgba(15,23,42,.26)',
          'font:500 11.5px/1.35 system-ui,-apple-system,sans-serif',
          'white-space:nowrap', 'max-width:210px', 'overflow:hidden', 'text-overflow:ellipsis'
        ].join(';');
        cursorEl.appendChild(cursorTag);

        const bar = document.createElement('div');
        bar.dataset.pilotControlBar = 'true';
        bar.style.cssText = [
          'position:fixed', 'left:50%', 'bottom:16px', 'transform:translateX(-50%)',
          'display:flex', 'align-items:center', 'gap:10px', 'padding:6px 8px 6px 14px',
          'border-radius:999px', 'background:rgba(15,23,42,.82)', 'backdrop-filter:blur(14px) saturate(160%)',
          'color:#f8fafc', 'border:1px solid rgba(147,197,253,.42)',
          'box-shadow:0 10px 30px rgba(15,23,42,.28), 0 0 0 1px rgba(255,255,255,.06) inset',
          'font:500 12px/1.3 system-ui,-apple-system,sans-serif', 'pointer-events:auto',
          'transition:top 220ms cubic-bezier(.22,1,.36,1),bottom 220ms cubic-bezier(.22,1,.36,1)'
        ].join(';');

        const dot = document.createElement('span');
        dot.style.cssText = 'width:7px;height:7px;border-radius:50%;background:#60a5fa;animation:pilotDotPulse 1.6s ease-in-out infinite;flex-shrink:0';

        const textEl = document.createElement('span');
        textEl.dataset.pilotAgentStatus = 'true';
        textEl.style.cssText = 'max-width:280px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap';

        const stopBtn = document.createElement('button');
        stopBtn.type = 'button';
        stopBtn.dataset.pilotStopBtn = 'true';
        stopBtn.textContent = '停止控制';
        stopBtn.style.cssText = [
          'border:none', 'border-radius:999px', 'padding:4px 12px', 'cursor:pointer',
          'background:#dc2626', 'color:#fff', 'font:600 11.5px/1.25 system-ui,-apple-system,sans-serif',
          'flex-shrink:0', 'box-shadow:0 2px 8px rgba(220,38,38,.35)'
        ].join(';');
        stopBtn.addEventListener('click', (event) => {
          if (!event.isTrusted) return;
          event.preventDefault();
          event.stopPropagation();
          stopBtn.disabled = true;
          stopBtn.textContent = '正在停止…';
          if (typeof window.__pilotStopControl === 'function') {
            window.__pilotStopControl(overlay.dataset.pilotToken || '');
          }
        });

        bar.append(dot, textEl, stopBtn);
        overlay.append(styleEl, boxEl, rippleEl, rippleInnerEl, cursorEl, bar);
        root.appendChild(overlay);
      }

      overlay.dataset.pilotToken = token;
      const textEl = overlay.querySelector('[data-pilot-agent-status]');
      if (textEl) textEl.textContent = `Pilot 正在控制 · ${statusText}`;
      const stopBtn = overlay.querySelector('[data-pilot-stop-btn]');
      if (stopBtn && stopBtn.disabled) {
        stopBtn.disabled = false;
        stopBtn.textContent = '停止控制';
      }

      const bar = overlay.querySelector('[data-pilot-control-bar]');
      if (bar) {
        const cursorY = typeof cursor?.y === 'number' ? cursor.y : 0;
        const targetBottom = cursor?.box ? (cursor.box.y + cursor.box.height) : cursorY;
        const targetTop = cursor?.box ? cursor.box.y : cursorY;
        if (targetBottom > innerHeight - 108 && targetTop > 96) {
          bar.style.top = '16px';
          bar.style.bottom = 'auto';
        } else {
          bar.style.bottom = '16px';
          bar.style.top = 'auto';
        }
      }

      const boxEl = overlay.querySelector('[data-pilot-agent-target-box]');
      if (boxEl) {
        if (cursor?.box) {
          boxEl.style.display = 'block';
          boxEl.style.left = `${Math.round(cursor.box.x)}px`;
          boxEl.style.top = `${Math.round(cursor.box.y)}px`;
          boxEl.style.width = `${Math.max(4, Math.round(cursor.box.width))}px`;
          boxEl.style.height = `${Math.max(4, Math.round(cursor.box.height))}px`;
        } else {
          boxEl.style.display = 'none';
        }
      }

      const cursorEl = overlay.querySelector('[data-pilot-agent-cursor]');
      const rippleEl = overlay.querySelector('[data-pilot-agent-ripple]');
      const rippleInnerEl = overlay.querySelector('[data-pilot-agent-ripple-inner]');
      if (cursorEl) {
        if (cursor && typeof cursor.x === 'number' && typeof cursor.y === 'number') {
          const cx = Math.round(cursor.x);
          const cy = Math.round(cursor.y);
          cursorEl.style.display = 'block';
          cursorEl.style.left = `${cx}px`;
          cursorEl.style.top = `${cy}px`;
          const tagEl = cursorEl.querySelector('[data-pilot-agent-cursor-tag]');
          if (tagEl) {
            const label = String(cursor.status || '').trim();
            tagEl.textContent = label;
            tagEl.style.display = label ? 'inline-block' : 'none';
            const flipX = cx > innerWidth * 0.66;
            const flipY = cy > innerHeight * 0.80;
            tagEl.style.left = flipX ? 'auto' : '18px';
            tagEl.style.right = flipX ? '14px' : 'auto';
            tagEl.style.top = flipY ? 'auto' : '16px';
            tagEl.style.bottom = flipY ? '18px' : 'auto';
          }
          if (rippleEl && cursor.pulse) {
            rippleEl.style.left = `${cx}px`;
            rippleEl.style.top = `${cy}px`;
            rippleEl.style.display = 'block';
            rippleEl.style.animation = 'none';
            void rippleEl.offsetWidth;
            rippleEl.style.animation = 'pilotRipple 460ms cubic-bezier(.16,1,.3,1) forwards';
          }
          if (rippleInnerEl && cursor.pulse) {
            rippleInnerEl.style.left = `${cx}px`;
            rippleInnerEl.style.top = `${cy}px`;
            rippleInnerEl.style.display = 'block';
            rippleInnerEl.style.animation = 'none';
            void rippleInnerEl.offsetWidth;
            rippleInnerEl.style.animation = 'pilotRippleInner 360ms cubic-bezier(.16,1,.3,1) forwards';
          }
        } else if (cursor === null) {
          // 仅刷新状态条时保留光标当前位置，避免连续步骤间光标反复闪烁消失。
        } else {
          cursorEl.style.display = 'none';
          if (rippleEl) rippleEl.style.display = 'none';
          if (rippleInnerEl) rippleInnerEl.style.display = 'none';
        }
      }
    }, { status, token: session.controlToken, cursor: cursorInfo }).catch(() => {});
  }


  async function showAgentAction(session, page, locator, kind, precomputed = null) {
    const box = precomputed?.box || await locator.boundingBox().catch(() => null);
    if (!box) return null;
    const x = precomputed?.x ?? Math.round(box.x + box.width / 2);
    const y = precomputed?.y ?? Math.round(box.y + box.height / 2);
    const verbs = {
      click: '点击', dblclick: '双击', right_click: '右键', hover: '查看', fill: '填写', type: '输入',
      select: '选择', check: '勾选', uncheck: '取消勾选', scroll: '滚动', drag: '拖拽',
      upload: '选择文件', download: '下载'
    };
    const pulseKinds = new Set(['click', 'dblclick', 'right_click', 'check', 'uncheck', 'drag', 'fill', 'select']);
    const target = precomputed?.label ?? await locator.evaluate(ACTION_LABEL_FN).catch(() => '');
    const status = `${verbs[kind] || '操作'}${target ? `：${String(target).replace(/\s+/g, ' ').trim().slice(0, 48)}` : ''}`;
    await syncControlOverlay(session, page, { x, y, box, status, pulse: pulseKinds.has(kind) });
    return { status, box, x, y };
  }

  return {
    notifyDesktopControl, removeControlOverlay, triggerControlStop, ensureStopBinding,
    moveOverlayCursor, syncControlOverlay, showAgentAction
  };
}

export {
  ACTION_LABEL_FN, CLEAR_REFS_SOURCE, COORDINATE_HEAL_FN, COORDINATE_HIT_FN, DEEP_ELEMENT_FROM_POINT_SOURCE,
  DESCRIBE_HIT_SOURCE, ELEMENT_LABEL_SOURCE, INVALIDATE_REFS_FN, LABEL_TEXT_SOURCE, PAGE_TEXT_FN, REF_IDENTITY_FN,
  TARGET_PROBE_FN, TOP_OCCLUSION_FN, WITH_HIDDEN_OVERLAY_SOURCE
};
