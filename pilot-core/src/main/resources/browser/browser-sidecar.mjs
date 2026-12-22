// Pilot 浏览器 sidecar：由 Java 通过 stdin/stdout 的 JSON Lines 驱动一个 Playwright Chromium。
//
// 协议（一行一个 JSON）：
//   请求  {"id": 1, "session": "s1", "op": "navigate", ...参数}
//   响应  {"id": 1, "ok": true, "text": "...", "screenshot": "/abs/a.png"} 或 {"id": 1, "ok": false, "error": "..."}
//   事件  {"event": "...", "session": "s1", ...}（无 id；Java 端按 event 字段路由，见事件通道）
// stdout 只放协议行；任何日志一律走 stderr。
//
// 独立浏览器按会话隔离 BrowserContext；桌面标签按会话归属，cookie / storage 沿用工作区分区。
// 导航只允许回环地址（localhost / 127.0.0.1 / [::1]）：本工具用来验证本机 Web 应用，不是通用上网。
//
// 环境变量（由 Java 端注入，未设时保持保守默认）：
//   PILOT_BROWSER_HEADLESS        'false' 才有头（有窗口）；默认 true（无头）。
//   PILOT_BROWSER_PREFER_BUNDLED  'false' 时系统 Chrome/Edge 优先于内置缓存；默认 true。
//   PLAYWRIGHT_BROWSERS_PATH      内置缓存目录（chromium.executablePath() 由此解析）。

import { createRequire } from 'node:module';
import { realpathSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  cdpEndpoint, externalMutations, hostRulesFromEnv, loopbackOrigin, maxDownloadBytesFromEnv,
  parseHosts, privateLanUrlAllowed, publicHttps, requireExternalApproval, sanitizeDiagnosticText, sanitizeDiagnosticUrl,
  sensitiveRulesFromEnv
} from './browser-policy.mjs';
import { auditPageLayout, collectRuntimeAudit, summarizeLayoutAudit } from './layout-audit.mjs';
import { createControlOverlay } from './control-overlay.mjs';
import { SNAPSHOT_SCRIPT } from './snapshot-script.mjs';
import {
  AGENT_DRIVING_OPS, CONTROL_ONLY_OPS, DEFAULT_MIRROR_QUALITY, DEFAULT_MIRROR_WIDTH,
  activePageTabId, cleanPageTitle, computeHistoryFlags, computeSnapshotDiff, controlStatusLabel,
  frameMatchesViewport, isTopLevelNavigationRequest, jpegSize, normalizePointerCommand,
  recordBlockedOrigin, recordFallbackHistory, refFingerprintDrifted, registerLocalTab,
  scopedDiagnosticEntries, sessionBackendMode, sessionDiagnostics, shouldRenderPageOverlay, syncExternalTabs
} from './sidecar-helpers.mjs';
import { createBrowserLauncher } from './browser-launcher.mjs';
import { createSessionPageTools } from './session-page.mjs';
import { createSessionLifecycle } from './session-lifecycle.mjs';
import { createMirrorController } from './mirror-screencast.mjs';
import { createSnapshotEngine } from './snapshot-engine.mjs';
import { createTargetLocator } from './target-locator.mjs';
import { createFormActions } from './form-actions.mjs';
import { createLifecycleHandlers } from './actions-lifecycle.mjs';
import { createObserveHandlers } from './actions-observe.mjs';
import { createInteractHandlers } from './actions-interact.mjs';
import { createTransferHandlers } from './actions-transfer.mjs';
import { createAdvancedHandlers } from './actions-advanced.mjs';
import { createHumanHandlers } from './actions-human.mjs';
import { createPerfHandlers } from './actions-perf.mjs';

// 把 console.* 全部改道到 stderr，避免污染协议通道。
for (const method of ['log', 'info', 'warn', 'debug']) {
  console[method] = (...args) => process.stderr.write(args.map(String).join(' ') + '\n');
}

