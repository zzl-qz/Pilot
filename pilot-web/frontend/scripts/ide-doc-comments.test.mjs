import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
      return nextLoad(url, context);
    }
  });
}

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const REPO_ROOT = resolve(ROOT, '../..');

const storageMap = new Map();
const mockStorage = {
  get length() { return storageMap.size; },
  key: (i) => [...storageMap.keys()][i] ?? null,
  getItem: (k) => (storageMap.has(k) ? storageMap.get(k) : null),
  setItem: (k, v) => { storageMap.set(k, String(v)); },
  removeItem: (k) => { storageMap.delete(k); },
  clear: () => { storageMap.clear(); }
};
globalThis.localStorage = mockStorage;
globalThis.sessionStorage = mockStorage;
globalThis.window ??= {
  localStorage: mockStorage,
  sessionStorage: mockStorage,
  location: { origin: 'http://127.0.0.1:9999', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:9999/' },
  addEventListener: () => {},
  removeEventListener: () => {},
  matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
};

const { EditorState, Text } = await import('@codemirror/state');
const {
  DOC_SCAN_MAX_BLOCKS,
  DOC_SCAN_MAX_BLOCK_BYTES,
  DOC_SCAN_MAX_LINES,
  isSafeDocHref,
  parseDocComment,
  parseDocInlines,
  scanDocComments,
  supportsDocCommentRendering
} = await import('../src/components/ide/ide-doc-comment-parser.js');
const {
  createDocCommentRenderExtension,
  isDocSpanRendered,
  revealDocLineEffect,
  setDocCommentsEnabledEffect,
  toggleDocCommentEffect
} = await import('../src/components/ide/ide-doc-comment-render.js');
const {
  computeInlineDiffHunks,
  inlineHunkReviewStateField,
  setInlineHunkReviewEffect
} = await import('../src/components/ide/ide-inline-hunk-review.js');
const {
  IDE_RENDER_DOC_COMMENTS_STORAGE_KEY,
  readIdeRenderDocComments,
  writeIdeRenderDocComments
} = await import('../src/lib/ide/ide-persistence.js');
const { useIdeStore } = await import('../src/lib/ide/ide-store.js');
const { formatIdeShortcut, matchIdeShortcut } = await import('../src/lib/ide/ide-keymap.js');

test('supportsDocCommentRendering matches supported code languages and skips non-doc formats', () => {
  for (const lang of ['java', 'kotlin', 'typescript', 'tsx', 'javascript', 'jsx', 'cpp', 'csharp', 'php', 'swift', 'dart', 'rust']) {
    assert.equal(supportsDocCommentRendering(lang), true, `expected ${lang} supported`);
  }
  for (const lang of ['json', 'yaml', 'css', 'markdown', 'python', 'shell', null, undefined, '']) {
    assert.equal(supportsDocCommentRendering(lang), false, `expected ${String(lang)} unsupported`);
  }
});

test('scanDocComments parses real Hooks.java & ApprovalBroker.java and skips false positives', () => {
  const hooksSrc = readFileSync(resolve(REPO_ROOT, 'pilot-core/src/main/java/com/pilot/core/hook/Hooks.java'), 'utf8');
  const hooksSpans = scanDocComments(Text.of(hooksSrc.split('\n')), 'java');
  assert.ok(hooksSpans.length >= 1);
  const classDoc = hooksSpans[0];
  assert.equal(classDoc.startLine, 27);
  assert.equal(classDoc.endLine, 49);
  const parsedHooks = parseDocComment(classDoc);
  assert.equal(parsedHooks.blocks.filter((b) => b.kind === 'paragraph').length, 3);
  const codeBlock = parsedHooks.blocks.find((b) => b.kind === 'code');
  assert.ok(codeBlock && codeBlock.kind === 'code');
  assert.match(codeBlock.text, /"PostToolUse": \[/);
  assert.match(codeBlock.text, /"PreToolUse": \[/);
  assert.equal(codeBlock.text.includes('{@code'), false, 'nested {@code ...} wrapper must be unwrapped');

  const brokerSrc = readFileSync(resolve(REPO_ROOT, 'pilot-core/src/main/java/com/pilot/core/approval/ApprovalBroker.java'), 'utf8');
  const brokerSpans = scanDocComments(Text.of(brokerSrc.split('\n')), 'java');
  assert.ok(brokerSpans.length >= 3);
  const interfaceDoc = parseDocComment(brokerSpans[0]);
  const firstPara = interfaceDoc.blocks[0];
  assert.equal(firstPara.kind, 'paragraph');
  assert.ok(firstPara.inlines.some((n) => n.kind === 'link' && n.label === 'register' && n.target === '#register'));
  assert.ok(firstPara.inlines.some((n) => n.kind === 'link' && n.label === 'resolve' && n.target === '#resolve'));
  assert.ok(firstPara.inlines.some((n) => n.kind === 'code' && n.text === 'false'));
  // CJK soft-wrap joining should not insert spurious spaces between 唤醒 and 它
  const joinedText = firstPara.inlines.filter((n) => n.kind === 'text').map((n) => n.text).join('');
  assert.match(joinedText, /唤醒它/);

  // Method-level indented Javadoc with @param
  assert.equal(brokerSpans[1].indentCols, 4);
  const methodDoc = parseDocComment(brokerSpans[1]);
  assert.equal(methodDoc.tags.length, 1);
  assert.equal(methodDoc.tags[0].tag, 'param');
  assert.equal(methodDoc.tags[0].name, 'args');

  // Single-line @return-only Javadoc
  const singleLineDoc = parseDocComment(brokerSpans[2]);
  assert.equal(singleLineDoc.blocks.length, 0);
  assert.equal(singleLineDoc.tags.length, 1);
  assert.equal(singleLineDoc.tags[0].tag, 'return');

  // False positive guards: string literals, text blocks, line comments, empty /**/, banners, code sharing line
  const tricky = [
    'class Demo {',
    '  String a = "/** not a doc */";',
    '  String b = """',
    '  /** inside text block */',
    '  """;',
    '  // /** inside line comment */',
    '  /**/',
    '  /**   */',
    '  /**********/',
    '  /** inline with code */ int x = 1;',
    '  /** Real doc comment */',
    '  void ok() {}',
    '}'
  ];
  const trickySpans = scanDocComments(Text.of(tricky), 'java');
  assert.equal(trickySpans.length, 1);
  assert.equal(trickySpans[0].startLine, 11);
});

test('scanDocComments supports Rust /// and //! groups while skipping //// and raw strings', () => {
  const rustLines = [
    '//! Module inner doc',
    '//! Second line',
    '',
    '//// Not a doc comment',
    'const S: &str = r#"',
    '/// inside raw string',
    '"#;',
    '/// Outer doc for `foo`',
    '///',
    '/// ```rust',
    '/// foo(1);',
    '/// ```',
    'pub fn foo(x: i32) {}'
  ];
  const spans = scanDocComments(Text.of(rustLines), 'rust');
  assert.equal(spans.length, 2);
  assert.equal(spans[0].kind, 'rust-inner');
  assert.equal(spans[0].startLine, 1);
  assert.equal(spans[0].endLine, 2);
  assert.equal(spans[1].kind, 'rust-outer');
  assert.equal(spans[1].startLine, 8);
  assert.equal(spans[1].endLine, 12);
  const parsed = parseDocComment(spans[1]);
  assert.ok(parsed.blocks.some((b) => b.kind === 'code' && b.text.includes('foo(1);')));
});

test('scanDocComments enforces max lines, max blocks, and max single-block byte guardrails', () => {
  const manyBlocks = [];
  for (let i = 0; i < DOC_SCAN_MAX_BLOCKS + 35; i += 1) {
    manyBlocks.push(`/** Doc block ${i} */`, `const v${i} = ${i};`);
  }
  const capped = scanDocComments(Text.of(manyBlocks), 'typescript');
  assert.equal(capped.length, DOC_SCAN_MAX_BLOCKS);

  const hugeDoc = ['/**', ` * ${'a'.repeat(DOC_SCAN_MAX_BLOCK_BYTES + 256)}`, ' */', '/** Small ok */', 'const ok = 1;'];
  const afterHuge = scanDocComments(Text.of(hugeDoc), 'typescript');
  assert.equal(afterHuge.length, 1);
  assert.equal(afterHuge[0].startLine, 4);

  const longFile = new Array(DOC_SCAN_MAX_LINES + 5).fill('const x = 1;');
  longFile[DOC_SCAN_MAX_LINES + 2] = '/** Past line cap */';
  assert.equal(scanDocComments(Text.of(longFile), 'typescript').length, 0);
});

test('parseDocComment & parseDocInlines reject XSS payloads, unsafe link protocols, and malformed <pre>', () => {
  assert.equal(isSafeDocHref('https://example.com'), true);
  assert.equal(isSafeDocHref('http://example.com/a'), true);
  assert.equal(isSafeDocHref('mailto:test@example.com'), true);
  assert.equal(isSafeDocHref('javascript:alert(1)'), false);
  assert.equal(isSafeDocHref('data:text/html,<script>alert(1)</script>'), false);

  const hostile = [
    '/**',
    ' * Safe <a href="https://example.com">docs</a> and <a href="javascript:alert(1)">evil</a>',
    ' * and [md-evil](javascript:void(0)) and <script>alert(1)</script> and List<String>.',
    ' * <pre>unclosed pre block',
    ' * still visible line',
    ' */'
  ].join('\n');
  const parsed = parseDocComment({ raw: hostile, kind: 'block' });
  assert.ok(parsed.blocks.length >= 1);
  const allInlines = parsed.blocks.flatMap((b) => (b.kind === 'paragraph' ? b.inlines : []));
  const anchors = allInlines.filter((n) => n.kind === 'anchor');
  assert.equal(anchors.length, 1);
  assert.equal(anchors[0].href, 'https://example.com');
  const textCombined = allInlines.filter((n) => n.kind === 'text').map((n) => n.text).join('');
  assert.match(textCombined, /evil/);
  assert.match(textCombined, /md-evil/);
  assert.match(textCombined, /List<String>/);
  assert.match(textCombined, /still visible line/, 'unclosed <pre> must not swallow subsequent lines');

  const nestedCode = parseDocInlines('Map {@code Map<String, List<Integer>>} and {@literal <b>raw</b>}');
  assert.ok(nestedCode.some((n) => n.kind === 'code' && n.text === 'Map<String, List<Integer>>'));
  assert.ok(nestedCode.some((n) => n.kind === 'text' && n.text.includes('<b>raw</b>')));
});

test('CodeMirror 6 doc render extension enforces read-only protection, toggle, position mapping, and auto-expand', () => {
  const sample = [
    'package demo;',
    '',
    '/**',
    ' * First doc comment {@code alpha}.',
    ' */',
    'public class Demo {',
    '    /**',
    '     * Second doc comment.',
    '     */',
    '    void run() {}',
    '}'
  ].join('\n');

  const { extension, stateField } = createDocCommentRenderExtension({ initialLangId: 'java', initialEnabled: true });
  let state = EditorState.create({ doc: sample, extensions: [inlineHunkReviewStateField, extension] });

  const initial = state.field(stateField);
  assert.equal(initial.spans.length, 2);
  assert.equal(isDocSpanRendered(state, initial, initial.spans[0]), true);
  assert.equal(isDocSpanRendered(state, initial, initial.spans[1]), true);
  assert.equal(state.doc.toString(), sample, 'underlying doc text must remain untouched');

  const first = initial.spans[0];
  const second = initial.spans[1];

  // Read-only guard: user delete.backward touching rendered block end or interior is blocked
  const blockedDelete = state.update({
    changes: { from: first.to, to: first.to + 1, insert: '' },
    userEvent: 'delete.backward'
  });
  assert.equal(blockedDelete.state.doc.toString(), sample, 'backspace into rendered doc block must be blocked');

  const blockedInteriorType = state.update({
    changes: { from: first.from + 4, to: first.from + 4, insert: 'X' },
    userEvent: 'input.type'
  });
  assert.equal(blockedInteriorType.state.doc.toString(), sample, 'typing inside rendered doc block must be blocked');

  // Pure insertion right before rendered doc block (e.g. pressing Enter above it) is allowed
  const allowedInsertBefore = state.update({
    changes: { from: first.from, to: first.from, insert: '\n' },
    userEvent: 'input.type'
  });
  assert.notEqual(allowedInsertBefore.state.doc.toString(), sample);

  // Programmatic sync (no userEvent) is always allowed
  const programmatic = state.update({ changes: { from: first.from + 4, to: first.from + 4, insert: '!' } });
  assert.notEqual(programmatic.state.doc.toString(), sample);

  // Toggle only second block into raw source edit mode
  state = state.update({ effects: toggleDocCommentEffect.of(second.from) }).state;
  let cur = state.field(stateField);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[0]), true);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[1]), false);

  // Inserting lines above keeps expanded second block mapped without drifting back to rendered
  state = state.update({ changes: { from: 0, to: 0, insert: '// header\n// line2\n' } }).state;
  cur = state.field(stateField);
  assert.equal(cur.spans[1].startLine, 9);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[0]), true);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[1]), false);

  // Toggling second block back re-renders it
  state = state.update({ effects: toggleDocCommentEffect.of(cur.spans[1].from) }).state;
  cur = state.field(stateField);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[1]), true);

  // Auto-expand on revealDocLineEffect (jump / pause / diagnostic)
  state = state.update({ effects: revealDocLineEffect.of(cur.spans[0].startLine + 1) }).state;
  cur = state.field(stateField);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[0]), false);

  // Re-render first, then verify selection strictly inside (search match) auto-expands
  state = state.update({ effects: toggleDocCommentEffect.of(cur.spans[0].from) }).state;
  cur = state.field(stateField);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[0]), true);
  state = state.update({ selection: { anchor: cur.spans[0].from + 6, head: cur.spans[0].from + 11 } }).state;
  cur = state.field(stateField);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[0]), false);

  // Overlapping inline hunk review automatically falls back to raw source and restores on exit
  state = state.update({ effects: toggleDocCommentEffect.of(cur.spans[0].from) }).state;
  cur = state.field(stateField);
  assert.equal(isDocSpanRendered(state, cur, cur.spans[0]), true);
  const currentText = state.doc.toString();
  const baseText = currentText.replace('alpha', 'beta');
  const hunks = computeInlineDiffHunks(baseText, currentText);
  state = state.update({ effects: setInlineHunkReviewEffect.of({ baseContent: baseText, hunks }) }).state;
  assert.equal(isDocSpanRendered(state, state.field(stateField), state.field(stateField).spans[0]), false);
  state = state.update({ effects: setInlineHunkReviewEffect.of(null) }).state;
  assert.equal(isDocSpanRendered(state, state.field(stateField), state.field(stateField).spans[0]), true);

  // Global disable switches all doc blocks back to raw source
  state = state.update({ effects: setDocCommentsEnabledEffect.of(false) }).state;
  assert.equal(state.field(stateField).spans.length, 0);
});

