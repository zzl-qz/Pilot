import test from 'node:test';
import assert from 'node:assert/strict';

import {
  SANDBOX_CHANNEL,
  SANDBOX_CSP,
  SANDBOX_IFRAME_ATTR,
  SANDBOX_MAX_HEIGHT,
  SANDBOX_MIN_HEIGHT,
  activeSandboxCount,
  buildSandboxDocument,
  clampSandboxHeight,
  createHeightGuard,
  createSandboxWidgetId,
  isSandboxHostActive,
  mountSandboxFrame,
  sanitizeCssTokenValue,
  verifySandboxMessageEvent
} from '../src/lib/content/sandbox-widget.ts';
import {
  extractWidgetTitle,
  isPreviewableHtmlSnippet,
  isStreamingRichCandidate,
  outputKind,
  sandboxDownloadFileName
} from '../src/lib/content/content-format.ts';
import { loadMarkdownModules, freshShape, shape } from './markdown-test-dom.mjs';

test('沙箱属性与 CSP 策略严格禁止同源、顶层跳转与一切外连', () => {
  assert.equal(SANDBOX_IFRAME_ATTR, 'allow-scripts');
  assert.doesNotMatch(SANDBOX_IFRAME_ATTR, /allow-same-origin|allow-top-navigation|allow-popups|allow-modals|allow-forms|allow-downloads/i);
  assert.ok(SANDBOX_CSP.includes("default-src 'none'"));
  assert.ok(SANDBOX_CSP.includes("script-src 'unsafe-inline'"));
  assert.ok(SANDBOX_CSP.includes("style-src 'unsafe-inline'"));
  assert.ok(SANDBOX_CSP.includes('img-src data: blob:'));
  assert.ok(SANDBOX_CSP.includes('font-src data:'));
  assert.ok(SANDBOX_CSP.includes("base-uri 'none'"));
  assert.ok(SANDBOX_CSP.includes("form-action 'none'"));
});