const require = createRequire(import.meta.url);
// 外网主机清单由 Java 侧配置写入环境变量；进程启动时读一次，改配置后重启 sidecar 即生效。
const HOST_RULES = hostRulesFromEnv();
const OAUTH_REDIRECT_HOSTS = parseHosts(process.env.PILOT_BROWSER_OAUTH_HOSTS);
const ALLOW_LOCAL_CROSS_PORT = String(process.env.PILOT_BROWSER_ALLOW_LOCAL_CROSS_PORT || '').toLowerCase() === 'true';
const SENSITIVE_RULES = sensitiveRulesFromEnv();
const MAX_DOWNLOAD_BYTES = maxDownloadBytesFromEnv();
// 外部 CDP 端点：用户自己开着的 Chrome。只接受回环地址，写错就当没配。
const EXTERNAL_CDP = cdpEndpoint(process.env.PILOT_BROWSER_CDP);

const managedBrowsers = { default: null, headed: null };
const sessions = new Map();
const queues = new Map();
// 前端订阅过镜像的会话：浏览器尚未启动时先登记，会话建立时自动开始推帧。
const mirrorRequested = new Set();
// 订阅还在、但面板已经直接嵌页面：不要再推截图。缺省仍推帧。
const mirrorCapture = new Map();

function send(message) {
  process.stdout.write(JSON.stringify(message) + '\n');
}

function emitMirrorFrame(session, frame, w, h, url, ts = Date.now()) {
  send({
    event: 'mirror-frame',
    session: session.id,
    frame, w, h, width: w, height: h,
    url: sanitizeDiagnosticUrl(url),
    backendMode: sessionBackendMode(session),
    pageOverlay: shouldRenderPageOverlay(session, launcher.headlessMode()),
    ts
  });
}

function emitControlState(session, event = 'control-state', extra = {}) {
  send({
    event,
    session: session.id,
    agentControlled: Boolean(session.agentControlled),
    controlStatus: String(session.controlStatus || ''),
    backendMode: sessionBackendMode(session),
    pageOverlay: shouldRenderPageOverlay(session, launcher.headlessMode()),
    ...extra,
    ts: Date.now()
  });
}

const sidecarCtx = {
  ALLOW_LOCAL_CROSS_PORT, EXTERNAL_CDP, HOST_RULES, MAX_DOWNLOAD_BYTES, OAUTH_REDIRECT_HOSTS,
  SENSITIVE_RULES, managedBrowsers, mirrorCapture, mirrorRequested, require, sessions,
  emitControlState, emitMirrorFrame, recordBlockedOrigin, send,
  shouldRenderPageOverlay: (s) => shouldRenderPageOverlay(s, launcher.headlessMode()),
  get handlers() { return handlers; }
};

const launcher = createBrowserLauncher(sidecarCtx);
Object.assign(sidecarCtx, launcher);
const { externalBlockedReason, getBrowser } = launcher;

const overlay = createControlOverlay({
  readDesktop: launcher.readDesktop,
  desktopRequest: launcher.desktopRequest,
  emitControlState,
  shouldRenderPageOverlay: (s) => shouldRenderPageOverlay(s, launcher.headlessMode()),
  scheduleMirrorRefresh: (...a) => sidecarCtx.scheduleMirrorRefresh?.(...a)
});
Object.assign(sidecarCtx, overlay);
const { notifyDesktopControl, removeControlOverlay, syncControlOverlay } = overlay;

const pageTools = createSessionPageTools(sidecarCtx);
Object.assign(sidecarCtx, pageTools);
const { activeShortInflightCount, collectTabsSnapshot, pageMetadata, settle } = pageTools;

const lifecycle = createSessionLifecycle(sidecarCtx);
Object.assign(sidecarCtx, lifecycle);
const { createLocalSession, createSession, createSessionState, session } = lifecycle;

const mirrorCtrl = createMirrorController(sidecarCtx);
Object.assign(sidecarCtx, mirrorCtrl);
const { clearMirrorRefresh, ensureScreencast, scheduleMirrorRefresh, stopScreencast } = mirrorCtrl;

const targetLocator = createTargetLocator(sidecarCtx);
Object.assign(sidecarCtx, targetLocator);
const { frameScopeFor, prepareTarget, resolveTargetLocator } = targetLocator;

const snapshotEngine = createSnapshotEngine(sidecarCtx);
Object.assign(sidecarCtx, snapshotEngine);
const { buildActionDelta, captureActionBaseline, snapshotData } = snapshotEngine;

