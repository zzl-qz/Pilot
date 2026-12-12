// DOM 几何布局审计与运行时错误汇总（从 browser-sidecar 拆出的纯函数模块）。
import { sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';
import { scopedDiagnosticEntries } from './sidecar-helpers.mjs';

// ---- DOM 几何布局审计 ----------------------------------------------------------------------
// 零外部依赖、零 DOM 写入的 O(N) 页面几何巡检（纯函数自包含，可直接传给 page.evaluate 与单测）。
function auditPageLayout(options = {}) {
  const maxNodes = Number.isFinite(options?.maxNodes) ? Math.max(10, Math.floor(options.maxNodes)) : 2500;
  const maxPerCategory = Number.isFinite(options?.maxPerCategory) ? Math.max(1, Math.floor(options.maxPerCategory)) : 5;
  const maxOverlapCandidates = 300;
  const maxPairChecks = 4000;

  const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'META', 'LINK', 'HEAD', 'TITLE', 'BASE']);
  const FORM_CONTROLS = new Set(['INPUT', 'TEXTAREA', 'SELECT', 'OPTION']);
  const INTERACTIVE_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'SUMMARY', 'LABEL']);
  const INTERACTIVE_ROLES = new Set(['button', 'link', 'checkbox', 'radio', 'tab', 'menuitem', 'switch',
    'textbox', 'combobox', 'slider', 'searchbox']);
  const FLOATING_ROLES = new Set(['dialog', 'alertdialog', 'menu', 'listbox', 'tooltip']);
  const MAIN_TAGS = new Set(['MAIN', 'ARTICLE']);
  const WHITE = { r: 255, g: 255, b: 255, a: 1 };
  const MEANINGFUL_TEXT_RE = /[A-Za-z0-9\u4e00-\u9fff]/;

  const docEl = document.documentElement;
  const body = document.body;
  const viewportW = docEl && Number.isFinite(docEl.clientWidth) && docEl.clientWidth > 0
    ? docEl.clientWidth : (Number(globalThis.innerWidth) || 0);
  const viewportH = docEl && Number.isFinite(docEl.clientHeight) && docEl.clientHeight > 0
    ? docEl.clientHeight : (Number(globalThis.innerHeight) || 0);
  const docScrollW = docEl && Number.isFinite(docEl.scrollWidth) ? docEl.scrollWidth : viewportW;
  const docScrollH = docEl && Number.isFinite(docEl.scrollHeight) ? docEl.scrollHeight : viewportH;
  const pageOverflowsX = viewportW > 0 && docScrollW > viewportW + 2;

  const clean = (value, max = 60) => {
    const text = String(value || '').replace(/\s+/g, ' ').trim();
    return text.length > max ? text.slice(0, max) + '…' : text;
  };
  const roundRect = (rect) => [Math.round(rect.left), Math.round(rect.top), Math.round(rect.width), Math.round(rect.height)];
  const readRect = (el) => {
    const r = el.getBoundingClientRect();
    const left = Number(r.left ?? r.x ?? 0);
    const top = Number(r.top ?? r.y ?? 0);
    const width = Number(r.width ?? 0);
    const height = Number(r.height ?? 0);
    const right = Number.isFinite(r.right) ? r.right : left + width;
    const bottom = Number.isFinite(r.bottom) ? r.bottom : top + height;
    return { left, top, right, bottom, width, height };
  };
  const describeTarget = (el) => {
    const tag = String(el.tagName || 'div').toLowerCase();
    const id = el.id ? `#${String(el.id).slice(0, 28)}` : '';
    const rawCls = typeof el.className === 'string' ? el.className : (el.className?.baseVal || '');
    const classes = rawCls.trim().split(/\s+/).filter(Boolean).slice(0, 2)
      .map((name) => `.${name.slice(0, 24)}`).join('');
    const ref = typeof el.getAttribute === 'function' ? el.getAttribute('data-pilot-ref') : null;
    const base = `${tag}${id}${classes}`;
    return (ref ? `${base} [ref=${ref}]` : base).slice(0, 96);
  };
  const directTextOf = (el) => {
    const nodes = el.childNodes;
    if (!nodes || !nodes.length) return '';
    let out = '';
    for (let i = 0; i < nodes.length; i++) {
      const child = nodes[i];
      if (child && child.nodeType === 3 && child.nodeValue) {
        const piece = child.nodeValue.trim();
        if (piece) {
          out = out ? `${out} ${piece}` : piece;
          if (out.length >= 100) break;
        }
      }
    }
    return out;
  };
  const parseRgba = (raw) => {
    if (!raw || typeof raw !== 'string') return null;
    const text = raw.trim().toLowerCase();
    if (text === 'transparent') return { r: 0, g: 0, b: 0, a: 0 };
    const match = text.match(/^rgba?\(\s*([0-9.]+)\s*[,\s]\s*([0-9.]+)\s*[,\s]\s*([0-9.]+)(?:\s*[,/]\s*([0-9.]+%?))?\s*\)$/);
    if (!match) return null;
    const r = Math.min(255, Math.max(0, Number(match[1])));
    const g = Math.min(255, Math.max(0, Number(match[2])));
    const b = Math.min(255, Math.max(0, Number(match[3])));
    let a = 1;
    if (match[4] !== undefined) {
      a = match[4].endsWith('%') ? Number(match[4].slice(0, -1)) / 100 : Number(match[4]);
    }
    if (!Number.isFinite(r) || !Number.isFinite(g) || !Number.isFinite(b) || !Number.isFinite(a)) return null;
    return { r, g, b, a: Math.min(1, Math.max(0, a)) };
  };
  const blendOver = (fg, bg) => {
    const a = fg.a + bg.a * (1 - fg.a);
    if (a <= 0) return { r: 0, g: 0, b: 0, a: 0 };
    return {
      r: (fg.r * fg.a + bg.r * bg.a * (1 - fg.a)) / a,
      g: (fg.g * fg.a + bg.g * bg.a * (1 - fg.a)) / a,
      b: (fg.b * fg.a + bg.b * bg.a * (1 - fg.a)) / a,
      a
    };
  };
  const luminance = ({ r, g, b }) => {
    const lin = (channel) => {
      const s = channel / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    };
    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
  };
  const contrastRatio = (fg, bg) => {
    const effectiveFg = fg.a < 1 ? blendOver(fg, bg) : fg;
    const l1 = luminance(effectiveFg);
    const l2 = luminance(bg);
    return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
  };
  const formatRgb = ({ r, g, b }) => `rgb(${Math.round(r)},${Math.round(g)},${Math.round(b)})`;
  const isSrOnly = (style, rect) => {
    const pos = style.position;
    if (pos !== 'absolute' && pos !== 'fixed') return false;
    const clipped = style.overflow === 'hidden' || style.overflow === 'clip'
      || ((style.overflowX === 'hidden' || style.overflowX === 'clip')
        && (style.overflowY === 'hidden' || style.overflowY === 'clip'));
    if (!clipped) return false;
    if (rect.width <= 2 && rect.height <= 2) return true;
    const clip = String(style.clip || '').replace(/\s+/g, '');
    const clipPath = String(style.clipPath || '').replace(/\s+/g, '');
    return clip === 'rect(0px,0px,0px,0px)' || clip === 'rect(0,0,0,0)' || clipPath.includes('inset(50%)');
  };
  const hasNegativeMargin = (style) => (parseFloat(style.marginTop) || 0) < -0.5
    || (parseFloat(style.marginRight) || 0) < -0.5
    || (parseFloat(style.marginBottom) || 0) < -0.5
    || (parseFloat(style.marginLeft) || 0) < -0.5;
  const lineClampOf = (style) => {
    const raw = style.webkitLineClamp || (typeof style.getPropertyValue === 'function' ? style.getPropertyValue('-webkit-line-clamp') : '');
    const parsed = Number(raw);
    return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
  };
  const styleProp = (style, prop) => String(style[prop] ?? '');
  const styleEffects = (style) => {
    const bgImg = styleProp(style, 'backgroundImage');
    const hasBgImg = Boolean(bgImg && bgImg !== 'none');
    const mix = styleProp(style, 'mixBlendMode');
    const hasMix = Boolean(mix && mix !== 'normal');
    const filter = styleProp(style, 'filter');
    const hasFilter = Boolean(filter && filter !== 'none');
    const backdrop = styleProp(style, 'backdropFilter') || styleProp(style, 'webkitBackdropFilter');
    const hasBackdrop = Boolean(backdrop && backdrop !== 'none');
    const op = style.opacity === '' || style.opacity === undefined ? 1 : Number(style.opacity);
    const hasSemiOpacity = Number.isFinite(op) && op < 0.99;
    return { hasBgImg, hasBackdrop, hasEffect: hasMix || hasFilter || hasSemiOpacity, opacity: op };
  };

  let rootBg = WHITE;
  let rootBgUncertain = false;
  let rootEffectUncertain = false;
  if (docEl) {
    const rootStyle = getComputedStyle(docEl);
    const eff = styleEffects(rootStyle);
    const parsed = parseRgba(rootStyle.backgroundColor);
    if (eff.hasEffect) rootEffectUncertain = true;
    if (eff.hasBgImg || eff.hasBackdrop) {
      rootBgUncertain = true;
    } else if (parsed === null && rootStyle.backgroundColor) {
      rootBgUncertain = true;
    } else if (parsed && parsed.a > 0) {
      rootBg = blendOver(parsed, rootBg);
    }
  }

  let scannedNodes = 0;
  let truncated = false;
  let timer = 0;
  const overflowCandidates = [];
  const clippedTexts = [];
  const overlapCandidates = [];
  const brokenImages = [];
  const zeroContainers = [];
  const lowContrasts = [];

  const visit = (el, parentEl, state) => {
    if (!el || el.nodeType === 3) return 0;
    if (scannedNodes >= maxNodes) {
      truncated = true;
      return 0;
    }
    const tag = String(el.tagName || '').toUpperCase();
    if (!tag || SKIP_TAGS.has(tag)) return 0;
    if (typeof el.hasAttribute === 'function') {
      if (el.hasAttribute('data-pilot-agent-overlay') || el.hasAttribute('data-pilot-som-overlay')
        || el.hasAttribute('hidden') || el.hasAttribute('inert')) return 0;
    }

    const style = getComputedStyle(el);
    if (!style || style.display === 'none') return 0;
    const eff = styleEffects(style);
    if (Number.isFinite(eff.opacity) && eff.opacity <= 0) return 0;

    scannedNodes++;
    const tin = ++timer;
    const rect = readRect(el);
    const srOnly = isSrOnly(style, rect);
    const visHidden = style.visibility === 'hidden' || style.visibility === 'collapse';
    const role = typeof el.getAttribute === 'function' ? String(el.getAttribute('role') || '').toLowerCase() : '';
    const ariaHidden = state.ariaHidden || (typeof el.getAttribute === 'function' && el.getAttribute('aria-hidden') === 'true');
    const inFloating = state.inFloating || style.position === 'fixed' || style.position === 'sticky'
      || FLOATING_ROLES.has(role) || (typeof el.getAttribute === 'function' && el.getAttribute('aria-modal') === 'true');
    const disabled = state.disabled || Boolean(el.disabled)
      || (typeof el.getAttribute === 'function' && el.getAttribute('aria-disabled') === 'true');

    // 合成当前节点有效背景，O(1) 沿 DFS 向下传递，避免向上回溯祖先链。
    let nextBg = state.bg;
    let nextBgUncertain = state.bgUncertain;
    const nextEffectUncertain = state.effectUncertain || eff.hasEffect;
    const parsedBg = parseRgba(style.backgroundColor);
    if (eff.hasBgImg || eff.hasBackdrop) {
      nextBgUncertain = true;
    } else if (parsedBg === null && style.backgroundColor) {
      nextBgUncertain = true;
    } else if (parsedBg && parsedBg.a >= 0.999) {
      nextBg = parsedBg;
      nextBgUncertain = false;
    } else if (parsedBg && parsedBg.a > 0) {
      nextBg = blendOver(parsedBg, state.bg);
    }

    const isVisible = !visHidden && !srOnly;
    const isInteractive = INTERACTIVE_TAGS.has(tag) || INTERACTIVE_ROLES.has(role)
      || (typeof el.hasAttribute === 'function' && el.hasAttribute('onclick'))
      || (Number(el.tabIndex) >= 0 && tag !== 'BODY' && tag !== 'HTML' && tag !== 'IFRAME');
    const directText = directTextOf(el);
    const children = el.children || [];

    // 1) 水平滚动溢出归因（忽略 position:fixed 与已被非 body/html 祖先水平裁切的子树）
    let selfOverflowPx = 0;
    if (pageOverflowsX && tag !== 'BODY' && tag !== 'HTML' && !srOnly && style.position !== 'fixed'
      && state.clipRight > viewportW + 2 && rect.width > 0 && rect.height > 0 && rect.right > viewportW + 2) {
      selfOverflowPx = Math.round(rect.right - viewportW);
    }

    // 2) 可见文本截断 / 溢出（排除刻意单行 ellipsis、多行 line-clamp 与可滚动容器）
    if (isVisible && !ariaHidden && tag !== 'BODY' && tag !== 'HTML' && !FORM_CONTROLS.has(tag)) {
      const leafText = directText || (children.length === 0 ? clean(el.textContent, 80) : '');
      if (leafText) {
        const ox = style.overflowX || style.overflow || 'visible';
        const oy = style.overflowY || style.overflow || 'visible';
        const hidesX = ox === 'hidden' || ox === 'clip';
        const hidesY = oy === 'hidden' || oy === 'clip';
        if (hidesX || hidesY) {
          const clientW = Number(el.clientWidth) || 0;
          const clientH = Number(el.clientHeight) || 0;
          if (clientW >= 12 && clientH >= 10) {
            const scrollW = Number(el.scrollWidth) || 0;
            const scrollH = Number(el.scrollHeight) || 0;
            const intentionalEllipsis = style.textOverflow === 'ellipsis'
              && (style.whiteSpace === 'nowrap' || style.whiteSpace === 'pre');
            const intentionalClamp = style.display === '-webkit-box' && lineClampOf(style) > 0;
            const clipX = hidesX && !intentionalEllipsis && scrollW > clientW + 3;
            const clipY = hidesY && !intentionalClamp && scrollH > clientH + 3;
            if (clipX || clipY) {
              let axis = 'y';
              if (clipX && clipY) axis = 'xy';
              else if (clipX) axis = 'x';
              clippedTexts.push({
                target: describeTarget(el),
                text: clean(leafText, 60),
                axis,
                overflowPx: Math.round(Math.max(clipX ? scrollW - clientW : 0, clipY ? scrollH - clientH : 0)),
                scroll: [Math.round(scrollW), Math.round(scrollH)],
                client: [Math.round(clientW), Math.round(clientH)]
              });
            }
          }
        }
      }
    }

    // 3) 断链图片检测（排除 1x1/2x2 tracking pixel 与内联 SVG 占位，但不漏掉 0x0 断链图）
    if (tag === 'IMG' && isVisible && !ariaHidden) {
      const rawSrc = String(el.currentSrc || (typeof el.getAttribute === 'function' ? (el.getAttribute('src') || el.getAttribute('srcset')) : '') || '').trim();
      const trackingPixel = rect.width > 0 && rect.width <= 2 && rect.height > 0 && rect.height <= 2;
      if (el.complete === true && Number(el.naturalWidth) === 0 && rawSrc && !rawSrc.startsWith('data:image/svg+xml') && !trackingPixel) {
        brokenImages.push({
          target: describeTarget(el),
          src: rawSrc.slice(0, 200),
          rect: roundRect(rect)
        });
      }
    }

    // 4) 零尺寸可见主容器检测（仅检查语义主容器，排除 display:contents）
    const isMainContainer = MAIN_TAGS.has(tag) || role === 'main'
      || (typeof el.hasAttribute === 'function' && el.hasAttribute('data-testid'));
    if (isMainContainer && isVisible && !ariaHidden && style.display !== 'contents') {
      const hasContent = children.length > 0 || clean(el.textContent, 16).length > 0;
      if ((rect.width <= 0 || rect.height <= 0) && (tag === 'MAIN' || role === 'main' || hasContent)) {
        zeroContainers.push({
          target: describeTarget(el),
          rect: roundRect(rect)
        });
      }
    }

    // 5) 明显低对比度文本检测（不确定背景 / 禁用控件 / 装饰符直接跳过，宁缺毋滥）
    if (isVisible && !ariaHidden && !disabled && !FORM_CONTROLS.has(tag)
      && directText && MEANINGFUL_TEXT_RE.test(directText)
      && rect.width >= 4 && rect.height >= 4 && !nextBgUncertain && !nextEffectUncertain) {
      const fg = parseRgba(style.color);
      if (fg && fg.a > 0.01) {
        const ratio = contrastRatio(fg, nextBg);
        const fontSize = parseFloat(style.fontSize) || 16;
        const fwRaw = String(style.fontWeight || '400').toLowerCase();
        const fontWeight = fwRaw === 'bold' || fwRaw === 'bolder' ? 700 : (parseFloat(fwRaw) || 400);
        const isLarge = fontSize >= 24 || (fontSize >= 18.66 && fontWeight >= 700);
        const minRatio = isLarge ? 3.0 : 4.5;
        if (ratio < minRatio - 0.1) {
          lowContrasts.push({
            target: describeTarget(el),
            text: clean(directText, 50),
            ratio: Number(ratio.toFixed(2)),
            min: minRatio,
            fg: formatRgb(fg.a < 1 ? blendOver(fg, nextBg) : fg),
            bg: formatRgb(nextBg)
          });
        }
      }
    }

    // 6) 收集重叠候选（叶级交互控件 + 叶级文本/媒体块，排除浮动层与负 margin 刻意叠放）
    let overlapEntry = null;
    if (isVisible && !ariaHidden && !inFloating && tag !== 'BODY' && tag !== 'HTML'
      && style.pointerEvents !== 'none' && !hasNegativeMargin(style)
      && rect.width >= 8 && rect.height >= 8
      && !(viewportW > 0 && viewportH > 0 && rect.width >= viewportW * 0.92 && rect.height >= viewportH * 0.85)
      && overlapCandidates.length < maxOverlapCandidates) {
      const isLeafVisual = (isInteractive && children.length <= 3)
        || (children.length === 0 && (Boolean(directText) || tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS'));
      if (isLeafVisual) {
        overlapEntry = {
          tin,
          tout: 0,
          parentEl,
          target: describeTarget(el),
          rect,
          area: rect.width * rect.height,
          isInteractive
        };
        overlapCandidates.push(overlapEntry);
      }
    }

    // SVG 只检查自身，不钻入内部矢量节点。
    let maxDescendantOverflow = 0;
    if (tag !== 'SVG' && children.length > 0) {
      let nextClipRight = state.clipRight;
      if (tag !== 'BODY' && tag !== 'HTML') {
        const ox = style.overflowX || style.overflow || 'visible';
        if ((ox === 'hidden' || ox === 'clip' || ox === 'auto' || ox === 'scroll') && rect.width >= 0) {
          nextClipRight = Math.min(nextClipRight, rect.right);
        }
      }
      const childState = {
        clipRight: nextClipRight,
        bg: nextBg,
        bgUncertain: nextBgUncertain,
        effectUncertain: nextEffectUncertain,
        ariaHidden,
        inFloating,
        disabled
      };
      for (let i = 0; i < children.length; i++) {
        const childOverflow = visit(children[i], el, childState);
        if (childOverflow > maxDescendantOverflow) maxDescendantOverflow = childOverflow;
        if (truncated) break;
      }
    }

    const tout = ++timer;
    if (overlapEntry) overlapEntry.tout = tout;
    // O(N) 后序去重：仅当没有后代具有同等水平溢出时才上报当前节点，避免祖先链刷屏。
    if (selfOverflowPx > 0 && maxDescendantOverflow < selfOverflowPx - 2) {
      overflowCandidates.push({
        target: describeTarget(el),
        overflowPx: selfOverflowPx,
        rect: roundRect(rect)
      });
    }
    return Math.max(selfOverflowPx, maxDescendantOverflow);
  };

  if (body) {
    visit(body, docEl, {
      clipRight: Infinity,
      bg: rootBg,
      bgUncertain: rootBgUncertain,
      effectUncertain: rootEffectUncertain,
      ariaHidden: false,
      inFloating: false,
      disabled: false
    });
  }

  let horizontalOverflows = [];
  if (pageOverflowsX) {
    overflowCandidates.sort((a, b) => b.overflowPx - a.overflowPx);
    horizontalOverflows = overflowCandidates.slice(0, maxPerCategory);
    if (horizontalOverflows.length === 0) {
      horizontalOverflows.push({
        target: 'documentElement',
        overflowPx: Math.round(docScrollW - viewportW),
        rect: [0, 0, Math.round(docScrollW), Math.round(docScrollH)]
      });
    }
  }

  // Y 轴扫描线检测实质重叠（排除父子嵌套、贴边、小像素抖动；全局比对上限防最坏退化）。
  const overlaps = [];
  overlapCandidates.sort((a, b) => a.rect.top - b.rect.top);
  let pairChecks = 0;
  for (let i = 0; i < overlapCandidates.length && pairChecks < maxPairChecks; i++) {
    const a = overlapCandidates[i];
    for (let j = i + 1; j < overlapCandidates.length && pairChecks < maxPairChecks; j++) {
      const b = overlapCandidates[j];
      if (b.rect.top >= a.rect.bottom - 6) break;
      pairChecks++;
      if ((a.tin < b.tin && a.tout > b.tout) || (b.tin < a.tin && b.tout > a.tout)) continue;
      if (!a.isInteractive && !b.isInteractive && a.parentEl !== b.parentEl) continue;
      const ix = Math.min(a.rect.right, b.rect.right) - Math.max(a.rect.left, b.rect.left);
      if (ix <= 6) continue;
      const iy = Math.min(a.rect.bottom, b.rect.bottom) - Math.max(a.rect.top, b.rect.top);
      if (iy <= 6) continue;
      const overlapArea = ix * iy;
      const minArea = Math.min(a.area, b.area);
      const ratio = minArea > 0 ? overlapArea / minArea : 0;
      if (overlapArea >= 48 && ratio >= 0.15) {
        overlaps.push({
          a: a.target,
          b: b.target,
          overlapPx: [Math.round(ix), Math.round(iy)],
          ratio: Number(ratio.toFixed(2)),
          _area: overlapArea
        });
      }
    }
  }

  clippedTexts.sort((a, b) => b.overflowPx - a.overflowPx);
  overlaps.sort((a, b) => b._area - a._area);
  lowContrasts.sort((a, b) => a.ratio - b.ratio);

  return {
    scannedNodes,
    truncated,
    viewport: {
      width: Math.round(viewportW),
      height: Math.round(viewportH),
      scrollWidth: Math.round(docScrollW),
      scrollHeight: Math.round(docScrollH)
    },
    totals: {
      overflow: pageOverflowsX ? Math.max(overflowCandidates.length, 1) : 0,
      clippedText: clippedTexts.length,
      overlap: overlaps.length,
      brokenImages: brokenImages.length,
      zeroContainers: zeroContainers.length,
      lowContrast: lowContrasts.length
    },
    issues: {
      overflow: horizontalOverflows,
      clippedText: clippedTexts.slice(0, maxPerCategory).map(({ target, text, axis, scroll, client }) =>
        ({ target, text, axis, scroll, client })),
      overlap: overlaps.slice(0, maxPerCategory).map(({ a, b, overlapPx, ratio }) => ({ a, b, overlapPx, ratio })),
      brokenImages: brokenImages.slice(0, maxPerCategory),
      zeroContainers: zeroContainers.slice(0, maxPerCategory),
      lowContrast: lowContrasts.slice(0, maxPerCategory)
    }
  };
}

function collectRuntimeAudit(current, maxSamples = 3) {
  const consoleEntries = scopedDiagnosticEntries(current, current?.console);
  const networkEntries = scopedDiagnosticEntries(current, current?.network);
  const consoleErrorEntries = consoleEntries.filter((e) => e.type === 'error');
  const pageErrorEntries = consoleEntries.filter((e) => e.type === 'pageerror');
  const failedNetworkEntries = networkEntries.filter((e) => e.failure || (e.status && e.status >= 400));
  const clip = (text) => {
    const clean = sanitizeDiagnosticText(String(text || '').replace(/\s+/g, ' ').trim());
    return clean.length > 120 ? clean.slice(0, 120) + '…' : clean;
  };
  return {
    consoleErrorCount: consoleErrorEntries.length,
    pageErrorCount: pageErrorEntries.length,
    failedRequestCount: failedNetworkEntries.length,
    consoleErrors: consoleErrorEntries.slice(-maxSamples).map((e) => clip(e.text)),
    pageErrors: pageErrorEntries.slice(-maxSamples).map((e) => clip(e.text)),
    failedRequests: failedNetworkEntries.slice(-maxSamples).map((e) =>
      clip(`${e.status || e.failure || 'ERR'} ${e.method || 'GET'} ${sanitizeDiagnosticUrl(e.url || '')}`))
  };
}

function summarizeLayoutAudit(rawAudit, runtime = {}) {
  const totals = rawAudit?.totals || {};
  const rawIssues = rawAudit?.issues || {};
  const counts = {
    overflow: Number(totals.overflow) || 0,
    clippedText: Number(totals.clippedText) || 0,
    overlap: Number(totals.overlap) || 0,
    brokenImages: Number(totals.brokenImages) || 0,
    zeroContainers: Number(totals.zeroContainers) || 0,
    lowContrast: Number(totals.lowContrast) || 0,
    consoleErrors: Number(runtime.consoleErrorCount) || 0,
    pageErrors: Number(runtime.pageErrorCount) || 0,
    failedRequests: Number(runtime.failedRequestCount) || 0
  };
  const pass = !rawAudit?.truncated && Object.values(counts).every((value) => value === 0);
  const issues = {};
  if (rawIssues.overflow?.length) issues.overflow = rawIssues.overflow;
  if (rawIssues.clippedText?.length) {
    issues.clippedText = rawIssues.clippedText.map((item) => ({ ...item, text: sanitizeDiagnosticText(item.text || '') }));
  }
  if (rawIssues.overlap?.length) issues.overlap = rawIssues.overlap;
  if (rawIssues.brokenImages?.length) {
    issues.brokenImages = rawIssues.brokenImages.map((item) => ({
      ...item,
      src: sanitizeDiagnosticUrl(item.src || '').slice(0, 160)
    }));
  }
  if (rawIssues.zeroContainers?.length) issues.zeroContainers = rawIssues.zeroContainers;
  if (rawIssues.lowContrast?.length) {
    issues.lowContrast = rawIssues.lowContrast.map((item) => ({ ...item, text: sanitizeDiagnosticText(item.text || '') }));
  }
  const runtimeIssues = {};
  if (runtime.consoleErrors?.length) runtimeIssues.consoleErrors = runtime.consoleErrors;
  if (runtime.pageErrors?.length) runtimeIssues.pageErrors = runtime.pageErrors;
  if (runtime.failedRequests?.length) runtimeIssues.failedRequests = runtime.failedRequests;
  if (Object.keys(runtimeIssues).length > 0) issues.runtime = runtimeIssues;

  const summary = `pass=${pass} | overflow=${counts.overflow}, clippedText=${counts.clippedText}, overlap=${counts.overlap}, `
    + `brokenImages=${counts.brokenImages}, zeroContainers=${counts.zeroContainers}, lowContrast=${counts.lowContrast} | `
    + `runtime: consoleErr=${counts.consoleErrors}, pageErr=${counts.pageErrors}, failedNet=${counts.failedRequests}`;

  return {
    summary,
    layoutAudit: {
      pass,
      scannedNodes: Number(rawAudit?.scannedNodes) || 0,
      truncated: Boolean(rawAudit?.truncated),
      counts,
      issues
    }
  };
}

export { auditPageLayout, collectRuntimeAudit, summarizeLayoutAudit };
