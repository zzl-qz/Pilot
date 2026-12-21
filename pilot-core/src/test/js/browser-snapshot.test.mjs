import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import {
  AGENT_DRIVING_OPS,
  SNAPSHOT_SCRIPT,
  activeShortInflightCount,
  buildActionDelta,
  captureActionBaseline,
  computeSnapshotDiff,
  controlStatusLabel,
  createSessionState,
  frameScopeFor,
  handlers,
  isTopLevelNavigationRequest,
  prepareTarget,
  refFingerprintDrifted,
  registerLocalTab,
  resolveTargetLocator,
  settle,
  snapshotData
} from '../../main/resources/browser/browser-sidecar.mjs';
import { COORDINATE_HEAL_FN, REF_IDENTITY_FN } from '../../main/resources/browser/control-overlay.mjs';

const snapshot = eval(SNAPSHOT_SCRIPT);

function node(tag, options = {}) {
  const element = {
    tagName: tag.toUpperCase(),
    children: options.children ?? [],
    childNodes: options.childNodes ?? [],
    textContent: options.text ?? '',
    innerText: options.innerText ?? '',
    id: options.id ?? '',
    tabIndex: options.tabIndex ?? -1,
    isContentEditable: false,
    type: options.type ?? '',
    value: options.value ?? '',
    autocomplete: options.autocomplete ?? '',
    name: options.name ?? '',
    alt: '',
    disabled: false,
    hidden: options.hidden === true,
    style: {
      display: options.display ?? 'block',
      visibility: options.visibility ?? 'visible',
      opacity: options.opacity ?? '1',
    },
    rect: options.rect ?? { width: 40, height: 20 },
    attrs: { ...(options.attrs ?? {}) },
    getAttribute(name) {
      return this.attrs[name] ?? null;
    },
    setAttribute(name, value) {
      this.attrs[name] = String(value);
    },
    removeAttribute(name) {
      delete this.attrs[name];
    },
    hasAttribute(name) {
      return name === 'hidden' ? this.hidden : Object.hasOwn(this.attrs, name);
    },
    getBoundingClientRect() {
      return this.rect;
    },
  };
  return element;
}

function flatten(root, found = []) {
  if (!root) return found;
  found.push(root);
  for (const child of root.children) flatten(child, found);
  return found;
}

function mount(body) {
  globalThis.Node = { TEXT_NODE: 3 };
  globalThis.getComputedStyle = (element) => element.style;
  globalThis.location = { href: 'http://localhost:5185/' };
  globalThis.document = {
    title: 'Pilot',
    body,
    getElementById() {
      return null;
    },
    querySelectorAll(selector) {
      const all = flatten(body);
      if (String(selector).includes('data-pilot-ref')) {
        return all.filter((item) => item.attrs['data-pilot-ref']);
      }
      return all.filter((item) => item.tagName === 'BUTTON' || item.tagName === 'A' || item.tagName === 'INPUT');
    },
  };
}

test('零尺寸容器里的按钮仍然能点到', () => {
  const button = node('button', { text: '新任务', rect: { width: 36, height: 36 } });
  const shell = node('div', { rect: { width: 0, height: 0 }, children: [button] });
  mount(node('body', { rect: { width: 0, height: 0 }, children: [shell] }));

  const result = snapshot({ nodes: 200, chars: 20_000 });

  assert.ok(result.interactive >= 1);
  assert.equal(button.attrs['data-pilot-ref'], 'e1');
});

test('display none 的子树不会被收进快照', () => {
  const hidden = node('button', { text: '藏起来', display: 'none', rect: { width: 36, height: 36 } });
  mount(node('body', { children: [hidden] }));

  const result = snapshot({ nodes: 200, chars: 20_000 });

  assert.equal(result.interactive, 0);
  assert.equal(hidden.attrs['data-pilot-ref'], undefined);
});

test('空的新任务页会标成 freshTask', () => {
  const body = node('body', { innerText: '从一个任务开始', rect: { width: 800, height: 600 } });
  mount(body);

  const result = snapshot({ nodes: 200, chars: 20_000 });

  assert.equal(result.freshTask, true);
});

test('敏感表单值和 agent 动作提示不会进入快照', () => {
  const token = node('input', { type: 'text', name: 'apiToken', value: 'token-value-must-not-leak' });
  const code = node('input', { type: 'text', autocomplete: 'one-time-code', value: '184203' });
  const hidden = node('input', { type: 'hidden', name: 'csrf', value: 'csrf-token-must-not-leak' });
  const secret = node('textarea', { name: 'clientSecret', value: 'private-note-must-not-leak' });
  const overlay = node('div', { text: '正在填写：验证码', attrs: { 'data-pilot-agent-overlay': 'true' } });
  mount(node('body', { children: [token, code, hidden, secret, overlay] }));

  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  assert.match(text, /value=\[已遮挡\]/);
  assert.doesNotMatch(text, /token-value-must-not-leak|184203|csrf-token-must-not-leak|private-note-must-not-leak|正在填写/);
});

test('支持开放 Shadow DOM、常见表单属性扩展，并忽略覆盖层内部停止按钮', () => {
  const shadowBtn = node('button', { text: '阴影保存', rect: { width: 80, height: 30 } });
  const host = node('div', { rect: { width: 100, height: 40 } });
  host.shadowRoot = { children: [shadowBtn] };

  const roInput = node('input', { type: 'text', value: 'locked', attrs: {} });
  roInput.readOnly = true;
  roInput.required = true;

  const stopBtn = node('button', { text: '停止控制', rect: { width: 90, height: 28 }, attrs: { 'data-pilot-stop-btn': 'true' } });
  const overlay = node('div', { children: [stopBtn], attrs: { 'data-pilot-agent-overlay': 'true' } });
  stopBtn.closest = (sel) => (sel === '[data-pilot-agent-overlay]' ? overlay : null);
  overlay.closest = (sel) => (sel === '[data-pilot-agent-overlay]' ? overlay : null);

  mount(node('body', { children: [host, roInput, overlay] }));

  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  assert.match(text, /阴影保存/);
  assert.match(text, /readonly/);
  assert.match(text, /required/);
  assert.doesNotMatch(text, /停止控制/);
});

test('快照深入可访问同源 iframe 并标记 frame 链路，跨域 iframe 安全跳过', () => {
  const innerBtn = node('button', { text: '帧内保存', rect: { width: 88, height: 30 } });
  const innerBody = node('body', { children: [innerBtn] });
  const sameOriginFrame = node('iframe', {
    attrs: { title: '内嵌表单' },
    rect: { width: 320, height: 180 }
  });
  sameOriginFrame.contentDocument = { body: innerBody };

  const blockedFrame = node('iframe', {
    attrs: { title: '外部支付页' },
    rect: { width: 320, height: 120 }
  });
  Object.defineProperty(blockedFrame, 'contentDocument', {
    get() {
      throw new Error('Blocked a frame with origin');
    }
  });

  mount(node('body', { children: [sameOriginFrame, blockedFrame] }));

  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  assert.equal(sameOriginFrame.attrs['data-pilot-frame'], 'f1');
  assert.equal(innerBtn.attrs['data-pilot-ref'], 'e1');
  assert.deepEqual(result.refFrames.e1, ['f1']);
  assert.match(text, /iframe "内嵌表单" \[frame=f1\]/);
  assert.match(text, /button "帧内保存" \[ref=e1\]/);
  assert.match(text, /iframe（跨域或未加载，内容不在快照内） "外部支付页"/);
});

test('browser-sidecar 页内受控悬浮胶囊按钮文案统一为「停止控制」', () => {
  const overlaySource = readFileSync(new URL('../../main/resources/browser/control-overlay.mjs', import.meta.url), 'utf8');
  assert.match(overlaySource, /stopBtn\.textContent\s*=\s*'停止控制'/);
  assert.doesNotMatch(overlaySource, /停止控制\s*\(Stop\)/);
});