const formActions = createFormActions(sidecarCtx);
Object.assign(sidecarCtx, formActions);

const handlers = {
  ...createLifecycleHandlers(sidecarCtx),
  ...createObserveHandlers(sidecarCtx),
  ...createInteractHandlers(sidecarCtx),
  ...createTransferHandlers(sidecarCtx),
  ...createAdvancedHandlers(sidecarCtx),
  ...createHumanHandlers(sidecarCtx),
  ...createPerfHandlers(sidecarCtx)
};

async function dispatch(request) {
  const op = request.op;
  if (op === 'ping' || op === 'probe' || op === 'open_window') return handlers[op]();
  if (op === 'close') {
    const existing = sessions.get(request.session);
    if (existing) {
      existing.dead = true;
      existing.recording = null;
      existing.agentControlled = false;
      existing.controlStatus = '';
      clearMirrorRefresh(existing);
      await notifyDesktopControl(existing);
      sessions.delete(request.session);
      try {
        if (existing.external && existing.externalPageListener && typeof existing.context?.off === 'function') {
          existing.context.off('page', existing.externalPageListener);
        }
        // 外部 CDP 与桌面内置浏览器的 Context 属于共享上下文：仅关闭本会话自己创建的页面，绝不误关用户原本打开的标签。
        if (existing.external || existing.desktop) {
          const pages = new Set(existing.ownedPages || []);
          if (existing.desktop && existing.page) pages.add(existing.page);
          for (const owned of pages) {
            if (owned && !owned.isClosed() && !existing.adoptedPages?.has(owned)) {
              await owned.close().catch(() => {});
            }
          }
        } else {
          const savedPersistent = launcher.getPersistentContextState();
          if (existing.persistent && savedPersistent?.context === existing.context) {
            savedPersistent.inUse = false;
            launcher.setPersistentContextState(null);
          }
          await existing.context.close();
        }
      } catch (ignored) { /* 浏览器已退出 */ void ignored; }
    }
    return handlers.close();
  }
  if (op === 'shutdown') {
    setTimeout(() => process.exit(0), 50);
    return { text: 'bye' };
  }
  // 镜像控制、置前、控制锁与覆盖层/引用清理只作用于已存在的会话：浏览器没起来时不强制拉起。
  if (CONTROL_ONLY_OPS.has(op)) {
    if (op === 'mirror-start') {
      mirrorRequested.add(request.session);
      mirrorCapture.set(request.session, request.capture !== false);
    }
    if (op === 'mirror-stop') {
      mirrorRequested.delete(request.session);
      mirrorCapture.delete(request.session);
    }
    const existing = sessions.get(request.session);
    if (!existing || existing.dead) {
      return { text: op === 'mirror-start' ? '镜像已登记，浏览器启动后自动开始' : '没有活动页面' };
    }
    return handlers[op](request, existing);
  }
  const handler = handlers[op];
  if (!handler) throw new Error(`未知操作：${op}`);
  if (op === 'navigate' && !request.approvedExternal && !loopbackOrigin(request.url)
    && (request.userInitiated || privateLanUrlAllowed(request.url, HOST_RULES))) {
    request.approvedExternal = true;
  }
  let current;
  const existing = sessions.get(request.session);
  // 外部 CDP 会话本身就是用户的真实浏览器，不再另开隔离上下文。
  const switchingToExternal = op === 'navigate' && request.approvedExternal && !existing?.externalOrigin && !existing?.external;
  // 从隔离外网会话导航回本机回环地址时（无论人工还是智能体发起），销毁外网隔离上下文并切回干净本地上下文。
  const switchingBackToLocal = Boolean(op === 'navigate' && !request.approvedExternal && loopbackOrigin(request.url)
    && existing?.externalOrigin && !existing.external && !existing.desktop);
  const effectiveHostRules = request.approvedExternal && typeof request.approvedHost === 'string'
    && request.approvedHost.trim() && HOST_RULES.allow.length > 0
    ? { allow: [...HOST_RULES.allow, request.approvedHost.trim().toLowerCase()], deny: HOST_RULES.deny }
    : HOST_RULES;
  request._effectiveHostRules = effectiveHostRules;
  if (switchingToExternal || switchingBackToLocal) {
    // 切换上下文前先校验外网/受控局域网目标，避免无效/被拒地址把用户当前本机标签误关。
    if (switchingToExternal && !await publicHttps(request.url, undefined, effectiveHostRules)
      && !privateLanUrlAllowed(request.url, effectiveHostRules, { approvedHost: request.approvedHost })) {
      throw new Error(externalBlockedReason(request.url));
    }
    // 外网/本地上下文切换：无损迁移录屏与镜像订阅态，避免用户在访问外网后无法切回本机开发地址。
    const carriedRecording = existing?.recording || null;
    const carriedMirror = Boolean(existing?.mirror || mirrorRequested.has(request.session));
    const carriedCapture = existing ? existing.capture !== false : mirrorCapture.get(request.session) !== false;
    const carriedWidth = existing?.mirrorWidth || DEFAULT_MIRROR_WIDTH;
    const carriedQuality = existing?.mirrorQuality || DEFAULT_MIRROR_QUALITY;
    if (existing) {
      existing.recording = null;
      existing.agentControlled = false;
      existing.controlStatus = '';
      clearMirrorRefresh(existing);
      await stopScreencast(existing).catch(() => {});
      if (existing.desktop) {
        await removeControlOverlay(existing.page).catch(() => {});
        await notifyDesktopControl(existing).catch(() => {});
        sessions.delete(request.session);
      } else {
        existing.dead = true;
        if (existing.persistent && launcher.getPersistentContextState()?.context === existing.context) {
          launcher.setPersistentContextState(null);
        }
        sessions.delete(request.session);
        await existing.context.close().catch(() => {});
      }
    }
    current = switchingToExternal
      ? await createLocalSession(request.session, await getBrowser(), { externalSession: true })
      : await createSession(request.session);
    if (switchingToExternal) {
      const nextOrigin = new URL(request.url).origin;
      current.externalOrigin = nextOrigin;
      current.allowedExternalOrigins ||= new Set();
      current.allowedExternalOrigins.add(nextOrigin);
    }
    current.recording = carriedRecording;
    current.mirror = carriedMirror;
    current.capture = carriedCapture;
    current.mirrorWidth = carriedWidth;
    current.mirrorQuality = carriedQuality;
    if (current.mirror && current.capture !== false) {
      await ensureScreencast(current);
      scheduleMirrorRefresh(current, 30);
    }
  } else {
    current = await session(request.session);
  }
  if (request.userInitiated) {
    if (['mouse', 'keys', 'back', 'forward'].includes(op)) {
      current.userBrowseUntil = Date.now() + 8000;
    }
  } else {
    current.userBrowseUntil = 0;
  }
  if (!request.userInitiated && AGENT_DRIVING_OPS.has(op)) {
    if (current.controlAborted) {
      throw new Error('用户已停止自动控制，请等待用户恢复后再继续操作。');
    }
    const status = controlStatusLabel(op, request);
    const newlyActivated = !current.agentControlled;
    const statusChanged = current.controlStatus !== status;
    current.agentControlled = true;
    current.controlStatus = status;
    if (newlyActivated || statusChanged) {
      emitControlState(current);
      await notifyDesktopControl(current);
      if (current.page && !current.page.isClosed()) {
        await syncControlOverlay(current, current.page);
      }
    }
  }
  if (current.externalOrigin && (externalMutations.has(op) || ['mouse', 'keys'].includes(op))) {
    if (!request.userInitiated) requireExternalApproval(request, current.page.url());
    current.actionApproved = true;
    try { return await handler(request, current); }
    finally { current.actionApproved = false; }
  }
  return handler(request, current);
}

