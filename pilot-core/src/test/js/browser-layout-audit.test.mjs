import assert from 'node:assert/strict';
import test from 'node:test';
import { createSnapshotEngine } from '../../main/resources/browser/snapshot-engine.mjs';
import { createObserveHandlers } from '../../main/resources/browser/actions-observe.mjs';

import {
  auditPageLayout,
  collectRuntimeAudit,
  summarizeLayoutAudit
} from '../../main/resources/browser/browser-sidecar.mjs';

function el(tag, options = {}) {
  const children = options.children ?? [];
  const childNodes = options.childNodes ?? (options.text ? [{ nodeType: 3, nodeValue: options.text }] : []);
  const rect = options.rect ?? { left: 0, top: 0, width: 100, height: 30 };
  const style = {
    display: options.display ?? 'block',
    visibility: options.visibility ?? 'visible',
    opacity: options.opacity ?? '1',
    position: options.position ?? 'static',
    overflow: options.overflow ?? 'visible',
    overflowX: options.overflowX ?? options.overflow ?? 'visible',
    overflowY: options.overflowY ?? options.overflow ?? 'visible',
    textOverflow: options.textOverflow ?? 'clip',
    whiteSpace: options.whiteSpace ?? 'normal',
    color: options.color ?? 'rgb(17, 24, 39)',
    backgroundColor: options.backgroundColor ?? 'rgba(0, 0, 0, 0)',
    backgroundImage: options.backgroundImage ?? 'none',
    mixBlendMode: options.mixBlendMode ?? 'normal',
    filter: options.filter ?? 'none',
    backdropFilter: options.backdropFilter ?? 'none',
    fontSize: options.fontSize ?? '16px',
    fontWeight: options.fontWeight ?? '400',
    pointerEvents: options.pointerEvents ?? 'auto',
    marginTop: options.marginTop ?? '0px',
    marginRight: options.marginRight ?? '0px',
    marginBottom: options.marginBottom ?? '0px',
    marginLeft: options.marginLeft ?? '0px',
    clip: options.clip ?? 'auto',
    clipPath: options.clipPath ?? 'none',
    webkitLineClamp: options.webkitLineClamp ?? '',
    getPropertyValue(prop) {
      if (prop === '-webkit-line-clamp') return this.webkitLineClamp;
      return '';
    }
  };
  const attrs = { ...(options.attrs ?? {}) };
  if (options.src !== undefined) attrs.src = options.src;
  if (options.role !== undefined) attrs.role = options.role;
  const node = {
    nodeType: 1,
    tagName: tag.toUpperCase(),
    id: options.id ?? '',
    className: options.className ?? '',
    children,
    childNodes,
    textContent: options.textContent ?? options.text ?? children.map((c) => c.textContent).join(' '),
    clientWidth: options.clientWidth ?? rect.width,
    clientHeight: options.clientHeight ?? rect.height,
    scrollWidth: options.scrollWidth ?? rect.width,
    scrollHeight: options.scrollHeight ?? rect.height,
    complete: options.complete ?? true,
    naturalWidth: options.naturalWidth ?? 100,
    currentSrc: options.currentSrc ?? options.src ?? '',
    disabled: Boolean(options.disabled),
    tabIndex: options.tabIndex ?? -1,
    style,
    attrs,
    getAttribute(name) {
      return Object.hasOwn(this.attrs, name) ? this.attrs[name] : null;
    },
    hasAttribute(name) {
      return Object.hasOwn(this.attrs, name);
    },
    getBoundingClientRect() {
      return {
        left: rect.left ?? 0,
        top: rect.top ?? 0,
        width: rect.width ?? 0,
        height: rect.height ?? 0,
        right: (rect.left ?? 0) + (rect.width ?? 0),
        bottom: (rect.top ?? 0) + (rect.height ?? 0)
      };
    }
  };
  return node;
}