test('快照识别 React/Vue cursor:pointer 卡片与图标 title，并跳过 SoM 覆盖层与按钮内冗余子节点', () => {
  const card = node('div', {
    text: '查看详情',
    rect: { left: 20, top: 40, width: 160, height: 44 },
    style: { display: 'block', visibility: 'visible', opacity: '1', cursor: 'pointer' }
  });
  card.style.cursor = 'pointer';
  const iconBtn = node('button', {
    text: '',
    attrs: { title: '关闭面板' },
    rect: { left: 220, top: 40, width: 32, height: 32 }
  });
  const somBadge = node('span', {
    text: 'e1',
    attrs: { 'data-pilot-som-overlay': 'true' },
    rect: { left: 20, top: 24, width: 20, height: 14 }
  });
  mount(node('body', { children: [card, iconBtn, somBadge] }));

  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  assert.equal(card.attrs['data-pilot-ref'], 'e1');
  assert.equal(iconBtn.attrs['data-pilot-ref'], 'e2');
  assert.match(text, /clickable "查看详情" \[ref=e1\] @\(100,62\)/);
  assert.match(text, /button "关闭面板" \[ref=e2\] @\(236,56\)/);
  assert.equal(result.marks.length, 2);
  assert.doesNotMatch(text, /- text "e1"/);
});

test('顶层遮挡过滤跳过被弹窗遮住元素的 SoM 编号，并识别可见模态框且不误判模态框内按钮', () => {
  const bgBtn = node('button', {
    text: '底层提交',
    rect: { left: 40, top: 40, width: 100, height: 32 }
  });
  const partialBtn = node('button', {
    text: '半露按钮',
    rect: { left: 200, top: 40, width: 100, height: 32 }
  });
  const modalBtn = node('button', {
    text: '确认删除',
    rect: { left: 80, top: 140, width: 90, height: 32 }
  });
  const modalSelfHitBtn = node('button', {
    text: '取消操作',
    rect: { left: 200, top: 140, width: 90, height: 32 }
  });
  const modal = node('div', {
    attrs: { role: 'dialog', 'aria-modal': 'true', 'aria-label': '删除确认弹窗' },
    rect: { left: 20, top: 20, width: 380, height: 260 },
    children: [modalBtn, modalSelfHitBtn]
  });
  modalBtn.parentNode = modal;
  modalSelfHitBtn.parentNode = modal;
  const stickyHeader = node('header', { text: '吸顶头', rect: { left: 0, top: 0, width: 600, height: 60 } });

  mount(node('body', { children: [bgBtn, partialBtn, modal, stickyHeader] }));
  globalThis.document.elementFromPoint = (x, y) => {
    // 底层按钮所有探测点均命中 modal 遮罩
    if (x >= 40 && x <= 140 && y >= 40 && y <= 72) return modal;
    // 半露按钮：中心被吸顶头挡住，但底部回退点命中自身
    if (x >= 200 && x <= 300 && y >= 40 && y <= 72) {
      return y >= 62 ? partialBtn : stickyHeader;
    }
    // 模态框内按钮：一个直接命中自身，另一个模拟命中模态框宿主
    if (x >= 80 && x <= 170 && y >= 140 && y <= 172) return modalBtn;
    if (x >= 200 && x <= 290 && y >= 140 && y <= 172) return modal;
    return null;
  };

  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  assert.match(text, /button "底层提交" \[ref=e1\] @\(90,56\) \[occluded\]/);
  assert.doesNotMatch(text, /button "半露按钮"[^\n]*\[occluded\]/);
  assert.doesNotMatch(text, /button "确认删除"[^\n]*\[occluded\]/);
  assert.doesNotMatch(text, /button "取消操作"[^\n]*\[occluded\]/);
  assert.equal(result.occludedInteractive, 1);
  assert.equal(result.inViewInteractive, 3);
  assert.deepEqual(result.modals, ['删除确认弹窗']);
  // SoM 编号角标跳过完全遮挡的底层按钮
  assert.deepEqual(result.marks.map((m) => m.ref), ['e2', 'e3', 'e4']);
});

test('快照补全现代组件角色（listbox/spinbutton/gridcell/row）、自定义图标按钮与扩展指纹字段', () => {
  const spin = node('div', {
    attrs: { role: 'spinbutton', 'aria-label': '数量', name: 'qty', 'data-testid': 'qty-input' },
    rect: { left: 10, top: 10, width: 80, height: 30 }
  });
  const list = node('div', {
    attrs: { role: 'listbox', 'aria-label': '状态列表' },
    rect: { left: 10, top: 50, width: 140, height: 60 },
    children: [
      node('div', { attrs: { role: 'row', 'aria-label': '第一行' }, rect: { left: 10, top: 50, width: 140, height: 28 }, children: [
        node('div', { attrs: { role: 'gridcell' }, text: '已完成', rect: { left: 10, top: 50, width: 100, height: 28 } })
      ] })
    ]
  });
  const svgIconBtn = node('svg', {
    attrs: { role: 'button', 'aria-label': '刷新列表' },
    rect: { left: 200, top: 10, width: 24, height: 24 },
    children: [node('path', { rect: { left: 200, top: 10, width: 24, height: 24 } })]
  });
  const fontIconBtn = node('i', {
    attrs: { 'data-icon': 'close' },
    rect: { left: 240, top: 10, width: 20, height: 20 }
  });
  fontIconBtn.className = 'icon-close';
  fontIconBtn.style.cursor = 'pointer';
  const emailInput = node('input', {
    type: 'email',
    name: 'userEmail',
    attrs: { name: 'userEmail', placeholder: '输入邮箱' },
    rect: { left: 10, top: 130, width: 200, height: 32 }
  });
  emailInput.placeholder = '输入邮箱';

  mount(node('body', { children: [spin, list, svgIconBtn, fontIconBtn, emailInput] }));
  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  assert.match(text, /spinbutton "数量"/);
  assert.match(text, /listbox "状态列表"/);
  assert.match(text, /row "第一行"/);
  assert.match(text, /gridcell "已完成"/);
  assert.match(text, /button "刷新列表"/);
  assert.match(text, /clickable "close"/);
  const emailFp = Object.values(result.refFingerprints).find((fp) => fp.name === 'userEmail');
  assert.ok(emailFp);
  assert.equal(emailFp.type, 'email');
  assert.equal(emailFp.cx, 110);
  assert.equal(emailFp.cy, 146);
});

