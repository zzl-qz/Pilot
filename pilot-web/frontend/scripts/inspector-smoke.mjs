import assert from 'node:assert/strict';
import { build, preview } from 'vite';
import { chromium, _electron } from 'playwright-core';
import { browserOptions } from './browser-options.mjs';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';
import { mkdtemp, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const output = await mkdtemp(join(tmpdir(), 'pilot-inspector-ui-'));
const entry = `.inspector-fixture-${process.pid}.html`;
const mod = process.platform === 'darwin' ? 'Meta' : 'Control';

const fixture = `<html data-theme="light"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body><div id="root" style="height:100dvh;--shell-top:0px"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import { Inspector } from '/src/components/Inspector.jsx';
import { UiProvider } from '/src/components/UiProvider.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import '/src/styles.css';

window.store = useStore;
window.calls = [];
window.listeners = {};
window.menuAction = 'find';
window.quoted = '';
window.streams = [];

const OriginalEventSource = window.EventSource;
window.EventSource = class MockEventSource {
  constructor(url) {
    this.url = url;
    this.listeners = new Map();
    window.streams.push(this);
  }
  addEventListener(kind, cb) { this.listeners.set(kind, cb); }
  removeEventListener(kind) { this.listeners.delete(kind); }
  emit(kind, data) { this.listeners.get(kind)?.({ data: typeof data === 'string' ? data : JSON.stringify(data) }); }
  close() { this.closed = true; }
};

const stateListeners = new Set();
const listen = (name, callback) => {
  // 桌面容器和地址栏分别订阅状态，和真实桥接一样通知所有订阅者。
  if (name === 'state') {
    stateListeners.add(callback);
    queueMicrotask(() => callback(browserState));
    return () => stateListeners.delete(callback);
  }
  listeners[name] = callback;
  return () => { delete listeners[name]; };
};

window.browserState = {
  tabs: [{ id: 'one', title: '新标签', url: 'http://localhost/marker/one' }],
  activeId: 'one',
  url: 'http://localhost/marker/one',
  canGoBack: false,
  canGoForward: false,
  recents: [
    { url: 'http://localhost:9999/', title: '自环端口' },
    { url: 'http://127.0.0.1:9999/sessions/1', title: '自环 127' },
    { url: 'http://localhost:5185/', title: 'Pilot 工作台' },
    { url: 'http://localhost:5173/demo', title: 'Demo 应用' }
  ]
};

if (new URL(location.href).searchParams.has('desktop')) {
  window.pilotDesktop = {
    setWorkspace: (value) => calls.push(['workspace', value]),
    ensureTab: async (id) => calls.push(['ensure', id]),
    onState: (callback) => listen('state', callback),
    focusAddress: (callback) => listen('focus', callback),
    onDownload: (callback) => listen('download', callback),
    onQuote: (callback) => listen('quote', callback),
    onLog: (callback) => listen('log', callback),
    setBounds: (bounds) => calls.push(['bounds', bounds]),
    navigate: async (url) => {
      calls.push(['navigate', url]);
      browserState = { ...browserState, url, tabs: [{ id: 'one', title: '本地预览', url }], canGoBack: true };
      stateListeners.forEach(callback => callback(browserState));
    },
    back: () => calls.push(['back']),
    forward: () => calls.push(['forward']),
    reload: () => calls.push(['reload']),
    stop: () => calls.push(['stop']),
    newTab: () => calls.push(['new']),
    closeTab: (id) => calls.push(['close', id]),
    selectTab: (id) => calls.push(['select', id]),
    openMenu: async () => menuAction,
    find: (text) => calls.push(['find', text]),
    pick: async () => ({ ok: true, text: '选中的元素' }),
    logs: async () => ({ ok: true, text: '第一条日志' }),
    detach: () => calls.push(['detach']),
    devtools: () => calls.push(['devtools']),
    resetEmulation: () => calls.push(['reset']),
    removeRecent: async (url) => {
      calls.push(['remove-recent', url]);
      browserState = { ...browserState, recents: browserState.recents.filter((r) => r.url !== url) };
      stateListeners.forEach(callback => callback(browserState));
    },
    clearRecents: async () => {
      calls.push(['clear-recents']);
      browserState = { ...browserState, recents: [] };
      stateListeners.forEach(callback => callback(browserState));
    }
  };
}

api.browserNavigate = async (_session, url) => { calls.push(['web-navigate', url]); return { ok: true }; };
api.browserBack = async () => { calls.push(['web-back']); return { ok: true }; };
api.browserForward = async () => { calls.push(['web-forward']); return { ok: true }; };
api.browserReload = async () => { calls.push(['web-reload']); return { ok: true }; };
api.browserStop = async () => { calls.push(['web-stop']); return { ok: true }; };
api.browserPointer = async (_session, body) => { calls.push(['web-pointer', body]); return { ok: true }; };
api.browserPick = async (_session, body) => { calls.push(['web-pick', body]); return { ok: true, text: '按钮元素' }; };
api.browserKeys = async (_session, body) => { calls.push(['web-keys', body]); return { ok: true }; };
api.browserLogs = async (_session, body) => { calls.push(['web-logs', body]); return { ok: true, text: '控制台第一行' }; };
api.browserEvidence = async () => ({ items: [], summary: { total: 0 } });
api.openBrowserWindow = async () => ({ ok: false, message: '浏览器暂不可用，请重试' });
api.browserStatus = async () => ({ capable: true, available: true, enabled: true, canGoBack: false, canGoForward: false, loading: false });

useStore.setState({
  sessionId: 'inspector',
  workspace: '/workspace/pilot',
  composerApi: {
    getText: () => quoted,
    setText: (text) => { quoted = text; },
    appendText: (text) => { quoted += text; },
    focus: () => {}
  },
  timeline: [
    { key: 't', sequence: 1, type: 'tool.started', kind: 'tool', tone: 'tool', status: '执行中', title: '读取配置', detail: 'config.ts' },
    { key: 'u1', sequence: 2, type: 'run.usage', kind: 'usage', tone: 'text', status: '用量' },
    { key: 'u2', sequence: 3, type: 'run.usage', kind: 'usage', tone: 'text', status: '用量' }
  ]
});
useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'browser' });
createRoot(document.getElementById('root')).render(React.createElement(UiProvider, null, React.createElement(Inspector)));
</script></body></html>`;

try {
  await writeFile(join(root, entry), fixture);
  await build({ root, build: { outDir: output, emptyOutDir: false, rollupOptions: { input: join(root, entry) } } });
} finally {
  await rm(join(root, entry), { force: true });
}

const server = await preview({ root, build: { outDir: output }, preview: { host: '127.0.0.1', port: 0, proxy: {} } });
const url = `http://127.0.0.1:${server.httpServer.address().port}/${entry}`;
let browser, desktop;

async function run(page, name) {
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  page.setDefaultTimeout(8000);

  // 1. Web 浏览器面板：单地址栏、空闲静默、几何坐标精度、右键、滚轮合批、键盘转发与菜单
  await page.setViewportSize({ width: 520, height: 900 });
  await page.goto(url);
  const webAddress = page.getByRole('textbox', { name: '地址栏', exact: true });
  await webAddress.waitFor();
  assert.equal(await webAddress.count(), 1, 'Web 模式必须仅有一个地址栏');
  assert.equal(await page.locator('.browser-agent-bar').count(), 0, '空闲态必须严格隐藏 AgentControlBar');
  assert.equal(await page.locator('.browser-tools-row').count(), 0, '必须移除独立的 browser-tools-row');
  assert.equal(await page.getByRole('button', { name: '后退', exact: true }).isDisabled(), true, '未导航时后退禁用');
  assert.equal(await page.getByRole('button', { name: '刷新页面', exact: true }).isDisabled(), true, '未导航时刷新禁用');

  // 快捷端口一键填充并导航
  await page.getByRole('button', { name: '打开 localhost:5173', exact: true }).click();
  await page.waitForFunction(() => calls.some((row) => row[0] === 'web-navigate' && row[1] === 'http://localhost:5173/'));

  // 模拟竖窄容器展示 1280×800 SVG 实时帧并核验坐标精度、右键与 60ms 滚轮合批
  const svgFrame = 'data:image/svg+xml;utf8,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="1280" height="800"><rect width="1280" height="800" fill="#161618"/></svg>');
  await page.waitForFunction(() => window.streams.some((s) => s.url.includes('/browser/stream') && !s.closed));
  await page.evaluate((src) => {
    const stream = window.streams.filter((s) => s.url.includes('/browser/stream') && !s.closed).at(-1);
    stream?.emit('frame', { data: src, width: 1280, height: 800 });
    window.store.setState((draft) => {
      draft.ui.mirror.mode = 'live';
      draft.ui.mirror.url = 'http://localhost:5173/';
      draft.ui.mirror.canGoBack = true;
      draft.ui.mirror.loading = false;
      draft.ui.mirror.title = '测试应用';
    });
  }, svgFrame);
  await page.locator('.mirror-frame').waitFor();
  assert.equal(await page.getByRole('button', { name: '后退', exact: true }).isDisabled(), false, 'canGoBack=true 后退可用');

  // 校验竖窄容器下 .mirror-stage-canvas 严格保持 16:10，黑边区域点击不发送请求，中心点击精确映射到 (640, 400)
  const stageBox = await page.locator('#mirror-stage').boundingBox();
  const frameBox = await page.locator('.mirror-frame').boundingBox();
  assert.ok(frameBox && stageBox && frameBox.height < stageBox.height - 80, '竖栏内 16:10 画布高度小于外层容器，存在上下留白');
  await page.evaluate(() => { window.calls.length = 0; });
  await page.mouse.click(stageBox.x + stageBox.width / 2, stageBox.y + 12);
  await page.waitForTimeout(40);
  assert.equal(await page.evaluate(() => calls.filter((r) => r[0] === 'web-pointer').length), 0, '点击黑边留白不发点击请求');

  const centerX = frameBox.x + frameBox.width / 2;
  const centerY = frameBox.y + frameBox.height / 2;
  await page.mouse.click(centerX, centerY);
  await page.waitForFunction(() => calls.some((r) => r[0] === 'web-pointer' && r[1]?.action === 'click'));
  const clickPayload = await page.evaluate(() => calls.find((r) => r[0] === 'web-pointer' && r[1]?.action === 'click')?.[1]);
  assert.ok(Math.abs(clickPayload.x - 640) <= 3 && Math.abs(clickPayload.y - 400) <= 3, `中心点映射精度异常: ${JSON.stringify(clickPayload)}`);

  // 高分/限宽截帧：1280×800 图像对应 1440×900 CSS viewport，中心点击映射至 (720, 450)
  await page.evaluate((src) => {
    window.calls.length = 0;
    const stream = window.streams.filter((s) => s.url.includes('/browser/stream') && !s.closed).at(-1);
    stream?.emit('frame', { data: src, width: 1440, height: 900 });
  }, svgFrame);
  await page.waitForTimeout(50);
  await page.mouse.click(centerX, centerY);
  await page.waitForFunction(() => calls.some((r) => r[0] === 'web-pointer' && r[1]?.action === 'click'));
  const scaledClickPayload = await page.evaluate(() => calls.find((r) => r[0] === 'web-pointer' && r[1]?.action === 'click')?.[1]);
  assert.ok(Math.abs(scaledClickPayload.x - 720) <= 3 && Math.abs(scaledClickPayload.y - 450) <= 3, `跨尺寸视口映射精度异常: ${JSON.stringify(scaledClickPayload)}`);
  await page.evaluate((src) => {
    const stream = window.streams.filter((s) => s.url.includes('/browser/stream') && !s.closed).at(-1);
    stream?.emit('frame', { data: src, width: 1280, height: 800 });
  }, svgFrame);
  await page.waitForTimeout(50);

  // 右键 contextmenu 转发
  await page.mouse.click(centerX, centerY, { button: 'right' });
  await page.waitForFunction(() => calls.some((r) => r[0] === 'web-pointer' && r[1]?.action === 'contextmenu'));

  // 60ms 滚轮合批：短时连续触发 5 次 wheel，仅发出 1 次求和后的请求
  await page.evaluate(({ x, y }) => {
    window.calls.length = 0;
    const stage = document.getElementById('mirror-stage');
    for (let i = 0; i < 5; i += 1) {
      stage?.dispatchEvent(new WheelEvent('wheel', { bubbles: true, cancelable: true, clientX: x, clientY: y, deltaX: 0, deltaY: 40 }));
    }
  }, { x: centerX, y: centerY });
  await page.waitForFunction(() => calls.some((r) => r[0] === 'web-pointer' && r[1]?.action === 'wheel'));
  await page.waitForTimeout(80);
  const wheelCalls = await page.evaluate(() => calls.filter((r) => r[0] === 'web-pointer' && r[1]?.action === 'wheel'));
  assert.equal(wheelCalls.length, 1, `连续 5 次 wheel 应合批为 1 次请求，实际 ${wheelCalls.length}`);
  assert.equal(wheelCalls[0][1].deltaY, 200);
  assert.ok(Math.abs(wheelCalls[0][1].x - 640) <= 3 && Math.abs(wheelCalls[0][1].y - 400) <= 3);

  // #mirror-stage 聚焦时转发 Delete / Space / 跨平台编辑快捷键
  await page.locator('#mirror-stage').focus();
  await page.keyboard.press('Delete');
  await page.keyboard.press('Space');
  await page.keyboard.press(`${mod}+a`);
  await page.waitForFunction(() => calls.filter((r) => r[0] === 'web-keys').length >= 3);
  const keyPayloads = await page.evaluate(() => calls.filter((r) => r[0] === 'web-keys').map((r) => r[1].key));
  assert.deepEqual(keyPayloads.slice(0, 3), ['Delete', 'Space', 'ControlOrMeta+a']);

  // ⌘L / Ctrl+L 聚焦唯一地址栏
  await page.keyboard.press(`${mod}+l`);
  assert.equal(await webAddress.evaluate((el) => document.activeElement === el), true, '快捷键聚焦唯一地址栏');

  // 顶部 ••• 菜单与加载中停止按钮
  await page.getByRole('button', { name: '浏览器菜单', exact: true }).click();
  await page.getByRole('menuitem', { name: '页面控制台', exact: true }).waitFor();
  await page.keyboard.press('Escape');
  await page.evaluate(() => {
    window.store.setState((draft) => {
      draft.ui.mirror.loading = true;
      draft.ui.mirror.agentControlled = true;
      draft.ui.mirror.controlStatus = '正在填写表单';
    });
  });
  await page.locator('.browser-agent-bar').waitFor();
  await page.getByRole('button', { name: '停止加载', exact: true }).click();
  await page.waitForFunction(() => calls.some((r) => r[0] === 'web-stop'));

  // 2. Desktop 模式：单地址栏、双层自环过滤、单条删除/清空、原桥接能力与无横向溢出
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(url + '?desktop');
  const desktopAddress = page.getByRole('textbox', { name: '地址栏', exact: true });
  await desktopAddress.waitFor();
  assert.equal(await desktopAddress.count(), 1, '桌面模式新标签页严禁出现第二个地址栏');
  assert.equal(await page.locator('.browser-agent-bar').count(), 0, '桌面空闲态不显示受控条');
  await page.getByText('Demo 应用', { exact: true }).waitFor();
  assert.equal(await page.getByText('自环端口').count(), 0, '9999 自环必须被过滤');
  assert.equal(await page.getByText('Pilot 工作台').count(), 0, 'Pilot 标题自环必须被过滤');
  await page.getByRole('button', { name: '移除 Demo 应用', exact: true }).click();
  await page.waitForFunction(() => calls.some((r) => r[0] === 'remove-recent' && r[1] === 'http://localhost:5173/demo'));

  await desktopAddress.fill('localhost:1234/中文');
  await desktopAddress.press('Enter');
  await page.waitForFunction(() => calls.some((row) => row[0] === 'navigate' && row[1].includes('localhost:1234'))).catch(async (error) => {
    throw new Error(`${error.message}: ${JSON.stringify(await page.evaluate(() => ({ calls, text: document.body.innerText })))}`);
  });
  await page.getByRole('button', { name: '后退', exact: true }).click();
  await page.getByRole('button', { name: '刷新页面', exact: true }).click();
  await page.getByRole('button', { name: '新标签', exact: true }).click();
  await page.getByRole('button', { name: '浏览器菜单', exact: true }).click();
  await page.getByRole('textbox', { name: '页内查找', exact: true }).fill('关键字');
  await page.getByRole('button', { name: '查找', exact: true }).click();
  await page.getByRole('textbox', { name: '页内查找', exact: true }).press('Escape');
  await page.getByRole('textbox', { name: '页内查找', exact: true }).waitFor({ state: 'hidden' });
  assert.equal(await page.getByRole('button', { name: '浏览器菜单', exact: true }).evaluate((el) => document.activeElement === el), true);

  await page.evaluate(() => { window.menuAction = 'pick'; });
  await page.getByRole('button', { name: '浏览器菜单', exact: true }).click();
  await page.waitForFunction(() => quoted.includes('选中的元素'));

  await page.evaluate(() => { window.menuAction = 'console'; });
  await page.getByRole('button', { name: '浏览器菜单', exact: true }).click();
  await page.getByText('第一条日志', { exact: true }).waitFor();
  await page.waitForFunction(() => Boolean(listeners.log));
  await page.evaluate(() => {
    listeners.log({ network: false, line: '第二条日志' });
    listeners.quote('页面摘录');
    listeners.download({ state: 'completed', name: '报告.txt' });
  });
  await page.getByText(/第二条日志/).waitFor();
  assert.match(await page.evaluate(() => quoted), /页面摘录/);
  assert.equal(await page.evaluate(() => store.getState().ui.notice.text), '已下载 报告.txt');
  await page.evaluate(() => listeners.download({ state: 'interrupted', name: '报告.txt' }));
  assert.match(await page.evaluate(() => store.getState().ui.notice.text), /下载没有完成/);

  for (const action of ['back', 'reload', 'new', 'find']) {
    assert.ok(await page.evaluate((act) => calls.some((row) => row[0] === act), action), action);
  }
  for (const width of [1440, 768, 480, 390]) {
    await page.setViewportSize({ width, height: 900 });
    assert.ok(await page.locator('#panel-browser').evaluate((el) => el.scrollWidth <= el.clientWidth + 1), `宽度 ${width}px 不应横向溢出`);
  }

  const more = page.getByRole('button', { name: '更多视图', exact: true });
  const toolsMenu = page.getByRole('menu', { name: '更多视图', exact: true });
  await page.evaluate(() => { calls.length = 0; });
  await more.press('ArrowDown');
  await page.waitForFunction(() => document.activeElement.textContent.trim() === '能力');
  await page.waitForFunction(() => calls.some(([cmd, bounds]) => cmd === 'bounds' && !bounds.visible));
  await page.keyboard.press('Escape');
  await toolsMenu.waitFor({ state: 'hidden' });
  await page.waitForFunction(() => document.activeElement.getAttribute('aria-label') === '更多视图');
  await page.waitForFunction(() => calls.filter(([cmd]) => cmd === 'bounds').at(-1)?.[1].visible);

  await more.click();
  await toolsMenu.waitFor();
  await page.locator('#inspector-title').click();
  await toolsMenu.waitFor({ state: 'hidden' });
  await page.evaluate(() => { calls.length = 0; });
  await more.click();
  await page.waitForFunction(() => calls.some(([cmd, bounds]) => cmd === 'bounds' && !bounds.visible));
  await page.getByRole('menuitem', { name: '活动', exact: true }).click();
  await page.waitForFunction(() => Object.keys(listeners).length === 0);
  assert.ok(await page.evaluate(() => calls.some((row) => row[0] === 'bounds' && row[1].visible === false)));
  await page.getByText('×2', { exact: true }).waitFor();
  await page.locator('#filters').getByRole('tab').filter({ hasText: '工具' }).click();
  assert.equal(await page.locator('#timeline > li').count(), 1);
  await page.getByLabel('搜索活动', { exact: true }).fill('不存在');
  await page.getByText('没有匹配的活动', { exact: true }).waitFor();

  for (const theme of ['light', 'dark']) {
    for (const width of [1440, 768, 390]) {
      await page.setViewportSize({ width, height: 900 });
      await page.evaluate((t) => store.getState().setTheme(t), theme);
      const search = page.getByLabel('搜索活动', { exact: true });
      await search.fill(theme === 'light' ? '' : '不存在');
      await search.focus();
      await page.screenshot({ path: join(output, `${name}-activity-${theme}-${width}.png`), animations: 'disabled' });
    }
  }

  await page.addInitScript(() => {
    Object.defineProperty(HTMLElement.prototype, 'showPopover', { value: undefined, configurable: true });
  });
  await page.goto(url);
  await more.press('ArrowDown');
  const sheet = page.getByRole('dialog', { name: '更多视图', exact: true });
  await sheet.getByRole('button', { name: '开源参考', exact: true }).click();
  await sheet.waitFor({ state: 'hidden' });
  await page.locator('#inspector-title').filter({ hasText: '开源参考' }).waitFor();
  assert.deepEqual(errors, []);
  console.log(`${name}: PASS Web geometry/wheel-batch/keys/contextmenu/single-omnibox/idle-silence/desktop-recents/cleanup/activity/responsive`);
}

try {
  browser = await chromium.launch(browserOptions({ headless: true }));
  await run(await browser.newPage(), 'chromium');
  await browser.close();
  browser = null;

  const main = join(output, 'main.cjs');
  await writeFile(main, `const{app,BrowserWindow}=require('electron');app.whenReady().then(()=>{const w=new BrowserWindow({show:false,webPreferences:{contextIsolation:true,nodeIntegration:false}});w.loadURL(${JSON.stringify(url)});});`);
  const env = { ...process.env };
  delete env.ELECTRON_RUN_AS_NODE;
  desktop = await _electron.launch({ executablePath: electronBinary(), args: [main], env });
  await run(await desktop.firstWindow(), 'electron');
  console.log('Evidence:', output);
} finally {
  await browser?.close();
  await desktop?.close();
  await new Promise((resolve) => server.httpServer.close(resolve));
}