function mountDom({ body, viewportWidth = 1024, viewportHeight = 768, scrollWidth = 1024, scrollHeight = 768, docBg = 'rgb(255, 255, 255)' }) {
  const docEl = el('html', {
    backgroundColor: docBg,
    rect: { left: 0, top: 0, width: viewportWidth, height: viewportHeight },
    clientWidth: viewportWidth,
    clientHeight: viewportHeight,
    scrollWidth,
    scrollHeight
  });
  globalThis.innerWidth = viewportWidth;
  globalThis.innerHeight = viewportHeight;
  globalThis.getComputedStyle = (node) => node.style;
  globalThis.document = { documentElement: docEl, body };
}

test('检出 6 类真实几何缺陷并严格过滤 Pilot 覆盖层、隐藏元素与 sr-only', () => {
  const wide = el('div', { id: 'wide', rect: { left: 0, top: 0, width: 1400, height: 40 } });
  const clipped = el('p', {
    id: 'clipped',
    text: '被硬裁切的长文案内容',
    overflowX: 'hidden',
    rect: { left: 10, top: 50, width: 80, height: 24 },
    clientWidth: 80,
    scrollWidth: 160
  });
  const btnA = el('button', { id: 'btn-a', text: '提交', rect: { left: 10, top: 100, width: 100, height: 32 } });
  const btnB = el('button', { id: 'btn-b', text: '取消', rect: { left: 40, top: 105, width: 100, height: 32 } });
  const brokenImg = el('img', {
    id: 'broken-img',
    src: 'http://localhost:3000/bad.png?access_token=topsecret',
    complete: true,
    naturalWidth: 0,
    rect: { left: 10, top: 160, width: 0, height: 0 }
  });
  const zeroMain = el('main', { id: 'zero-main', rect: { left: 0, top: 200, width: 800, height: 0 } });
  const lowContrast = el('p', {
    id: 'low-contrast',
    text: '极低对比度提示 token="secret-in-text"',
    color: 'rgb(200, 200, 200)',
    rect: { left: 10, top: 240, width: 160, height: 24 }
  });
  // 应被忽略的干扰节点：Pilot 控制覆盖层、display:none、sr-only、1x1 tracking pixel
  const overlay = el('div', {
    attrs: { 'data-pilot-agent-overlay': 'true' },
    children: [el('button', { id: 'stop-btn', text: '停止控制', rect: { left: 10, top: 100, width: 1500, height: 32 }, color: 'rgb(250, 250, 250)' })]
  });
  const hiddenBroken = el('img', {
    id: 'hidden-img',
    display: 'none',
    src: '/hidden.png',
    complete: true,
    naturalWidth: 0
  });
  const srOnly = el('span', {
    id: 'sr-text',
    text: '仅读屏器',
    position: 'absolute',
    overflow: 'hidden',
    rect: { left: 0, top: 0, width: 1, height: 1 },
    color: 'rgb(250, 250, 250)'
  });
  const tracker = el('img', {
    id: 'pixel',
    src: '/track.gif',
    complete: true,
    naturalWidth: 0,
    rect: { left: 0, top: 0, width: 1, height: 1 }
  });

  mountDom({
    viewportWidth: 1024,
    scrollWidth: 1400,
    body: el('body', {
      rect: { left: 0, top: 0, width: 1024, height: 768 },
      children: [wide, clipped, btnA, btnB, brokenImg, zeroMain, lowContrast, overlay, hiddenBroken, srOnly, tracker]
    })
  });

  const raw = auditPageLayout();
  assert.equal(raw.totals.overflow, 1);
  assert.equal(raw.issues.overflow[0].target, 'div#wide');
  assert.equal(raw.totals.clippedText, 1);
  assert.equal(raw.issues.clippedText[0].axis, 'x');
  assert.equal(raw.totals.overlap, 1);
  assert.equal(raw.totals.brokenImages, 1);
  assert.equal(raw.issues.brokenImages[0].target, 'img#broken-img');
  assert.equal(raw.totals.zeroContainers, 1);
  assert.equal(raw.issues.zeroContainers[0].target, 'main#zero-main');
  assert.equal(raw.totals.lowContrast, 1);
  assert.ok(raw.issues.lowContrast[0].ratio < 2.0);

  const runtime = collectRuntimeAudit({
    console: [
      { type: 'log', text: 'ok' },
      { type: 'error', text: 'Bearer sk-1234567890abcdef failed' },
      { type: 'pageerror', text: 'ReferenceError: boom' }
    ],
    network: [
      { method: 'GET', url: 'http://localhost:3000/ok', status: 200 },
      { method: 'GET', url: 'http://localhost:3000/bad.png?token=xyz', status: 404 }
    ]
  });
  const { summary, layoutAudit } = summarizeLayoutAudit(raw, runtime);
  assert.equal(layoutAudit.pass, false);
  assert.equal(layoutAudit.counts.consoleErrors, 1);
  assert.equal(layoutAudit.counts.pageErrors, 1);
  assert.equal(layoutAudit.counts.failedRequests, 1);
  assert.match(summary, /^pass=false/);
  assert.doesNotMatch(JSON.stringify(layoutAudit), /topsecret|sk-1234567890abcdef|xyz|secret-in-text/);
});

