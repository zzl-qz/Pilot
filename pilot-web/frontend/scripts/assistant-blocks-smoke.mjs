import assert from 'node:assert/strict';
import { build, preview } from 'vite';
import { chromium, _electron } from 'playwright-core';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';
import { browserOptions, artifactDirectory } from './browser-options.mjs';
import { mkdtemp, writeFile, rm, cp } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(artifactDirectory(), 'pilot-assistant-blocks-'));
const entry = `.assistant-blocks-${process.pid}.html`;
const file = join(root, entry);

const fixture = `<html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Pilot 助手消息块 E2E 验收</title><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import App from '/src/components/App.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import { applyEvent, initialThread, restoreLiveOutput } from '/src/thread-reducer.js';
import '/src/styles.css';

window.EventSource = class MockEventSource {
  constructor() { this.readyState = 1; }
  addEventListener() {}
  close() { this.readyState = 2; }
};
document.documentElement.dataset.theme = 'light';
window.store = useStore;
window.savedBlockBookmarks = [];

for (const name of Object.keys(api)) if (typeof api[name] === 'function') api[name] = async () => ({});
api.files = async () => ({ entries: [] });
api.results = async () => ({ items: [] });
api.schedules = async () => [];
api.bookmarks = async () => [];
api.saveBlockBookmark = async (sessionId, blockId) => {
  window.savedBlockBookmarks.push({ sessionId, blockId });
  return { sequence: 103, title: '第一段过程说明', preview: '先读配置。', key: '', blockId };
};
api.searchMessages = async () => ({
  items: [{
    sessionId: 'ses-blocks',
    title: '助手消息块验收',
    sequence: 103,
    anchor: 101,
    role: 'assistant',
    text: '先检查 SqliteStore 触发器',
    bookmarked: false,
    blockId: 'run_v2:0:1'
  }],
  hasMore: false,
  nextOffset: 1
});
api.worktreeInfo = async () => ({ branch: 'master' });
api.runChanges = async () => ({ files: [] });

window.dispatchBlockEvent = (event, live = true) => {
  useStore.setState(draft => { applyEvent(draft, event, { live }); });
};
window.applySnapshot = (snapshot) => {
  useStore.setState(draft => { restoreLiveOutput(draft, snapshot); });
};

window.seedBlockSession = () => {
  useStore.setState({
    init: async () => {},
    sessionId: 'ses-blocks',
    sessionTitle: '助手消息块验收',
    workspace: '/workspace/pilot',
    currentProjectId: 'p1',
    historyRevision: 1,
    sessionLoading: false,
    projects: [{ id: 'p1', name: 'pilot', folders: ['/workspace/pilot'] }],
    sessions: [{ id: 'ses-blocks', title: '助手消息块验收', projectId: 'p1', workspace: '/workspace/pilot', status: 'RUNNING' }],
    running: true,
    cancelling: false,
    pausing: false,
    lastOutcome: '',
    thread: initialThread(),
    activate: async () => true,
    connectEvents: () => {},
    loadSessions: async () => [],
    loadTask: async () => {},
    loadQueue: async () => {},
    refreshContext: async () => {},
    loadFiles: async () => {},
    loadWorkspaceChanges: async () => {},
    loadNotes: async () => {},
    loadCommandTasks: async () => {}
  });
  useStore.getState().setUi({ sidebarOpen: false, inspectorOpen: false, searchOpen: false });
};

window.seedBlockSession();
createRoot(document.getElementById('root')).render(React.createElement(App));
</script></body></html>`;

await writeFile(file, fixture);
try {
  await build({ root, logLevel: 'silent', build: { outDir: output, emptyOutDir: false, rollupOptions: { input: file } } });
  await cp(join(root, 'public'), output, { recursive: true });
  await cp(join(root, '../src/main/resources/static/fonts'), join(output, 'fonts'), { recursive: true });
} finally {
  await rm(file, { force: true });
}

const server = await preview({ root, preview: { port: 0, host: '127.0.0.1' }, build: { outDir: output } });
const url = `http://127.0.0.1:${server.httpServer.address().port}/${entry}`;
let browser;
let electron;

