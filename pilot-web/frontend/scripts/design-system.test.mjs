import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve, dirname, relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import {
  ActionButton,
  IconActionButton,
  StatusPill,
  PanelHeader,
  EmptyState,
  CopyButton,
  Skeleton,
  SkeletonLines,
  SelectField,
  SegmentedControl
} from '../src/components/ui/index.ts';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const tokensCss = readFileSync(resolve(root, 'src/styles/tokens.css'), 'utf8');
const baseCss = readFileSync(resolve(root, 'src/styles/base.css'), 'utf8');
const primitivesCss = readFileSync(resolve(root, 'src/components/ui/primitives.css'), 'utf8');
const indexHtml = readFileSync(resolve(root, 'index.html'), 'utf8');

function stripComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

function extractBlockVars(css, selector) {
  const clean = stripComments(css);
  const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/\s+/g, '\\s+');
  const pattern = new RegExp(`(?:^|\\})\\s*${escaped}\\s*\\{([^}]*)\\}`, 'g');
  const vars = {};
  let match;
  while ((match = pattern.exec(clean)) !== null) {
    for (const decl of match[1].split(';')) {
      const colon = decl.indexOf(':');
      if (colon === -1) continue;
      const prop = decl.slice(0, colon).trim();
      const value = decl.slice(colon + 1).trim();
      if (prop.startsWith('--')) vars[prop] = value;
    }
  }
  return vars;
}

function parseColor(raw) {
  const hex = /^#([0-9a-f]{6})$/i.exec(raw.trim());
  if (hex) {
    const n = parseInt(hex[1], 16);
    return { r: (n >> 16) & 255, g: (n >> 8) & 255, b: n & 255, a: 1 };
  }
  const rgba = /^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)(?:\s*,\s*([\d.]+))?\s*\)$/i.exec(raw.trim());
  if (rgba) {
    return {
      r: Number(rgba[1]),
      g: Number(rgba[2]),
      b: Number(rgba[3]),
      a: rgba[4] === undefined ? 1 : Number(rgba[4])
    };
  }
  throw new Error(`Unsupported color format in token audit: ${raw}`);
}

function resolveToken(name, table, visited = new Set()) {
  assert.equal(visited.has(name), false, `Circular CSS custom property cycle detected: ${[...visited, name].join(' -> ')}`);
  const val = table[name];
  assert.ok(val !== undefined, `Missing CSS token: ${name}`);
  const ref = /^var\(\s*(--[a-z0-9-]+)\s*\)$/i.exec(val);
  if (ref) {
    const next = new Set(visited);
    next.add(name);
    return resolveToken(ref[1], table, next);
  }
  return val;
}

function blendOver(fg, bg) {
  const a = fg.a;
  return {
    r: Math.round(fg.r * a + bg.r * (1 - a)),
    g: Math.round(fg.g * a + bg.g * (1 - a)),
    b: Math.round(fg.b * a + bg.b * (1 - a)),
    a: 1
  };
}

function mixSrgb(c1, weight1, c2) {
  const w = weight1;
  return {
    r: Math.round(c1.r * w + c2.r * (1 - w)),
    g: Math.round(c1.g * w + c2.g * (1 - w)),
    b: Math.round(c1.b * w + c2.b * (1 - w)),
    a: 1
  };
}

