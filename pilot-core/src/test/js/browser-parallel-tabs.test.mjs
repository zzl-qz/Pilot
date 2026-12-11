import assert from 'node:assert/strict';
import test from 'node:test';

import {
  createSessionState,
  handlers,
  registerLocalTab,
  shouldRenderPageOverlay
} from '../../main/resources/browser/browser-sidecar.mjs';
import { createLifecycleHandlers } from '../../main/resources/browser/actions-lifecycle.mjs';
import { createSessionLifecycle } from '../../main/resources/browser/session-lifecycle.mjs';

function makeFakePage(initialUrl = 'about:blank', initialTitle = '') {
  let currentUrl = initialUrl;
  let currentTitle = initialTitle;
  let closed = false;
  const listeners = new Map();
  const page = {
    bringToFrontCalls: 0,
    overlayRemovedCalls: 0,
    gotoCalls: [],
    url: () => currentUrl,
    title: async () => currentTitle,
    isClosed: () => closed,
    viewportSize: () => ({ width: 1280, height: 800 }),
    mainFrame: () => ({ url: () => currentUrl, parentFrame: () => null }),
    on(event, fn) {
      if (!listeners.has(event)) listeners.set(event, []);
      listeners.get(event).push(fn);
    },
    off(event, fn) {
      const list = listeners.get(event);
      if (list) listeners.set(event, list.filter((item) => item !== fn));
    },
    once(event, fn) {
      this.on(event, fn);
    },
    async goto(target) {
      this.gotoCalls.push(target);
      currentUrl = target;
      currentTitle = `Page ${target}`;
      return { status: () => 200 };
    },
    async waitForLoadState() {
      return undefined;
    },
    async evaluate(fn) {
      const src = String(fn || '');
      if (src.includes('data-pilot-agent-overlay')) {
        this.overlayRemovedCalls += 1;
      }
      return undefined;
    },
    async bringToFront() {
      this.bringToFrontCalls += 1;
    },
    async close() {
      closed = true;
      for (const fn of listeners.get('close') || []) fn();
    }
  };
  return page;
}

function makeFakeContext(initialPages = []) {
  const pages = [...initialPages];
  const pageListeners = [];
  return {
    pages: () => pages.filter((p) => !p.isClosed()),
    on(event, fn) {
      if (event === 'page') pageListeners.push(fn);
    },
    off(event, fn) {
      if (event === 'page') {
        const idx = pageListeners.indexOf(fn);
        if (idx >= 0) pageListeners.splice(idx, 1);
      }
    },
    async newPage() {
      const created = makeFakePage('about:blank', '');
      pages.push(created);
      for (const fn of pageListeners) fn(created);
      return created;
    },
    setDefaultTimeout() {},
    setDefaultNavigationTimeout() {}
  };
}

