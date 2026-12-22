import assert from 'node:assert/strict';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';
import { chromium } from 'playwright-core';
import { browserOptions } from './browser-options.mjs';

const root = fileURLToPath(new URL('..', import.meta.url));
const temp = await mkdtemp(join(tmpdir(), 'pilot-ide-smoke-'));

const SAMPLE_CODE = [
  'function sumArray(nums) {',
  '  let total = 0;',
  '  for (let i = 0; i < nums.length - 1; i += 1) {',
  '    const current = nums[i];',
  '    total += current;',
  '  }',
  '  return total;',
  '}',
  'console.log(sumArray([10, 20, 30]));'
].join('\n');

const SAMPLE_JAVA = [
  'package com.demo;',
  '',
  'import org.springframework.boot.SpringApplication;',
  'import org.springframework.boot.autoconfigure.SpringBootApplication;',
  '',
  'import java.util.List;',
  'import java.util.Map;',
  '',
  '@SpringBootApplication',
  'public class DemoApp {',
  '    public static void main(String[] args) {',
  '        SpringApplication.run(DemoApp.class, args);',
  '    }',
  '}'
].join('\n');

const SAMPLE_DIFF = [
  'diff --git a/src/calc.mjs b/src/calc.mjs',
  '--- a/src/calc.mjs',
  '+++ b/src/calc.mjs',
  '@@ -3,3 +3,4 @@ function sumArray(nums) {',
  '-  for (let i = 0; i < nums.length; i += 1) {',
  '-    total += nums[i];',
  '+  for (let i = 0; i < nums.length - 1; i += 1) {',
  '+    const current = nums[i];',
  '+    total += current;'
].join('\n');

const fixture = `<html lang="zh-CN" data-theme="dark"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import App from '/src/components/App.jsx';
import { useStore } from '/src/store.js';
import { useIdeStore } from '/src/lib/ide/ide-store.js';
import { api } from '/src/api.js';
import { initialThread } from '/src/thread-reducer.js';
import '/src/styles.css';

const sampleCode = ${JSON.stringify(SAMPLE_CODE)};
const sampleJava = ${JSON.stringify(SAMPLE_JAVA)};
const sampleDiff = ${JSON.stringify(SAMPLE_DIFF)};
const origFileRawUrl = api.fileRawUrl;
for (const key of Object.keys(api)) {
  if (typeof api[key] === 'function') api[key] = async () => ({});
}
if (typeof origFileRawUrl === 'function') api.fileRawUrl = origFileRawUrl;
api.files = async () => ({
  entries: [
    { name: 'src', path: 'src', dir: true },
    { name: 'calc.mjs', path: 'src/calc.mjs', dir: false },
    { name: 'DemoApp.java', path: 'src/DemoApp.java', dir: false },
    { name: 'guide.md', path: 'docs/guide.md', dir: false },
    { name: 'demo.png', path: 'docs/images/demo.png', dir: false },
    { name: 'logo.svg', path: 'assets/logo.svg', dir: false },
    { name: 'metrics.csv', path: 'data/metrics.csv', dir: false },
    { name: 'sample.bin', path: 'build/sample.bin', dir: false }
  ]
});
api.filesFlat = async () => ({
  files: ['src/calc.mjs', 'src/DemoApp.java', 'docs/guide.md', 'docs/images/demo.png', 'assets/logo.svg', 'data/metrics.csv', 'build/sample.bin']
});
api.file = async (_sid, path) => {
  if (path === 'src/DemoApp.java') return { path, content: sampleJava, sha256: 'sha-java', kind: 'text', size: sampleJava.length };
  if (path === 'docs/images/demo.png') return { path, content: '', sha256: 'sha-png', kind: 'image', binary: true, mimeType: 'image/png', size: 68 };
  if (path === 'docs/guide.md') return { path, content: '# Pilot Guide\\n\\nLive **Markdown** preview.', sha256: 'sha-md', kind: 'text', mimeType: 'text/markdown', size: 41 };
  if (path === 'assets/logo.svg') return { path, content: '<svg width="32" height="32" viewBox="0 0 32 32"><rect width="32" height="32" fill="#2563eb"/></svg>', sha256: 'sha-svg', kind: 'text', mimeType: 'image/svg+xml', size: 96 };
  if (path === 'data/metrics.csv') return { path, content: 'name,value\\nlatency,12\\nqps,450\\n', sha256: 'sha-csv', kind: 'text', mimeType: 'text/csv', size: 30 };
  if (path === 'build/sample.bin') return { path, content: '', sha256: 'sha-bin', kind: 'binary', binary: true, mimeType: 'application/octet-stream', size: 24 };
  return { path: 'src/calc.mjs', content: sampleCode, sha256: 'sha-1', kind: 'text', size: sampleCode.length };
};
api.fileDiff = async (_sid, path) => path === 'src/calc.mjs'
  ? ({ path: 'src/calc.mjs', status: 'M', diff: sampleDiff })
  : ({ path, status: 'unchanged', diff: '' });
api.changes = async () => ({ gitRepository: true, files: [{ path: 'src/calc.mjs', status: 'M', added: 3, removed: 2 }], diff: sampleDiff });
api.saveFile = async (_sid, _ws, path, content, expectedHash) => {
  if (window.__forceSaveConflictOnce && expectedHash) {
    window.__forceSaveConflictOnce = false;
    const err = new Error('conflict');
    err.status = 409;
    throw err;
  }
  window.__savedFiles[path] = content;
  return { path, size: content.length, sha256: 'sha-saved-' + Date.now() };
};
window.__savedFiles = {};
window.__forceSaveConflictOnce = false;
api.commands = async () => [];
api.results = async () => ({ items: [] });
api.schedules = async () => [];
api.notifications = async () => ({ items: [] });

useStore.setState({
  init: async () => {},
  ready: true,
  sessionId: 'ide-smoke-1',
  sessionTitle: 'IDE 烟雾验证',
  workspace: '/workspace/demo',
  projects: [],
  sessions: [],
  changeReport: { gitRepository: true, files: [{ path: 'src/calc.mjs', status: 'M', added: 3, removed: 2 }], diff: sampleDiff },
  thread: initialThread(),
  submitInput: async (text) => { window.__sentPrompts.push(text); return true; }
});
window.__sentPrompts = [];
window.__ideStore = useIdeStore;
window.__setWallpaper = (scope) => useStore.getState().setUi({
  background: { ...useStore.getState().ui.background, scope: scope ?? 'thread', mode: scope ? 'preset' : 'none', presetId: scope ? 'aurora-mist' : '' }
});
useStore.getState().setUi({ sidebarOpen: false, inspectorOpen: false, ideMode: false, themeMode: 'dark' });
createRoot(document.getElementById('root')).render(React.createElement(App));
</script></body></html>`;