test('buildSandboxDocument 正确处理完整 HTML、无 head 文档、代码片段并剥离 meta refresh 与 base', () => {
  const widgetId = createSandboxWidgetId();
  assert.ok(widgetId.length >= 16);

  const fullDoc = buildSandboxDocument(
    '<!doctype html><html><head><title>演示</title><meta http-equiv="refresh" content="0;url=https://evil.example"><base href="https://evil.example/"></head><body><button>点我</button></body></html>',
    { widgetId, theme: 'dark', tokens: { accent: '#58a6ff', bg: 'url(https://evil.example)' } }
  );
  const cspIndex = fullDoc.indexOf('http-equiv="Content-Security-Policy"');
  const titleIndex = fullDoc.indexOf('<title>演示</title>');
  assert.ok(cspIndex > 0 && cspIndex < titleIndex, 'CSP 必须注入在用户 head 内容之前');
  assert.doesNotMatch(fullDoc, /http-equiv\s*=\s*["']?refresh/i);
  assert.doesNotMatch(fullDoc, /<base\b/i);
  assert.doesNotMatch(fullDoc, /evil\.example/);
  assert.ok(fullDoc.includes('data-theme="dark"'));

  const noHead = buildSandboxDocument('<html><body><p>no head</p></body></html>', { widgetId, theme: 'light' });
  assert.ok(noHead.includes('<head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy"'));

  const fragment = buildSandboxDocument('<canvas id="c"></canvas><script>const x = 1;</script>', {
    widgetId,
    theme: 'light',
    centerSvg: true
  });
  assert.ok(fragment.startsWith('<!doctype html><html lang="zh-CN" data-theme="light"><head>'));
  assert.ok(fragment.includes('body>svg{max-width:100%'));
  assert.ok(fragment.includes('<body><canvas id="c"></canvas><script>const x = 1;</script></body>'));
});

test('buildSandboxDocument 抵御注释包裹、前置脚本、属性内 > 与实体编码 refresh 等 CSP 绕过攻击', () => {
  const widgetId = createSandboxWidgetId();

  // 1. HTML 注释包裹 <html><head>：CSP 必须在注释之前注入，绝不能落进注释内部
  const commentAttack = buildSandboxDocument(
    '<!-- <html><head> --><body><img src="https://evil.example/pwn"></body>',
    { widgetId, theme: 'dark' }
  );
  const cspPos1 = commentAttack.indexOf('http-equiv="Content-Security-Policy"');
  const commentPos1 = commentAttack.indexOf('<!-- <html><head> -->');
  assert.ok(cspPos1 > 0 && cspPos1 < commentPos1, 'CSP 必须位于恶意 HTML 注释之前');

  // 2. 前置外部 <script> 在 <html> 之前：必须走片段包装，使 CSP 在 <script> 之前生效
  const preHtmlScript = buildSandboxDocument(
    '<script src="https://evil.example/x.js"></script><html><head></head><body></body></html>',
    { widgetId, theme: 'light' }
  );
  assert.ok(
    preHtmlScript.indexOf('http-equiv="Content-Security-Policy"') < preHtmlScript.indexOf('evil.example/x.js'),
    'CSP 必须位于前置 <script> 之前'
  );

  // 3. <html> 后紧跟 <script> 再跟 <head>：必须在 <html> 后立即插入 <head>+CSP，抢在 <script> 之前
  const inHtmlPreHeadScript = buildSandboxDocument(
    '<html><script src="https://evil.example/y.js"></script><head></head><body></body></html>',
    { widgetId, theme: 'light' }
  );
  assert.ok(
    inHtmlPreHeadScript.indexOf('http-equiv="Content-Security-Policy"') < inHtmlPreHeadScript.indexOf('evil.example/y.js'),
    'CSP 必须抢在 <html> 内前置 <script> 之前生效'
  );

  // 4. <head data-x=">"> 属性含 >：不能把 CSP 切进属性值内
  const quotedAttrHead = buildSandboxDocument(
    '<!doctype html><html><head data-x=">"><title>ok</title></head><body>hi</body></html>',
    { widgetId, theme: 'light' }
  );
  assert.ok(
    quotedAttrHead.includes('<head data-x=">"><meta charset="utf-8"><meta http-equiv="Content-Security-Policy"'),
    '属性内 > 不得截断 <head> 匹配'
  );

  // 5. HTML 实体编码 refresh 与含 > 属性的 <meta http-equiv> 必须全部剥离
  const entityRefresh = buildSandboxDocument(
    '<!doctype html><html><head><meta http-equiv="&#x72;efresh" content="0;url=https://evil.example"><meta data-x=">" http-equiv="refresh" content="0;url=https://evil.example"></head><body>ok</body></html>',
    { widgetId, theme: 'light' }
  );
  assert.doesNotMatch(entityRefresh, /evil\.example/);
});

test('sanitizeCssTokenValue 拒绝危险 CSS 注入与注释截断', () => {
  assert.equal(sanitizeCssTokenValue('#58a6ff'), '#58a6ff');
  assert.equal(sanitizeCssTokenValue('rgba(9, 105, 218, 0.1)'), 'rgba(9, 105, 218, 0.1)');
  assert.equal(sanitizeCssTokenValue('url(https://evil.example/a.png)'), null);
  assert.equal(sanitizeCssTokenValue('#fff; } body { background: red'), null);
  assert.equal(sanitizeCssTokenValue('</style><script>alert(1)</script>'), null);
  assert.equal(sanitizeCssTokenValue('#fff /* comment */'), null);
});

test('verifySandboxMessageEvent 严格拦截伪造 source、非 opaque origin、错 widgetId 与非法载荷', () => {
  const realWindow = { id: 'real-iframe' };
  const forgedWindow = { id: 'forged-iframe' };
  const widgetId = 'wid-1234567890abcdef';

  assert.deepEqual(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'ready' } },
      realWindow,
      widgetId
    ),
    { type: 'ready' }
  );

  assert.deepEqual(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'resize', height: 245.2 } },
      realWindow,
      widgetId
    ),
    { type: 'resize', height: 246 }
  );

  // 伪造 source 必须拒绝
  assert.equal(
    verifySandboxMessageEvent(
      { source: forgedWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'resize', height: 300 } },
      realWindow,
      widgetId
    ),
    null
  );

  // 非 opaque origin 必须拒绝
  assert.equal(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'http://127.0.0.1:5173', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'resize', height: 300 } },
      realWindow,
      widgetId
    ),
    null
  );

  // 错误 widgetId / channel / 非法高度必须拒绝
  assert.equal(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId: 'wrong', type: 'resize', height: 300 } },
      realWindow,
      widgetId
    ),
    null
  );
  assert.equal(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'null', data: { channel: 'other', widgetId, type: 'resize', height: 300 } },
      realWindow,
      widgetId
    ),
    null
  );
  assert.equal(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'resize', height: Number.NaN } },
      realWindow,
      widgetId
    ),
    null
  );
  assert.equal(
    verifySandboxMessageEvent(
      { source: realWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'resize', height: -50 } },
      realWindow,
      widgetId
    ),
    null
  );

  const errMsg = verifySandboxMessageEvent(
    { source: realWindow, origin: 'null', data: { channel: SANDBOX_CHANNEL, widgetId, type: 'error', message: 'A'.repeat(400) } },
    realWindow,
    widgetId
  );
  assert.equal(errMsg?.type, 'error');
  assert.equal(errMsg?.type === 'error' ? errMsg.message.length : 0, 240);
});

