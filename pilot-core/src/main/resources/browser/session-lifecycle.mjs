// 浏览器会话创建（桌面/外部 CDP/持久档案/独立上下文）、路由安全门禁与活跃页维护（从 browser-sidecar 拆出）。
import { randomUUID } from 'node:crypto';
import { externalAgentHostAllowed, externalRequestAllowed, hostDecision, loopbackOrigin, publicHttps, resolvePersistentProfileDir, sameSiteHost, sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';
import { ACTION_TIMEOUT_MS, DEFAULT_MIRROR_QUALITY, DEFAULT_MIRROR_WIDTH, DEFAULT_VIEWPORT, NAVIGATION_TIMEOUT_MS, isHttpPage, isTopLevelNavigationRequest, matchMockRoute, pushLimited, recordBlockedOrigin, registerLocalTab, sameLoopbackPort, syncExternalTabs } from './sidecar-helpers.mjs';

export function createSessionLifecycle(ctx) {
  const { ALLOW_LOCAL_CROSS_PORT, EXTERNAL_CDP, HOST_RULES, OAUTH_REDIRECT_HOSTS, mirrorCapture, mirrorRequested, sessions } = ctx;
  const attachPage = (...a) => ctx.attachPage(...a);
  const buildLocalContextOptions = (...a) => ctx.buildLocalContextOptions(...a);
  const clearMirrorRefresh = (...a) => ctx.clearMirrorRefresh(...a);
  const connectDesktop = (...a) => ctx.connectDesktop(...a);
  const connectExternal = (...a) => ctx.connectExternal(...a);
  const desktopRequest = (...a) => ctx.desktopRequest(...a);
  const desktopTabsForSession = (...a) => ctx.desktopTabsForSession(...a);
  const ensureScreencast = (...a) => ctx.ensureScreencast(...a);
  const externalBlockedReason = (...a) => ctx.externalBlockedReason(...a);
  const getBrowser = (...a) => ctx.getBrowser(...a);
  const getHeadedBrowser = (...a) => ctx.getHeadedBrowser(...a);
  const headlessMode = (...a) => ctx.headlessMode(...a);
  const launchPersistentContextManaged = (...a) => ctx.launchPersistentContextManaged(...a);
  const openAndAttachDesktopTab = (...a) => ctx.openAndAttachDesktopTab(...a);
  const openDesktopTab = (...a) => ctx.openDesktopTab(...a);
  const readDesktop = (...a) => ctx.readDesktop(...a);
  const reportNavigation = (...a) => ctx.reportNavigation(...a);
  const resetExternalConnection = (...a) => ctx.resetExternalConnection(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const send = (...a) => ctx.send(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);
  const waitForDesktopPage = (...a) => ctx.waitForDesktopPage(...a);

  function createSessionState(id, context, page, overrides = {}) {
    context?.setDefaultTimeout?.(ACTION_TIMEOUT_MS);
    context?.setDefaultNavigationTimeout?.(NAVIGATION_TIMEOUT_MS);
    return {
      id, context, page, browser: null, console: [], network: [], dead: false,
      desktop: false, external: false, persistent: false, desktopTabId: null,
      ownedPages: new Set(page ? [page] : []), adoptedPages: new WeakSet(), mockRoutes: [],
      tabs: new Map(), pageToTabId: new WeakMap(), activeTabId: null, tabSeq: 0,
      allowedLoopbackOrigins: new Set(), allowedExternalOrigins: new Set(), currentLoopbackOrigin: null, blockedOrigins: [], downloadResponses: new Map(),
      inflightRequests: new Map(), lastSnapshotUrl: null, lastSnapshotItems: null,
      mirror: false, capture: false,
      embed: true, frameOptions: '', mirrorWidth: DEFAULT_MIRROR_WIDTH, mirrorQuality: DEFAULT_MIRROR_QUALITY,
      cdp: null, cdpPage: null, lastFrameAt: 0, historyCdp: null, historyCdpPage: null,
      refFrames: {}, refFingerprints: {}, crossFrames: {}, nextDialog: null, dialogs: [], recording: null,
      agentControlled: false, controlStatus: '', controlToken: randomUUID(), controlAborted: false,
      stopBindingInstalled: new WeakSet(), externalPageListener: null, userBrowseUntil: 0,
      ...overrides
    };
  }

  async function createDesktopSession(id, desktop) {
    const markerIdx = String(id || '').indexOf('::browser::');
    const ownerSessionId = markerIdx > 0 ? id.slice(0, markerIdx) : id;
    const agentId = markerIdx > 0 ? id.slice(markerIdx + '::browser::'.length) : '';
    const { created, page } = await openDesktopTab(desktop, { sessionId: id, ownerSessionId, agentId }, '桌面浏览器没有接上这个会话');
    const session = createSessionState(id, page.context(), page, { desktop: true, desktopTabId: created.tabId });
    attachPage(session, page);
    sessions.set(id, session);
    // Agent 的验证视口独立于右侧预览面板，隐藏标签也必须能截图。
    await ctx.handlers.resize(DEFAULT_VIEWPORT, session);
    return session;
  }

  /**
   * 外部 CDP 会话：连用户真实浏览器。沿用已有 Context（登录态就在里面），收录已打开的 http(s) 标签，
   * 优先附着用户当前最后一个有效标签；完全没有非空白页时才新建标签。
   *
   * <p>不能给这个 Context 装 route：它属于用户全部标签，拦一个请求会连带影响人自己打开的页面。
   * 所以这一类的边界放在动作层：本机回环默认可用，外网只允许操作放行清单里的主机。
   */
  async function createExternalSession(id) {
    const browser = await connectExternal();
    if (!browser.isConnected()) {
      resetExternalConnection();
      throw new Error(`外部浏览器已断开（${EXTERNAL_CDP}）。重新启动 Chrome 的调试端口后再试。`);
    }
    const context = browser.contexts()[0] || await browser.newContext();
    const existingHttpPages = context.pages().filter((p) => isHttpPage(p));
    const createdNew = existingHttpPages.length === 0;
    const targetPage = createdNew ? await context.newPage() : existingHttpPages[existingHttpPages.length - 1];
    const session = createSessionState(id, context, targetPage, {
      external: true,
      ownedPages: new Set(createdNew ? [targetPage] : []),
      mirror: mirrorRequested.has(id),
      capture: mirrorCapture.get(id) !== false
    });
    for (const p of existingHttpPages) {
      session.adoptedPages.add(p);
      registerLocalTab(session, p, { activate: false });
    }
    attachPage(session, targetPage, { owned: createdNew });
    const onNewPage = (newPage) => {
      if (session.dead || !newPage || newPage.isClosed()) return;
      if (!session.ownedPages.has(newPage)) session.adoptedPages.add(newPage);
      registerLocalTab(session, newPage, { activate: !session.page || session.page.isClosed() });
    };
    context.on('page', onNewPage);
    session.externalPageListener = onNewPage;
    sessions.set(id, session);
    if (!createdNew) {
      reportNavigation(session, targetPage.url()).catch(() => {});
      scheduleMirrorRefresh(session);
    }
    return session;
  }

  /** 外部 CDP 会话只能操作放行清单里的主机：里面是用户真实的登录态。 */
  function refuseExternalTarget(value, rules = HOST_RULES) {
    if (externalAgentHostAllowed(value, rules)) return;
    let host = String(value || '');
    try { host = new URL(host).hostname; } catch (ignored) { /* 不是网址就按原文提示 */ void ignored; }
    const hint = rules.allow.length
      ? '不在放行清单（PILOT_BROWSER_ALLOW_HOSTS）里'
      : '没配放行清单（PILOT_BROWSER_ALLOW_HOSTS），外部浏览器一律不碰';
    throw new Error(`外部浏览器里的 ${host} ${hint}。人可以自己继续操作这个页面。`);
  }

  /**
   * 智能体能不能碰这个页面。
   *
   * <p>桌面里人已经打开的 http(s) 页面可以操作；无头浏览器只许本机源；
   * 外部 CDP 连的是用户自己的浏览器，必须显式配放行清单，清单外一律不碰。
   */
  function agentMayTouchPage(url, current) {
    const external = Boolean(current && current.external);
    if (!url || (!external && String(url).includes('/marker/'))) return true;
    let parsed;
    try {
      parsed = new URL(String(url));
    } catch {
      return false;
    }
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return false;
    if (external) return externalAgentHostAllowed(url, HOST_RULES);
    return Boolean(current && current.desktop) || Boolean(loopbackOrigin(url));
  }

  function matchesAllowedExternalOrigin(rawUrl, current) {
    let currentUrl;
    try {
      currentUrl = new URL(String(rawUrl || ''));
    } catch {
      return false;
    }
    const candidates = new Set();
    if (current?.externalOrigin) candidates.add(current.externalOrigin);
    if (current?.allowedExternalOrigins) {
      for (const origin of current.allowedExternalOrigins) {
        if (origin) candidates.add(origin);
      }
    }
    for (const allowed of candidates) {
      try {
        const originUrl = new URL(allowed);
        if (currentUrl.origin === originUrl.origin || sameSiteHost(currentUrl.hostname, originUrl.hostname)) return true;
      } catch (ignored) { /* ignore malformed */ void ignored; }
    }
    return false;
  }

  function refuseOffAllowlist(current) {
    const page = current.page;
    if (!page || page.isClosed()) return;
    if (current.external) {
      refuseExternalTarget(page.url());
      return;
    }
    if (matchesAllowedExternalOrigin(page.url(), current)) return;
    if (agentMayTouchPage(page.url(), current)) return;
    throw new Error(`当前页面不在智能体允许的源站上（${page.url()}）。人可以继续浏览；智能体的点击、输入和跳转已停用。`);
  }

  function isSubagentBrowserSession(id) {
    return String(id || '').includes('::browser::');
  }

  async function createSession(id) {
    // 浏览器子代理（::browser::）默认运行在各自独立的 Playwright BrowserContext 中；
    // 若用户已显式配置外部 CDP 浏览器（无内置 Chromium 场景），改为复用外部 CDP 的独立标签会话，避免崩溃。
    if (isSubagentBrowserSession(id)) {
      if (EXTERNAL_CDP) {
        return createExternalSession(id);
      }
      const browser = ctx.getPresentHeaded() ? await getHeadedBrowser() : await getBrowser();
      return createLocalSession(id, browser);
    }
    // 网页上点过「打开内置浏览器」之后，新会话用那个有头窗口。没点过时桌面壳照旧。
    if (ctx.getPresentHeaded()) {
      const profileDir = resolvePersistentProfileDir(id, { env: process.env, external: false, desktop: false, externalSession: false });
      if (profileDir) {
        const persistent = await tryCreatePersistentSession(id, profileDir, false);
        if (persistent) return persistent;
      }
      const browser = await getHeadedBrowser();
      return createLocalSession(id, browser);
    }
    // 配了外部 CDP 端点就优先连用户自己的浏览器（登录态在里面）。
    if (EXTERNAL_CDP) return createExternalSession(id);
    const desktop = readDesktop();
    if (desktop) return createDesktopSession(id, desktop);
    const profileDir = resolvePersistentProfileDir(id, { env: process.env, external: false, desktop: false, externalSession: false });
    if (profileDir) {
      const persistent = await tryCreatePersistentSession(id, profileDir, headlessMode());
      if (persistent) return persistent;
    }
    const browser = await getBrowser();
    return createLocalSession(id, browser);
  }

  async function tryCreatePersistentSession(id, profileDir, headless) {
    try {
      const saved = ctx.getPersistentContextState();
      if (saved?.context && saved.profileDir === profileDir && saved.headless === headless && !saved.inUse) {
        saved.inUse = true;
        return setupLocalSessionOnContext(id, saved.context, { browser: null, persistent: true, externalSession: false });
      }
      const contextOptions = buildLocalContextOptions({ externalSession: false, persistent: true });
      const context = await launchPersistentContextManaged(profileDir, { headless, contextOptions });
      ctx.setPersistentContextState({ context, profileDir, headless, inUse: true });
      return setupLocalSessionOnContext(id, context, { browser: null, persistent: true, externalSession: false });
    } catch (error) {
      const reason = String(error && error.message ? error.message : error).split('\n')[0];
      process.stderr.write(`[browser-sidecar] 持久浏览器档案启动失败（目录可能被其他进程锁定：${profileDir}），已自动降级为普通独立上下文：${reason}\n`);
      return null;
    }
  }


  async function setupLocalSessionOnContext(id, context, { browser = null, persistent = false, externalSession = false } = {}) {
    const session = createSessionState(id, context, null, {
      browser,
      persistent,
      mirror: mirrorRequested.has(id),
      capture: mirrorCapture.get(id) !== false
    });
    context.__pilotSession = session;
    if (!context.__pilotCompatInstalled) {
      context.__pilotCompatInstalled = true;
      await context.addInitScript(() => {
        try {
          if (navigator.webdriver === true) {
            const proto = Object.getPrototypeOf(navigator);
            if (proto && Object.prototype.hasOwnProperty.call(proto, 'webdriver')) {
              Object.defineProperty(proto, 'webdriver', { get: () => false, configurable: true });
            }
          }
        } catch (ignored) { /* 个别严格环境不可覆写时静默忽略 */ void ignored; }
      });
      // 主框架导航只允许当前已授权的本机源或外网 origin；支持同站子域/OAuth 放行与本地 mock_route。
      await context.route('**/*', async (route) => {
        const currentSession = context.__pilotSession;
        if (!currentSession) return route.continue();
        const request = route.request();
        const reqUrl = request.url();
        if (!currentSession.externalOrigin && currentSession.mockRoutes?.length > 0 && loopbackOrigin(reqUrl)) {
          const matched = matchMockRoute(currentSession.mockRoutes, reqUrl, request.method());
          if (matched) {
            return route.fulfill({
              status: matched.status,
              contentType: matched.contentType,
              headers: matched.headers || {},
              body: matched.body
            });
          }
        }
        const humanBrowsing = Number(currentSession.userBrowseUntil || 0) > Date.now();
        if (currentSession.externalOrigin) {
          const resourceType = typeof request.resourceType === 'function' ? request.resourceType() : '';
          const allowed = await externalRequestAllowed({ url: reqUrl, method: request.method(),
            navigation: request.isNavigationRequest(), origin: currentSession.externalOrigin,
            allowedOrigins: currentSession.allowedExternalOrigins,
            actionApproved: Boolean(currentSession.actionApproved), hosts: HOST_RULES,
            allowCrossSubdomain: true, allowedRedirectHosts: OAUTH_REDIRECT_HOSTS,
            allowSameSiteApi: resourceType === 'fetch' || resourceType === 'xhr' || resourceType === 'ping' });
          if (!allowed) {
            if (humanBrowsing && isTopLevelNavigationRequest(request, currentSession)
              && await publicHttps(reqUrl, undefined, HOST_RULES)) {
              const browsedOrigin = new URL(reqUrl).origin;
              currentSession.externalOrigin = browsedOrigin;
              currentSession.allowedExternalOrigins?.add(browsedOrigin);
              return route.continue();
            }
            if (isTopLevelNavigationRequest(request, currentSession)) {
              recordBlockedOrigin(currentSession, currentSession.page?.url(), reqUrl, 'cross_origin_redirect');
            }
            pushLimited(currentSession.console, { type: 'blocked', text: sanitizeDiagnosticText(`已拦截未授权请求：${request.method()} ${reqUrl}`), at: '' });
            return route.abort('blockedbyclient');
          }
          return route.continue();
        }
        if (isTopLevelNavigationRequest(request, currentSession)) {
          if (reqUrl === 'about:blank') return route.continue();
          const targetOrigin = loopbackOrigin(reqUrl);
          if (!targetOrigin) {
            if (humanBrowsing && await publicHttps(reqUrl, undefined, HOST_RULES)) {
              const browsedOrigin = new URL(reqUrl).origin;
              currentSession.externalOrigin = browsedOrigin;
              currentSession.allowedExternalOrigins?.add(browsedOrigin);
              return route.continue();
            }
            recordBlockedOrigin(currentSession, currentSession.page?.url(), reqUrl, 'non_loopback');
            pushLimited(currentSession.console, { type: 'blocked', text: sanitizeDiagnosticText(`已拦截对非本机地址的导航：${reqUrl}`), at: '' });
            return route.abort('blockedbyclient');
          }
          if (ALLOW_LOCAL_CROSS_PORT) {
            currentSession.allowedLoopbackOrigins.add(targetOrigin);
            return route.continue();
          }
          const allowedByOrigin = sameLoopbackPort(targetOrigin, currentSession.currentLoopbackOrigin)
            || currentSession.allowedLoopbackOrigins.has(targetOrigin);
          if (currentSession.historyNavigating) {
            if (currentSession.allowedLoopbackOrigins.size > 0 && !allowedByOrigin) {
              recordBlockedOrigin(currentSession, currentSession.page?.url(), reqUrl, 'cross_port_redirect');
              pushLimited(currentSession.console, { type: 'blocked', text: sanitizeDiagnosticText(`已拦截跨端口导航：${reqUrl}`), at: '' });
              return route.abort('blockedbyclient');
            }
          } else if (currentSession.currentLoopbackOrigin && !allowedByOrigin) {
            recordBlockedOrigin(currentSession, currentSession.page?.url(), reqUrl, 'cross_port_redirect');
            pushLimited(currentSession.console, { type: 'blocked', text: sanitizeDiagnosticText(`已拦截跨端口重定向：${reqUrl}`), at: '' });
            return route.abort('blockedbyclient');
          }
        }
        return route.continue();
      });
      // WebSocket 不经过 HTTP route；外网仅放行同站 wss:// 通道（防止跨站外泄），本地开发 HMR 仍可用。
      await context.routeWebSocket('**/*', (socket) => {
        const currentSession = context.__pilotSession;
        if (!currentSession || !currentSession.externalOrigin) {
          socket.connectToServer();
          return;
        }
        try {
          const wsUrl = new URL(socket.url());
          const originUrl = new URL(currentSession.externalOrigin);
          if (wsUrl.protocol === 'wss:' && sameSiteHost(wsUrl.hostname, originUrl.hostname)
            && hostDecision(wsUrl.hostname, HOST_RULES) === 'allow') {
            socket.connectToServer();
            return;
          }
        } catch (ignored) { /* 异常地址直接关闭 */ void ignored; }
        socket.close();
      });
      context.on('page', (page) => {
        if (context.__pilotSession && !context.__pilotSession.dead) {
          attachPage(context.__pilotSession, page);
        }
      });
    }
    // 持久上下文启动时自带初始页，直接复用避免多余空白标签。
    const existingPages = typeof context.pages === 'function' ? context.pages().filter((p) => p && !p.isClosed()) : [];
    const initialPage = (persistent && existingPages.length > 0) ? existingPages[0] : await context.newPage();
    // attachPage 会在 mirror 开启时自动挂 screencast（含首个页面）。
    attachPage(session, initialPage);
    sessions.set(id, session);
    return session;
  }

  async function createLocalSession(id, browser, { externalSession = false } = {}) {
    const contextOptions = buildLocalContextOptions({ externalSession, persistent: false });
    const context = await browser.newContext(contextOptions);
    return setupLocalSessionOnContext(id, context, { browser, persistent: false, externalSession });
  }

  // ---- 镜像（CDP screencast 事件通道）----------------------------------------------------
  // 页面变化才产帧，静态页面零流量；ack 背压限速，帧到达后立刻 ack 以免 Chromium 停发。
  // 页面事件与控制请求可能并发到达；每个会话串行启动/停止，避免遗留第二个 CDP 录屏会话。


  async function session(id) {
    const existing = sessions.get(id);
    if (existing && !existing.dead) {
      if (existing.browser && typeof existing.browser.isConnected === 'function' && !existing.browser.isConnected()) {
        existing.dead = true;
        clearMirrorRefresh(existing);
        sessions.delete(id);
      } else {
        return existing;
      }
    }
    return createSession(id);
  }

  async function ensureActivePage(current) {
    if (!current) throw new Error('浏览器会话尚未初始化，请重试操作。');
    if (current.page && !current.page.isClosed()) {
      return { current, page: current.page };
    }
    if (current.desktop) {
      const desktop = readDesktop();
      if (!desktop) throw new Error('桌面浏览器未连接，请先打开 Pilot 桌面壳。');
      await openAndAttachDesktopTab(desktop, current, { sessionId: current.id, fresh: true });
      return { current, page: pageOf(current) };
    }
    if (current.external) {
      const browser = await connectExternal();
      if (!browser.isConnected()) {
        resetExternalConnection();
        throw new Error(`外部浏览器已断开（${EXTERNAL_CDP}）。重新启动 Chrome 的调试端口后再试。`);
      }
      const context = current.context || browser.contexts()[0] || await browser.newContext();
      current.context = context;
      const page = await context.newPage();
      attachPage(current, page);
      return { current, page };
    }
    try {
      if (current.browser && typeof current.browser.isConnected === 'function' && !current.browser.isConnected()) {
        throw new Error('浏览器已断开');
      }
      const page = await current.context.newPage();
      attachPage(current, page);
      return { current, page };
    } catch {
      const browser = await getBrowser();
      const fresh = await createLocalSession(current.id, browser);
      fresh.mirror = current.mirror;
      fresh.capture = current.capture;
      fresh.mirrorWidth = current.mirrorWidth;
      fresh.mirrorQuality = current.mirrorQuality;
      if (fresh.mirror && fresh.capture !== false) await ensureScreencast(fresh);
      return { current: fresh, page: pageOf(fresh) };
    }
  }

  function pageOf(current, emptyMessage = '当前没有打开的页面，请先 navigate。') {
    if (!current || !current.page || current.page.isClosed()) {
      throw new Error(emptyMessage);
    }
    return current.page;
  }

  return {
    createSessionState, createDesktopSession, createExternalSession, refuseExternalTarget,
    agentMayTouchPage, refuseOffAllowlist, createSession, tryCreatePersistentSession,
    setupLocalSessionOnContext, createLocalSession, session, ensureActivePage, pageOf
  };
}
