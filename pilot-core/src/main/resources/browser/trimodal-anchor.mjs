/**
 * Pilot 自研三模态融合索引与确定性重锚定算法（Tri-Modal Fusion Index & Deterministic Re-Anchor）。
 *
 * 解决问题：现代 SPA（React/Vue/飞书/GitHub）局部重渲染或虚拟列表滚动时，传统 DOM ref（e14/@21）频繁失效。
 * 算法核心：
 * 1. 融合 AX 语义（role + accessibleName）、DOM 结构（testId/id/name/landmark/href）与视口几何（IoU + 指数中心距离）打分；
 * 2. 严格确定性 Margin 门禁：仅当 top1 >= 0.80 且与次优候选分差 >= 0.12（或唯一候选）时才自动重锚定，存在歧义绝不乱点；
 * 3. FNV-1a 子树增量哈希与视口折叠提示，压缩多轮观测 Token 并支持 scope="subtree" 按需下钻。
 */

const ROLE_COMPAT_GROUPS = [
  new Set(['button', 'menuitem', 'tab', 'switch']),
  new Set(['textbox', 'searchbox', 'combobox', 'spinbutton']),
  new Set(['checkbox', 'radio', 'menuitemcheckbox', 'menuitemradio']),
  new Set(['link'])
];

export const DEFAULT_REANCHOR_MIN_SCORE = 0.80;
export const DEFAULT_REANCHOR_MIN_MARGIN = 0.12;

export function normalizeText(value) {
  return String(value ?? '').replace(/\s+/g, ' ').trim().toLowerCase();
}

/** 快速 O(|a|+|b|) 字符二元组 Dice-Sørensen 相似度，兼顾中英文与混合 UI 标签。 */
export function textSimilarity(rawA, rawB) {
  const a = normalizeText(rawA);
  const b = normalizeText(rawB);
  if (!a || !b) return 0;
  if (a === b) return 1;
  if (a.length < 2 || b.length < 2) return a.includes(b) || b.includes(a) ? 0.72 : 0;
  if (a.includes(b) || b.includes(a)) {
    const ratio = Math.min(a.length, b.length) / Math.max(a.length, b.length);
    return Math.min(0.95, 0.72 + ratio * 0.23);
  }
  const bigrams = new Map();
  for (let i = 0; i < a.length - 1; i += 1) {
    const key = a.slice(i, i + 2);
    bigrams.set(key, (bigrams.get(key) || 0) + 1);
  }
  let overlap = 0;
  for (let i = 0; i < b.length - 1; i += 1) {
    const key = b.slice(i, i + 2);
    const count = bigrams.get(key) || 0;
    if (count > 0) {
      overlap += 1;
      bigrams.set(key, count - 1);
    }
  }
  return (2 * overlap) / ((a.length - 1) + (b.length - 1));
}

/** 计算语义角色兼容分：完全匹配 1.0，同族兼容 0.65，跨类硬排斥 0。 */
export function roleCompatibility(expectedRole, candidateRole, expectedTag, candidateTag) {
  const er = normalizeText(expectedRole);
  const cr = normalizeText(candidateRole);
  const et = normalizeText(expectedTag);
  const ct = normalizeText(candidateTag);
  if (er && cr) {
    if (er === cr) return 1;
    for (const group of ROLE_COMPAT_GROUPS) {
      if (group.has(er) && group.has(cr)) return 0.65;
    }
    return 0;
  }
  if (et && ct) return et === ct ? 0.85 : 0.25;
  return 0.5;
}