test('增量快照 Diff（computeSnapshotDiff 与 snapshotData diff=true）：小变化输出增量、超 50% 或换 URL 回退完整并始终刷新 ref', async () => {
  const prev = [
    { key: 'button|button|保存|save|||', line: '- button "保存" [ref=e1] @(40,20)', comparable: '- button "保存"' },
    { key: 'button|button|取消|cancel|||', line: '- button "取消" [ref=e2] @(120,20)', comparable: '- button "取消"' },
    { key: '|input|用户名||username|请输入|', line: '- input "用户名" [ref=e3] @(80,60) type=text', comparable: '- input "用户名" type=text' },
    { key: 'checkbox|input|记住我||remember||', line: '- checkbox "记住我" [ref=e4] @(40,100) unchecked', comparable: '- checkbox "记住我" unchecked' }
  ];
  // 变更 1 项（记住我 checked）、新增 1 项（导出）、保留 2 项 -> 变化率 2/5 = 40% <= 50%
  const nextMinor = [
    { key: 'button|button|保存|save|||', line: '- button "保存" [ref=e1] @(40,22)', comparable: '- button "保存"' },
    { key: 'button|button|取消|cancel|||', line: '- button "取消" [ref=e2] @(120,22)', comparable: '- button "取消"' },
    { key: '|input|用户名||username|请输入|', line: '- input "用户名" [ref=e3] @(80,62) type=text', comparable: '- input "用户名" type=text' },
    { key: 'checkbox|input|记住我||remember||', line: '- checkbox "记住我" [ref=e4] @(40,102) checked', comparable: '- checkbox "记住我" checked' },
    { key: 'button|button|导出|export|||', line: '- button "导出" [ref=e5] @(200,22)', comparable: '- button "导出"' }
  ];
  const minor = computeSnapshotDiff(prev, nextMinor);
  assert.equal(minor.fallback, false);
  assert.equal(minor.added.length, 1);
  assert.equal(minor.removed.length, 0);
  assert.equal(minor.changed.length, 1);
  assert.match(minor.diffLines.join('\n'), /\[增量变化\] \+1 新增 \/ -0 移除 \/ ~1 变更/);
  assert.match(minor.diffLines.join('\n'), /\+ - button "导出" \[ref=e5\]/);
  assert.match(minor.diffLines.join('\n'), /~ - checkbox "记住我" \[ref=e4\]/);

  // 变化率 > 50% 自动回退完整快照
  const nextMajor = [
    { key: 'button|button|全新A||||', line: '- button "全新A" [ref=e1]', comparable: '- button "全新A"' },
    { key: 'button|button|全新B||||', line: '- button "全新B" [ref=e2]', comparable: '- button "全新B"' }
  ];
  assert.equal(computeSnapshotDiff(prev, nextMajor).fallback, true);

  // 端到端验证 snapshotData({ diff: true }) 维护 session 基线并刷新 refFingerprints
  let evalRound = 0;
  let currentUrl = 'http://localhost:5173/dashboard';
  const mockPage = {
    url: () => currentUrl,
    isClosed: () => false,
    mainFrame: () => ({}),
    frames: () => [],
    async evaluate() {
      evalRound += 1;
      const items = evalRound === 1 ? prev : evalRound === 2 ? nextMinor : prev;
      return {
        title: '仪表盘',
        url: currentUrl,
        lines: items.map((i) => i.line),
        interactive: items.length,
        nextCounter: items.length,
        inViewInteractive: items.length,
        occludedInteractive: 0,
        offscreenInteractive: 0,
        modals: ['确认框'],
        items,
        marks: [],
        scroll: { x: 0, y: 0, width: 1280, height: 800, viewportWidth: 1280, viewportHeight: 800, percent: 100 },
        truncated: false,
        empty: false,
        freshTask: false,
        refFrames: {},
        refFingerprints: { e5: { tag: 'button', role: 'button', label: '导出', id: 'export' } }
      };
    }
  };
  const session = createSessionState('s-diff', null, mockPage);
  const full = await snapshotData(session, { diff: true });
  assert.equal(full.diffApplied, false);
  assert.match(full.text, /活动模态框: "确认框"/);

  const deltaSnap = await snapshotData(session, { diff: true });
  assert.equal(deltaSnap.diffApplied, true);
  assert.match(deltaSnap.text, /\[增量变化\] \+1 新增 \/ -0 移除 \/ ~1 变更/);
  assert.equal(session.refFingerprints.e5.label, '导出');

  // URL 变化自动回退完整快照
  currentUrl = 'http://localhost:5173/settings';
  const switched = await snapshotData(session, { diff: true });
  assert.equal(switched.diffApplied, false);
  assert.doesNotMatch(switched.text, /\[增量变化\]/);
});

test('跨源/动态子帧扫描跳过空白、敏感与人机验证帧，为有效子帧分配 x1 并在 frameScopeFor / prepareTarget 路由到对应 Frame', async () => {
  const mainFrame = { url: () => 'http://localhost:5173/', isDetached: () => false };
  const blankFrame = { url: () => 'about:blank', isDetached: () => false };
  const sensitiveFrame = { url: () => 'https://checkout.stripe.com/pay/cs_test', isDetached: () => false };
  const captchaFrame = { url: () => 'https://challenges.cloudflare.com/turnstile/v0', isDetached: () => false };
  const sameOriginVisited = {
    url: () => 'http://localhost:5173/inner',
    name: () => 'same-origin',
    isDetached: () => false,
    evaluate: async () => ({ skipped: true })
  };

  let widgetEvaluated = false;
  let widgetLocatorUsed = '';
  const widgetLocator = {
    first() { return this; },
    count: async () => 1,
    boundingBox: async () => ({ x: 10, y: 10, width: 80, height: 30 }),
    evaluate: async (fn) => {
      if (String(fn).includes('scrollIntoView')) return undefined;
      if (String(fn).includes('accessibleLabel')) return { tag: 'button', role: 'button', label: '子帧确认', id: '', testId: '', name: '', type: '', placeholder: '' };
      return { ok: true, label: '子帧确认', hitX: 50, hitY: 25, relX: 40, relY: 15 };
    }
  };
  const crossFrame = {
    url: () => 'https://widget.example.test/embed',
    name: () => 'widget-frame',
    isDetached: () => false,
    frameElement: async () => ({
      boundingBox: async () => ({ x: 200, y: 100, width: 300, height: 200 }),
      evaluate: async () => undefined
    }),
    locator: (sel) => {
      widgetLocatorUsed = sel;
      return widgetLocator;
    },
    evaluate: async (expr) => {
      widgetEvaluated = true;
      assert.match(expr, /"frameId":"x1"/);
      assert.match(expr, /"startCounter":1/);
      return {
        skipped: false,
        lines: ['- button "子帧确认" [ref=e2] @(50,25)'],
        interactive: 1,
        nextCounter: 2,
        inViewInteractive: 1,
        occludedInteractive: 0,
        offscreenInteractive: 0,
        modals: [],
        items: [{ key: 'button|button|子帧确认||||x1', line: '- button "子帧确认" [ref=e2] @(50,25)', comparable: '- button "子帧确认"' }],
        marks: [{ ref: 'e2', kind: 'button', label: '子帧确认', category: 'action', x: 10, y: 10, width: 80, height: 30, cx: 50, cy: 25 }],
        refFrames: { e2: ['x1'] },
        refFingerprints: { e2: { tag: 'button', role: 'button', label: '子帧确认', id: '', testId: '', name: '', type: '', placeholder: '', cx: 50, cy: 25 } }
      };
    }
  };

  let mainDomFrameLocatorCalled = false;
  const page = {
    url: () => 'http://localhost:5173/',
    isClosed: () => false,
    mainFrame: () => mainFrame,
    frames: () => [mainFrame, blankFrame, sensitiveFrame, captchaFrame, sameOriginVisited, crossFrame],
    viewportSize: () => ({ width: 1280, height: 800 }),
    frameLocator: () => {
      mainDomFrameLocatorCalled = true;
      throw new Error('x1 不应通过主文档 iframe[data-pilot-frame] 查找');
    },
    evaluate: async (fnOrExpr) => {
      if (typeof fnOrExpr === 'string') {
        return {
          title: '宿主页',
          url: 'http://localhost:5173/',
          lines: ['- button "主页按钮" [ref=e1] @(50,20)'],
          interactive: 1,
          nextCounter: 1,
          inViewInteractive: 1,
          occludedInteractive: 0,
          offscreenInteractive: 0,
          modals: [],
          items: [{ key: 'button|button|主页按钮||||', line: '- button "主页按钮" [ref=e1] @(50,20)', comparable: '- button "主页按钮"' }],
          marks: [],
          scroll: { x: 0, y: 0, width: 1280, height: 800, viewportWidth: 1280, viewportHeight: 800, percent: 100 },
          truncated: false,
          empty: false,
          freshTask: false,
          refFrames: {},
          refFingerprints: { e1: { tag: 'button', role: 'button', label: '主页按钮' } }
        };
      }
      return undefined;
    }
  };

  const session = createSessionState('s-cross', null, page);
  const snap = await snapshotData(session);
  assert.equal(widgetEvaluated, true);
  assert.deepEqual(session.refFrames.e2, ['x1']);
  assert.deepEqual(session.crossFrames.x1, { id: 'x1', url: 'https://widget.example.test/embed', name: 'widget-frame' });
  assert.match(snap.text, /iframe \[frame=x1\] "widget-frame"/);
  assert.match(snap.text, /button "子帧确认" \[ref=e2\]/);
  // 跨源子帧 mark 已按 frameElement 位置偏移到主视口坐标
  assert.equal(snap.raw.marks[0].x, 210);
  assert.equal(snap.raw.marks[0].y, 110);

  assert.equal(frameScopeFor(session, { ref: 'e2' }), crossFrame);
  const prepared = await prepareTarget(session, { ref: 'e2' }, 'click', { requireHitTest: true });
  assert.equal(mainDomFrameLocatorCalled, false);
  assert.equal(widgetLocatorUsed, '[data-pilot-ref="e2"]');
  assert.equal(prepared.locator, widgetLocator);
});

