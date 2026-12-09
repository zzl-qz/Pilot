import test from 'node:test';
import assert from 'node:assert/strict';
import {
  browserStateUpdate,
  clientPointToViewport,
  containedImageRect,
  extractWorkspaceBrowserEntries,
  filterDisplayRecents,
  formatScreenshotFeedback,
  resolveMirrorKeyCommand,
  userPageUrl
} from '../../../frontend/src/lib/browser-mirror.js';

test('地址栏：本机用 http，外网用 https，保留显式协议和中文路径', () => {
  for (const [input, expected] of [
    ['localhost:5173', 'http://localhost:5173/'],
    ['127.0.0.2:8080', 'http://127.0.0.2:8080/'],
    ['[::1]:8080', 'http://[::1]:8080/'],
    ['dev.localhost', 'http://dev.localhost/'],
    ['example.com', 'https://example.com/'],
    ['http://example.com/文档', 'http://example.com/%E6%96%87%E6%A1%A3'],
    ['https://localhost:5173/', 'https://localhost:5173/'],
    ['javascript:alert(1)', null], ['file:///tmp/a', null], ['', null], [null, null]
  ]) assert.equal(userPageUrl(input), expected, String(input));
});

test('containedImageRect 与 clientPointToViewport 精确处理竖栏、宽屏、同比例与 letterbox 黑边', () => {
  // 1. 竖栏 480×720 展示 1280×800（16:10）：上下各留 210px 黑边
  const verticalBox = { left: 100, top: 50, width: 480, height: 720 };
  const vRect = containedImageRect(verticalBox, 1280, 800);
  assert.deepEqual(vRect, {
    left: 100,
    top: 260,
    width: 480,
    height: 300,
    offsetX: 0,
    offsetY: 210
  });
  // 黑边点击必须返回 null
  assert.equal(clientPointToViewport(200, 120, verticalBox, 1280, 800), null);
  assert.equal(clientPointToViewport(200, 620, verticalBox, 1280, 800), null);
  // 左上角、中心与右下角精确映射
  assert.deepEqual(clientPointToViewport(100, 260, verticalBox, 1280, 800), { x: 0, y: 0 });
  assert.deepEqual(clientPointToViewport(340, 410, verticalBox, 1280, 800), { x: 640, y: 400 });
  assert.deepEqual(clientPointToViewport(580, 560, verticalBox, 1280, 800), { x: 1280, y: 800 });

  // 2. 宽屏 1000×400 展示 1280×800：左右各留 180px 黑边
  const wideBox = { left: 20, top: 10, width: 1000, height: 400 };
  const wRect = containedImageRect(wideBox, 1280, 800);
  assert.deepEqual(wRect, {
    left: 200,
    top: 10,
    width: 640,
    height: 400,
    offsetX: 180,
    offsetY: 0
  });
  assert.equal(clientPointToViewport(100, 210, wideBox, 1280, 800), null);
  assert.equal(clientPointToViewport(900, 210, wideBox, 1280, 800), null);
  assert.deepEqual(clientPointToViewport(520, 210, wideBox, 1280, 800), { x: 640, y: 400 });

  // 3. 同比例 640×400 展示 1280×800：零黑边
  const sameBox = { left: 0, top: 0, width: 640, height: 400 };
  assert.deepEqual(containedImageRect(sameBox, 1280, 800), {
    left: 0,
    top: 0,
    width: 640,
    height: 400,
    offsetX: 0,
    offsetY: 0
  });
  assert.deepEqual(clientPointToViewport(160, 100, sameBox, 1280, 800), { x: 320, y: 200 });

  // 4. 框选拖拽 clamp 模式与非法尺寸保护
  assert.deepEqual(clientPointToViewport(50, 50, wideBox, 1280, 800, { clamp: true }), { x: 0, y: 80 });
  assert.deepEqual(containedImageRect({ left: 0, top: 0, width: 0, height: 400 }, 1280, 800), {
    left: 0,
    top: 0,
    width: 0,
    height: 0,
    offsetX: 0,
    offsetY: 0
  });
  assert.equal(clientPointToViewport(10, 10, sameBox, 0, 800), null);
});