async function handle(request) {
  try {
    const result = await dispatch(request);
    if (result && typeof result === 'object' && request.session && !['ping', 'probe', 'open_window', 'shutdown', 'close'].includes(request.op) && !CONTROL_ONLY_OPS.has(request.op)) {
      const current = sessions.get(request.session);
      if (current) {
        if (result.tabId === undefined && current.page) result.tabId = activePageTabId(current);
        if (result.url === undefined || result.title === undefined || result.loading === undefined
          || result.canGoBack === undefined || result.canGoForward === undefined) {
          const meta = await pageMetadata(current);
          if (!result.url && meta.url) result.url = meta.url;
          if (result.title === undefined) result.title = meta.title;
          if (result.loading === undefined) result.loading = meta.loading;
          if (result.canGoBack === undefined) result.canGoBack = meta.canGoBack;
          if (result.canGoForward === undefined) result.canGoForward = meta.canGoForward;
        }
        if (result.consoleErrors === undefined || result.pageErrors === undefined) {
          const diag = sessionDiagnostics(current);
          if (result.consoleErrors === undefined) result.consoleErrors = diag.consoleErrors;
          if (result.pageErrors === undefined) result.pageErrors = diag.pageErrors;
          if (result.failedRequests === undefined) result.failedRequests = diag.failedRequests;
          if (result.blockedOrigins === undefined) result.blockedOrigins = diag.blockedOrigins;
        }
        // 所有交互/驱动操作完成后触发一次镜像兜底刷新，保证静态页或快速操作画面绝不卡帧。
        if (current.mirror && current.capture !== false && (AGENT_DRIVING_OPS.has(request.op) || request.op === 'mouse' || request.op === 'keys')) {
          scheduleMirrorRefresh(current, 35);
        }
      }
    }
    if (typeof result?.text === 'string') result.text = sanitizeDiagnosticText(result.text);
    if (typeof result?.url === 'string') result.url = sanitizeDiagnosticUrl(result.url);
    send({ id: request.id, ok: true, ...result });
  } catch (error) {
    send({ id: request.id, ok: false, error: sanitizeDiagnosticText(String(error && error.message ? error.message : error).split('\n')[0]) });
  }
}