test('多级自愈定位：data-pilot-ref 被清除后依次通过 [name]、getByLabel 与原坐标 (cx,cy) 恢复，并在 click 回复注明重定位', async () => {
  function makeMockLocator({ count = 0, visible = true, identity = null, onStamp = null, onClick = null } = {}) {
    return {
      first() { return this; },
      nth() { return this; },
      count: async () => count,
      isVisible: async () => visible,
      boundingBox: async () => ({ x: 20, y: 30, width: 100, height: 32 }),
      click: async () => { if (onClick) onClick(); },
      evaluate: async (fn, arg) => {
        const src = String(fn);
        if (src.includes('setAttribute')) {
          if (onStamp) onStamp(arg);
          return undefined;
        }
        if (src.includes('scrollIntoView')) return undefined;
        if (src.includes('aria-expanded')) return '';
        if (src.includes('accessibleLabel') && !src.includes('visLeft')) return identity;
        return { ok: true, label: identity?.label || '', hitX: 70, hitY: 46, relX: 50, relY: 16 };
      }
    };
  }

  // (a1) 通过 [name] 同 tag 自愈
  let stampedByName = '';
  const nameTarget = makeMockLocator({
    count: 1,
    identity: { tag: 'input', role: '', label: '手机号', id: '', testId: '', name: 'phone', type: 'tel', placeholder: '' },
    onStamp: (ref) => { stampedByName = ref; }
  });
  const pageA = {
    url: () => 'http://localhost:5173/form',
    isClosed: () => false,
    locator: (sel) => (sel === 'input[name="phone"][type="tel"]' ? nameTarget : makeMockLocator({ count: 0 })),
    getByRole: () => makeMockLocator({ count: 0 }),
    getByLabel: () => makeMockLocator({ count: 0 }),
    getByPlaceholder: () => makeMockLocator({ count: 0 }),
    getByText: () => makeMockLocator({ count: 0 }),
    evaluate: async () => false
  };
  const sessionA = createSessionState('s-heal-a', null, pageA);
  sessionA.refFingerprints.e1 = { tag: 'input', role: '', label: '手机号', id: '', testId: '', name: 'phone', type: 'tel', placeholder: '', cx: 70, cy: 46 };
  const resA = await resolveTargetLocator(sessionA, { ref: 'e1' });
  assert.equal(resA.recovered, true);
  assert.equal(stampedByName, 'e1');

  // (a2) 通过 getByLabel 自愈并验证 click 回复带重定位提示
  let clicked = false;
  let stampedByLabel = false;
  const labelTarget = makeMockLocator({
    count: 1,
    identity: { tag: 'button', role: 'button', label: '立即保存', id: '', testId: '', name: '', type: '', placeholder: '' },
    onStamp: () => { stampedByLabel = true; },
    onClick: () => { clicked = true; }
  });
  const pageB = {
    url: () => 'http://localhost:5173/form',
    title: async () => '编辑页',
    isClosed: () => false,
    viewportSize: () => ({ width: 1280, height: 800 }),
    once() {},
    off() {},
    waitForLoadState: async () => undefined,
    locator: (sel) => (sel === '[data-pilot-ref="e2"]' && stampedByLabel ? labelTarget : makeMockLocator({ count: 0 })),
    getByRole: () => makeMockLocator({ count: 0 }),
    getByLabel: (lbl) => (lbl === '立即保存' ? labelTarget : makeMockLocator({ count: 0 })),
    getByPlaceholder: () => makeMockLocator({ count: 0 }),
    getByText: () => makeMockLocator({ count: 0 }),
    evaluate: async () => null
  };
  const sessionB = createSessionState('s-heal-b', null, pageB);
  sessionB.refFingerprints.e2 = { tag: 'button', role: 'button', label: '立即保存', id: '', testId: '', name: '', type: '', placeholder: '', cx: 70, cy: 46 };
  const clickReply = await handlers.click({ ref: 'e2' }, sessionB);
  assert.equal(clicked, true);
  assert.match(clickReply.text, /元素重渲染后已自动重定位/);

  // (b) 所有属性/语义候选未命中时，回退原坐标 (cx, cy) 重新打标并恢复
  let coordStamped = false;
  const coordTarget = makeMockLocator({
    count: 1,
    identity: { tag: 'button', role: 'button', label: '动态图标', id: '', testId: '', name: '', type: '', placeholder: '' }
  });
  const pageC = {
    url: () => 'http://localhost:5173/form',
    isClosed: () => false,
    locator: (sel) => (sel === '[data-pilot-ref="e3"]' && coordStamped ? coordTarget : makeMockLocator({ count: 0 })),
    getByRole: () => makeMockLocator({ count: 0 }),
    getByLabel: () => makeMockLocator({ count: 0 }),
    getByPlaceholder: () => makeMockLocator({ count: 0 }),
    getByText: () => makeMockLocator({ count: 0 }),
    evaluate: async (_fn, arg) => {
      if (arg && arg.px === 320 && arg.py === 180 && arg.ref === 'e3') {
        coordStamped = true;
        return true;
      }
      return false;
    }
  };
  const sessionC = createSessionState('s-heal-c', null, pageC);
  sessionC.refFingerprints.e3 = { tag: 'button', role: 'button', label: '动态图标', id: '', testId: '', name: '', type: '', placeholder: '', cx: 320, cy: 180 };
  const resC = await resolveTargetLocator(sessionC, { ref: 'e3' });
  assert.equal(resC.recovered, true);
  assert.equal(coordStamped, true);
});

test('智能 SPA settle 忽略超过 10 秒的陈旧挂起流，等待短周期 fetch 归零；wait 支持 loadState 与 responseUrl', async () => {
  const session = createSessionState('s-settle', null, {
    url: () => 'http://localhost:5173/spa',
    isClosed: () => false,
    once() {},
    off() {},
    waitForLoadState: async (state) => {
      assert.ok(['domcontentloaded', 'load', 'networkidle'].includes(state));
    },
    waitForResponse: async (predicate) => {
      const resp = { url: () => 'http://localhost:5173/api/orders?token=secret', status: () => 200 };
      assert.equal(predicate(resp), true);
      return resp;
    },
    evaluate: async () => undefined
  });

  // 陈旧 SSE 流（12 秒前）自动忽略，短周期 fetch（刚发出）被跟踪
  const staleSse = { id: 'sse' };
  const shortFetch = { id: 'fetch' };
  session.inflightRequests.set(staleSse, { type: 'fetch', startedAt: Date.now() - 12_000, page: session.page });
  session.inflightRequests.set(shortFetch, { type: 'fetch', startedAt: Date.now(), page: session.page });
  assert.equal(activeShortInflightCount(session), 1);
  assert.equal(session.inflightRequests.has(staleSse), false);

  // 80ms 后短周期请求完成，settle 等待其归零再返回
  setTimeout(() => session.inflightRequests.delete(shortFetch), 80);
  const t0 = Date.now();
  await settle(session.page, session);
  assert.ok(Date.now() - t0 >= 65);
  assert.equal(activeShortInflightCount(session), 0);

  // wait 支持 loadState 与 responseUrl（且脱敏响应 URL）
  const lsRes = await handlers.wait({ loadState: 'networkidle' }, session);
  assert.match(lsRes.text, /networkidle/);
  await assert.rejects(() => handlers.wait({ loadState: 'bogus' }, session), /loadState/);

  const respRes = await handlers.wait({ responseUrl: '/api/orders' }, session);
  assert.match(respRes.text, /HTTP 200/);
  assert.doesNotMatch(respRes.text, /secret/);
});

