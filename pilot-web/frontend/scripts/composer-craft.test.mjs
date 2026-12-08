import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

const ROOT = new URL('..', import.meta.url);

const SQUAD_D_TSX = [
  'src/components/Composer.tsx',
  'src/components/MessageQueue.tsx',
  'src/components/composer/ComposerDocks.tsx',
  'src/components/composer/ComposerToolbar.tsx',
  'src/components/composer/ComposerSuggestions.tsx',
  'src/components/composer/ApprovalDock.tsx',
  'src/components/composer/QuestionDock.tsx',
  'src/components/composer/ChangesStripDock.tsx',
  'src/components/composer/BrowserHandoffDock.tsx',
  'src/components/composer/ResumeAndAgentDock.tsx',
  'src/components/composer/dock-helpers.tsx'
];

const SQUAD_D_CSS = [
  'src/components/composer/composer.css',
  'src/components/pdf-attachment.css',
  'src/components/model/model-picker.css'
];

const LEGACY_CSS_VARS = [
  '--bg', '--bg-soft', '--side-bg', '--toolbar-bg',
  '--panel', '--panel-2', '--panel-3', '--surface-2', '--ui-surface-2',
  '--line', '--border', '--line-2', '--line-soft', '--line-strong', '--composer-edge',
  '--ink', '--text', '--ink-2', '--muted', '--ink-soft', '--dim', '--ink-faint',
  '--accent', '--accent-soft', '--accent-line', '--on-accent',
  '--ok', '--warn', '--err', '--danger', '--violet',
  '--r-sm', '--r-md', '--r-lg', '--sheet-radius',
  '--ui-control', '--ui-row', '--ui-radius', '--ui-hover', '--ui-selected', '--ui-field',
  '--sans', '--mono'
];

function stripCssComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