/** 几何空间近邻度：结合中心点指数衰减与框体 IoU，抵抗 Toast/顶部条引起的整体平移。 */
export function spatialSimilarity(expected, candidate, viewport = { width: 1280, height: 800 }) {
  const ex = Number(expected?.cx);
  const ey = Number(expected?.cy);
  const cx = Number(candidate?.cx);
  const cy = Number(candidate?.cy);
  if (!Number.isFinite(ex) || !Number.isFinite(ey) || !Number.isFinite(cx) || !Number.isFinite(cy)) {
    return 0.5;
  }
  const vw = Math.max(320, Number(viewport?.width) || 1280);
  const vh = Math.max(240, Number(viewport?.height) || 800);
  const diag = Math.hypot(vw, vh);
  const dist = Math.hypot(cx - ex, cy - ey);
  const distScore = Math.exp(-(dist / (diag * 0.22)));

  const ew = Number(expected?.w);
  const eh = Number(expected?.h);
  const cw = Number(candidate?.w);
  const ch = Number(candidate?.h);
  if (ew > 0 && eh > 0 && cw > 0 && ch > 0) {
    const ax1 = ex - ew / 2;
    const ay1 = ey - eh / 2;
    const ax2 = ex + ew / 2;
    const ay2 = ey + eh / 2;
    const bx1 = cx - cw / 2;
    const by1 = cy - ch / 2;
    const bx2 = cx + cw / 2;
    const by2 = cy + ch / 2;
    const ix = Math.max(0, Math.min(ax2, bx2) - Math.max(ax1, bx1));
    const iy = Math.max(0, Math.min(ay2, by2) - Math.max(ay1, by1));
    const inter = ix * iy;
    const union = ew * eh + cw * ch - inter;
    const iou = union > 0 ? inter / union : 0;
    return Math.min(1, distScore * 0.65 + iou * 0.35);
  }
  return distScore;
}

function normalizeHrefPath(raw) {
  if (!raw) return '';
  try {
    const u = new URL(String(raw), 'http://local.invalid');
    return `${u.pathname}${u.search}`.toLowerCase();
  } catch {
    return normalizeText(raw);
  }
}

/**
 * 三模态加权相似度评分（0..1）：
 * - 角色/标签语义兼容性（硬门槛：明确跨角色直接判 0）
 * - 可访问名称/占位符文本相似度
 * - 结构稳定锚点（data-testid / id / name / landmark / href）
 * - 视口几何近邻度
 */
export function scoreReanchorCandidate(expected, candidate, viewport) {
  if (!expected || !candidate) return 0;
  const roleScore = roleCompatibility(expected.role, candidate.role, expected.tag, candidate.tag);
  if (expected.role && candidate.role && roleScore === 0) return 0;
  if (expected.type && candidate.type && normalizeText(expected.type) !== normalizeText(candidate.type)) {
    return 0;
  }

  // 稳定属性硬锚点（同一文档内极高区分度）
  let structScore = 0;
  let hasStructSignal = false;
  if (expected.testId) {
    hasStructSignal = true;
    structScore = Math.max(structScore, expected.testId === candidate.testId ? 1.0 : 0);
  }
  if (expected.id) {
    hasStructSignal = true;
    structScore = Math.max(structScore, expected.id === candidate.id ? 0.96 : 0);
  }
  if (expected.name) {
    hasStructSignal = true;
    structScore = Math.max(structScore, expected.name === candidate.name ? 0.88 : 0);
  }
  if (expected.href && candidate.href) {
    hasStructSignal = true;
    structScore = Math.max(structScore, textSimilarity(normalizeHrefPath(expected.href), normalizeHrefPath(candidate.href)) * 0.82);
  }
  if (expected.landmark && candidate.landmark) {
    hasStructSignal = true;
    structScore = Math.max(structScore, textSimilarity(expected.landmark, candidate.landmark) * 0.72);
  }

  const expectedName = normalizeText(expected.label || expected.placeholder || '');
  const candidateName = normalizeText(candidate.label || candidate.placeholder || '');
  const nameScore = expectedName && candidateName
    ? Math.max(
        textSimilarity(expected.label, candidate.label),
        textSimilarity(expected.placeholder, candidate.placeholder),
        textSimilarity(expectedName, candidateName)
      )
    : (!expectedName && !candidateName ? 0.5 : 0);

  const geoScore = spatialSimilarity(expected, candidate, viewport);

  // 动态权重：存在强结构属性时提升结构权重；纯语义控件时提升名称与角色权重。
  const weights = hasStructSignal
    ? { role: 0.25, name: 0.30, struct: 0.30, geo: 0.15 }
    : { role: 0.32, name: 0.44, struct: 0.0, geo: 0.24 };

  const total = roleScore * weights.role
    + nameScore * weights.name
    + structScore * weights.struct
    + geoScore * weights.geo;

  // 若预期与候选都有非空可读文案但完全不同（< 0.25）且无 testId/id 精确匹配，防止误点同位置换壳按钮。
  const strongIdMatch = (expected.testId && expected.testId === candidate.testId)
    || (expected.id && expected.id === candidate.id);
  if (!strongIdMatch && expectedName && candidateName && nameScore < 0.25) {
    return Math.min(total, 0.55);
  }
  return Math.max(0, Math.min(1, Number(total.toFixed(4))));
}