test('buildActionDelta 报告新开标签、页面告警/校验错误、展开下拉项数、聚焦元素与滚动变化', async () => {
  let currentScroll = 0;
  const page1 = {
    url: () => 'http://localhost:5173/app',
    isClosed: () => false,
    evaluate: async (fn) => {
      const src = String(fn);
      if (src.includes('scrollTop') && !src.includes('alerts')) return currentScroll;
      return {
        modalHint: '',
        alerts: ['邮箱格式不正确', '提交失败'],
        dropdownOptionCount: 4,
        focused: { tag: 'input', role: 'combobox', label: '所属部门' },
        scrollY: currentScroll
      };
    }
  };
  const page2 = {
    url: () => 'http://localhost:5173/detail',
    isClosed: () => false,
    evaluate: page1.evaluate
  };
  const session = createSessionState('s-delta', null, page1);
  registerLocalTab(session, page1);
  const baseline = await captureActionBaseline(session);
  assert.equal(baseline.tabCount, 1);
  assert.equal(baseline.activeTabId, 'tab-1');
  assert.equal(baseline.scrollY, 0);

  // 模拟动作后新开标签并发生滚动
  registerLocalTab(session, page2);
  session.page = page2;
  currentScroll = 360;

  const delta = await buildActionDelta(session, baseline);
  assert.match(delta, /新开标签 tab-2/);
  assert.match(delta, /页面提示\/校验: "邮箱格式不正确"、"提交失败"/);
  assert.match(delta, /已展开下拉选项 4 项/);
  assert.match(delta, /当前聚焦: combobox "所属部门"/);
  assert.match(delta, /滚动变化: y=0 → 360px/);
});

test('动作回执只列本次同标签写请求，区分响应与等待，不串用后台标签错误', async () => {
  const page = { url: () => 'http://localhost:5173/app', isClosed: () => false, evaluate: async () => null };
  const other = { ...page };
  const session = createSessionState('s-action', null, page);
  const write = { page, type: 'fetch', method: 'POST', url: 'http://localhost:5173/api/save?token=private', status: 200 };
  session.network.push({ ...write, url: 'http://localhost:5173/api/old', status: 500 });
  const baseline = await captureActionBaseline(session);
  session.network.push({ ...write, method: 'OPTIONS' }, { ...write, method: 'GET' },
    { ...write, status: 500 }, { ...write, status: null },
    { ...write, page: other, url: 'http://localhost:5173/api/other', status: 403 });
  session.console.push({ page, type: 'error', text: '保存失败' }, { page: other, type: 'error', text: '后台错误' });
  const delta = await buildActionDelta(session, baseline);
  assert.match(delta, /保存失败/);
  assert.match(delta, /写请求 2 条/);
  assert.match(delta, /POST .*api\/save.*→ 500/);
  assert.match(delta, /等待响应/);
  assert.doesNotMatch(delta, /private|other|后台错误|OPTIONS|GET|api\/old/);
  const retry = await captureActionBaseline(session);
  session.network.push(write);
  assert.match(await buildActionDelta(session, retry), /写请求 1 条.*POST .*→ 200/);
});

test('敏感跳转后动作回执不读取页面告警、焦点或请求明细', async () => {
  let url = 'http://localhost:5173/app';
  const page = { url: () => url, isClosed: () => false, evaluate: async () => ({ alerts: ['private alert'] }) };
  const session = createSessionState('s-secret', null, page);
  const baseline = await captureActionBaseline(session);
  url = 'https://example.com/login';
  session.network.push({ page, type: 'fetch', method: 'POST', url: 'https://example.com/private', status: 403 });
  const delta = await buildActionDelta(session, baseline);
  assert.match(delta, /敏感/);
  assert.doesNotMatch(delta, /private/);
});

test('清空当前标签诊断不删除其他标签记录，按方法过滤排除预检与后台读取', async () => {
  const page = { url: () => 'http://localhost:5173/app', isClosed: () => false };
  const other = { ...page };
  const session = createSessionState('s-logs', null, page);
  const request = { page, type: 'fetch', method: 'POST', url: 'http://localhost:5173/api/save', status: 500 };
  session.network.push(request, { ...request, method: 'OPTIONS', status: 204 },
    { ...request, method: 'GET', status: 200 }, { ...request, page: other });
  session.console.push({ page, type: 'error', text: '保存失败' }, { page: other, type: 'error', text: '后台错误' });
  const result = await handlers.network({ method: 'post', filter: '/api/save', clear: true }, session);
  assert.match(result.text, /网络请求 1 条/);
  assert.match(result.text, /POST .*→ 500/);
  assert.equal(result.failedRequests, 1);
  assert.equal((await handlers.console({ clear: true }, session)).consoleErrors, 1);
  session.page = other;
  assert.match((await handlers.console({}, session)).text, /后台错误/);
  assert.match((await handlers.network({}, session)).text, /POST .*→ 500/);
});

test('归还控制后清除同页增量基线，页面脚本未清掉的旧 ref 也不可用', async () => {
  const page = {
    url: () => 'http://localhost:5173/app', isClosed: () => false,
    evaluate: async () => { throw new Error('正在跳转'); },
    locator: () => ({ first() { return this; }, count: async () => 1 })
  };
  const session = createSessionState('s-handoff', null, page);
  session.lastSnapshotUrl = page.url();
  session.lastSnapshotItems = new Map([['e1', '旧状态']]);
  session.refFingerprints.e1 = { tag: 'button', label: '提交' };
  await handlers['invalidate-refs']({}, session);
  assert.equal(session.lastSnapshotUrl, null);
  assert.equal(session.lastSnapshotItems, null);
  await assert.rejects(() => resolveTargetLocator(session, { ref: 'e1' }), /重新.*snapshot/);
});

test('等待指定方法的响应排除预检，超时保留当前标签待响应状态，停止后不再观察', async () => {
  const url = 'http://localhost:5173/api/save?token=private';
  const session = createSessionState('s-response', null, {
    url: () => 'http://localhost:5173/app', isClosed: () => false, once() {}, off() {},
    waitForResponse: async (predicate) => {
      const responses = ['OPTIONS', 'GET', 'POST'].map((method, index) => ({
        url: () => url, request: () => ({ method: () => method }), status: () => [204, 200, 500][index]
      }));
      return responses.find(predicate);
    }
  });
  const args = { responseUrl: '/api/save', method: 'POST' };
  const res = await handlers.wait(args, session);
  assert.match(res.text, /HTTP 500 /);
  assert.doesNotMatch(res.text, /private|OPTIONS|GET/);
  session.page.waitForResponse = async () => { throw new Error('timeout'); };
  const request = { page: session.page, type: 'fetch', method: 'POST', url, status: null };
  session.network.push(request, { ...request, page: {}, url: 'http://localhost:5173/other' });
  await assert.rejects(() => handlers.wait(args, session), error => {
    assert.match(error.message, /超时.*待响应 1 条.*POST .*api\/save/);
    assert.doesNotMatch(error.message, /other|private/);
    return true;
  });
  session.controlAborted = true;
  await assert.rejects(() => handlers.wait(args, session), /^Error: timeout$/);
});