// 同一会话的操作串行，不同会话并行；停止控制与停止加载信号不排队，立即抢占中止。
function enqueue(request) {
  if (request.op === 'stop-control' || request.op === 'stop' || request.op === 'stop_tab' || request.op === 'stop_lane') {
    handle(request);
    return;
  }
  const key = request.session || '_';
  const previous = queues.get(key) || Promise.resolve();
  const next = previous.then(() => handle(request));
  queues.set(key, next.catch(() => {}));
}

export {
  AGENT_DRIVING_OPS,
  DEFAULT_MIRROR_QUALITY,
  DEFAULT_MIRROR_WIDTH,
  SNAPSHOT_SCRIPT,
  activeShortInflightCount,
  auditPageLayout,
  buildActionDelta,
  captureActionBaseline,
  cleanPageTitle,
  collectRuntimeAudit,
  collectTabsSnapshot,
  computeHistoryFlags,
  computeSnapshotDiff,
  controlStatusLabel,
  createSessionState,
  frameMatchesViewport,
  frameScopeFor,
  handlers,
  isTopLevelNavigationRequest,
  jpegSize,
  normalizePointerCommand,
  prepareTarget,
  recordFallbackHistory,
  refFingerprintDrifted,
  registerLocalTab,
  resolveTargetLocator,
  scopedDiagnosticEntries,
  sessionDiagnostics,
  settle,
  shouldRenderPageOverlay,
  snapshotData,
  summarizeLayoutAudit,
  syncExternalTabs
};

function isInvokedDirectly() {
  const entry = process.argv[1];
  if (!entry) return false;
  if (import.meta.url === pathToFileURL(entry).href) return true;
  try {
    return fileURLToPath(import.meta.url) === realpathSync(entry);
  } catch {
    return false;
  }
}

if (isInvokedDirectly()) {
  const lines = createInterface({ input: process.stdin });
  lines.on('line', (line) => {
    if (!line.trim()) return;
    let request;
    try {
      request = JSON.parse(line);
    } catch {
      send({ id: null, ok: false, error: '无法解析请求' });
      return;
    }
    enqueue(request);
  });
  lines.on('close', async () => {
    try {
      await launcher.closeAll();
    } catch (ignored) { /* 退出时忽略 */ void ignored; }
    process.exit(0);
  });
  process.on('unhandledRejection', (error) => {
    process.stderr.write('unhandledRejection: ' + String(error && error.stack ? error.stack : error) + '\n');
  });
  send({ id: 0, ok: true, text: 'ready' });
}