const server = await createServer({
  root,
  optimizeDeps: { entries: ['index.html', 'src/components/ide/IdeWorkspace.tsx'] },
  server: { host: '127.0.0.1', port: 0, hmr: false, proxy: {} },
  plugins: [{
    name: 'ide-smoke-fixture',
    configureServer(s) {
      s.middlewares.use('/__ide', async (_req, res) => {
        res.setHeader('Content-Type', 'text/html');
        res.end(await s.transformIndexHtml('/__ide', fixture));
      });
    }
  }]
});

// 用浏览器完成颜色解析，避免依赖 color-mix 的序列化格式。
async function backgroundAlpha(page, selector) {
  return page.locator(selector).first().evaluate((element) => {
    const context = document.createElement('canvas').getContext('2d');
    context.fillStyle = getComputedStyle(element).backgroundColor;
    context.fillRect(0, 0, 1, 1);
    return context.getImageData(0, 0, 1, 1).data[3] / 255;
  });
}

async function verifyIdeWallpaper(page) {
  const editor = '.ide-cm-host .cm-editor';
  const original = await backgroundAlpha(page, editor);
  assert.equal(original, 1);
  const wallpaper = page.waitForResponse('**/wallpapers/aurora-mist.svg');
  await page.evaluate(() => window.__setWallpaper('workbench'));
  assert.ok((await wallpaper).ok());
  await page.waitForSelector('html[data-bg-scope="workbench"] .app > .pilot-bg-backdrop');
  assert.equal(await page.locator('.pilot-bg-backdrop').count(), 1);
  for (const selector of ['.stage.is-ide-mode', '.ide-workspace', '.ide-editor-shell', editor, '.is-ide-agent-pane']) {
    assert.equal(await backgroundAlpha(page, selector), 0, selector);
  }
  for (const selector of ['.ide-runbar', '.ide-left-slot', '.ide-editor-stage']) {
    const alpha = await backgroundAlpha(page, selector);
    assert.ok(alpha > 0 && alpha < 1, selector);
  }
  await page.evaluate(() => window.__setWallpaper('thread'));
  await page.waitForSelector('html[data-bg-scope="thread"] #thread-pane > .pilot-bg-backdrop');
  assert.equal(await backgroundAlpha(page, editor), original);
  assert.equal(await page.locator('.app > .pilot-bg-backdrop').count(), 0);
  await page.evaluate(() => window.__setWallpaper(null));
  await page.waitForSelector('html:not([data-bg-active])');
  assert.equal(await page.locator('.pilot-bg-backdrop').count(), 0);
  assert.equal(await backgroundAlpha(page, editor), original);
}

