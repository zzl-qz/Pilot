import assert from 'node:assert/strict';
import { cp, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { build, preview } from 'vite';
import { chromium } from 'playwright-core';
import { browserOptions } from './browser-options.mjs';

const root = fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'pilot-rich-ui-e2e-'));
const entry = `.rich-ui-e2e-${process.pid}.html`;
const file = join(root, entry);

const widgetHtml = [
  '<div id="app" style="display:grid;gap:10px;">',
  '  <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">',
  '    <button id="inc" type="button">计数：0</button>',
  '    <button id="toggle-more" type="button">展开详情</button>',
  '    <span id="theme-tag">theme:init</span>',
  '  </div>',
  '  <canvas id="chart" width="180" height="48"></canvas>',
  '  <svg id="badge" width="60" height="24" viewBox="0 0 60 24"><rect x="2" y="2" width="56" height="20" rx="6" fill="var(--pilot-accent)"></rect></svg>',
  '  <div id="sec-report">checking</div>',
  '  <div id="extra" style="display:none;height:180px;padding:12px;">扩展内容区域</div>',
  '</div>',
  '<script>',
  '  let count = 0;',
  '  const inc = document.getElementById("inc");',
  '  const extra = document.getElementById("extra");',
  '  const toggleMore = document.getElementById("toggle-more");',
  '  const themeTag = document.getElementById("theme-tag");',
  '  const canvas = document.getElementById("chart");',
  '  const ctx = canvas.getContext("2d");',
  '  ctx.fillStyle = "#3b82f6";',
  '  ctx.fillRect(0, 0, 120, 40);',
  '  inc.addEventListener("click", () => { count += 1; inc.textContent = "计数：" + count; });',
  '  toggleMore.addEventListener("click", () => {',
  '    const open = extra.style.display === "none";',
  '    extra.style.display = open ? "block" : "none";',
  '    toggleMore.textContent = open ? "收起详情" : "展开详情";',
  '  });',
  '  const syncTag = () => { themeTag.textContent = "theme:" + (document.documentElement.dataset.theme || "unknown"); };',
  '  syncTag();',
  '  window.addEventListener("pilot:theme-change", (e) => { themeTag.textContent = "theme:" + e.detail.theme; });',
  '  const checks = { parentBlocked: false, storageBlocked: false, cookieBlocked: false, fetchBlocked: false };',
  '  try { void window.parent.document.title; window.parent.__sandboxEscaped = true; } catch { checks.parentBlocked = true; }',
  '  try { window.localStorage.setItem("pilot_escape", "1"); } catch { checks.storageBlocked = true; }',
  '  try { document.cookie = "a=1"; if (!document.cookie) checks.cookieBlocked = true; } catch { checks.cookieBlocked = true; }',
  '  fetch("https://example.invalid/ping").then(() => { checks.fetchBlocked = false; }, () => { checks.fetchBlocked = true; }).finally(() => {',
  '    document.getElementById("sec-report").textContent = JSON.stringify(checks);',
  '  });',
  '</script>'
].join('\n');

const assistantWidgetMarkdown = [
  '已生成交互式实时组件：',
  '',
  '```html-widget title="交互计数器"',
  widgetHtml,
  '```',
  '',
  '可直接点击内部按钮体验交互。'
].join('\n');

