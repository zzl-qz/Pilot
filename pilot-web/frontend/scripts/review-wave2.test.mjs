import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import { resolveApprovalDiff } from '../src/components/composer/ApprovalDock.tsx';
import { formatQueuedDiffCommentsPrompt } from '../src/components/inspector/changes/MultiFileDiffView.tsx';

test('ApprovalDock resolveApprovalDiff prioritizes previewDiff and synthesizes edit_file/create_file diffs', () => {
  const withPreview = resolveApprovalDiff({
    callId: 'c1',
    agent: null,
    name: 'edit_file',
    args: '{}',
    structuredArgs: { path: 'src/a.ts', previewDiff: '--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1 +1 @@\n-a\n+b' }
  }, 'edit_file');
  assert.equal(withPreview.path, 'src/a.ts');
  assert.match(withPreview.diff, /\+b/);

  const synthesized = resolveApprovalDiff({
    callId: 'c2',
    agent: null,
    name: 'edit_file',
    args: JSON.stringify({ path: 'src/b.ts', old_string: 'oldVal', new_string: 'newVal' })
  }, 'edit_file');
  assert.equal(synthesized.path, 'src/b.ts');
  assert.match(synthesized.diff, /-oldVal\n\+newVal/);

  const created = resolveApprovalDiff({
    callId: 'c3',
    agent: null,
    name: 'create_file',
    args: JSON.stringify({ path: 'src/new.ts', content: 'line1\nline2' })
  }, 'create_file');
  assert.match(created.diff, /\+line1\n\+line2/);
});

test('MultiFileDiffView formatQueuedDiffCommentsPrompt formats single and cross-file comments cleanly', () => {
  assert.equal(formatQueuedDiffCommentsPrompt([]), '');
  const prompt = formatQueuedDiffCommentsPrompt([
    { id: '1', path: 'src/a.ts', line: 12, snippet: 'const x = 1;', body: '改为 const x = 2' },
    { id: '2', path: 'src/b.ts', line: 4, snippet: '', body: '补上空值校验' }
  ]);
  assert.match(prompt, /1\. `src\/a\.ts:12`：改为 const x = 2/);
  assert.match(prompt, /2\. `src\/b\.ts:4`：补上空值校验/);
});

test('ReviewBottomBar and DiffReviewFeedback stay free of raw button elements and barrel imports', async () => {
  const bottomBarSrc = await readFile(new URL('../src/components/inspector/changes/ReviewBottomBar.tsx', import.meta.url), 'utf8');
  const feedbackSrc = await readFile(new URL('../src/components/inspector/changes/DiffReviewFeedback.tsx', import.meta.url), 'utf8');
  assert.equal(/<button\b/.test(bottomBarSrc), false, 'ReviewBottomBar must not contain bare <button>');
  assert.equal(/<button\b/.test(feedbackSrc), false, 'DiffReviewFeedback must not contain bare <button>');
  assert.equal(bottomBarSrc.includes('../ui/index.js'), false, 'ReviewBottomBar must not import barrel ui/index');
  assert.match(feedbackSrc, /按批注改/);
});

test('Inspector keeps changes tab/panel mounted on path open, forces ideMode=false, and splits only on wide inspector', async () => {
  if (typeof globalThis.window === 'undefined') {
    const storage = new Map();
    const mockStorage = {
      get length() { return storage.size; },
      key: (i) => [...storage.keys()][i] ?? null,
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
    globalThis.document ??= { title: '', hidden: false, documentElement: { dataset: {} }, querySelector: () => null };
  }

  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { useStore } = await import('../src/store.js');
  const { api } = await import('../src/api.js');
  const {
    Inspector,
    selectVisiblePrimaryTabs,
    shouldSplitChangesAndPreview
  } = await import('../src/components/Inspector.tsx');

  // 1. selectVisiblePrimaryTabs 在 keepChangesTab=true 时即使暂无 diff 计数也保留「变更」页签
  const keptTabs = selectVisiblePrimaryTabs({
    workbenchLayout: 'coding',
    activeTab: 'preview',
    hasChanges: false,
    hasPreview: true,
    hasBrowser: false,
    hasCommands: false,
    hasProducts: false,
    keepChangesTab: true
  });
  assert.deepEqual(keptTabs.map((item) => item.id), ['changes', 'preview', 'browser']);

  // 2. 窄窗与宽窗分栏门槛
  assert.equal(shouldSplitChangesAndPreview({
    inspectorWidth: 520,
    activeTab: 'preview',
    hasChangesTab: true,
    hasPreview: true,
    returnInspectorTab: 'changes'
  }), false);
  assert.equal(shouldSplitChangesAndPreview({
    inspectorWidth: 860,
    activeTab: 'preview',
    hasChangesTab: true,
    hasPreview: true,
    returnInspectorTab: 'changes'
  }), true);

  // 3. 工作台模式下 openPreview / openVirtualPreview 连续保留 returnInspectorTab='changes'；IDE 模式下 openPreview 留在 IDE
  const origFile = api.file;
  const origWorkProducts = api.workProducts;
  const saved = useStore.getState();
  const origUseSyncExternalStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (s, g) => origUseSyncExternalStore(s, g, g);
  api.file = async () => ({ path: 'src/first.ts', content: 'export const a = 1;', binary: false, truncated: false, size: 19, kind: 'text', mimeType: 'text/plain', structured: null, sha256: '' });
  api.workProducts = async () => [];
  try {
    useStore.setState((draft) => ({
      ...draft,
      sessionId: 'ses-review',
      workspace: '/tmp/ws',
      changeReport: { gitRepository: true, files: [{ path: 'src/app.ts', status: 'M', added: 2, removed: 1 }] },
      ui: {
        ...draft.ui,
        ideMode: false,
        inspectorOpen: true,
        inspectorTab: 'changes',
        returnInspectorTab: null
      }
    }));

    await useStore.getState().openPreview('src/first.ts', 10);
    assert.equal(useStore.getState().ui.ideMode, false);
    assert.equal(useStore.getState().ui.inspectorTab, 'preview');
    assert.equal(useStore.getState().ui.returnInspectorTab, 'changes');

    // 从文件预览再次点另一文件或虚拟预览时，仍记忆来源于变更审阅
    await useStore.getState().openPreview('src/second.ts');
    assert.equal(useStore.getState().ui.ideMode, false);
    assert.equal(useStore.getState().ui.returnInspectorTab, 'changes');

    useStore.getState().openVirtualPreview({ source: '<p>ok</p>', title: 'diagram' });
    assert.equal(useStore.getState().ui.ideMode, false);
    assert.equal(useStore.getState().ui.returnInspectorTab, 'changes');

    // 4. SSR 下 Inspector 同时保留已挂载的 ChangesPanel（隐藏保活）与 PreviewPanel
    const html = renderToStaticMarkup(React.createElement(Inspector));
    assert.match(html, /id="inspector-tab-changes"/);
    assert.match(html, /id="inspector-tab-preview"/);
    assert.match(html, /is-split-changes|is-hidden/);
    assert.match(html, /id="panel-changes"/);
  } finally {
    React.useSyncExternalStore = origUseSyncExternalStore;
    api.file = origFile;
    api.workProducts = origWorkProducts;
    useStore.setState(saved);
  }
});