/**
 * 确定性重锚定决策：单次 O(N) 扫描选出 top1 与 top2，严格执行最低置信度与 Margin 双门槛。
 */
export function pickDeterministicReanchor(expected, candidates, options = {}) {
  const list = Array.isArray(candidates) ? candidates : [];
  if (!expected || list.length === 0) {
    return { match: null, score: 0, margin: 0, ambiguous: false, candidatesChecked: 0 };
  }
  const minScore = Number.isFinite(options.minScore) ? options.minScore : DEFAULT_REANCHOR_MIN_SCORE;
  const minMargin = Number.isFinite(options.minMargin) ? options.minMargin : DEFAULT_REANCHOR_MIN_MARGIN;
  const viewport = options.viewport || { width: 1280, height: 800 };

  let best = null;
  let bestScore = -1;
  let second = null;
  let secondScore = -1;

  for (const item of list) {
    const score = scoreReanchorCandidate(expected, item, viewport);
    if (score > bestScore) {
      second = best;
      secondScore = bestScore;
      best = item;
      bestScore = score;
    } else if (score > secondScore) {
      second = item;
      secondScore = score;
    }
  }

  const margin = second ? Number((bestScore - secondScore).toFixed(4)) : Number(bestScore.toFixed(4));
  if (best && bestScore >= minScore && (!second || margin >= minMargin)) {
    return {
      match: best,
      score: bestScore,
      margin,
      ambiguous: false,
      candidatesChecked: list.length
    };
  }
  return {
    match: null,
    score: Math.max(0, bestScore),
    margin: Math.max(0, margin),
    ambiguous: Boolean(best && bestScore >= minScore && second && margin < minMargin),
    top2: [best, second].filter(Boolean).map((item, idx) => ({
      label: item.label || item.placeholder || item.tag || '',
      role: item.role || item.tag || '',
      score: idx === 0 ? bestScore : secondScore
    })),
    candidatesChecked: list.length
  };
}

/** 快速 32-bit FNV-1a 哈希，用于子树结构增量对比。 */
export function fnv1a32(text) {
  let hash = 0x811c9dc5;
  const str = String(text ?? '');
  for (let i = 0; i < str.length; i += 1) {
    hash ^= str.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193);
  }
  return (hash >>> 0).toString(16).padStart(8, '0');
}

/** 按 frame / landmark 分桶构建 Merkle 子树哈希，支持 O(变更桶) 增量检测。 */
export function buildSubtreeHashes(items) {
  const buckets = new Map();
  for (const item of Array.isArray(items) ? items : []) {
    const bucket = `${item.frame || 'main'}::${item.landmark || 'root'}`;
    if (!buckets.has(bucket)) buckets.set(bucket, []);
    buckets.get(bucket).push(`${item.ref || ''}|${item.role || item.tag || ''}|${item.label || ''}|${item.state || ''}|${item.val || ''}`);
  }
  const result = {};
  for (const [key, entries] of buckets) {
    result[key] = fnv1a32(entries.join('\n'));
  }
  return result;
}