test('handlers.select 支持原生 <select>、自定义 ARIA Combobox（展开+模糊匹配）及可搜索下拉过滤', async () => {
  // 1) 原生 <select>
  let nativePicked = null;
  const nativeSelectLoc = {
    first() { return this; },
    count: async () => 1,
    boundingBox: async () => ({ x: 10, y: 10, width: 120, height: 32 }),
    selectOption: async (vals) => { nativePicked = vals; return vals; },
    evaluate: async (fn) => {
      const src = String(fn);
      if (src.includes('isNativeSelect')) return { isNativeSelect: true };
      if (src.includes('scrollIntoView')) return undefined;
      return { ok: true, label: '城市', relX: 60, relY: 16 };
    }
  };
  const nativePage = {
    url: () => 'http://localhost:5173/form',
    title: async () => '表单',
    isClosed: () => false,
    viewportSize: () => ({ width: 1280, height: 800 }),
    once() {},
    off() {},
    waitForLoadState: async () => undefined,
    locator: () => nativeSelectLoc,
    evaluate: async () => null
  };
  const nativeSession = createSessionState('s-sel-native', null, nativePage);
  const nativeRes = await handlers.select({ selector: '#city', values: ['shanghai'] }, nativeSession);
  assert.deepEqual(nativePicked, ['shanghai']);
  assert.match(nativeRes.text, /已选择 \["shanghai"\]/);

  // 2) 自定义 ARIA Combobox（未展开 -> 点击展开 -> 不区分大小写包含匹配 -> 点击选项）
  let expanded = false;
  let searchTyped = '';
  let clickedOptionIndex = -1;
  const optionItems = [
    { idx: 0, visible: true, disabled: false, text: '上海总部', dataVal: 'sh' },
    { idx: 1, visible: true, disabled: false, text: 'Beijing Office', dataVal: 'bj' }
  ];
  const filteredOptionItems = [
    { idx: 0, visible: true, disabled: false, text: 'Shenzhen Lab', dataVal: 'sz' }
  ];
  const optionPool = {
    evaluateAll: async () => {
      if (!expanded) return [];
      return searchTyped ? filteredOptionItems : optionItems;
    },
    nth: (idx) => ({
      click: async () => { clickedOptionIndex = idx; }
    })
  };
  const comboLoc = {
    first() { return this; },
    count: async () => 1,
    boundingBox: async () => ({ x: 10, y: 50, width: 180, height: 36 }),
    click: async () => { expanded = true; },
    fill: async (val) => { searchTyped = val; },
    locator: () => comboLoc,
    evaluate: async (fn) => {
      const src = String(fn);
      if (src.includes('isNativeSelect')) {
        return { isNativeSelect: false, tag: 'input', role: 'combobox', expanded, controlsId: '', isInput: true, hasNestedInput: false };
      }
      if (src.includes('aria-expanded')) return expanded;
      if (src.includes('scrollIntoView')) return undefined;
      return { ok: true, label: '办公地点', relX: 90, relY: 18 };
    }
  };
  const comboPage = {
    url: () => 'http://localhost:5173/form',
    title: async () => '表单',
    isClosed: () => false,
    viewportSize: () => ({ width: 1280, height: 800 }),
    once() {},
    off() {},
    waitForLoadState: async () => undefined,
    locator: (sel) => (sel === '[role="combobox"]' ? comboLoc : optionPool),
    evaluate: async () => null
  };
  const comboSession = createSessionState('s-sel-combo', null, comboPage);
  const comboRes = await handlers.select({ selector: '[role="combobox"]', values: ['beijing'] }, comboSession);
  assert.equal(expanded, true);
  assert.equal(clickedOptionIndex, 1);
  assert.match(comboRes.text, /Beijing Office/);

  // 3) 可搜索 combobox 初次未找到，自动输入文本过滤后匹配
  expanded = false;
  clickedOptionIndex = -1;
  const searchRes = await handlers.select({ selector: '[role="combobox"]', values: ['Shenzhen'] }, comboSession);
  assert.equal(searchTyped, 'Shenzhen');
  assert.equal(clickedOptionIndex, 0);
  assert.match(searchRes.text, /Shenzhen Lab/);
});

test('handlers.fill_form 自动识别文本/敏感密码/复选框/下拉并支持 label 回退与提交；emulate 支持媒体、离线与设备预设', async () => {
  const filledValues = {};
  let checkboxChecked = false;
  let dropdownPicked = null;
  let submitClicked = false;
  let enterPressed = false;
  let emulatedMedia = null;
  let offlineFlag = null;
  let viewport = { width: 1280, height: 800 };

  const makeFieldLoc = (meta, key) => ({
    first() { return this; },
    nth() { return this; },
    or() { return this; },
    count: async () => 1,
    isVisible: async () => true,
    boundingBox: async () => ({ x: 10, y: 10, width: 120, height: 32 }),
    fill: async (val) => { filledValues[key] = val; },
    inputValue: async () => filledValues[key] ?? '',
    setChecked: async (v) => { checkboxChecked = v; },
    selectOption: async (vals) => { dropdownPicked = vals; return vals; },
    click: async () => { if (key === 'submit') submitClicked = true; },
    evaluate: async (fn) => {
      const src = String(fn);
      if (src.includes('scrollIntoView')) return undefined;
      if (src.includes('isToggle')) return meta;
      if (src.includes('isNativeSelect')) return { isNativeSelect: meta.tag === 'select' };
      if (src.includes('isNative:')) return { isNative: true, inputType: meta.inputType || 'text', sensitive: Boolean(meta.sensitive) };
      if (src.includes('isNativeOrAria')) return { isNativeOrAria: true, current: checkboxChecked };
      if (src.includes('el.checked')) return checkboxChecked;
      return { ok: true, label: key, relX: 40, relY: 16 };
    }
  });

  const userLoc = makeFieldLoc({ tag: 'input', inputType: 'text', role: '', sensitive: false, isToggle: false, isSelect: false }, 'user');
  const pwdLoc = makeFieldLoc({ tag: 'input', inputType: 'password', role: '', sensitive: true, isToggle: false, isSelect: false }, 'pwd');
  const agreeLoc = makeFieldLoc({ tag: 'input', inputType: 'checkbox', role: 'checkbox', sensitive: false, isToggle: true, isSelect: false }, 'agree');
  const roleLoc = makeFieldLoc({ tag: 'select', inputType: '', role: '', sensitive: false, isToggle: false, isSelect: true }, 'role');
  const submitLoc = makeFieldLoc({ tag: 'button', inputType: 'submit', role: 'button', sensitive: false, isToggle: false, isSelect: false }, 'submit');

  const emptyPool = { first() { return this; }, nth() { return this; }, count: async () => 0, or(other) { return other; } };
  const page = {
    url: () => 'http://localhost:5173/signup',
    title: async () => '注册',
    isClosed: () => false,
    viewportSize: () => viewport,
    setViewportSize: async (vp) => { viewport = vp; },
    emulateMedia: async (opts) => { emulatedMedia = opts; },
    keyboard: { press: async (k) => { if (k === 'Enter') enterPressed = true; } },
    once() {},
    off() {},
    waitForLoadState: async () => undefined,
    locator: (sel) => {
      if (sel === '#pwd') return pwdLoc;
      if (sel === '#agree') return agreeLoc;
      if (sel === '#role') return roleLoc;
      if (sel === '#submit-btn') return submitLoc;
      return emptyPool;
    },
    getByRole: () => emptyPool,
    getByLabel: (text) => (text === '用户名' ? userLoc : emptyPool),
    getByPlaceholder: () => emptyPool,
    getByText: () => emptyPool,
    evaluate: async () => null
  };
  const context = {
    setDefaultTimeout() {},
    setDefaultNavigationTimeout() {},
    setOffline: async (v) => { offlineFlag = v; }
  };
  const session = createSessionState('s-form', context, page);

  const formRes = await handlers.fill_form({
    fields: [
      { label: '用户名', value: 'alice' },
      { selector: '#pwd', label: '密码', value: 'SuperSecret123!' },
      { selector: '#agree', label: '同意协议', value: true },
      { selector: '#role', label: '角色', value: 'admin' }
    ],
    submitSelector: '#submit-btn'
  }, session);

  assert.equal(filledValues.user, 'alice');
  assert.equal(filledValues.pwd, 'SuperSecret123!');
  assert.equal(checkboxChecked, true);
  assert.deepEqual(dropdownPicked, ['admin']);
  assert.equal(submitClicked, true);
  assert.match(formRes.text, /已完成表单填写（4 项并点击提交）/);
  assert.match(formRes.text, /密码: 已填入 \[已遮挡\]/);
  assert.doesNotMatch(formRes.text, /SuperSecret123!/);

  // submit: true 按 Enter 提交
  await handlers.fill_form({ fields: [{ label: '用户名', value: 'bob' }], submit: true }, session);
  assert.equal(enterPressed, true);

  // emulate 测试：colorScheme + reducedMotion + offline + device=mobile (390×840)
  const emuRes = await handlers.emulate({
    colorScheme: 'dark',
    reducedMotion: 'reduce',
    offline: true,
    device: 'mobile'
  }, session);
  assert.deepEqual(emulatedMedia, { colorScheme: 'dark', reducedMotion: 'reduce' });
  assert.equal(offlineFlag, true);
  assert.deepEqual(viewport, { width: 390, height: 840 });
  assert.match(emuRes.text, /colorScheme=dark/);
  assert.match(emuRes.text, /device=mobile\(390×840\)/);

  // 外部会话不调用 context.setOffline，避免断掉用户真实浏览器网络
  offlineFlag = null;
  session.external = true;
  const extEmu = await handlers.emulate({ offline: true }, session);
  assert.equal(offlineFlag, null);
  assert.match(extEmu.text, /已跳过/);

  // 确认 fill_form 与 emulate 已注册进 AGENT_DRIVING_OPS 与 controlStatusLabel
  assert.equal(AGENT_DRIVING_OPS.has('fill_form'), true);
  assert.equal(AGENT_DRIVING_OPS.has('emulate'), true);
  assert.match(controlStatusLabel('fill_form', { fields: [{}, {}] }), /填写表单（2 项）/);
  assert.match(controlStatusLabel('emulate', { device: 'tablet' }), /tablet/);
});