function relativeLuminance({ r, g, b }) {
  const lin = [r, g, b].map((v) => {
    const s = v / 255;
    return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * lin[0] + 0.7152 * lin[1] + 0.0722 * lin[2];
}

function contrastRatio(fg, bg) {
  const l1 = relativeLuminance(fg);
  const l2 = relativeLuminance(bg);
  return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
}

const scaleVars = extractBlockVars(tokensCss, ':root');
const lightVars = { ...scaleVars, ...extractBlockVars(tokensCss, ':root, html[data-theme="light"]') };
const darkVars = { ...scaleVars, ...extractBlockVars(tokensCss, 'html[data-theme="dark"]') };
const legacyVars = extractBlockVars(tokensCss, ':root, html[data-theme]');
const astryxVars = extractBlockVars(tokensCss, '[data-astryx-theme="neutral"]');

test('WCAG 2.1 AA >= 4.5:1 across all text, action, tooltip, status, Astryx solid status, accent, and file-type pairs (light & dark)', () => {
  for (const [themeName, vars] of [['light', lightVars], ['dark', darkVars]]) {
    const mergedAstryx = { ...vars, ...legacyVars, ...astryxVars };
    const surfaces = ['--surface-ground', '--surface-sidebar', '--surface-canvas', '--surface-subtle', '--surface-elevated', '--surface-popover'];
    const inks = ['--ink-primary', '--ink-secondary', '--ink-tertiary'];

    for (const surface of surfaces) {
      const bg = parseColor(resolveToken(surface, vars));
      for (const ink of inks) {
        const fg = parseColor(resolveToken(ink, vars));
        const ratio = contrastRatio(fg, bg);
        assert.ok(ratio >= 4.5, `${themeName}: ${ink} on ${surface} contrast ${ratio.toFixed(2)} < 4.5`);
      }
    }

    // Primary CTA button (default & hover)
    const ctaInk = parseColor(resolveToken('--action-primary-ink', vars));
    for (const bgTok of ['--action-primary-bg', '--action-primary-bg-hover']) {
      const ratio = contrastRatio(ctaInk, parseColor(resolveToken(bgTok, vars)));
      assert.ok(ratio >= 4.5, `${themeName}: --action-primary-ink on ${bgTok} contrast ${ratio.toFixed(2)} < 4.5`);
    }

    // Tooltip text on tooltip surface
    const tipRatio = contrastRatio(
      parseColor(resolveToken('--ink-tooltip', vars)),
      parseColor(resolveToken('--surface-tooltip', vars))
    );
    assert.ok(tipRatio >= 4.5, `${themeName}: tooltip contrast ${tipRatio.toFixed(2)} < 4.5`);

    // Semantic status pairs on tinted pill background (composited over canvas) and #run-state blend
    const canvas = parseColor(resolveToken('--surface-canvas', vars));
    for (const kind of ['ok', 'warn', 'danger']) {
      const fg = parseColor(resolveToken(`--status-${kind}-ink`, vars));
      const tint = parseColor(resolveToken(`--status-${kind}-bg`, vars));
      const pillBg = blendOver(tint, canvas);
      const pillRatio = contrastRatio(fg, pillBg);
      assert.ok(pillRatio >= 4.5, `${themeName}: status ${kind} pill contrast ${pillRatio.toFixed(2)} < 4.5`);

      const runStateWeight = themeName === 'dark' ? 0.1 : 0.06;
      const runBg = mixSrgb(fg, runStateWeight, canvas);
      const runRatio = contrastRatio(fg, runBg);
      assert.ok(runRatio >= 4.5, `${themeName}: #run-state ${kind} contrast ${runRatio.toFixed(2)} < 4.5`);
    }

    // Astryx solid status fills + on-* foregrounds (guards against e.g. #111 on #8f4e00 2.93:1 fail)
    for (const kind of ['success', 'warning', 'error', 'info']) {
      const bg = parseColor(resolveToken(`--color-${kind}`, mergedAstryx));
      const fg = parseColor(resolveToken(`--color-on-${kind}`, mergedAstryx));
      const ratio = contrastRatio(fg, bg);
      assert.ok(ratio >= 4.5, `${themeName}: Astryx --color-on-${kind} on --color-${kind} contrast ${ratio.toFixed(2)} < 4.5`);
    }

    // All 6 accent presets on canvas & with --accent-ink (including unset data-theme light selector)
    const accentInk = parseColor(resolveToken('--accent-ink', vars));
    for (const preset of ['sky', 'blue', 'violet', 'green', 'amber', 'rose']) {
      const selector = themeName === 'light'
        ? `:root[data-accent="${preset}"], html[data-theme="light"][data-accent="${preset}"]`
        : `html[data-theme="dark"][data-accent="${preset}"]`;
      const presetVars = extractBlockVars(tokensCss, selector);
      const accent = parseColor(resolveToken('--accent-primary', presetVars));
      const onCanvas = contrastRatio(accent, canvas);
      const onAccent = contrastRatio(accentInk, accent);
      const runBg = mixSrgb(accent, themeName === 'dark' ? 0.1 : 0.06, canvas);
      const runRatio = contrastRatio(accent, runBg);
      assert.ok(onCanvas >= 4.5, `${themeName}/${preset}: accent on canvas ${onCanvas.toFixed(2)} < 4.5`);
      assert.ok(onAccent >= 4.5, `${themeName}/${preset}: --accent-ink on accent ${onAccent.toFixed(2)} < 4.5`);
      assert.ok(runRatio >= 4.5, `${themeName}/${preset}: #run-state accent ${runRatio.toFixed(2)} < 4.5`);
    }

    // File-type badges + violet on canvas
    for (const tok of ['--status-violet-ink', '--ft-code', '--ft-data', '--ft-doc', '--ft-image', '--ft-archive']) {
      const ratio = contrastRatio(parseColor(resolveToken(tok, vars)), canvas);
      assert.ok(ratio >= 4.5, `${themeName}: ${tok} on canvas ${ratio.toFixed(2)} < 4.5`);
    }
  }
});

test('Dark theme neutral surfaces and inks are pure charcoal (zero blue-gray/slate bias: |B - R| <= 12)', () => {
  const neutralTokens = [
    '--surface-ground',
    '--surface-sidebar',
    '--surface-canvas',
    '--surface-subtle',
    '--surface-elevated',
    '--surface-popover',
    '--surface-tooltip',
    '--ink-primary',
    '--ink-secondary',
    '--ink-tertiary',
    '--ink-inverse',
    '--action-primary-bg',
    '--action-primary-bg-hover',
    '--action-primary-ink'
  ];
  for (const tok of neutralTokens) {
    const { r, b } = parseColor(resolveToken(tok, darkVars));
    const delta = Math.abs(b - r);
    assert.ok(delta <= 12, `Dark token ${tok} has blue/red tint bias |B-R|=${delta} > 12`);
  }
});

test('Single-source mapping completeness, zero CSS var self-cycles, sandbox safety, and preload sync', () => {
  const requiredLegacy = [
    // 21 sandbox-widget.ts host tokens
    '--bg', '--bg-soft', '--panel', '--panel-2', '--panel-3',
    '--line', '--line-soft', '--ink', '--ink-2', '--muted', '--dim',
    '--accent', '--accent-soft', '--accent-line',
    '--ok', '--warn', '--err', '--sans', '--mono', '--r-sm', '--r-md',
    // Shell & orphan aliases
    '--side-bg', '--toolbar-bg', '--border', '--text', '--composer-edge',
    '--danger', '--violet', '--ink-faint', '--ink-soft', '--surface-2',
    '--ui-surface-2', '--line-2', '--line-strong', '--r-lg', '--sheet-radius',
    '--ui-control', '--ui-row', '--ui-radius', '--ui-hover', '--ui-selected', '--ui-field'
  ];
  for (const name of requiredLegacy) {
    assert.ok(legacyVars[name], `Legacy alias ${name} missing from tokens.css`);
    assert.match(legacyVars[name], /^var\(--/, `Legacy alias ${name} must point to a semantic var(--...), got: ${legacyVars[name]}`);
  }

  // sandbox-widget.ts SAFE_TOKEN_VALUE max 160 chars
  assert.ok(scaleVars['--font-sans'].length <= 160, `--font-sans exceeds 160 chars (${scaleVars['--font-sans'].length})`);
  assert.ok(scaleVars['--font-mono'].length <= 160, `--font-mono exceeds 160 chars (${scaleVars['--font-mono'].length})`);

  // Astryx bridge completeness (including solid status foregrounds & motion tokens)
  const requiredAstryx = [
    '--font-family-body', '--font-family-heading', '--font-family-code',
    '--color-background-surface', '--color-background-body', '--color-background-card',
    '--color-background-popover', '--color-background-muted',
    '--color-accent', '--color-on-accent', '--color-text-primary', '--color-text-secondary',
    '--color-border', '--color-border-emphasized', '--focus-outline-color',
    '--color-success', '--color-warning', '--color-error', '--color-info',
    '--color-on-success', '--color-on-warning', '--color-on-error', '--color-on-info',
    '--radius-inner', '--radius-element', '--radius-container', '--radius-full',
    '--spacing-1', '--spacing-2', '--spacing-3', '--spacing-4',
    '--size-element-sm', '--size-element-md', '--size-element-lg',
    '--duration-fast', '--duration-medium', '--duration-slow'
  ];
  for (const name of requiredAstryx) {
    assert.ok(astryxVars[name], `Astryx bridge token ${name} missing`);
    assert.match(astryxVars[name], /^var\(--/, `Astryx token ${name} must reference semantic token, got: ${astryxVars[name]}`);
  }

  // Strictly forbid self-referential CSS custom property cycles (CSS Custom Properties Level 1 §3)
  for (const [scopeName, scopeVars] of [['legacy', legacyVars], ['astryx', astryxVars]]) {
    for (const [prop, val] of Object.entries(scopeVars)) {
      const ref = /^var\(\s*(--[a-z0-9-]+)\s*\)$/i.exec(val);
      assert.ok(ref, `${scopeName} token ${prop} must be a pure var(--...) alias, got: ${val}`);
      assert.notEqual(ref[1], prop, `Self-referential CSS var cycle in ${scopeName}: ${prop}: ${val}`);
    }
  }
  for (const [themeName, themeVars] of [['light', lightVars], ['dark', darkVars]]) {
    const merged = { ...themeVars, ...legacyVars, ...astryxVars };
    for (const prop of Object.keys(merged)) {
      const resolved = resolveToken(prop, merged);
      assert.ok(resolved.length > 0, `${themeName}: token ${prop} resolved empty`);
    }
  }

  // Primitives CSS contains zero hardcoded hex or rgba colors
  const cleanPrimitives = stripComments(primitivesCss);
  assert.equal(/#[0-9a-f]{3,8}\b/i.test(cleanPrimitives), false, 'primitives.css must not contain hardcoded hex colors');
  assert.equal(/rgba?\(/i.test(cleanPrimitives), false, 'primitives.css must not contain hardcoded rgb/rgba colors');

  // index.html FOUC preload matches tokens.css canvas/ink colors
  assert.ok(indexHtml.includes(lightVars['--surface-canvas']), 'index.html light preload canvas must match tokens.css');
  assert.ok(indexHtml.includes(darkVars['--surface-canvas']), 'index.html dark preload canvas must match tokens.css');
  assert.ok(indexHtml.includes('pilot.theme'), 'index.html must read pilot.theme before first paint');
  assert.ok(baseCss.includes('@keyframes pilot-shimmer'), 'base.css must define pilot-shimmer');
  assert.ok(baseCss.includes('prefers-reduced-motion: reduce'), 'base.css must honor prefers-reduced-motion');
});

test('src/components/ui primitives render semantic markup and forward DOM/ARIA/data attributes cleanly', () => {
  const btnHtml = renderToStaticMarkup(
    React.createElement(
      ActionButton,
      {
        id: 'save-action',
        type: 'submit',
        variant: 'primary',
        size: 'xs',
        active: true,
        disabled: true,
        title: '保存配置',
        'data-testid': 'save-btn',
        'aria-controls': 'settings-form'
      },
      '保存'
    )
  );
  assert.match(btnHtml, /id="save-action"/);
  assert.match(btnHtml, /type="submit"/);
  assert.match(btnHtml, /data-testid="save-btn"/);
  assert.match(btnHtml, /aria-controls="settings-form"/);
  assert.match(btnHtml, /aria-pressed="true"/);
  assert.match(btnHtml, /title="保存配置"/);
  assert.match(btnHtml, /\bdisabled=""/);
  assert.match(btnHtml, /pilot-btn--primary/);
  assert.match(btnHtml, /pilot-btn--xs/);
  assert.match(btnHtml, /is-active/);

  // Non-string JSX children (interpolated array, nested element, explicit aria-label, disabled={false} + isDisabled={true})
  const interpolatedHtml = renderToStaticMarkup(
    React.createElement(ActionButton, { variant: 'subtle', size: 'lg', disabled: false, isDisabled: true }, '刷新 (', 3, ')')
  );
  assert.doesNotMatch(interpolatedHtml, /aria-label=""/, 'Must never emit empty aria-label for interpolated children');
  assert.match(interpolatedHtml, /aria-label="刷新 \(3\)"/);
  assert.match(interpolatedHtml, /pilot-btn--lg/);
  assert.match(interpolatedHtml, /\bdisabled=""/);

  const nestedHtml = renderToStaticMarkup(
    React.createElement(
      ActionButton,
      { variant: 'danger', size: 'sm', 'aria-label': '刷新工作区变更' },
      React.createElement('span', null, '刷新')
    )
  );
  assert.match(nestedHtml, /aria-label="刷新工作区变更"/, 'Explicit caller aria-label must be preserved for nested JSX children');
  assert.match(nestedHtml, /pilot-btn--danger/);
  assert.match(nestedHtml, /pilot-btn--sm/);

  const iconHtml = renderToStaticMarkup(
    React.createElement(IconActionButton, {
      id: 'refresh-btn',
      label: '刷新列表',
      icon: React.createElement('svg', { width: 14, height: 14 }),
      variant: 'subtle',
      size: 'xs',
      active: false,
      disabled: false,
      isDisabled: true,
      'data-action': 'refresh'
    })
  );
  assert.match(iconHtml, /id="refresh-btn"/);
  assert.match(iconHtml, /aria-label="刷新列表"/);
  assert.match(iconHtml, /aria-pressed="false"/);
  assert.match(iconHtml, /\bdisabled=""/);
  assert.match(iconHtml, /data-action="refresh"/);
  assert.match(iconHtml, /pilot-icon-btn/);
  assert.match(iconHtml, /pilot-btn--subtle/);

  const pillHtml = renderToStaticMarkup(
    React.createElement(
      StatusPill,
      { id: 'verify-pill', tone: 'warn', size: 'md', pulse: true, mono: true, 'data-state': 'stale' },
      'CHECKS_STALE'
    )
  );
  assert.match(pillHtml, /id="verify-pill"/);
  assert.match(pillHtml, /data-tone="warn"/);
  assert.match(pillHtml, /data-state="stale"/);
  assert.match(pillHtml, /pilot-status-pill--md/);
  assert.match(pillHtml, /pilot-status-pill--mono/);
  assert.match(pillHtml, /pilot-status-pill__dot is-pulsing/, 'pulse={true} must render pulsing dot even if dot prop omitted');
  assert.match(pillHtml, /CHECKS_STALE/);

  const headerHtml = renderToStaticMarkup(
    React.createElement(PanelHeader, {
      id: 'changes-head',
      title: '工作区变更',
      subtitle: '3 个文件待审阅',
      count: 3,
      compact: true,
      actions: React.createElement(ActionButton, { size: 'xs', variant: 'ghost' }, '刷新')
    })
  );
  assert.match(headerHtml, /id="changes-head"/);
  assert.match(headerHtml, /pilot-panel-header--compact/);
  assert.match(headerHtml, /工作区变更/);
  assert.match(headerHtml, /pilot-panel-header__count">3</);
  assert.match(headerHtml, /3 个文件待审阅/);

  const emptyHtml = renderToStaticMarkup(
    React.createElement(EmptyState, {
      id: 'empty-products',
      title: '暂无产出物',
      description: '运行完成后生成的文件会显示在这里。',
      icon: React.createElement('svg', { width: 16, height: 16 }),
      action: React.createElement(ActionButton, { size: 'sm', variant: 'secondary' }, '刷新'),
      'data-empty': 'products'
    })
  );
  assert.match(emptyHtml, /id="empty-products"/);
  assert.match(emptyHtml, /data-empty="products"/);
  assert.match(emptyHtml, /pilot-empty-state/);
  assert.match(emptyHtml, /pilot-empty-state__icon/);
  assert.match(emptyHtml, /暂无产出物/);

  // ActionButton & IconActionButton loading state
  const loadingBtnHtml = renderToStaticMarkup(
    React.createElement(ActionButton, { variant: 'primary', loading: true, loadingLabel: '保存中…' }, '保存')
  );
  assert.match(loadingBtnHtml, /aria-busy="true"/);
  assert.match(loadingBtnHtml, /\bdisabled=""/);
  assert.match(loadingBtnHtml, /is-loading/);
  assert.match(loadingBtnHtml, /pilot-btn__spinner/);
  assert.match(loadingBtnHtml, /保存中…/);

  const loadingIconHtml = renderToStaticMarkup(
    React.createElement(IconActionButton, { label: '刷新', icon: React.createElement('svg'), loading: true })
  );
  assert.match(loadingIconHtml, /aria-busy="true"/);
  assert.match(loadingIconHtml, /\bdisabled=""/);
  assert.match(loadingIconHtml, /pilot-btn__spinner/);

  // CopyButton (labeled & iconOnly)
  const copyLabeledHtml = renderToStaticMarkup(
    React.createElement(CopyButton, { value: 'hello', label: '复制命令', size: 'xs' })
  );
  assert.match(copyLabeledHtml, /pilot-copy-btn/);
  assert.match(copyLabeledHtml, /复制命令/);

  const copyIconHtml = renderToStaticMarkup(
    React.createElement(CopyButton, { value: 'hello', label: '复制文本', iconOnly: true })
  );
  assert.match(copyIconHtml, /pilot-copy-btn/);
  assert.match(copyIconHtml, /pilot-icon-btn/);
  assert.match(copyIconHtml, /aria-label="复制文本"/);

  // Skeleton & SkeletonLines
  const skeletonHtml = renderToStaticMarkup(
    React.createElement(Skeleton, { variant: 'pill', width: 88, height: 24 })
  );
  assert.match(skeletonHtml, /pilot-skeleton--pill/);
  assert.match(skeletonHtml, /pilot-shimmer/);
  assert.match(skeletonHtml, /aria-hidden="true"/);

  const linesHtml = renderToStaticMarkup(
    React.createElement(SkeletonLines, { lines: 3, compact: true, label: '正在加载列表' })
  );
  assert.match(linesHtml, /role="status"/);
  assert.match(linesHtml, /aria-busy="true"/);
  assert.match(linesHtml, /aria-label="正在加载列表"/);
  assert.equal((linesHtml.match(/pilot-skeleton--text/g) || []).length, 3);

  // SelectField (accessible label, options, error alert & custom chevron)
  const selectHtml = renderToStaticMarkup(
    React.createElement(SelectField, {
      id: 'scope-select',
      label: '审阅范围',
      size: 'sm',
      value: 'workspace',
      error: '请选择有效范围',
      options: [
        { value: 'workspace', label: '工作区改动' },
        { value: 'branch', label: '当前分支' }
      ],
      onChange: () => {}
    })
  );
  assert.match(selectHtml, /for="scope-select"/);
  assert.match(selectHtml, /aria-invalid="true"/);
  assert.match(selectHtml, /aria-describedby="scope-select-error"/);
  assert.match(selectHtml, /role="alert"/);
  assert.match(selectHtml, /pilot-select-field__chevron/);
  assert.match(selectHtml, /工作区改动/);

  // SegmentedControl
  const segHtml = renderToStaticMarkup(
    React.createElement(SegmentedControl, {
      ariaLabel: '状态筛选',
      value: 'running',
      size: 'xs',
      options: [
        { value: 'all', label: '全部' },
        { value: 'running', label: '进行中', count: 120 }
      ],
      onChange: () => {}
    })
  );
  assert.match(segHtml, /role="group"/);
  assert.match(segHtml, /aria-label="状态筛选"/);
  assert.match(segHtml, /is-selected/);
  assert.match(segHtml, /99\+/);
});

const ALLOWED_BARE_BUTTONS = {
  // Zero-dependency crash fallback (must survive theme/Astryx failure)
  'src/components/ErrorBoundary.tsx': 3,
  // High-density virtualized diff gutter (4k-8k cells, preserves button.n contract)
  'src/components/inspector/changes/DiffView.tsx': 1
};

function walkJsxFiles(dir, out = []) {
  for (const ent of readdirSync(dir, { withFileTypes: true })) {
    const full = resolve(dir, ent.name);
    if (ent.isDirectory()) walkJsxFiles(full, out);
    else if (/\.(tsx|jsx)$/.test(ent.name)) out.push(full);
  }
  return out;
}

function stripJsComments(src) {
  return src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
}

function extractOpeningTags(src, tagNames) {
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

test('Full-site bare <button> whitelist guard (strictly ErrorBoundary:3 + DiffView:1 = 4) and ARIA/barrel hygiene', () => {
  const files = walkJsxFiles(resolve(root, 'src')).sort();
  const actual = {};
  const rootBarrels = [];
  const badRoleActive = [];

  for (const full of files) {
    const rel = relative(root, full).replace(/\\/g, '/');
    const clean = stripJsComments(readFileSync(full, 'utf8'));

    const hits = clean.match(/<button\b/g);
    if (hits?.length) actual[rel] = hits.length;

    if (/from\s+['"]@astryxdesign\/core['"]/.test(clean)) rootBarrels.push(rel);

    for (const tag of extractOpeningTags(clean, ['ActionButton', 'IconActionButton'])) {
      if (/\brole=['"](?:option|menuitem|tab|treeitem|radio)['"]/.test(tag) && /(?<![-\w])active=/.test(tag)) {
        badRoleActive.push(rel);
      }
    }
  }

  assert.deepEqual(actual, ALLOWED_BARE_BUTTONS, `Bare <button> drift detected: ${JSON.stringify(actual)}`);
  assert.equal(Object.values(actual).reduce((a, b) => a + b, 0), 4, 'Total bare <button> count must stay strictly at 4');
  assert.deepEqual(rootBarrels, [], `Root @astryxdesign/core barrel forbidden: ${rootBarrels.join(', ')}`);
  assert.deepEqual(badRoleActive, [], `Do not pass active on role=option/menuitem/tab/treeitem/radio: ${badRoleActive.join(', ')}`);
});

test('Full-site bare <select> guard enforces SelectField primitive everywhere', () => {
  const files = walkJsxFiles(resolve(root, 'src')).sort();
  const bareSelects = [];
  for (const full of files) {
    const rel = relative(root, full).replace(/\\/g, '/');
    if (rel === 'src/components/ui/SelectField.tsx') continue;
    const clean = stripJsComments(readFileSync(full, 'utf8'));
    if (/<select\b/.test(clean)) bareSelects.push(rel);
  }
  assert.deepEqual(bareSelects, [], `Use SelectField instead of raw <select>: ${bareSelects.join(', ')}`);
});