test('clientPointToViewport 精确区分图片像素尺寸与目标 CSS viewportWidth/Height（截帧限宽与 Retina 缩放）', () => {
  // 1. maxWidth=1280 截帧画面 (1280×800) 映射回更大 CSS viewport (1440×900)
  const verticalBox = { left: 100, top: 50, width: 480, height: 720 };
  // 图片自然尺寸 1280×800 -> contained rect 为 left: 100, top: 260, width: 480, height: 300
  assert.equal(clientPointToViewport(200, 120, verticalBox, 1280, 800, { viewportWidth: 1440, viewportHeight: 900 }), null);
  assert.deepEqual(
    clientPointToViewport(340, 410, verticalBox, 1280, 800, { viewportWidth: 1440, viewportHeight: 900 }),
    { x: 720, y: 450 }
  );
  assert.deepEqual(
    clientPointToViewport(580, 560, verticalBox, 1280, 800, { viewportWidth: 1440, viewportHeight: 900 }),
    { x: 1440, y: 900 }
  );

  // 2. Retina DPR=2 截帧画面 (2560×1600) 映射回 CSS viewport (1280×800)
  assert.deepEqual(
    clientPointToViewport(220, 335, verticalBox, 2560, 1600, { viewportWidth: 1280, viewportHeight: 800 }),
    { x: 320, y: 200 }
  );
  assert.deepEqual(
    clientPointToViewport(580, 560, verticalBox, 2560, 1600, { viewportWidth: 1280, viewportHeight: 800 }),
    { x: 1280, y: 800 }
  );

  // 3. viewportWidth/Height 未传或为 0 时安全回退到 naturalWidth/naturalHeight
  assert.deepEqual(
    clientPointToViewport(580, 560, verticalBox, 1280, 800, { viewportWidth: 0, viewportHeight: 0 }),
    { x: 1280, y: 800 }
  );
});

test('filterDisplayRecents 过滤自环、9999 端口、内部协议与 Pilot 标题，保留正常访问记录', () => {
  const input = [
    { url: 'http://localhost:9999/', title: 'Dev' },
    { url: 'http://127.0.0.1:9999/sessions/1', title: 'Session' },
    { url: 'http://[::1]:9999/', title: 'IPv6' },
    { url: 'http://127.0.0.1:4173/workbench', title: 'Same Origin' },
    { url: 'http://localhost:5173/marker/one', title: 'Marker' },
    { url: 'about:blank', title: 'Blank' },
    { url: 'data:text/html,hi', title: 'Data' },
    { url: 'javascript:alert(1)', title: 'JS' },
    { url: 'http://localhost:5185/app', title: 'Pilot 工作台' },
    { url: 'http://localhost:5185/other', title: 'Pilot · 本地编码代理' },
    { url: 'http://localhost:5173/demo', title: 'Vite 开发服务器' },
    { url: 'http://localhost:5173/demo', title: '重复 URL' },
    { url: 'https://docs.spring.io/spring-boot/', title: 'Spring Boot' }
  ];
  const filtered = filterDisplayRecents(input, 'http://127.0.0.1:4173');
  assert.deepEqual(filtered, [
    { url: 'http://localhost:5173/demo', title: 'Vite 开发服务器' },
    { url: 'https://docs.spring.io/spring-boot/', title: 'Spring Boot' }
  ]);
  assert.deepEqual(filterDisplayRecents(null, 'http://localhost:9999'), []);
});

test('extractWorkspaceBrowserEntries 提取运行服务与 HTML 产物并避开工作台自环', () => {
  const entries = extractWorkspaceBrowserEntries({
    commandTasks: [
      { status: 'RUNNING', command: 'npm run dev -- --port 5173' },
      { status: 'COMPLETED', command: 'vite --port 4444' },
      { status: 'RUNNING', command: 'open http://127.0.0.1:9999/should-skip' }
    ],
    changedFiles: [
      { path: 'docs/overview.html', status: 'M' },
      { path: 'docs/deleted.html', status: 'D' },
      { path: 'src/App.tsx', status: 'M' }
    ],
    mirrorUrl: 'http://127.0.0.1:4173/',
    currentOrigin: 'http://127.0.0.1:4173'
  });
  assert.deepEqual(entries, [
    {
      key: 'url:http://localhost:5173/',
      kind: 'url',
      title: '本地开发服务',
      subtitle: 'localhost:5173',
      url: 'http://localhost:5173/'
    },
    {
      key: 'preview:docs/overview.html',
      kind: 'preview',
      title: 'overview.html',
      subtitle: 'docs/overview.html · 在预览中打开',
      path: 'docs/overview.html'
    }
  ]);
});

test('resolveMirrorKeyCommand 跨平台转发控制键、Space 与编辑组合键，忽略 IME 与功能键', () => {
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'Delete' }), { key: 'Delete' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'Home' }), { key: 'Home' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'End' }), { key: 'End' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'PageUp' }), { key: 'PageUp' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'PageDown' }), { key: 'PageDown' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: ' ', code: 'Space' }), { key: 'Space' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'a', metaKey: true }), { key: 'ControlOrMeta+a' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'c', ctrlKey: true }), { key: 'ControlOrMeta+c' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: 'Z', metaKey: true, shiftKey: true }), { key: 'ControlOrMeta+Shift+z' });
  assert.deepEqual(resolveMirrorKeyCommand({ key: '中' }), { text: '中' });

  assert.equal(resolveMirrorKeyCommand({ key: 'l', metaKey: true }), null);
  assert.equal(resolveMirrorKeyCommand({ key: 'a', isComposing: true }), null);
  assert.equal(resolveMirrorKeyCommand({ key: 'a', keyCode: 229 }), null);
  assert.equal(resolveMirrorKeyCommand({ key: '2', ctrlKey: true, getModifierState: () => true }), null);
  assert.equal(resolveMirrorKeyCommand({ key: 'Shift' }), null);
  assert.equal(resolveMirrorKeyCommand({ key: 'F5' }), null);
});