test('结构化多标签元数据（tabs / new_tab / switch_tab / close_tab）与外部 CDP 自动同步已有标签', async () => {
  const makeMockPage = (url, title) => {
    let closed = false;
    return {
      url: () => url,
      title: async () => title,
      isClosed: () => closed,
      close: async () => { closed = true; },
      on() {},
      once() {},
      off() {},
      exposeBinding: async () => undefined,
      evaluate: async () => undefined
    };
  };

  const p1 = makeMockPage('http://localhost:5173/home?access_token=topsecret', '首页');
  const p2 = makeMockPage('http://localhost:5173/orders', '订单列表');
  const pages = [p1, p2];
  const context = {
    pages: () => pages,
    newPage: async () => {
      const p3 = makeMockPage('http://localhost:5173/new', '新建页');
      pages.push(p3);
      return p3;
    },
    setDefaultTimeout() {},
    setDefaultNavigationTimeout() {}
  };

  // 模拟外部 CDP 会话：初始只挂了 p1，handlers.tabs 自动同步 context.pages() 中的 p2
  const session = createSessionState('s-tabs', context, p1, { external: true });
  registerLocalTab(session, p1, { activate: true });

  const listRes = await handlers.tabs({}, session);
  assert.equal(listRes.activeTabId, 'tab-1');
  assert.equal(listRes.tabs.length, 2);
  assert.equal(listRes.tabs[0].active, true);
  assert.equal(listRes.tabs[1].active, false);
  assert.doesNotMatch(listRes.tabs[0].url, /topsecret/);
  assert.match(listRes.tabs[0].url, /\[已遮挡\]/);

  const newRes = await handlers.new_tab({}, session);
  assert.equal(newRes.activeTabId, 'tab-3');
  assert.equal(newRes.tabs.length, 3);
  assert.equal(newRes.tabs.find((t) => t.id === 'tab-3').active, true);

  const swRes = await handlers.switch_tab({ tabId: 'tab-2' }, session);
  assert.equal(swRes.activeTabId, 'tab-2');
  assert.equal(swRes.tabs.find((t) => t.id === 'tab-2').active, true);

  const closeRes = await handlers.close_tab({ tabId: 'tab-2' }, session);
  assert.equal(closeRes.tabs.length, 2);
  assert.ok(closeRes.activeTabId === 'tab-1' || closeRes.activeTabId === 'tab-3');
});

test('isTopLevelNavigationRequest 安全处理弹窗首次导航 request.frame() 抛错，不卡死 target="_blank" 或 window.open', () => {
  const mainFrame = { parentFrame: () => null };
  const childFrame = { parentFrame: () => mainFrame };
  const session = { page: { mainFrame: () => mainFrame } };

  const popupNavReq = {
    isNavigationRequest: () => true,
    frame: () => { throw new Error('Frame for this navigation request is not available'); }
  };
  const subFrameNavReq = {
    isNavigationRequest: () => true,
    frame: () => childFrame
  };
  const xhrReq = {
    isNavigationRequest: () => false,
    frame: () => mainFrame
  };

  assert.equal(isTopLevelNavigationRequest(popupNavReq, session), true);
  assert.equal(isTopLevelNavigationRequest(subFrameNavReq, session), false);
  assert.equal(isTopLevelNavigationRequest(xhrReq, session), false);
});

