// 页面事件挂载、导航诊断、录屏采样、页面稳定等待与隐身会话桥接（从 browser-sidecar 拆出）。
import { appendFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { classifySensitivePage, hostDecision, loopbackOrigin, publicHttps, resolveBrowserDataDir, sameSiteHost, sanitizeDiagnosticText, sanitizeDiagnosticUrl, sensitivePageUrl } from './browser-policy.mjs';
import { StealthCdpSession } from './cdp-stealth-engine.mjs';
import { MAX_NETWORK_DETAIL_BODY_CHARS, sanitizeNetworkHeaders } from './devtools-probes.mjs';
import { countBusinessInflight, predictiveSettle, resilientGoto } from './settle-engine.mjs';
import { QUERY_ALL_DEEP_SOURCE } from './trimodal-anchor.mjs';
import {
  AGENT_OVERLAY_STYLE, CAPTCHA_FRAME_URL_RE, DEFAULT_VIEWPORT, NAVIGATION_TIMEOUT_MS, cleanPageTitle,
  computeHistoryFlags, framePolicy, invalidateSnapshot, isTopLevelNavigationRequest, pushLimited, recordBlockedOrigin,
  recordFallbackHistory, redirectChainOf, registerLocalTab, safeRequestFrame, sessionBackendMode,
  sessionDiagnostics, syncExternalTabs
} from './sidecar-helpers.mjs';

export function createSessionPageTools(ctx) {
  const { ALLOW_LOCAL_CROSS_PORT, HOST_RULES, OAUTH_REDIRECT_HOSTS, SENSITIVE_RULES } = ctx;
  const desktopRequest = (...a) => ctx.desktopRequest(...a);
  const desktopTabsForSession = (...a) => ctx.desktopTabsForSession(...a);
  const ensureScreencast = (...a) => ctx.ensureScreencast(...a);
  const ensureStopBinding = (...a) => ctx.ensureStopBinding(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const readDesktop = (...a) => ctx.readDesktop(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const send = (...a) => ctx.send(...a);
  const stopScreencast = (...a) => ctx.stopScreencast(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);

  function recordActionMarker(session, entry) {
    if (!session || !session.recording) return;
    const rec = session.recording;
    const now = Date.now();
    rec.actions.push({
      ts: now,
      offsetMs: Math.max(0, now - rec.startedAt),
      kind: String(entry?.kind || ''),
      status: sanitizeDiagnosticText(String(entry?.status || '')),
      url: sanitizeDiagnosticUrl(String(entry?.url || '')),
      ref: String(entry?.ref || ''),
      x: typeof entry?.x === 'number' ? entry.x : null,
      y: typeof entry?.y === 'number' ? entry.y : null,
      box: entry?.box || null
    });
    if (rec.actions.length > 400) rec.actions.shift();
  }

  function appendRecordingFrameData(session, base64Jpeg, width, height, url, force = false) {
    const rec = session?.recording;
    if (!rec || !base64Jpeg) return;
    if (sensitivePageUrl(url, SENSITIVE_RULES)) return;
    const now = Date.now();
    if (!force && now - rec.lastFrameAt < rec.minIntervalMs) return;
    rec.lastFrameAt = now;
    const w = Number(width) || rec.width || DEFAULT_VIEWPORT.width;
    const h = Number(height) || rec.height || DEFAULT_VIEWPORT.height;
    rec.frames.push({
      ts: now,
      offsetMs: Math.max(0, now - rec.startedAt),
      url: sanitizeDiagnosticUrl(url),
      w,
      h,
      data: base64Jpeg
    });
    if (rec.frames.length > rec.maxFrames) {
      // 保留首帧，抽稀中间最密帧以控制内存与回放节奏
      rec.frames.splice(1, 1);
    }
  }

  async function captureRecordingFrame(session, reason = '', force = false) {
    const rec = session?.recording;
    if (!rec || rec.capturing || session.dead) return;
    const page = session.page;
    if (!page || page.isClosed()) return;
    const url = page.url();
    if (sensitivePageUrl(url, SENSITIVE_RULES)) {
      if (reason) recordActionMarker(session, { kind: reason, status: '敏感页面跳过画面录制', url });
      return;
    }
    const now = Date.now();
    if (!force && now - rec.lastFrameAt < rec.minIntervalMs) return;
    rec.capturing = true;
    try {
      const vp = page.viewportSize() || DEFAULT_VIEWPORT;
      const buf = await page.screenshot({ type: 'jpeg', quality: rec.quality || 55, style: AGENT_OVERLAY_STYLE });
      const currentUrl = page.url();
      if (!session.recording || session.dead) return;
      appendRecordingFrameData(session, buf.toString('base64'), vp.width, vp.height, currentUrl, force);
    } catch (ignored) { /* 画面正在切换时不阻断操作 */ void ignored; } finally {
      if (session.recording) session.recording.capturing = false;
    }
  }

  function attachPage(session, page, { owned = true } = {}) {
    const switchedPage = session.page && session.page !== page;
    session.page = page;
    if (switchedPage) invalidateSnapshot(session);
    session.ownedPages ||= new Set();
    session.adoptedPages ||= new WeakSet();
    session.tabOrigins ||= new WeakMap();
    session.stealthSessions ||= new WeakMap();
    if (!session.tabOrigins.has(page)) {
      session.tabOrigins.set(page, owned ? 'agent' : 'unknown');
    }
    if (owned && !session.adoptedPages.has(page)) {
      session.ownedPages.add(page);
    }
    session.inflightRequests ||= new Map();
    if (!session.desktop) {
      const tabId = registerLocalTab(session, page, { activate: true });
      if (tabId) session.activeTabId = tabId;
    }
    session.attachedPages ||= new WeakSet();
    ensureStopBinding(session, page).catch(() => {});
    if (session.agentControlled) syncControlOverlay(session, page).catch(() => {});
    if (session.attachedPages.has(page)) {
      if (session.mirror && session.capture !== false) ensureScreencast(session).catch(() => {});
      return;
    }
    session.attachedPages.add(page);
    // 零 Runtime.enable 隐身会话懒绑定，自动修正 Headless/Electron UA 与 webdriver 指纹。
    if (session.context && typeof session.context.newCDPSession === 'function' && !page.isClosed?.()) {
      const stealth = new StealthCdpSession(page, session.context, { stealth: true });
      session.stealthSessions.set(page, stealth);
      stealth.applyAntiFingerprint().catch(() => {});
    }
    page.on('popup', (popup) => {
      if (!session.dead && popup) {
        session.ownedPages.add(popup);
        attachPage(session, popup, { owned: true });
        reportTabs(session).catch(() => {});
        scheduleMirrorRefresh(session, 40);
      }
    });
    page.on('close', () => {
      session.ownedPages?.delete(page);
      if (session.inflightRequests) {
        for (const [req, info] of session.inflightRequests) {
          if (info?.page === page) session.inflightRequests.delete(req);
        }
      }
      if (session.tabs && session.pageToTabId) {
        const closedTabId = session.pageToTabId.get(page);
        if (closedTabId) session.tabs.delete(closedTabId);
        if (session.page === page) {
          const remaining = [...session.tabs.entries()];
          if (remaining.length > 0) {
            const [nextId, nextPage] = remaining[remaining.length - 1];
            session.activeTabId = nextId;
            session.page = nextPage;
            if (!session.dead) {
              if (session.mirror && session.capture !== false) ensureScreencast(session).catch(() => {});
              reportNavigation(session, nextPage.url()).catch(() => {});
              reportTabs(session).catch(() => {});
              scheduleMirrorRefresh(session);
            }
          } else {
            session.activeTabId = null;
            session.page = null;
            if (!session.dead) {
              stopScreencast(session).catch(() => {});
              reportNavigation(session, '').catch(() => {});
              reportTabs(session).catch(() => {});
            }
          }
        }
      }
    });
    page.on('framenavigated', (frame) => {
      if (frame !== page.mainFrame() || session.page !== page) return;
      invalidateSnapshot(session);
      page.__pilotNavStack = recordFallbackHistory(page.__pilotNavStack, frame.url(), Boolean(session.historyNavigating));
      reportNavigation(session, frame.url()).catch(() => {});
      if (session.agentControlled) syncControlOverlay(session, page).catch(() => {});
      if (session.recording) captureRecordingFrame(session, 'nav', true).catch(() => {});
    });
    page.on('domcontentloaded', () => {
      // HTML 与 <title> 就绪后立刻清除加载态并推送标题，避免第三方慢资源让标签栏长时间转圈或卡在旧标题；
      // 流式慢页响应未结束前不会触发 domcontentloaded，仍可随时点击停止加载。
      page.__pilotLoading = false;
      if (session.page === page) {
        reportNavigation(session, page.url()).catch(() => {});
      }
    });
    page.on('load', () => {
      page.__pilotLoading = false;
      if (session.page === page) {
        reportNavigation(session, page.url()).catch(() => {});
        if (session.agentControlled) syncControlOverlay(session, page).catch(() => {});
        if (session.recording) captureRecordingFrame(session, 'load').catch(() => {});
      }
    });
    page.on('console', (message) => {
      const location = message.location();
      const entry = {
        type: message.type(),
        text: sanitizeDiagnosticText(message.text()),
        at: location && location.url ? `${sanitizeDiagnosticUrl(location.url)}:${location.lineNumber}` : '',
        page,
        ts: Date.now()
      };
      pushLimited(session.console, entry);
      appendLog(session, `[console] [${entry.type}] ${entry.text}${entry.at ? ' @ ' + entry.at : ''}`);
    });
    page.on('pageerror', (error) => {
      pushLimited(session.console, { type: 'pageerror', text: sanitizeDiagnosticText(error.message || error), at: '', page, ts: Date.now() });
    });
    page.on('dialog', async (dialog) => {
      const type = dialog.type();
      const msg = sanitizeDiagnosticText(dialog.message());
      const preset = session.nextDialog || null;
      session.nextDialog = null;
      const shouldAccept = preset ? Boolean(preset.accept) : (type === 'alert' || type === 'beforeunload');
      const promptText = preset ? String(preset.promptText ?? '') : '';
      const now = Date.now();
      pushLimited(session.console, { type: 'dialog', text: `${type}: ${msg} -> ${shouldAccept ? 'accept' : 'dismiss'}`, at: '', page, ts: now });
      session.dialogs ||= [];
      session.dialogs.push({ type, message: msg, handled: shouldAccept ? 'accepted' : 'dismissed', promptText, page, ts: now });
      if (session.dialogs.length > 50) session.dialogs.shift();
      recordActionMarker(session, { kind: 'dialog', status: `${type} (${shouldAccept ? '确认' : '取消'})：${msg.slice(0, 60)}` });
      try {
        if (shouldAccept) {
          if (type === 'prompt') await dialog.accept(promptText);
          else await dialog.accept();
        } else {
          await dialog.dismiss();
        }
      } catch (ignored) { /* 对话框已被页面自己处理 */ void ignored; }
    });
    page.on('request', (request) => {
      const resourceType = request.resourceType();
      const now = Date.now();
      session.networkSeq = (session.networkSeq || 0) + 1;
      const reqHeaders = typeof request.headers === 'function' ? request.headers() : {};
      const entry = {
        id: `req-${session.networkSeq}`,
        method: request.method(),
        url: sanitizeDiagnosticUrl(request.url()),
        type: resourceType,
        startedAt: now,
        durationMs: null,
        contentType: '',
        requestHeaders: sanitizeNetworkHeaders(reqHeaders),
        responseHeaders: {},
        bodyPreview: '',
        responseBody: '',
        bodyTruncated: false,
        status: null,
        failure: null,
        page,
        ts: now
      };
      request.__entry = entry;
      if (session.page === page && request.isNavigationRequest() && safeRequestFrame(request) === page.mainFrame()) {
        // 每次顶层整页文档导航（含同源切换页面与刷新）都开启新的诊断窗口，避免上一页的报错徽标残留到干净页面。
        page.__pilotDiagSince = now;
      }
      pushLimited(session.network, entry);
      if (resourceType === 'fetch' || resourceType === 'xhr' || resourceType === 'document') {
        session.inflightRequests.set(request, { type: resourceType, startedAt: now, page, url: request.url() });
        if (session.inflightRequests.size > 64) {
          const cutoff = now - 15000;
          for (const [req, info] of session.inflightRequests) {
            if (!info || info.startedAt < cutoff) session.inflightRequests.delete(req);
          }
        }
      }
      if (session.page === page && request.isNavigationRequest() && safeRequestFrame(request) === page.mainFrame()) {
        page.__pilotLoading = true;
        reportNavigation(session, page.url()).catch(() => {});
      }
    });
    page.on('response', (response) => {
      const request = response.request();
      const entry = request.__entry;
      const headers = typeof response.headers === 'function' ? response.headers() : {};
      const contentType = String(headers['content-type'] || '');
      if (entry) {
        entry.status = response.status();
        entry.durationMs = entry.startedAt ? Math.max(0, Date.now() - entry.startedAt) : null;
        entry.contentType = contentType;
        entry.responseHeaders = sanitizeNetworkHeaders(headers);
        appendLog(session, `[network] [${entry.id}] ${entry.method} ${entry.url} → ${response.status()}`);
        if ((entry.type === 'fetch' || entry.type === 'xhr' || entry.type === 'document')
          && /(?:json|text|xml|javascript|problem|html|graphql|form-urlencoded)/i.test(contentType)
          && !sensitivePageUrl(page.url(), SENSITIVE_RULES)) {
          entry.__bodyPromise = response.text().then((rawBody) => {
            if (rawBody) {
              const clipped = rawBody.length > 1500 ? rawBody.slice(0, 1500) + '…' : rawBody;
              entry.bodyPreview = sanitizeDiagnosticText(clipped.replace(/\s+/g, ' ').trim());
              entry.bodyTruncated = rawBody.length > MAX_NETWORK_DETAIL_BODY_CHARS;
              const detailBody = entry.bodyTruncated ? rawBody.slice(0, MAX_NETWORK_DETAIL_BODY_CHARS) : rawBody;
              entry.responseBody = sanitizeDiagnosticText(detailBody);
            }
          }).catch(() => {}).finally(() => { entry.__bodyPromise = null; });
        }
      }
      session.downloadResponses ||= new Map();
      session.downloadResponses.set(response.url(), {
        contentType,
        status: response.status(),
        redirects: redirectChainOf(request)
      });
      if (session.downloadResponses.size > 100) {
        const oldest = session.downloadResponses.keys().next().value;
        if (oldest !== undefined) session.downloadResponses.delete(oldest);
      }
      if (session.page === page && request.isNavigationRequest() && safeRequestFrame(request) === page.mainFrame()) {
        const policy = framePolicy(headers);
        session.embed = policy.embed;
        session.frameOptions = policy.frameOptions;
      }
    });
    page.on('requestfinished', (request) => {
      session.inflightRequests.delete(request);
    });
    page.on('requestfailed', (request) => {
      session.inflightRequests.delete(request);
      const entry = request.__entry;
      if (entry) entry.failure = request.failure() ? request.failure().errorText : 'failed';
      if (session.page === page && request.isNavigationRequest() && safeRequestFrame(request) === page.mainFrame()) {
        page.__pilotLoading = false;
        reportNavigation(session, page.url()).catch(() => {});
      }
    });
    // 镜像开着且面板还在看截图：page 切换时把 screencast 跟到新页面上。
    if (session.mirror && session.capture !== false) ensureScreencast(session).catch(() => {});
  }

  /**

  /*
   * 页面跳转时把 URL、标题、加载态和「能不能前进/后退」一起推给前端——地址栏与按钮状态都靠它，
   * 前端不需要自己猜历史。CDP 会话按页面缓存，失败时退回内部导航栈，绝不抛异常或阻塞。
   */
  async function navigationState(session) {
    const page = session?.page;
    if (!page || page.isClosed()) return { canGoBack: false, canGoForward: false };
    try {
      if (!session.historyCdp || session.historyCdpPage !== page) {
        session.historyCdp = await session.context.newCDPSession(page);
        session.historyCdpPage = page;
      }
      const history = await session.historyCdp.send('Page.getNavigationHistory');
      return computeHistoryFlags(history?.entries, history?.currentIndex);
    } catch {
      session.historyCdp = null;
      session.historyCdpPage = null;
      const stack = page.__pilotNavStack;
      if (stack && Array.isArray(stack.entries)) {
        return {
          canGoBack: stack.index > 0,
          canGoForward: stack.index >= 0 && stack.index < stack.entries.length - 1
        };
      }
      return { canGoBack: false, canGoForward: false };
    }
  }

  async function pageTitleFast(page, timeoutMs = 300) {
    if (!page || page.isClosed()) return '';
    let timer;
    try {
      const raw = await Promise.race([
        page.title().catch(() => ''),
        new Promise((resolve) => {
          timer = setTimeout(() => resolve(''), timeoutMs);
          timer.unref?.();
        })
      ]);
      return cleanPageTitle(sanitizeDiagnosticText(raw || ''));
    } catch {
      return '';
    } finally {
      if (timer) clearTimeout(timer);
    }
  }

  async function pageMetadata(session) {
    const page = session?.page;
    if (!session || !page || page.isClosed()) {
      return { url: '', title: '', loading: false, canGoBack: false, canGoForward: false };
    }
    const [nav, title] = await Promise.all([navigationState(session), pageTitleFast(page)]);
    return {
      url: sanitizeDiagnosticUrl(page.url() || ''),
      title: title || '',
      loading: Boolean(page.__pilotLoading),
      canGoBack: Boolean(nav.canGoBack),
      canGoForward: Boolean(nav.canGoForward)
    };
  }

  async function reportNavigation(session, url) {
    if (!session || session.dead) return;
    const meta = await pageMetadata(session);
    const effectiveUrl = sanitizeDiagnosticUrl(url || meta.url || '');
    send({
      event: 'nav',
      session: session.id,
      url: effectiveUrl,
      title: meta.title,
      loading: meta.loading,
      canGoBack: meta.canGoBack,
      canGoForward: meta.canGoForward,
      embed: session.embed !== false,
      frameOptions: session.frameOptions || '',
      backendMode: sessionBackendMode(session),
      ts: Date.now()
    });
  }

  async function reportTabs(session, precomputed = null) {
    if (!session || session.dead) return;
    const snap = precomputed || await collectTabsSnapshot(session).catch(() => null);
    if (!snap || session.dead) return;
    send({
      event: 'tabs',
      session: session.id,
      activeTabId: snap.activeTabId || '',
      tabs: snap.tabs || [],
      backendMode: sessionBackendMode(session),
      ts: Date.now()
    });
  }

  function sessionLogPath(session) {
    const name = String(session.id || 'session').replace(/[^a-zA-Z0-9_-]/g, '_');
    return join(resolveBrowserDataDir('browser-logs'), `${name}.log`);
  }

  function appendLog(session, line) {
    try {
      const file = sessionLogPath(session);
      mkdirSync(dirname(file), { recursive: true });
      appendFileSync(file, sanitizeDiagnosticText(line) + '\n');
    } catch (ignored) { /* 日志写失败不影响页面操作 */ void ignored; }
  }

  function stopIfPageGone(page, work, session = null) {
    let gone = false;
    let timer;
    const mark = () => { gone = true; };
    page.once('close', mark);
    const watch = new Promise((_, reject) => {
      timer = setInterval(() => {
        if (session && session.controlAborted) {
          clearInterval(timer);
          reject(new Error('用户已点击停止控制，操作已中止'));
          return;
        }
        if (!gone && !page.isClosed()) return;
        clearInterval(timer);
        reject(new Error('页面已关闭，操作已停止'));
      }, 40);
    });
    return Promise.race([work(), watch]).finally(() => {
      clearInterval(timer);
      page.off('close', mark);
    });
  }

  async function smartGoto(page, targetHref, current = null, timeoutMs = NAVIGATION_TIMEOUT_MS) {
    return resilientGoto(page, targetHref, current, { timeoutMs });
  }

  /** 统计活跃短周期业务 fetch/xhr/document 请求数，自动过滤埋点、心跳与超长 SSE 挂起流。 */
  function activeShortInflightCount(session, maxAgeMs = 8000) {
    return countBusinessInflight(session?.inflightRequests, Date.now(), maxAgeMs);
  }

  async function settle(page, current = null, options = {}) {
    await predictiveSettle(page, current, options);
  }

  async function describePage(current) {
    const page = pageOf(current);
    let title = '';
    try {
      title = await page.title();
    } catch (ignored) { /* 页面正在导航 */ void ignored; }
    const tabHint = current.tabs && current.tabs.size > 1 && current.activeTabId ? ` [标签 ${current.activeTabId}]` : '';
    return `当前页面: ${sanitizeDiagnosticText(title || '(无标题)')} <${sanitizeDiagnosticUrl(page.url())}>${tabHint}`;
  }

  async function pageTitle(page) {
    try {
      return cleanPageTitle(sanitizeDiagnosticText((await page.title()) || ''));
    } catch {
      return '';
    }
  }

  async function detectHumanGate(page) {
    if (!page || page.isClosed()) return null;
    const url = page.url();
    const sensitiveKind = classifySensitivePage(url, SENSITIVE_RULES);
    if (sensitiveKind === 'payment') {
      return { kind: 'payment', reason: '检测到支付或结账页面，请由用户在页面上亲自完成支付。' };
    }
    if (sensitiveKind === 'auth') {
      return { kind: 'auth', reason: '检测到登录或身份验证页面，请由用户在页面上完成登录或 MFA。' };
    }
    try {
      const captcha = await page.evaluate(new Function(`${QUERY_ALL_DEEP_SOURCE}
        const selector = 'iframe[src*="recaptcha" i],iframe[src*="hcaptcha" i],iframe[src*="challenges.cloudflare.com" i],.g-recaptcha,.h-captcha,.cf-turnstile,altcha-widget,#challenge-form';
        if (queryAllDeep(document, selector, 4).length > 0) return true;
        return /just a moment|attention required|verify you are human/i.test(String(document.title || ''));`));
      if (captcha) {
        return { kind: 'captcha', reason: '检测到人机验证或 CAPTCHA，请由用户接管页面手动完成。' };
      }
    } catch (ignored) { /* 页面正在跳转或不可脚本探测时忽略 */ void ignored; }
    return null;
  }


  async function collectTabsSnapshot(current) {
    if (current.desktop) {
      const desktop = readDesktop();
      if (!desktop) return { activeTabId: current.desktopTabId || null, tabs: [], desktopConnected: false };
      const { activeId, tabs: mine } = await desktopTabsForSession(desktop, current.id);
      const effectiveActive = current.desktopTabId || activeId || null;
      const tabs = mine.map((tab) => ({
        id: String(tab.id),
        title: sanitizeDiagnosticText(tab.title || ''),
        url: sanitizeDiagnosticUrl(tab.url || ''),
        active: String(tab.id) === String(effectiveActive)
      }));
      return { activeTabId: effectiveActive ? String(effectiveActive) : null, tabs, desktopConnected: true };
    }
    if (current.external) {
      syncExternalTabs(current);
    }
    const entries = [...(current.tabs || new Map()).entries()].filter(([, page]) => page && !page.isClosed());
    const tabs = [];
    for (const [id, page] of entries) {
      const title = await pageTitle(page);
      const active = page === current.page || id === current.activeTabId;
      tabs.push({
        id,
        title: title || '',
        url: sanitizeDiagnosticUrl(page.url() || ''),
        active
      });
    }
    const activeEntry = tabs.find((item) => item.active);
    const activeTabId = activeEntry ? activeEntry.id : (current.activeTabId || null);
    return { activeTabId, tabs, desktopConnected: true };
  }


  // ---- 操作 -------------------------------------------------------------------------------
  const ENGINE_CAPABILITIES = ['mirror', 'script', 'stealth-cdp', 'trimodal-reanchor', 'transactional-paste', 'task-space'];

  function stealthSessionOf(current, page) {
    if (!current || !page || page.isClosed?.()) throw new Error('当前没有可用页面');
    current.stealthSessions ||= new WeakMap();
    let inst = current.stealthSessions.get(page);
    if (!inst) {
      inst = new StealthCdpSession(page, current.context, { stealth: true });
      current.stealthSessions.set(page, inst);
    }
    return inst;
  }

  function desktopClipboardBridge(current) {
    if (!current?.desktop) return null;
    const desktop = readDesktop();
    if (!desktop) return null;
    return {
      read: () => desktopRequest(desktop, '/clipboard/read', { method: 'GET', errorPrefix: '读取桌面剪贴板失败' }),
      write: (payload) => desktopRequest(desktop, '/clipboard/write', { method: 'POST', body: payload, errorPrefix: '写入桌面剪贴板失败' }),
      restore: (saved) => desktopRequest(desktop, '/clipboard/restore', { method: 'POST', body: saved || {}, errorPrefix: '还原桌面剪贴板失败' })
    };
  }

  function allowedFetchSaveRoots(extraRoot = '') {
    const raw = String(process.env.PILOT_BROWSER_SAVE_ROOTS || '').trim();
    const roots = [];
    if (extraRoot && typeof extraRoot === 'string') roots.push(extraRoot.trim());
    if (raw) roots.push(...raw.split(process.platform === 'win32' ? ';' : ':').filter(Boolean));
    if (roots.length === 0) roots.push(process.cwd());
    return roots;
  }

  return {
    ENGINE_CAPABILITIES, recordActionMarker, appendRecordingFrameData, captureRecordingFrame, attachPage,
    navigationState, pageTitleFast, pageMetadata, reportNavigation, reportTabs, sessionLogPath, appendLog,
    stopIfPageGone, smartGoto, activeShortInflightCount, settle, describePage, pageTitle,
    detectHumanGate, collectTabsSnapshot, stealthSessionOf, desktopClipboardBridge, allowedFetchSaveRoots
  };
}
