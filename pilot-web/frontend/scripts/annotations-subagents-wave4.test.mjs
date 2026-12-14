import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

if (typeof globalThis.window === 'undefined') {
  const storage = new Map();
  const mockStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k),
    clear: () => storage.clear()
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window = {
    fetch: async () => new Response('{}', { status: 200 }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.requestAnimationFrame ??= (fn) => { fn(0); return 1; };
  globalThis.cancelAnimationFrame ??= () => {};
}

const { formatUnifiedAnnotationPrompt } = await import('../src/lib/unified-annotations.js');
const { buildSelectionAnnotation, resolveSelectionSurface } = await import('../src/components/SelectionQuote.js');
const { selectVisiblePrimaryTabs } = await import('../src/components/Inspector.js');
const { SubagentConsolePanel } = await import('../src/components/inspector/SubagentConsolePanel.js');
const { useStore } = await import('../src/store.js');

function fakeElement({ matches = {}, attrs = {}, classes = [], textContent = '', children = {} } = {}) {
  const el = {
    closest(selector) {
      for (const token of selector.split(',').map((s) => s.trim())) {
        if (matches[token]) return matches[token] === true ? el : matches[token];
      }
      return null;
    },
    getAttribute(name) {
      return Object.prototype.hasOwnProperty.call(attrs, name) ? attrs[name] : null;
    },
    querySelector(selector) {
      return children[selector] || null;
    },
    classList: {
      contains(name) {
        return classes.includes(name);
      }
    },
    textContent
  };
  return el;
}

test('unified-annotations formats thread, code, diff, and artifact anchors cleanly', () => {
  const threadPrompt = formatUnifiedAnnotationPrompt({
    kind: 'thread',
    role: 'assistant',
    sequence: 4,
    quote: '建议使用 Checks.isTrue 统一断言',
    comment: '把这条补充进 Review checklist',
    mode: 'comment'
  });
  assert.match(threadPrompt, /\[批注\] 对话记录（助手 #4）/);
  assert.match(threadPrompt, /> 建议使用 Checks\.isTrue 统一断言/);
  assert.match(threadPrompt, /批注意见：把这条补充进 Review checklist/);

  const codePrompt = formatUnifiedAnnotationPrompt({
    kind: 'code',
    path: 'src/components/Inspector.tsx',
    startLine: 12,
    endLine: 25,
    quote: 'selectVisiblePrimaryTabs',
    mode: 'quote'
  });
  assert.match(codePrompt, /\[引用\] 工作区文件：`src\/components\/Inspector\.tsx` \(L12-L25\)/);

  const diffPrompt = formatUnifiedAnnotationPrompt({
    kind: 'diff',
    path: 'src/api.ts',
    line: 88,
    quote: 'stageHunk',
    comment: '补上错误提示',
    mode: 'comment'
  });
  assert.match(diffPrompt, /\[批注\] 代码变更 Diff：`src\/api\.ts` · 第 88 行/);

  const artifactPrompt = formatUnifiedAnnotationPrompt({
    kind: 'artifact',
    title: '重构方案评审',
    quote: '先保持兼容性',
    mode: 'quote'
  });
  assert.match(artifactPrompt, /\[引用\] 任务产物：重构方案评审/);
});

test('SelectionQuote resolveSelectionSurface handles 4 surfaces, excludes special areas, and avoids raw buttons', async () => {
  // Excluded areas must return null
  const insidePdf = fakeElement({ matches: { '.pdf-ann-stage': true, '.thread': true } });
  assert.equal(resolveSelectionSurface(insidePdf, null), null);
  const insideNotebook = fakeElement({ matches: { '.notebook-cell': true, '.work-preview': true } });
  assert.equal(resolveSelectionSurface(insideNotebook, null), null);
  const insideInput = fakeElement({ matches: { 'textarea': true, '.thread': true } });
  assert.equal(resolveSelectionSurface(insideInput, null), null);

  // Thread surface
  const threadRow = fakeElement({ attrs: { 'data-sequence': '7' }, classes: ['msg-user'] });
  const threadNode = fakeElement({ matches: { '.thread': true, '[data-sequence]': threadRow } });
  const threadCtx = resolveSelectionSurface(threadNode, null);
  assert.deepEqual(threadCtx, { kind: 'thread', sequence: 7, role: 'user' });
  assert.equal(buildSelectionAnnotation(threadCtx, 'hello', 'comment', 'revise').kind, 'thread');

  // Code preview surface
  const lineStart = fakeElement({ attrs: { 'data-line': '10' } });
  const lineEnd = fakeElement({ attrs: { 'data-line': '15' } });
  const previewStart = fakeElement({ matches: { '#preview-body': true, '[data-line]': lineStart } });
  const previewEnd = fakeElement({ matches: { '#preview-body': true, '[data-line]': lineEnd } });
  const codeCtx = resolveSelectionSurface(previewStart, previewEnd, { previewPath: 'src/main.ts' });
  assert.deepEqual(codeCtx, { kind: 'code', path: 'src/main.ts', startLine: 10, endLine: 15 });

  // Multi-file diff surface
  const fileCard = fakeElement({ children: { '.multi-diff-file-path': { textContent: 'src/diff.ts' } } });
  const diffLine = fakeElement({ children: { '.n': { textContent: '42' } } });
  const diffNode = fakeElement({
    matches: { '.multi-file-diff': true, '.multi-diff-file': fileCard, '.diff-line': diffLine }
  });
  const diffCtx = resolveSelectionSurface(diffNode, null, { changeView: null });
  assert.deepEqual(diffCtx, { kind: 'diff', path: 'src/diff.ts', line: 42 });

  // Artifact preview surface
  const workDetail = fakeElement({ children: { h2: { textContent: '架构说明' } } });
  const artifactNode = fakeElement({ matches: { '.work-preview': true, '.work-detail': workDetail } });
  assert.deepEqual(resolveSelectionSurface(artifactNode, null), { kind: 'artifact', title: '架构说明' });

  const selectionSrc = await readFile(new URL('../src/components/SelectionQuote.tsx', import.meta.url), 'utf8');
  assert.equal(/<button\b/.test(selectionSrc), false, 'SelectionQuote must not use bare <button>');
  assert.equal(selectionSrc.includes('@astryxdesign/core/Button'), false, 'SelectionQuote must use ActionButton');
});

test('Inspector dynamically shows agents primary tab and SubagentConsolePanel syncs initialAgentId cleanly', async () => {
  const withoutAgents = selectVisiblePrimaryTabs({
    workbenchLayout: 'coding',
    activeTab: 'changes',
    hasChanges: true,
    hasPreview: false,
    hasBrowser: false,
    hasCommands: false,
    hasProducts: false
  });
  assert.deepEqual(withoutAgents.map((t) => t.id), ['changes', 'browser']);

  const withAgents = selectVisiblePrimaryTabs({
    workbenchLayout: 'coding',
    activeTab: 'changes',
    hasChanges: true,
    hasPreview: false,
    hasBrowser: false,
    hasCommands: false,
    hasProducts: false,
    hasAgents: true
  });
  assert.deepEqual(withAgents.map((t) => t.id), ['changes', 'browser', 'agents']);

  const prev = useStore.getState();
  const origSyncStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSyncStore(subscribe, getSnapshot, getSnapshot);
  try {
    useStore.setState({ sessionId: null });
    const html = renderToStaticMarkup(React.createElement(SubagentConsolePanel, { sessionId: 'ses-1', initialAgentId: 'ag-9' }));
    assert.match(html, /subagent-console/);
    assert.doesNotMatch(html, /<button\b(?![^>]*pilot-btn)/);
  } finally {
    React.useSyncExternalStore = origSyncStore;
    useStore.setState(prev);
  }

  const subagentSrc = await readFile(new URL('../src/components/inspector/SubagentConsolePanel.tsx', import.meta.url), 'utf8');
  assert.match(subagentSrc, /if \(!initialAgentId\) return;\s*setSelectedId\(initialAgentId\);/);
  const inspectorSrc = await readFile(new URL('../src/components/Inspector.tsx', import.meta.url), 'utf8');
  assert.match(inspectorSrc, /initialAgentId=\{selectedSubagentId\}/);
});
