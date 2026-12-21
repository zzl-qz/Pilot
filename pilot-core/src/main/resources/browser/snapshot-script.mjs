// 注入页面执行的 DOM 快照与 Set-of-Marks 视觉感知脚本（从 browser-sidecar 拆出）。
import { SENSITIVE_FIELD_PATTERN_SOURCE } from './sidecar-helpers.mjs';
import { CLEAR_REFS_SOURCE, DEEP_ELEMENT_FROM_POINT_SOURCE, LABEL_TEXT_SOURCE } from './control-overlay.mjs';

// ---- DOM 快照 & Set-of-Marks 视觉感知 ------------------------------------------------------
// 在页面里执行：给可交互元素打上 data-pilot-ref，做轻量遮挡与模态检测，记录视口坐标/指纹/稳定 diff 键，并输出视口优先的高密度大纲。
const SNAPSHOT_SCRIPT = `(limits = {}) => {
  if (limits.skipIfTokenMatches && limits.snapToken && document.documentElement
    && typeof document.documentElement.getAttribute === 'function'
    && document.documentElement.getAttribute('data-pilot-snap-token') === String(limits.snapToken)) {
    return { skipped: true };
  }
  const INTERACTIVE_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'SUMMARY', 'DETAILS', 'OPTION']);
  const INTERACTIVE_ROLES = new Set(['button', 'link', 'checkbox', 'radio', 'tab', 'menuitem', 'switch',
    'textbox', 'combobox', 'option', 'slider', 'searchbox', 'menuitemcheckbox', 'menuitemradio', 'treeitem',
    'listbox', 'spinbutton', 'gridcell', 'row']);
  const SKIP = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'META', 'LINK', 'HEAD', 'PATH']);
  const WRAPPER_TAGS = new Set(['BODY', 'HTML', 'MAIN', 'SECTION', 'ARTICLE', 'FORM', 'UL', 'OL',
    'TABLE', 'TBODY', 'TR', 'HEADER', 'FOOTER', 'NAV', 'ASIDE', 'IFRAME', 'LABEL']);
  const LEAF_INTERACTIVE_ROLES = new Set(['button', 'link', 'tab', 'menuitem', 'option', 'switch', 'checkbox', 'radio', 'menuitemcheckbox', 'menuitemradio']);
  const INTERACTIVE_HOST = 'button,a,label,[role="button"],[role="checkbox"],[role="switch"],[role="radio"],[role="tab"],[role="menuitem"],[role="option"],[role="combobox"],[role="listbox"],[role="spinbutton"],[role="gridcell"],[role="row"]';
  const SENSITIVE_FIELD_RE = new RegExp(${JSON.stringify(SENSITIVE_FIELD_PATTERN_SOURCE)}, 'i');
  ${CLEAR_REFS_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${LABEL_TEXT_SOURCE}
  const docEl = document.documentElement;
  if (limits.snapToken && docEl && typeof docEl.setAttribute === 'function') {
    docEl.setAttribute('data-pilot-snap-token', String(limits.snapToken));
  }
  const vpW = (docEl && Number(docEl.clientWidth) > 0 ? Number(docEl.clientWidth) : Number(globalThis.innerWidth)) || 1280;
  const vpH = (docEl && Number(docEl.clientHeight) > 0 ? Number(docEl.clientHeight) : Number(globalThis.innerHeight)) || 800;
  const scrollX = Math.round(Number(globalThis.scrollX ?? docEl?.scrollLeft ?? 0) || 0);
  const scrollY = Math.round(Number(globalThis.scrollY ?? docEl?.scrollTop ?? 0) || 0);
  const scrollW = Math.round(Number(docEl?.scrollWidth ?? vpW) || vpW);
  const scrollH = Math.round(Number(docEl?.scrollHeight ?? vpH) || vpH);
  const maxScrollY = Math.max(0, scrollH - vpH);
  const scrollPercent = maxScrollY > 0 ? Math.min(100, Math.round((scrollY / maxScrollY) * 100)) : 100;

  const startCounter = Number.isFinite(Number(limits.startCounter)) ? Math.max(0, Math.floor(Number(limits.startCounter))) : 0;
  const baseFrameChain = limits.frameId ? [String(limits.frameId)] : [];
  let counter = startCounter;
  let frameCounter = 0;
  const refFrames = {};
  const refFingerprints = {};
  const marks = [];
  const items = [];
  const itemKeyCounts = new Map();
  const modals = [];
  let inViewInteractive = 0;
  let occludedInteractive = 0;
  let offscreenInteractive = 0;
  let nodes = 0;
  let chars = 0;
  let truncated = false;
  const lines = [];
  const inOverlay = (el) => typeof el.closest === 'function'
    ? Boolean(el.closest('[data-pilot-agent-overlay]') || el.closest('[data-pilot-som-overlay]'))
    : (el.hasAttribute('data-pilot-agent-overlay') || el.hasAttribute('data-pilot-som-overlay'));
  const styleOf = (el) => {
    const win = (el.ownerDocument && el.ownerDocument.defaultView) || globalThis;
    return win && typeof win.getComputedStyle === 'function' ? win.getComputedStyle(el) : getComputedStyle(el);
  };
  // tree：整棵子树都不画。self：自己没有盒子，但子孙可能是固定定位或撑满视口，必须继续往下走。
  const concealment = (el) => {
    if (el.hasAttribute('hidden')) return 'tree';
    const style = styleOf(el);
    if (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0) return 'tree';
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 && rect.height <= 0 && el.tagName !== 'INPUT') return 'self';
    return '';
  };
  const clean = (value, max = 120) => {
    const text = String(value || '').replace(/\\s+/g, ' ').trim();
    return text.length > max ? text.slice(0, max) + '…' : text;
  };
  const isModalElement = (el) => {
    if (!el || typeof el.getAttribute !== 'function') return false;
    const r = (el.getAttribute('role') || '').toLowerCase();
    return el.getAttribute('aria-modal') === 'true'
      || (String(el.tagName || '').toUpperCase() === 'DIALOG' && el.hasAttribute('open'))
      || r === 'dialog'
      || r === 'alertdialog';
  };
  const modalLabelOf = (el) => {
    const aria = el.getAttribute('aria-label');
    if (aria) return clean(aria, 60);
    const labelled = el.getAttribute('aria-labelledby');
    if (labelled) {
      const ownerDoc = el.ownerDocument || document;
      const key = labelled.split(' ')[0];
      const target = ownerDoc && typeof ownerDoc.getElementById === 'function' ? ownerDoc.getElementById(key) : null;
      if (target) return clean(target.textContent, 60);
    }
    if (typeof el.querySelector === 'function') {
      const heading = el.querySelector('h1,h2,h3,h4,[role="heading"]');
      if (heading && heading.textContent) return clean(heading.textContent, 60);
    }
    const text = clean(el.innerText || el.textContent, 48);
    return text || 'dialog';
  };
  const containsDeep = (container, node) => {
    let cur = node;
    while (cur) {
      if (cur === container) return true;
      cur = cur.parentNode || cur.host || null;
    }
    return false;
  };
  const hitBelongs = (target, hit, targetRect, activeModal) => {
    if (!hit) return false;
    if (containsDeep(target, hit)) return true;
    if (activeModal && (hit === activeModal || (containsDeep(activeModal, hit) && containsDeep(hit, target)))) return true;
    if (target.labels && Array.from(target.labels).some((lbl) => containsDeep(lbl, hit))) return true;
    const elHost = typeof target.closest === 'function' ? target.closest(INTERACTIVE_HOST) : null;
    const hitHost = typeof hit.closest === 'function' ? hit.closest(INTERACTIVE_HOST) : null;
    if (elHost && hitHost && elHost === hitHost) return true;
    if (target.tagName === 'INPUT' && (target.type === 'checkbox' || target.type === 'radio') && target.parentElement && containsDeep(target.parentElement, hit)) {
      const hitRect = typeof hit.getBoundingClientRect === 'function' ? hit.getBoundingClientRect() : null;
      if (hitRect && hitRect.width <= Math.max(targetRect.width * 4, 96) && hitRect.height <= Math.max(targetRect.height * 4, 64)) return true;
    }
    return false;
  };
  const isElementOccluded = (el, rect, visLeft, visTop, visRight, visBottom, activeModal) => {
    if (typeof document.elementFromPoint !== 'function') return false;
    const visW = visRight - visLeft;
    const visH = visBottom - visTop;
    if (visW < 4 || visH < 4) return false;
    const cx = visLeft + visW / 2;
    const cy = visTop + visH / 2;
    const insetX = Math.min(4, Math.max(1, visW * 0.2));
    const insetY = Math.min(4, Math.max(1, visH * 0.2));
    const probePoints = [
      [cx, cy],
      [visLeft + insetX, cy],
      [visRight - insetX, cy],
      [cx, visTop + insetY],
      [cx, visBottom - insetY]
    ];
    let sawHit = false;
    for (let i = 0; i < probePoints.length; i += 1) {
      const [px, py] = probePoints[i];
      const hit = deepElementFromPoint(document, px, py, true);
      if (!hit) continue;
      sawHit = true;
      if (hitBelongs(el, hit, rect, activeModal)) return false;
    }
    return sawHit;
  };
  const labelOf = (el) => {
    const aria = el.getAttribute('aria-label');
    if (aria) return clean(aria);
    const labelled = el.getAttribute('aria-labelledby');
    if (labelled) {
      const rootNode = typeof el.getRootNode === 'function' ? el.getRootNode() : (el.ownerDocument || document);
      const ownerDoc = el.ownerDocument || document;
      const key = labelled.split(' ')[0];
      const target = (rootNode && typeof rootNode.getElementById === 'function' ? rootNode.getElementById(key) : null)
        || (ownerDoc && typeof ownerDoc.getElementById === 'function' ? ownerDoc.getElementById(key) : null);
      if (target) {
        const labelledText = clean(extractLabelText(target));
        if (labelledText) return labelledText;
      }
    }
    if (el.labels && el.labels.length) {
      for (let i = 0; i < el.labels.length; i += 1) {
        const lbl = clean(extractLabelText(el.labels[i]));
        if (lbl) return lbl;
      }
    }
    const titleAttr = el.getAttribute('title') || el.getAttribute('data-tooltip') || el.getAttribute('data-original-title');
    if (titleAttr) return clean(titleAttr);
    if (el.tagName === 'INPUT' && ['button', 'submit', 'reset'].includes(el.type)) return clean(el.value);
    if (el.tagName === 'IMG') return clean(el.alt);
    if (el.tagName !== 'SELECT' && el.tagName !== 'TEXTAREA' && el.tagName !== 'INPUT') {
      const text = clean(el.textContent);
      if (text) return text;
    }
    if (typeof el.querySelector === 'function') {
      const svgTitle = el.querySelector('svg title');
      if (svgTitle && svgTitle.textContent) return clean(svgTitle.textContent);
      const nestedAria = el.querySelector('[aria-label]');
      if (nestedAria && nestedAria.getAttribute('aria-label')) return clean(nestedAria.getAttribute('aria-label'));
      const nestedImg = el.querySelector('img[alt]');
      if (nestedImg && nestedImg.alt) return clean(nestedImg.alt);
      const nestedIcon = el.querySelector('[data-icon]');
      if (nestedIcon && nestedIcon.getAttribute('data-icon')) return clean(nestedIcon.getAttribute('data-icon'), 60);
    }
    const ownIcon = el.getAttribute('data-icon');
    if (ownIcon) return clean(ownIcon, 60);
    if (el.placeholder) return clean(el.placeholder);
    const testId = el.getAttribute('data-testid');
    if (testId) return clean(testId, 60);
    return '';
  };
  const nativeInteractive = (el) => INTERACTIVE_TAGS.has(el.tagName)
    || INTERACTIVE_ROLES.has((el.getAttribute('role') || '').toLowerCase())
    || el.hasAttribute('onclick') || (el.isContentEditable && el.getAttribute('contenteditable') !== 'inherit')
    || (el.tabIndex >= 0 && !['BODY', 'HTML', 'IFRAME'].includes(el.tagName));
  const hasInteractiveDescendant = (el, depthLeft) => {
    if (!el || depthLeft <= 0) return false;
    const kids = el.children || [];
    for (let i = 0; i < kids.length; i++) {
      const child = kids[i];
      if (!child) continue;
      if (nativeInteractive(child)) return true;
      if (hasInteractiveDescendant(child, depthLeft - 1)) return true;
    }
    return false;
  };
  const hasVisualChild = (el) => {
    const tagUpper = String(el.tagName || '').toUpperCase();
    if (tagUpper === 'SVG' || tagUpper === 'I') return true;
    if (typeof el.className === 'string' && /\\bicon|anticon|el-icon|lucide/i.test(el.className)) return true;
    if (el.getAttribute('data-icon')) return true;
    if (typeof el.querySelector === 'function') {
      return Boolean(el.querySelector('svg, img, canvas, i[class*="icon" i], span[class*="icon" i], [data-icon]'));
    }
    const kids = el.children || [];
    for (let i = 0; i < kids.length; i++) {
      const t = String(kids[i]?.tagName || '').toUpperCase();
      if (t === 'SVG' || t === 'IMG' || t === 'CANVAS' || t === 'I') return true;
    }
    return false;
  };
  const pointerClickable = (el, rect, hasInteractiveAncestor) => {
    if (hasInteractiveAncestor || WRAPPER_TAGS.has(el.tagName)) return false;
    const style = styleOf(el);
    if (style.cursor !== 'pointer') return false;
    if (rect.width < 8 || rect.height < 8 || rect.width > vpW * 0.92 || rect.height > vpH * 0.65) return false;
    const kids = el.children || [];
    if (kids.length > 6 || hasInteractiveDescendant(el, 2)) return false;
    return Boolean(labelOf(el)) || hasVisualChild(el);
  };
  const sensitiveField = (el) => el.hasAttribute('data-sensitive') || el.type === 'hidden'
    || SENSITIVE_FIELD_RE.test([el.type, el.autocomplete, el.name, el.id].join(' '));
  const attrs = (el) => {
    const out = [];
    const tag = el.tagName.toLowerCase();
    if (tag === 'a' && el.getAttribute('href')) out.push('href=' + clean(el.getAttribute('href'), 80));
    if (tag === 'input') {
      out.push('type=' + (el.type || 'text'));
      if (el.type === 'checkbox' || el.type === 'radio') out.push(el.checked ? 'checked' : 'unchecked');
      else if (el.type === 'file') out.push('files=' + (el.files ? el.files.length : 0));
      else if (sensitiveField(el) && el.value) out.push('value=[已遮挡]');
      else if (el.value) out.push('value=' + JSON.stringify(clean(el.value, 60)));
      if (el.placeholder) out.push('placeholder=' + JSON.stringify(clean(el.placeholder, 60)));
      if (el.accept) out.push('accept=' + clean(el.accept, 40));
      if (el.multiple) out.push('multiple');
    } else if (tag === 'textarea') {
      if (sensitiveField(el) && el.value) out.push('value=[已遮挡]');
      else if (el.value) out.push('value=' + JSON.stringify(clean(el.value, 60)));
      if (el.placeholder) out.push('placeholder=' + JSON.stringify(clean(el.placeholder, 60)));
    } else if (tag === 'select') {
      const chosen = el.selectedOptions && el.selectedOptions[0];
      if (chosen) out.push('selected=' + JSON.stringify(clean(chosen.textContent, 40)));
      out.push('options=' + JSON.stringify(Array.from(el.options).slice(0, 12).map((o) => clean(o.textContent, 30))));
    } else if (el.isContentEditable) {
      const preview = clean(el.textContent, 60);
      if (preview) out.push('value=' + JSON.stringify(preview));
      const ph = el.getAttribute('placeholder') || el.getAttribute('data-placeholder') || el.getAttribute('aria-placeholder');
      if (ph) out.push('placeholder=' + JSON.stringify(clean(ph, 60)));
    }
    if (el.disabled) out.push('disabled');
    if (el.readOnly || el.getAttribute('aria-readonly') === 'true') out.push('readonly');
    if (el.required || el.getAttribute('aria-required') === 'true') out.push('required');
    if (el.getAttribute('aria-checked')) out.push('aria-checked=' + el.getAttribute('aria-checked'));
    if (el.getAttribute('aria-invalid') === 'true') out.push('invalid');
    if (el.getAttribute('aria-expanded')) out.push('expanded=' + el.getAttribute('aria-expanded'));
    if (el.getAttribute('aria-pressed')) out.push('pressed=' + el.getAttribute('aria-pressed'));
    if (el.getAttribute('aria-selected')) out.push('selected=' + el.getAttribute('aria-selected'));
    if (el.id) out.push('id=' + clean(el.id, 40));
    return out;
  };
  const push = (depth, text) => {
    if (truncated) return;
    if (nodes >= limits.nodes || chars + text.length > limits.chars) {
      truncated = true;
      lines.push('… 快照已截断，可用 selector / targetText 精确操作或先 scroll 到目标区域');
      return;
    }
    nodes += 1;
    chars += text.length + 1;
    lines.push('  '.repeat(Math.min(depth, 12)) + text);
  };
  const categoryOf = (tag, role, isPointer) => {
    if (tag === 'input' || tag === 'textarea' || tag === 'select' || role === 'textbox' || role === 'combobox'
      || role === 'searchbox' || role === 'checkbox' || role === 'switch' || role === 'spinbutton') return 'input';
    if (isPointer) return 'pointer';
    return 'action';
  };
  const recordItem = (tag, role, isPointer, name, el, frameChain, rawLine) => {
    const frameKey = frameChain.join('>');
    const baseKey = [
      role || (isPointer ? 'clickable' : ''),
      tag,
      name,
      el.id ? String(el.id) : '',
      el.getAttribute('name') || (el.name ? String(el.name) : ''),
      el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || ''),
      frameKey
    ].join('|');
    const seenCount = (itemKeyCounts.get(baseKey) || 0) + 1;
    itemKeyCounts.set(baseKey, seenCount);
    const key = seenCount === 1 ? baseKey : baseKey + '#' + seenCount;
    const comparable = rawLine.replace(/ \\[ref=e\\d+\\]/, '').replace(/ @\\(-?\\d+,-?\\d+\\)/, '');
    items.push({ key, line: rawLine, comparable });
  };
  const hideOverlaysForHitTest = () => {
    if (typeof document.elementFromPoint !== 'function') return () => {};
    const raw = typeof document.querySelectorAll === 'function'
      ? Array.from(document.querySelectorAll('[data-pilot-agent-overlay], [data-pilot-som-overlay]'))
      : [];
    const overlays = raw.filter((node) => node && typeof node.hasAttribute === 'function'
      && (node.hasAttribute('data-pilot-agent-overlay') || node.hasAttribute('data-pilot-som-overlay')));
    const saved = overlays.map((node) => [node, node.style?.visibility, node.style?.pointerEvents]);
    for (const node of overlays) {
      if (node.style) {
        node.style.visibility = 'hidden';
        node.style.pointerEvents = 'none';
      }
    }
    return () => {
      for (const [node, prevVis, prevPtr] of saved) {
        if (node.style) {
          node.style.visibility = prevVis;
          node.style.pointerEvents = prevPtr;
        }
      }
    };
  };
  const buildRefFingerprint = (el, tag, role, name, cx, cy) => {
    let inferredRole = role;
    if (!inferredRole) {
      if (tag === 'button') inferredRole = 'button';
      else if (tag === 'a') inferredRole = 'link';
    }
    return {
      tag,
      role: inferredRole || '',
      label: name,
      id: el.id ? String(el.id) : '',
      testId: el.getAttribute('data-testid') || '',
      name: el.getAttribute('name') || (el.name ? String(el.name) : ''),
      type: el.type ? String(el.type).toLowerCase() : (el.getAttribute('type') || '').toLowerCase(),
      placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || ''),
      cx,
      cy
    };
  };
  const walk = (el, depth, frameChain = [], frameOffset = { x: 0, y: 0 }, hasInteractiveAncestor = false, clip = null, activeModal = null) => {
    if (!el || truncated || SKIP.has(el.tagName.toUpperCase())) return;
    if (inOverlay(el)) return;
    const hide = concealment(el);
    if (hide === 'tree') return;
    const tag = el.tagName.toLowerCase();
    const role = (el.getAttribute('role') || '').toLowerCase();
    const rect = el.getBoundingClientRect();
    const hasCoords = Number.isFinite(rect.left) && Number.isFinite(rect.top) && rect.width > 0 && rect.height > 0;
    const gx = hasCoords ? rect.left + frameOffset.x : 0;
    const gy = hasCoords ? rect.top + frameOffset.y : 0;
    let nextModal = activeModal;
    if (hide !== 'self' && isModalElement(el) && rect.width > 0 && rect.height > 0) {
      const modalVisible = !hasCoords || (gx < vpW && gy < vpH && gx + rect.width > 0 && gy + rect.height > 0);
      if (modalVisible) {
        nextModal = el;
        const mLabel = modalLabelOf(el);
        if (mLabel && !modals.includes(mLabel)) modals.push(mLabel);
      }
    }
    let nextClip = clip;
    if (hasCoords && tag !== 'body' && tag !== 'html') {
      const st = styleOf(el);
      const ox = st.overflowX || st.overflow || '';
      const oy = st.overflowY || st.overflow || '';
      const clipsX = ox === 'hidden' || ox === 'clip' || ox === 'auto' || ox === 'scroll';
      const clipsY = oy === 'hidden' || oy === 'clip' || oy === 'auto' || oy === 'scroll';
      if (clipsX || clipsY) {
        const cur = clip || { left: -Infinity, top: -Infinity, right: Infinity, bottom: Infinity };
        nextClip = {
          left: clipsX ? Math.max(cur.left, gx) : cur.left,
          top: clipsY ? Math.max(cur.top, gy) : cur.top,
          right: clipsX ? Math.min(cur.right, gx + rect.width) : cur.right,
          bottom: clipsY ? Math.min(cur.bottom, gy + rect.height) : cur.bottom
        };
      }
    }
    if (tag === 'iframe') {
      if (el.hasAttribute('data-sensitive')) {
        push(depth, '- iframe（敏感内容已隐藏）');
        return;
      }
      let childDoc = null;
      try { childDoc = el.contentDocument || null; } catch { childDoc = null; }
      if (childDoc && childDoc.body) {
        if (limits.snapToken && childDoc.documentElement && typeof childDoc.documentElement.setAttribute === 'function') {
          childDoc.documentElement.setAttribute('data-pilot-snap-token', String(limits.snapToken));
        }
        frameCounter += 1;
        const fid = 'f' + frameCounter;
        el.setAttribute('data-pilot-frame', fid);
        const frameLabel = el.getAttribute('title') || el.getAttribute('name') || clean(el.getAttribute('src'), 60);
        push(depth, '- iframe' + (frameLabel ? ' ' + JSON.stringify(frameLabel) : '') + ' [frame=' + fid + ']');
        const nextOffset = {
          x: frameOffset.x + (Number.isFinite(rect.left) ? rect.left : 0),
          y: frameOffset.y + (Number.isFinite(rect.top) ? rect.top : 0)
        };
        const iframeClip = hasCoords ? {
          left: Math.max(clip ? clip.left : 0, gx),
          top: Math.max(clip ? clip.top : 0, gy),
          right: Math.min(clip ? clip.right : vpW, gx + rect.width),
          bottom: Math.min(clip ? clip.bottom : vpH, gy + rect.height)
        } : clip;
        walk(childDoc.body, depth + 1, [...frameChain, fid], nextOffset, false, iframeClip, nextModal);
      } else {
        const blockedTitle = el.getAttribute('title');
        push(depth, '- iframe（跨域或未加载，内容不在快照内）' + (blockedTitle ? ' ' + JSON.stringify(clean(blockedTitle)) : ''));
      }
      return;
    }
    const isNative = hide !== 'self' && nativeInteractive(el);
    const isPointer = !isNative && hide !== 'self' && pointerClickable(el, rect, hasInteractiveAncestor);
    if (tag === 'svg' && !isNative && !isPointer) return;
    if (isNative || isPointer) {
      let visLeft = gx;
      let visTop = gy;
      let visRight = gx + rect.width;
      let visBottom = gy + rect.height;
      if (hasCoords) {
        visLeft = Math.max(0, clip ? Math.max(clip.left, visLeft) : visLeft);
        visTop = Math.max(0, clip ? Math.max(clip.top, visTop) : visTop);
        visRight = Math.min(vpW, clip ? Math.min(clip.right, visRight) : visRight);
        visBottom = Math.min(vpH, clip ? Math.min(clip.bottom, visBottom) : visBottom);
      }
      const visW = visRight - visLeft;
      const visH = visBottom - visTop;
      const inView = hasCoords ? (visW >= 4 && visH >= 4) : true;
      const occluded = Boolean(hasCoords && inView && isElementOccluded(el, rect, visLeft, visTop, visRight, visBottom, nextModal));
      if (inView && !occluded) inViewInteractive += 1;
      else if (inView && occluded) occludedInteractive += 1;
      else offscreenInteractive += 1;

      counter += 1;
      const ref = 'e' + counter;
      el.setAttribute('data-pilot-ref', ref);
      if (frameChain.length) refFrames[ref] = frameChain.slice();
      const name = labelOf(el);
      const kind = role || (isPointer ? 'clickable' : tag);
      const cx = hasCoords ? Math.round(visLeft + visW / 2) : null;
      const cy = hasCoords ? Math.round(visTop + visH / 2) : null;
      refFingerprints[ref] = buildRefFingerprint(el, tag, role, name, cx, cy);
      if (hasCoords && inView && !occluded && marks.length < 80) {
        marks.push({
          ref,
          kind,
          label: name.slice(0, 32),
          category: categoryOf(tag, role, isPointer),
          x: Math.round(visLeft),
          y: Math.round(visTop),
          width: Math.round(visW),
          height: Math.round(visH),
          cx,
          cy
        });
      }
      if (!limits.viewportOnly || inView) {
        const coordHint = hasCoords
          ? (inView ? ' @(' + cx + ',' + cy + ')' : ' [offscreen]')
          : '';
        const occludedHint = occluded ? ' [occluded]' : '';
        const attrList = attrs(el);
        const rawLine = '- ' + kind + (name ? ' ' + JSON.stringify(name) : '') + ' [ref=' + ref + ']' + coordHint
          + occludedHint + (attrList.length ? ' ' + attrList.join(' ') : '');
        push(depth, rawLine);
        recordItem(tag, role, isPointer, name, el, frameChain, rawLine);
      }
      if (tag === 'select' || tag === 'option' || tag === 'textarea' || tag === 'input' || tag === 'svg') return;
      const isLeafControl = isPointer || tag === 'button' || tag === 'a'
        || LEAF_INTERACTIVE_ROLES.has(role) || el.hasAttribute('onclick');
      const hasShadow = Boolean(el.shadowRoot && el.shadowRoot.children && el.shadowRoot.children.length);
      if (isLeafControl && !hasShadow && !hasInteractiveDescendant(el, 3)) return;
      if (hasShadow) {
        for (const child of el.shadowRoot.children) walk(child, depth + 1, frameChain, frameOffset, true, nextClip, nextModal);
      }
      for (const child of el.children) walk(child, depth + 1, frameChain, frameOffset, true, nextClip, nextModal);
      return;
    }
    if (tag === 'img') {
      if (!limits.viewportOnly || !Number.isFinite(rect.top) || (rect.top + frameOffset.y < vpH && rect.top + frameOffset.y + rect.height > 0)) {
        push(depth, '- img ' + JSON.stringify(clean(el.alt || el.getAttribute('src'), 80)));
      }
      return;
    }
    if (tag === 'canvas' || tag === 'video' || tag === 'audio') {
      const boxHint = hasCoords ? ' @(' + Math.round(gx) + ',' + Math.round(gy) + ' ' + Math.round(rect.width) + 'x' + Math.round(rect.height) + ')' : '';
      push(depth, '- ' + tag + boxHint);
      return;
    }
    const heading = /^h[1-6]$/.test(tag);
    let own = '';
    for (const node of el.childNodes) {
      if (node.nodeType === 3) own += ' ' + node.textContent;
    }
    own = clean(own, 200);
    const inViewText = !limits.viewportOnly || !Number.isFinite(rect.top) || (rect.top + frameOffset.y < vpH && rect.top + frameOffset.y + rect.height > 0);
    if (heading && inViewText) {
      push(depth, '- ' + tag + ' ' + JSON.stringify(clean(el.textContent, 160)));
    } else if (own && inViewText) {
      push(depth, '- text ' + JSON.stringify(own));
    }
    const nestedDepth = (own || heading || ['UL', 'OL', 'TABLE', 'FORM', 'NAV', 'MAIN', 'SECTION', 'ASIDE', 'DIALOG'].includes(el.tagName)) ? depth + 1 : depth;
    if (el.shadowRoot && el.shadowRoot.children) {
      for (const child of el.shadowRoot.children) walk(child, nestedDepth, frameChain, frameOffset, hasInteractiveAncestor, nextClip, nextModal);
    }
    for (const child of el.children) walk(child, nestedDepth, frameChain, frameOffset, hasInteractiveAncestor, nextClip, nextModal);
  };
  const restoreOverlays = hideOverlaysForHitTest();
  try {
    walk(document.body, 0, baseFrameChain, { x: 0, y: 0 }, false, null, null);
  } finally {
    restoreOverlays();
  }
  if (counter === startCounter && !limits.frameId && document.body) {
    const controls = [];
    const seen = new Set();
    for (const el of document.querySelectorAll('button, a[href], input, textarea, select, summary, [role="button"], [role="textbox"], [role="link"], [contenteditable="true"]')) {
      if (!seen.has(el)) { seen.add(el); controls.push(el); }
    }
    const scanShadow = (node) => {
      if (!node || inOverlay(node)) return;
      if (node.shadowRoot && node.shadowRoot.children) {
        for (const child of node.shadowRoot.children) {
          if (nativeInteractive(child) && !seen.has(child)) { seen.add(child); controls.push(child); }
          scanShadow(child);
        }
      }
      if (node.children) {
        for (const child of node.children) scanShadow(child);
      }
    };
    scanShadow(document.body);
    for (const el of controls) {
      if (truncated || inOverlay(el) || concealment(el) === 'tree') continue;
      const rect = el.getBoundingClientRect();
      if (rect.width <= 0 && rect.height <= 0) continue;
      counter += 1;
      inViewInteractive += 1;
      const ref = 'e' + counter;
      el.setAttribute('data-pilot-ref', ref);
      const name = labelOf(el);
      const tag = el.tagName.toLowerCase();
      const role = (el.getAttribute('role') || '').toLowerCase();
      refFingerprints[ref] = buildRefFingerprint(
        el, tag, role, name,
        Number.isFinite(rect.left) ? Math.round(rect.left + rect.width / 2) : null,
        Number.isFinite(rect.top) ? Math.round(rect.top + rect.height / 2) : null
      );
      const rawLine = '- ' + (role || tag) + (name ? ' ' + JSON.stringify(name) : '') + ' [ref=' + ref + ']';
      push(0, rawLine);
      recordItem(tag, role, false, name, el, baseFrameChain, rawLine);
    }
  }
  const interactiveCount = counter - startCounter;
  const bodyText = document.body ? String(document.body.innerText || '') : '';
  const freshTask = bodyText.includes('从一个任务开始') || bodyText.includes('尚未选择工作区');
  return {
    title: document.title,
    url: location.href,
    lines,
    interactive: interactiveCount,
    nextCounter: counter,
    inViewInteractive,
    occludedInteractive,
    offscreenInteractive,
    modals,
    items,
    marks,
    scroll: { x: scrollX, y: scrollY, width: scrollW, height: scrollH, viewportWidth: vpW, viewportHeight: vpH, percent: scrollPercent },
    truncated,
    empty: interactiveCount === 0,
    freshTask,
    refFrames,
    refFingerprints
  };
}`;

export { SNAPSHOT_SCRIPT };
