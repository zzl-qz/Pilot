import assert from 'node:assert/strict';
import { build, preview } from 'vite';
import { chromium, _electron } from 'playwright-core';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';
import { browserOptions, artifactDirectory } from './browser-options.mjs';
import { mkdtemp, writeFile, rm, cp } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(artifactDirectory(), 'pilot-blocks-adv-'));
const entry = `.assistant-blocks-adv-${process.pid}.html`;
const file = join(root, entry);

const HOSTILE_BLOCK_ID = 'run_adv:0:1" onclick="window.__xss=4"] , body[data-x="';

const fixture = `<html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Pilot 助手消息块对抗 E2E</title><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import App from '/src/components/App.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import { applyEvent, initialThread } from '/src/thread-reducer.js';
import '/src/styles.css';

window.EventSource = class MockEventSource {
  constructor() { this.readyState = 1; }
  addEventListener() {}
  close() { this.readyState = 2; }
};
document.documentElement.dataset.theme = 'light';
window.store = useStore;
window.bookmarkOps = [];
window.failNextBookmark = false;
window.__xss = 0;

for (const name of Object.keys(api)) if (typeof api[name] === 'function') api[name] = async () => ({});
api.files = async () => ({ entries: [] });
api.results = async () => ({ items: [] });
api.schedules = async () => [];
api.bookmarks = async () => [];
api.saveBlockBookmark = async (sessionId, blockId) => {
  if (window.failNextBookmark) {
    window.failNextBookmark = false;
    throw new Error('模拟服务端 500');
  }
  window.bookmarkOps.push({ op: 'save', sessionId, blockId });
  return { sequence: 202, title: '安全块', preview: 'ok', key: '', blockId };
};
api.deleteBlockBookmark = async (sessionId, blockId) => {
  window.bookmarkOps.push({ op: 'delete', sessionId, blockId });
};
api.searchMessages = async () => ({
  items: [{
    sessionId: 'ses-adv',
    title: '对抗会话',
    sequence: 202,
    anchor: 201,
    role: 'assistant',
    text: 'CSS注入定位目标文本',
    bookmarked: false,
    blockId: ${JSON.stringify(HOSTILE_BLOCK_ID)}
  }],
  hasMore: false,
  nextOffset: 1
});

window.dispatchAdvEvent = (event, live = true) => {
  useStore.setState(draft => { applyEvent(draft, event, { live }); });
};

window.seedAdvSession = () => {
  window.bookmarkOps = [];
  window.failNextBookmark = false;
  window.__xss = 0;
  useStore.setState({
    init: async () => {},
    sessionId: 'ses-adv',
    sessionTitle: '对抗会话',
    workspace: '/tmp/pilot',
    currentProjectId: 'p1',
    historyRevision: 1,
    sessionLoading: false,
    projects: [{ id: 'p1', name: 'pilot', folders: ['/tmp/pilot'] }],
    sessions: [{ id: 'ses-adv', title: '对抗会话', projectId: 'p1', workspace: '/tmp/pilot', status: 'RUNNING' }],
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

window.seedAdvSession();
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
  await page.evaluate(() => seedAdvSession());
  await page.locator('.conversation-thread').waitFor({ state: 'visible' });

  await page.evaluate((hostileId) => {
    const push = (event) => dispatchAdvEvent({ ...event, runId: 'run_adv', timestamp: new Date(1760000300000).toISOString() }, true);
    push({ sequence: 201, type: 'run.started', payload: { input: '对抗性 DOM 与安全验收' } });
    // 1. 含 XSS 载荷与 CSS 选择器注入字符的 commentary 块
    push({
      sequence: 202,
      type: 'assistant.block',
      payload: {
        blockId: hostileId,
        ordinal: 0,
        kind: 'text',
        revision: 1,
        settled: true,
        phase: 'commentary',
        text: 'CSS注入定位目标文本 <img src=x onerror="window.__xss=1"><script>window.__xss=2</script> [危险链接](javascript:window.__xss=3)'
      }
    });
    // 2. 作废块 + 更高 revision 复活攻击
    push({ sequence: 202, type: 'assistant.block.preview', payload: { blockId: 'run_adv:0:aborted', ordinal: 1, kind: 'text', revision: 1, delta: '作废草稿' } });
    push({ sequence: 203, type: 'assistant.block', payload: { blockId: 'run_adv:0:aborted', ordinal: 1, kind: 'text', revision: 2, settled: false, aborted: true } });
    push({ sequence: 204, type: 'assistant.block', payload: { blockId: 'run_adv:0:aborted', ordinal: 1, kind: 'text', revision: 99, settled: true, phase: 'final', text: '绝不能复活的幽灵正文' } });
    // 3. 含 XSS 载荷的最终回复块 + 乱序先到的双写 delta
    push({ sequence: 205, type: 'assistant.delta', payload: { text: '安全最终正文' } });
    push({
      sequence: 206,
      type: 'assistant.block',
      payload: {
        blockId: 'run_adv:0:final',
        ordinal: 2,
        kind: 'text',
        revision: 1,
        settled: true,
        phase: 'final',
        text: '安全最终正文 <svg onload="window.__xss=5"></svg>'
      }
    });
    push({ sequence: 207, type: 'run.completed', payload: { summary: 'done', changedFiles: [], checks: [] } });
  }, HOSTILE_BLOCK_ID);

  await page.locator('[data-block-id="run_adv:0:final"] .conversation-reply-foot:not(.is-placeholder)').waitFor({ state: 'visible' });
  await page.waitForTimeout(80);

  const security = await page.evaluate(() => {
    const thread = document.querySelector('.conversation-thread');
    const links = [...(thread?.querySelectorAll('a[href]') || [])];
    const hasJsHref = links.some(a => (a.getAttribute('href') || '').trim().toLowerCase().startsWith('javascript:'));
    const hasScript = Boolean(thread?.querySelector('script'));
    const text = thread?.textContent || '';
    return {
      xssCounter: window.__xss,
      hasJsHref,
      hasScript,
      ghostAbsent: !text.includes('绝不能复活的幽灵正文'),
      noDoubledFinal: text.split('安全最终正文').length === 2
    };
  });
  assert.equal(security.xssCounter, 0, 'XSS 载荷绝不能执行');
  assert.equal(security.hasJsHref, false, 'javascript: 伪协议链接必须被过滤');
  assert.equal(security.hasScript, false, 'DOM 中不得存在注入的 <script>');
  assert.equal(security.ghostAbsent, true, '作废块不得在更高 revision 下复活渲染');
  assert.equal(security.noDoubledFinal, true, 'delta + block 双写不得重复正文');

  // 4. CSS 选择器注入 blockId 搜索跳转：不抛 DOMException 且精准命中该块（而非 body）
  await page.evaluate(() => { store.getState().setUi({ searchOpen: true }); });
  await page.locator('#message-search-query').fill('CSS注入');
  await page.locator('.search-hit').first().click();
  await page.waitForFunction((hostileId) => {
    const matched = [...document.querySelectorAll('[data-block-id]')].find(el => el.dataset.blockId === hostileId);
    return Boolean(matched?.classList.contains('is-navigation-target')) && !document.body.classList.contains('is-navigation-target');
  }, HOSTILE_BLOCK_ID);

  // 5. 收藏按钮 500 失败恢复 + 收藏/取消收藏完整切换
  await page.evaluate(() => { window.failNextBookmark = true; });
  const bmBtn = page.locator('[data-block-id="run_adv:0:final"] .block-bookmark-action');
  await bmBtn.click();
  await page.waitForTimeout(60);
  assert.equal(await bmBtn.evaluate(el => el.classList.contains('is-done')), false, '收藏接口 500 失败后不得误亮已收藏态');

  await bmBtn.click();
  await page.waitForFunction(() => window.bookmarkOps.length === 1 && window.bookmarkOps[0].op === 'save');
  assert.equal(await bmBtn.evaluate(el => el.classList.contains('is-done')), true, '重试收藏成功后应点亮已收藏态');

  await bmBtn.click();
  await page.waitForFunction(() => window.bookmarkOps.length === 2 && window.bookmarkOps[1].op === 'delete');
  assert.equal(await bmBtn.evaluate(el => el.classList.contains('is-done')), false, '再次点击应取消收藏');

  assert.deepEqual(errors, [], `${name} 不应有任何控制台或运行时异常`);
  console.log(`${name}: PASS XSS拦截、CSS注入blockId精准跳转、作废不可复活、书签500恢复与双向切换`);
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
