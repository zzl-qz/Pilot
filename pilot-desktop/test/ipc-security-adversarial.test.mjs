import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { readFileSync } from 'node:fs';
import {
  installIsolatedNavigation,
  installWorkbenchNavigation,
  trustedAlertFrame,
  trustedWorkbench,
  workbenchIpc
} from '../workbench-security.mjs';

const HOME = 'http://127.0.0.1:9999';

function createWindowFixture({ url = `${HOME}/`, origin = HOME } = {}) {
  const mainFrame = { origin, url, detached: false, send: () => {} };
  const contents = Object.assign(new EventEmitter(), {
    mainFrame,
    isDestroyed: () => false,
    getURL: () => mainFrame.url,
    send: () => {}
  });
  const win = { isDestroyed: () => false, webContents: contents };
  return { mainFrame, contents, win };
}

test('main.mjs 所有特权 IPC 通道均走统一校验入口且启用 BrowserWindow.fromWebContents 绑定', () => {
  const source = readFileSync(new URL('../main.mjs', import.meta.url), 'utf8');

  assert.match(source, /workbenchIpc\s*\(\s*ipcMain\s*,\s*\(\)\s*=>\s*shell\s*,\s*workbenchUrl\s*,\s*\{[\s\S]*?resolveWindow:\s*\(sender\)\s*=>\s*BrowserWindow\.fromWebContents\(sender\)/);
  assert.match(source, /trustedAlertFrame\s*\(\s*event\s*,\s*alerts\?\.webContents\(\)\s*,\s*\{[\s\S]*?resolveWindow:\s*\(sender\)\s*=>\s*BrowserWindow\.fromWebContents\(sender\)/);
  assert.match(source, /installWorkbenchNavigation\s*\(\s*shell\.webContents\s*,\s*workbenchUrl/);
  assert.match(source, /installIsolatedNavigation\s*\(\s*win\.webContents\s*\)/);

  // main.mjs 中不得存在绕过 workbenchIpc 的裸 ipcMain.handle，且唯一 ipcMain.on 仅允许在 alertOn 内部使用 trustedAlertFrame。
  const rawHandles = [...source.matchAll(/\bipcMain\.handle\s*\(/g)];
  assert.equal(rawHandles.length, 0, 'main.mjs 不得出现未封装的 ipcMain.handle');

  const rawOns = [...source.matchAll(/\bipcMain\.on\s*\(/g)];
  assert.equal(rawOns.length, 1, 'main.mjs 仅允许 alertOn 内部封装唯一 ipcMain.on');
  assert.match(source, /function alertOn\(channel, handler\)\s*\{\s*ipcMain\.on\(channel,\s*\(event,\s*payload\)\s*=>\s*\{\s*if\s*\(trustedAlertFrame\(/);
});

test('对抗矩阵：浏览器控制、日志、剪贴板、目录选择与窗口操作 IPC 拦截全部不可信 origin / 子 iframe / 跨窗口伪造', async () => {
  const primary = createWindowFixture();
  const otherWin = createWindowFixture();
  const windowBySender = new WeakMap([
    [primary.contents, primary.win],
    [otherWin.contents, otherWin.win]
  ]);
  const handles = new Map();
  const listeners = new Map();
  const ipcMock = {
    handle: (channel, fn) => handles.set(channel, fn),
    on: (channel, fn) => listeners.set(channel, fn)
  };
  const guard = workbenchIpc(ipcMock, () => primary.win, HOME, {
    resolveWindow: (sender) => windowBySender.get(sender) ?? null
  });

  const executed = [];
  const privilegedHandleChannels = [
    'pilot-browser-ensure',
    'pilot-browser-navigate',
    'pilot-browser-go',
    'pilot-browser-logs',
    'pilot-browser-devtools',
    'pilot-browser-pick',
    'pilot-browser-select-profile',
    'pilot:read-clipboard-files',
    'pilot:select-directories',
    'pilot:window-focus',
    'pilot:window-attention',
    'pilot:open-external',
    'pilot:export-diagnostics',
    'pilot-mobile-copy'
  ];
  const privilegedOnChannels = [
    'pilot-browser-bounds',
    'pilot-browser-workspace',
    'pilot-workbench-ready'
  ];

  for (const channel of privilegedHandleChannels) {
    guard.handle(channel, async () => {
      executed.push(channel);
      return { ok: true, channel };
    });
  }
  for (const channel of privilegedOnChannels) {
    guard.on(channel, () => executed.push(channel));
  }

  const sameOriginSubframe = { origin: HOME, url: `${HOME}/embed`, detached: false };
  const crossOriginSubframe = { origin: 'https://evil.example', url: 'https://evil.example/frame', detached: false };
  const opaqueSubframe = { origin: 'null', url: 'about:srcdoc', detached: false };
  const detachedMainFrame = { ...primary.mainFrame, detached: true };

  const attacks = [
    { label: '同源子 iframe', event: { sender: primary.contents, senderFrame: sameOriginSubframe } },
    { label: '跨源子 iframe', event: { sender: primary.contents, senderFrame: crossOriginSubframe } },
    { label: '沙箱不透明子 iframe', event: { sender: primary.contents, senderFrame: opaqueSubframe } },
    { label: '已卸载主框架', event: { sender: primary.contents, senderFrame: detachedMainFrame } },
    { label: '缺失 senderFrame', event: { sender: primary.contents, senderFrame: null } },
    { label: '其他同源 BrowserWindow', event: { sender: otherWin.contents, senderFrame: otherWin.mainFrame } },
    { label: '未知 sender 对象', event: { sender: {}, senderFrame: primary.mainFrame } }
  ];

  for (const attack of attacks) {
    for (const channel of privilegedHandleChannels) {
      const result = await handles.get(channel)(attack.event, { probe: true });
      assert.equal(result.ok, false, `${attack.label} 调用 ${channel} 必须失败`);
      assert.equal(result.code, 'UNTRUSTED_WORKBENCH', `${attack.label} 调用 ${channel} 必须返回 UNTRUSTED_WORKBENCH`);
    }
    for (const channel of privilegedOnChannels) {
      listeners.get(channel)(attack.event, { probe: true });
    }
  }
  assert.equal(executed.length, 0, '任何对抗调用都不得触发特权处理器副作用');

  // 模拟主窗口 BrowserWindow.fromWebContents 解析到另一个窗口（劫持/错绑场景）
  windowBySender.set(primary.contents, otherWin.win);
  assert.equal(
    (await handles.get('pilot-browser-logs')({ sender: primary.contents, senderFrame: primary.mainFrame }, false)).code,
    'UNTRUSTED_WORKBENCH'
  );
  windowBySender.set(primary.contents, primary.win);

  // 模拟 frame.url 与 frame.origin 漂移（TOCTOU 导航竞态）
  primary.mainFrame.url = 'https://evil.example/spoof';
  assert.equal(
    trustedWorkbench({ sender: primary.contents, senderFrame: primary.mainFrame }, primary.win, HOME, {
      resolveWindow: (sender) => windowBySender.get(sender) ?? null
    }),
    false
  );

  // 模拟非回环/不同端口/不同协议 origin 全部被拒绝
  for (const [badOrigin, badUrl] of [
    ['https://evil.example', 'https://evil.example/'],
    ['http://127.0.0.1:8888', 'http://127.0.0.1:8888/'],
    ['http://localhost:9999', 'http://localhost:9999/'],
    ['https://127.0.0.1:9999', 'https://127.0.0.1:9999/'],
    ['file://', 'file:///etc/passwd'],
    ['null', 'data:text/html,<script>alert(1)</script>']
  ]) {
    primary.mainFrame.origin = badOrigin;
    primary.mainFrame.url = badUrl;
    const res = await handles.get('pilot-browser-navigate')(
      { sender: primary.contents, senderFrame: primary.mainFrame },
      'https://example.com'
    );
    assert.equal(res.code, 'UNTRUSTED_WORKBENCH', `不可信源 ${badUrl} 必须被拒绝`);
  }

  // 恢复可信工作台主框架后，正常调用应通过
  primary.mainFrame.origin = HOME;
  primary.mainFrame.url = `${HOME}/workspace`;
  const okLogs = await handles.get('pilot-browser-logs')(
    { sender: primary.contents, senderFrame: primary.mainFrame },
    false
  );
  assert.deepEqual(okLogs, { ok: true, channel: 'pilot-browser-logs' });
  assert.equal(executed.length, 1);
});

test('悬浮提醒窗 trustedAlertFrame 拒绝子框架、跨窗口与已跳转页面', () => {
  const alert = createWindowFixture({
    url: 'data:text/html;charset=utf-8,%3Ch1%3EAlert%3C%2Fh1%3E',
    origin: 'null'
  });
  const rogue = createWindowFixture({
    url: 'data:text/html;charset=utf-8,%3Ch1%3ERogue%3C%2Fh1%3E',
    origin: 'null'
  });
  const windowMap = new WeakMap([
    [alert.contents, alert.win],
    [rogue.contents, rogue.win]
  ]);
  const resolveWindow = (sender) => windowMap.get(sender) ?? null;

  assert.equal(
    trustedAlertFrame({ sender: alert.contents, senderFrame: alert.mainFrame }, alert.contents, { resolveWindow }),
    true
  );
  // 子 iframe 越权
  assert.equal(
    trustedAlertFrame(
      { sender: alert.contents, senderFrame: { origin: 'null', url: alert.mainFrame.url, detached: false } },
      alert.contents,
      { resolveWindow }
    ),
    false
  );
  // 跨窗口冒充
  assert.equal(
    trustedAlertFrame({ sender: rogue.contents, senderFrame: rogue.mainFrame }, alert.contents, { resolveWindow }),
    false
  );
  // 提醒窗被跳转至远程页
  alert.mainFrame.url = 'https://evil.example/alert-phish';
  assert.equal(
    trustedAlertFrame({ sender: alert.contents, senderFrame: alert.mainFrame }, alert.contents, { resolveWindow }),
    false
  );
  // 已销毁窗口
  alert.mainFrame.url = 'data:text/html;charset=utf-8,ok';
  alert.win.isDestroyed = () => true;
  assert.equal(
    trustedAlertFrame({ sender: alert.contents, senderFrame: alert.mainFrame }, alert.contents, { resolveWindow }),
    false
  );
});

test('will-navigate / will-redirect 兼容 Electron 位置参数签名并阻断重定向与孤立窗口导航', () => {
  const workbench = createWindowFixture();
  const opened = [];
  const notices = [];
  workbench.contents.setWindowOpenHandler = (fn) => { workbench.popup = fn; };
  installWorkbenchNavigation(workbench.contents, HOME, {
    openPage: (url) => opened.push(url),
    notify: (msg) => notices.push(msg)
  });

  // Electron will-navigate(event, url) 不在 event 上挂 url 时仍必须拦截
  let preventedExternal = false;
  workbench.contents.emit('will-navigate', { preventDefault: () => { preventedExternal = true; } }, 'https://phish.example/login');
  assert.equal(preventedExternal, true);
  assert.deepEqual(opened, ['https://phish.example/login']);

  // Electron will-redirect(event, url, isInPlace, isMainFrame) 位置参数签名
  let preventedMainRedirect = false;
  workbench.contents.emit('will-redirect', { preventDefault: () => { preventedMainRedirect = true; } }, 'https://phish.example/bounce', false, true);
  assert.equal(preventedMainRedirect, true);
  assert.equal(notices.length, 1);

  let preventedSubRedirect = false;
  workbench.contents.emit('will-redirect', { preventDefault: () => { preventedSubRedirect = true; } }, 'https://phish.example/sub', false, false);
  assert.equal(preventedSubRedirect, true);
  assert.equal(notices.length, 1, '子框架重定向不触发主窗口重复提示也不创建标签');

  // 独立拆出容器窗口禁止任意导航与弹窗
  const detached = createWindowFixture();
  detached.contents.setWindowOpenHandler = (fn) => { detached.popup = fn; };
  installIsolatedNavigation(detached.contents);
  for (const eventName of ['will-frame-navigate', 'will-navigate', 'will-redirect']) {
    let blocked = false;
    detached.contents.emit(eventName, { url: 'https://example.com', preventDefault: () => { blocked = true; } });
    assert.equal(blocked, true, `${eventName} 必须被孤立导航拦截`);
  }
  assert.deepEqual(detached.popup({ url: 'https://example.com' }), { action: 'deny' });
});