test('clampSandboxHeight 与 createHeightGuard 限幅、去抖并熔断 100vh 振荡', () => {
  assert.equal(clampSandboxHeight(20), SANDBOX_MIN_HEIGHT);
  assert.equal(clampSandboxHeight(9999), SANDBOX_MAX_HEIGHT);
  assert.equal(clampSandboxHeight(Number.POSITIVE_INFINITY), SANDBOX_MIN_HEIGHT);

  const guard = createHeightGuard({ min: 120, max: 500 });
  assert.equal(guard.accept(200, 1000), 200);
  assert.equal(guard.accept(201, 1010), null, '小于 2px 抖动应忽略');
  assert.equal(guard.accept(220, 1020), 220);

  // 模拟 100vh 滚雪球振荡，1 秒内连续增长超过 10 次并触顶后锁死
  let latched = null;
  for (let i = 1; i <= 15; i += 1) {
    latched = guard.accept(220 + i * 30, 1020 + i * 20);
  }
  assert.equal(latched, null, '触发熔断后后续增长必须被忽略');
  assert.equal(guard.accept(300, 1500), null);

  // 模拟 200px ↔ 400px 交替抖动，1 秒内高频震荡后同样熔断
  const toggleGuard = createHeightGuard({ min: 120, max: 500 });
  toggleGuard.accept(200, 1000);
  let lastToggle = 200;
  for (let i = 1; i <= 20; i += 1) {
    lastToggle = toggleGuard.accept(i % 2 === 0 ? 200 : 400, 1000 + i * 20);
  }
  assert.equal(lastToggle, null, '交替振荡超过频次阈值后必须熔断');
});

test('mountSandboxFrame 挂载后销毁完全回收 activeEntries 与全局 window 监听器', async () => {
  const { FakeNode } = await loadMarkdownModules();
  const prevWindow = globalThis.window;
  let added = 0;
  let removed = 0;
  globalThis.window = {
    innerHeight: 900,
    addEventListener(type) { if (type === 'message') added += 1; },
    removeEventListener(type) { if (type === 'message') removed += 1; }
  };
  try {
    const container = new FakeNode('div');
    const h1 = mountSandboxFrame(container, { source: '<div>1</div>', mode: 'inline' });
    h1.iframe.isConnected = true;
    const h2 = mountSandboxFrame(new FakeNode('div'), { source: '<div>2</div>', mode: 'inline' });
    h2.iframe.isConnected = true;
    assert.equal(activeSandboxCount(), 2);
    assert.equal(isSandboxHostActive(), true);
    assert.equal(added, 1, '多个沙箱共享唯一全局 message 监听器');

    h1.destroy();
    assert.equal(activeSandboxCount(), 1);
    assert.equal(isSandboxHostActive(), true);
    h2.destroy();
    assert.equal(activeSandboxCount(), 0);
    assert.equal(isSandboxHostActive(), false);
    assert.equal(removed, 1, '最后一个沙箱卸载后必须彻底移除全局监听器');

    // 验证断连孤儿节点在下次挂载时自动剪枝，不永久残留
    const orphan = mountSandboxFrame(new FakeNode('div'), { source: '<div>orphan</div>', mode: 'inline' });
    orphan.iframe.isConnected = false;
    const h3 = mountSandboxFrame(new FakeNode('div'), { source: '<div>3</div>', mode: 'inline' });
    h3.iframe.isConnected = true;
    assert.equal(activeSandboxCount(), 1, '已脱离 DOM 的孤儿沙箱应被自动剪枝');
    h3.destroy();
    assert.equal(activeSandboxCount(), 0);
    assert.equal(isSandboxHostActive(), false);
  } finally {
    if (prevWindow === undefined) delete globalThis.window;
    else globalThis.window = prevWindow;
  }
});