test('renderDocComments persistence defaults to true, degrades on broken storage, and Ctrl+Alt+Q works cross-platform', () => {
  mockStorage.clear();
  assert.equal(readIdeRenderDocComments(mockStorage), true);
  writeIdeRenderDocComments(false, mockStorage);
  assert.equal(mockStorage.getItem(IDE_RENDER_DOC_COMMENTS_STORAGE_KEY), 'false');
  assert.equal(readIdeRenderDocComments(mockStorage), false);
  writeIdeRenderDocComments(true, mockStorage);
  assert.equal(readIdeRenderDocComments(mockStorage), true);

  const throwingStorage = {
    getItem() { throw new Error('storage disabled'); },
    setItem() { throw new Error('storage disabled'); }
  };
  assert.equal(readIdeRenderDocComments(throwingStorage), true);
  assert.equal(writeIdeRenderDocComments(false, throwingStorage), false);

  useIdeStore.getState().setRenderDocComments(false);
  assert.equal(useIdeStore.getState().renderDocComments, false);
  useIdeStore.getState().setRenderDocComments(true);
  assert.equal(useIdeStore.getState().renderDocComments, true);

  // Cross-platform Ctrl+Alt+Q matching + AltGraph/IME guard
  assert.equal(matchIdeShortcut({ key: 'q', code: 'KeyQ', ctrlKey: true, altKey: true }, 'jetbrains', 'MacIntel'), 'toggle-doc-render');
  assert.equal(matchIdeShortcut({ key: 'q', code: 'KeyQ', ctrlKey: true, altKey: true }, 'jetbrains', 'Win32'), 'toggle-doc-render');
  assert.equal(matchIdeShortcut({ key: 'q', code: 'KeyQ', ctrlKey: true, altKey: true }, 'vscode', 'Linux x86_64'), 'toggle-doc-render');
  assert.equal(matchIdeShortcut({ key: 'q', code: 'KeyQ', ctrlKey: true, altKey: true, getModifierState: (k) => k === 'AltGraph' }, 'jetbrains', 'Win32'), null);
  assert.equal(matchIdeShortcut({ key: 'q', code: 'KeyQ', ctrlKey: true, altKey: true, isComposing: true }, 'jetbrains', 'MacIntel'), null);
  assert.equal(formatIdeShortcut('toggle-doc-render', 'jetbrains', 'MacIntel'), '⌃⌥Q');
  assert.equal(formatIdeShortcut('toggle-doc-render', 'jetbrains', 'Win32'), 'Ctrl+Alt+Q');
});

test('Doc comment render module uses zero innerHTML and explicit WKWebView SVG dimensions', () => {
  const renderSrc = readFileSync(resolve(ROOT, 'src/components/ide/ide-doc-comment-render.ts'), 'utf8');
  assert.equal(/\.innerHTML\b|insertAdjacentHTML\b/.test(renderSrc), false, 'render module must never use innerHTML');
  assert.match(renderSrc, /setAttribute\('width',\s*'12'\)/);
  assert.match(renderSrc, /setAttribute\('height',\s*'12'\)/);
});