function createIsolatedHarness(sessionId = 's-parallel') {
  const events = [];
  const overlayRemoved = [];
  const ctx = {
    ALLOW_LOCAL_CROSS_PORT: false,
    ENGINE_CAPABILITIES: ['mirror'],
    EXTERNAL_CDP: '',
    HOST_RULES: { allow: [], deny: [] },
    OAUTH_REDIRECT_HOSTS: [],
    managedBrowsers: { default: null, headed: null },
    mirrorCapture: new Map(),
    mirrorRequested: new Set(),
    require: () => ({}),
    sessions: new Map(),
    send: (msg) => events.push(msg),
    attachPage(session, page) {
      session.page = page;
      const tid = registerLocalTab(session, page, { activate: true });
      if (tid) session.activeTabId = tid;
    },
    clearMirrorRefresh: () => {},
    connectDesktop: async () => null,
    connectExternal: async () => null,
    describePage: async (s) => `当前页面: ${s.page?.url?.() || ''}`,
    desktopRequest: async () => ({}),
    desktopTabsForSession: async () => ({ activeId: null, tabs: [] }),
    detectHumanGate: async () => null,
    emitControlState: (s, event = 'control-state', extra = {}) => events.push({ event, session: s.id, ...extra }),
    ensureActivePage: async (s) => ({ current: s, page: s.page }),
    ensureScreencast: async () => {},
    externalBlockedReason: (u) => `blocked:${u}`,
    finishNavigate: async (s, page) => ({ text: 'ok', url: page.url(), title: await page.title(), loading: false }),
    getBrowser: async () => null,
    getHeadedBrowser: async () => null,
    headlessMode: () => true,
    launchPersistentContextManaged: async () => null,
    loadPlaywright: () => ({}),
    navigateHistory: async () => ({ text: 'ok' }),
    notifyDesktopControl: async () => {},
    openAndAttachDesktopTab: async () => ({}),
    openDesktopTab: async () => ({}),
    pageMetadata: async (s) => ({ url: s.page?.url?.() || '', title: '', loading: false, canGoBack: false, canGoForward: false }),
    pageTitle: async (p) => (p && typeof p.title === 'function' ? p.title() : ''),
    publishSnapshot: async () => {},
    readDesktop: () => null,
    recordBlockedOrigin: () => {},
    refuseExternalTarget: () => {},
    removeControlOverlay: async (page) => {
      overlayRemoved.push(page);
      if (page && typeof page.evaluate === 'function') {
        await page.evaluate('[data-pilot-agent-overlay]');
      }
    },
    reportNavigation: async (s, url) => events.push({ event: 'nav', session: s.id, url }),
    resetExternalConnection: () => {},
    scheduleMirrorRefresh: () => {},
    settle: async () => {},
    shouldRenderPageOverlay: (s) => shouldRenderPageOverlay(s, true),
    smartGoto: async (page, url) => page.goto(url),
    stealthSessionOf: () => ({ applyAntiFingerprint: async () => {} }),
    stopScreencast: async () => {},
    syncControlOverlay: async () => {},
    triggerControlStop: async () => {},
    waitForDesktopPage: async () => null,
    buildLocalContextOptions: () => ({}),
    get handlers() { return lifecycleHandlers; }
  };
  const lifecycle = createSessionLifecycle(ctx);
  Object.assign(ctx, lifecycle);
  const lifecycleHandlers = createLifecycleHandlers(ctx);

  const userPage = makeFakePage('http://127.0.0.1:5173/user-doc', '用户文档');
  const context = makeFakeContext([userPage]);
  const session = lifecycle.createSessionState(sessionId, context, userPage);
  session.adoptedPages.add(userPage);
  const userTabId = registerLocalTab(session, userPage, { activate: true });
  lifecycle.setTabMetadata(session, userTabId, userPage, {
    openedBy: 'user',
    profileId: 'default-user',
    background: false,
    busy: false
  });
  // 模拟 Playwright context.on('page')：开启后台标签时绝不能劫持用户前台焦点
  context.on('page', (page) => {
    if (session.dead || session.openingBackgroundTab > 0) return;
    ctx.attachPage(session, page);
  });

  return { ctx, lifecycle, handlers: lifecycleHandlers, session, userPage, userTabId, events, overlayRemoved };
}

test('background: true 新建并导航后台标签时不调用 bringToFront 且不抢占用户前台焦点', async () => {
  const { handlers: h, lifecycle, session, userPage, userTabId } = createIsolatedHarness('s-bg');

  const res = await h.new_tab({
    url: 'http://127.0.0.1:5173/agent-task',
    background: true,
    openedBy: 'agent',
    agentId: 'coder-1',
    lane: 'lane-coder',
    profileId: 'work-profile',
    busy: true
  }, session);

  assert.equal(res.background, true);
  assert.equal(res.tabId, 'tab-2');
  assert.equal(session.activeTabId, userTabId, '用户前台 activeTabId 不得变化');
  assert.equal(session.page, userPage, '用户前台 page 引用不得被劫持');
  assert.equal(userPage.url(), 'http://127.0.0.1:5173/user-doc', '用户前台 URL 保持不变');
  assert.equal(userPage.bringToFrontCalls, 0);

  const bgPage = session.tabs.get('tab-2');
  assert.ok(bgPage, '后台标签应已登记到 session.tabs');
  assert.equal(bgPage.url(), 'http://127.0.0.1:5173/agent-task');
  assert.equal(bgPage.bringToFrontCalls, 0, '后台打开绝不能调用 bringToFront()');

  const tabs = await lifecycle.listTabs(session);
  assert.equal(tabs.length, 2);
  assert.deepEqual(tabs[0], {
    id: 'tab-1',
    title: '用户文档',
    url: 'http://127.0.0.1:5173/user-doc',
    active: true,
    openedBy: 'user',
    agentId: '',
    lane: '',
    profileId: 'default-user',
    background: false,
    busy: false
  });
  assert.deepEqual(tabs[1], {
    id: 'tab-2',
    title: 'Page http://127.0.0.1:5173/agent-task',
    url: 'http://127.0.0.1:5173/agent-task',
    active: false,
    openedBy: 'agent',
    agentId: 'coder-1',
    lane: 'lane-coder',
    profileId: 'work-profile',
    background: true,
    busy: true
  });
});

