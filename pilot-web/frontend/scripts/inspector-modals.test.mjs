import test from 'node:test';
import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { resolve, dirname, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

if (typeof globalThis.requestAnimationFrame === 'undefined') {
  globalThis.requestAnimationFrame = () => 0;
  globalThis.cancelAnimationFrame = () => {};
}
if (typeof globalThis.window === 'undefined') {
  globalThis.window = {
    fetch: globalThis.fetch?.bind(globalThis) || (() => Promise.reject(new Error('no fetch in unit test'))),
    addEventListener() {},
    removeEventListener() {},
    requestAnimationFrame: globalThis.requestAnimationFrame,
    cancelAnimationFrame: globalThis.cancelAnimationFrame,
    location: { origin: 'http://127.0.0.1:0', pathname: '/', search: '', hash: '' }
  };
}

const { parseAcceptanceLines } = await import('../src/components/modals/TaskContract.tsx');
const { ACTION_TEXT, cleanLaunchNote, recentHost } = await import('../src/components/inspector/browser/shared.tsx');
const { readReviewedSet, writeReviewedSet } = await import('../src/components/inspector/changes/shared.tsx');

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function walk(dir, out = []) {
  if (!existsSync(dir)) return out;
  for (const ent of readdirSync(dir, { withFileTypes: true })) {
    const full = resolve(dir, ent.name);
    if (ent.isDirectory()) walk(full, out);
    else out.push(full);
  }
  return out;
}

function readRel(rel) {
  return readFileSync(resolve(root, rel), 'utf8');
}

function relPosix(full) {
  return relative(root, full).replace(/\\/g, '/');
}

const squadETsx = [
  'src/components/Inspector.tsx',
  ...walk(resolve(root, 'src/components/inspector')).filter((f) => f.endsWith('.tsx')).map(relPosix),
  'src/components/WorkProductsPanel.tsx',
  'src/components/SideChat.tsx',
  'src/components/Modals.tsx',
  'src/components/Modal.tsx',
  'src/components/CommandPaletteModal.tsx',
  ...walk(resolve(root, 'src/components/modals')).filter((f) => f.endsWith('.tsx')).map(relPosix),
  'src/components/Settings.tsx',
  ...walk(resolve(root, 'src/components/settings')).filter((f) => f.endsWith('.tsx')).map(relPosix),
  'src/components/ResultInbox.tsx',
  ...walk(resolve(root, 'src/components/automation')).filter((f) => f.endsWith('.tsx')).map(relPosix),
  ...walk(resolve(root, 'src/components/files')).filter((f) => f.endsWith('.tsx')).map(relPosix)
];

const squadECss = [
  ...walk(resolve(root, 'src/components/inspector')).filter((f) => f.endsWith('.css')).map(relPosix),
  'src/components/work-products.css',
  'src/components/side-chat.css',
  'src/components/modals.css',
  'src/components/dialog-header.css',
  'src/components/settings.css',
  ...walk(resolve(root, 'src/components/settings')).filter((f) => f.endsWith('.css')).map(relPosix),
  'src/components/results.css',
  ...walk(resolve(root, 'src/components/automation')).filter((f) => f.endsWith('.css')).map(relPosix),
  ...walk(resolve(root, 'src/components/files')).filter((f) => f.endsWith('.css')).map(relPosix),
  'src/components/message-search.css',
  'src/components/mobile-connection.css',
  'src/components/project-editor.css',
  'src/components/idea-library.css'
];

test('monolith components are decomposed into focused modules', () => {
  const browserLines = readRel('src/components/inspector/BrowserPanel.tsx').split('\n').length;
  const changesLines = readRel('src/components/inspector/ChangesPanel.tsx').split('\n').length;
  const modalsLines = readRel('src/components/Modals.tsx').split('\n').length;

  assert.ok(browserLines <= 40, `BrowserPanel.tsx should be a thin facade, got ${browserLines} lines`);
  assert.ok(changesLines <= 420, `ChangesPanel.tsx should stay concise, got ${changesLines} lines`);
  assert.ok(modalsLines <= 130, `Modals.tsx should be a thin lazy router, got ${modalsLines} lines`);

  for (const mod of [
    'src/components/inspector/browser/shared.tsx',
    'src/components/inspector/browser/AgentControlBar.tsx',
    'src/components/inspector/browser/RecordingReplayModal.tsx',
    'src/components/inspector/browser/BrowserEvidenceView.tsx',
    'src/components/inspector/browser/WebBrowserPanel.tsx',
    'src/components/inspector/browser/DesktopBrowserPanel.tsx',
    'src/components/inspector/changes/shared.tsx',
    'src/components/inspector/changes/ChangeRow.tsx',
    'src/components/inspector/changes/DiffReviewFeedback.tsx',
    'src/components/inspector/changes/GitPanels.tsx',
    'src/components/inspector/changes/DiffView.tsx',
    'src/components/modals/palette-actions.ts',
    'src/components/modals/CommonDialogs.tsx',
    'src/components/modals/TaskContract.tsx',
    'src/components/modals/WorkspacePickerModal.tsx',
    'src/components/modals/CheckpointDialog.tsx'
  ]) {
    assert.ok(existsSync(resolve(root, mod)), `Expected decomposed module to exist: ${mod}`);
  }
});

test('ChangesPanel keeps text input states isolated from 4000-line DiffView', () => {
  const changesSrc = readRel('src/components/inspector/ChangesPanel.tsx');
  const diffSrc = readRel('src/components/inspector/changes/DiffView.tsx');

  assert.equal(/\bcommitMessage\b/.test(changesSrc), false, 'commitMessage must stay inside GitPanels, not ChangesPanel');
  assert.equal(/\bstashMessage\b/.test(changesSrc), false, 'stashMessage must stay inside GitPanels, not ChangesPanel');
  assert.equal(/\bsetQuery\b/.test(changesSrc), false, 'query filter state must stay inside ChangeFilesSection, not ChangesPanel');
  assert.match(diffSrc, /memo\(/, 'DiffView must memoize diff body rendering');
  assert.match(diffSrc, /onDiscardHunk=\{handleDiscardHunk\}/, 'DiffLinesBody must receive memoized handleDiscardHunk callback');
});

test('BrowserPanel preserves on-demand SSE and desktop bounds lifecycles', () => {
  const webSrc = readRel('src/components/inspector/browser/WebBrowserPanel.tsx');
  const desktopSrc = readRel('src/components/inspector/browser/DesktopBrowserPanel.tsx');

  assert.match(webSrc, /viewMode !== 'stage' \|\| browserStatus\?\.capable === false/);
  assert.match(webSrc, /document\.addEventListener\('visibilitychange', onVisibility\)/);
  assert.match(webSrc, /source\.close\(\)/);

  assert.match(desktopSrc, /new ResizeObserver\(schedulePush\)/);
  assert.match(desktopSrc, /bodyPortalObserver\.observe\(document\.body, \{ childList: true \}\)/);
  assert.match(desktopSrc, /useStore\.subscribe\(/);
  assert.match(desktopSrc, /document\.querySelector<HTMLButtonElement>\('\.browser-menu button'\)\?\.focus\(\)/);
});

function extractJsxOpeningTags(src, tagNames) {
  const tags = [];
  const startRe = new RegExp(`<(?:${tagNames.join('|')})(?=[\\s/>])`, 'g');
  let m;
  while ((m = startRe.exec(src)) !== null) {
    let i = m.index;
    let braceDepth = 0;
    let quote = '';
    while (i < src.length) {
      const ch = src[i];
      if (quote) {
        if (ch === '\\') i += 2;
        else {
          if (ch === quote) quote = '';
          i += 1;
        }
        continue;
      }
      if (ch === '"' || ch === "'" || ch === '`') quote = ch;
      else if (ch === '{') braceDepth += 1;
      else if (ch === '}' && braceDepth > 0) braceDepth -= 1;
      else if (ch === '>' && braceDepth === 0) {
        tags.push(src.slice(m.index, i + 1));
        break;
      }
      i += 1;
    }
  }
  return tags;
}

test('Squad E TSX eliminates raw <button> (except documented virtual DiffLineGutterButton) and Astryx traps', () => {
  const rawButtons = [];
  const rootBarrel = [];
  const uiBarrel = [];
  const badTabActive = [];
  const badTooltipDisabled = [];

  for (const rel of squadETsx) {
    const src = readRel(rel);
    const lines = src.split('\n');
    lines.forEach((line, i) => {
      if (/<button\b/.test(line)) rawButtons.push(`${rel}:${i + 1}`);
      if (/from\s+['"]@astryxdesign\/core['"]/.test(line)) rootBarrel.push(`${rel}:${i + 1}`);
      if (/from\s+['"][^'"]*\/ui\/index(?:\.js)?['"]/.test(line)) uiBarrel.push(`${rel}:${i + 1}`);
    });
    const tags = extractJsxOpeningTags(src, ['ActionButton', 'IconActionButton']);
    for (const tag of tags) {
      if (/role=['"](tab|treeitem)['"]/.test(tag) && /\bactive=/.test(tag)) badTabActive.push(rel);
      if (/\btooltip=/.test(tag) && /\b(disabled|isDisabled)=/.test(tag)) badTooltipDisabled.push(rel);
    }
  }

  assert.deepEqual(
    rawButtons.filter((hit) => !hit.startsWith('src/components/inspector/changes/DiffView.tsx:')),
    [],
    `Unexpected raw <button> remaining: ${rawButtons.join(', ')}`
  );
  assert.equal(rawButtons.length, 1, `Expected only the single DiffLineGutterButton raw <button>, found ${rawButtons.join(', ')}`);
  assert.deepEqual(rootBarrel, [], 'Must never import from @astryxdesign/core root barrel');
  assert.deepEqual(uiBarrel, [], `Must import ui primitives via explicit subpaths (not ui/index.js): ${uiBarrel.join(', ')}`);
  assert.deepEqual(badTabActive, [], 'ActionButton/IconActionButton with role=tab/treeitem must not set active (aria-pressed)');
  assert.deepEqual(badTooltipDisabled, [], 'ActionButton/IconActionButton must not combine tooltip with disabled/isDisabled');
});

test('Squad E CSS enforces semantic tokens, >= 11px typography, contrast guards, and zero backdrop-filter blur', () => {
  const blurs = [];
  const hardcodedColors = [];
  const tinyFonts = [];
  const legacyVars = [];
  const legacyVarRe = /var\(--(?:bg|bg-soft|panel|panel-2|panel-3|surface-2|line|line-soft|line-strong|border|ink|ink-2|text|muted|dim|ok|warn|err|danger|accent|on-accent|accent-soft|accent-line|r-sm|r-md|r-lg|sans|mono|ui-field|ui-panel|ui-border|ui-hover|ui-selected|ui-accent|ui-danger|ui-warn|ui-ok)(?=[,)\s])/g;

  for (const rel of squadECss) {
    const src = readRel(rel);
    src.split('\n').forEach((line, idx) => {
      const clean = line.replace(/\/\*[\s\S]*?\*\//g, '');
      if (/backdrop-filter\s*:/.test(clean) && !/backdrop-filter\s*:\s*none\s*;/.test(clean)) {
        blurs.push(`${rel}:${idx + 1}`);
      }
      if (/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(clean)) {
        hardcodedColors.push(`${rel}:${idx + 1}: ${clean.trim()}`);
      }
      const fm = clean.match(/font-size\s*:\s*([0-9.]+)px/i);
      if (fm && parseFloat(fm[1]) < 11) {
        tinyFonts.push(`${rel}:${idx + 1}: ${fm[0]}`);
      }
      let lm;
      while ((lm = legacyVarRe.exec(clean)) !== null) {
        legacyVars.push(`${rel}:${idx + 1}: ${lm[0]}`);
      }
    });
  }

  assert.deepEqual(blurs, [], `Disallowed backdrop-filter blur: ${blurs.join(', ')}`);
  assert.deepEqual(hardcodedColors, [], `Hardcoded CSS color found: ${hardcodedColors.join('; ')}`);
  assert.deepEqual(tinyFonts, [], `Font size < 11px found: ${tinyFonts.join(', ')}`);
  assert.deepEqual(legacyVars, [], `Legacy CSS variable found: ${legacyVars.join(', ')}`);

  // Post-Review 关键对比度与级联兜底守卫
  const inspectorCss = readCssBundle(resolve(root, 'src/components/inspector/inspector.css'));
  assert.match(inspectorCss, /\.browser-stop-btn\.pilot-btn\s*\{[^}]*background:\s*var\(--status-danger-ink\);[^}]*color:\s*var\(--ink-inverse\);/s);
  assert.match(inspectorCss, /\.change-row-wrap\s+\.change-row\.pilot-btn\s*\{[^}]*padding-inline-end:\s*52px;/s);
  assert.match(inspectorCss, /\.diff-line\.is-hunk\s*\{[^}]*background:\s*var\(--accent-surface\);/s);
  assert.match(inspectorCss, /\.browser-replay-action-item\.pilot-btn\.is-active/);
  assert.match(inspectorCss, /\.overview-feed\.pilot-status-pill/);
  assert.match(inspectorCss, /\.command-exit\.pilot-status-pill/);
  assert.match(inspectorCss, /\.change-view-tag\.pilot-status-pill/);

  const sideChatCss = readRel('src/components/side-chat.css');
  assert.match(sideChatCss, /\.side-chat-stop\.pilot-btn\s*>\s*span:not\(\[role="status"\]\)/);
  assert.match(sideChatCss, /\.side-chat-stop\.pilot-btn\s*>\s*span\[role="status"\]/);
});

test('Browser overlay dialogs and interactive forms guard Escape propagation, IME, and ARIA semantics', () => {
  const evidenceSrc = readRel('src/components/inspector/browser/BrowserEvidenceView.tsx');
  const replaySrc = readRel('src/components/inspector/browser/RecordingReplayModal.tsx');
  const paletteSrc = readRel('src/components/CommandPaletteModal.tsx');
  const overviewSrc = readRel('src/components/inspector/WorkspaceOverviewPanel.tsx');
  const treeSrc = readRel('src/components/files/WorkspaceTree.tsx');

  for (const [name, src] of [['BrowserEvidenceView', evidenceSrc], ['RecordingReplayModal', replaySrc]]) {
    assert.match(src, /aria-modal="true"/, `${name} must declare aria-modal="true"`);
    assert.match(src, /useBrowserOverlayDialog/, `${name} must manage focus and capture Escape via useBrowserOverlayDialog`);
    assert.match(src, /event\.stopPropagation\(\)/, `${name} must stop Escape propagation`);
  }
  const escIdx = paletteSrc.indexOf("if (event.key === 'Escape')");
  const imeIdx = paletteSrc.indexOf('if (event.nativeEvent.isComposing || event.keyCode === 229) return;', escIdx);
  assert.ok(escIdx > 0 && imeIdx > escIdx, 'CommandPaletteModal must stop Escape propagation before general IME early return');
  assert.match(overviewSrc, /e\.nativeEvent\.isComposing \|\| e\.keyCode === 229/);
  assert.match(treeSrc, /role="treeitem"\s*\n\s*aria-selected=\{selected\}/);
});

test('parseAcceptanceLines parses checkboxes, evidence, and falls back to prior evidence', () => {
  const prev = [{ checked: false, text: '构建通过', evidence: 'npm run build exit 0' }];
  const parsed = parseAcceptanceLines(
    '[x] 构建通过\n[ ] 覆盖深浅主题 —— Playwright 截图通过\n[X] 清理裸按钮',
    prev
  );
  assert.deepEqual(parsed, [
    { checked: true, text: '构建通过', evidence: 'npm run build exit 0' },
    { checked: false, text: '覆盖深浅主题', evidence: 'Playwright 截图通过' },
    { checked: true, text: '清理裸按钮', evidence: '' }
  ]);
});

test('Browser shared helpers format hostnames, launch notes, and action labels cleanly', () => {
  assert.equal(recentHost('https://localhost:5173/demo?x=1'), 'localhost:5173');
  assert.equal(recentHost('http://example.com/a/b'), 'example.com');
  assert.equal(recentHost('not-a-url'), 'not-a-url');
  assert.equal(
    cleanLaunchNote('窗口已就绪 （浏览器进程自上次使用后重启过，历史 cookie 已刷新）  完成'),
    '窗口已就绪 完成'
  );
  assert.equal(ACTION_TEXT.navigate, '导航');
  assert.equal(ACTION_TEXT.handoff, '请求接管');
});

test('ChangesPanel reviewed-file set safely handles missing storage and round-trips per session', () => {
  assert.deepEqual([...readReviewedSet(null)], []);
  const mem = new Map();
  const prevStorage = globalThis.sessionStorage;
  Object.defineProperty(globalThis, 'sessionStorage', {
    configurable: true,
    value: {
      getItem: (k) => (mem.has(k) ? mem.get(k) : null),
      setItem: (k, v) => { mem.set(k, String(v)); },
      removeItem: (k) => { mem.delete(k); }
    }
  });
  try {
    writeReviewedSet('s-1', new Set(['a.ts', 'b.ts']));
    assert.deepEqual([...readReviewedSet('s-1')].sort(), ['a.ts', 'b.ts']);
    assert.deepEqual([...readReviewedSet('s-2')], []);
  } finally {
    if (prevStorage === undefined) delete globalThis.sessionStorage;
    else Object.defineProperty(globalThis, 'sessionStorage', { configurable: true, value: prevStorage });
  }
});