const serializedWidgetMd = JSON.stringify(assistantWidgetMarkdown).replace(/</g, '\\u003c');
const fixture = `<html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Pilot Rich UI E2E</title><link rel="icon" href="data:,"></head><body><div id="root"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import App from '/src/components/App.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import { setMarkdownContext, setMarkdownNotifier } from '/src/lib/content/markdown-render.js';
import '/src/styles.css';

window.store = useStore;
window.api = api;
window.submittedInputs = [];
window.answeredQuestions = [];
window.cancelCalls = 0;

document.documentElement.dataset.theme = 'dark';
document.documentElement.dataset.accent = 'sky';
for (const k of Object.keys(api)) if (typeof api[k] === 'function') api[k] = async () => ({});
api.schedules = api.bookmarks = api.skillDrafts = async () => [];
api.workProducts = async () => ([
  {
    id: 'wp-html-1',
    title: '交互报表原型',
    summary: '可直接交互筛选的 HTML 交付产物',
    filename: 'dashboard.html',
    bytes: 2048,
    createdAt: '2026-12-07T10:00:00Z',
    sources: []
  }
]);
api.productPreview = async () => ({
  format: 'html',
  text: '<!doctype html><html><body><button id="wp-btn">待筛选</button><script>var wp_btn=document.getElementById("wp-btn");wp_btn.onclick=()=>wp_btn.textContent="已筛选";\\u003c/script></body></html>',
  notice: '保存时的 HTML 快照',
  truncated: false
});
api.queue = async () => ({ items: [] });
api.worktreeInfo = async () => ({ branch: 'local/wave2-div4-rich-ui' });
api.files = async () => ({ entries: [] });

setMarkdownNotifier((text) => useStore.getState().showNotice(text));
setMarkdownContext({
  getWorkspace: () => useStore.getState().workspace,
  openFile: (path, line) => useStore.getState().openPreview(path, line),
  openSandboxModal: (payload) => useStore.getState().setUi({ sandboxModal: payload }),
  openSandboxPanel: ({ source, title, fileName, centerSvg }) => {
    const virtualPath = String(fileName || ((title || 'canvas') + '.' + (centerSvg ? 'svg' : 'html'))).trim();
    useStore.setState((draft) => {
      draft._previewRequest = (draft._previewRequest || 0) + 1;
      draft._previewLoading = false;
      draft._previewLine = null;
      draft.ui.previewPath = virtualPath;
      draft.ui.previewEdit = false;
      draft.ui.inspectorTab = 'preview';
      draft.ui.inspectorOpen = true;
      draft.ui.reviewExpanded = false;
      draft._previewData = {
        path: virtualPath,
        size: source.length,
        binary: false,
        truncated: false,
        content: source,
        kind: 'text',
        mimeType: centerSvg ? 'image/svg+xml' : 'text/html',
        structured: null,
        sha256: ''
      };
    });
  }
});

const mkBlock = (id, runId, text) => ({ blockId: id, runId, ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text });
const widgetMd = ${serializedWidgetMd};
const initialRows = [
  { type: 'user', key: 'u1', sequence: 1, text: '做一个带交互按钮与 Canvas 的安全沙箱组件。' },
  {
    type: 'turn',
    key: 't1',
    runIds: ['r1'],
    tools: [],
    blocks: [mkBlock('r1:0:0', 'r1', widgetMd)],
    reply: { text: widgetMd, live: false },
    stats: { startedAt: 1000, finishedAt: 2500, modelRequests: 1, inputTokens: 1200, outputTokens: 280, contextTokens: 1480, contextLimit: 200000, exact: true }
  }
];

useStore.setState({
  init: async () => {},
  ready: true,
  sessionId: 'e2e-rich-1',
  sessionTitle: '富交互与计划评审 E2E',
  workspace: '/workspace/pilot',
  sessions: [{ id: 'e2e-rich-1', title: '富交互与计划评审 E2E', projectId: 'pilot', status: 'COMPLETED', isBlank: false }],
  projects: [{ id: 'pilot', name: 'pilot', folders: ['/workspace/pilot'] }],
  settingsData: { model: 'gpt-5' },
  thread: { ...useStore.getState().thread, rows: initialRows, history: { ...useStore.getState().thread.history, hasMore: false } },
  submitInput: async (text, attachments, imagePositions, options) => {
    window.submittedInputs.push({ text, options, modeInUi: useStore.getState().ui.executionMode });
    if (window.failNextSubmit) {
      window.failNextSubmit = false;
      return false;
    }
    return true;
  },
  answerQuestion: async (callId, choice) => {
    window.answeredQuestions.push({ callId, choice });
    useStore.setState((draft) => { delete draft.pendingQuestions[callId]; });
    return true;
  },
  cancelRun: async () => { window.cancelCalls += 1; }
});
useStore.getState().setUi({ themeMode: 'dark', accent: 'sky', inspectorOpen: false, executionMode: 'act' });

createRoot(document.getElementById('root')).render(React.createElement(App));
</script></body></html>`;