test('状态流通过导航更新网址与导航元信息，并忽略截图帧', () => {
  assert.deepEqual(browserStateUpdate('frame', { url: 'https://example.test/', frame: 'QUJD', w: 1000, h: 800 }),
    {});
  assert.deepEqual(
    browserStateUpdate('nav', {
      url: 'https://example.test/',
      canGoBack: true,
      canGoForward: false,
      loading: true,
      title: '示例页',
      embed: false
    }),
    {
      mode: 'live',
      url: 'https://example.test/',
      canGoBack: true,
      canGoForward: false,
      loading: true,
      title: '示例页'
    }
  );
  assert.deepEqual(browserStateUpdate('nav', { url: 'about:blank' }), { url: 'about:blank' });
  assert.deepEqual(browserStateUpdate('closed', null), {
    mode: 'closed',
    paused: false,
    agentControlled: false,
    controlStatus: '',
    loading: false,
    canGoBack: false,
    canGoForward: false,
    title: ''
  });
});

test('支持 control-state、control-stopped 与 state 控制锁同步', () => {
  assert.deepEqual(browserStateUpdate('control-state', { agentControlled: true, controlStatus: '填写 e3' }), {
    agentControlled: true,
    controlStatus: '填写 e3'
  });
  assert.deepEqual(browserStateUpdate('control-stopped', { agentControlled: false }), {
    agentControlled: false,
    controlStatus: '',
    paused: true
  });
  assert.deepEqual(browserStateUpdate('state', { agentControlled: true, controlStatus: '点击 e5', paused: false }), {
    agentControlled: true,
    controlStatus: '点击 e5',
    paused: false
  });
});

test('兼容 state/status 事件，支持 headless/paused/lanes/handoffs 与导航元信息类型守卫', () => {
  for (const kind of ['state', 'status']) {
    assert.deepEqual(browserStateUpdate(kind, {
      headless: false,
      paused: true,
      canGoBack: true,
      canGoForward: true,
      loading: false,
      title: '标题'
    }), {
      headless: false,
      paused: true,
      canGoBack: true,
      canGoForward: true,
      loading: false,
      title: '标题'
    });
    assert.deepEqual(browserStateUpdate(kind, { headless: true }), { headless: true });
    assert.deepEqual(browserStateUpdate(kind, {
      headless: 'false',
      canGoBack: 'yes',
      loading: 1,
      title: 99,
      activeLane: 's1::browser::b1'
    }), { activeLane: 's1::browser::b1' });
  }
});

test('支持实时动作、接管通知与证据增量事件', () => {
  assert.deepEqual(browserStateUpdate('action', { action: 'click', status: 'done', summary: '点击 提交' }), {
    lastAction: { action: 'click', status: 'done', summary: '点击 提交' }
  });
  const pending = [{ handoffId: 'h1', sessionId: 's1', browserSessionId: 's1', kind: 'auth', reason: '请登录', requestedAt: 't' }];
  assert.deepEqual(browserStateUpdate('handoff', { event: 'requested', pending }), { handoffs: pending });
  assert.deepEqual(browserStateUpdate('evidence', { id: 'ev_1' }, { evidenceCount: 2, evidenceVersion: 4 }), {
    evidenceCount: 3,
    evidenceVersion: 5
  });
});

test('formatScreenshotFeedback 生成带坐标与比例的结构化反馈文本', () => {
  const feedback = formatScreenshotFeedback({
    url: 'http://localhost:5173/login',
    title: '登录页',
    x: 120,
    y: 240,
    width: 300,
    height: 80,
    naturalWidth: 1200,
    naturalHeight: 800,
    note: '按钮间距太窄'
  });
  assert.match(feedback, /框选区域 \(120, 240\) 尺寸 300×80px/);
  assert.match(feedback, /约画面 10%, 30%/);
  assert.match(feedback, /按钮间距太窄/);
});

test('非法事件和缺失字段不会清空已知状态', () => {
  for (const payload of [null, undefined, [], 'invalid', 7]) assert.deepEqual(browserStateUpdate('frame', payload), {});
  assert.deepEqual(browserStateUpdate('unknown', { url: 'https://example.test/' }), {});
  assert.deepEqual(browserStateUpdate('nav', { url: 123 }), {});
  assert.deepEqual(browserStateUpdate('state', {}), {});
});