test('browser-sidecar 覆盖外网切回本机、人工点击外链窗口隔离、外部 Chrome 断线清理、抢占式停止加载与真实视口坐标回退', () => {
  const dir = new URL('../../main/resources/browser/', import.meta.url);
  const sidecarSource = ['browser-sidecar.mjs', 'mirror-screencast.mjs', 'browser-launcher.mjs',
    'session-page.mjs', 'actions-lifecycle.mjs', 'actions-observe.mjs', 'actions-interact.mjs', 'actions-advanced.mjs']
    .map((file) => {
      try { return readFileSync(new URL(file, dir), 'utf8'); } catch { return ''; }
    }).join('\n');
  assert.match(sidecarSource, /browser\.on\('disconnected',[\s\S]*event:\s*'browser-closed',\s*reason:\s*'external-disconnected'/);
  assert.match(sidecarSource, /switchingBackToLocal/);
  assert.match(sidecarSource, /if\s*\(switchingToExternal\s*&&\s*!await\s+publicHttps/);
  assert.match(sidecarSource, /current\.userBrowseUntil\s*=\s*0;/);
  assert.match(sidecarSource, /request\.op === 'stop-control' \|\| request\.op === 'stop'/);
  assert.match(sidecarSource, /Page\.stopLoading/);
  assert.match(sidecarSource, /frame\.metadata\s*&&\s*Math\.round\(frame\.metadata\.deviceWidth\)/);
});

test('包裹 <select> 的 <label> 排除子控件文本，snapshot 与 REF_IDENTITY_FN 100% 一致且不误报 stale-ref', async () => {
  const optAll = node('option', { text: 'All' });
  const optCreated = node('option', { text: 'Created' });
  const optCancelled = node('option', { text: 'Cancelled' });
  const selectEl = node('select', {
    id: 'status-filter',
    text: 'AllCreatedCancelled',
    innerText: 'All Created Cancelled',
    children: [optAll, optCreated, optCancelled],
    rect: { left: 20, top: 30, width: 140, height: 32 }
  });
  selectEl.options = [optAll, optCreated, optCancelled];
  selectEl.selectedOptions = [optAll];
  const wrappingLabel = node('label', {
    text: 'Status AllCreatedCancelled',
    innerText: 'Status All Created Cancelled',
    childNodes: [{ nodeType: 3, textContent: 'Status ' }, selectEl],
    children: [selectEl],
    rect: { left: 10, top: 24, width: 200, height: 40 }
  });
  selectEl.labels = [wrappingLabel];

  // 中文嵌套 span + optgroup 的包裹 label
  const cnOptA = node('option', { text: '全部' });
  const cnOptB = node('option', { text: '已取消' });
  const cnGroup = node('optgroup', { children: [cnOptA, cnOptB], text: '全部已取消' });
  const cnSelect = node('select', {
    id: 'cn-status',
    text: '全部已取消',
    children: [cnGroup],
    rect: { left: 20, top: 80, width: 140, height: 32 }
  });
  cnSelect.options = [cnOptA, cnOptB];
  cnSelect.selectedOptions = [cnOptA];
  const cnSpan = node('span', {
    text: '订单状态',
    childNodes: [{ nodeType: 3, textContent: '订单状态' }]
  });
  const cnLabel = node('label', {
    text: '订单状态 全部已取消',
    innerText: '订单状态 全部 已取消',
    childNodes: [cnSpan, { nodeType: 3, textContent: ' ' }, cnSelect],
    children: [cnSpan, cnSelect],
    rect: { left: 10, top: 76, width: 220, height: 40 }
  });
  cnSelect.labels = [cnLabel];

  // 无 <label> 的裸 <select> 不把 option 文本拼成 label
  const bareOpt1 = node('option', { text: 'Alpha' });
  const bareOpt2 = node('option', { text: 'Beta' });
  const bareSelect = node('select', {
    id: 'bare-select',
    text: 'AlphaBeta',
    children: [bareOpt1, bareOpt2],
    rect: { left: 20, top: 130, width: 120, height: 32 }
  });
  bareSelect.options = [bareOpt1, bareOpt2];
  bareSelect.selectedOptions = [bareOpt1];

  // label 内含 input + button 时排除两个子控件文案
  const searchInput = node('input', { type: 'text', id: 'kw', rect: { left: 20, top: 180, width: 120, height: 32 } });
  const clearBtn = node('button', { text: 'Clear', rect: { left: 150, top: 180, width: 60, height: 32 } });
  const searchLabel = node('label', {
    text: 'Keyword Clear',
    innerText: 'Keyword Clear',
    childNodes: [{ nodeType: 3, textContent: 'Keyword ' }, searchInput, clearBtn],
    children: [searchInput, clearBtn],
    rect: { left: 10, top: 176, width: 220, height: 40 }
  });
  searchInput.labels = [searchLabel];

  mount(node('body', { children: [wrappingLabel, cnLabel, bareSelect, searchLabel] }));
  const result = snapshot({ nodes: 200, chars: 20_000 });
  const text = result.lines.join('\n');

  const statusRef = selectEl.attrs['data-pilot-ref'];
  const cnRef = cnSelect.attrs['data-pilot-ref'];
  const bareRef = bareSelect.attrs['data-pilot-ref'];
  const kwRef = searchInput.attrs['data-pilot-ref'];

  assert.equal(result.refFingerprints[statusRef].label, 'Status');
  assert.equal(REF_IDENTITY_FN(selectEl).label, 'Status');
  assert.equal(refFingerprintDrifted(result.refFingerprints[statusRef], REF_IDENTITY_FN(selectEl)), false);
  assert.match(text, /select "Status" \[ref=e\d+\][^\n]*selected="All" options=\["All","Created","Cancelled"\] id=status-filter/);

  assert.equal(result.refFingerprints[cnRef].label, '订单状态');
  assert.equal(REF_IDENTITY_FN(cnSelect).label, '订单状态');
  assert.equal(refFingerprintDrifted(result.refFingerprints[cnRef], REF_IDENTITY_FN(cnSelect)), false);

  assert.equal(result.refFingerprints[bareRef].label, '');
  assert.equal(REF_IDENTITY_FN(bareSelect).label, '');
  assert.equal(refFingerprintDrifted(result.refFingerprints[bareRef], REF_IDENTITY_FN(bareSelect)), false);

  assert.equal(result.refFingerprints[kwRef].label, 'Keyword');
  assert.equal(REF_IDENTITY_FN(searchInput).label, 'Keyword');

  // 端到端验证：snapshot 后立刻用 ref 调 resolveTargetLocator（含 assertRefIdentity）不会误报 stale-ref
  const selectLocator = {
    first() { return this; },
    count: async () => 1,
    evaluate: async (fn) => fn(selectEl)
  };
  const page = {
    url: () => 'http://localhost:5173/orders',
    isClosed: () => false,
    locator: (sel) => (sel === `[data-pilot-ref="${statusRef}"]` ? selectLocator : { first() { return this; }, count: async () => 0 })
  };
  const session = createSessionState('s-select-ref', null, page);
  session.refPage = page;
  session.refFingerprints = result.refFingerprints;
  const resolved = await resolveTargetLocator(session, { ref: statusRef });
  assert.equal(resolved.locator, selectLocator);
  assert.equal(resolved.recovered, false);
});

test('refFingerprintDrifted 与 COORDINATE_HEAL_FN 忽略纯空白差异但严格捕获真实元素漂移', () => {
  // 纯空白/换行差异不视为漂移
  assert.equal(
    refFingerprintDrifted(
      { tag: 'select', id: 'status-filter', label: 'Status AllCreatedCancelled' },
      { tag: 'select', id: 'status-filter', label: 'Status All Created Cancelled' }
    ),
    false
  );
  assert.equal(
    refFingerprintDrifted(
      { tag: 'button', role: 'button', label: '  Submit\n  Order  ' },
      { tag: 'button', role: 'button', label: 'Submit Order' }
    ),
    false
  );
  // 一侧缺失仍兼容
  assert.equal(
    refFingerprintDrifted({ tag: 'select', id: 's1', label: '' }, { tag: 'select', id: 's1', label: 'Status' }),
    false
  );

  // 真实漂移必须被拦下
  assert.equal(
    refFingerprintDrifted(
      { tag: 'select', id: 'status-filter', label: 'Status' },
      { tag: 'select', id: 'status-filter', label: 'Priority' }
    ),
    true
  );
  assert.equal(
    refFingerprintDrifted(
      { tag: 'select', id: 'status-filter', label: 'Status' },
      { tag: 'select', id: 'other-filter', label: 'Status' }
    ),
    true
  );
  assert.equal(
    refFingerprintDrifted(
      { tag: 'button', testId: 'btn-save', label: '保存' },
      { tag: 'button', testId: 'btn-delete', label: '保存' }
    ),
    true
  );
  assert.equal(
    refFingerprintDrifted(
      { tag: 'input', placeholder: '输入订单号' },
      { tag: 'input', placeholder: '输入手机号' }
    ),
    true
  );
  assert.equal(
    refFingerprintDrifted(
      { tag: 'button', role: 'button', label: '打开' },
      { tag: 'a', role: 'link', label: '打开' }
    ),
    true
  );

  // COORDINATE_HEAL_FN 的 matches() 同步忽略纯空白差异、拒绝不同文本
  const saveBtn = node('button', { id: 'save', innerText: 'Save Now', rect: { left: 10, top: 10, width: 80, height: 30 } });
  saveBtn.nodeType = 1;
  saveBtn.matches = () => true;
  mount(node('body', { children: [saveBtn] }));
  globalThis.document.elementFromPoint = () => saveBtn;

  assert.equal(
    COORDINATE_HEAL_FN({
      px: 40,
      py: 20,
      ref: 'e9',
      expected: { tag: 'button', role: 'button', id: 'save', label: 'SaveNow' },
      pierceIframes: false
    }),
    true
  );
  assert.equal(saveBtn.attrs['data-pilot-ref'], 'e9');

  saveBtn.removeAttribute('data-pilot-ref');
  assert.equal(
    COORDINATE_HEAL_FN({
      px: 40,
      py: 20,
      ref: 'e10',
      expected: { tag: 'button', role: 'button', id: 'save', label: 'Delete Now' },
      pierceIframes: false
    }),
    false
  );
  assert.equal(saveBtn.attrs['data-pilot-ref'], undefined);
});
