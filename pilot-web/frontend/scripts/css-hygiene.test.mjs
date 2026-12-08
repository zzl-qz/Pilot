import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

const LEGACY_CSS_VARS = new Set([
  '--sans', '--mono',
  '--bg', '--bg-soft', '--side-bg', '--toolbar-bg',
  '--panel', '--panel-2', '--panel-3', '--surface-2', '--ui-surface-2',
  '--line', '--border', '--line-2', '--line-soft', '--line-strong', '--composer-edge',
  '--ink', '--text', '--ink-2', '--muted', '--ink-soft', '--dim', '--ink-faint',
  '--accent', '--accent-soft', '--accent-line', '--on-accent',
  '--ok', '--warn', '--err', '--danger', '--violet',
  '--r-sm', '--r-md', '--r-lg', '--sheet-radius',
  '--ui-control', '--ui-row', '--ui-radius', '--ui-hover', '--ui-selected', '--ui-field'
]);

const SQUAD_S_TSX = [
  'src/components/ReviewActions.tsx',
  'src/components/model/ModelPicker.tsx',
  'src/components/model/ModelDiscovery.tsx',
  'src/components/MessageSearch.tsx',
  'src/components/IdeaLibrary.tsx',
  'src/components/SessionMenu.tsx',
  'src/components/ResearchPanel.tsx',
  'src/components/ProjectEditor.tsx',
  'src/components/ImagePreview.tsx',
  'src/components/DialogHeader.tsx'
];

function stripCssComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

test('styles.css, conversation.css, and harness.css enforce strict Wave 4 Style 1 token hygiene and line ceilings', () => {
  const targets = [
    { rel: 'src/styles.css', maxLines: 3850 },
    { rel: 'src/components/conversation.css', maxLines: 460 },
    { rel: 'src/harness.css', maxLines: 10 }
  ];

  for (const { rel, maxLines } of targets) {
    const raw = readFileSync(resolve(root, rel), 'utf8');
    const lines = raw.split('\n').length;
    assert.ok(lines <= maxLines, `${rel} exceeded line ceiling (${lines} > ${maxLines})`);

    const clean = stripCssComments(raw);
    const openBraces = (clean.match(/\{/g) || []).length;
    const closeBraces = (clean.match(/\}/g) || []).length;
    assert.equal(openBraces, closeBraces, `${rel} has unbalanced CSS braces (${openBraces} vs ${closeBraces})`);

    const colors = [];
    const blurs = [];
    const grads = [];
    const tinyFonts = [];
    const legacyVars = [];

    let braceDepth = 0;
    clean.split('\n').forEach((line, idx) => {
      const trimmed = line.trim();
      const insideBlock = braceDepth > 0 || line.includes('{');
      const valuePart = line.includes('{')
        ? line.slice(line.indexOf('{') + 1)
        : (insideBlock && !trimmed.endsWith(',') ? line : '');
      if (/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(valuePart)) colors.push(`${rel}:${idx + 1}: ${trimmed}`);
      if (/backdrop-filter\s*:\s*(?!none\b)/i.test(line)) blurs.push(`${rel}:${idx + 1}: ${trimmed}`);
      if (/(linear|radial|conic)-gradient\s*\(/i.test(line)) grads.push(`${rel}:${idx + 1}: ${trimmed}`);
      const fm = line.match(/font-size\s*:\s*([0-9.]+)px/i) || line.match(/\bfont\s*:[^;]*?\b([0-9.]+)px(?:\s*\/|\s+)/i);
      if (fm && parseFloat(fm[1]) < 11) tinyFonts.push(`${rel}:${idx + 1}: ${fm[0]}`);
      for (const m of line.matchAll(/var\(\s*(--[a-z0-9-]+)/gi)) {
        if (LEGACY_CSS_VARS.has(m[1])) legacyVars.push(`${rel}:${idx + 1}: ${m[1]}`);
      }
      braceDepth += (line.match(/\{/g) || []).length - (line.match(/\}/g) || []).length;
    });

    assert.deepEqual(colors, [], `Hardcoded colors forbidden in ${rel}: ${colors.slice(0, 5).join('; ')}`);
    assert.deepEqual(blurs, [], `backdrop-filter blur forbidden in ${rel}: ${blurs.join('; ')}`);
    assert.deepEqual(grads, [], `Decorative gradients forbidden in ${rel}: ${grads.join('; ')}`);
    assert.deepEqual(tinyFonts, [], `Font size < 11px forbidden in ${rel}: ${tinyFonts.join('; ')}`);
    assert.deepEqual(legacyVars, [], `Legacy CSS variable aliases forbidden in ${rel}: ${legacyVars.slice(0, 5).join('; ')}`);
  }
});

test('Squad S migrated peripheral TSX files use exact UI subpath imports without ui/index barrel or raw <button>', () => {
  for (const rel of SQUAD_S_TSX) {
    const src = readFileSync(resolve(root, rel), 'utf8');
    assert.equal(/<button\b/.test(src), false, `${rel} must not contain raw <button>`);
    assert.equal(/from\s+['"][^'"]*\/ui\/index(?:\.(?:js|ts))?['"]/.test(src), false, `${rel} must not import ui/index barrel`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(src), false, `${rel} must not import root @astryxdesign/core barrel`);
  }
});