test('子代理调用 open 时在用户已有前台标签下默认后台打开，不抢占焦点并完整序列化所有权字段', async () => {
  const { handlers: h, session, userPage, userTabId } = createIsolatedHarness('s-sub-open');

  const opened = await h.open({
    url: 'http://127.0.0.1:5173/subagent-a',
    openedBy: 'subagent',
    agentId: 'research-a',
    lane: 'lane-a',
    profileId: 'research-prof',
    busy: true
  }, session);

  assert.equal(opened.background, true);
  assert.equal(opened.activeTabId, userTabId);
  assert.equal(session.page, userPage);
  assert.equal(session.tabs.get(opened.tabId).bringToFrontCalls, 0);

  const list = await h.tabs({}, session);
  const subTab = list.tabs.find((t) => t.id === opened.tabId);
  assert.ok(subTab);
  assert.equal(subTab.active, false);
  assert.equal(subTab.openedBy, 'subagent');
  assert.equal(subTab.agentId, 'research-a');
  assert.equal(subTab.lane, 'lane-a');
  assert.equal(subTab.profileId, 'research-prof');
  assert.equal(subTab.background, true);
  assert.equal(subTab.busy, true);

  // 点击「切到前台旁观」后再切换过去，保留所有权但清除 background 标记
  const watched = await h.switch_tab({ tabId: opened.tabId }, session);
  assert.equal(watched.activeTabId, opened.tabId);
  const watchedTab = watched.tabs.find((t) => t.id === opened.tabId);
  assert.equal(watchedTab.active, true);
  assert.equal(watchedTab.background, false);
  assert.equal(watchedTab.openedBy, 'subagent');
  assert.equal(watchedTab.agentId, 'research-a');
  assert.equal(watchedTab.profileId, 'research-prof');
});

test('stop_tab 仅停止目标标签并清理其覆层，用户前台与其他并行子代理标签完全不受影响', async () => {
  const { handlers: h, session, userPage, userTabId, overlayRemoved } = createIsolatedHarness('s-stop-tab');

  const bgA = await h.new_tab({
    url: 'http://127.0.0.1:5173/lane-a',
    background: true,
    openedBy: 'subagent',
    agentId: 'agent-a',
    lane: 'lane-a',
    profileId: 'prof-a',
    busy: true
  }, session);
  const bgB = await h.new_tab({
    url: 'http://127.0.0.1:5173/lane-b',
    background: true,
    openedBy: 'subagent',
    agentId: 'agent-b',
    lane: 'lane-b',
    profileId: 'prof-b',
    busy: true
  }, session);

  const pageA = session.tabs.get(bgA.tabId);
  const pageB = session.tabs.get(bgB.tabId);
  let abortNavCalledA = 0;
  let abortNavCalledB = 0;
  pageA.__pilotAbortNav = () => { abortNavCalledA += 1; };
  pageB.__pilotAbortNav = () => { abortNavCalledB += 1; };

  const stopRes = await h.stop_tab({ tabId: bgA.tabId }, session);
  assert.equal(stopRes.stopped, true);
  assert.equal(stopRes.tabId, bgA.tabId);
  assert.equal(session.abortedTabs.has(bgA.tabId), true);
  assert.equal(session.tabAbortControllers.get(bgA.tabId)?.signal?.aborted, true);
  assert.equal(abortNavCalledA, 1);
  assert.equal(overlayRemoved.includes(pageA), true, '应清理被停止标签上的控制覆层');

  // 用户前台标签与并行子代理 B 均完全不受打扰
  assert.equal(session.activeTabId, userTabId);
  assert.equal(session.page, userPage);
  assert.equal(session.controlAborted, false, '单标签停止不得设置全局 controlAborted');
  assert.equal(overlayRemoved.includes(userPage), false);
  assert.equal(overlayRemoved.includes(pageB), false);
  assert.equal(abortNavCalledB, 0);
  assert.equal(session.abortedTabs.has(bgB.tabId), false);

  const tabA = stopRes.tabs.find((t) => t.id === bgA.tabId);
  const tabB = stopRes.tabs.find((t) => t.id === bgB.tabId);
  assert.equal(tabA.busy, false);
  assert.equal(tabB.busy, true);

  // 已停止标签的后续导航被立即拦截
  await assert.rejects(
    () => h.navigate({ url: 'http://127.0.0.1:5173/lane-a-next', tabId: bgA.tabId, background: true }, session),
    /已停止/
  );
});