test('零误报防线：刻意省略、line-clamp、祖先裁切、渐变/半透明、固定导航、负 margin 与深色高对比度全部通过', () => {
  const ellipsis = el('div', {
    text: '刻意单行省略标题',
    overflowX: 'hidden',
    textOverflow: 'ellipsis',
    whiteSpace: 'nowrap',
    color: 'rgb(248, 250, 252)',
    rect: { left: 10, top: 10, width: 100, height: 24 },
    clientWidth: 100,
    scrollWidth: 240
  });
  const lineClamp = el('div', {
    text: '多行截断摘要文案',
    display: '-webkit-box',
    overflowY: 'hidden',
    webkitLineClamp: '2',
    color: 'rgb(248, 250, 252)',
    rect: { left: 10, top: 44, width: 200, height: 40 },
    clientHeight: 40,
    scrollHeight: 96
  });
  const fixedNav = el('header', {
    position: 'fixed',
    rect: { left: 0, top: 0, width: 1024, height: 50 },
    children: [el('a', { text: '导航', color: 'rgb(248, 250, 252)', rect: { left: 10, top: 10, width: 80, height: 30 } })]
  });
  const avatarA = el('img', {
    src: '/a.png',
    rect: { left: 10, top: 100, width: 32, height: 32 }
  });
  const avatarB = el('img', {
    src: '/b.png',
    marginLeft: '-10px',
    rect: { left: 32, top: 100, width: 32, height: 32 }
  });
  const gradientText = el('p', {
    text: '渐变上文字',
    backgroundImage: 'linear-gradient(90deg, #000, #fff)',
    color: 'rgb(180, 180, 180)',
    rect: { left: 10, top: 150, width: 150, height: 24 }
  });
  const disabledBtn = el('button', {
    text: '禁用按钮',
    disabled: true,
    color: 'rgb(100, 116, 139)',
    rect: { left: 10, top: 190, width: 100, height: 32 }
  });
  const contentsMain = el('main', {
    display: 'contents',
    rect: { left: 0, top: 0, width: 0, height: 0 }
  });
  // CSS4 空格语法 alpha 合成：深色背景上高对比度白色文本
  const css4Text = el('p', {
    text: 'CSS4 颜色语法',
    color: 'rgb(248 250 252 / 95%)',
    rect: { left: 10, top: 240, width: 150, height: 24 }
  });

  mountDom({
    viewportWidth: 1024,
    scrollWidth: 1024,
    docBg: 'rgb(15, 23, 42)',
    body: el('body', {
      backgroundColor: 'rgba(15, 23, 42, 0.9)',
      rect: { left: 0, top: 0, width: 1024, height: 768 },
      children: [ellipsis, lineClamp, fixedNav, avatarA, avatarB, gradientText, disabledBtn, contentsMain, css4Text]
    })
  });

  const raw = auditPageLayout();
  const { summary, layoutAudit } = summarizeLayoutAudit(raw, collectRuntimeAudit({ console: [], network: [] }));
  assert.equal(layoutAudit.pass, true, JSON.stringify(layoutAudit));
  assert.deepEqual(layoutAudit.issues, {});
  assert.match(summary, /^pass=true/);
});

