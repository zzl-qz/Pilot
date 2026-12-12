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

const { useStore } = await import('../src/store.js');
const { buildDraftInstructionsPrompt, ProjectInstructionsPanel } = await import('../src/components/inspector/ProjectInstructionsPanel.js');
const { buildTurnOutputItems } = await import('../src/components/TurnOutputsStrip.js');
const { buildPaletteEntries } = await import('../src/lib/commands.js');

test('ProjectInstructionsPanel SSR renders empty workspace state and bound AGENTS.md editor without raw buttons', async () => {
  const prev = useStore.getState();
  const origSyncStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origSyncStore(subscribe, getSnapshot, getSnapshot);
  try {
    useStore.setState({ sessionId: null, workspace: '', draftSession: null, running: false });
    const emptyHtml = renderToStaticMarkup(React.createElement(ProjectInstructionsPanel));
    assert.match(emptyHtml, /尚未绑定工作区/);
    assert.doesNotMatch(emptyHtml, /<button\b(?![^>]*pilot-btn)/);

    useStore.setState({ sessionId: 'ses-1', workspace: '/tmp/repo', running: false });
    const boundHtml = renderToStaticMarkup(React.createElement(ProjectInstructionsPanel));
    assert.match(boundHtml, /项目说明 \(AGENTS\.md\)/);
    assert.match(boundHtml, /按仓库起草/);
    assert.match(boundHtml, /长期记忆（Memory）继续由你在设置里人工审核采纳/);
    assert.doesNotMatch(boundHtml, /<button\b(?![^>]*pilot-btn)/);
  } finally {
    React.useSyncExternalStore = origSyncStore;
    useStore.setState(prev);
  }

  const src = await readFile(new URL('../src/components/inspector/ProjectInstructionsPanel.tsx', import.meta.url), 'utf8');
  assert.doesNotMatch(src, /from '\.\.\/ui\/index\.js'/);
  assert.match(buildDraftInstructionsPrompt('/tmp/repo'), /AGENTS\.md/);
});

test('TurnOutputsStrip and Inspector keep instructions accessible without breaking MORE_TABS[0]', async () => {
  const withInstructions = buildTurnOutputItems({
    agentsTotal: 0,
    agentsRunning: 0,
    planDone: 0,
    planTotal: 0,
    productCount: 0,
    changeCount: 0,
    previewPath: '',
    commandsTotal: 0,
    commandsRunning: 0,
    showInstructions: true
  });
  assert.deepEqual(withInstructions.map((item) => item.id), ['instructions']);
  assert.equal(withInstructions[0]?.inspectorTab, 'instructions');

  const entries = buildPaletteEntries('AGENTS', {
    sessions: [],
    executionMode: 'act',
    permissionMode: 'AUTO_EDIT',
    inspectorOpen: false,
    inspectorTab: 'changes'
  });
  assert.ok(entries.some((entry) => entry.id === 'inspector:instructions'));

  const inspectorSrc = await readFile(new URL('../src/components/Inspector.tsx', import.meta.url), 'utf8');
  assert.match(inspectorSrc, /MORE_TABS\s*=\s*\[\s*\{\s*id:\s*'capabilities'/);
  assert.match(inspectorSrc, /tab === 'instructions' && <ProjectInstructionsPanel \/>/);
});