test('stop_lane 仅停止目标子代理通道的全部标签，放行其他并行通道与用户前台标签', async () => {
  const { handlers: h, session, userPage, userTabId, overlayRemoved } = createIsolatedHarness('s-stop-lane');

  const a1 = await h.new_tab({
    url: 'http://127.0.0.1:5173/a1',
    background: true,
    openedBy: 'subagent',
    agentId: 'agent-a',
    lane: 'lane-a',
    busy: true
  }, session);
  const a2 = await h.new_tab({
    url: 'http://127.0.0.1:5173/a2',
    background: true,
    openedBy: 'subagent',
    agentId: 'agent-a',
    lane: 'lane-a',
    busy: true
  }, session);
  const b1 = await h.new_tab({
    url: 'http://127.0.0.1:5173/b1',
    background: true,
    openedBy: 'subagent',
    agentId: 'agent-b',
    lane: 'lane-b',
    busy: true
  }, session);

  const res = await h.stop_lane({ lane: 'lane-a' }, session);
  assert.equal(res.stopped, true);
  assert.equal(res.lane, 'lane-a');
  assert.deepEqual(res.stoppedTabIds.sort(), [a1.tabId, a2.tabId].sort());
  assert.equal(session.abortedLanes.has('lane-a'), true);
  assert.equal(session.laneAbortControllers.get('lane-a')?.signal?.aborted, true);
  assert.equal(session.abortedLanes.has('lane-b'), false);
  assert.equal(session.controlAborted, false);
  assert.equal(session.activeTabId, userTabId);
  assert.equal(session.page, userPage);

  assert.equal(overlayRemoved.includes(session.tabs.get(a1.tabId)), true);
  assert.equal(overlayRemoved.includes(session.tabs.get(a2.tabId)), true);
  assert.equal(overlayRemoved.includes(session.tabs.get(b1.tabId)), false);
  assert.equal(overlayRemoved.includes(userPage), false);

  assert.equal(res.tabs.find((t) => t.id === a1.tabId).busy, false);
  assert.equal(res.tabs.find((t) => t.id === a2.tabId).busy, false);
  assert.equal(res.tabs.find((t) => t.id === b1.tabId).busy, true);

  // 已停止泳道新建标签被拒绝，并行泳道 B 仍可正常后台开新标签
  await assert.rejects(
    () => h.new_tab({ url: 'http://127.0.0.1:5173/a3', background: true, lane: 'lane-a' }, session),
    /已停止/
  );
  const b2 = await h.new_tab({
    url: 'http://127.0.0.1:5173/b2',
    background: true,
    openedBy: 'subagent',
    agentId: 'agent-b',
    lane: 'lane-b',
    busy: true
  }, session);
  assert.equal(b2.background, true);
  assert.equal(session.activeTabId, userTabId);
});

test('browser-sidecar 集成导出保持防重影协议与并行标签动作可用', async () => {
  assert.equal(shouldRenderPageOverlay({ mirror: true, capture: true, browser: { __headless: true } }, true), false);
  assert.equal(typeof handlers.open, 'function');
  assert.equal(typeof handlers.stop_tab, 'function');
  assert.equal(typeof handlers.stop_lane, 'function');
  assert.equal(typeof handlers.listTabs, 'function');

  const p1 = makeFakePage('http://127.0.0.1:5173/main', '主标签');
  const ctx = makeFakeContext([p1]);
  const s = createSessionState('s-sidecar-export', ctx, p1);
  registerLocalTab(s, p1, { activate: true });

  const bg = await handlers.new_tab({
    background: true,
    openedBy: 'subagent',
    agentId: 'sub-x',
    lane: 'lane-x',
    profileId: 'prof-x'
  }, s);
  assert.equal(bg.activeTabId, 'tab-1');
  const listed = await handlers.listTabs({}, s);
  const sub = listed.tabs.find((t) => t.id === bg.tabId);
  assert.equal(sub.openedBy, 'subagent');
  assert.equal(sub.agentId, 'sub-x');
  assert.equal(sub.lane, 'lane-x');
  assert.equal(sub.profileId, 'prof-x');
  assert.equal(sub.background, true);
});