test('Squad D TSX files have zero raw <button> tags and zero root @astryxdesign/core barrel imports', async () => {
  for (const rel of SQUAD_D_TSX) {
    const src = await readFile(new URL(rel, ROOT), 'utf8');
    assert.equal(/<button\b/.test(src), false, `${rel} must not contain raw <button> elements`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(src), false, `${rel} must not import root @astryxdesign/core barrel`);
    assert.equal(/from\s+['"]@astryxdesign\/core\/(Button|IconButton)['"]/.test(src), false, `${rel} should use src/components/ui primitives instead of raw Astryx Button/IconButton`);
  }
});

test('Squad D CSS files use 100% authoritative semantic tokens with zero hardcoded colors, gradients, blur, !important, or sub-11px text', async () => {
  const legacyPattern = new RegExp(`var\\(\\s*(${LEGACY_CSS_VARS.map((v) => v.replace(/[-/\\^$*+?.()|[\]{}]/g, '\\$&')).join('|')})(?=[,\\s)])`);
  for (const rel of SQUAD_D_CSS) {
    const raw = await readFile(new URL(rel, ROOT), 'utf8');
    const css = stripCssComments(raw);
    assert.equal(/#[0-9a-fA-F]{3,8}\b/.test(css), false, `${rel} must not contain hardcoded hex colors`);
    assert.equal(/\brgba?\s*\(/.test(css), false, `${rel} must not contain hardcoded rgb/rgba colors`);
    assert.equal(/linear-gradient|radial-gradient|conic-gradient/i.test(css), false, `${rel} must not use decorative gradients`);
    for (const match of css.matchAll(/backdrop-filter\s*:\s*([^;}]+)/gi)) {
      assert.equal(match[1].trim(), 'none', `${rel} must not use backdrop-filter ${match[1].trim()}`);
    }
    assert.equal(/!important\b/i.test(css), false, `${rel} must not use !important`);
    const legacyMatch = css.match(legacyPattern);
    assert.equal(legacyMatch, null, `${rel} uses legacy CSS token ${legacyMatch?.[1]}`);
    for (const match of css.matchAll(/font-size\s*:\s*([0-9.]+)px/g)) {
      assert.ok(Number(match[1]) >= 11, `${rel} has font-size ${match[1]}px below 11px floor`);
    }
  }
});

test('composer.css enforces hero elevation, unified dock stack, a11y focus, VisuallyHidden safety, and MessageQueue invariants', async () => {
  const css = stripCssComments(await readFile(new URL('src/components/composer/composer.css', ROOT), 'utf8'));
  assert.ok(css.includes('box-shadow: var(--shadow-composer)'), 'Hero composer must use --shadow-composer');
  assert.ok(css.includes('border-radius: var(--radius-lg)'), 'Hero composer must use --radius-lg (12px)');
  assert.ok(css.includes('background: var(--action-primary-bg)'), '#send must use --action-primary-bg');
  assert.ok(css.includes('color: var(--action-primary-ink)'), '#send must use --action-primary-ink');
  assert.ok(css.includes('#model-chip:focus-visible'), '#model-chip must preserve visible keyboard focus ring');
  assert.ok(/\.message-queue\.message-queue\s*\{[^}]*overflow\s*:\s*visible\b/.test(css), 'MessageQueue must stay overflow: visible for sticky header');
  assert.ok(/\.queue-head-row\s*\{[^}]*position\s*:\s*sticky\b/.test(css), 'Queue header must stay position: sticky');
  assert.ok(/\.queue-list\s*\{[^}]*overflow\s*:\s*visible\b/.test(css), 'Queue list must stay overflow: visible for single-scroll container');
  assert.ok(/\.queue-actions\s*\{[^}]*opacity\s*:\s*1\b/.test(css), 'Queue actions container must remain opacity: 1');
  assert.ok(/\.queue-actions\s*>\s*:not\(\.queue-steer-action\)\s*\{[^}]*opacity\s*:\s*1\b/.test(css), 'Queue action items must keep opacity: 1 for WCAG AA contrast');
  // Never style Astryx <VisuallyHidden role="status"> span inside ActionButton
  for (const btnClass of ['#model-chip', '\\.composer-permission-option', '\\.ref-item', '\\.question-option', '\\.agents-dock-head', '\\.queue-head', '\\.queue-text\\.pilot-btn']) {
    const bareSpan = new RegExp(`${btnClass}[^>]*>\\s*span(?!:not\\(\\[role="status"\\]\\))`);
    assert.equal(bareSpan.test(css), false, `composer.css must filter :not([role="status"]) on ${btnClass} > span`);
  }
});

test('Composer and MessageQueue import composer.css and ComposerDocks preserves all named exports', async () => {
  const composerSrc = await readFile(new URL('src/components/Composer.tsx', ROOT), 'utf8');
  const queueSrc = await readFile(new URL('src/components/MessageQueue.tsx', ROOT), 'utf8');
  const docksSrc = await readFile(new URL('src/components/composer/ComposerDocks.tsx', ROOT), 'utf8');
  assert.ok(composerSrc.includes("import './composer/composer.css'"), 'Composer.tsx must import ./composer/composer.css');
  assert.ok(composerSrc.indexOf("import './conversation.css'") < composerSrc.indexOf("import './composer/composer.css'"), 'composer.css must be imported after conversation.css');
  assert.ok(queueSrc.includes("import './composer/composer.css'"), 'MessageQueue.tsx must import ./composer/composer.css for standalone fixtures');
  for (const symbol of ['ResumeBar', 'ApprovalDock', 'QuestionDock', 'AgentDock', 'ComposerChangesStrip', 'BrowserControlDock', 'BrowserHandoffDock', 'ComposerTopDocks']) {
    assert.ok(docksSrc.includes(symbol), `ComposerDocks.tsx must continue exporting ${symbol}`);
  }
});

test('ComposerToolbar avoids Astryx tooltip on #send and #steer-current to preserve native disabled semantics', async () => {
  const toolbarSrc = await readFile(new URL('src/components/composer/ComposerToolbar.tsx', ROOT), 'utf8');
  assert.equal(/\btooltip=/.test(toolbarSrc), false, 'ComposerToolbar must use native title rather than Astryx tooltip prop');
  assert.equal(/\bactive=/.test(toolbarSrc), false, 'ComposerToolbar popup/menu triggers must not pass active prop (avoids aria-pressed conflict)');
});