let server;
let browser;
try {
  await writeFile(file, fixture);
  try {
    await build({ root, build: { outDir: output, emptyOutDir: false, rollupOptions: { input: file } } });
  } finally {
    await rm(file, { force: true });
  }
  await cp(join(root, '../src/main/resources/static/fonts'), join(output, 'fonts'), { recursive: true });
  server = await preview({ root, build: { outDir: output }, preview: { host: '127.0.0.1', port: 0, proxy: {} } });
  const url = `http://127.0.0.1:${server.httpServer.address().port}/${entry}`;

  browser = await chromium.launch(browserOptions({ headless: true }));
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  const errors = [];
  page.on('pageerror', (err) => errors.push(err.message));
  page.setDefaultTimeout(10_000);
  await page.route('**/api/**', (route) => route.fulfill({ json: {} }));

  await page.goto(url);
  await page.waitForFunction(() => Boolean(window.store?.getState?.().ready));
  await page.evaluate(() => document.fonts?.ready);

  // =========================================================================
  // 1. Generative UI 安全沙箱：交互点击 + 越权/存储/外连阻断 + 防伪造消息 + 自适应高度 + 主题同步 + 全屏
  // =========================================================================
  const iframe = page.locator('.md-code.is-sandbox iframe.pilot-sandbox-iframe').first();
  await iframe.waitFor();
  await page.locator('.md-code.is-sandbox iframe.pilot-sandbox-iframe[data-sandbox-ready="true"]').first().waitFor();
  assert.equal(await iframe.getAttribute('sandbox'), 'allow-scripts', '沙箱严禁 allow-same-origin/allow-top-navigation');
  assert.equal(await iframe.getAttribute('referrerpolicy'), 'no-referrer');

  const frame = page.frameLocator('.md-code.is-sandbox iframe.pilot-sandbox-iframe').first();
  await frame.locator('#sec-report').filter({ hasText: 'parentBlocked' }).waitFor();

  // 点击交互组件内部按钮，验证状态真实生效
  await frame.locator('#inc').click();
  assert.equal(await frame.locator('#inc').innerText(), '计数：1');
  await frame.locator('#inc').click();
  assert.equal(await frame.locator('#inc').innerText(), '计数：2');

  // 验证 Canvas 与 SVG 渲染正常
  const canvasDrawn = await frame.locator('#chart').evaluate((el) => {
    const ctx = el.getContext('2d');
    const px = ctx.getImageData(20, 20, 1, 1).data;
    return px[2] > 200 && px[3] === 255;
  });
  assert.equal(canvasDrawn, true, 'Canvas 必须真实绘制像素');
  assert.equal(await frame.locator('#badge rect').count(), 1, 'SVG 节点必须正确渲染');

  // 验证安全隔离：parent.document / localStorage / cookie / 外连 fetch 全部被严格阻断
  await page.waitForFunction(async () => {
    const el = document.querySelector('.md-code.is-sandbox iframe');
    return Boolean(el);
  });
  await frame.locator('#sec-report').filter({ hasText: 'parentBlocked' }).waitFor();
  const secReport = JSON.parse(await frame.locator('#sec-report').innerText());
  assert.equal(secReport.parentBlocked, true, '沙箱访问 window.parent.document 必须被阻断');
  assert.equal(secReport.storageBlocked, true, '沙箱访问 localStorage 必须被阻断');
  assert.equal(secReport.cookieBlocked, true, '沙箱读写 document.cookie 必须被阻断');
  assert.equal(secReport.fetchBlocked, true, '沙箱外部 fetch 必须被 CSP 阻断');
  assert.equal(await page.evaluate(() => window.__sandboxEscaped), undefined, '父页面不能被沙箱脚本污染');

  // 验证自适应高度：点击展开详情后 iframe 自动增高，且不产生外层双滚动条
  const heightBefore = await iframe.evaluate((el) => parseInt(el.style.height || '0', 10) || el.getBoundingClientRect().height);
  await frame.locator('#toggle-more').click();
  await page.waitForFunction(
    (prev) => parseInt(document.querySelector('.md-code.is-sandbox iframe')?.style.height || '0', 10) > prev + 100,
    heightBefore
  );
  const heightExpanded = await iframe.evaluate((el) => parseInt(el.style.height || '0', 10));
  assert.ok(heightExpanded > heightBefore + 100, `自适应高度应增高：${heightBefore} -> ${heightExpanded}`);

  // 伪造同源 postMessage 尝试篡改高度必须被忽略
  const widgetId = await page.locator('.pilot-sandbox-stage').first().getAttribute('data-sandbox-id');
  await page.evaluate((id) => {
    window.postMessage({ channel: 'pilot.sandbox.v1', widgetId: id, type: 'resize', height: 620 }, '*');
  }, widgetId);
  await page.waitForTimeout(150);
  const heightAfterSpoof = await iframe.evaluate((el) => parseInt(el.style.height || '0', 10));
  assert.equal(heightAfterSpoof, heightExpanded, `伪造 postMessage 不能篡改沙箱高度：${heightExpanded} vs ${heightAfterSpoof}`);
  assert.notEqual(heightAfterSpoof, 620);

  // 实时深/浅色主题同步：切换到浅色后组件内部收到通知，且先前点击状态「计数：2」100% 保留不重建
  assert.equal(await frame.locator('#theme-tag').innerText(), 'theme:dark');
  await page.evaluate(() => window.store.getState().setTheme('light'));
  await frame.locator('#theme-tag').filter({ hasText: 'theme:light' }).waitFor();
  assert.equal(await frame.locator('#inc').innerText(), '计数：2', '主题切换不能销毁重建 iframe 丢失状态');

  // 验证工具栏：源码切换与全屏预览弹层
  const codeCard = page.locator('.md-code.is-sandbox').first();
  await codeCard.getByRole('button', { name: '源码', exact: true }).click();
  assert.equal(await codeCard.locator('pre').isVisible(), true);
  await codeCard.getByRole('button', { name: '预览', exact: true }).click();
  assert.equal(await iframe.isVisible(), true);

  await codeCard.getByRole('button', { name: '全屏', exact: true }).click();
  const fullModal = page.locator('#sandbox-preview-modal');
  await fullModal.waitFor();
  const fullIframe = fullModal.locator('iframe.pilot-sandbox-iframe');
  await fullModal.locator('iframe.pilot-sandbox-iframe[data-sandbox-ready="true"]').waitFor();
  assert.equal(await fullIframe.getAttribute('sandbox'), 'allow-scripts');
  const fullTitleText = (await fullModal.locator('.pilot-dialog-header h1').innerText()).trim();
  const fullBarTitleText = (await fullModal.locator('.pilot-sandbox-bar .pilot-sandbox-title').innerText()).trim();
  assert.equal(fullBarTitleText, '', `全屏弹窗工具栏不应重复显示标题 (${fullTitleText})`);
  const [dialogContentBox, modalIframeBox] = await Promise.all([
    fullModal.locator('.pilot-dialog-content').boundingBox(),
    fullIframe.boundingBox()
  ]);
  assert.ok(dialogContentBox && modalIframeBox, '全屏弹窗与沙箱 iframe 几何尺寸应可读');
  assert.ok(
    modalIframeBox.width >= dialogContentBox.width * 0.92,
    `全屏沙箱 iframe 宽度必须占满弹窗 >= 92%，实测 ${modalIframeBox.width} / ${dialogContentBox.width}`
  );
  assert.ok(modalIframeBox.height >= 360, `全屏沙箱 iframe 高度应充足，实测 ${modalIframeBox.height}`);
  console.log(`fullscreen modal geometry: iframe=${Math.round(modalIframeBox.width)}x${Math.round(modalIframeBox.height)} / content=${Math.round(dialogContentBox.width)}x${Math.round(dialogContentBox.height)} (${((modalIframeBox.width / dialogContentBox.width) * 100).toFixed(1)}%)`);
  await page.keyboard.press('Escape');
  await fullModal.waitFor({ state: 'hidden' });

  // 验证对话内联「在右侧画布打开」无需工作区落盘直接加载交互预览画布
  await codeCard.getByRole('button', { name: '在右侧画布打开', exact: true }).click();
  const sideCanvasFrame = page.frameLocator('#panel-preview iframe.pilot-sandbox-iframe');
  await sideCanvasFrame.locator('#inc').waitFor();
  await page.evaluate(() => window.store.getState().setUi({ inspectorOpen: false }));

  // 1B. 真实浏览器验证注释包裹 <html><head> 的 CSP 绕过攻击仍被严格阻断
  await page.evaluate(() => {
    const attackMd = '```html-widget\n<!-- <html><head> --><body><div id="bypass-res">checking</div><script>fetch("https://evil.example/bypass").then(()=>{document.getElementById("bypass-res").textContent="EXPLOITED";},()=>{document.getElementById("bypass-res").textContent="BLOCKED";});</script></body>\n```';
    window.store.setState((s) => ({
      thread: {
        ...s.thread,
        rows: [
          ...s.thread.rows,
          {
            type: 'turn',
            key: 't-bypass',
            runIds: ['r-bypass'],
            tools: [],
            blocks: [{ blockId: 'r-bypass:0:0', runId: 'r-bypass', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: attackMd }],
            reply: { text: attackMd, live: false },
            stats: null
          }
        ]
      }
    }));
  });
  const bypassFrame = page.frameLocator('[data-row-key="t-bypass"] iframe.pilot-sandbox-iframe');
  await bypassFrame.locator('#bypass-res').filter({ hasText: 'BLOCKED' }).waitFor();

  // =========================================================================
  // 2. PreviewPanel HTML 文件复用同一安全沙箱能力
  // =========================================================================
  await page.evaluate(() => {
    window.store.getState().setUi({ inspectorOpen: true, inspectorTab: 'preview', previewPath: 'demo/widget.html' });
    window.store.setState({
      _previewData: {
        path: 'demo/widget.html',
        kind: 'text',
        size: 180,
        binary: false,
        truncated: false,
        content: '<!doctype html><html><body><button id="pbtn">未点击</button><script>pbtn.onclick=()=>pbtn.textContent="已点击";</script></body></html>'
      }
    });
  });
  const previewFrame = page.frameLocator('#panel-preview iframe.pilot-sandbox-iframe');
  await page.locator('#panel-preview iframe.pilot-sandbox-iframe[data-sandbox-ready="true"]').waitFor();
  // 等待右侧工作区面板展开的宽度过渡与动画彻底落稳后再点击沙箱内按钮，避免宿主位移错位
  await page.evaluate(() => { window.__prevSandboxFrameRect = ''; });
  await page.waitForFunction(() => {
    const panel = document.querySelector('.activity.inspector');
    if (panel?.getAnimations().some((animation) => animation.playState === 'running')) return false;
    const r = document.querySelector('#panel-preview iframe.pilot-sandbox-iframe')?.getBoundingClientRect();
    if (!r || r.width < 100) return false;
    const cur = `${Math.round(r.left)}:${Math.round(r.top)}:${Math.round(r.width)}`;
    const settled = window.__prevSandboxFrameRect === cur;
    window.__prevSandboxFrameRect = cur;
    return settled;
  }, { polling: 80 });
  await previewFrame.locator('#pbtn').waitFor();
  assert.equal(await page.locator('#panel-preview iframe.pilot-sandbox-iframe').getAttribute('sandbox'), 'allow-scripts');
  assert.equal(await page.locator('#panel-preview .panel-toolbar #preview-path').count(), 0, 'Preview 顶栏默认态不暴露裸文件路径输入框');
  await previewFrame.locator('#pbtn').click();
  assert.equal(await previewFrame.locator('#pbtn').innerText(), '已点击');
  await page.locator('#panel-preview').getByRole('button', { name: '360px', exact: true }).click();
  await page.locator('#panel-preview .preview-stage.is-mobile-viewport').waitFor();
  await page.locator('#panel-preview').getByRole('button', { name: '自适应', exact: true }).click();
  await page.locator('#panel-preview .preview-switcher-btn').click();
  await page.locator('#panel-preview .preview-dropdown #preview-path').waitFor();
  await page.keyboard.press('Escape');
  await page.locator('#panel-preview .preview-dropdown').waitFor({ state: 'hidden' });
  await page.locator('#panel-preview').getByRole('tab', { name: '源码', exact: true }).click();
  await page.locator('#preview-body').waitFor();

  // 2A-V5. 验证流式未闭合交互画布占位卡片 & 对话流 InlineArtifactCard 点击联动
  await page.evaluate(() => {
    const prevFileApi = window.api.file;
    window.__restoreRichUiFileApi = prevFileApi;
    window.api.file = async (_session, path) => ({
      path: path || 'reports/q4-demo.html',
      kind: 'text',
      mimeType: 'text/html',
      size: 240,
      binary: false,
      truncated: false,
      sha256: 'sha-demo',
      content: '<!doctype html><html><body><h1 id="art-title">Q4 Demo</h1></body></html>'
    });
    window.store.setState((s) => ({
      running: true,
      sessionId: s.sessionId || 's-rich-ui',
      thread: {
        ...s.thread,
        rows: [
          ...s.thread.rows,
          {
            type: 'turn',
            key: 't-v5-art',
            runIds: ['r-v5'],
            tools: [
              {
                callId: 'pub-v5',
                name: 'publish_artifact',
                args: '{"path":"reports/q4-demo.html"}',
                status: 'ok',
                meta: '',
                body: JSON.stringify({
                  id: 'art_v5',
                  path: 'reports/q4-demo.html',
                  filename: 'q4-demo.html',
                  mediaType: 'text/html',
                  bytes: 43827,
                  status: 'saved',
                  title: 'Q4 Demo 看板',
                  verification: { status: 'verified' }
                }),
                agentId: null
              }
            ],
            toolIndex: {},
            blocks: [
              {
                blockId: 'r-v5:0:0',
                runId: 'r-v5',
                ordinal: 0,
                kind: 'text',
                phase: 'final',
                revision: 1,
                settled: false,
                text: '```html title="Streaming Canvas"\n<!doctype html>\n<html><body><div id="streaming-only">WIP'
              }
            ],
            reply: { text: '```html title="Streaming Canvas"\n<!doctype html>\n<html><body><div id="streaming-only">WIP', live: true },
            stats: null,
            agents: {}
          }
        ]
      }
    }));
  });
  await page.locator('.md-code.is-streaming-canvas').getByText('正在生成交互画布…').waitFor();
  const artifactCard = page.locator('.artifact-card[data-artifact-path="reports/q4-demo.html"]');
  await artifactCard.waitFor();
  await artifactCard.getByRole('button', { name: '预览', exact: true }).click();
  await page.frameLocator('#panel-preview iframe.pilot-sandbox-iframe').locator('#art-title').waitFor();
  await artifactCard.locator('.artifact-preview-btn', { hasText: '预览中' }).waitFor();
  await page.evaluate(() => {
    window.store.setState({ running: false });
    if (window.__restoreRichUiFileApi) window.api.file = window.__restoreRichUiFileApi;
  });

  // 2B. WorkProductsPanel HTML 交付产物同样复用统一安全沙箱
  await page.evaluate(() => window.store.getState().setUi({ inspectorOpen: true, inspectorTab: 'products' }));
  await page.getByRole('button', { name: /交互报表原型/ }).click();
  const wpIframe = page.locator('.work-preview iframe.pilot-sandbox-iframe');
  await wpIframe.waitFor();
  assert.equal(await wpIframe.getAttribute('sandbox'), 'allow-scripts');
  assert.equal(await wpIframe.getAttribute('referrerpolicy'), 'no-referrer');
  const wpFrame = page.frameLocator('.work-preview iframe.pilot-sandbox-iframe');
  await wpFrame.locator('#wp-btn').click();
  assert.equal(await wpFrame.locator('#wp-btn').innerText(), '已筛选');
  await page.locator('.work-preview').getByRole('button', { name: '查看源码', exact: true }).click();
  await page.locator('.work-preview .pilot-sandbox-source').waitFor();
  await page.evaluate(() => window.store.getState().setUi({ inspectorOpen: false }));

  // =========================================================================
  // 3. Plan 评审闭环：逐项批注修订 + 一键批准执行 + Markdown 方案步级批注
  // =========================================================================
  await page.evaluate(() => {
    window.store.getState().setUi({ executionMode: 'plan' });
    window.store.setState((s) => ({
      thread: {
        ...s.thread,
        rows: [
          ...s.thread.rows,
          {
            type: 'plan',
            key: 'plan-review-1',
            items: [
              { step: '抽象统一安全沙箱模块', status: 'pending' },
              { step: '新增独立弹窗组件', status: 'pending' },
              { step: '补充真实浏览器 E2E 回归', status: 'pending' }
            ]
          }
        ]
      }
    }));
  });

  const planCard = page.locator('.plan-card.is-plan-review');
  await planCard.waitFor();
  await planCard.getByRole('button', { name: '批注第 1 步' }).click();
  await planCard.getByLabel('第 1 步批注内容').fill('需要按需懒加载避免主包膨胀');
  await planCard.getByRole('button', { name: '保存批注', exact: true }).click();

  await planCard.getByRole('button', { name: '批注第 2 步' }).click();
  await planCard.getByRole('radio', { name: '跳过此步' }).click();
  await planCard.getByLabel('第 2 步批注内容').fill('直接复用现有 Modal');
  await planCard.getByRole('button', { name: '保存批注', exact: true }).click();

  await planCard.getByText('已收集 2 条批注').waitFor();

  // 原地 plan.updated 更新第 2 步文本后，旧步骤的幽灵批注必须自动剪除，仅保留仍匹配的第 1 步批注
  await page.evaluate(() => {
    window.store.setState((s) => ({
      thread: {
        ...s.thread,
        rows: s.thread.rows.map((r) => (r.key === 'plan-review-1'
          ? {
              ...r,
              items: [
                { step: '抽象统一安全沙箱模块', status: 'pending' },
                { step: '复用现有 Modal 弹层', status: 'pending' },
                { step: '补充真实浏览器 E2E 回归', status: 'pending' }
              ]
            }
          : r))
      }
    }));
  });
  await planCard.getByText('已收集 1 条批注').waitFor();

  // 重新批注第 2 步并验证 submitInput 失败时自动回滚 executionMode 且不丢批注
  await planCard.getByRole('button', { name: '批注第 2 步' }).click();
  await planCard.getByRole('radio', { name: '跳过此步' }).click();
  await planCard.getByLabel('第 2 步批注内容').fill('直接复用现有 Modal');
  await planCard.getByRole('button', { name: '保存批注', exact: true }).click();
  await planCard.getByText('已收集 2 条批注').waitFor();

  await page.evaluate(() => { window.failNextSubmit = true; });
  await planCard.getByRole('button', { name: '带批注执行', exact: true }).click();
  assert.equal(await page.evaluate(() => window.store.getState().ui.executionMode), 'plan', '提交失败时必须回滚 executionMode');
  await planCard.getByText('已收集 2 条批注').waitFor();

  await planCard.getByRole('button', { name: '发送批注修订', exact: true }).click();

  const lastRevise = await page.evaluate(() => window.submittedInputs.at(-1));
  assert.equal(lastRevise.options.mode, 'plan');
  assert.match(lastRevise.text, /第 1 步（抽象统一安全沙箱模块）\[需调整\]：需要按需懒加载避免主包膨胀/);
  assert.match(lastRevise.text, /第 2 步（复用现有 Modal 弹层）\[跳过此步\]：直接复用现有 Modal/);

  // 一键批准并按此执行：自动切回 act 模式并提交明确执行指令
  await planCard.getByRole('button', { name: '批准并按此执行', exact: true }).click();
  const lastApprove = await page.evaluate(() => window.submittedInputs.at(-1));
  assert.equal(lastApprove.options.mode, 'act');
  assert.equal(await page.evaluate(() => window.store.getState().ui.executionMode), 'act');
  assert.match(lastApprove.text, /执行模式/);

  // Markdown 方案回复（无 pinnedPlan）同样支持逐项批注并填入草稿
  await page.evaluate(() => {
    window.store.getState().setUi({ executionMode: 'plan' });
    const planMd = '## 修订方案\n\n1. 拆分异步 Chunk\n2. 加强 CSP 隔离\n3. 运行全量回归';
    window.store.setState((s) => ({
      thread: {
        ...s.thread,
        rows: [
          { type: 'user', key: 'u-plan', sequence: 10, text: '给我出个优化计划' },
          {
            type: 'turn',
            key: 't-plan',
            runIds: ['r-plan'],
            tools: [],
            blocks: [{ blockId: 'r-plan:0:0', runId: 'r-plan', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: planMd }],
            reply: { text: planMd, live: false },
            stats: null
          }
        ]
      }
    }));
  });
  const replyReview = page.locator('.plan-reply-review');
  await replyReview.waitFor();
  await replyReview.getByRole('button', { name: /按步骤批注修订（3 步）/ }).click();
  await replyReview.locator('.plan-reply-step').nth(1).getByRole('button', { name: '批注修订' }).click();
  await replyReview.getByLabel('第 2 步批注内容').fill('同时剥离 meta refresh');
  await replyReview.getByRole('button', { name: '保存批注', exact: true }).click();
  await replyReview.getByRole('button', { name: '填入草稿', exact: true }).click();
  const draftText = await page.evaluate(() => window.store.getState().composerApi?.getText() || '');
  assert.match(draftText, /第 2 步（加强 CSP 隔离）\[需调整\]：同时剥离 meta refresh/);

  // =========================================================================
  // 4. AskUser 决策卡升级：推荐项高亮 + 数字键 1-9 勾选 + Enter 确认 + IME/焦点隔离 + Esc 防误杀
  // =========================================================================
  await page.evaluate(() => {
    window.store.setState({
      running: true,
      pendingQuestions: {
        q_rec: {
          callId: 'q_rec',
          question: '请选择安全沙箱隔离策略？',
          options: ['基础 iframe', '严格 CSP 沙箱 (Recommended)', '仅展示源码'],
          requestedAt: Date.now()
        }
      }
    });
  });

  const qDock = page.locator('#question-dock');
  await qDock.waitFor();
  const recBtn = qDock.locator('.question-option.is-recommended');
  await recBtn.waitFor();
  assert.equal(await recBtn.getAttribute('data-selected'), 'true', '推荐项应默认高亮选中');
  assert.match(await recBtn.innerText(), /推荐/);

  // 焦点在自定义输入框时按 1 不能抢占勾选，按 Esc 退焦且绝不触发 cancelRun
  const customInput = qDock.getByLabel('自己填写答案');
  await customInput.focus();
  await page.keyboard.type('1');
  assert.equal(await customInput.inputValue(), '1');
  assert.equal(await recBtn.getAttribute('data-selected'), 'true', '输入框内打数字不应切换选项');
  await page.keyboard.press('Escape');
  assert.equal(await page.evaluate(() => window.cancelCalls), 0, 'AskUser 卡片内按 Esc 绝不能取消运行中的任务');

  // 焦点离开输入框后：IME 组合态按 1 不触发；正常按 1 快速勾选第 1 项，再按 Enter 确认提交
  await page.evaluate(() => {
    (document.activeElement)?.blur?.();
    document.body.focus();
    window.dispatchEvent(new KeyboardEvent('keydown', { key: '1', code: 'Digit1', isComposing: true, bubbles: true, cancelable: true }));
  });
  assert.equal(await recBtn.getAttribute('data-selected'), 'true', 'IME 组合态按键不得误触');

  await page.keyboard.press('1');
  const firstOpt = qDock.locator('.question-option').nth(0);
  const thirdOpt = qDock.locator('.question-option').nth(2);
  assert.equal(await firstOpt.getAttribute('data-selected'), 'true', '按数字键 1 应快速勾选第一项');
  assert.equal(await page.evaluate(() => window.answeredQuestions.length), 0, '裸数字键只勾选不抢先提交');
  // 鼠标划过其他选项不能篡改键盘已勾选的 ✓ Enter 目标
  await thirdOpt.hover();
  assert.equal(await firstOpt.getAttribute('data-selected'), 'true', '悬停其他项不应改变已选中的 Enter 目标');
  await page.keyboard.press('Enter');
  await qDock.waitFor({ state: 'hidden' });
  assert.deepEqual(await page.evaluate(() => window.answeredQuestions.at(-1)), {
    callId: 'q_rec',
    choice: '基础 iframe'
  });

  // 多题切换 + Alt+1 直选提交
  await page.evaluate(() => {
    window.store.setState({
      pendingQuestions: {
        q_multi_1: { callId: 'q_multi_1', question: '第一题：日志级别？', options: ['INFO', 'DEBUG'], requestedAt: Date.now() },
        q_multi_2: { callId: 'q_multi_2', question: '第二题：缓存策略？', options: ['内存缓存 (Recommended)', '磁盘缓存'], requestedAt: Date.now() }
      }
    });
  });
  await qDock.waitFor();
  await qDock.getByText('共 2 个问题 · 当前第 1 题').waitFor();
  await qDock.getByRole('button', { name: '下一题', exact: true }).click();
  await qDock.getByText('第二题：缓存策略？').waitFor();
  await page.evaluate(() => { (document.activeElement)?.blur?.(); document.body.focus(); });
  await page.keyboard.press('Alt+1');
  await qDock.getByText('第一题：日志级别？').waitFor();
  assert.deepEqual(await page.evaluate(() => window.answeredQuestions.at(-1)), {
    callId: 'q_multi_2',
    choice: '内存缓存 (Recommended)'
  });

  // 390px 窄屏零横向溢出检查
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(() => {
    window.store.setState({
      running: false,
      pendingQuestions: {
        q_narrow: {
          callId: 'q_narrow',
          question: '窄屏布局验收？',
          options: ['采用自适应布局方案 (Recommended)', '保持固定宽度'],
          requestedAt: Date.now()
        }
      }
    });
  });
  await qDock.waitFor();
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  assert.ok(overflow <= 1, `390px 窄屏存在横向溢出：${overflow}px`);

  assert.deepEqual(errors, [], `运行期间出现未捕获 pageerror：${errors.join('; ')}`);
  console.log('chromium: PASS Generative UI sandbox security/interaction/height/theme/fullscreen, PreviewPanel HTML reuse, Plan annotation/approve, AskUser 1-9/Recommended/Enter/IME/Esc, 390px zero-overflow, 0 pageerror');
} finally {
  await browser?.close();
  await server?.httpServer?.close?.();
  await rm(output, { recursive: true, force: true });
}
