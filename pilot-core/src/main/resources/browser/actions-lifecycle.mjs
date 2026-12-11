// 生命周期、导航、标签页、视口与控制面操作处理器（从 browser-sidecar 拆出）。
import { hostDecision, loopbackOrigin, publicHttps, sameSiteHost, sanitizeDiagnosticUrl } from './browser-policy.mjs';
import { INVALIDATE_REFS_FN } from './control-overlay.mjs';
import { DEFAULT_MIRROR_QUALITY, DEFAULT_MIRROR_WIDTH, DEFAULT_VIEWPORT, NAVIGATION_TIMEOUT_MS, sessionDiagnostics, syncExternalTabs } from './sidecar-helpers.mjs';

export function createLifecycleHandlers(ctx) {
  const { ENGINE_CAPABILITIES, EXTERNAL_CDP, HOST_RULES, managedBrowsers, require } = ctx;
  const handlers = new Proxy({}, { get: (_t, prop) => ctx.handlers[prop] });
  const attachPage = (...a) => ctx.attachPage(...a);
  const clearMirrorRefresh = (...a) => ctx.clearMirrorRefresh(...a);
  const collectTabsSnapshot = (...a) => ctx.collectTabsSnapshot(...a);
  const connectDesktop = (...a) => ctx.connectDesktop(...a);
  const connectExternal = (...a) => ctx.connectExternal(...a);
  const describePage = (...a) => ctx.describePage(...a);
  const desktopRequest = (...a) => ctx.desktopRequest(...a);
  const desktopTabsForSession = (...a) => ctx.desktopTabsForSession(...a);
  const detectHumanGate = (...a) => ctx.detectHumanGate(...a);
  const emitControlState = (...a) => ctx.emitControlState(...a);
  const ensureActivePage = (...a) => ctx.ensureActivePage(...a);
  const ensureScreencast = (...a) => ctx.ensureScreencast(...a);
  const externalBlockedReason = (...a) => ctx.externalBlockedReason(...a);
  const finishNavigate = (...a) => ctx.finishNavigate(...a);
  const getBrowser = (...a) => ctx.getBrowser(...a);
  const getHeadedBrowser = (...a) => ctx.getHeadedBrowser(...a);
  const loadPlaywright = (...a) => ctx.loadPlaywright(...a);
  const navigateHistory = (...a) => ctx.navigateHistory(...a);
  const notifyDesktopControl = (...a) => ctx.notifyDesktopControl(...a);
  const openAndAttachDesktopTab = (...a) => ctx.openAndAttachDesktopTab(...a);
  const pageMetadata = (...a) => ctx.pageMetadata(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const pageTitle = (...a) => ctx.pageTitle(...a);
  const publishSnapshot = (...a) => ctx.publishSnapshot(...a);
  const readDesktop = (...a) => ctx.readDesktop(...a);
  const recordBlockedOrigin = (...a) => ctx.recordBlockedOrigin(...a);
  const refuseExternalTarget = (...a) => ctx.refuseExternalTarget(...a);
  const removeControlOverlay = (...a) => ctx.removeControlOverlay(...a);
  const reportNavigation = (...a) => ctx.reportNavigation(...a);
  const reportTabs = (...a) => ctx.reportTabs(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const settle = (...a) => ctx.settle(...a);
  const shouldRenderPageOverlay = (...a) => ctx.shouldRenderPageOverlay(...a);
  const smartGoto = (...a) => ctx.smartGoto(...a);
  const stealthSessionOf = (...a) => ctx.stealthSessionOf(...a);
  const stopScreencast = (...a) => ctx.stopScreencast(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);
  const triggerControlStop = (...a) => ctx.triggerControlStop(...a);
  const waitForDesktopPage = (...a) => ctx.waitForDesktopPage(...a);

  return {
  async open_window() {
    ctx.setPresentHeaded(true);
    const browser = await getHeadedBrowser();
    const pages = browser.contexts().flatMap((context) => context.pages());
    if (!pages.length) {
      const context = await browser.newContext({ viewport: DEFAULT_VIEWPORT });
      await context.newPage();
    } else {
      await pages[0].bringToFront().catch(() => {});
    }
    return { text: '已打开浏览器窗口。智能体会操作这个窗口。' };
  },

  async ping() {
    let version = 'unknown';
    try {
      version = require('playwright-core/package.json').version;
    } catch {
      loadPlaywright();
    }
    // capabilities：让 Java 端协商特性（镜像/脚本/隐身 CDP/重锚定/剪贴板），旧 sidecar 不带此字段即不支持。
    return { text: 'pong', version, capabilities: ENGINE_CAPABILITIES };
  },

  async probe() {
    if (EXTERNAL_CDP) {
      const browser = await connectExternal();
      const version = browser.version();
      // 外部浏览器是用户自己的进程，探测完不能关。
      return {
        text: `已接入外部 Chrome（CDP ${EXTERNAL_CDP}）${version ? `，Chromium ${version}` : ''}`,
        version,
        headless: false,
        capabilities: ENGINE_CAPABILITIES,
        external: true
      };
    }
    const desktop = readDesktop();
    if (desktop) {
      const browser = await connectDesktop(desktop);
      return {
        text: `桌面浏览器可用（CDP ${desktop.cdpPort}）`,
        version: browser.version(),
        capabilities: ENGINE_CAPABILITIES,
        desktop: true
      };
    }
    loadPlaywright();
    const browser = await getBrowser();
    const version = browser.version();
    const executable = browser.__executable;
    const headless = browser.__headless;
    // 探测只验证能启动，随后关掉，不占用常驻内存。（有头模式下这会闪一下窗口，属可接受代价。）
    await browser.close();
    managedBrowsers.default = null;
    return { text: `浏览器可用：${executable}（Chromium ${version}${headless ? '' : '，有头'}）`,
             executable, version, headless, capabilities: ENGINE_CAPABILITIES };
  },

  async navigate(args, current) {
    if (current.external) {
      // 外部浏览器是用户的真实浏览器：智能体只去放行清单里的主机；用户本人手动导航仅拦截显式黑名单和非 http(s) 协议。
      if (!args.url) throw new Error('navigate 需要 url。');
      if (args.userInitiated) {
        let parsed;
        try { parsed = new URL(String(args.url)); } catch { throw new Error(`无效网址：${args.url}`); }
        if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
          throw new Error(`只允许打开 http(s) 地址：${args.url}`);
        }
        if (hostDecision(parsed.hostname, HOST_RULES) === 'deny') {
          throw new Error(`主机 ${parsed.hostname} 在禁止清单中，已拦截导航。`);
        }
      } else {
        refuseExternalTarget(args.url, args._effectiveHostRules || HOST_RULES);
      }
      const { current: active, page } = await ensureActivePage(current);
      if (active.context && typeof active.context.newCDPSession === 'function') {
        await stealthSessionOf(active, page).applyAntiFingerprint().catch(() => {});
      }
      page.__pilotLoading = true;
      page.__pilotStopRequested = false;
      const navTimeout = Math.max(1000, Math.min(NAVIGATION_TIMEOUT_MS, Number(args.timeoutMs) || NAVIGATION_TIMEOUT_MS));
      let externalResponse;
      try {
        externalResponse = await smartGoto(page, String(args.url), active, navTimeout);
      } catch (error) {
        const text = String(error.message || error).split('\n')[0];
        if (page.__pilotStopRequested && /ERR_ABORTED|aborted/i.test(text)) {
          return finishNavigate(active, page, null, args);
        }
        throw new Error(`外部浏览器打开 ${args.url} 失败：${text}`);
      } finally {
        page.__pilotLoading = false;
        page.__pilotStopRequested = false;
      }
      return finishNavigate(active, page, externalResponse, args);
    }
    const navHostRules = args._effectiveHostRules || HOST_RULES;
    if (args.approvedExternal) {
      if (!await publicHttps(args.url, undefined, navHostRules)) throw new Error(externalBlockedReason(args.url));
      const nextOrigin = new URL(args.url).origin;
      current.externalOrigin = nextOrigin;
      if (!current.allowedExternalOrigins) current.allowedExternalOrigins = new Set();
      current.allowedExternalOrigins.add(nextOrigin);
    } else {
      const origin = args.url ? loopbackOrigin(args.url) : null;
      if (origin && current.desktop && current.externalOrigin) {
        current.externalOrigin = null;
        current.allowedExternalOrigins?.clear();
      }
      if (!origin || current.externalOrigin) {
        throw new Error(`只允许打开本机地址（http(s)://localhost、127.0.0.1、[::1]）：${args.url}`);
      }
      current.allowedLoopbackOrigins.add(origin);
      current.currentLoopbackOrigin = origin;
    }
    const { current: active, page } = await ensureActivePage(current);
    if (active.context && typeof active.context.newCDPSession === 'function') {
      await stealthSessionOf(active, page).applyAntiFingerprint().catch(() => {});
    }
    let response;
    page.__pilotLoading = true;
    page.__pilotStopRequested = false;
    const navTimeout = Math.max(1000, Math.min(NAVIGATION_TIMEOUT_MS, Number(args.timeoutMs) || NAVIGATION_TIMEOUT_MS));
    try {
      const currentHref = page.url();
      const targetHref = String(args.url);
      let sameTarget = currentHref === targetHref;
      if (!sameTarget) {
        try { sameTarget = new URL(currentHref).href === new URL(targetHref).href; } catch (ignored) { /* ignore */ void ignored; }
      }
      if (!sameTarget) {
        response = await smartGoto(page, targetHref, active, navTimeout);
      }
    } catch (error) {
      const text = String(error.message || error).split('\n')[0];
      if (page.__pilotStopRequested && /ERR_ABORTED|aborted/i.test(text)) {
        return finishNavigate(active, page, null, args);
      }
      if (/ERR_CONNECTION_REFUSED/.test(text)) {
        throw new Error(`无法连接 ${args.url}：连接被拒绝。服务可能没有启动或端口不对；先用 run_command 后台启动并确认就绪。`);
      }
      if (/ERR_BLOCKED_BY_CLIENT/.test(text) && active.blockedOrigins?.length) {
        const latest = active.blockedOrigins[active.blockedOrigins.length - 1];
        throw new Error(`已拦截跨源或跨端口重定向：${latest.to}（${latest.reason}）`);
      }
      throw new Error(`打开 ${args.url} 失败：${text}`);
    } finally {
      page.__pilotLoading = false;
      page.__pilotStopRequested = false;
    }
    const landedUrl = page.url();
    if (active.externalOrigin) {
      let landedParsed = null;
      let expectedParsed = null;
      try { landedParsed = new URL(landedUrl); expectedParsed = new URL(active.externalOrigin); } catch (ignored) { /* ignore */ void ignored; }
      if (landedParsed && expectedParsed && landedParsed.origin !== expectedParsed.origin) {
        if (sameSiteHost(landedParsed.hostname, expectedParsed.hostname)
          && hostDecision(landedParsed.hostname, navHostRules) === 'allow') {
          active.externalOrigin = landedParsed.origin;
          if (!active.allowedExternalOrigins) active.allowedExternalOrigins = new Set();
          active.allowedExternalOrigins.add(landedParsed.origin);
        } else {
          recordBlockedOrigin(active, args.url, landedUrl, 'cross_origin_redirect');
          throw new Error(`已拦截跨源重定向：目标已跳转到 ${sanitizeDiagnosticUrl(landedUrl)}，请重新 navigate 并确认。`);
        }
      }
    } else if (!active.desktop && !active.external && active.currentLoopbackOrigin) {
      const landedLoopback = loopbackOrigin(landedUrl);
      if (landedLoopback && landedLoopback !== active.currentLoopbackOrigin) {
        recordBlockedOrigin(active, args.url, landedUrl, 'cross_port_redirect');
        throw new Error(`已拦截跨端口重定向：当前仅允许 ${active.currentLoopbackOrigin}，跳转目标 ${sanitizeDiagnosticUrl(landedUrl)}。`);
      }
    }
    return finishNavigate(active, page, response, args);
  },

  async reload(args, current) {
    const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
    page.__pilotLoading = true;
    try {
      await page.reload({ waitUntil: 'load', timeout: NAVIGATION_TIMEOUT_MS });
    } finally {
      page.__pilotLoading = false;
    }
    await reportNavigation(current, page.url());
    await publishSnapshot(current);
    scheduleMirrorRefresh(current);
    const gate = await detectHumanGate(page);
    const meta = await pageMetadata(current);
    return {
      text: `已刷新\n${await describePage(current)}`,
      url: page.url(),
      title: meta.title || await pageTitle(page),
      loading: false,
      canGoBack: meta.canGoBack,
      canGoForward: meta.canGoForward,
      gate,
      ...sessionDiagnostics(current)
    };
  },

  back: (_args, current) => navigateHistory(current, 'goBack', '已后退', '没有可后退的历史'),

  forward: (_args, current) => navigateHistory(current, 'goForward', '已前进', '没有可前进的历史'),

  async new_tab(args, current) {
    if (current.desktop) {
      const desktop = readDesktop();
      if (!desktop) throw new Error('桌面浏览器未连接。');
      const viewport = current.page?.viewportSize() || DEFAULT_VIEWPORT;
      const { created, page } = await openAndAttachDesktopTab(desktop, current, {
        sessionId: current.id,
        fresh: true,
        background: Boolean(args.background),
        agentId: args.agentId || null,
        label: args.label || null
      }, { viewport });
      if (args.url) {
        const nav = await handlers.navigate({ ...args, url: args.url }, current);
        const snap = await collectTabsSnapshot(current);
        await reportTabs(current, snap);
        return { ...nav, tabId: created.tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, text: `已新建标签 ${created.tabId} 并打开\n${await describePage(current)}` };
      }
      const snap = await collectTabsSnapshot(current);
      await reportTabs(current, snap);
      return { text: `已新建标签 ${created.tabId}`, tabId: created.tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, url: page.url() };
    }
    const page = await current.context.newPage();
    attachPage(current, page, { owned: true });
    const tabId = current.activeTabId;
    if (args.url) {
      const nav = await handlers.navigate({ ...args, url: args.url }, current);
      const snap = await collectTabsSnapshot(current);
      await reportTabs(current, snap);
      return { ...nav, tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, text: `已新建并切换到标签 ${tabId}\n${await describePage(current)}` };
    }
    await reportNavigation(current, page.url());
    await publishSnapshot(current);
    const snap = await collectTabsSnapshot(current);
    await reportTabs(current, snap);
    return { text: `已新建并切换到标签 ${tabId}`, tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, url: page.url() };
  },

  async tabs(args, current) {
    const snap = await collectTabsSnapshot(current);
    if (!snap.desktopConnected) {
      return { text: '桌面浏览器未连接。', activeTabId: null, tabs: [] };
    }
    if (!snap.tabs.length) {
      return { text: '还没有标签。', activeTabId: snap.activeTabId, tabs: [] };
    }
    const lines = snap.tabs.map((tab) => `${tab.id}${tab.active ? '  当前' : ''}  ${tab.title || '(无标题)'}  ${tab.url}`);
    return { text: lines.join('\n'), activeTabId: snap.activeTabId, tabs: snap.tabs };
  },

  async switch_tab(args, current) {
    if (!args.tabId) throw new Error('switch_tab 需要 tabId。');
    const tabId = String(args.tabId);
    if (current.desktop) {
      const desktop = readDesktop();
      if (!desktop) throw new Error('桌面浏览器未连接。');
      const { tabs: mine } = await desktopTabsForSession(desktop, current.id);
      const tab = mine.find((item) => item.id === tabId);
      if (!tab) throw new Error('标签不属于当前会话。');
      const browser = await connectDesktop(desktop);
      const page = await waitForDesktopPage(browser, tab.id, tab.targetId);
      current.desktopTabId = tab.id;
      if (!args.background) {
        await desktopRequest(desktop, '/tabs/select', {
          method: 'POST',
          body: { tabId: tab.id },
          errorPrefix: '切换桌面标签失败'
        }).catch(() => {});
      }
      attachPage(current, page);
      await reportNavigation(current, page.url());
      const snap = await collectTabsSnapshot(current);
      await reportTabs(current, snap);
      return {
        text: args.background ? `已在后台使用标签 ${tab.id}。` : `已切换到标签 ${tab.id}\n${await describePage(current)}`,
        url: page.url(),
        title: await pageTitle(page),
        activeTabId: snap.activeTabId,
        tabs: snap.tabs
      };
    }
    if (current.external && !current.tabs?.has(tabId)) {
      syncExternalTabs(current);
    }
    const target = current.tabs?.get(tabId);
    if (!target || target.isClosed()) throw new Error('标签不属于当前会话或已关闭。');
    current.activeTabId = tabId;
    attachPage(current, target, { owned: !current.adoptedPages?.has(target) });
    if (current.external && typeof target.bringToFront === 'function') await target.bringToFront().catch(() => {});
    const switchedOrigin = loopbackOrigin(target.url());
    if (switchedOrigin && !current.externalOrigin) {
      current.currentLoopbackOrigin = switchedOrigin;
    } else if (current.externalOrigin) {
      try {
        const targetParsed = new URL(target.url());
        const allowed = current.allowedExternalOrigins || new Set();
        const matchesAllowed = allowed.has(targetParsed.origin)
          || [...allowed].some((item) => {
            try { return sameSiteHost(targetParsed.hostname, new URL(item).hostname); } catch { return false; }
          });
        if (matchesAllowed) current.externalOrigin = targetParsed.origin;
      } catch (ignored) { /* 非 HTTP 页面保持原状态 */ void ignored; }
    }
    await reportNavigation(current, target.url());
    await publishSnapshot(current);
    const snap = await collectTabsSnapshot(current);
    await reportTabs(current, snap);
    return {
      text: `已切换到标签 ${tabId}\n${await describePage(current)}`,
      url: target.url(),
      title: await pageTitle(target),
      activeTabId: snap.activeTabId,
      tabs: snap.tabs
    };
  },

  async close_tab(args, current) {
    if (!args.tabId) throw new Error('close_tab 需要 tabId。');
    const tabId = String(args.tabId);
    if (current.desktop) {
      const desktop = readDesktop();
      if (!desktop) throw new Error('桌面浏览器未连接。');
      const { tabs: mine } = await desktopTabsForSession(desktop, current.id);
      if (!mine.some((tab) => tab.id === tabId)) throw new Error('标签不属于当前会话。');
      await desktopRequest(desktop, '/tabs/close', {
        method: 'POST',
        body: { tabId },
        errorPrefix: '关闭桌面标签失败'
      });
      const snap = await collectTabsSnapshot(current);
      await reportTabs(current, snap);
      return { text: `已关闭标签 ${tabId}`, activeTabId: snap.activeTabId, tabs: snap.tabs };
    }
    if (current.external && !current.tabs?.has(tabId)) {
      syncExternalTabs(current);
    }
    const target = current.tabs?.get(tabId);
    if (!target) throw new Error('标签不属于当前会话。');
    current.tabs.delete(tabId);
    if (!target.isClosed()) await target.close().catch(() => {});
    if (current.page === target || !current.page || current.page.isClosed()) {
      const remaining = [...current.tabs.entries()].filter(([, page]) => page && !page.isClosed());
      if (remaining.length) {
        const [nextId, nextPage] = remaining[remaining.length - 1];
        current.activeTabId = nextId;
        attachPage(current, nextPage, { owned: !current.adoptedPages?.has(nextPage) });
      } else {
        current.activeTabId = null;
        current.page = null;
      }
      await reportNavigation(current, current.page ? current.page.url() : '');
      await publishSnapshot(current);
    }
    const snap = await collectTabsSnapshot(current);
    await reportTabs(current, snap);
    return {
      text: `已关闭标签 ${tabId}${current.activeTabId ? `（当前标签：${current.activeTabId}）` : ''}`,
      activeTabId: snap.activeTabId,
      tabs: snap.tabs
    };
  },

  async resize(args, current) {
    const { current: active, page } = await ensureActivePage(current);
    // 外部浏览器是用户自己的窗口：面板不能改它的视口，否则会把人正在看的页面挤变形。
    if (active.external) return { text: '外部浏览器按人自己的窗口尺寸显示，未调整视口', url: page.url() };
    const width = Math.min(1920, Math.max(280, Math.round(Number(args.width) || 0)));
    const height = Math.min(1600, Math.max(220, Math.round(Number(args.height) || 0)));
    const existing = page.viewportSize();
    if (!active.desktop && existing && existing.width === width && existing.height === height) {
      return { text: '尺寸未变', url: page.url() };
    }
    // 先停 screencast 再改视口：视口变化期间的旧推流会产出错位/重复的画面
    if (active.mirror) await stopScreencast(active);
    await page.setViewportSize({ width, height });
    if (active.desktop) {
      const desktop = readDesktop();
      if (desktop) {
        await desktopRequest(desktop, '/emulate', {
          method: 'POST',
          body: { tabId: active.desktopTabId, width, height },
          errorPrefix: '桌面视口调整失败'
        });
      }
    }
    // 视口变化会让原来的 screencast 停在旧画面上：重开一次，并立刻补一帧
    if (active.mirror) {
      await ensureScreencast(active);
      await publishSnapshot(active);
    }
    await settle(page, active);
    return { text: `视口已调整为 ${width}×${height}`, url: page.url() };
  },

  async stop(args, current) {
    const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
    page.__pilotStopRequested = true;
    page.__pilotLoading = false;
    let stoppedByCdp = false;
    if (current.cdp && current.cdpPage === page) {
      await current.cdp.send('Page.stopLoading').then(() => { stoppedByCdp = true; }).catch(() => {});
    }
    if (!stoppedByCdp && current.context?.newCDPSession) {
      const cdp = await current.context.newCDPSession(page).catch(() => null);
      if (cdp) {
        try {
          await cdp.send('Page.stopLoading');
          stoppedByCdp = true;
        } catch (ignored) { /* 页面可能正在销毁 */ void ignored; } finally {
          await cdp.detach().catch(() => {});
        }
      }
    }
    await Promise.race([
      page.evaluate('window.stop()').catch(() => {}),
      new Promise((resolve) => setTimeout(resolve, 300))
    ]);
    // 立刻唤醒正在 smartGoto / navigateHistory 里等待 domcontentloaded 的 Promise，彻底释放会话队列
    page.__pilotAbortNav?.();
    await reportNavigation(current, page.url()).catch(() => {});
    scheduleMirrorRefresh(current);
    return { text: '已停止加载', url: page.url(), loading: false };
  },

  async describe(args, current) {
    const page = pageOf(current);
    const gate = await detectHumanGate(page);
    return {
      text: `${await describePage(current)}${gate ? `\n门控提示：${gate.reason}` : ''}`,
      url: page.url(),
      title: await pageTitle(page),
      gate,
      ...sessionDiagnostics(current)
    };
  },

  async 'clear-overlay'(args, current) {
    current.agentControlled = false;
    current.controlStatus = '';
    await removeControlOverlay(current.page);
    await notifyDesktopControl(current);
    emitControlState(current);
    if (current.mirror && current.capture !== false) {
      await publishSnapshot(current);
    }
    return { text: '已清理控制指示覆盖层' };
  },

  async 'control-state'(args, current) {
    if (args.resume) current.controlAborted = false;
    if (current.controlAborted && args.agentControlled) {
      throw new Error('用户已点击停止控制，已暂停智能体操作。');
    }
    current.agentControlled = Boolean(args.agentControlled);
    current.controlStatus = String(args.status || (current.agentControlled ? '正在自动执行操作' : ''));
    if (current.page && !current.page.isClosed()) {
      await syncControlOverlay(current, current.page);
    }
    await notifyDesktopControl(current);
    emitControlState(current);
    if (!current.agentControlled && current.mirror && current.capture !== false) {
      await publishSnapshot(current);
    }
    return { text: current.agentControlled ? `已开启控制锁定：${current.controlStatus}` : '已释放控制锁定' };
  },

  async 'stop-control'(args, current) {
    await triggerControlStop(current, args.source || 'ui');
    if (current.mirror && current.capture !== false) {
      await publishSnapshot(current);
    }
    return { text: '已停止智能体控制' };
  },

  async 'invalidate-refs'(args, current) {
    current.refFrames = {};
    current.refFingerprints = {};
    current.crossFrames = {};
    const page = current.page;
    if (page && !page.isClosed()) {
      await page.evaluate(INVALIDATE_REFS_FN).catch(() => {});
    }
    return { text: '已失效旧元素引用' };
  },

  async close(args) {
    return { text: '已关闭' };
  },

  async 'mirror-start'(args, current) {
    current.mirrorWidth = Math.min(1920, Math.max(320, Math.round(Number(args.maxWidth) || DEFAULT_MIRROR_WIDTH)));
    current.mirrorQuality = Math.min(90, Math.max(20, Math.round(Number(args.quality) || DEFAULT_MIRROR_QUALITY)));
    current.mirror = true;
    current.capture = args.capture !== false;
    if (current.capture) {
      // 无头镜像接管渲染后立刻清掉先前可能已挂载的页内 DOM 覆层，避免首帧及后续录像出现双层重影。
      if (!shouldRenderPageOverlay(current) && current.page && !current.page.isClosed()) {
        await removeControlOverlay(current.page);
      }
      await ensureScreencast(current);
      await publishSnapshot(current);
    } else {
      clearMirrorRefresh(current);
      await stopScreencast(current);
      if (current.agentControlled && current.page && !current.page.isClosed()) {
        await syncControlOverlay(current, current.page);
      }
    }
    if (current.agentControlled) {
      emitControlState(current);
    }
    await reportNavigation(current, current.page && !current.page.isClosed() ? current.page.url() : '');
    await reportTabs(current);
    return { text: current.capture ? '镜像已开启' : '截图已暂停' };
  },

  async 'mirror-stop'(args, current) {
    current.mirror = false;
    clearMirrorRefresh(current);
    await stopScreencast(current);
    if (current.agentControlled && current.page && !current.page.isClosed()) {
      await syncControlOverlay(current, current.page);
      emitControlState(current);
    }
    return { text: '镜像已停止' };
  },

  async focus(args, current) {
    await pageOf(current).bringToFront();
    return { text: '已置前' };
  }
  };
}