/** 生成视口折叠提示，对齐并超越 ego 的 [more content below the viewport] 语义。 */
export function formatFoldHint({ scroll = {}, offscreenInteractive = 0, scope = 'viewport' } = {}) {
  const height = Number(scroll.height) || 0;
  const y = Number(scroll.y) || 0;
  const vh = Number(scroll.viewportHeight) || 0;
  const remainBelow = Math.max(0, Math.round(height - (y + vh)));
  if (scope === 'full_page' || (remainBelow <= 24 && offscreenInteractive <= 0)) return '';
  const parts = [];
  if (remainBelow > 24) parts.push(`下方还有 ${remainBelow}px`);
  if (offscreenInteractive > 0) parts.push(`约 ${offscreenInteractive} 个视口外可交互节点未展开`);
  if (parts.length === 0) return '';
  return `[视口折叠提示：${parts.join('，')}；如需查看请 scroll 或传 scope="full_page"]`;
}

/**
 * 浏览器内单次扫描收集三模态重锚定候选并支持按索引直接盖章 data-pilot-ref。
 * 作为纯自包含函数导出，可直接传给 Playwright `evaluate(reanchorScanInPage, payload)` 执行。
 */
export function reanchorScanInPage(payload) {
  const INTERACTIVE = 'a[href],button,input,select,textarea,[role="button"],[role="link"],[role="textbox"],[role="searchbox"],[role="combobox"],[role="checkbox"],[role="radio"],[role="switch"],[role="tab"],[role="menuitem"],[role="option"],[contenteditable="true"],[tabindex]:not([tabindex="-1"])';
  const clean = (v, max = 96) => String(v || '').replace(/\s+/g, ' ').trim().slice(0, max);
  const landmarkOf = (el) => {
    const lm = el.closest?.('main,nav,header,footer,aside,form,dialog,[role="dialog"],[role="main"],[role="navigation"],[role="region"]');
    if (!lm) return 'body';
    const role = lm.getAttribute('role') || lm.tagName.toLowerCase();
    const name = clean(lm.getAttribute('aria-label') || lm.id || '', 32);
    return name ? role + ':' + name : role;
  };
  const labelOf = (el) => {
    const aria = el.getAttribute?.('aria-label');
    if (aria) return clean(aria);
    const labelledBy = el.getAttribute?.('aria-labelledby');
    if (labelledBy) {
      const text = labelledBy.split(/\s+/).map((id) => document.getElementById(id)?.textContent || '').join(' ');
      if (clean(text)) return clean(text);
    }
    if (el.labels && el.labels.length > 0) {
      const text = Array.from(el.labels).map((l) => l.textContent || '').join(' ');
      if (clean(text)) return clean(text);
    }
    return clean(el.innerText || el.textContent || el.getAttribute?.('title') || el.value || '');
  };
  const inferredRole = (el) => {
    const explicit = clean(el.getAttribute?.('role'), 32).toLowerCase();
    if (explicit) return explicit;
    const tag = el.tagName.toLowerCase();
    if (tag === 'a' && el.hasAttribute('href')) return 'link';
    if (tag === 'button') return 'button';
    if (tag === 'select') return 'combobox';
    if (tag === 'textarea') return 'textbox';
    if (tag === 'input') {
      const t = (el.type || 'text').toLowerCase();
      if (t === 'checkbox') return 'checkbox';
      if (t === 'radio') return 'radio';
      if (['button', 'submit', 'reset'].includes(t)) return 'button';
      if (t === 'search') return 'searchbox';
      return 'textbox';
    }
    return '';
  };

  const nodes = [];
  const collect = (root) => {
    if (!root || typeof root.querySelectorAll !== 'function') return;
    for (const el of root.querySelectorAll(INTERACTIVE)) {
      if (nodes.length >= 400) break;
      if (el.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) continue;
      const st = getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden') continue;
      const r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      nodes.push(el);
    }
    for (const host of root.querySelectorAll('*')) {
      if (nodes.length >= 400) break;
      if (host.shadowRoot) collect(host.shadowRoot);
    }
  };
  collect(document);

  if (payload && payload.stampIndex != null && payload.ref) {
    const chosen = nodes[payload.stampIndex];
    if (!chosen) return false;
    chosen.setAttribute('data-pilot-ref', String(payload.ref));
    return true;
  }

  return {
    viewport: { width: window.innerWidth, height: window.innerHeight },
    candidates: nodes.map((el, index) => {
      const r = el.getBoundingClientRect();
      return {
        index,
        tag: el.tagName.toLowerCase(),
        role: inferredRole(el),
        type: el.tagName === 'INPUT' ? String(el.type || 'text').toLowerCase() : '',
        id: clean(el.id, 64),
        testId: clean(el.getAttribute?.('data-testid') || el.getAttribute?.('data-test-id') || '', 64),
        name: clean(el.getAttribute?.('name') || '', 64),
        label: labelOf(el),
        placeholder: clean(el.getAttribute?.('placeholder') || '', 80),
        href: el.tagName === 'A' ? clean(el.getAttribute('href') || '', 160) : '',
        landmark: landmarkOf(el),
        cx: Math.round(r.left + r.width / 2),
        cy: Math.round(r.top + r.height / 2),
        w: Math.round(r.width),
        h: Math.round(r.height)
      };
    })
  };
}