async function runSuite(page, label, url) {
  page.setDefaultTimeout(10000);
  const errors = [];
  let debugSseHits = 0;
  page.on('pageerror', (err) => errors.push(err.message));

  // 仅模拟后端请求，放行 Vite 加载的 /src/api/ 模块。
  await page.route((requestUrl) => requestUrl.pathname.startsWith('/api/'), (route) => route.fulfill({ json: {} }));

  await page.route('**/api/sessions/ide-smoke-1/file/raw*', async (route) => {
    const filePath = new URL(route.request().url()).searchParams.get('path') || '';
    if (filePath === 'docs/images/demo.png') {
      return route.fulfill({
        status: 200,
        contentType: 'image/png',
        body: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64')
      });
    }
    if (filePath === 'build/sample.bin') {
      return route.fulfill({
        status: 200,
        contentType: 'application/octet-stream',
        body: Buffer.concat([Buffer.from([0x7f, 0x45, 0x4c, 0x46, 0x02, 0x01, 0x01, 0x00]), Buffer.from('PILOT_BIN_HEADER')])
      });
    }
    return route.fulfill({ status: 404, body: 'not found' });
  });

  await page.route('**/api/sessions/ide-smoke-1/ide/**', async (route) => {
    const pathname = new URL(route.request().url()).pathname;
    if (pathname.endsWith('/run-configs')) {
      return route.fulfill({
        json: {
          configs: [
            { id: 'auto:spring', name: 'Spring Boot: DemoApp', kind: 'spring_boot', command: 'mvn spring-boot:run', debugKind: 'java_jdi', autoDetected: true },
            { id: 'auto:compound', name: '全栈联调（后端 + 前端）', kind: 'compound', compoundIds: ['auto:spring'], debugKind: 'none', autoDetected: true }
          ],
          activeRuns: []
        }
      });
    }
    if (pathname.endsWith('/search-everywhere')) {
      return route.fulfill({
        json: {
          query: 'calc', scope: 'all', totalMatches: 2, truncated: false,
          items: [
            { type: 'file', name: 'calc.mjs', kind: 'file', path: 'src/calc.mjs', line: 1, column: 1, score: 1000 },
            { type: 'symbol', name: 'sumArray', kind: 'function', path: 'src/calc.mjs', line: 1, column: 1, containerName: 'src/calc.mjs', score: 900 }
          ]
        }
      });
    }
    if (pathname.endsWith('/outline')) {
      return route.fulfill({
        json: { path: 'src/calc.mjs', language: 'javascript', lineCount: 9, symbols: [{ name: 'sumArray', kind: 'function', startLine: 1, endLine: 8 }] }
      });
    }
    if (pathname.endsWith('/find-in-files')) {
      return route.fulfill({
        json: {
          query: 'total', totalMatches: 2, fileCount: 1, truncated: false,
          items: [
            { path: 'src/calc.mjs', line: 2, column: 7, matchLength: 5, lineText: '  let total = 0;', beforeLines: ['function sumArray(nums) {'], afterLines: ['  for (let i = 0; i < nums.length - 1; i += 1) {'] },
            { path: 'src/calc.mjs', line: 7, column: 10, matchLength: 5, lineText: '  return total;', beforeLines: ['  }'], afterLines: ['}'] }
          ]
        }
      });
    }
    if (pathname.endsWith('/analyze-stacktrace')) {
      return route.fulfill({
        json: {
          language: 'javascript',
          summary: 'RangeError: off by one',
          causes: ['RangeError: off by one'],
          inProjectCount: 1,
          frames: [
            { raw: 'at sumArray (src/calc.mjs:5:5)', language: 'javascript', symbol: 'sumArray', fileName: 'calc.mjs', path: 'src/calc.mjs', line: 5, column: 5, inProject: true, rootCause: true },
            { raw: 'at ModuleJob.run (node:internal/modules/esm/module_job:343:25)', language: 'javascript', symbol: 'ModuleJob.run', fileName: 'module_job', path: '', line: 343, column: 25, inProject: false, rootCause: false }
          ],
          snippets: [],
          aiPrompt: 'STACKTRACE_AI_PROMPT'
        }
      });
    }
    if (pathname.endsWith('/debug/sessions')) return route.fulfill({ json: [] });
    if (pathname.endsWith('/debug/launch')) {
      return route.fulfill({
        json: {
          debugId: 'dbg-smoke', sessionId: 'ide-smoke-1', runtime: 'node', mode: 'launch', state: 'paused',
          label: 'src/calc.mjs', currentThreadId: 'main',
          currentLocation: { frameId: 'v8-hash-99999999999.1.0', name: 'sumArray', sourcePath: 'src/calc.mjs', line: 5, inProject: true }
        }
      });
    }
    if (pathname.endsWith('/debug/dbg-smoke/events')) {
      debugSseHits += 1;
      const body = debugSseHits === 1
        ? `retry: 60000\nevent: paused\ndata: ${JSON.stringify({ seq: 1, type: 'paused', debugId: 'dbg-smoke', reason: 'breakpoint', threadId: 'main', location: { frameId: 'v8-hash-99999999999.1.0', name: 'sumArray', sourcePath: 'src/calc.mjs', line: 5, inProject: true }, payload: {} })}\n\n`
        : 'retry: 60000\n: keepalive\n\n';
      return route.fulfill({
        status: 200,
        headers: { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' },
        body
      });
    }
    if (pathname.endsWith('/debug/dbg-smoke')) {
      return route.fulfill({
        json: {
          summary: { debugId: 'dbg-smoke', runtime: 'node', mode: 'launch', state: 'paused', currentThreadId: 'main', currentLocation: { frameId: 'v8-hash-99999999999.1.0', name: 'sumArray', sourcePath: 'src/calc.mjs', line: 5, inProject: true } },
          threads: [{ id: 'main', name: 'main', status: 'paused', suspended: true, current: true }],
          frames: [{ frameId: 'v8-hash-99999999999.1.0', name: 'sumArray', sourcePath: 'src/calc.mjs', line: 5, inProject: true }],
          breakpoints: {},
          recentOutput: [{ seq: 1, timestamp: 1, stream: 'stdout', text: 'debug started\n' }]
        }
      });
    }
    if (pathname.endsWith('/debug/dbg-smoke/breakpoints')) {
      return route.fulfill({ json: [{ id: 'bp-1', path: 'src/calc.mjs', line: 5, verified: true, message: '' }] });
    }
    if (pathname.endsWith('/debug/dbg-smoke/frames')) {
      return route.fulfill({ json: [{ frameId: 'v8-hash-99999999999.1.0', name: 'sumArray', sourcePath: 'src/calc.mjs', line: 5, inProject: true }] });
    }
    if (pathname.endsWith('/debug/dbg-smoke/variables')) {
      return route.fulfill({ json: [{ name: 'current', value: '10', type: 'number', expandable: false }, { name: 'total', value: '0', type: 'number', expandable: false }] });
    }
    if (pathname.endsWith('/debug/dbg-smoke/evaluate')) {
      return route.fulfill({ json: { ok: true, value: '70', type: 'number', expandable: false } });
    }
    if (pathname.endsWith('/debug/dbg-smoke/ai-snapshot')) {
      return route.fulfill({ json: { debugId: 'dbg-smoke', runtime: 'node', state: 'paused', reason: 'breakpoint', prompt: 'DEBUG_AI_SNAPSHOT_PROMPT' } });
    }
    if (pathname.endsWith('/lsp/status')) {
      return route.fulfill({
        json: {
          servers: [
            { language: 'java', status: 'running', installHint: 'brew install jdtls' },
            { language: 'typescript', status: 'available (typescript-language-server)', installHint: 'npm i -g typescript-language-server' }
          ]
        }
      });
    }
    if (pathname.endsWith('/lsp/code-actions')) {
      return route.fulfill({
        json: {
          available: true,
          language: 'java',
          actions: [{ title: "Import 'List' (java.util)", kind: 'quickfix', isPreferred: true, edits: [{ startLine: 1, startColumn: 1, endLine: 1, endColumn: 1, newText: '// auto-fix\n' }] }]
        }
      });
    }
    if (pathname.endsWith('/lsp/diagnostics')) {
      return route.fulfill({ json: { available: true, language: 'java', items: [] } });
    }
    if (pathname.endsWith('/debug/dbg-smoke/terminate')) {
      return route.fulfill({ json: { debugId: 'dbg-smoke', state: 'terminated' } });
    }
    return route.fulfill({ json: {} });
  });

  await page.goto(url, { waitUntil: 'networkidle' });
  try {
    await page.waitForSelector('#workbench-mode-ide');
  } catch (err) {
    const html = await page.evaluate(() => document.body.innerHTML.slice(0, 500)).catch(() => '');
    console.error(`[${label}] waitForSelector(#workbench-mode-ide) failed; errors=${JSON.stringify(errors)}; body=${html}`);
    throw err;
  }

  // 1. Enter IDE Mode via topbar button
  await page.click('#workbench-mode-ide');
  await page.waitForSelector('#ide-workspace');
  await page.waitForFunction(() => document.querySelector('#ide-run-config-select')?.textContent?.includes('PilotServerApplication') || document.querySelector('#ide-run-config-select')?.textContent?.includes('DemoApp'));

  // 2. Minimalist topbar & Quick Open (Mod+P & Double Shift) -> open src/calc.mjs
  assert.equal(await page.locator('#ide-btn-keymap').count(), 0, `${label}: keymap switcher should be removed`);
  assert.equal(await page.locator('#ide-btn-new-config').count(), 0, `${label}: redundant topbar +配置 button should be folded into dropdown`);
  assert.equal(await page.locator('#ide-btn-pilot-launch').count(), 0, `${label}: Pilot 启动 should be folded inside config dropdown`);
  assert.equal(await page.locator('.ide-dock-strip').count(), 0, `${label}: folded second bottom strip must be removed (S1)`);
  assert.ok(await page.locator('svg.ide-run-kind-icon').count() >= 1, `${label}: Run kind icon missing`);
  const modKey = process.platform === 'darwin' ? 'Meta' : 'Control';
  await page.keyboard.press(`${modKey}+p`);
  await page.waitForSelector('.ide-se-dialog');
  await page.fill('.ide-se-input', 'calc');
  await page.waitForSelector('.ide-se-item');
  await page.keyboard.press('Enter');
  await page.waitForSelector('.cm-editor .cm-content');
  assert.ok(await page.locator('.ide-tabbar svg.ide-file-icon').count() >= 1, `${label}: Tab file icon missing`);

  // 2a. Minimalist chrome height budget (<= 145px top chrome, <= 44px single-row runbar) & zero Tab model button
  const chromeMetrics = await page.evaluate(() => {
    const h = (sel) => document.querySelector(sel)?.getBoundingClientRect().height || 0;
    const runbarH = h('.ide-runbar');
    const totalTop = h('.topbar') + runbarH + h('.ide-tabbar') + h('.ide-editor-toolbar');
    return { runbarH, totalTop };
  });
  assert.ok(chromeMetrics.runbarH > 0 && chromeMetrics.runbarH <= 44, `${label}: .ide-runbar height must be <= 44px, got ${chromeMetrics.runbarH}`);
  assert.ok(chromeMetrics.totalTop <= 145, `${label}: top chrome height must be <= 145px, got ${chromeMetrics.totalTop}`);
  assert.equal(await page.locator('#ide-status-tab-model').count(), 0, `${label}: #ide-status-tab-model must be removed (S4)`);
  assert.equal(await page.locator('.ide-inline-hunk-widget').count(), 0, `${label}: normal Git diff must not show inline hunk widgets (S6)`);
  await verifyIdeWallpaper(page);

  // 2b. Find in Files via Mod+Shift+F + Go to Line modal + Tab context menu + Ctrl+` terminal keeps IDE mode
  await page.keyboard.press(`${modKey}+Shift+f`);
  await page.waitForSelector('#ide-find-in-files-modal');
  await page.fill('#ide-fif-input', 'total');
  await page.waitForSelector('.ide-fif-row');
  await page.waitForSelector('.ide-fif-preview-code');
  await page.keyboard.press('Enter');
  await page.waitForSelector('#ide-find-in-files-modal', { state: 'detached' });

  await page.keyboard.press('Control+Backquote');
  await page.waitForSelector('#ide-bottom-dock');
  assert.equal(await page.locator('#ide-workspace').count(), 1, `${label}: Ctrl+\` must keep IDE workspace open`);
  await page.keyboard.press('Control+Backquote');

  await page.click('.ide-editor-status button:has-text("Ln ")');
  await page.waitForSelector('#ide-goto-line-modal');
  await page.fill('#ide-goto-line-input', '7:3');
  await page.keyboard.press('Enter');
  await page.waitForSelector('#ide-goto-line-modal', { state: 'detached' });

  await page.click('.ide-tab-item', { button: 'right' });
  await page.waitForSelector('.ide-context-menu[role="menu"]');
  await page.keyboard.press('Escape');
  await page.waitForSelector('.ide-context-menu', { state: 'detached' });

  // 2c. Open Java file -> verify auto-folded import pill + gutter ▶ run popover + tab switch preserves Undo history
  await page.click('.cm-editor .cm-content');
  await page.keyboard.type('// undo-check ');
  await page.evaluate(async () => {
    await window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'src/DemoApp.java');
  });
  await page.waitForSelector('.ide-fold-pill.is-import');
  assert.match((await page.textContent('.ide-fold-pill.is-import')) || '', /4 imports/, `${label}: expected default folded 4 imports pill`);
  await page.click('.ide-fold-pill.is-import');
  await page.waitForSelector('.ide-fold-pill.is-import', { state: 'detached' });
  await page.waitForSelector('.ide-gutter-run-btn');
  await page.locator('.ide-gutter-run-btn').first().click();
  await page.waitForSelector('.ide-gutter-run-popover[role="menu"]');
  const popVisible = await page.evaluate(() => {
    const stage = document.querySelector('.ide-editor-stage')?.getBoundingClientRect();
    const pop = document.querySelector('.ide-gutter-run-popover')?.getBoundingClientRect();
    return Boolean(stage && pop && pop.top >= stage.top && pop.bottom <= stage.bottom + 8);
  });
  assert.equal(popVisible, true, `${label}: gutter run popover must anchor inside visible editor stage`);
  await page.keyboard.press('Escape');
  await page.waitForSelector('.ide-gutter-run-popover', { state: 'detached' });
  await page.click('.ide-tab-item:has-text("calc.mjs")');
  await page.waitForSelector('.cm-editor .cm-content');

  // Verify Undo stack survived tab switch + dirty close confirm + 409 conflict 3-way force save
  await page.click('.cm-editor .cm-content');
  await page.keyboard.press(`${modKey}+z`);
  await page.waitForFunction(() => !document.querySelector('.cm-editor .cm-content')?.textContent?.includes('// undo-check '));

  // Dirty close confirmation cancel keeps tab + 409 conflict force save succeeds (disable autoSave to test manual save button & dirty close dialog)
  await page.evaluate(() => window.__ideStore.getState().setAutoSave(false));
  await page.keyboard.type('// dirty-guard ');
  await page.waitForSelector('#ide-btn-save');
  await page.locator('.ide-tab-item:has-text("calc.mjs") .ide-tab-close').click();
  await page.waitForSelector('#ide-dirty-close-dialog');
  await page.click('#ide-dirty-close-cancel');
  await page.waitForSelector('#ide-dirty-close-dialog', { state: 'detached' });
  assert.equal(await page.locator('.ide-tab-item:has-text("calc.mjs")').count(), 1, `${label}: cancel dirty close must preserve tab`);

  await page.evaluate(() => { window.__forceSaveConflictOnce = true; });
  await page.click('#ide-btn-save');
  await page.waitForSelector('.ide-editor-banner.is-conflict');
  assert.equal(await page.locator('.ide-editor-banner.is-conflict button:has-text("对比差异")').count(), 1);
  assert.equal(await page.locator('.ide-editor-banner.is-conflict button:has-text("覆盖保存")').count(), 1);
  assert.equal(await page.locator('.ide-editor-banner.is-conflict button:has-text("重新加载")').count(), 1);
  await page.click('.ide-editor-banner.is-conflict button:has-text("覆盖保存")');
  await page.waitForSelector('.ide-editor-banner.is-conflict', { state: 'detached' });
  await page.evaluate(() => window.__ideStore.getState().setAutoSave(true));
  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'src/calc.mjs', { reload: true }));
  await page.waitForSelector('.cm-editor .cm-content');

  // 2c-ii. Verify seamless active tab (no inner box border) + vertical mouse wheel scrolls overflowing tabbar horizontally + overflow dropdown
  const activeTabBorder = await page.evaluate(() => {
    const btn = document.querySelector('.ide-tab-btn.is-active');
    return btn ? getComputedStyle(btn).borderTopWidth : '';
  });
  assert.equal(activeTabBorder, '0px', `${label}: active tab inner button must have 0px border`);
  const wheelScrolled = await page.evaluate(async () => {
    const ide = window.__ideStore.getState();
    const extra = [
      'src/AcquisitionImportBatch.java', 'src/AcquisitionImportResult.java',
      'src/ProspectService.java', 'src/OpportunityController.java',
      'order-service/pom.xml', 'payment-service/pom.xml'
    ];
    for (const p of extra) await ide.openFile('ide-smoke-1', '/workspace/demo', p);
    ide.setActiveTab('src/calc.mjs');
    await new Promise((r) => setTimeout(r, 80));
    const track = document.querySelector('.ide-tabbar-track');
    if (!track) return { overflow: false, delta: 0 };
    track.scrollLeft = 0;
    const before = track.scrollLeft;
    track.dispatchEvent(new WheelEvent('wheel', { deltaY: 160, deltaX: 0, bubbles: true, cancelable: true }));
    const after = track.scrollLeft;
    return { overflow: track.scrollWidth > track.clientWidth, delta: after - before };
  });
  assert.equal(wheelScrolled.overflow, true, `${label}: expected overflowing tabbar track`);
  assert.ok(wheelScrolled.delta > 0, `${label}: vertical mouse wheel deltaY must scroll tabbar horizontally (delta=${wheelScrolled.delta})`);
  await page.waitForSelector('#ide-tabbar-overflow-btn');
  await page.click('#ide-tabbar-overflow-btn');
  await page.waitForSelector('.ide-tabbar-overflow-menu');
  await page.keyboard.press('Escape');
  await page.waitForSelector('.ide-tabbar-overflow-menu', { state: 'detached' });
  await page.evaluate(() => {
    const ide = window.__ideStore.getState();
    for (const p of [
      'src/AcquisitionImportBatch.java', 'src/AcquisitionImportResult.java',
      'src/ProspectService.java', 'src/OpportunityController.java',
      'order-service/pom.xml', 'payment-service/pom.xml'
    ]) ide.closeTab(p);
    ide.setActiveTab('src/calc.mjs');
  });
  await page.waitForSelector('.cm-editor .cm-content');

  // 2d. Verify Pilot-only inline hunk review (activates when marked in pilotReviewPaths) + LSP status indicator
  assert.equal(await page.locator('.ide-hunk-review-banner').count(), 0, `${label}: hunk banner hidden before Pilot review`);
  await page.evaluate(() => window.__ideStore.getState().markPilotReviewPaths(['src/calc.mjs']));
  await page.waitForSelector('.ide-hunk-review-banner');
  await page.waitForSelector('.ide-inline-hunk-widget');
  await page.click('.ide-inline-hunk-btn.is-accept');
  await page.waitForSelector('.ide-inline-hunk-widget', { state: 'detached' });
  await page.waitForSelector('#ide-status-lsp');

  // 3. Verify Side-by-Side Diff via single Diff button + back to Code + Gutter breakpoint
  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'src/calc.mjs', { reload: true }));
  await page.waitForSelector('#ide-btn-diff-toggle');
  await page.click('#ide-btn-diff-toggle');
  await page.waitForSelector('.cm-mergeView');
  await page.click('.ide-mode-group button:has-text("代码")');
  await page.waitForSelector('.cm-mergeView', { state: 'detached' });
  await page.waitForSelector('.cm-ide-bp-gutter');
  const pos = await page.evaluate(() => {
    const gutter = document.querySelector('.cm-ide-bp-gutter');
    const lineEl = document.querySelectorAll('.cm-line')[4];
    if (!gutter || !lineEl) return null;
    const g = gutter.getBoundingClientRect();
    const l = lineEl.getBoundingClientRect();
    return { x: g.left + g.width / 2, y: l.top + l.height / 2 };
  });
  assert.ok(pos, `${label}: breakpoint gutter rect missing`);
  await page.mouse.click(pos.x, pos.y);
  await page.waitForSelector('.ide-bp-dot');

  // 4. Topbar Debug / Attach & Status Bar Debug are directly visible; Launch Debug -> paused line + Evaluate + AI Snapshot
  await page.waitForSelector('#ide-btn-debug');
  await page.waitForSelector('#ide-btn-attach');
  await page.waitForSelector('#ide-status-dock-debug');
  assert.equal(await page.locator('#ide-btn-debug').isVisible(), true, `${label}: #ide-btn-debug must be directly visible`);
  assert.equal(await page.locator('#ide-btn-attach').isVisible(), true, `${label}: #ide-btn-attach must be directly visible`);
  assert.equal(await page.locator('#ide-status-dock-debug').isVisible(), true, `${label}: #ide-status-dock-debug must be directly visible`);
  await page.click('#ide-btn-attach');
  await page.click('.ide-attach-popover button:has-text("直接启动 (Launch)")');
  assert.equal(await page.inputValue('#ide-debug-launch-script'), 'src/calc.mjs');
  await page.click('#ide-debug-popover-submit');
  await page.waitForSelector('.cm-ide-paused-line');
  await page.waitForSelector('#ide-dock-tab-debug');
  await page.waitForSelector('.ide-frame-row');
  await page.waitForSelector('.ide-var-row');
  const frameHeader = await page.textContent('.ide-debug-col-meta');
  assert.equal(frameHeader?.trim(), '#0 · sumArray', `${label}: expected clean frame header, got ${frameHeader}`);
  await page.fill('.ide-eval-input', 'current * 7');
  await page.keyboard.press('Enter');
  await page.waitForFunction(() => document.querySelector('.ide-debug-col:nth-child(3)')?.textContent?.includes('70'));
  await page.click('#ide-dbg-ai-snapshot');
  await page.waitForFunction(() => window.__sentPrompts.includes('DEBUG_AI_SNAPSHOT_PROMPT'));
  await page.evaluate(() => window.__ideStore.getState().controlDebugSession('ide-smoke-1', 'terminate'));
  await page.waitForFunction(() => window.__ideStore.getState().activeDebugId === null);

  // 5. StackTrace tab via on-demand + menu (must not be clipped by .ide-dock-tabs) separates project vs external frames
  await page.click('#ide-dock-more-btn');
  await page.waitForSelector('.ide-dock-more-menu');
  const moreMenuCheck = await page.evaluate(() => {
    const more = document.querySelector('.ide-dock-more');
    const menu = document.querySelector('.ide-dock-more-menu');
    const item = document.querySelector('#ide-dock-open-stacktrace');
    const rect = menu?.getBoundingClientRect();
    const itemRect = item?.getBoundingClientRect();
    return {
      insideTabs: Boolean(more?.closest('.ide-dock-tabs')),
      menuHeight: rect?.height ?? 0,
      itemHeight: itemRect?.height ?? 0
    };
  });
  assert.equal(moreMenuCheck.insideTabs, false, `${label}: .ide-dock-more must not sit inside .ide-dock-tabs`);
  assert.ok(moreMenuCheck.menuHeight >= 24 && moreMenuCheck.itemHeight >= 20, `${label}: .ide-dock-more-menu must not be clipped`);
  await page.click('#ide-dock-open-stacktrace');
  await page.fill('#ide-stacktrace-textarea', 'RangeError\n at sumArray (src/calc.mjs:5:5)');
  await page.click('#ide-stacktrace-analyze-btn');
  await page.waitForSelector('.ide-st-frame.is-project');
  assert.equal(await page.locator('.ide-st-frame.is-project').count(), 1);
  assert.match((await page.textContent('.ide-st-ext-toggle')) || '', /\(1\)/);

  // 5b. Multi-format IDE viewers (Image PNG, Markdown split/preview/code, SVG live, CSV table, Binary Hex/Magic)
  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'docs/images/demo.png'));
  await page.waitForFunction(() => {
    const img = document.querySelector('.ide-preview-pane[data-preview-category="image"] img.upv-image');
    return Boolean(img && img.complete && img.naturalWidth === 1);
  });
  const pngStatus = (await page.textContent('.ide-editor-status')) || '';
  assert.equal(pngStatus.includes('Ln '), false, `${label}: image file status bar must hide cursor position`);
  assert.ok(pngStatus.includes('只读预览'), `${label}: image file status bar must show readonly preview`);
  assert.equal(await page.locator('.ide-editor-toolbar button:has-text("保存")').count(), 0, `${label}: image toolbar must hide save button`);

  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'docs/guide.md'));
  await page.waitForSelector('.ide-stage-split.is-split .ide-preview-pane[data-preview-category="markdown"] .ide-md-preview');
  await page.waitForFunction(() => document.querySelector('.ide-md-preview')?.textContent?.includes('Pilot Guide'));
  assert.equal(await page.locator('.ide-editor-pane .cm-editor').isVisible(), true);
  await page.click('.ide-mode-group button:has-text("预览")');
  await page.waitForSelector('.ide-editor-pane.is-hidden', { state: 'attached' });
  assert.equal(await page.locator('.ide-editor-pane').isVisible(), false);
  assert.equal(await page.locator('.ide-md-preview').isVisible(), true);
  await page.click('.ide-mode-group button:has-text("源码")');
  await page.waitForSelector('.ide-preview-pane', { state: 'detached' });
  assert.equal(await page.locator('.ide-editor-pane .cm-editor').isVisible(), true);

  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'assets/logo.svg'));
  await page.waitForFunction(() => {
    const split = document.querySelector('.ide-stage-split.is-split');
    const img = document.querySelector('.ide-preview-pane[data-preview-category="svg"] img.upv-image');
    return Boolean(split && img && img.complete && img.naturalWidth > 0);
  });

  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'data/metrics.csv'));
  await page.waitForFunction(() => document.querySelector('.ide-preview-pane[data-preview-category="tabular"] table')?.textContent?.includes('latency'));

  await page.evaluate(() => window.__ideStore.getState().openFile('ide-smoke-1', '/workspace/demo', 'build/sample.bin'));
  await page.waitForFunction(() => {
    const row = document.querySelector('.ide-preview-pane[data-preview-category="binary"] .ide-hex-row');
    const bar = document.querySelector('.ide-preview-pane[data-preview-category="binary"] .ide-preview-subbar');
    return Boolean(row?.textContent?.includes('7f 45 4c 46') && bar?.textContent?.includes('ELF'));
  });

  // 6. Clean exit back to Chat mode
  await page.click('#workbench-mode-chat');
  await page.waitForSelector('#ide-workspace', { state: 'detached' });
  assert.deepEqual(errors, [], `${label}: unexpected page errors: ${errors.join('; ')}`);
  console.log(`[ide-e2e-smoke] ${label}: PASS`);
}

let browser;
let electron;
try {
  await server.listen();
  const { port } = server.httpServer.address();
  const url = `http://127.0.0.1:${port}/__ide`;

  browser = await chromium.launch(browserOptions());
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  await runSuite(page, 'Chromium', url);
  await ctx.close();

} finally {
  if (browser) await browser.close().catch(() => {});
  await server.close();
}
