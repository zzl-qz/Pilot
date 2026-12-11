import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Text } from '@codemirror/state';

if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
      return nextLoad(url, context);
    }
  });
}

if (typeof globalThis.window === 'undefined') {
  const noopStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
  globalThis.localStorage = noopStorage;
  globalThis.window = { localStorage: noopStorage, matchMedia: () => ({ matches: false }) };
}

const {
  applyAcceptHunk,
  applyRejectHunk,
  computeInlineDiffHunks,
  findHunkAtLine,
  pickNeighborHunkLine
} = await import('../src/components/ide/ide-inline-hunk-review.js');
const {
  buildCodeMirrorChangesFromLspEdits,
  parseHoverBlocks
} = await import('../src/components/ide/ide-lsp-extensions.js');
const { detectConsolePortConflict } = await import('../src/components/ide/IdeConsoleTab.js');
const {
  computeHorizontalWheelDelta,
  disambiguateTabPaths,
  splitBreadcrumbPath
} = await import('../src/components/ide/ide-scroll-strip.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

test('ide-inline-hunk-review: computes multi-hunk LCS diffs and cleanly accepts/rejects per hunk', () => {
  const base = [
    'package com.acme;',
    'public class Order {',
    '  int price = 10;',
    '  int qty = 2;',
    '  int total() {',
    '    return price * qty;',
    '  }',
    '}'
  ].join('\n');

  const current = [
    'package com.acme;',
    'public class Order {',
    '  int price = 20;',
    '  int discount = 5;',
    '  int qty = 2;',
    '  int total() {',
    '    return Math.max(0, price * qty - discount);',
    '  }',
    '}'
  ].join('\n');

  const hunks = computeInlineDiffHunks(base, current);
  assert.equal(hunks.length, 2, 'should detect 2 separate changed hunks');
  assert.deepEqual(hunks[0].removedLines, ['  int price = 10;']);
  assert.deepEqual(hunks[0].addedLines, ['  int price = 20;', '  int discount = 5;']);
  assert.deepEqual(hunks[1].removedLines, ['    return price * qty;']);
  assert.deepEqual(hunks[1].addedLines, ['    return Math.max(0, price * qty - discount);']);

  // Accept hunk 0 -> advances base so only hunk 1 remains
  const nextBase = applyAcceptHunk(base, hunks[0]);
  const remainingAfterAccept = computeInlineDiffHunks(nextBase, current);
  assert.equal(remainingAfterAccept.length, 1);
  assert.deepEqual(remainingAfterAccept[0].addedLines, ['    return Math.max(0, price * qty - discount);']);

  // Reject hunk 1 -> reverts current so only hunk 0 remains
  const nextCurr = applyRejectHunk(current, hunks[1]);
  const remainingAfterReject = computeInlineDiffHunks(base, nextCurr);
  assert.equal(remainingAfterReject.length, 1);
  assert.deepEqual(remainingAfterReject[0].addedLines, ['  int price = 20;', '  int discount = 5;']);

  // Navigation & line lookup
  assert.equal(findHunkAtLine(hunks, 3)?.id, hunks[0].id);
  assert.equal(findHunkAtLine(hunks, 7)?.id, hunks[1].id);
  assert.equal(pickNeighborHunkLine(hunks, 1, 'next'), 3);
  assert.equal(pickNeighborHunkLine(hunks, 3, 'next'), 7);
  assert.equal(pickNeighborHunkLine(hunks, 7, 'next'), 3);
  assert.equal(pickNeighborHunkLine(hunks, 3, 'prev'), 7);

  // Identical content produces 0 hunks; CRLF preserved on reject
  assert.equal(computeInlineDiffHunks(base, base).length, 0);
  const crlfBase = 'a\r\nb\r\nc';
  const crlfCurr = 'a\r\nB\r\nc';
  const crlfHunks = computeInlineDiffHunks(crlfBase, crlfCurr);
  assert.equal(applyRejectHunk(crlfCurr, crlfHunks[0]), crlfBase);
});

test('ide-lsp-extensions: converts LSP TextEdits to CodeMirror changes and parses Markdown hover blocks', () => {
  const doc = Text.of([
    'package com.acme;',
    '',
    'class Demo {',
    '  List<String> items;',
    '}'
  ]);
  const changes = buildCodeMirrorChangesFromLspEdits(doc, [
    { startLine: 2, startColumn: 1, endLine: 2, endColumn: 1, newText: 'import java.util.List;\n' },
    { startLine: 4, startColumn: 3, endLine: 4, endColumn: 7, newText: 'ArrayList' }
  ]);
  assert.equal(changes.length, 2);
  assert.equal(changes[0].from, doc.line(2).from);
  assert.equal(changes[0].insert, 'import java.util.List;\n');
  assert.equal(changes[1].from, doc.line(4).from + 2);
  assert.equal(changes[1].to, doc.line(4).from + 6);

  const blocks = parseHoverBlocks('```java\nint computeTotal(int[] prices)\n```\n\nComputes taxed total.');
  assert.deepEqual(blocks, [
    { kind: 'code', content: 'int computeTotal(int[] prices)' },
    { kind: 'text', content: 'Computes taxed total.' }
  ]);
});

test('IdeConsoleTab: detects cross-ecosystem port conflicts and rejects privileged ports', () => {
  assert.equal(detectConsolePortConflict('Web server failed to start. Port 8080 was already in use.'), 8080);
  assert.equal(detectConsolePortConflict('Error: Port 5173 is already in use'), 5173);
  assert.equal(detectConsolePortConflict('Error: listen EADDRINUSE: address already in use :::3000'), 3000);
  assert.equal(detectConsolePortConflict('OSError: [Errno 48] Address already in use :9090'), 9090);
  assert.equal(detectConsolePortConflict('Port 80 was already in use.'), null, 'privileged port < 1024 must be ignored');
  assert.equal(detectConsolePortConflict('Started OrderApplication in 1.2s'), null);
});

test('ide-scroll-strip: maps vertical mouse wheel to horizontal scroll, disambiguates duplicate tab names, and splits breadcrumbs', () => {
  // Standard mouse wheel vertical scroll -> horizontal delta (pixel / line / page modes)
  assert.equal(computeHorizontalWheelDelta({ deltaX: 0, deltaY: 120, deltaMode: 0 }, 500), 120);
  assert.equal(computeHorizontalWheelDelta({ deltaX: 0, deltaY: -3, deltaMode: 1 }, 500), -96);
  assert.equal(computeHorizontalWheelDelta({ deltaX: 0, deltaY: 1, deltaMode: 2 }, 400), 340);
  // Native trackpad horizontal swipe (|deltaX| >= |deltaY|) stays untouched
  assert.equal(computeHorizontalWheelDelta({ deltaX: 40, deltaY: 12, deltaMode: 0 }, 500), 0);
  assert.equal(computeHorizontalWheelDelta({ deltaX: 0, deltaY: 0, deltaMode: 0 }, 500), 0);

  // Duplicate filename parent directory disambiguation
  const hints = disambiguateTabPaths([
    { path: 'order-service/pom.xml', title: 'pom.xml' },
    { path: 'payment-service/pom.xml', title: 'pom.xml' },
    { path: 'src/App.tsx', title: 'App.tsx' }
  ]);
  assert.equal(hints['order-service/pom.xml'], 'order-service');
  assert.equal(hints['payment-service/pom.xml'], 'payment-service');
  assert.equal(hints['src/App.tsx'], undefined);

  // Deep breadcrumb preserves tail filename
  assert.deepEqual(
    splitBreadcrumbPath('src/main/java/com/rst/crm/OpportunityController.java'),
    { dir: 'src/main/java/com/rst/crm', name: 'OpportunityController.java' }
  );
  assert.deepEqual(splitBreadcrumbPath('pom.xml'), { dir: '', name: 'pom.xml' });

  // Store tab reordering via drag-and-drop
  useIdeStore.setState({
    tabs: [
      { path: 'a.java', title: 'a.java', content: '', savedContent: '', baseContent: '', sha256: '', dirty: false, loading: false, saving: false, error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0 },
      { path: 'b.java', title: 'b.java', content: '', savedContent: '', baseContent: '', sha256: '', dirty: false, loading: false, saving: false, error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0 },
      { path: 'c.java', title: 'c.java', content: '', savedContent: '', baseContent: '', sha256: '', dirty: false, loading: false, saving: false, error: '', diffMode: 'code', cursorLine: 1, cursorCol: 1, revealNonce: 0 }
    ],
    activeTabPath: 'a.java'
  });
  useIdeStore.getState().reorderTab('c.java', 'a.java');
  assert.deepEqual(useIdeStore.getState().tabs.map((t) => t.path), ['c.java', 'a.java', 'b.java']);
});

test('Wave 4 top-spec files obey strict design-system & <= 600-line hygiene', () => {
  const files = [
    'src/components/ide/ide-inline-hunk-review.ts',
    'src/components/ide/ide-lsp-extensions.ts',
    'src/components/ide/IdeLspQuickFixPopover.tsx',
    'src/components/ide/IdeEditorTopSpecOverlays.tsx',
    'src/components/ide/ide-top-spec.css',
    'src/components/ide/CodeMirrorEditor.tsx',
    'src/components/ide/IdeConsoleTab.tsx'
  ];
  for (const rel of files) {
    const raw = readFileSync(resolve(ROOT, rel), 'utf8');
    const lines = raw.split('\n').length - 1;
    assert.ok(lines <= 600, `${rel} exceeds 600 lines (${lines})`);
    assert.equal(/!important\b/i.test(raw), false, `${rel} must not use !important`);
  }
  const css = readFileSync(resolve(ROOT, 'src/components/ide/ide-top-spec.css'), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
  assert.equal(/#[0-9a-f]{3,8}\b/i.test(css), false, 'ide-top-spec.css must not use hardcoded hex colors');
  assert.equal(/\b(?:rgb|rgba|hsl|hsla)\s*\(/i.test(css), false, 'ide-top-spec.css must not use hardcoded rgb/hsl');
  assert.equal(/backdrop-filter\s*:\s*(?!none\b)/i.test(css), false, 'ide-top-spec.css must not use blur');
  for (const rel of ['src/components/ide/IdeLspQuickFixPopover.tsx', 'src/components/ide/IdeEditorTopSpecOverlays.tsx']) {
    const clean = readFileSync(resolve(ROOT, rel), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');
    assert.equal(/<button\b/.test(clean), false, `${rel} must not use bare <button>`);
  }
});

test('global tooltip, status pill, and max-width button/chip rules enforce wrap or clip overflow guards', () => {
  const stylesCss = readFileSync(resolve(ROOT, 'src/styles.css'), 'utf8');
  const shellCss = readFileSync(resolve(ROOT, 'src/components/workbench-shell.css'), 'utf8');
  const themeCss = readFileSync(resolve(ROOT, 'src/components/ui-theme.css'), 'utf8');
  const primCss = readFileSync(resolve(ROOT, 'src/components/ui/primitives.css'), 'utf8');
  const sidebarCss = readFileSync(resolve(ROOT, 'src/components/sidebar.css'), 'utf8');

  assert.match(stylesCss, /\.rail-tooltip\s*\{[\s\S]*?white-space:\s*normal;[\s\S]*?overflow-wrap:\s*anywhere;/);
  assert.match(shellCss, /\.navigation-rail\s+\.rail-tooltip\s*\{[\s\S]*?white-space:\s*normal;/);
  assert.match(themeCss, /\[role="tooltip"\]\s*\{[\s\S]*?max-width:[\s\S]*?white-space:\s*pre-wrap;/);
  assert.match(primCss, /\.pilot-status-pill\s*\{[\s\S]*?overflow:\s*hidden;/);
  assert.match(primCss, /\.pilot-status-pill__label\s*\{[\s\S]*?text-overflow:\s*ellipsis;/);
  assert.match(stylesCss, /\.flow-chip\s*\{[\s\S]*?overflow:\s*hidden;/);
  assert.match(sidebarCss, /\.workspace-chip\.pilot-btn\s*\{[\s\S]*?overflow:\s*hidden;/);
});
