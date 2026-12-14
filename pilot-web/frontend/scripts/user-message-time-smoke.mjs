import assert from 'node:assert/strict';
import { build, preview } from 'vite';
import { chromium } from 'playwright-core';
import { browserOptions, artifactDirectory } from './browser-options.mjs';
import { mkdtemp, writeFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

// 用户长消息展开后的收起方式与底部发送时间：真实浏览器里点一下就得看到效果。
const root = fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(artifactDirectory(), 'pilot-user-message-'));
const entry = `.user-message-${process.pid}.html`;
const file = join(root, entry);

const fixture = `<html lang="zh-CN"><head><meta charset="UTF-8"><title>用户消息时间与收起</title><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import App from '/src/components/App.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import '/src/styles.css';

document.documentElement.dataset.theme = 'dark';
window.store = useStore;
for (const name of Object.keys(api)) if (typeof api[name] === 'function') api[name] = async () => ({});
api.files = async () => ({ entries: [] });
api.results = async () => ({ items: [] });
api.schedules = async () => [];
api.worktreeInfo = async () => ({ branch: 'master' });

const long = Array.from({ length: 8 }, (_, i) => \`第 \${i + 1} 段：说明用户消息展开后的收起方式与底部发送时间，并列出已跑的测试与未验证的范围。\`).join('\\n');
useStore.setState({
  init: async () => {},
  sessionId: 'user-message-fixture',
  sessionTitle: '用户消息发送时间',
  workspace: '/workspace/pilot',
  running: false,
  projects: [{ id: 'pilot', name: 'pilot', folders: ['/workspace/pilot'] }],
  sessions: [{ sessionId: 'user-message-fixture', title: '用户消息发送时间', projectId: 'pilot', status: 'COMPLETED' }],
  thread: {
    ...useStore.getState().thread,
    rows: [{ type: 'user', key: 'u1', sequence: 1, text: long, attachments: [], imagePositions: [], at: new Date(2026, 11, 14, 8, 38).getTime(), start: 1, end: 1 }],
    history: { ...useStore.getState().thread.history, hasMore: false, loading: false }
  }
});
createRoot(document.getElementById('root')).render(React.createElement(App));
</script></body></html>`;

try {
  await writeFile(file, fixture);
  await build({ root, build: { outDir: output, emptyOutDir: false, rollupOptions: { input: file } } });
} finally {
  await rm(file, { force: true });
}
const server = await preview({ root, build: { outDir: output }, preview: { host: '127.0.0.1', port: 0, proxy: {} } });
const url = `http://127.0.0.1:${server.httpServer.address().port}/${entry}`;

let browser;
try {
  browser = await chromium.launch(browserOptions({ headless: true }));
  const page = await browser.newPage();
  page.setDefaultTimeout(8000);
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  await page.setViewportSize({ width: 1280, height: 860 });
  await page.goto(url);

  const peek = page.locator('.msg-user .msg-peek');
  await peek.waitFor();
  assert.equal(await page.locator('.msg-user .msg-time').innerText(), '08:38', '折叠态也要显示发送时间');

  await peek.click();
  await page.locator('.msg-user .bubble').waitFor();
  assert.equal(await page.locator('.msg-peek').count(), 0, '展开后预览折叠起来');
  assert.equal(await page.locator('.msg-user .msg-time').innerText(), '08:38', '展开态仍显示发送时间');

  // 点消息内部（正文）不收起
  await page.locator('.msg-user .bubble').click();
  await page.waitForTimeout(100);
  assert.equal(await page.locator('.msg-user .bubble').count(), 1, '点消息内部保持展开');

  // 点消息外任意位置自动收起，不用再找「收起」按钮
  await page.mouse.click(30, 120);
  await page.locator('.msg-user .msg-peek').waitFor();
  assert.equal(await page.locator('.msg-user .bubble').count(), 0, '点别处自动收起');

  assert.deepEqual(errors, []);
  console.log('用户消息：折叠/展开态都显示 08:38，点消息外自动收起、点内部保持展开');
} finally {
  await browser?.close();
  await new Promise((resolve) => server.httpServer.close(resolve));
}