async function verify(page, name) {
  const errors = [];
  page.on('pageerror', e => errors.push(`pageerror: ${e.message}`));
  page.on('console', m => { if (m.type() === 'error') errors.push(`console: ${m.text()}`); });

  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(url, { waitUntil: 'networkidle' });
  await page.evaluate(() => seedBlockSession());
  await page.locator('.conversation-thread').waitFor({ state: 'visible' });

  const ts = 1760000200000;
  // 1. 交错原生块流式渲染 + 复读作废块过滤 + 双写去重
  await page.evaluate(now => {
    const push = (event) => dispatchBlockEvent({ ...event, runId: 'run_v2', timestamp: new Date(now).toISOString() }, true);
    push({ sequence: 101, type: 'run.started', payload: { input: '验证助手消息块交错渲染、作废过滤与块级跳转。' } });
    push({ sequence: 101, type: 'assistant.block.preview', payload: { blockId: 'run_v2:0:0', ordinal: 0, kind: 'reasoning', revision: 1, delta: '先规划检查顺序' } });
    push({ sequence: 102, type: 'assistant.block', payload: { blockId: 'run_v2:0:0', ordinal: 0, kind: 'reasoning', revision: 2, text: '先规划检查顺序', settled: true } });
    push({ sequence: 102, type: 'assistant.block.preview', payload: { blockId: 'run_v2:0:1', ordinal: 1, kind: 'text', revision: 1, delta: '先检查 SqliteStore 触发器。' } });
    push({ sequence: 103, type: 'assistant.block', payload: { blockId: 'run_v2:0:1', ordinal: 1, kind: 'text', revision: 2, text: '先检查 SqliteStore 触发器。', settled: true, phase: 'commentary' } });
    push({ sequence: 104, type: 'tool.started', payload: { callId: 'c1', name: 'read_file', summary: 'path=SqliteStore.java' } });
    push({ sequence: 104, type: 'assistant.block.preview', payload: { blockId: 'run_v2:0:2', ordinal: 2, kind: 'tool', revision: 1, toolCall: { callId: 'c1', name: 'read_file', args: 'path=SqliteStore.java', status: 'run' } } });
    push({ sequence: 105, type: 'tool.completed', payload: { callId: 'c1', resultSummary: 'OK', latencyMs: 14 } });
    push({ sequence: 106, type: 'assistant.block', payload: { blockId: 'run_v2:0:2', ordinal: 2, kind: 'tool', revision: 2, toolCall: { callId: 'c1', name: 'read_file', args: 'path=SqliteStore.java', status: 'ok', body: 'OK', meta: '14 ms' }, settled: true } });
    push({ sequence: 107, type: 'assistant.block', payload: { blockId: 'run_v2:0:3', ordinal: 3, kind: 'text', revision: 1, text: '触发器正常，接着核对前端块组件。', settled: true, phase: 'commentary' } });
    push({ sequence: 108, type: 'tool.started', payload: { callId: 'c2', name: 'read_file', summary: 'path=AssistantBlocks.tsx' } });
    push({ sequence: 109, type: 'tool.completed', payload: { callId: 'c2', resultSummary: 'OK', latencyMs: 19 } });
    push({ sequence: 110, type: 'assistant.block', payload: { blockId: 'run_v2:0:4', ordinal: 4, kind: 'tool', revision: 2, toolCall: { callId: 'c2', name: 'read_file', args: 'path=AssistantBlocks.tsx', status: 'ok', body: 'OK', meta: '19 ms' }, settled: true } });
    // 作废草稿块：必须从 DOM 消失
    push({ sequence: 110, type: 'assistant.block.preview', payload: { blockId: 'run_v2:0:5', ordinal: 5, kind: 'text', revision: 1, delta: '不应该出现的复读作废草稿' } });
    push({ sequence: 111, type: 'assistant.block', payload: { blockId: 'run_v2:0:5', ordinal: 5, kind: 'text', revision: 3, settled: false, aborted: true } });
    // 通过断线快照恢复最终块（含代码块），再流式定稿验证 0 重建
    applySnapshot({
      runId: 'run_v2',
      previewId: 'snap-v3',
      previewOffset: 10,
      baseSequence: 111,
      historyRevision: 1,
      text: '',
      reasoning: '',
      complete: true,
      blocks: [{ blockId: 'run_v2:1:5', ordinal: 5, kind: 'text', revision: 1, settled: false, text: '全部验证通过：\n\n```ts\nconst blocks = true;\n```' }]
    });
  }, ts);

  await page.locator('[data-block-id="run_v2:1:5"] figure.md-code').waitFor({ state: 'visible' });
  await page.evaluate(() => {
    window.__figBeforeSettle = document.querySelector('[data-block-id="run_v2:1:5"] figure.md-code');
    dispatchBlockEvent({
      sequence: 112, type: 'assistant.block', runId: 'run_v2', timestamp: new Date(1760000205000).toISOString(),
      payload: { blockId: 'run_v2:1:5', ordinal: 5, kind: 'text', revision: 2, text: '全部验证通过：\n\n```ts\nconst blocks = true;\n```', settled: true, phase: 'final' }
    }, true);
    // 双写 delta 到达不得重复渲染
    dispatchBlockEvent({ sequence: 113, type: 'assistant.delta', runId: 'run_v2', timestamp: new Date(1760000205100).toISOString(), payload: { text: '全部验证通过：\n\n```ts\nconst blocks = true;\n```' } }, true);
    dispatchBlockEvent({ sequence: 114, type: 'run.completed', runId: 'run_v2', timestamp: new Date(1760000205200).toISOString(), payload: { summary: '全部验证通过', changedFiles: [], checks: [] } }, true);
  });

  await page.locator('[data-block-id="run_v2:1:5"] .conversation-reply-foot:not(.is-placeholder)').waitFor({ state: 'visible' });

  const domAudit = await page.evaluate(() => {
    const ids = ['run_v2:0:0', 'run_v2:0:1', 'run_v2:0:2', 'run_v2:0:3', 'run_v2:0:4', 'run_v2:1:5'];
    const els = ids.map(id => document.querySelector(`[data-block-id="${id}"]`));
    let strictlyOrdered = els.every(Boolean);
    for (let i = 0; i < els.length - 1 && strictlyOrdered; i += 1) {
      if (!(els[i].compareDocumentPosition(els[i + 1]) & Node.DOCUMENT_POSITION_FOLLOWING)) strictlyOrdered = false;
    }
    const figAfterSettle = document.querySelector('[data-block-id="run_v2:1:5"] figure.md-code');
    const finalText = document.querySelector('[data-block-id="run_v2:1:5"] .bubble-md')?.textContent || '';
    const threadText = document.querySelector('.conversation-thread')?.textContent || '';
    return {
      strictlyOrdered,
      sameFigureNode: figAfterSettle === window.__figBeforeSettle,
      abortedHidden: !threadText.includes('不应该出现的复读作废草稿'),
      noDuplicateFinal: finalText.split('全部验证通过').length === 2
    };
  });
  assert.equal(domAudit.strictlyOrdered, true, '交错块 DOM 顺序必须严格符合 ordinal');
  assert.equal(domAudit.sameFigureNode, true, '快照恢复块定稿时必须复用同一代码块节点（0 重建）');
  assert.equal(domAudit.abortedHidden, true, '作废草稿块不得出现在界面');
  assert.equal(domAudit.noDuplicateFinal, true, '双写 assistant.delta 不得造成重复正文');

  // 2. 块级收藏按钮直接调用 saveBlockBookmark，引用按钮把块文本带入输入框
  await page.locator('[data-block-id="run_v2:1:5"] .block-bookmark-action').click();
  await page.waitForFunction(() => window.savedBlockBookmarks.length === 1);
  const saved = await page.evaluate(() => window.savedBlockBookmarks[0]);
  assert.equal(saved.blockId, 'run_v2:1:5');

  await page.locator('[data-block-id="run_v2:0:1"] .block-quote-action').click({ force: true });
  await page.waitForFunction(() => {
    const text = store.getState().composerApi?.getText?.() || '';
    return text.includes('先检查 SqliteStore 触发器');
  });

  // 3. 搜索命中带 blockId：点击后精准高亮中间过程说明块 [data-block-id="run_v2:0:1"]
  await page.evaluate(() => { store.getState().setUi({ searchOpen: true }); });
  await page.locator('#message-search-query').fill('触发器');
  await page.locator('.search-hit').first().click();
  await page.waitForFunction(() => document.querySelector('[data-block-id="run_v2:0:1"]')?.classList.contains('is-navigation-target'));

  assert.deepEqual(errors, [], `${name} 不应有控制台或运行时错误`);
  console.log(`${name}: PASS 交错块渲染、作废过滤、快照定稿0重建、块收藏/引用与blockId搜索直达`);
}

try {
  browser = await chromium.launch(browserOptions({ headless: true }));
  const page = await browser.newPage();
  await verify(page, 'chromium');
  await browser.close();
  browser = null;

  if (!process.argv.includes('--web-only')) {
    const main = join(output, 'main.cjs');
    await writeFile(main, `const {app,BrowserWindow}=require('electron');app.whenReady().then(()=>new BrowserWindow({show:false,webPreferences:{contextIsolation:true,nodeIntegration:false}}).loadURL(${JSON.stringify(url)}));`);
    const env = { ...process.env };
    delete env.ELECTRON_RUN_AS_NODE;
    electron = await _electron.launch({ executablePath: electronBinary(), args: [main], env });
    const win = await electron.firstWindow();
    await verify(win, 'electron');
  }
} finally {
  if (electron) await electron.close();
  if (browser) await browser.close();
  await new Promise(resolve => server.httpServer.close(resolve));
  await rm(output, { recursive: true, force: true });
}