/** 页内注入源码：递归穿透 open Shadow DOM 的 querySelectorAll。 */
export const QUERY_ALL_DEEP_SOURCE = `const queryAllDeep = (startRoot, selector, maxNodes = 4000) => {
  const results = [];
  const seen = new Set();
  const stack = [startRoot || document];
  const visitedRoots = new Set();
  while (stack.length > 0 && results.length < maxNodes) {
    const root = stack.pop();
    if (!root || visitedRoots.has(root)) continue;
    visitedRoots.add(root);
    if (typeof root.querySelectorAll === 'function') {
      try {
        for (const match of root.querySelectorAll(selector)) {
          if (results.length >= maxNodes) break;
          if (!seen.has(match)) {
            seen.add(match);
            results.push(match);
          }
        }
      } catch (err) { void err; }
      try {
        const all = root.querySelectorAll('*');
        for (let i = all.length - 1; i >= 0; i -= 1) {
          const el = all[i];
          if (el && el.shadowRoot) stack.push(el.shadowRoot);
        }
      } catch (err) { void err; }
    } else if (root.children) {
      for (let i = root.children.length - 1; i >= 0; i -= 1) {
        const child = root.children[i];
        if (!child) continue;
        if (typeof child.matches === 'function' && child.matches(selector) && !seen.has(child)) {
          seen.add(child);
          results.push(child);
        }
        if (child.shadowRoot) stack.push(child.shadowRoot);
        stack.push(child);
      }
    }
  }
  return results;
};`;