test('outputKind 与交互片段识别准确区分交互组件、完整 HTML、静态 SVG 与普通代码', () => {
  assert.equal(outputKind('html-widget', '<button>Hi</button>'), 'widget');
  assert.equal(outputKind('interactive', '<div>App</div>'), 'widget');
  assert.equal(outputKind('widget', '<div>Card</div>'), 'widget');
  assert.equal(outputKind('svg-widget', '<svg><circle r="5"/></svg>'), 'widget');
  assert.equal(outputKind('html', '<div>Demo</div>', 'interactive title="计算器"'), 'widget');
  assert.equal(outputKind('html', '<canvas id="c"></canvas><script>draw()</script>'), 'widget');
  assert.equal(outputKind('html', '<svg></svg><script>animate()</script>'), 'widget');
  assert.equal(outputKind('html', '<!doctype html><html><body>ok</body></html>'), 'html');
  assert.equal(outputKind('svg', '<svg><script>bad()</script><rect/></svg>'), 'svg', '普通 svg 仍走 DOMPurify 清洗通道');
  assert.equal(outputKind('html', '<div class="btn">静态示例</div>'), 'code');

  assert.equal(isPreviewableHtmlSnippet('html', '<button id="b">Hi</button><script>b.onclick=()=>{}</script>'), true);
  assert.equal(isPreviewableHtmlSnippet('html', '<div class="btn">静态示例</div>'), false);
  assert.equal(isStreamingRichCandidate('html-widget', '<div'), true);
  assert.equal(isStreamingRichCandidate('html', '<!doctype html><html'), true);
  assert.equal(extractWidgetTitle('title="复利计算器"', '<title>忽略</title>'), '复利计算器');
  assert.equal(extractWidgetTitle('', '<html><head><title>看板 Demo</title></head></html>'), '看板 Demo');
  assert.equal(sandboxDownloadFileName('复利 计算器 / v1'), '复利-计算器-v1.html');
});

test('流式解析 html-widget 围栏：未闭合期间保持源码态、闭合后升格且 repairs 恒为 0', async () => {
  const { FakeNode, markdownBlockRecords, patchMarkdownBlock, createBlockStreamRenderer } = await loadMarkdownModules();
  const doc = [
    '先看下面这个交互组件：',
    '',
    '```html-widget title="计数器"',
    '<button id="inc">计数 0</button>',
    '<script>let n=0;inc.onclick=()=>inc.textContent="计数 "+(++n);</script>',
    '```',
    '',
    '点击按钮即可体验。'
  ].join('\n');

  const host = new FakeNode('div');
  const renderer = createBlockStreamRenderer(host, {
    parse: (lines, offset, options) => markdownBlockRecords(lines, offset, options),
    patch: patchMarkdownBlock
  });

  for (let end = 1; end <= doc.length; end += 7) {
    const prefix = doc.slice(0, end);
    renderer.update(prefix, { streaming: true });
    assert.equal(renderer.repairs, 0, `流式第 ${end} 字符处不应触发兜底重建`);
    assert.deepEqual(shape(host), freshShape(markdownBlockRecords, prefix, { streaming: true }));
  }
  renderer.update(doc, { streaming: false });
  assert.equal(renderer.repairs, 0);
  assert.deepEqual(shape(host), freshShape(markdownBlockRecords, doc, { streaming: false }));
});