test('大 DOM 遵守节点扫描上限并正确标记 truncated', () => {
  const children = [];
  for (let i = 0; i < 40; i++) {
    children.push(el('div', {
      id: `item-${i}`,
      text: `条目 ${i}`,
      rect: { left: 0, top: i * 30, width: 200, height: 24 }
    }));
  }
  mountDom({
    body: el('body', { rect: { left: 0, top: 0, width: 1024, height: 1500 }, children })
  });

  const raw = auditPageLayout({ maxNodes: 15 });
  assert.equal(raw.scannedNodes, 15);
  assert.equal(raw.truncated, true);
  assert.equal(summarizeLayoutAudit(raw).layoutAudit.pass, false, '部分扫描不能证明完整布局通过');
});

test('复查只使用当前标签页和当前文档的诊断，保留本页真实失败', () => {
  const page = { __pilotDiagSince: 100 };
  const session = {
    page,
    console: [
      { page, ts: 99, type: 'error', text: '过期错误' },
      { page: {}, ts: 110, type: 'pageerror', text: '其他标签页' }
    ],
    network: [
      { page, ts: 90, method: 'GET', url: '/obsolete', status: 500 },
      { page: {}, ts: 110, method: 'GET', url: '/other', status: 404 }
    ]
  };
  assert.equal(summarizeLayoutAudit({}, collectRuntimeAudit(session)).layoutAudit.pass, true);
  session.network.push({ page, ts: 110, method: 'POST', url: '/save', status: 503 });
  const runtime = collectRuntimeAudit(session);
  assert.deepEqual(runtime.failedRequests, ['503 POST /save']);
  assert.equal(summarizeLayoutAudit({}, runtime).layoutAudit.pass, false);
  assert.equal(session.network.length, 3, '审计不得清空其他标签的诊断');
});

test('已执行动作的后续观察失败只建议复查，不重发；停止控制优先', async () => {
  const engine = createSnapshotEngine({ handlers: { observe: async () => { throw new Error('个人路径'); } } });
  const args = { observeAfter: true, observePath: 'shot.png' };
  const clicked = { text: '已点击保存' };
  const result = await engine.attachObserveAfter({}, args, clicked);
  assert.equal(result.observationFailed, true);
  assert.match(result.text, /已点击保存.*\n.*单独 observe.*不要重放/);
  assert.doesNotMatch(result.text, /个人路径/);
  await assert.rejects(engine.attachObserveAfter({ controlAborted: true }, args, clicked));
});

test('检查过程中切换标签、改变视口或停止控制会作废本次截图', async () => {
  for (const change of ['tab', 'viewport', 'stop']) {
    const page = {
      url: () => 'http://localhost/check',
      evaluate: async (fn) => {
        if (fn === auditPageLayout) return { totals: {} };
        if (String(fn).includes('performance.timeOrigin ===')) return change !== 'viewport';
        return { timeOrigin: 1, viewport: { width: 390, height: 844 } };
      },
      screenshot: async () => {
        if (change === 'tab') current.page = {};
        if (change === 'stop') current.controlAborted = true;
        return Buffer.from('not a real screenshot');
      }
    };
    const current = { page, activeTabId: 'tab-1' };
    const handlers = createObserveHandlers({ pageOf: () => page, pageTitle: () => '', screenshotMasks: () => [] });
    await assert.rejects(handlers.inspect({ layout: true, observeAfter: true, observePath: 'shot.png' }, current),
      /页面或视口已变化|用户已停止自动控制/);
  }
});