/** 页内注入源码：穿透 open Shadow DOM 采集可见文本，并包含可见 <select> 选项与非敏感输入框值。 */
export const COLLECT_VISIBLE_TEXT_DEEP_SOURCE = `const collectVisibleTextDeep = (startRoot) => {
  const root = startRoot || document.body || document.documentElement;
  if (!root) return '';
  if ((!root.childNodes || root.childNodes.length === 0) && !root.shadowRoot && typeof root.innerText === 'string') {
    return root.innerText;
  }
  const SKIP = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'HEAD', 'META', 'LINK']);
  const BLOCK = new Set(['DIV', 'P', 'SECTION', 'ARTICLE', 'HEADER', 'FOOTER', 'MAIN', 'ASIDE', 'NAV', 'LI', 'TR', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6', 'BR', 'FORM', 'FIELDSET', 'SELECT', 'TEXTAREA']);
  const SENSITIVE_RE = /password|token|csrf|secret|otp|card|cvv|cvc|security|ssn|one-time-code/i;
  const isHiddenEl = (el) => {
    if (!el || el.nodeType !== 1) return false;
    if (el.hidden) return true;
    if (typeof el.hasAttribute === 'function' && (el.hasAttribute('data-pilot-agent-overlay') || el.hasAttribute('data-pilot-som-overlay'))) {
      return true;
    }
    if (typeof getComputedStyle === 'function') {
      try {
        const st = getComputedStyle(el);
        if (st && (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0)) return true;
      } catch (err) { void err; }
    }
    return false;
  };
  const isSensitiveControl = (el) => {
    const type = String(el.type || el.getAttribute?.('type') || '').toLowerCase();
    if (type === 'password' || type === 'hidden') return true;
    if (typeof el.hasAttribute === 'function' && el.hasAttribute('data-sensitive')) return true;
    const meta = [el.autocomplete || el.getAttribute?.('autocomplete'), el.name || el.getAttribute?.('name'), el.id].filter(Boolean).join(' ');
    return SENSITIVE_RE.test(meta);
  };
  const parts = [];
  const pushPiece = (raw, newline = false) => {
    const cleaned = String(raw || '').replace(/\\s+/g, ' ').trim();
    if (!cleaned) return;
    parts.push(newline ? '\\n' + cleaned : cleaned);
  };
  const walk = (node) => {
    if (!node) return;
    if (node.nodeType === 3) {
      pushPiece(node.nodeValue || node.textContent || '');
      return;
    }
    if (node.nodeType === 1) {
      const tag = String(node.tagName || '').toUpperCase();
      if (SKIP.has(tag) || isHiddenEl(node)) return;
      if (tag === 'SELECT') {
        const opts = Array.from(node.options || node.querySelectorAll?.('option') || []);
        const seenOpt = new Set();
        const selected = Array.from(node.selectedOptions || []);
        for (const opt of [...selected, ...opts]) {
          const text = String(opt?.textContent || opt?.label || '').replace(/\\s+/g, ' ').trim();
          if (text && !seenOpt.has(text)) {
            seenOpt.add(text);
            pushPiece(text, true);
          }
        }
        return;
      }
      if ((tag === 'INPUT' || tag === 'TEXTAREA') && !isSensitiveControl(node)) {
        const val = typeof node.value === 'string' ? node.value.trim() : '';
        if (val) pushPiece(val, true);
        return;
      }
      if (node.shadowRoot) walk(node.shadowRoot);
      const children = node.childNodes && node.childNodes.length ? node.childNodes : (node.children || []);
      for (const child of children) walk(child);
      if (BLOCK.has(tag) && parts.length > 0 && parts[parts.length - 1] !== '\\n') parts.push('\\n');
      return;
    }
    const children = node.childNodes && node.childNodes.length ? node.childNodes : (node.children || []);
    for (const child of children) walk(child);
  };
  walk(root);
  return parts.join(' ').replace(/ *\\n */g, '\\n').replace(/\\n{3,}/g, '\\n\\n').trim();
};`;

/** Node 侧直接可调用的穿透 open Shadow DOM 查询与文本采集函数（供单测与工具复用）。 */
export const queryAllDeep = new Function('startRoot', 'selector', 'maxNodes', `${QUERY_ALL_DEEP_SOURCE}\nreturn queryAllDeep(startRoot, selector, maxNodes);`);
export const collectVisibleTextDeep = new Function('startRoot', `${COLLECT_VISIBLE_TEXT_DEEP_SOURCE}\nreturn collectVisibleTextDeep(startRoot);`);
