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

import { randomUUID } from 'node:crypto';
import { createRequire } from 'node:module';
import { publicHttps, externalRequestAllowed, externalMutations, requireExternalApproval, hostDecision,
  hostRulesFromEnv, cdpEndpoint, externalAgentHostAllowed, sanitizeDiagnosticText, sanitizeDiagnosticUrl,
  sensitivePageUrl, classifySensitivePage, sensitiveRulesFromEnv, loopbackOrigin, parseHosts, sameSiteHost,
  buildChromiumLaunchArgs, resolvePersistentProfileDir, inspectDownloadSafety, maxDownloadBytesFromEnv,
  sanitizeDownloadFilename } from './browser-policy.mjs';
import { buildSubtreeHashes, formatFoldHint, pickDeterministicReanchor, reanchorScanInPage } from './trimodal-anchor.mjs';
import { countBusinessInflight, predictiveSettle, resilientEvaluate, resilientGoto } from './settle-engine.mjs';
import { createReceiptTracker, executePageFetch, formatReceiptSummary, runSandboxedBrowserScript } from './script-runner.mjs';
import { movePointerSmoothly, transactionalPaste, wheelScrollTargetIntoView } from './input-clipboard.mjs';
import { StealthCdpSession } from './cdp-stealth-engine.mjs';
import { writeFileSync, appendFileSync, closeSync, existsSync, mkdirSync, openSync, readdirSync, readFileSync, readSync, realpathSync, rmSync, statSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath, pathToFileURL } from 'node:url';

// 把 console.* 全部改道到 stderr，避免污染协议通道。
for (const method of ['log', 'info', 'warn', 'debug']) {
  console[method] = (...args) => process.stderr.write(args.map(String).join(' ') + '\n');
}

const require = createRequire(import.meta.url);
const MAX_LOG_ENTRIES = 300;
const MAX_SNAPSHOT_CHARS = 24000;
const MAX_SNAPSHOT_NODES = 600;
const MAX_AUDIT_NODES = 2500;
const MAX_AUDIT_ISSUES_PER_CATEGORY = 5;
const ACTION_TIMEOUT_MS = 8000;
const NAVIGATION_TIMEOUT_MS = 30000;
const MAX_SCREENSHOT_BYTES = 4 * 1024 * 1024;
let downloadSequence = 0;
const SENSITIVE_MASK_COLOR = '#171717';
const SENSITIVE_FIELD_KEYWORDS = ['password', 'token', 'csrf', 'secret', 'otp', 'card', 'cvv', 'cvc', 'security', 'ssn'];
const SENSITIVE_FIELD_PATTERN_SOURCE = ['one-time-code', ...SENSITIVE_FIELD_KEYWORDS].join('|');
const SENSITIVE_FIELD_SELECTOR = [
  'input[type="password"]',
  'input[autocomplete*="password" i]',
  'input[autocomplete="one-time-code" i]',
  'input[autocomplete^="cc-" i]',
  ...SENSITIVE_FIELD_KEYWORDS.flatMap((kw) => [
    `input[name*="${kw}" i]`, `input[id*="${kw}" i]`,
    `textarea[name*="${kw}" i]`, `textarea[id*="${kw}" i]`
  ]),
  '[data-sensitive]'
].join(',');
const AGENT_OVERLAY_STYLE = '[data-pilot-agent-overlay] { visibility: hidden !important; }';
const DEFAULT_VIEWPORT = Object.freeze({ width: 1280, height: 800 });
const DEFAULT_MIRROR_WIDTH = 1280;
const DEFAULT_MIRROR_QUALITY = 72;
const CAPTCHA_FRAME_URL_RE = /recaptcha|hcaptcha|challenges\.cloudflare\.com|turnstile|arkoselabs|funcaptcha|geetest|altcha/i;
const CUSTOM_OPTION_SELECTOR = [
  '[role="option"]',
  '[role="menuitem"]',
  '[role="listbox"] li',
  '.ant-select-item-option',
  '.el-select-dropdown__item',
  '[data-radix-collection-item]'
].join(', ');
const DEVICE_VIEWPORTS = Object.freeze({
  desktop: Object.freeze({ width: 1440, height: 840 }),
  tablet: Object.freeze({ width: 768, height: 840 }),
  mobile: Object.freeze({ width: 390, height: 840 })
});
// 外网主机清单由 Java 侧配置写入环境变量；进程启动时读一次，改配置后重启 sidecar 即生效。
const HOST_RULES = hostRulesFromEnv();
const OAUTH_REDIRECT_HOSTS = parseHosts(process.env.PILOT_BROWSER_OAUTH_HOSTS);
const ALLOW_LOCAL_CROSS_PORT = String(process.env.PILOT_BROWSER_ALLOW_LOCAL_CROSS_PORT || '').toLowerCase() === 'true';
const SENSITIVE_RULES = sensitiveRulesFromEnv();
const MAX_DOWNLOAD_BYTES = maxDownloadBytesFromEnv();
// 外部 CDP 端点：用户自己开着的 Chrome。只接受回环地址，写错就当没配。
const EXTERNAL_CDP = cdpEndpoint(process.env.PILOT_BROWSER_CDP);

let playwright;
const managedBrowsers = { default: null, headed: null };
let persistentContextState = null;
let desktopPromise = null;
let externalPromise = null;
const sessions = new Map();
const queues = new Map();
// 前端订阅过镜像的会话：浏览器尚未启动时先登记，会话建立时自动开始推帧。
const mirrorRequested = new Set();
// 订阅还在、但面板已经直接嵌页面：不要再推截图。缺省仍推帧。
const mirrorCapture = new Map();
// 截图退路的限流。直接嵌页面时这条链路是停着的。
const MIRROR_MIN_FRAME_MS = 50;

function send(message) {
  process.stdout.write(JSON.stringify(message) + '\n');
}

function emitMirrorFrame(session, frame, w, h, url, ts = Date.now()) {
  send({
    event: 'mirror-frame',
    session: session.id,
    frame, w, h, width: w, height: h,
    url: sanitizeDiagnosticUrl(url),
    ts
  });
}

function emitControlState(session, event = 'control-state', extra = {}) {
  send({
    event,
    session: session.id,
    agentControlled: Boolean(session.agentControlled),
    controlStatus: String(session.controlStatus || ''),
    ...extra,
    ts: Date.now()
  });
}

function sensitiveMessage(page, detail, suffix = '请由用户完成验证或确认页面状态后继续。') {
  if (!sensitivePageUrl(page.url(), SENSITIVE_RULES)) return null;
  return `敏感登录或支付页面${detail}（${sanitizeDiagnosticUrl(page.url())}）。${suffix}`;
}

function loadPlaywright() {
  if (!playwright) {
    playwright = require('playwright-core');
  }
  return playwright;
}

/** 打开外网被拒时按主机清单区分原因，否则模型分不清是清单外还是网址本身不合格。 */
function externalBlockedReason(value) {
  let host = '';
  try {
    host = new URL(value).hostname.toLowerCase();
  } catch {
    return '目标不是可访问的公开 HTTPS 域名';
  }
  const decision = hostDecision(host, HOST_RULES);
  if (decision === 'deny') return `主机 ${host} 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开`;
  if (decision === 'blocked') return `主机 ${host} 不在放行清单（PILOT_BROWSER_ALLOW_HOSTS）里，不能打开`;
  return '目标不是可访问的公开 HTTPS 域名';
}

function candidateExecutables() {
  const list = [];
  if (process.env.PILOT_BROWSER_PATH) list.push(process.env.PILOT_BROWSER_PATH);
  const bundled = [];
  try {
    bundled.push(loadPlaywright().chromium.executablePath());
  } catch {
    // 没装 Playwright 自带 Chromium 就继续找系统浏览器
  }
  const system = [];
  if (process.platform === 'darwin') {
    system.push('/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
      '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge',
      '/Applications/Chromium.app/Contents/MacOS/Chromium',
      '/Applications/Brave Browser.app/Contents/MacOS/Brave Browser');
  } else if (process.platform === 'win32') {
    const roots = [process.env['PROGRAMFILES'], process.env['PROGRAMFILES(X86)'], process.env['LOCALAPPDATA']]
      .filter(Boolean);
    for (const root of roots) {
      system.push(`${root}\\Google\\Chrome\\Application\\chrome.exe`,
        `${root}\\Microsoft\\Edge\\Application\\msedge.exe`,
        `${root}\\BraveSoftware\\Brave-Browser\\Application\\brave.exe`);
    }
  } else {
    system.push('/usr/bin/google-chrome', '/usr/bin/google-chrome-stable', '/usr/bin/chromium',
      '/usr/bin/chromium-browser', '/snap/bin/chromium', '/usr/bin/microsoft-edge');
  }
  // 只认内置缓存（版本配套、行为跨机器一致）：优先内置时不再回退系统 Chrome / Edge，
  // 内置缺失就报「没有找到可用的…」，由 Java 端触发下载。用户要救急可以设
  // PILOT_BROWSER_PREFER_BUNDLED=false 显式放行系统浏览器，或 PILOT_BROWSER_PATH 直接指路径。
  const preferBundled = (process.env.PILOT_BROWSER_PREFER_BUNDLED ?? 'true') !== 'false';
  list.push(...(preferBundled ? bundled : [...system, ...bundled]));
  return list.filter((path) => {
    try {
      return existsSync(path) && statSync(path).isFile();
    } catch {
      return false;
    }
  });
}

function detectLinuxContainerOrUsernsDisabled() {
  if (process.platform !== 'linux') return { inContainer: false, usernsDisabled: false };
  const inContainer = existsSync('/.dockerenv') || existsSync('/run/.containerenv');
  let usernsDisabled = false;
  try {
    if (existsSync('/proc/sys/kernel/unprivileged_userns_clone')) {
      usernsDisabled = readFileSync('/proc/sys/kernel/unprivileged_userns_clone', 'utf8').trim() === '0';
    }
  } catch {
    // 忽略受限 proc 读取
  }
  return { inContainer, usernsDisabled };
}

function launchArgs(forceNoSandbox = false) {
  const probe = detectLinuxContainerOrUsernsDisabled();
  return buildChromiumLaunchArgs({
    env: process.env,
    platform: process.platform,
    inContainer: probe.inContainer,
    usernsDisabled: probe.usernsDisabled,
    forceNoSandbox
  });
}

function isSandboxLaunchFailure(error) {
  const msg = String(error && error.message ? error.message : error).toLowerCase();
  return msg.includes('sandbox') || msg.includes('suid') || msg.includes('user namespace')
    || msg.includes('operation not permitted') || msg.includes('zygote');
}

let presentHeaded = false;

function headlessMode() {
  // 网页里点「打开内置浏览器」后，这一进程改为有头。否则只有显式 false 才开窗口。
  if (presentHeaded) return false;
  return (process.env.PILOT_BROWSER_HEADLESS ?? 'true') !== 'false';
}

async function launchManagedBrowser({ headless, onDisconnect }) {
  const { chromium } = loadPlaywright();
  const executables = candidateExecutables();
  if (executables.length === 0) {
    let expected = '';
    try { expected = chromium.executablePath(); } catch { /* playwright-core 不可用时不强求给出期望路径 */ }
    throw new Error(`没有找到可用的内置 Chromium${expected ? `（期望位置：${expected}）` : ''}。首次启动会自动下载完整版 Chromium（约 400MB）；也可以用 PILOT_BROWSER_PATH 指向已有的浏览器可执行文件。`);
  }
  const failures = [];
  for (const executablePath of executables) {
    const initialArgs = launchArgs(false);
    const attempts = initialArgs.includes('--no-sandbox')
      ? [initialArgs]
      : [initialArgs, launchArgs(true)];
    for (let idx = 0; idx < attempts.length; idx++) {
      try {
        const browser = await chromium.launch({
          executablePath,
          headless,
          args: attempts[idx],
          ignoreDefaultArgs: ['--enable-automation'],
          timeout: 20000
        });
        browser.__executable = executablePath;
        browser.__headless = headless;
        browser.on('disconnected', () => {
          onDisconnect(browser);
          for (const [id, current] of sessions) {
            if (!current.desktop && !current.external && current.browser === browser) {
              current.dead = true;
              sessions.delete(id);
            }
          }
          send({ event: 'browser-closed', reason: 'disconnected' });
        });
        return browser;
      } catch (error) {
        if (idx === 0 && attempts.length > 1 && isSandboxLaunchFailure(error)) {
          continue;
        }
        failures.push(`${executablePath}: ${String(error.message || error).split('\n')[0]}`);
        break;
      }
    }
  }
  throw new Error('浏览器启动失败：' + failures.join('；'));
}

function cachedBrowser(slot, factory) {
  if (!managedBrowsers[slot]) {
    managedBrowsers[slot] = factory().catch((error) => {
      managedBrowsers[slot] = null;
      throw error;
    });
  }
  return managedBrowsers[slot];
}

const getBrowser = () => cachedBrowser('default', () => launchManagedBrowser({
  headless: headlessMode(),
  onDisconnect: () => { managedBrowsers.default = null; }
}));

const getHeadedBrowser = () => cachedBrowser('headed', () => launchManagedBrowser({
  headless: false,
  onDisconnect: () => { managedBrowsers.headed = null; presentHeaded = false; }
}));

function safeRequestFrame(request) {
  try {
    return typeof request?.frame === 'function' ? request.frame() : null;
  } catch {
    return null;
  }
}

function isTopLevelNavigationRequest(request, currentSession) {
  if (!request || typeof request.isNavigationRequest !== 'function' || !request.isNavigationRequest()) {
    return false;
  }
  const frame = safeRequestFrame(request);
  // Playwright 对新建弹窗/target="_blank" 首次导航请求调用 request.frame() 会抛错（帧尚未创建），此时必然属于顶层导航。
  if (!frame) return true;
  if (frame === currentSession?.page?.mainFrame?.()) return true;
  return typeof frame.parentFrame === 'function' && frame.parentFrame() === null;
}

function pushLimited(list, entry) {
  list.push(entry);
  if (list.length > MAX_LOG_ENTRIES) list.shift();
}

function registerLocalTab(session, page, { activate = true } = {}) {
  if (!session || session.desktop || !page) return null;
  session.tabs ||= new Map();
  session.pageToTabId ||= new WeakMap();
  const existingId = session.pageToTabId.get(page);
  if (existingId && session.tabs.has(existingId)) {
    if (activate) session.activeTabId = existingId;
    return existingId;
  }
  session.tabSeq = (session.tabSeq || 0) + 1;
  const tabId = `tab-${session.tabSeq}`;
  session.tabs.set(tabId, page);
  session.pageToTabId.set(page, tabId);
  if (activate || !session.activeTabId) session.activeTabId = tabId;
  return tabId;
}

function isHttpPage(page) {
  if (!page || page.isClosed()) return false;
  try {
    const parsed = new URL(String(page.url() || ''));
    return parsed.protocol === 'http:' || parsed.protocol === 'https:';
  } catch {
    return false;
  }
}

function syncExternalTabs(session) {
  if (!session || !session.external || !session.context) return;
  const pages = typeof session.context.pages === 'function' ? session.context.pages() : [];
  session.adoptedPages ||= new WeakSet();
  for (const p of pages) {
    if (!p || p.isClosed()) continue;
    if (isHttpPage(p) || p === session.page) {
      const existingId = session.pageToTabId?.get(p);
      if (!existingId || !session.tabs?.has(existingId)) {
        if (!session.ownedPages?.has(p)) session.adoptedPages.add(p);
        registerLocalTab(session, p, { activate: p === session.page || !session.activeTabId });
      }
    }
  }
  if (session.tabs) {
    for (const [tid, p] of [...session.tabs.entries()]) {
      if (!p || p.isClosed()) session.tabs.delete(tid);
    }
  }
}

function recordBlockedOrigin(session, fromUrl, toUrl, reason) {
  if (!session) return;
  session.blockedOrigins ||= [];
  const entry = {
    from: sanitizeDiagnosticUrl(fromUrl || ''),
    to: sanitizeDiagnosticUrl(toUrl || ''),
    reason: String(reason || 'blocked')
  };
  session.blockedOrigins.push(entry);
  if (session.blockedOrigins.length > 50) session.blockedOrigins.shift();
}

function redirectChainOf(request) {
  const chain = [];
  let cursor = request;
  for (let i = 0; i < 10 && cursor; i++) {
    chain.unshift(sanitizeDiagnosticUrl(cursor.url()));
    cursor = typeof cursor.redirectedFrom === 'function' ? cursor.redirectedFrom() : null;
  }
  return chain;
}

/** Chromium 在 <title> 解析前给出的临时标题（Loading https://…）不是真正的页面标题。 */
const PROVISIONAL_TITLE_RE = /^Loading\s+https?:\/\//i;

function cleanPageTitle(raw) {
  const title = String(raw || '').trim();
  return PROVISIONAL_TITLE_RE.test(title) ? '' : title;
}

/** 诊断只统计当前标签页、且自上次跨站导航以来的记录；缺少归属信息的条目（如拦截提示）始终保留。 */
function scopedDiagnosticEntries(session, list) {
  const page = session?.page;
  const since = Number(page?.__pilotDiagSince) || 0;
  return (list || []).filter((entry) => {
    if (entry.page && page && entry.page !== page) return false;
    return !entry.ts || entry.ts >= since;
  });
}

function sessionDiagnostics(session) {
  if (!session) return { consoleErrors: 0, failedRequests: 0, blockedOrigins: [] };
  const consoleErrors = scopedDiagnosticEntries(session, session.console)
    .filter((e) => e.type === 'error' || e.type === 'pageerror').length;
  const failedRequests = scopedDiagnosticEntries(session, session.network)
    .filter((e) => e.failure || (e.status && e.status >= 400)).length;
  const blockedOrigins = (session.blockedOrigins || []).map((item) => `${item.to} (${item.reason})`);
  return { consoleErrors, failedRequests, blockedOrigins };
}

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
  } catch {
    // 画面正在切换时不阻断操作
  } finally {
    if (session.recording) session.recording.capturing = false;
  }
}

function attachPage(session, page, { owned = true } = {}) {
  const switchedPage = session.page && session.page !== page;
  session.page = page;
  if (switchedPage) {
    session.lastSnapshotUrl = null;
    session.lastSnapshotItems = null;
  }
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
            scheduleMirrorRefresh(session);
          }
        } else {
          session.activeTabId = null;
          session.page = null;
          if (!session.dead) {
            stopScreencast(session).catch(() => {});
            reportNavigation(session, '').catch(() => {});
          }
        }
      }
    }
  });
  page.on('framenavigated', (frame) => {
    if (frame !== page.mainFrame() || session.page !== page) return;
    session.refFrames = {};
    session.refFingerprints = {};
    session.crossFrames = {};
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
    pushLimited(session.console, { type: 'dialog', text: `${type}: ${msg} -> ${shouldAccept ? 'accept' : 'dismiss'}`, at: '' });
    session.dialogs ||= [];
    session.dialogs.push({ type, message: msg, handled: shouldAccept ? 'accepted' : 'dismissed', promptText, ts: Date.now() });
    if (session.dialogs.length > 50) session.dialogs.shift();
    recordActionMarker(session, { kind: 'dialog', status: `${type} (${shouldAccept ? '确认' : '取消'})：${msg.slice(0, 60)}` });
    try {
      if (shouldAccept) {
        if (type === 'prompt') await dialog.accept(promptText);
        else await dialog.accept();
      } else {
        await dialog.dismiss();
      }
    } catch {
      // 对话框已被页面自己处理
    }
  });
  page.on('request', (request) => {
    const resourceType = request.resourceType();
    const now = Date.now();
    const entry = {
      method: request.method(),
      url: sanitizeDiagnosticUrl(request.url()),
      type: resourceType,
      startedAt: now,
      durationMs: null,
      contentType: '',
      bodyPreview: '',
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
      appendLog(session, `[network] ${entry.method} ${entry.url} → ${response.status()}`);
      if ((entry.type === 'fetch' || entry.type === 'xhr')
        && /(?:json|text|xml|javascript|problem)/i.test(contentType)
        && !sensitivePageUrl(page.url(), SENSITIVE_RULES)) {
        response.text().then((rawBody) => {
          if (rawBody) {
            const clipped = rawBody.length > 1500 ? rawBody.slice(0, 1500) + '…' : rawBody;
            entry.bodyPreview = sanitizeDiagnosticText(clipped.replace(/\s+/g, ' ').trim());
          }
        }).catch(() => {});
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
 * DENY 和收紧的 frame-ancestors 不能嵌。
 * SAMEORIGIN 先放行标记，由面板按自己的源再判断（同源可以嵌，跨端口不行）。
 */
function framePolicy(headers) {
  const xfo = String(headers['x-frame-options'] || '').toLowerCase();
  const csp = String(headers['content-security-policy'] || '');
  const ancestors = csp.match(/frame-ancestors\s+([^;]+)/i);
  if (ancestors && !ancestors[1].toLowerCase().split(/\s+/).includes('*')) {
    return { embed: false, frameOptions: '' };
  }
  if (/\bdeny\b/.test(xfo)) return { embed: false, frameOptions: 'deny' };
  if (/\bsameorigin\b/.test(xfo)) return { embed: true, frameOptions: 'sameorigin' };
  return { embed: true, frameOptions: '' };
}

function computeHistoryFlags(entries, currentIndex) {
  const list = Array.isArray(entries) ? entries : [];
  const idx = Number(currentIndex);
  if (!Number.isFinite(idx) || idx < 0 || list.length === 0) {
    return { canGoBack: false, canGoForward: false };
  }
  let firstRealIndex = 0;
  if (list.length > 1 && String(list[0]?.url || '') === 'about:blank') {
    firstRealIndex = 1;
  }
  return {
    canGoBack: idx > firstRealIndex,
    canGoForward: idx < list.length - 1
  };
}

function recordFallbackHistory(stack, rawUrl, isHistoryNav = false) {
  const current = stack && Array.isArray(stack.entries) ? { entries: [...stack.entries], index: Number(stack.index ?? -1) } : { entries: [], index: -1 };
  const url = String(rawUrl || '').trim();
  if (!url) return current;
  if (current.entries.length === 0 && url === 'about:blank') return current;
  if (isHistoryNav) {
    const prevIdx = current.index - 1;
    const nextIdx = current.index + 1;
    if (prevIdx >= 0 && current.entries[prevIdx] === url) {
      current.index = prevIdx;
      return current;
    }
    if (nextIdx < current.entries.length && current.entries[nextIdx] === url) {
      current.index = nextIdx;
      return current;
    }
  }
  if (current.entries[current.index] === url) return current;
  const trimmed = current.entries.slice(0, current.index + 1);
  trimmed.push(url);
  if (trimmed.length > 100) trimmed.shift();
  return { entries: trimmed, index: trimmed.length - 1 };
}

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
    ts: Date.now()
  });
}

function readDesktop() {
  const file = process.env.PILOT_DESKTOP_ENDPOINT || join(process.cwd(), 'desktop-browser.json');
  if (!existsSync(file)) return null;
  try {
    const data = JSON.parse(readFileSync(file, 'utf8'));
    if (!data || !data.token || !data.controlPort || !data.cdpPort || !data.pid) return null;
    process.kill(data.pid, 0);
    return data;
  } catch {
    return null;
  }
}

async function connectDesktop(desktop) {
  if (!desktopPromise) {
    const playwright = loadPlaywright();
    desktopPromise = playwright.chromium.connectOverCDP(`http://127.0.0.1:${desktop.cdpPort}`).then((browser) => {
      browser.on('disconnected', () => { desktopPromise = null; });
      return browser;
    }).catch((error) => {
      desktopPromise = null;
      throw error;
    });
  }
  return desktopPromise;
}

/** 外部 CDP 端点：用户自己已经开了调试端口的 Chrome，不归本进程启停。 */
async function connectExternal() {
  if (!externalPromise) {
    const playwright = loadPlaywright();
    externalPromise = playwright.chromium.connectOverCDP(EXTERNAL_CDP).then((browser) => {
      browser.on('disconnected', () => {
        externalPromise = null;
        let hadExternal = false;
        for (const [sid, current] of sessions) {
          if (!current.external) continue;
          hadExternal = true;
          current.dead = true;
          clearMirrorRefresh(current);
          stopScreencast(current).catch(() => {});
          if (current.externalPageListener && current.context?.off) {
            current.context.off('page', current.externalPageListener);
          }
          sessions.delete(sid);
        }
        if (hadExternal) {
          send({ event: 'browser-closed', reason: 'external-disconnected' });
        }
      });
      return browser;
    }).catch((error) => {
      externalPromise = null;
      throw error;
    });
  }
  return externalPromise;
}

async function waitForDesktopPage(browser, tabId, targetId) {
  const marker = `/marker/${tabId}`;
  const deadline = Date.now() + 8000;
  while (Date.now() < deadline) {
    for (const context of browser.contexts()) {
      for (const page of context.pages()) {
        const url = page.url();
        if (url.includes(marker)) return page;
        if (targetId) {
          const cdp = await context.newCDPSession(page).catch(() => null);
          if (!cdp) continue;
          try {
            const info = await cdp.send('Target.getTargetInfo');
            if (info.targetInfo.targetId === targetId) return page;
          } finally {
            await cdp.detach().catch(() => {});
          }
        }
      }
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error('桌面浏览器里没有出现这个标签。先打开 Pilot 桌面壳。');
}

function createSessionState(id, context, page, overrides = {}) {
  context?.setDefaultTimeout?.(ACTION_TIMEOUT_MS);
  context?.setDefaultNavigationTimeout?.(NAVIGATION_TIMEOUT_MS);
  return {
    id, context, page, browser: null, console: [], network: [], dead: false,
    desktop: false, external: false, persistent: false, desktopTabId: null,
    ownedPages: new Set(page ? [page] : []), adoptedPages: new WeakSet(), mockRoutes: [],
    tabs: new Map(), pageToTabId: new WeakMap(), activeTabId: null, tabSeq: 0,
    allowedLoopbackOrigins: new Set(), currentLoopbackOrigin: null, blockedOrigins: [], downloadResponses: new Map(),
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

async function desktopRequest(desktop, path, { method = 'GET', body, errorPrefix = '桌面浏览器请求失败' } = {}) {
  const headers = { 'x-pilot-token': desktop.token };
  const init = { method, headers };
  if (body !== undefined) {
    headers['content-type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const response = await fetch(`http://127.0.0.1:${desktop.controlPort}${path}`, init);
  if (!response.ok) throw new Error(`${errorPrefix}（HTTP ${response.status}）`);
  return response.json().catch(() => ({}));
}

async function desktopTabsForSession(desktop, sessionId) {
  const body = await desktopRequest(desktop, '/tabs', { errorPrefix: '读取桌面标签失败' });
  return {
    activeId: body.activeId,
    tabs: (body.tabs || []).filter((tab) => tab.sessionId === sessionId)
  };
}

async function openDesktopTab(desktop, body, errorPrefix = '新建桌面标签失败') {
  const created = await desktopRequest(desktop, '/tabs', { method: 'POST', body, errorPrefix });
  const browser = await connectDesktop(desktop);
  const page = await waitForDesktopPage(browser, created.tabId, created.targetId);
  return { created, page };
}

async function openAndAttachDesktopTab(desktop, current, body, { viewport = DEFAULT_VIEWPORT, errorPrefix = '新建桌面标签失败' } = {}) {
  const { created, page } = await openDesktopTab(desktop, body, errorPrefix);
  current.desktopTabId = created.tabId;
  attachPage(current, page);
  await handlers.resize(viewport, current);
  return { created, page };
}

async function createDesktopSession(id, desktop) {
  const { created, page } = await openDesktopTab(desktop, { sessionId: id }, '桌面浏览器没有接上这个会话');
  const session = createSessionState(id, page.context(), page, { desktop: true, desktopTabId: created.tabId });
  attachPage(session, page);
  sessions.set(id, session);
  // Agent 的验证视口独立于右侧预览面板，隐藏标签也必须能截图。
  await handlers.resize(DEFAULT_VIEWPORT, session);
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
    externalPromise = null;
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
function refuseExternalTarget(value) {
  if (externalAgentHostAllowed(value, HOST_RULES)) return;
  let host = String(value || '');
  try { host = new URL(host).hostname; } catch { /* 不是网址就按原文提示 */ }
  const hint = HOST_RULES.allow.length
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

function refuseOffAllowlist(current) {
  const page = current.page;
  if (!page || page.isClosed()) return;
  if (current.external) {
    refuseExternalTarget(page.url());
    return;
  }
  if (current.externalOrigin) {
    try {
      const currentUrl = new URL(page.url());
      const originUrl = new URL(current.externalOrigin);
      if (currentUrl.origin === originUrl.origin || sameSiteHost(currentUrl.hostname, originUrl.hostname)) return;
    } catch { /* fallback below */ }
  }
  if (agentMayTouchPage(page.url(), current)) return;
  throw new Error(`当前页面不在智能体允许的源站上（${page.url()}）。人可以继续浏览；智能体的点击、输入和跳转已停用。`);
}

async function notifyDesktopControl(session) {
  if (!session || !session.desktop) return;
  const desktop = readDesktop();
  if (!desktop) return;
  await desktopRequest(desktop, '/control', {
    method: 'POST',
    body: {
      sessionId: session.id,
      agentControlled: Boolean(session.agentControlled),
      controlStatus: String(session.controlStatus || '')
    }
  }).catch(() => {});
}

async function removeControlOverlay(page) {
  if (!page || page.isClosed()) return;
  await page.evaluate(() => {
    document.querySelectorAll('[data-pilot-agent-overlay]').forEach((node) => node.remove());
  }).catch(() => {});
}

async function triggerControlStop(session, source = 'page') {
  if (!session) return;
  session.controlAborted = true;
  session.agentControlled = false;
  session.controlStatus = '';
  await removeControlOverlay(session.page);
  await notifyDesktopControl(session);
  emitControlState(session, 'control-stopped', { source });
}

async function ensureStopBinding(session, page) {
  if (!session || !page || page.isClosed()) return;
  session.stopBindingInstalled ||= new WeakSet();
  session.stopBindingPromises ||= new WeakMap();
  if (session.stopBindingInstalled.has(page)) return;
  if (session.stopBindingPromises.has(page)) return session.stopBindingPromises.get(page);
  const pending = (async () => {
    try {
      await page.exposeBinding('__pilotStopControl', async (_source, token) => {
        if (token !== session.controlToken) return false;
        await triggerControlStop(session, 'page');
        return true;
      });
      session.stopBindingInstalled.add(page);
    } catch (error) {
      if (/already.*registered/i.test(String(error && error.message || error))) {
        session.stopBindingInstalled.add(page);
      }
    } finally {
      session.stopBindingPromises.delete(page);
    }
  })();
  session.stopBindingPromises.set(page, pending);
  return pending;
}

async function syncControlOverlay(session, page, cursorInfo = null) {
  if (!session || !page || page.isClosed()) return;
  if (!session.agentControlled) {
    await removeControlOverlay(page);
    return;
  }
  await ensureStopBinding(session, page);
  const status = String(cursorInfo?.status || session.controlStatus || '正在自动执行操作');
  session.controlStatus = status;
  await page.evaluate(({ status: statusText, token, cursor }) => {
    const root = document.documentElement || document.body;
    if (!root) return;
    let overlay = document.querySelector('[data-pilot-agent-overlay]');
    if (!overlay) {
      overlay = document.createElement('div');
      overlay.dataset.pilotAgentOverlay = 'true';
      overlay.setAttribute('aria-hidden', 'true');
      overlay.style.cssText = [
        'position:fixed', 'inset:0', 'z-index:2147483647', 'pointer-events:none', 'user-select:none',
        'box-shadow:inset 0 0 0 3px #3b82f6, inset 0 0 18px rgba(59,130,246,.36)'
      ].join(';');

      const boxEl = document.createElement('div');
      boxEl.dataset.pilotAgentTargetBox = 'true';
      boxEl.style.cssText = [
        'position:fixed', 'display:none', 'pointer-events:none',
        'border:2px solid #3b82f6', 'background:rgba(59,130,246,.12)',
        'border-radius:6px', 'box-shadow:0 0 0 2px rgba(255,255,255,.7)',
        'transition:left 120ms ease,top 120ms ease,width 120ms ease,height 120ms ease'
      ].join(';');

      const cursorEl = document.createElement('div');
      cursorEl.dataset.pilotAgentCursor = 'true';
      cursorEl.style.cssText = [
        'position:fixed', 'display:none', 'width:18px', 'height:18px', 'margin:-9px 0 0 -9px',
        'border-radius:50%', 'border:2px solid #fff', 'background:#2563eb',
        'box-shadow:0 0 0 4px rgba(59,130,246,.35), 0 3px 10px rgba(0,0,0,.3)',
        'pointer-events:none', 'transition:left 120ms ease,top 120ms ease'
      ].join(';');

      const bar = document.createElement('div');
      bar.dataset.pilotControlBar = 'true';
      bar.style.cssText = [
        'position:fixed', 'left:50%', 'bottom:14px', 'transform:translateX(-50%)',
        'display:flex', 'align-items:center', 'gap:10px', 'padding:6px 10px 6px 12px',
        'border-radius:999px', 'background:rgba(15,23,42,.92)', 'color:#f8fafc',
        'border:1px solid rgba(96,165,250,.55)', 'box-shadow:0 8px 24px rgba(15,23,42,.35)',
        'font:600 12px/1.3 system-ui,-apple-system,sans-serif', 'pointer-events:auto'
      ].join(';');

      const dot = document.createElement('span');
      dot.style.cssText = 'width:8px;height:8px;border-radius:50%;background:#60a5fa;box-shadow:0 0 0 3px rgba(96,165,250,.28);flex-shrink:0';

      const textEl = document.createElement('span');
      textEl.dataset.pilotAgentStatus = 'true';
      textEl.style.cssText = 'max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap';

      const stopBtn = document.createElement('button');
      stopBtn.type = 'button';
      stopBtn.dataset.pilotStopBtn = 'true';
      stopBtn.textContent = '停止控制';
      stopBtn.style.cssText = [
        'border:none', 'border-radius:999px', 'padding:4px 12px', 'cursor:pointer',
        'background:#dc2626', 'color:#fff', 'font:600 12px/1.2 system-ui,-apple-system,sans-serif',
        'flex-shrink:0'
      ].join(';');
      stopBtn.addEventListener('click', (event) => {
        if (!event.isTrusted) return;
        event.preventDefault();
        event.stopPropagation();
        stopBtn.disabled = true;
        stopBtn.textContent = '正在停止…';
        if (typeof window.__pilotStopControl === 'function') {
          window.__pilotStopControl(overlay.dataset.pilotToken || '');
        }
      });

      bar.append(dot, textEl, stopBtn);
      overlay.append(boxEl, cursorEl, bar);
      root.appendChild(overlay);
    }

    overlay.dataset.pilotToken = token;
    const textEl = overlay.querySelector('[data-pilot-agent-status]');
    if (textEl) textEl.textContent = `Pilot 正在控制 · ${statusText}`;
    const stopBtn = overlay.querySelector('[data-pilot-stop-btn]');
    if (stopBtn && stopBtn.disabled) {
      stopBtn.disabled = false;
      stopBtn.textContent = '停止控制';
    }

    const bar = overlay.querySelector('[data-pilot-control-bar]');
    if (bar) {
      const targetBottom = cursor?.box ? (cursor.box.y + cursor.box.height) : 0;
      const targetTop = cursor?.box ? cursor.box.y : 0;
      if (cursor?.box && targetBottom > innerHeight - 96 && targetTop > 96) {
        bar.style.top = '14px';
        bar.style.bottom = 'auto';
      } else {
        bar.style.bottom = '14px';
        bar.style.top = 'auto';
      }
    }

    const boxEl = overlay.querySelector('[data-pilot-agent-target-box]');
    if (boxEl) {
      if (cursor?.box) {
        boxEl.style.display = 'block';
        boxEl.style.left = `${Math.round(cursor.box.x)}px`;
        boxEl.style.top = `${Math.round(cursor.box.y)}px`;
        boxEl.style.width = `${Math.max(4, Math.round(cursor.box.width))}px`;
        boxEl.style.height = `${Math.max(4, Math.round(cursor.box.height))}px`;
      } else {
        boxEl.style.display = 'none';
      }
    }

    const cursorEl = overlay.querySelector('[data-pilot-agent-cursor]');
    if (cursorEl) {
      if (cursor && typeof cursor.x === 'number' && typeof cursor.y === 'number') {
        cursorEl.style.display = 'block';
        cursorEl.style.left = `${Math.round(cursor.x)}px`;
        cursorEl.style.top = `${Math.round(cursor.y)}px`;
      } else {
        cursorEl.style.display = 'none';
      }
    }
  }, { status, token: session.controlToken, cursor: cursorInfo }).catch(() => {});
}

const WITH_HIDDEN_OVERLAY_SOURCE = `const withHiddenOverlay = (fn) => {
  const overlays = Array.from(document.querySelectorAll('[data-pilot-agent-overlay], [data-pilot-som-overlay]'));
  const saved = overlays.map((node) => [node, node.style.visibility, node.style.pointerEvents]);
  for (const node of overlays) {
    node.style.visibility = 'hidden';
    node.style.pointerEvents = 'none';
  }
  try {
    return fn();
  } finally {
    for (const [node, prevVis, prevPtr] of saved) {
      node.style.visibility = prevVis;
      node.style.pointerEvents = prevPtr;
    }
  }
};`;

const DEEP_ELEMENT_FROM_POINT_SOURCE = `const deepElementFromPoint = (startRoot, px, py, pierceIframes = false) => {
  let root = startRoot;
  let gx = px;
  let gy = py;
  let hit = null;
  for (let guard = 0; guard < 12; guard += 1) {
    const next = typeof root?.elementFromPoint === 'function' ? root.elementFromPoint(gx, gy) : null;
    if (!next || next === hit) break;
    hit = next;
    if (next.shadowRoot) {
      root = next.shadowRoot;
      continue;
    }
    if (pierceIframes && String(next.tagName).toUpperCase() === 'IFRAME') {
      try {
        const childDoc = next.contentDocument;
        if (childDoc) {
          const r = next.getBoundingClientRect();
          gx -= r.left;
          gy -= r.top;
          root = childDoc;
          continue;
        }
      } catch { /* 跨域 iframe */ }
    }
    break;
  }
  return hit;
};`;

const ELEMENT_LABEL_SOURCE = `const accessibleLabel = (el, max = 48, fallbackSelector = 'button,a,[role="button"],summary') => (
  el.getAttribute?.('aria-label')
  || (el.labels && el.labels[0] && (el.labels[0].innerText || el.labels[0].textContent))
  || el.getAttribute?.('placeholder')
  || (fallbackSelector && el.matches?.(fallbackSelector) ? el.innerText : '')
  || ''
).replace(/\\s+/g, ' ').trim().slice(0, max);`;

const DESCRIBE_HIT_SOURCE = `const describeHit = (node, includeRole = false) => {
  if (!node) return '';
  const tag = String(node.tagName || '').toLowerCase();
  const id = node.id ? '#' + node.id : '';
  const role = includeRole && node.getAttribute?.('role') ? '[role="' + node.getAttribute('role') + '"]' : '';
  const txt = String(node.innerText || node.getAttribute?.('aria-label') || '').replace(/\\s+/g, ' ').trim().slice(0, 32);
  return tag + id + role + (txt ? ' "' + txt + '"' : '');
};`;

const CLEAR_REFS_SOURCE = `const clearRefsInTree = (node) => {
  if (!node) return;
  if (typeof node.removeAttribute === 'function') {
    node.removeAttribute('data-pilot-ref');
    node.removeAttribute('data-pilot-frame');
  }
  if (node.tagName && String(node.tagName).toUpperCase() === 'IFRAME') {
    try {
      const childDoc = node.contentDocument;
      if (childDoc && childDoc.body) clearRefsInTree(childDoc.body);
    } catch { /* 跨域 iframe 跳过 */ }
  }
  if (node.shadowRoot && node.shadowRoot.children) {
    for (const child of node.shadowRoot.children) clearRefsInTree(child);
  }
  if (node.children) {
    for (const child of node.children) clearRefsInTree(child);
  }
};
document.querySelectorAll('[data-pilot-ref]').forEach((node) => node.removeAttribute('data-pilot-ref'));
if (document.body) clearRefsInTree(document.body);`;

const ACTION_LABEL_FN = new Function('el', `${ELEMENT_LABEL_SOURCE}\nreturn accessibleLabel(el, 48, 'button,a,[role="button"]');`);

/**
 * 快照时给每个 ref 记的身份；动作前用它确认「这个 ref 还是快照里那个元素」。
 *
 * <p>页面自己克隆/移动节点时会把 {@code data-pilot-ref} 一起带走，ref 仍然解析得到，
 * 但指向的已经是另一个元素——不校验就会静默点错位置。
 */
const REF_IDENTITY_FN = new Function('el', `
  ${ELEMENT_LABEL_SOURCE}
  const tag = String(el.tagName || '').toLowerCase();
  const explicitRole = el.getAttribute('role');
  return {
    tag,
    role: explicitRole ? String(explicitRole).toLowerCase() : tag === 'button' ? 'button' : tag === 'a' ? 'link' : '',
    label: accessibleLabel(el, 48, 'button,a,[role="button"],summary'),
    id: el.id ? String(el.id) : '',
    testId: el.getAttribute('data-testid') || '',
    name: el.getAttribute('name') || (el.name ? String(el.name) : ''),
    type: el.type ? String(el.type).toLowerCase() : (el.getAttribute('type') || '').toLowerCase(),
    placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || '')
  };
`);

const COORDINATE_HEAL_FN = new Function('arg', `
  const { px, py, ref, expected, pierceIframes } = arg;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${ELEMENT_LABEL_SOURCE}
  return withHiddenOverlay(() => {
    const hit = deepElementFromPoint(document, px, py, Boolean(pierceIframes));
    if (!hit) return false;
    const inspect = (el) => {
      const tag = String(el.tagName || '').toLowerCase();
      const explicitRole = el.getAttribute?.('role');
      return {
        tag,
        role: explicitRole ? String(explicitRole).toLowerCase() : tag === 'button' ? 'button' : tag === 'a' ? 'link' : '',
        label: accessibleLabel(el, 48, 'button,a,[role="button"],summary'),
        id: el.id ? String(el.id) : '',
        testId: el.getAttribute?.('data-testid') || '',
        name: el.getAttribute?.('name') || (el.name ? String(el.name) : ''),
        placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute?.('placeholder') || '')
      };
    };
    const matches = (actual) => {
      if (expected.tag && actual.tag && expected.tag !== actual.tag) return false;
      if (expected.id && actual.id && expected.id !== actual.id) return false;
      if (expected.testId && actual.testId && expected.testId !== actual.testId) return false;
      if (expected.name && actual.name && expected.name !== actual.name) return false;
      if (expected.role && actual.role && expected.role !== actual.role) return false;
      if (expected.label && actual.label && expected.label !== actual.label) return false;
      if (expected.placeholder && actual.placeholder && expected.placeholder !== actual.placeholder) return false;
      if (!expected.tag || actual.tag !== expected.tag) return false;
      if (expected.role && actual.role !== expected.role) return false;
      if (expected.label && actual.label && actual.label !== expected.label) return false;
      return true;
    };
    let cur = hit;
    for (let depth = 0; depth < 5 && cur && cur.nodeType === 1; depth += 1) {
      if (matches(inspect(cur))) {
        cur.setAttribute('data-pilot-ref', ref);
        return true;
      }
      cur = cur.parentElement;
    }
    return false;
  });
`);

/**
 * 同一个 ref 现在是否指向了快照之外的另一个元素。
 *
 * <p>只比两边都有的身份信息：一边缺失就算匹配，避免页面正常补全属性时误报；
 * 两边都有且不同，说明用户看到的 ref 已经不可靠，应当拒绝动作并让模型重新 snapshot。
 */
export function refFingerprintDrifted(expected, actual) {
  if (!expected || !actual) return false;
  const conflicts = (left, right) => Boolean(left && right && left !== right);
  if (conflicts(expected.id, actual.id)) return true;
  if (conflicts(expected.testId, actual.testId)) return true;
  if (conflicts(expected.placeholder, actual.placeholder)) return true;
  return conflicts(expected.role, actual.role) || conflicts(expected.label, actual.label);
}
const PAGE_TEXT_FN = new Function(`${WITH_HIDDEN_OVERLAY_SOURCE}\nreturn withHiddenOverlay(() => (document.body && document.body.innerText) || '');`);
const INVALIDATE_REFS_FN = new Function(CLEAR_REFS_SOURCE);
const COORDINATE_HIT_FN = new Function('arg', `
  const { px, py } = arg;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${DESCRIBE_HIT_SOURCE}
  return withHiddenOverlay(() => describeHit(deepElementFromPoint(document, px, py, true)));
`);
const TOP_OCCLUSION_FN = new Function('arg', `
  const { px, py, topFrameId } = arg;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DESCRIBE_HIT_SOURCE}
  return withHiddenOverlay(() => {
    const hit = document.elementFromPoint(px, py);
    if (!hit) return null;
    if (hit.getAttribute && hit.getAttribute('data-pilot-frame') === topFrameId) return null;
    if (hit.closest && hit.closest('iframe[data-pilot-frame="' + topFrameId + '"]')) return null;
    return describeHit(hit);
  });
`);
const TARGET_PROBE_FN = new Function('el', `
  const doc = el.ownerDocument || document;
  const win = doc.defaultView || window;
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  ${ELEMENT_LABEL_SOURCE}
  ${DESCRIBE_HIT_SOURCE}
  return withHiddenOverlay(() => {
    const rect = el.getBoundingClientRect();
    const label = accessibleLabel(el, 48, 'button,a,[role="button"],summary');
    const visLeft = Math.max(0, rect.left);
    const visTop = Math.max(0, rect.top);
    const visRight = Math.min(win.innerWidth, rect.right);
    const visBottom = Math.min(win.innerHeight, rect.bottom);
    const visWidth = visRight - visLeft;
    const visHeight = visBottom - visTop;
    if (visWidth <= 0 || visHeight <= 0) {
      return { offscreen: true, label, rect: { left: rect.left, top: rect.top, width: rect.width, height: rect.height } };
    }
    const containsDeep = (container, node) => {
      let cur = node;
      while (cur) {
        if (cur === container) return true;
        cur = cur.parentNode || cur.host || null;
      }
      return false;
    };
    const INTERACTIVE_HOST = 'button,a,label,[role="button"],[role="checkbox"],[role="switch"],[role="radio"],[role="tab"],[role="menuitem"],[role="option"]';
    const hitBelongs = (hit) => {
      if (!hit) return false;
      if (containsDeep(el, hit)) return true;
      if (el.labels && Array.from(el.labels).some((lbl) => containsDeep(lbl, hit))) return true;
      const elHost = typeof el.closest === 'function' ? el.closest(INTERACTIVE_HOST) : null;
      const hitHost = typeof hit.closest === 'function' ? hit.closest(INTERACTIVE_HOST) : null;
      if (elHost && hitHost && elHost === hitHost) return true;
      if (el.tagName === 'INPUT' && (el.type === 'checkbox' || el.type === 'radio') && el.parentElement && containsDeep(el.parentElement, hit)) {
        const hitRect = hit.getBoundingClientRect();
        if (hitRect.width <= Math.max(rect.width * 4, 96) && hitRect.height <= Math.max(rect.height * 4, 64)) return true;
      }
      return false;
    };
    const insetX = Math.min(4, Math.max(1, visWidth * 0.15));
    const insetY = Math.min(4, Math.max(1, visHeight * 0.15));
    const cx = visLeft + visWidth / 2;
    const cy = visTop + visHeight / 2;
    const candidates = [
      [cx, cy], [visLeft + insetX, cy], [visRight - insetX, cy],
      [cx, visTop + insetY], [cx, visBottom - insetY],
      [visLeft + insetX, visTop + insetY], [visRight - insetX, visBottom - insetY]
    ];
    let firstBlocker = null;
    for (const [px, py] of candidates) {
      const hit = deepElementFromPoint(doc, px, py, false);
      if (hitBelongs(hit)) {
        return {
          ok: true, label, hitX: px, hitY: py,
          relX: Math.max(1, Math.min(Math.max(1, rect.width - 1), px - rect.left)),
          relY: Math.max(1, Math.min(Math.max(1, rect.height - 1), py - rect.top))
        };
      }
      if (!firstBlocker && hit) firstBlocker = describeHit(hit, true) || '未知元素';
    }
    return { ok: false, occludedBy: firstBlocker || '未知遮罩层', label, cx, cy };
  });
`);

async function showAgentAction(session, page, locator, kind, precomputed = null) {
  const box = precomputed?.box || await locator.boundingBox().catch(() => null);
  if (!box) return null;
  const x = precomputed?.x ?? Math.round(box.x + box.width / 2);
  const y = precomputed?.y ?? Math.round(box.y + box.height / 2);
  const verbs = {
    click: '点击', hover: '查看', fill: '填写', type: '输入',
    select: '选择', check: '勾选', uncheck: '取消勾选', scroll: '滚动',
    upload: '选择文件', download: '下载'
  };
  const target = precomputed?.label ?? await locator.evaluate(ACTION_LABEL_FN).catch(() => '');
  const status = `${verbs[kind] || '操作'}${target ? `：${String(target).replace(/\s+/g, ' ').trim().slice(0, 48)}` : ''}`;
  await syncControlOverlay(session, page, { x, y, box, status });
  return { status, box, x, y };
}

function sessionLogPath(session) {
  const name = String(session.id || 'session').replace(/[^a-zA-Z0-9_-]/g, '_');
  return join(process.cwd(), 'browser-logs', `${name}.log`);
}

function appendLog(session, line) {
  try {
    const file = sessionLogPath(session);
    mkdirSync(dirname(file), { recursive: true });
    appendFileSync(file, sanitizeDiagnosticText(line) + '\n');
  } catch {
    // 日志写失败不影响页面操作
  }
}

async function launchPersistentContextManaged(profileDir, { headless, contextOptions }) {
  const { chromium } = loadPlaywright();
  const executables = candidateExecutables();
  if (executables.length === 0) {
    let expected = '';
    try { expected = chromium.executablePath(); } catch { /* playwright-core 不可用时不强求给出期望路径 */ }
    throw new Error(`没有找到可用的内置 Chromium${expected ? `（期望位置：${expected}）` : ''}。`);
  }
  mkdirSync(profileDir, { recursive: true });
  const failures = [];
  for (const executablePath of executables) {
    const initialArgs = launchArgs(false);
    const attempts = initialArgs.includes('--no-sandbox')
      ? [initialArgs]
      : [initialArgs, launchArgs(true)];
    for (let idx = 0; idx < attempts.length; idx++) {
      try {
        const context = await chromium.launchPersistentContext(profileDir, {
          executablePath,
          headless,
          args: attempts[idx],
          ignoreDefaultArgs: ['--enable-automation'],
          timeout: 20000,
          ...contextOptions
        });
        context.on('close', () => {
          if (persistentContextState?.context === context) {
            persistentContextState = null;
          }
          for (const [sid, current] of sessions) {
            if (current.persistent && current.context === context) {
              current.dead = true;
              sessions.delete(sid);
            }
          }
        });
        return context;
      } catch (error) {
        if (idx === 0 && attempts.length > 1 && isSandboxLaunchFailure(error)) {
          continue;
        }
        failures.push(`${executablePath}: ${String(error.message || error).split('\n')[0]}`);
        break;
      }
    }
  }
  throw new Error('持久档案上下文启动失败：' + failures.join('；'));
}

function buildLocalContextOptions({ externalSession = false, persistent = false } = {}) {
  const contextOptions = {
    viewport: DEFAULT_VIEWPORT,
    acceptDownloads: true
  };
  const blockSw = Boolean(externalSession) || String(process.env.PILOT_BROWSER_BLOCK_SW || '').trim().toLowerCase() === 'true';
  if (blockSw) {
    contextOptions.serviceWorkers = 'block';
  }
  if (!persistent) {
    const preloadState = process.env.PILOT_BROWSER_STORAGE_STATE;
    if (preloadState && existsSync(preloadState)) {
      contextOptions.storageState = preloadState;
    }
  }
  return contextOptions;
}

async function createSession(id) {
  // 网页上点过「打开内置浏览器」之后，新会话用那个有头窗口。没点过时桌面壳照旧。
  if (presentHeaded) {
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
    if (persistentContextState?.context
      && persistentContextState.profileDir === profileDir
      && persistentContextState.headless === headless
      && !persistentContextState.inUse) {
      const ctx = persistentContextState.context;
      persistentContextState.inUse = true;
      return setupLocalSessionOnContext(id, ctx, { browser: null, persistent: true, externalSession: false });
    }
    const contextOptions = buildLocalContextOptions({ externalSession: false, persistent: true });
    const context = await launchPersistentContextManaged(profileDir, { headless, contextOptions });
    persistentContextState = { context, profileDir, headless, inUse: true };
    return setupLocalSessionOnContext(id, context, { browser: null, persistent: true, externalSession: false });
  } catch (error) {
    const reason = String(error && error.message ? error.message : error).split('\n')[0];
    process.stderr.write(`[browser-sidecar] 持久浏览器档案启动失败（目录可能被其他进程锁定：${profileDir}），已自动降级为普通独立上下文：${reason}\n`);
    return null;
  }
}

function sameLoopbackPort(originA, originB) {
  if (!originA || !originB) return false;
  if (originA === originB) return true;
  try {
    const a = new URL(originA);
    const b = new URL(originB);
    return a.protocol === b.protocol && a.port === b.port && Boolean(loopbackOrigin(originA)) && Boolean(loopbackOrigin(originB));
  } catch {
    return false;
  }
}

function matchMockRoute(routes, url, method) {
  if (!Array.isArray(routes) || routes.length === 0) return null;
  for (let i = routes.length - 1; i >= 0; i--) {
    const rule = routes[i];
    if (rule.method && rule.method !== '*' && rule.method !== method.toUpperCase()) continue;
    if (rule.regex ? rule.regex.test(url) : url.includes(rule.urlPattern)) return rule;
  }
  return null;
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
        Object.defineProperty(navigator, 'webdriver', { get: () => undefined, configurable: true });
      } catch {
        // 个别严格环境不可覆写时静默忽略
      }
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
          actionApproved: Boolean(currentSession.actionApproved), hosts: HOST_RULES,
          allowCrossSubdomain: true, allowedRedirectHosts: OAUTH_REDIRECT_HOSTS,
          allowSameSiteApi: resourceType === 'fetch' || resourceType === 'xhr' || resourceType === 'ping' });
        if (!allowed) {
          if (humanBrowsing && isTopLevelNavigationRequest(request, currentSession)
            && await publicHttps(reqUrl, undefined, HOST_RULES)) {
            currentSession.externalOrigin = new URL(reqUrl).origin;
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
            currentSession.externalOrigin = new URL(reqUrl).origin;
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
      } catch { /* 异常地址直接关闭 */ }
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
function queueScreencast(session, action) {
  const pending = (session.screencastQueue || Promise.resolve()).catch(() => {}).then(action);
  session.screencastQueue = pending;
  return pending;
}

function ensureScreencast(session) {
  return queueScreencast(session, () => startScreencast(session));
}

/** 读取 base64 JPEG 的像素尺寸；解析失败返回 null。 */
function jpegSize(base64) {
  try {
    const buf = Buffer.from(String(base64 || ''), 'base64');
    for (let i = 2; i + 9 < buf.length;) {
      if (buf[i] !== 0xFF) return null;
      const marker = buf[i + 1];
      if (marker >= 0xC0 && marker <= 0xCF && marker !== 0xC4 && marker !== 0xC8 && marker !== 0xCC) {
        return { width: buf.readUInt16BE(i + 7), height: buf.readUInt16BE(i + 5) };
      }
      i += 2 + buf.readUInt16BE(i + 2);
    }
  } catch {
    // 非法数据按无法判断处理
  }
  return null;
}

/** 帧宽高比与视口一致（容差 2%）才可直接推给前端；无法解析时放行。 */
function frameMatchesViewport(base64, width, height) {
  const size = jpegSize(base64);
  if (!size || !size.width || !size.height || !width || !height) return true;
  return Math.abs(size.width / size.height - width / height) / (width / height) <= 0.02;
}

async function startScreencast(session) {
  const page = session.page;
  const wanted = () => session.mirror && session.capture !== false && !session.dead
    && session.page === page && page && !page.isClosed();
  if (!wanted() || session.cdpPage === page) return;
  await closeScreencast(session);
  if (!wanted()) return;
  try {
    const cdp = await session.context.newCDPSession(page);
    if (!wanted()) {
      await cdp.detach();
      return;
    }
    session.cdp = cdp;
    session.cdpPage = page;
    cdp.on('Page.screencastFrame', async (frame) => {
      try {
        await cdp.send('Page.screencastFrameAck', { sessionId: frame.sessionId });
      } catch {
        // 会话已关
      }
      if (!wanted() || session.cdp !== cdp) return;
      const now = Date.now();
      if (now - session.lastFrameAt < MIRROR_MIN_FRAME_MS) return; // 限流：新帧稍后自然到来
      session.lastFrameAt = now;
      const vp = page.viewportSize();
      const w = (vp && vp.width) || (frame.metadata && Math.round(frame.metadata.deviceWidth)) || DEFAULT_VIEWPORT.width;
      const h = (vp && vp.height) || (frame.metadata && Math.round(frame.metadata.deviceHeight)) || DEFAULT_VIEWPORT.height;
      // 无头窗口比视口矮时，screencast 会给出被压扁/裁切的帧；比例对不上就改用整页截图，保证画面与点击坐标 1:1。
      if (!frameMatchesViewport(frame.data, w, h)) {
        scheduleMirrorRefresh(session, 0);
        return;
      }
      const pageUrl = page.url();
      appendRecordingFrameData(session, frame.data, w, h, pageUrl);
      emitMirrorFrame(session, frame.data, w, h, pageUrl, now);
    });
    const viewport = page.viewportSize()
      || (session.external
        ? await page.evaluate(() => ({ width: window.innerWidth, height: window.innerHeight })).catch(() => null)
        : null)
      || { width: session.mirrorWidth, height: DEFAULT_VIEWPORT.height };
    const maxWidth = Math.max(280, Math.min(2560, Math.round(viewport.width || session.mirrorWidth)));
    const maxHeight = Math.max(220, Math.min(2560, Math.round(viewport.height || DEFAULT_VIEWPORT.height)));
    await cdp.send('Page.startScreencast', {
      format: 'jpeg',
      quality: session.mirrorQuality,
      // 按视口 1:1 出帧。旧的 maxHeight = 宽×0.75 会把高页面缩小，底部像被裁掉。
      maxWidth,
      maxHeight,
      everyNthFrame: 1
    });
  } catch (error) {
    await closeScreencast(session);
    process.stderr.write('screencast 启动失败: ' + String(error && error.message || error) + '\n');
  }
}

/**
 * 主动推一帧当前画面。
 *
 * <p>screencast 只在页面有变化时才推帧；改完视口如果页面是静态的，前端就会一直停在
 * 旧尺寸的帧上（看着像「画面没变」）。这里补一帧，让尺寸立刻跟上。
 */
async function publishSnapshot(session) {
  if (!session || !session.mirror || session.capture === false || session.dead || session.publishingSnapshot) return;
  const page = session.page;
  if (!page || page.isClosed()) return;
  session.publishingSnapshot = true;
  try {
    const viewport = page.viewportSize()
      || (session.external
        ? await page.evaluate(() => ({ width: window.innerWidth, height: window.innerHeight })).catch(() => null)
        : null)
      || DEFAULT_VIEWPORT;
    const shot = await page.screenshot({ type: 'jpeg', quality: session.mirrorQuality });
    if (!session.mirror || session.capture === false || session.dead || session.page !== page) return;
    session.lastFrameAt = Date.now();
    emitMirrorFrame(session, shot.toString('base64'), viewport.width, viewport.height, page.url());
  } catch {
    // 下一帧 screencast 会补上
  } finally {
    session.publishingSnapshot = false;
  }
}

function clearMirrorRefresh(session) {
  if (session?.refreshTimer) {
    clearTimeout(session.refreshTimer);
    session.refreshTimer = null;
  }
}

function scheduleMirrorRefresh(session, delayMs = 80) {
  if (!session || !session.mirror || session.capture === false || session.dead) return;
  clearMirrorRefresh(session);
  session.refreshTimer = setTimeout(() => {
    session.refreshTimer = null;
    void publishSnapshot(session);
  }, Math.max(0, delayMs));
  session.refreshTimer.unref?.();
}

function stopScreencast(session) {
  clearMirrorRefresh(session);
  return queueScreencast(session, () => closeScreencast(session));
}

async function closeScreencast(session) {
  const cdp = session.cdp;
  session.cdp = null;
  session.cdpPage = null;
  if (!cdp) return;
  try {
    await cdp.send('Page.stopScreencast');
  } catch {
    // 已断开
  } finally {
    await cdp.detach().catch(() => {});
  }
}

async function emitActionEvent(session, page, { kind, status, x, y, box, ref, viewport }) {
  const vp = viewport || page?.viewportSize() || DEFAULT_VIEWPORT;
  recordActionMarker(session, { kind, status, url: page?.url() || '', ref, x, y, box });
  if (session.recording && !session.cdp) await captureRecordingFrame(session, kind);
  send({
    event: 'agent-action',
    session: session.id,
    kind, status, x, y, box,
    viewportWidth: vp.width,
    viewportHeight: vp.height,
    ref,
    ts: Date.now()
  });
}

// 智能体动作坐标供镜像事件使用；状态事件不依赖是否已开视频流。
async function reportAction(session, kind, args, precomputed = null) {
  try {
    const page = session.page;
    const locator = precomputed?.locator || locatorFor(session, args);
    const box = precomputed?.box || await locator.boundingBox();
    if (box) {
      const shown = await showAgentAction(session, page, locator, kind, precomputed);
      const cx = shown?.x ?? Math.round(box.x + box.width / 2);
      const cy = shown?.y ?? Math.round(box.y + box.height / 2);
      const actionBox = {
        x: Math.round(box.x),
        y: Math.round(box.y),
        width: Math.round(box.width),
        height: Math.round(box.height)
      };
      await emitActionEvent(session, page, {
        kind,
        status: (shown && shown.status) || kind,
        x: cx,
        y: cy,
        box: actionBox,
        ref: String(args.ref || args.selector || '')
      });
    } else if (session.agentControlled && page && !page.isClosed()) {
      await syncControlOverlay(session, page);
    }
  } catch {
    // 页面在动，坐标拿不到就算了
  }
}

/** 坐标级视觉操作前的视口校准、控制光标高亮、事件上报与命中说明。 */
async function prepareCoordinates(current, xRaw, yRaw, kind, labelText = '') {
  const page = pageOf(current);
  const vp = page.viewportSize() || DEFAULT_VIEWPORT;
  const x = Math.min(Math.max(0, vp.width - 1), Math.max(0, Math.round(Number(xRaw))));
  const y = Math.min(Math.max(0, vp.height - 1), Math.max(0, Math.round(Number(yRaw))));
  const hitSummary = await page.evaluate(COORDINATE_HIT_FN, { px: x, py: y }).catch(() => '');

  const box = {
    x: Math.max(0, x - 14),
    y: Math.max(0, y - 14),
    width: Math.min(28, Math.max(8, vp.width - Math.max(0, x - 14))),
    height: Math.min(28, Math.max(8, vp.height - Math.max(0, y - 14)))
  };
  const verbs = { click: '坐标点击', dblclick: '坐标双击', right_click: '坐标右键', hover: '坐标悬停', drag: '拖拽', scroll: '坐标滚动' };
  const status = `${verbs[kind] || kind} (${x}, ${y})${labelText ? ` · ${labelText}` : hitSummary ? ` · ${hitSummary}` : ''}`;
  if (current.agentControlled) await syncControlOverlay(current, page, { x, y, box, status });
  await emitActionEvent(current, page, { kind, status, x, y, box, ref: `(${x},${y})`, viewport: vp });
  return { page, x, y, box, hitSummary, status };
}

/**
 * 动作前确认 ref 还指向快照里的那个元素。
 *
 * <p>页面自己复制或移动节点会带着 {@code data-pilot-ref} 一起走，ref 依然解析得到，
 * 但元素已经换了；这种「还能点、但会点错地方」的情况必须在动作前拦下来，而不是照着旧坐标按下去。
 */
async function assertRefIdentity(current, args, locator) {
  if (!args.ref || !current?.refFingerprints?.[args.ref]) return;
  const expected = current.refFingerprints[args.ref];
  const actual = await locator.first().evaluate(REF_IDENTITY_FN).catch(() => null);
  if (!actual || !refFingerprintDrifted(expected, actual)) return;
  const describe = (fp) => [fp.tag, fp.id ? '#' + fp.id : '', fp.role ? '[' + fp.role + ']' : '',
    fp.label ? '「' + fp.label + '」' : ''].filter(Boolean).join(' ');
  throw new Error(`ref ${args.ref} 现在指向另一个元素（快照里是 ${describe(expected)}，当前是 ${describe(actual)}）：`
    + '页面重新渲染过，请重新 snapshot 后再操作。');
}

function escapeAttrValue(value) {
  return String(value).replace(/\\/g, '\\\\').replace(/"/g, '\\"');
}

async function pickHealedCandidate(pool, fp) {
  const total = await pool.count().catch(() => 0);
  if (total === 0) return null;
  if (total === 1) {
    const single = pool.first();
    const actual = await single.evaluate(REF_IDENTITY_FN).catch(() => null);
    if (actual && refFingerprintDrifted(fp, actual)) return null;
    return single;
  }
  const limit = Math.min(total, 8);
  const visibleMatches = [];
  for (let i = 0; i < limit; i += 1) {
    const item = pool.nth(i);
    const visible = await item.isVisible().catch(() => false);
    if (!visible) continue;
    const actual = await item.evaluate(REF_IDENTITY_FN).catch(() => null);
    if (actual && refFingerprintDrifted(fp, actual)) continue;
    if (fp.tag && actual?.tag && actual.tag !== fp.tag) continue;
    visibleMatches.push(item);
  }
  if (visibleMatches.length === 1) return visibleMatches[0];
  if (visibleMatches.length > 1) {
    const hitMatches = [];
    for (const item of visibleMatches) {
      const probe = await item.evaluate(TARGET_PROBE_FN).catch(() => null);
      if (probe?.ok) hitMatches.push({ item, probe });
    }
    if (hitMatches.length === 1) return hitMatches[0].item;
    if (hitMatches.length > 1 && Number.isFinite(fp.cx) && Number.isFinite(fp.cy)) {
      const scored = hitMatches
        .map(({ item, probe }) => ({
          item,
          dist: Math.hypot((probe.hitX ?? fp.cx) - fp.cx, (probe.hitY ?? fp.cy) - fp.cy)
        }))
        .sort((a, b) => a.dist - b.dist);
      if (scored[0].dist <= 28 && (scored[1].dist - scored[0].dist) >= 20) {
        return scored[0].item;
      }
    }
  }
  return null;
}

async function resolveTargetLocator(current, args) {
  const targetLabel = args.ref || args.selector || (args.role ? `${args.role}:${args.targetText || ''}` : args.targetText) || '(未指定)';
  if (!args.ref && !args.selector && (args.role || args.targetText)) {
    const scope = frameScopeFor(current, args);
    const exact = Boolean(args.exact);
    const pools = [];
    if (args.role) {
      const role = String(args.role).trim().toLowerCase();
      const opts = args.targetText ? { name: String(args.targetText), exact } : {};
      pools.push(scope.getByRole(role, opts));
    } else {
      const text = String(args.targetText);
      pools.push(
        scope.getByRole('button', { name: text, exact })
          .or(scope.getByRole('link', { name: text, exact }))
          .or(scope.getByRole('tab', { name: text, exact }))
          .or(scope.getByRole('menuitem', { name: text, exact })),
        scope.getByLabel(text, { exact }).or(scope.getByPlaceholder(text, { exact })),
        scope.getByText(text, { exact })
      );
    }
    let firstVisible = null;
    let firstAny = null;
    for (const pool of pools) {
      const total = await pool.count().catch(() => 0);
      if (total === 0) continue;
      if (!firstAny) firstAny = pool.first();
      const limit = Math.min(total, 10);
      for (let i = 0; i < limit; i++) {
        const candidate = pool.nth(i);
        const visible = await candidate.isVisible().catch(() => false);
        if (!visible) continue;
        if (!firstVisible) firstVisible = candidate;
        const probe = await candidate.evaluate(TARGET_PROBE_FN).catch(() => null);
        if (probe?.ok) {
          return { locator: candidate, targetLabel, recovered: false };
        }
      }
      if (firstVisible) {
        return { locator: firstVisible, targetLabel, recovered: false };
      }
    }
    if (firstAny) {
      return { locator: firstAny, targetLabel, recovered: false };
    }
    throw new Error(`找不到目标元素（${targetLabel}）：页面上已不存在，请重新 observe 或 snapshot。`);
  }
  let locator = locatorFor(current, args);
  if (await locator.count() > 0) {
    await assertRefIdentity(current, args, locator);
    return { locator, targetLabel, recovered: false };
  }
  // 多级自愈：React/Vue 重渲染清除了 data-pilot-ref 时，按稳定属性、语义和原坐标重定位。
  if (args.ref && current?.refFingerprints && current.refFingerprints[args.ref]) {
    const fp = current.refFingerprints[args.ref];
    const scope = frameScopeFor(current, args);
    const candidates = [];
    if (fp.id) candidates.push(scope.locator(`[id="${escapeAttrValue(fp.id)}"]`));
    if (fp.testId) candidates.push(scope.locator(`[data-testid="${escapeAttrValue(fp.testId)}"]`));
    if (fp.name) {
      const tagPrefix = fp.tag && /^[a-z][a-z0-9-]*$/i.test(fp.tag) ? fp.tag : '';
      const typeSuffix = fp.type && /^[a-z0-9_-]+$/i.test(fp.type) ? `[type="${escapeAttrValue(fp.type)}"]` : '';
      if (tagPrefix && typeSuffix) {
        candidates.push(scope.locator(`${tagPrefix}[name="${escapeAttrValue(fp.name)}"]${typeSuffix}`));
      }
      candidates.push(scope.locator(`${tagPrefix}[name="${escapeAttrValue(fp.name)}"]`));
    }
    if (fp.role && fp.label && typeof scope.getByRole === 'function') {
      candidates.push(scope.getByRole(fp.role, { name: fp.label, exact: true }));
    }
    if (fp.label && typeof scope.getByLabel === 'function') {
      candidates.push(scope.getByLabel(fp.label, { exact: true }));
    }
    if (fp.placeholder && typeof scope.getByPlaceholder === 'function') {
      candidates.push(scope.getByPlaceholder(fp.placeholder, { exact: true }));
    }
    if (fp.label && typeof scope.getByText === 'function') {
      candidates.push(scope.getByText(fp.label, { exact: true }));
    }
    for (const pool of candidates) {
      const picked = await pickHealedCandidate(pool, fp);
      if (picked) {
        await picked.evaluate((el, ref) => el.setAttribute('data-pilot-ref', ref), args.ref).catch(() => {});
        return { locator: picked, targetLabel, recovered: true, reanchor: { from: args.ref, score: 0.95, margin: 0.2 } };
      }
    }
    // 三模态确定性重锚定：融合 AX 角色 + 文本相似度 + 结构属性 + 几何 IoU，满足 Margin 门禁才重绑，歧义直接拒绝。
    {
      const chain = frameChainFor(current, args);
      const isCross = chain.length > 0 && /^x\d+$/.test(chain[0]);
      const evalTarget = isCross ? scope : pageOf(current);
      if (chain.length === 0 || isCross) {
        const scanned = typeof evalTarget.evaluate === 'function'
          ? await evalTarget.evaluate(reanchorScanInPage, {}).catch(() => null)
          : null;
        if (scanned && Array.isArray(scanned.candidates) && scanned.candidates.length > 0) {
          const decision = pickDeterministicReanchor(fp, scanned.candidates, { viewport: scanned.viewport });
          if (decision.match) {
            const stamped = await evalTarget.evaluate(reanchorScanInPage, {
              stampIndex: decision.match.index,
              ref: args.ref
            }).catch(() => false);
            if (stamped) {
              const refreshed = locatorFor(current, args);
              if (await refreshed.count().catch(() => 0) > 0) {
                return {
                  locator: refreshed,
                  targetLabel,
                  recovered: true,
                  reanchor: { from: args.ref, score: decision.score, margin: decision.margin }
                };
              }
            }
          } else if (decision.ambiguous) {
            const hints = (decision.top2 || []).map((c) => `${c.role || 'el'} "${c.label}" (${c.score})`).join(' vs ');
            throw new Error(`目标元素（${targetLabel}）已失效且存在多个高度相似候选（${hints}），已拒绝盲猜重锚定，请重新 observe 或传更精确的选择器。`);
          }
        }
      }
    }
    if (Number.isFinite(fp.cx) && Number.isFinite(fp.cy)) {
      const chain = frameChainFor(current, args);
      const isCross = chain.length > 0 && /^x\d+$/.test(chain[0]);
      const evalTarget = isCross ? scope : pageOf(current);
      if (typeof evalTarget.evaluate === 'function') {
        const stamped = await evalTarget.evaluate(COORDINATE_HEAL_FN, {
          px: fp.cx,
          py: fp.cy,
          ref: args.ref,
          expected: fp,
          pierceIframes: !isCross
        }).catch(() => false);
        if (stamped) {
          const refreshed = locatorFor(current, args);
          if (await refreshed.count().catch(() => 0) > 0) {
            return { locator: refreshed, targetLabel, recovered: true, reanchor: { from: args.ref, score: 0.82, margin: 0.12 } };
          }
        }
      }
    }
  }
  throw new Error(`找不到目标元素（${targetLabel}）：页面上已不存在，请重新 observe 或 snapshot。`);
}

/** 居中滚动、稳定布局并做穿透 Shadow DOM / 同源与跨源 iframe 的遮挡与命中点校验，避免点击偏移或误点悬浮头。 */
async function prepareTarget(current, args, kind, options = {}) {
  const page = pageOf(current);
  const chain = frameChainFor(current, args);
  const scrollIntoCenter = (el) => {
    if (typeof el.scrollIntoView === 'function') {
      el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
    }
  };
  let frameScope = page;
  let isCrossFrame = false;
  for (let i = 0; i < chain.length; i += 1) {
    const fid = chain[i];
    if (/^x\d+$/.test(fid)) {
      if (i !== 0) throw new Error(`跨源帧 ${fid} 只能作为顶层帧标识`);
      isCrossFrame = true;
      frameScope = resolveCrossFrame(current, fid);
      const frameEl = typeof frameScope.frameElement === 'function'
        ? await frameScope.frameElement().catch(() => null)
        : null;
      if (frameEl) {
        await frameEl.evaluate(scrollIntoCenter).catch(() => {});
      }
    } else if (/^f\d+$/.test(fid)) {
      await frameScope.locator(`iframe[data-pilot-frame="${fid}"]`).first().evaluate(scrollIntoCenter).catch(() => {});
      frameScope = frameScope.frameLocator(`iframe[data-pilot-frame="${fid}"]`).first();
    } else {
      throw new Error(`frame 格式不对：${fid}（应形如 f1、f1>f2 或 x1）`);
    }
  }
  const { locator, targetLabel, recovered, reanchor } = await resolveTargetLocator(current, args);
  if (chain.length === 0) {
    await wheelScrollTargetIntoView(page, locator, current).catch(async () => {
      await locator.evaluate(scrollIntoCenter).catch(() => {});
    });
  } else {
    await locator.evaluate(scrollIntoCenter).catch(() => {});
  }
  await page.evaluate(() => new Promise((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(resolve));
  })).catch(() => {});

  const box = await locator.boundingBox().catch(() => null);
  if (options.skipVisibility) {
    return { locator, page, box, hitPosition: null, x: null, y: null, label: args?.label || '', recovered: Boolean(recovered), reanchor: reanchor || null };
  }
  if (!box || box.width <= 0 || box.height <= 0) {
    throw new Error(`目标元素当前不可见或尺寸为 0（${targetLabel}），请检查是否折叠或先滚动/展开。`);
  }

  const probe = await locator.evaluate(TARGET_PROBE_FN).catch(() => null);

  if (options.requireHitTest && probe) {
    if (probe.offscreen) {
      throw new Error(`目标元素（${targetLabel}）滚出可视区域，无法精确命中。`);
    }
    if (probe.ok === false && probe.occludedBy) {
      throw new Error(`目标元素（${targetLabel}）当前被遮挡（遮挡层：${probe.occludedBy}），请先关闭弹窗/遮罩或滚动后再试。`);
    }
  }

  const targetX = probe?.ok ? Math.round(box.x + probe.relX) : Math.round(box.x + box.width / 2);
  const targetY = probe?.ok ? Math.round(box.y + probe.relY) : Math.round(box.y + box.height / 2);
  if (chain.length > 0 && !isCrossFrame && options.requireHitTest) {
    const topOccluded = await page.evaluate(TOP_OCCLUSION_FN, { px: targetX, py: targetY, topFrameId: chain[0] }).catch(() => null);
    if (topOccluded) {
      throw new Error(`iframe 目标元素（${targetLabel}）当前被主页面元素遮挡（遮挡层：${topOccluded}），请先关闭弹窗/遮罩后再试。`);
    }
  }

  const precomputed = {
    locator, page, box,
    x: targetX,
    y: targetY,
    hitPosition: probe?.ok ? { x: probe.relX, y: probe.relY } : null,
    label: args?.label ? String(args.label).slice(0, 48) : (probe?.label || ''),
    recovered: Boolean(recovered),
    reanchor: reanchor || null
  };
  await reportAction(current, kind, args, precomputed);
  return precomputed;
}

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
      externalPromise = null;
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

function normalizePointerCommand(args = {}) {
  const rawAction = String(args?.action || 'click').trim().toLowerCase();
  const action = ['move', 'wheel', 'contextmenu', 'dblclick', 'click'].includes(rawAction) ? rawAction : 'click';
  const rawButton = String(args?.button || '').trim().toLowerCase();
  const button = (action === 'contextmenu' || rawButton === 'right') ? 'right' : (rawButton === 'middle' ? 'middle' : 'left');
  const clickCount = action === 'dblclick' ? 2 : Math.max(1, Math.min(3, Math.round(Number(args?.clickCount) || 1)));
  return {
    action,
    button,
    clickCount,
    x: Math.round(Number(args?.x) || 0),
    y: Math.round(Number(args?.y) || 0),
    deltaX: Number(args?.deltaX) || 0,
    deltaY: Number(args?.deltaY) || 0
  };
}

// ---- DOM 几何布局审计 ----------------------------------------------------------------------
// 零外部依赖、零 DOM 写入的 O(N) 页面几何巡检（纯函数自包含，可直接传给 page.evaluate 与单测）。
function auditPageLayout(options = {}) {
  const maxNodes = Number.isFinite(options?.maxNodes) ? Math.max(10, Math.floor(options.maxNodes)) : 2500;
  const maxPerCategory = Number.isFinite(options?.maxPerCategory) ? Math.max(1, Math.floor(options.maxPerCategory)) : 5;
  const maxOverlapCandidates = 300;
  const maxPairChecks = 4000;

  const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'META', 'LINK', 'HEAD', 'TITLE', 'BASE']);
  const FORM_CONTROLS = new Set(['INPUT', 'TEXTAREA', 'SELECT', 'OPTION']);
  const INTERACTIVE_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'SUMMARY', 'LABEL']);
  const INTERACTIVE_ROLES = new Set(['button', 'link', 'checkbox', 'radio', 'tab', 'menuitem', 'switch',
    'textbox', 'combobox', 'slider', 'searchbox']);
  const FLOATING_ROLES = new Set(['dialog', 'alertdialog', 'menu', 'listbox', 'tooltip']);
  const MAIN_TAGS = new Set(['MAIN', 'ARTICLE']);
  const WHITE = { r: 255, g: 255, b: 255, a: 1 };
  const MEANINGFUL_TEXT_RE = /[A-Za-z0-9\u4e00-\u9fff]/;

  const docEl = document.documentElement;
  const body = document.body;
  const viewportW = docEl && Number.isFinite(docEl.clientWidth) && docEl.clientWidth > 0
    ? docEl.clientWidth : (Number(globalThis.innerWidth) || 0);
  const viewportH = docEl && Number.isFinite(docEl.clientHeight) && docEl.clientHeight > 0
    ? docEl.clientHeight : (Number(globalThis.innerHeight) || 0);
  const docScrollW = docEl && Number.isFinite(docEl.scrollWidth) ? docEl.scrollWidth : viewportW;
  const docScrollH = docEl && Number.isFinite(docEl.scrollHeight) ? docEl.scrollHeight : viewportH;
  const pageOverflowsX = viewportW > 0 && docScrollW > viewportW + 2;

  const clean = (value, max = 60) => {
    const text = String(value || '').replace(/\s+/g, ' ').trim();
    return text.length > max ? text.slice(0, max) + '…' : text;
  };
  const roundRect = (rect) => [Math.round(rect.left), Math.round(rect.top), Math.round(rect.width), Math.round(rect.height)];
  const readRect = (el) => {
    const r = el.getBoundingClientRect();
    const left = Number(r.left ?? r.x ?? 0);
    const top = Number(r.top ?? r.y ?? 0);
    const width = Number(r.width ?? 0);
    const height = Number(r.height ?? 0);
    const right = Number.isFinite(r.right) ? r.right : left + width;
    const bottom = Number.isFinite(r.bottom) ? r.bottom : top + height;
    return { left, top, right, bottom, width, height };
  };
  const describeTarget = (el) => {
    const tag = String(el.tagName || 'div').toLowerCase();
    const id = el.id ? `#${String(el.id).slice(0, 28)}` : '';
    const rawCls = typeof el.className === 'string' ? el.className : (el.className?.baseVal || '');
    const classes = rawCls.trim().split(/\s+/).filter(Boolean).slice(0, 2)
      .map((name) => `.${name.slice(0, 24)}`).join('');
    const ref = typeof el.getAttribute === 'function' ? el.getAttribute('data-pilot-ref') : null;
    const base = `${tag}${id}${classes}`;
    return (ref ? `${base} [ref=${ref}]` : base).slice(0, 96);
  };
  const directTextOf = (el) => {
    const nodes = el.childNodes;
    if (!nodes || !nodes.length) return '';
    let out = '';
    for (let i = 0; i < nodes.length; i++) {
      const child = nodes[i];
      if (child && child.nodeType === 3 && child.nodeValue) {
        const piece = child.nodeValue.trim();
        if (piece) {
          out = out ? `${out} ${piece}` : piece;
          if (out.length >= 100) break;
        }
      }
    }
    return out;
  };
  const parseRgba = (raw) => {
    if (!raw || typeof raw !== 'string') return null;
    const text = raw.trim().toLowerCase();
    if (text === 'transparent') return { r: 0, g: 0, b: 0, a: 0 };
    const match = text.match(/^rgba?\(\s*([0-9.]+)\s*[,\s]\s*([0-9.]+)\s*[,\s]\s*([0-9.]+)(?:\s*[,/]\s*([0-9.]+%?))?\s*\)$/);
    if (!match) return null;
    const r = Math.min(255, Math.max(0, Number(match[1])));
    const g = Math.min(255, Math.max(0, Number(match[2])));
    const b = Math.min(255, Math.max(0, Number(match[3])));
    let a = 1;
    if (match[4] !== undefined) {
      a = match[4].endsWith('%') ? Number(match[4].slice(0, -1)) / 100 : Number(match[4]);
    }
    if (!Number.isFinite(r) || !Number.isFinite(g) || !Number.isFinite(b) || !Number.isFinite(a)) return null;
    return { r, g, b, a: Math.min(1, Math.max(0, a)) };
  };
  const blendOver = (fg, bg) => {
    const a = fg.a + bg.a * (1 - fg.a);
    if (a <= 0) return { r: 0, g: 0, b: 0, a: 0 };
    return {
      r: (fg.r * fg.a + bg.r * bg.a * (1 - fg.a)) / a,
      g: (fg.g * fg.a + bg.g * bg.a * (1 - fg.a)) / a,
      b: (fg.b * fg.a + bg.b * bg.a * (1 - fg.a)) / a,
      a
    };
  };
  const luminance = ({ r, g, b }) => {
    const lin = (channel) => {
      const s = channel / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    };
    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
  };
  const contrastRatio = (fg, bg) => {
    const effectiveFg = fg.a < 1 ? blendOver(fg, bg) : fg;
    const l1 = luminance(effectiveFg);
    const l2 = luminance(bg);
    return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
  };
  const formatRgb = ({ r, g, b }) => `rgb(${Math.round(r)},${Math.round(g)},${Math.round(b)})`;
  const isSrOnly = (style, rect) => {
    const pos = style.position;
    if (pos !== 'absolute' && pos !== 'fixed') return false;
    const clipped = style.overflow === 'hidden' || style.overflow === 'clip'
      || ((style.overflowX === 'hidden' || style.overflowX === 'clip')
        && (style.overflowY === 'hidden' || style.overflowY === 'clip'));
    if (!clipped) return false;
    if (rect.width <= 2 && rect.height <= 2) return true;
    const clip = String(style.clip || '').replace(/\s+/g, '');
    const clipPath = String(style.clipPath || '').replace(/\s+/g, '');
    return clip === 'rect(0px,0px,0px,0px)' || clip === 'rect(0,0,0,0)' || clipPath.includes('inset(50%)');
  };
  const hasNegativeMargin = (style) => (parseFloat(style.marginTop) || 0) < -0.5
    || (parseFloat(style.marginRight) || 0) < -0.5
    || (parseFloat(style.marginBottom) || 0) < -0.5
    || (parseFloat(style.marginLeft) || 0) < -0.5;
  const lineClampOf = (style) => {
    const raw = style.webkitLineClamp || (typeof style.getPropertyValue === 'function' ? style.getPropertyValue('-webkit-line-clamp') : '');
    const parsed = Number(raw);
    return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
  };
  const styleProp = (style, prop) => String(style[prop] ?? '');
  const styleEffects = (style) => {
    const bgImg = styleProp(style, 'backgroundImage');
    const hasBgImg = Boolean(bgImg && bgImg !== 'none');
    const mix = styleProp(style, 'mixBlendMode');
    const hasMix = Boolean(mix && mix !== 'normal');
    const filter = styleProp(style, 'filter');
    const hasFilter = Boolean(filter && filter !== 'none');
    const backdrop = styleProp(style, 'backdropFilter') || styleProp(style, 'webkitBackdropFilter');
    const hasBackdrop = Boolean(backdrop && backdrop !== 'none');
    const op = style.opacity === '' || style.opacity === undefined ? 1 : Number(style.opacity);
    const hasSemiOpacity = Number.isFinite(op) && op < 0.99;
    return { hasBgImg, hasBackdrop, hasEffect: hasMix || hasFilter || hasSemiOpacity, opacity: op };
  };

  let rootBg = WHITE;
  let rootBgUncertain = false;
  let rootEffectUncertain = false;
  if (docEl) {
    const rootStyle = getComputedStyle(docEl);
    const eff = styleEffects(rootStyle);
    const parsed = parseRgba(rootStyle.backgroundColor);
    if (eff.hasEffect) rootEffectUncertain = true;
    if (eff.hasBgImg || eff.hasBackdrop) {
      rootBgUncertain = true;
    } else if (parsed === null && rootStyle.backgroundColor) {
      rootBgUncertain = true;
    } else if (parsed && parsed.a > 0) {
      rootBg = blendOver(parsed, rootBg);
    }
  }

  let scannedNodes = 0;
  let truncated = false;
  let timer = 0;
  const overflowCandidates = [];
  const clippedTexts = [];
  const overlapCandidates = [];
  const brokenImages = [];
  const zeroContainers = [];
  const lowContrasts = [];

  const visit = (el, parentEl, state) => {
    if (!el || el.nodeType === 3) return 0;
    if (scannedNodes >= maxNodes) {
      truncated = true;
      return 0;
    }
    const tag = String(el.tagName || '').toUpperCase();
    if (!tag || SKIP_TAGS.has(tag)) return 0;
    if (typeof el.hasAttribute === 'function') {
      if (el.hasAttribute('data-pilot-agent-overlay') || el.hasAttribute('data-pilot-som-overlay')
        || el.hasAttribute('hidden') || el.hasAttribute('inert')) return 0;
    }

    const style = getComputedStyle(el);
    if (!style || style.display === 'none') return 0;
    const eff = styleEffects(style);
    if (Number.isFinite(eff.opacity) && eff.opacity <= 0) return 0;

    scannedNodes++;
    const tin = ++timer;
    const rect = readRect(el);
    const srOnly = isSrOnly(style, rect);
    const visHidden = style.visibility === 'hidden' || style.visibility === 'collapse';
    const role = typeof el.getAttribute === 'function' ? String(el.getAttribute('role') || '').toLowerCase() : '';
    const ariaHidden = state.ariaHidden || (typeof el.getAttribute === 'function' && el.getAttribute('aria-hidden') === 'true');
    const inFloating = state.inFloating || style.position === 'fixed' || style.position === 'sticky'
      || FLOATING_ROLES.has(role) || (typeof el.getAttribute === 'function' && el.getAttribute('aria-modal') === 'true');
    const disabled = state.disabled || Boolean(el.disabled)
      || (typeof el.getAttribute === 'function' && el.getAttribute('aria-disabled') === 'true');

    // 合成当前节点有效背景，O(1) 沿 DFS 向下传递，避免向上回溯祖先链。
    let nextBg = state.bg;
    let nextBgUncertain = state.bgUncertain;
    const nextEffectUncertain = state.effectUncertain || eff.hasEffect;
    const parsedBg = parseRgba(style.backgroundColor);
    if (eff.hasBgImg || eff.hasBackdrop) {
      nextBgUncertain = true;
    } else if (parsedBg === null && style.backgroundColor) {
      nextBgUncertain = true;
    } else if (parsedBg && parsedBg.a >= 0.999) {
      nextBg = parsedBg;
      nextBgUncertain = false;
    } else if (parsedBg && parsedBg.a > 0) {
      nextBg = blendOver(parsedBg, state.bg);
    }

    const isVisible = !visHidden && !srOnly;
    const isInteractive = INTERACTIVE_TAGS.has(tag) || INTERACTIVE_ROLES.has(role)
      || (typeof el.hasAttribute === 'function' && el.hasAttribute('onclick'))
      || (Number(el.tabIndex) >= 0 && tag !== 'BODY' && tag !== 'HTML' && tag !== 'IFRAME');
    const directText = directTextOf(el);
    const children = el.children || [];

    // 1) 水平滚动溢出归因（忽略 position:fixed 与已被非 body/html 祖先水平裁切的子树）
    let selfOverflowPx = 0;
    if (pageOverflowsX && tag !== 'BODY' && tag !== 'HTML' && !srOnly && style.position !== 'fixed'
      && state.clipRight > viewportW + 2 && rect.width > 0 && rect.height > 0 && rect.right > viewportW + 2) {
      selfOverflowPx = Math.round(rect.right - viewportW);
    }

    // 2) 可见文本截断 / 溢出（排除刻意单行 ellipsis、多行 line-clamp 与可滚动容器）
    if (isVisible && !ariaHidden && tag !== 'BODY' && tag !== 'HTML' && !FORM_CONTROLS.has(tag)) {
      const leafText = directText || (children.length === 0 ? clean(el.textContent, 80) : '');
      if (leafText) {
        const ox = style.overflowX || style.overflow || 'visible';
        const oy = style.overflowY || style.overflow || 'visible';
        const hidesX = ox === 'hidden' || ox === 'clip';
        const hidesY = oy === 'hidden' || oy === 'clip';
        if (hidesX || hidesY) {
          const clientW = Number(el.clientWidth) || 0;
          const clientH = Number(el.clientHeight) || 0;
          if (clientW >= 12 && clientH >= 10) {
            const scrollW = Number(el.scrollWidth) || 0;
            const scrollH = Number(el.scrollHeight) || 0;
            const intentionalEllipsis = style.textOverflow === 'ellipsis'
              && (style.whiteSpace === 'nowrap' || style.whiteSpace === 'pre');
            const intentionalClamp = style.display === '-webkit-box' && lineClampOf(style) > 0;
            const clipX = hidesX && !intentionalEllipsis && scrollW > clientW + 3;
            const clipY = hidesY && !intentionalClamp && scrollH > clientH + 3;
            if (clipX || clipY) {
              clippedTexts.push({
                target: describeTarget(el),
                text: clean(leafText, 60),
                axis: clipX && clipY ? 'xy' : (clipX ? 'x' : 'y'),
                overflowPx: Math.round(Math.max(clipX ? scrollW - clientW : 0, clipY ? scrollH - clientH : 0)),
                scroll: [Math.round(scrollW), Math.round(scrollH)],
                client: [Math.round(clientW), Math.round(clientH)]
              });
            }
          }
        }
      }
    }

    // 3) 断链图片检测（排除 1x1/2x2 tracking pixel 与内联 SVG 占位，但不漏掉 0x0 断链图）
    if (tag === 'IMG' && isVisible && !ariaHidden) {
      const rawSrc = String(el.currentSrc || (typeof el.getAttribute === 'function' ? (el.getAttribute('src') || el.getAttribute('srcset')) : '') || '').trim();
      const trackingPixel = rect.width > 0 && rect.width <= 2 && rect.height > 0 && rect.height <= 2;
      if (el.complete === true && Number(el.naturalWidth) === 0 && rawSrc && !rawSrc.startsWith('data:image/svg+xml') && !trackingPixel) {
        brokenImages.push({
          target: describeTarget(el),
          src: rawSrc.slice(0, 200),
          rect: roundRect(rect)
        });
      }
    }

    // 4) 零尺寸可见主容器检测（仅检查语义主容器，排除 display:contents）
    const isMainContainer = MAIN_TAGS.has(tag) || role === 'main'
      || (typeof el.hasAttribute === 'function' && el.hasAttribute('data-testid'));
    if (isMainContainer && isVisible && !ariaHidden && style.display !== 'contents') {
      const hasContent = children.length > 0 || clean(el.textContent, 16).length > 0;
      if ((rect.width <= 0 || rect.height <= 0) && (tag === 'MAIN' || role === 'main' || hasContent)) {
        zeroContainers.push({
          target: describeTarget(el),
          rect: roundRect(rect)
        });
      }
    }

    // 5) 明显低对比度文本检测（不确定背景 / 禁用控件 / 装饰符直接跳过，宁缺毋滥）
    if (isVisible && !ariaHidden && !disabled && !FORM_CONTROLS.has(tag)
      && directText && MEANINGFUL_TEXT_RE.test(directText)
      && rect.width >= 4 && rect.height >= 4 && !nextBgUncertain && !nextEffectUncertain) {
      const fg = parseRgba(style.color);
      if (fg && fg.a > 0.01) {
        const ratio = contrastRatio(fg, nextBg);
        const fontSize = parseFloat(style.fontSize) || 16;
        const fwRaw = String(style.fontWeight || '400').toLowerCase();
        const fontWeight = fwRaw === 'bold' || fwRaw === 'bolder' ? 700 : (parseFloat(fwRaw) || 400);
        const isLarge = fontSize >= 24 || (fontSize >= 18.66 && fontWeight >= 700);
        const minRatio = isLarge ? 3.0 : 4.5;
        if (ratio < minRatio - 0.1) {
          lowContrasts.push({
            target: describeTarget(el),
            text: clean(directText, 50),
            ratio: Number(ratio.toFixed(2)),
            min: minRatio,
            fg: formatRgb(fg.a < 1 ? blendOver(fg, nextBg) : fg),
            bg: formatRgb(nextBg)
          });
        }
      }
    }

    // 6) 收集重叠候选（叶级交互控件 + 叶级文本/媒体块，排除浮动层与负 margin 刻意叠放）
    let overlapEntry = null;
    if (isVisible && !ariaHidden && !inFloating && tag !== 'BODY' && tag !== 'HTML'
      && style.pointerEvents !== 'none' && !hasNegativeMargin(style)
      && rect.width >= 8 && rect.height >= 8
      && !(viewportW > 0 && viewportH > 0 && rect.width >= viewportW * 0.92 && rect.height >= viewportH * 0.85)
      && overlapCandidates.length < maxOverlapCandidates) {
      const isLeafVisual = (isInteractive && children.length <= 3)
        || (children.length === 0 && (Boolean(directText) || tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS'));
      if (isLeafVisual) {
        overlapEntry = {
          tin,
          tout: 0,
          parentEl,
          target: describeTarget(el),
          rect,
          area: rect.width * rect.height,
          isInteractive
        };
        overlapCandidates.push(overlapEntry);
      }
    }

    // SVG 只检查自身，不钻入内部矢量节点。
    let maxDescendantOverflow = 0;
    if (tag !== 'SVG' && children.length > 0) {
      let nextClipRight = state.clipRight;
      if (tag !== 'BODY' && tag !== 'HTML') {
        const ox = style.overflowX || style.overflow || 'visible';
        if ((ox === 'hidden' || ox === 'clip' || ox === 'auto' || ox === 'scroll') && rect.width >= 0) {
          nextClipRight = Math.min(nextClipRight, rect.right);
        }
      }
      const childState = {
        clipRight: nextClipRight,
        bg: nextBg,
        bgUncertain: nextBgUncertain,
        effectUncertain: nextEffectUncertain,
        ariaHidden,
        inFloating,
        disabled
      };
      for (let i = 0; i < children.length; i++) {
        const childOverflow = visit(children[i], el, childState);
        if (childOverflow > maxDescendantOverflow) maxDescendantOverflow = childOverflow;
        if (truncated) break;
      }
    }

    const tout = ++timer;
    if (overlapEntry) overlapEntry.tout = tout;
    // O(N) 后序去重：仅当没有后代具有同等水平溢出时才上报当前节点，避免祖先链刷屏。
    if (selfOverflowPx > 0 && maxDescendantOverflow < selfOverflowPx - 2) {
      overflowCandidates.push({
        target: describeTarget(el),
        overflowPx: selfOverflowPx,
        rect: roundRect(rect)
      });
    }
    return Math.max(selfOverflowPx, maxDescendantOverflow);
  };

  if (body) {
    visit(body, docEl, {
      clipRight: Infinity,
      bg: rootBg,
      bgUncertain: rootBgUncertain,
      effectUncertain: rootEffectUncertain,
      ariaHidden: false,
      inFloating: false,
      disabled: false
    });
  }

  let horizontalOverflows = [];
  if (pageOverflowsX) {
    overflowCandidates.sort((a, b) => b.overflowPx - a.overflowPx);
    horizontalOverflows = overflowCandidates.slice(0, maxPerCategory);
    if (horizontalOverflows.length === 0) {
      horizontalOverflows.push({
        target: 'documentElement',
        overflowPx: Math.round(docScrollW - viewportW),
        rect: [0, 0, Math.round(docScrollW), Math.round(docScrollH)]
      });
    }
  }

  // Y 轴扫描线检测实质重叠（排除父子嵌套、贴边、小像素抖动；全局比对上限防最坏退化）。
  const overlaps = [];
  overlapCandidates.sort((a, b) => a.rect.top - b.rect.top);
  let pairChecks = 0;
  for (let i = 0; i < overlapCandidates.length && pairChecks < maxPairChecks; i++) {
    const a = overlapCandidates[i];
    for (let j = i + 1; j < overlapCandidates.length && pairChecks < maxPairChecks; j++) {
      const b = overlapCandidates[j];
      if (b.rect.top >= a.rect.bottom - 6) break;
      pairChecks++;
      if ((a.tin < b.tin && a.tout > b.tout) || (b.tin < a.tin && b.tout > a.tout)) continue;
      if (!a.isInteractive && !b.isInteractive && a.parentEl !== b.parentEl) continue;
      const ix = Math.min(a.rect.right, b.rect.right) - Math.max(a.rect.left, b.rect.left);
      if (ix <= 6) continue;
      const iy = Math.min(a.rect.bottom, b.rect.bottom) - Math.max(a.rect.top, b.rect.top);
      if (iy <= 6) continue;
      const overlapArea = ix * iy;
      const minArea = Math.min(a.area, b.area);
      const ratio = minArea > 0 ? overlapArea / minArea : 0;
      if (overlapArea >= 48 && ratio >= 0.15) {
        overlaps.push({
          a: a.target,
          b: b.target,
          overlapPx: [Math.round(ix), Math.round(iy)],
          ratio: Number(ratio.toFixed(2)),
          _area: overlapArea
        });
      }
    }
  }

  clippedTexts.sort((a, b) => b.overflowPx - a.overflowPx);
  overlaps.sort((a, b) => b._area - a._area);
  lowContrasts.sort((a, b) => a.ratio - b.ratio);

  return {
    scannedNodes,
    truncated,
    viewport: {
      width: Math.round(viewportW),
      height: Math.round(viewportH),
      scrollWidth: Math.round(docScrollW),
      scrollHeight: Math.round(docScrollH)
    },
    totals: {
      overflow: pageOverflowsX ? Math.max(overflowCandidates.length, 1) : 0,
      clippedText: clippedTexts.length,
      overlap: overlaps.length,
      brokenImages: brokenImages.length,
      zeroContainers: zeroContainers.length,
      lowContrast: lowContrasts.length
    },
    issues: {
      overflow: horizontalOverflows,
      clippedText: clippedTexts.slice(0, maxPerCategory).map(({ target, text, axis, scroll, client }) =>
        ({ target, text, axis, scroll, client })),
      overlap: overlaps.slice(0, maxPerCategory).map(({ a, b, overlapPx, ratio }) => ({ a, b, overlapPx, ratio })),
      brokenImages: brokenImages.slice(0, maxPerCategory),
      zeroContainers: zeroContainers.slice(0, maxPerCategory),
      lowContrast: lowContrasts.slice(0, maxPerCategory)
    }
  };
}

function collectRuntimeAudit(current, maxSamples = 3) {
  const consoleEntries = current?.console || [];
  const networkEntries = current?.network || [];
  const consoleErrorEntries = consoleEntries.filter((e) => e.type === 'error');
  const pageErrorEntries = consoleEntries.filter((e) => e.type === 'pageerror');
  const failedNetworkEntries = networkEntries.filter((e) => e.failure || (e.status && e.status >= 400));
  const clip = (text) => {
    const clean = sanitizeDiagnosticText(String(text || '').replace(/\s+/g, ' ').trim());
    return clean.length > 120 ? clean.slice(0, 120) + '…' : clean;
  };
  return {
    consoleErrorCount: consoleErrorEntries.length,
    pageErrorCount: pageErrorEntries.length,
    failedRequestCount: failedNetworkEntries.length,
    consoleErrors: consoleErrorEntries.slice(-maxSamples).map((e) => clip(e.text)),
    pageErrors: pageErrorEntries.slice(-maxSamples).map((e) => clip(e.text)),
    failedRequests: failedNetworkEntries.slice(-maxSamples).map((e) =>
      clip(`${e.status || e.failure || 'ERR'} ${e.method || 'GET'} ${sanitizeDiagnosticUrl(e.url || '')}`))
  };
}

function summarizeLayoutAudit(rawAudit, runtime = {}) {
  const totals = rawAudit?.totals || {};
  const rawIssues = rawAudit?.issues || {};
  const counts = {
    overflow: Number(totals.overflow) || 0,
    clippedText: Number(totals.clippedText) || 0,
    overlap: Number(totals.overlap) || 0,
    brokenImages: Number(totals.brokenImages) || 0,
    zeroContainers: Number(totals.zeroContainers) || 0,
    lowContrast: Number(totals.lowContrast) || 0,
    consoleErrors: Number(runtime.consoleErrorCount) || 0,
    pageErrors: Number(runtime.pageErrorCount) || 0,
    failedRequests: Number(runtime.failedRequestCount) || 0
  };
  const pass = Object.values(counts).every((value) => value === 0);
  const issues = {};
  if (rawIssues.overflow?.length) issues.overflow = rawIssues.overflow;
  if (rawIssues.clippedText?.length) {
    issues.clippedText = rawIssues.clippedText.map((item) => ({ ...item, text: sanitizeDiagnosticText(item.text || '') }));
  }
  if (rawIssues.overlap?.length) issues.overlap = rawIssues.overlap;
  if (rawIssues.brokenImages?.length) {
    issues.brokenImages = rawIssues.brokenImages.map((item) => ({
      ...item,
      src: sanitizeDiagnosticUrl(item.src || '').slice(0, 160)
    }));
  }
  if (rawIssues.zeroContainers?.length) issues.zeroContainers = rawIssues.zeroContainers;
  if (rawIssues.lowContrast?.length) {
    issues.lowContrast = rawIssues.lowContrast.map((item) => ({ ...item, text: sanitizeDiagnosticText(item.text || '') }));
  }
  const runtimeIssues = {};
  if (runtime.consoleErrors?.length) runtimeIssues.consoleErrors = runtime.consoleErrors;
  if (runtime.pageErrors?.length) runtimeIssues.pageErrors = runtime.pageErrors;
  if (runtime.failedRequests?.length) runtimeIssues.failedRequests = runtime.failedRequests;
  if (Object.keys(runtimeIssues).length > 0) issues.runtime = runtimeIssues;

  const summary = `pass=${pass} | overflow=${counts.overflow}, clippedText=${counts.clippedText}, overlap=${counts.overlap}, `
    + `brokenImages=${counts.brokenImages}, zeroContainers=${counts.zeroContainers}, lowContrast=${counts.lowContrast} | `
    + `runtime: consoleErr=${counts.consoleErrors}, pageErr=${counts.pageErrors}, failedNet=${counts.failedRequests}`;

  return {
    summary,
    layoutAudit: {
      pass,
      scannedNodes: Number(rawAudit?.scannedNodes) || 0,
      truncated: Boolean(rawAudit?.truncated),
      counts,
      issues
    }
  };
}

// ---- DOM 快照 & Set-of-Marks 视觉感知 ------------------------------------------------------
// 在页面里执行：给可交互元素打上 data-pilot-ref，做轻量遮挡与模态检测，记录视口坐标/指纹/稳定 diff 键，并输出视口优先的高密度大纲。
const SNAPSHOT_SCRIPT = `(limits = {}) => {
  if (limits.skipIfTokenMatches && limits.snapToken && document.documentElement
    && typeof document.documentElement.getAttribute === 'function'
    && document.documentElement.getAttribute('data-pilot-snap-token') === String(limits.snapToken)) {
    return { skipped: true };
  }
  const INTERACTIVE_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'SUMMARY', 'DETAILS', 'OPTION']);
  const INTERACTIVE_ROLES = new Set(['button', 'link', 'checkbox', 'radio', 'tab', 'menuitem', 'switch',
    'textbox', 'combobox', 'option', 'slider', 'searchbox', 'menuitemcheckbox', 'menuitemradio', 'treeitem',
    'listbox', 'spinbutton', 'gridcell', 'row']);
  const SKIP = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'META', 'LINK', 'HEAD', 'PATH']);
  const WRAPPER_TAGS = new Set(['BODY', 'HTML', 'MAIN', 'SECTION', 'ARTICLE', 'FORM', 'UL', 'OL',
    'TABLE', 'TBODY', 'TR', 'HEADER', 'FOOTER', 'NAV', 'ASIDE', 'IFRAME', 'LABEL']);
  const LEAF_INTERACTIVE_ROLES = new Set(['button', 'link', 'tab', 'menuitem', 'option', 'switch', 'checkbox', 'radio', 'menuitemcheckbox', 'menuitemradio']);
  const INTERACTIVE_HOST = 'button,a,label,[role="button"],[role="checkbox"],[role="switch"],[role="radio"],[role="tab"],[role="menuitem"],[role="option"],[role="combobox"],[role="listbox"],[role="spinbutton"],[role="gridcell"],[role="row"]';
  const SENSITIVE_FIELD_RE = new RegExp(${JSON.stringify(SENSITIVE_FIELD_PATTERN_SOURCE)}, 'i');
  ${CLEAR_REFS_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  const docEl = document.documentElement;
  if (limits.snapToken && docEl && typeof docEl.setAttribute === 'function') {
    docEl.setAttribute('data-pilot-snap-token', String(limits.snapToken));
  }
  const vpW = (docEl && Number(docEl.clientWidth) > 0 ? Number(docEl.clientWidth) : Number(globalThis.innerWidth)) || 1280;
  const vpH = (docEl && Number(docEl.clientHeight) > 0 ? Number(docEl.clientHeight) : Number(globalThis.innerHeight)) || 800;
  const scrollX = Math.round(Number(globalThis.scrollX ?? docEl?.scrollLeft ?? 0) || 0);
  const scrollY = Math.round(Number(globalThis.scrollY ?? docEl?.scrollTop ?? 0) || 0);
  const scrollW = Math.round(Number(docEl?.scrollWidth ?? vpW) || vpW);
  const scrollH = Math.round(Number(docEl?.scrollHeight ?? vpH) || vpH);
  const maxScrollY = Math.max(0, scrollH - vpH);
  const scrollPercent = maxScrollY > 0 ? Math.min(100, Math.round((scrollY / maxScrollY) * 100)) : 100;

  const startCounter = Number.isFinite(Number(limits.startCounter)) ? Math.max(0, Math.floor(Number(limits.startCounter))) : 0;
  const baseFrameChain = limits.frameId ? [String(limits.frameId)] : [];
  let counter = startCounter;
  let frameCounter = 0;
  const refFrames = {};
  const refFingerprints = {};
  const marks = [];
  const items = [];
  const itemKeyCounts = new Map();
  const modals = [];
  let inViewInteractive = 0;
  let occludedInteractive = 0;
  let offscreenInteractive = 0;
  let nodes = 0;
  let chars = 0;
  let truncated = false;
  const lines = [];
  const inOverlay = (el) => typeof el.closest === 'function'
    ? Boolean(el.closest('[data-pilot-agent-overlay]') || el.closest('[data-pilot-som-overlay]'))
    : (el.hasAttribute('data-pilot-agent-overlay') || el.hasAttribute('data-pilot-som-overlay'));
  const styleOf = (el) => {
    const win = (el.ownerDocument && el.ownerDocument.defaultView) || globalThis;
    return win && typeof win.getComputedStyle === 'function' ? win.getComputedStyle(el) : getComputedStyle(el);
  };
  // tree：整棵子树都不画。self：自己没有盒子，但子孙可能是固定定位或撑满视口，必须继续往下走。
  const concealment = (el) => {
    if (el.hasAttribute('hidden')) return 'tree';
    const style = styleOf(el);
    if (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0) return 'tree';
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 && rect.height <= 0 && el.tagName !== 'INPUT') return 'self';
    return '';
  };
  const clean = (value, max = 120) => {
    const text = String(value || '').replace(/\\s+/g, ' ').trim();
    return text.length > max ? text.slice(0, max) + '…' : text;
  };
  const isModalElement = (el) => {
    if (!el || typeof el.getAttribute !== 'function') return false;
    const r = (el.getAttribute('role') || '').toLowerCase();
    return el.getAttribute('aria-modal') === 'true'
      || (String(el.tagName || '').toUpperCase() === 'DIALOG' && el.hasAttribute('open'))
      || r === 'dialog'
      || r === 'alertdialog';
  };
  const modalLabelOf = (el) => {
    const aria = el.getAttribute('aria-label');
    if (aria) return clean(aria, 60);
    const labelled = el.getAttribute('aria-labelledby');
    if (labelled) {
      const ownerDoc = el.ownerDocument || document;
      const key = labelled.split(' ')[0];
      const target = ownerDoc && typeof ownerDoc.getElementById === 'function' ? ownerDoc.getElementById(key) : null;
      if (target) return clean(target.textContent, 60);
    }
    if (typeof el.querySelector === 'function') {
      const heading = el.querySelector('h1,h2,h3,h4,[role="heading"]');
      if (heading && heading.textContent) return clean(heading.textContent, 60);
    }
    const text = clean(el.innerText || el.textContent, 48);
    return text || 'dialog';
  };
  const containsDeep = (container, node) => {
    let cur = node;
    while (cur) {
      if (cur === container) return true;
      cur = cur.parentNode || cur.host || null;
    }
    return false;
  };
  const hitBelongs = (target, hit, targetRect, activeModal) => {
    if (!hit) return false;
    if (containsDeep(target, hit)) return true;
    if (activeModal && (hit === activeModal || (containsDeep(activeModal, hit) && containsDeep(hit, target)))) return true;
    if (target.labels && Array.from(target.labels).some((lbl) => containsDeep(lbl, hit))) return true;
    const elHost = typeof target.closest === 'function' ? target.closest(INTERACTIVE_HOST) : null;
    const hitHost = typeof hit.closest === 'function' ? hit.closest(INTERACTIVE_HOST) : null;
    if (elHost && hitHost && elHost === hitHost) return true;
    if (target.tagName === 'INPUT' && (target.type === 'checkbox' || target.type === 'radio') && target.parentElement && containsDeep(target.parentElement, hit)) {
      const hitRect = typeof hit.getBoundingClientRect === 'function' ? hit.getBoundingClientRect() : null;
      if (hitRect && hitRect.width <= Math.max(targetRect.width * 4, 96) && hitRect.height <= Math.max(targetRect.height * 4, 64)) return true;
    }
    return false;
  };
  const isElementOccluded = (el, rect, visLeft, visTop, visRight, visBottom, activeModal) => {
    if (typeof document.elementFromPoint !== 'function') return false;
    const visW = visRight - visLeft;
    const visH = visBottom - visTop;
    if (visW < 4 || visH < 4) return false;
    const cx = visLeft + visW / 2;
    const cy = visTop + visH / 2;
    const insetX = Math.min(4, Math.max(1, visW * 0.2));
    const insetY = Math.min(4, Math.max(1, visH * 0.2));
    const probePoints = [
      [cx, cy],
      [visLeft + insetX, cy],
      [visRight - insetX, cy],
      [cx, visTop + insetY],
      [cx, visBottom - insetY]
    ];
    let sawHit = false;
    for (let i = 0; i < probePoints.length; i += 1) {
      const [px, py] = probePoints[i];
      const hit = deepElementFromPoint(document, px, py, true);
      if (!hit) continue;
      sawHit = true;
      if (hitBelongs(el, hit, rect, activeModal)) return false;
    }
    return sawHit;
  };
  const labelOf = (el) => {
    const aria = el.getAttribute('aria-label');
    if (aria) return clean(aria);
    const labelled = el.getAttribute('aria-labelledby');
    if (labelled) {
      const rootNode = typeof el.getRootNode === 'function' ? el.getRootNode() : (el.ownerDocument || document);
      const ownerDoc = el.ownerDocument || document;
      const key = labelled.split(' ')[0];
      const target = (rootNode && typeof rootNode.getElementById === 'function' ? rootNode.getElementById(key) : null)
        || (ownerDoc && typeof ownerDoc.getElementById === 'function' ? ownerDoc.getElementById(key) : null);
      if (target) return clean(target.textContent);
    }
    if (el.labels && el.labels.length) return clean(el.labels[0].textContent);
    const titleAttr = el.getAttribute('title') || el.getAttribute('data-tooltip') || el.getAttribute('data-original-title');
    if (titleAttr) return clean(titleAttr);
    if (el.tagName === 'INPUT' && ['button', 'submit', 'reset'].includes(el.type)) return clean(el.value);
    if (el.tagName === 'IMG') return clean(el.alt);
    const text = clean(el.textContent);
    if (text) return text;
    if (typeof el.querySelector === 'function') {
      const svgTitle = el.querySelector('svg title');
      if (svgTitle && svgTitle.textContent) return clean(svgTitle.textContent);
      const nestedAria = el.querySelector('[aria-label]');
      if (nestedAria && nestedAria.getAttribute('aria-label')) return clean(nestedAria.getAttribute('aria-label'));
      const nestedImg = el.querySelector('img[alt]');
      if (nestedImg && nestedImg.alt) return clean(nestedImg.alt);
      const nestedIcon = el.querySelector('[data-icon]');
      if (nestedIcon && nestedIcon.getAttribute('data-icon')) return clean(nestedIcon.getAttribute('data-icon'), 60);
    }
    const ownIcon = el.getAttribute('data-icon');
    if (ownIcon) return clean(ownIcon, 60);
    if (el.placeholder) return clean(el.placeholder);
    const testId = el.getAttribute('data-testid');
    if (testId) return clean(testId, 60);
    return '';
  };
  const nativeInteractive = (el) => INTERACTIVE_TAGS.has(el.tagName)
    || INTERACTIVE_ROLES.has((el.getAttribute('role') || '').toLowerCase())
    || el.hasAttribute('onclick') || (el.isContentEditable && el.getAttribute('contenteditable') !== 'inherit')
    || (el.tabIndex >= 0 && !['BODY', 'HTML', 'IFRAME'].includes(el.tagName));
  const hasInteractiveDescendant = (el, depthLeft) => {
    if (!el || depthLeft <= 0) return false;
    const kids = el.children || [];
    for (let i = 0; i < kids.length; i++) {
      const child = kids[i];
      if (!child) continue;
      if (nativeInteractive(child)) return true;
      if (hasInteractiveDescendant(child, depthLeft - 1)) return true;
    }
    return false;
  };
  const hasVisualChild = (el) => {
    const tagUpper = String(el.tagName || '').toUpperCase();
    if (tagUpper === 'SVG' || tagUpper === 'I') return true;
    if (typeof el.className === 'string' && /\\bicon|anticon|el-icon|lucide/i.test(el.className)) return true;
    if (el.getAttribute('data-icon')) return true;
    if (typeof el.querySelector === 'function') {
      return Boolean(el.querySelector('svg, img, canvas, i[class*="icon" i], span[class*="icon" i], [data-icon]'));
    }
    const kids = el.children || [];
    for (let i = 0; i < kids.length; i++) {
      const t = String(kids[i]?.tagName || '').toUpperCase();
      if (t === 'SVG' || t === 'IMG' || t === 'CANVAS' || t === 'I') return true;
    }
    return false;
  };
  const pointerClickable = (el, rect, hasInteractiveAncestor) => {
    if (hasInteractiveAncestor || WRAPPER_TAGS.has(el.tagName)) return false;
    const style = styleOf(el);
    if (style.cursor !== 'pointer') return false;
    if (rect.width < 8 || rect.height < 8 || rect.width > vpW * 0.92 || rect.height > vpH * 0.65) return false;
    const kids = el.children || [];
    if (kids.length > 6 || hasInteractiveDescendant(el, 2)) return false;
    return Boolean(labelOf(el)) || hasVisualChild(el);
  };
  const sensitiveField = (el) => el.hasAttribute('data-sensitive') || el.type === 'hidden'
    || SENSITIVE_FIELD_RE.test([el.type, el.autocomplete, el.name, el.id].join(' '));
  const attrs = (el) => {
    const out = [];
    const tag = el.tagName.toLowerCase();
    if (tag === 'a' && el.getAttribute('href')) out.push('href=' + clean(el.getAttribute('href'), 80));
    if (tag === 'input') {
      out.push('type=' + (el.type || 'text'));
      if (el.type === 'checkbox' || el.type === 'radio') out.push(el.checked ? 'checked' : 'unchecked');
      else if (el.type === 'file') out.push('files=' + (el.files ? el.files.length : 0));
      else if (sensitiveField(el) && el.value) out.push('value=[已遮挡]');
      else if (el.value) out.push('value=' + JSON.stringify(clean(el.value, 60)));
      if (el.placeholder) out.push('placeholder=' + JSON.stringify(clean(el.placeholder, 60)));
      if (el.accept) out.push('accept=' + clean(el.accept, 40));
      if (el.multiple) out.push('multiple');
    } else if (tag === 'textarea') {
      if (sensitiveField(el) && el.value) out.push('value=[已遮挡]');
      else if (el.value) out.push('value=' + JSON.stringify(clean(el.value, 60)));
      if (el.placeholder) out.push('placeholder=' + JSON.stringify(clean(el.placeholder, 60)));
    } else if (tag === 'select') {
      const chosen = el.selectedOptions && el.selectedOptions[0];
      if (chosen) out.push('selected=' + JSON.stringify(clean(chosen.textContent, 40)));
      out.push('options=' + JSON.stringify(Array.from(el.options).slice(0, 12).map((o) => clean(o.textContent, 30))));
    } else if (el.isContentEditable) {
      const preview = clean(el.textContent, 60);
      if (preview) out.push('value=' + JSON.stringify(preview));
      const ph = el.getAttribute('placeholder') || el.getAttribute('data-placeholder') || el.getAttribute('aria-placeholder');
      if (ph) out.push('placeholder=' + JSON.stringify(clean(ph, 60)));
    }
    if (el.disabled) out.push('disabled');
    if (el.readOnly || el.getAttribute('aria-readonly') === 'true') out.push('readonly');
    if (el.required || el.getAttribute('aria-required') === 'true') out.push('required');
    if (el.getAttribute('aria-checked')) out.push('aria-checked=' + el.getAttribute('aria-checked'));
    if (el.getAttribute('aria-invalid') === 'true') out.push('invalid');
    if (el.getAttribute('aria-expanded')) out.push('expanded=' + el.getAttribute('aria-expanded'));
    if (el.getAttribute('aria-pressed')) out.push('pressed=' + el.getAttribute('aria-pressed'));
    if (el.getAttribute('aria-selected')) out.push('selected=' + el.getAttribute('aria-selected'));
    if (el.id) out.push('id=' + clean(el.id, 40));
    return out;
  };
  const push = (depth, text) => {
    if (truncated) return;
    if (nodes >= limits.nodes || chars + text.length > limits.chars) {
      truncated = true;
      lines.push('… 快照已截断，可用 selector / targetText 精确操作或先 scroll 到目标区域');
      return;
    }
    nodes += 1;
    chars += text.length + 1;
    lines.push('  '.repeat(Math.min(depth, 12)) + text);
  };
  const categoryOf = (tag, role, isPointer) => {
    if (tag === 'input' || tag === 'textarea' || tag === 'select' || role === 'textbox' || role === 'combobox'
      || role === 'searchbox' || role === 'checkbox' || role === 'switch' || role === 'spinbutton') return 'input';
    if (isPointer) return 'pointer';
    return 'action';
  };
  const recordItem = (tag, role, isPointer, name, el, frameChain, rawLine) => {
    const frameKey = frameChain.join('>');
    const baseKey = [
      role || (isPointer ? 'clickable' : ''),
      tag,
      name,
      el.id ? String(el.id) : '',
      el.getAttribute('name') || (el.name ? String(el.name) : ''),
      el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || ''),
      frameKey
    ].join('|');
    const seenCount = (itemKeyCounts.get(baseKey) || 0) + 1;
    itemKeyCounts.set(baseKey, seenCount);
    const key = seenCount === 1 ? baseKey : baseKey + '#' + seenCount;
    const comparable = rawLine.replace(/ \\[ref=e\\d+\\]/, '').replace(/ @\\(-?\\d+,-?\\d+\\)/, '');
    items.push({ key, line: rawLine, comparable });
  };
  const hideOverlaysForHitTest = () => {
    if (typeof document.elementFromPoint !== 'function') return () => {};
    const raw = typeof document.querySelectorAll === 'function'
      ? Array.from(document.querySelectorAll('[data-pilot-agent-overlay], [data-pilot-som-overlay]'))
      : [];
    const overlays = raw.filter((node) => node && typeof node.hasAttribute === 'function'
      && (node.hasAttribute('data-pilot-agent-overlay') || node.hasAttribute('data-pilot-som-overlay')));
    const saved = overlays.map((node) => [node, node.style?.visibility, node.style?.pointerEvents]);
    for (const node of overlays) {
      if (node.style) {
        node.style.visibility = 'hidden';
        node.style.pointerEvents = 'none';
      }
    }
    return () => {
      for (const [node, prevVis, prevPtr] of saved) {
        if (node.style) {
          node.style.visibility = prevVis;
          node.style.pointerEvents = prevPtr;
        }
      }
    };
  };
  const walk = (el, depth, frameChain = [], frameOffset = { x: 0, y: 0 }, hasInteractiveAncestor = false, clip = null, activeModal = null) => {
    if (!el || truncated || SKIP.has(el.tagName.toUpperCase())) return;
    if (inOverlay(el)) return;
    const hide = concealment(el);
    if (hide === 'tree') return;
    const tag = el.tagName.toLowerCase();
    const role = (el.getAttribute('role') || '').toLowerCase();
    const rect = el.getBoundingClientRect();
    const hasCoords = Number.isFinite(rect.left) && Number.isFinite(rect.top) && rect.width > 0 && rect.height > 0;
    const gx = hasCoords ? rect.left + frameOffset.x : 0;
    const gy = hasCoords ? rect.top + frameOffset.y : 0;
    let nextModal = activeModal;
    if (hide !== 'self' && isModalElement(el) && rect.width > 0 && rect.height > 0) {
      const modalVisible = !hasCoords || (gx < vpW && gy < vpH && gx + rect.width > 0 && gy + rect.height > 0);
      if (modalVisible) {
        nextModal = el;
        const mLabel = modalLabelOf(el);
        if (mLabel && !modals.includes(mLabel)) modals.push(mLabel);
      }
    }
    let nextClip = clip;
    if (hasCoords && tag !== 'body' && tag !== 'html') {
      const st = styleOf(el);
      const ox = st.overflowX || st.overflow || '';
      const oy = st.overflowY || st.overflow || '';
      const clipsX = ox === 'hidden' || ox === 'clip' || ox === 'auto' || ox === 'scroll';
      const clipsY = oy === 'hidden' || oy === 'clip' || oy === 'auto' || oy === 'scroll';
      if (clipsX || clipsY) {
        const cur = clip || { left: -Infinity, top: -Infinity, right: Infinity, bottom: Infinity };
        nextClip = {
          left: clipsX ? Math.max(cur.left, gx) : cur.left,
          top: clipsY ? Math.max(cur.top, gy) : cur.top,
          right: clipsX ? Math.min(cur.right, gx + rect.width) : cur.right,
          bottom: clipsY ? Math.min(cur.bottom, gy + rect.height) : cur.bottom
        };
      }
    }
    if (tag === 'iframe') {
      if (el.hasAttribute('data-sensitive')) {
        push(depth, '- iframe（敏感内容已隐藏）');
        return;
      }
      let childDoc = null;
      try { childDoc = el.contentDocument || null; } catch { childDoc = null; }
      if (childDoc && childDoc.body) {
        if (limits.snapToken && childDoc.documentElement && typeof childDoc.documentElement.setAttribute === 'function') {
          childDoc.documentElement.setAttribute('data-pilot-snap-token', String(limits.snapToken));
        }
        frameCounter += 1;
        const fid = 'f' + frameCounter;
        el.setAttribute('data-pilot-frame', fid);
        const frameLabel = el.getAttribute('title') || el.getAttribute('name') || clean(el.getAttribute('src'), 60);
        push(depth, '- iframe' + (frameLabel ? ' ' + JSON.stringify(frameLabel) : '') + ' [frame=' + fid + ']');
        const nextOffset = {
          x: frameOffset.x + (Number.isFinite(rect.left) ? rect.left : 0),
          y: frameOffset.y + (Number.isFinite(rect.top) ? rect.top : 0)
        };
        const iframeClip = hasCoords ? {
          left: Math.max(clip ? clip.left : 0, gx),
          top: Math.max(clip ? clip.top : 0, gy),
          right: Math.min(clip ? clip.right : vpW, gx + rect.width),
          bottom: Math.min(clip ? clip.bottom : vpH, gy + rect.height)
        } : clip;
        walk(childDoc.body, depth + 1, [...frameChain, fid], nextOffset, false, iframeClip, nextModal);
      } else {
        const blockedTitle = el.getAttribute('title');
        push(depth, '- iframe（跨域或未加载，内容不在快照内）' + (blockedTitle ? ' ' + JSON.stringify(clean(blockedTitle)) : ''));
      }
      return;
    }
    const isNative = hide !== 'self' && nativeInteractive(el);
    const isPointer = !isNative && hide !== 'self' && pointerClickable(el, rect, hasInteractiveAncestor);
    if (tag === 'svg' && !isNative && !isPointer) return;
    if (isNative || isPointer) {
      let visLeft = gx;
      let visTop = gy;
      let visRight = gx + rect.width;
      let visBottom = gy + rect.height;
      if (hasCoords) {
        visLeft = Math.max(0, clip ? Math.max(clip.left, visLeft) : visLeft);
        visTop = Math.max(0, clip ? Math.max(clip.top, visTop) : visTop);
        visRight = Math.min(vpW, clip ? Math.min(clip.right, visRight) : visRight);
        visBottom = Math.min(vpH, clip ? Math.min(clip.bottom, visBottom) : visBottom);
      }
      const visW = visRight - visLeft;
      const visH = visBottom - visTop;
      const inView = hasCoords ? (visW >= 4 && visH >= 4) : true;
      const occluded = Boolean(hasCoords && inView && isElementOccluded(el, rect, visLeft, visTop, visRight, visBottom, nextModal));
      if (inView && !occluded) inViewInteractive += 1;
      else if (inView && occluded) occludedInteractive += 1;
      else offscreenInteractive += 1;

      counter += 1;
      const ref = 'e' + counter;
      el.setAttribute('data-pilot-ref', ref);
      if (frameChain.length) refFrames[ref] = frameChain.slice();
      const name = labelOf(el);
      const kind = role || (isPointer ? 'clickable' : tag);
      const cx = hasCoords ? Math.round(visLeft + visW / 2) : null;
      const cy = hasCoords ? Math.round(visTop + visH / 2) : null;
      refFingerprints[ref] = {
        tag,
        role: role || (tag === 'button' ? 'button' : tag === 'a' ? 'link' : ''),
        label: name,
        id: el.id ? String(el.id) : '',
        testId: el.getAttribute('data-testid') || '',
        name: el.getAttribute('name') || (el.name ? String(el.name) : ''),
        type: el.type ? String(el.type).toLowerCase() : (el.getAttribute('type') || '').toLowerCase(),
        placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || ''),
        cx,
        cy
      };
      if (hasCoords && inView && !occluded && marks.length < 80) {
        marks.push({
          ref,
          kind,
          label: name.slice(0, 32),
          category: categoryOf(tag, role, isPointer),
          x: Math.round(visLeft),
          y: Math.round(visTop),
          width: Math.round(visW),
          height: Math.round(visH),
          cx,
          cy
        });
      }
      if (!limits.viewportOnly || inView) {
        const coordHint = hasCoords
          ? (inView ? ' @(' + cx + ',' + cy + ')' : ' [offscreen]')
          : '';
        const occludedHint = occluded ? ' [occluded]' : '';
        const attrList = attrs(el);
        const rawLine = '- ' + kind + (name ? ' ' + JSON.stringify(name) : '') + ' [ref=' + ref + ']' + coordHint
          + occludedHint + (attrList.length ? ' ' + attrList.join(' ') : '');
        push(depth, rawLine);
        recordItem(tag, role, isPointer, name, el, frameChain, rawLine);
      }
      if (tag === 'select' || tag === 'option' || tag === 'textarea' || tag === 'input' || tag === 'svg') return;
      const isLeafControl = isPointer || tag === 'button' || tag === 'a'
        || LEAF_INTERACTIVE_ROLES.has(role) || el.hasAttribute('onclick');
      const hasShadow = Boolean(el.shadowRoot && el.shadowRoot.children && el.shadowRoot.children.length);
      if (isLeafControl && !hasShadow && !hasInteractiveDescendant(el, 3)) return;
      if (hasShadow) {
        for (const child of el.shadowRoot.children) walk(child, depth + 1, frameChain, frameOffset, true, nextClip, nextModal);
      }
      for (const child of el.children) walk(child, depth + 1, frameChain, frameOffset, true, nextClip, nextModal);
      return;
    }
    if (tag === 'img') {
      if (!limits.viewportOnly || !Number.isFinite(rect.top) || (rect.top + frameOffset.y < vpH && rect.top + frameOffset.y + rect.height > 0)) {
        push(depth, '- img ' + JSON.stringify(clean(el.alt || el.getAttribute('src'), 80)));
      }
      return;
    }
    if (tag === 'canvas' || tag === 'video' || tag === 'audio') {
      const boxHint = hasCoords ? ' @(' + Math.round(gx) + ',' + Math.round(gy) + ' ' + Math.round(rect.width) + 'x' + Math.round(rect.height) + ')' : '';
      push(depth, '- ' + tag + boxHint);
      return;
    }
    const heading = /^h[1-6]$/.test(tag);
    let own = '';
    for (const node of el.childNodes) {
      if (node.nodeType === 3) own += ' ' + node.textContent;
    }
    own = clean(own, 200);
    const inViewText = !limits.viewportOnly || !Number.isFinite(rect.top) || (rect.top + frameOffset.y < vpH && rect.top + frameOffset.y + rect.height > 0);
    if (heading && inViewText) {
      push(depth, '- ' + tag + ' ' + JSON.stringify(clean(el.textContent, 160)));
    } else if (own && inViewText) {
      push(depth, '- text ' + JSON.stringify(own));
    }
    const nestedDepth = (own || heading || ['UL', 'OL', 'TABLE', 'FORM', 'NAV', 'MAIN', 'SECTION', 'ASIDE', 'DIALOG'].includes(el.tagName)) ? depth + 1 : depth;
    if (el.shadowRoot && el.shadowRoot.children) {
      for (const child of el.shadowRoot.children) walk(child, nestedDepth, frameChain, frameOffset, hasInteractiveAncestor, nextClip, nextModal);
    }
    for (const child of el.children) walk(child, nestedDepth, frameChain, frameOffset, hasInteractiveAncestor, nextClip, nextModal);
  };
  const restoreOverlays = hideOverlaysForHitTest();
  try {
    walk(document.body, 0, baseFrameChain, { x: 0, y: 0 }, false, null, null);
  } finally {
    restoreOverlays();
  }
  if (counter === startCounter && !limits.frameId && document.body) {
    const controls = [];
    const seen = new Set();
    for (const el of document.querySelectorAll('button, a[href], input, textarea, select, summary, [role="button"], [role="textbox"], [role="link"], [contenteditable="true"]')) {
      if (!seen.has(el)) { seen.add(el); controls.push(el); }
    }
    const scanShadow = (node) => {
      if (!node || inOverlay(node)) return;
      if (node.shadowRoot && node.shadowRoot.children) {
        for (const child of node.shadowRoot.children) {
          if (nativeInteractive(child) && !seen.has(child)) { seen.add(child); controls.push(child); }
          scanShadow(child);
        }
      }
      if (node.children) {
        for (const child of node.children) scanShadow(child);
      }
    };
    scanShadow(document.body);
    for (const el of controls) {
      if (truncated || inOverlay(el) || concealment(el) === 'tree') continue;
      const rect = el.getBoundingClientRect();
      if (rect.width <= 0 && rect.height <= 0) continue;
      counter += 1;
      inViewInteractive += 1;
      const ref = 'e' + counter;
      el.setAttribute('data-pilot-ref', ref);
      const name = labelOf(el);
      const tag = el.tagName.toLowerCase();
      const role = (el.getAttribute('role') || '').toLowerCase();
      refFingerprints[ref] = {
        tag,
        role: role || (tag === 'button' ? 'button' : tag === 'a' ? 'link' : ''),
        label: name,
        id: el.id ? String(el.id) : '',
        testId: el.getAttribute('data-testid') || '',
        name: el.getAttribute('name') || (el.name ? String(el.name) : ''),
        type: el.type ? String(el.type).toLowerCase() : (el.getAttribute('type') || '').toLowerCase(),
        placeholder: el.placeholder ? String(el.placeholder) : (el.getAttribute('placeholder') || ''),
        cx: Number.isFinite(rect.left) ? Math.round(rect.left + rect.width / 2) : null,
        cy: Number.isFinite(rect.top) ? Math.round(rect.top + rect.height / 2) : null
      };
      const rawLine = '- ' + (role || tag) + (name ? ' ' + JSON.stringify(name) : '') + ' [ref=' + ref + ']';
      push(0, rawLine);
      recordItem(tag, role, false, name, el, baseFrameChain, rawLine);
    }
  }
  const interactiveCount = counter - startCounter;
  const bodyText = document.body ? String(document.body.innerText || '') : '';
  const freshTask = bodyText.includes('从一个任务开始') || bodyText.includes('尚未选择工作区');
  return {
    title: document.title,
    url: location.href,
    lines,
    interactive: interactiveCount,
    nextCounter: counter,
    inViewInteractive,
    occludedInteractive,
    offscreenInteractive,
    modals,
    items,
    marks,
    scroll: { x: scrollX, y: scrollY, width: scrollW, height: scrollH, viewportWidth: vpW, viewportHeight: vpH, percent: scrollPercent },
    truncated,
    empty: interactiveCount === 0,
    freshTask,
    refFrames,
    refFingerprints
  };
}`;

// ---- 元素拾取 ------------------------------------------------------------------------------
// 面板里点「选择元素」后，下一次点击不再转发给页面，而是把点到的东西描述成可粘贴的引用。
const PICK_FN = new Function('arg', `
  const { x, y } = arg;
  const INTERACTIVE = new Set(['A', 'BUTTON', 'INPUT', 'SELECT', 'TEXTAREA', 'SUMMARY', 'LABEL', 'OPTION']);
  const ROLES = new Set(['button', 'link', 'checkbox', 'radio', 'tab', 'menuitem', 'switch',
    'textbox', 'combobox', 'option', 'slider', 'searchbox']);
  const clean = (value, max = 160) => String(value || '').replace(/\\s+/g, ' ').trim().slice(0, max);
  const interactive = (el) => INTERACTIVE.has(el.tagName)
    || ROLES.has((el.getAttribute('role') || '').toLowerCase())
    || el.isContentEditable;
  const label = (el) => clean(el.getAttribute('aria-label')
    || (el.labels && el.labels[0] ? el.labels[0].textContent : '')
    || el.innerText || el.value || el.getAttribute('placeholder') || '', 80);
  const part = (el) => {
    const tag = el.tagName.toLowerCase();
    const id = el.id ? '#' + el.id : '';
    const cls = Array.from(el.classList || []).slice(0, 2).map((name) => '.' + name).join('');
    return tag + id + cls;
  };
  const path = (el) => {
    const parts = [];
    let node = el;
    for (let i = 0; i < 4 && node && node.nodeType === 1; i++) {
      parts.unshift(part(node));
      node = node.parentElement;
      if (node === document.body) {
        parts.unshift('body');
        break;
      }
    }
    return parts.join(' > ');
  };
  ${WITH_HIDDEN_OVERLAY_SOURCE}
  ${DEEP_ELEMENT_FROM_POINT_SOURCE}
  const hit = withHiddenOverlay(() => deepElementFromPoint(document, x, y, false));
  if (!hit) return null;
  let target = hit;
  // 点到的是按钮里的文字/图标：往上找一个真正可交互、或者有意义的容器
  for (let i = 0; i < 4 && target.parentElement && !interactive(target); i++) {
    target = target.parentElement;
  }
  // 点在页面空白处只会命中 body：这种引用没有意义，交给前端提示换个位置
  if (target === document.body || target === document.documentElement) return null;
  const rect = target.getBoundingClientRect();
  const attrs = {};
  for (const name of ['type', 'name', 'href', 'placeholder', 'aria-label', 'role', 'value', 'data-testid']) {
    const value = target.getAttribute(name);
    if (value) attrs[name] = clean(value, 80);
  }
  return {
    tag: target.tagName.toLowerCase(),
    role: (target.getAttribute('role') || '').toLowerCase() || null,
    text: label(target),
    selector: path(target),
    rect: { x: Math.round(rect.x), y: Math.round(rect.y), w: Math.round(rect.width), h: Math.round(rect.height) },
    attrs
  };
`);

async function captureAriaTree(page) {
  try {
    if (typeof page.locator === 'function') {
      const locator = page.locator('body');
      if (typeof locator.ariaSnapshot === 'function') {
        const raw = await locator.ariaSnapshot({ timeout: 3000 });
        if (typeof raw === 'string' && raw.trim()) {
          let masked = raw.trim();
          const secrets = await page.evaluate((selector) => {
            const values = [];
            for (const el of document.querySelectorAll(selector)) {
              const v = typeof el.value === 'string' ? el.value.trim() : '';
              if (v.length >= 2) values.push(v);
            }
            for (const overlay of document.querySelectorAll('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) {
              const t = (overlay.innerText || overlay.textContent || '').trim();
              if (t.length >= 2) values.push(t);
            }
            return values;
          }, SENSITIVE_FIELD_SELECTOR).catch(() => []);
          for (const secret of secrets) {
            if (secret) masked = masked.split(secret).join('[已遮挡]');
          }
          masked = masked.split('\n')
            .filter((line) => !line.includes('停止控制') && !line.includes('Pilot 正在控制') && !line.includes('Pilot 正在操作'))
            .join('\n');
          const clean = sanitizeDiagnosticText(masked);
          return clean.length > 8000 ? clean.slice(0, 8000) + '\n…（ARIA 树已截断）' : clean;
        }
      }
    }
  } catch {
    // 某些旧版页面或刚卸载帧可能不支持 ariaSnapshot，安全回退到 DOM 快照
  }
  return '';
}

async function drawSomMarks(page, marks) {
  if (!page || page.isClosed() || !Array.isArray(marks) || marks.length === 0) return;
  await page.evaluate((items) => {
    document.querySelectorAll('[data-pilot-som-overlay]').forEach((n) => n.remove());
    const root = document.documentElement || document.body;
    if (!root) return;
    const container = document.createElement('div');
    container.dataset.pilotSomOverlay = 'true';
    container.setAttribute('aria-hidden', 'true');
    container.style.cssText = 'position:fixed;inset:0;z-index:2147483646;pointer-events:none;user-select:none;overflow:hidden';
    const palette = {
      action: { border: '#2563eb', bg: '#1d4ed8' },
      input: { border: '#059669', bg: '#047857' },
      pointer: { border: '#d97706', bg: '#b45309' }
    };
    const placedLabels = [];
    for (const item of items) {
      if (!item || item.width <= 0 || item.height <= 0) continue;
      const colors = palette[item.category] || palette.action;
      const box = document.createElement('div');
      box.style.cssText = [
        'position:fixed',
        `left:${Math.max(0, item.x)}px`,
        `top:${Math.max(0, item.y)}px`,
        `width:${Math.max(4, item.width)}px`,
        `height:${Math.max(4, item.height)}px`,
        `border:1.5px dashed ${colors.border}`,
        'border-radius:3px',
        'box-sizing:border-box',
        'background:rgba(37,99,235,0.04)'
      ].join(';');
      container.appendChild(box);

      let lx = Math.max(2, Math.min((innerWidth || 1280) - 34, item.x));
      let ly = item.y >= 16 ? item.y - 16 : Math.max(1, item.y - 12);
      for (const prev of placedLabels) {
        if (Math.abs(prev.x - lx) < 28 && Math.abs(prev.y - ly) < 15) {
          ly = Math.min((innerHeight || 800) - 18, ly + 16);
        }
      }
      placedLabels.push({ x: lx, y: ly });

      const badge = document.createElement('span');
      badge.textContent = item.ref;
      badge.style.cssText = [
        'position:fixed',
        `left:${lx}px`,
        `top:${ly}px`,
        `background:${colors.bg}`,
        'color:#ffffff',
        'font:700 11px/1.2 ui-monospace,SFMono-Regular,Menlo,monospace',
        'padding:1px 4px',
        'border-radius:3px',
        'box-shadow:0 1px 3px rgba(0,0,0,0.45), 0 0 0 1px rgba(255,255,255,0.85)',
        'white-space:nowrap'
      ].join(';');
      container.appendChild(badge);
    }
    root.appendChild(container);
  }, marks.slice(0, 80)).catch(() => {});
}

async function clearSomMarks(page) {
  if (!page || page.isClosed()) return;
  await page.evaluate(() => {
    document.querySelectorAll('[data-pilot-som-overlay]').forEach((n) => n.remove());
  }).catch(() => {});
}

function itemsToMap(items) {
  if (items instanceof Map) return items;
  const map = new Map();
  if (Array.isArray(items)) {
    for (const item of items) {
      if (!item || !item.key) continue;
      map.set(item.key, {
        line: String(item.line || ''),
        comparable: String(item.comparable ?? item.line ?? '')
      });
    }
    return map;
  }
  if (items && typeof items === 'object') {
    for (const [key, val] of Object.entries(items)) {
      if (!key) continue;
      const line = typeof val === 'string' ? val : String(val?.line || '');
      const comparable = typeof val === 'string'
        ? val.replace(/ \[ref=e\d+\]/, '').replace(/ @\(-?\d+,-?\d+\)/, '')
        : String(val?.comparable ?? line);
      map.set(key, { line, comparable });
    }
  }
  return map;
}

/** 计算两次同 URL 快照之间的结构增量；变化率超过 50% 或无基线时自动回退完整快照。 */
function computeSnapshotDiff(prevItems, currentItems) {
  const prevMap = prevItems instanceof Map ? prevItems : itemsToMap(prevItems);
  const currentMap = currentItems instanceof Map ? currentItems : itemsToMap(currentItems);
  const added = [];
  const removed = [];
  const changed = [];

  for (const [key, entry] of currentMap) {
    const prev = prevMap.get(key);
    if (!prev) {
      added.push(entry.line);
    } else if (prev.comparable !== entry.comparable) {
      changed.push({ before: prev.line, after: entry.line });
    }
  }
  for (const [key, entry] of prevMap) {
    if (!currentMap.has(key)) {
      removed.push(entry.line);
    }
  }

  const changeCount = added.length + removed.length + changed.length;
  if (prevMap.size === 0 && currentMap.size > 0) {
    return { fallback: true, ratio: 1, changeCount, added, removed, changed, currentMap };
  }
  const denom = Math.max(prevMap.size, currentMap.size, 1);
  const ratio = changeCount / denom;
  if (ratio > 0.5) {
    return { fallback: true, ratio, changeCount, added, removed, changed, currentMap };
  }
  const diffLines = [`[增量变化] +${added.length} 新增 / -${removed.length} 移除 / ~${changed.length} 变更`];
  if (changeCount === 0) {
    diffLines.push('（页面可交互元素无变化，当前 ref 已刷新可用）');
  } else {
    for (const line of added) diffLines.push(`+ ${line}`);
    for (const line of removed) diffLines.push(`- ${line}`);
    for (const item of changed) diffLines.push(`~ ${item.after}`);
  }
  return { fallback: false, ratio, changeCount, added, removed, changed, diffLines, currentMap };
}

async function evaluateFrameWithTimeout(frame, expression, timeoutMs = 1500) {
  let timer;
  try {
    return await Promise.race([
      frame.evaluate(expression).catch(() => null),
      new Promise((resolve) => {
        timer = setTimeout(() => resolve(null), timeoutMs);
        timer.unref?.();
      })
    ]);
  } finally {
    if (timer) clearTimeout(timer);
  }
}

async function snapshotData(current, { includeAria = false, viewportOnly = false, diff = false, scope = '', root = '' } = {}) {
  const page = pageOf(current);
  const normalizedScope = ['viewport', 'subtree', 'full_page'].includes(String(scope || '').toLowerCase())
    ? String(scope).toLowerCase()
    : (viewportOnly ? 'viewport' : 'full_page');
  const effectiveViewportOnly = normalizedScope === 'viewport';
  const snapToken = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;

  // scope="subtree" + root="f1" / "x1" 时直接定向扫描该子帧，免去全页展开开销
  const cleanRoot = String(root || '').trim().replace(/^@/, '');
  if (normalizedScope === 'subtree' && cleanRoot && (/^x\d+$/.test(cleanRoot) || /^f\d+(?:>f\d+)*$/.test(cleanRoot))) {
    let sub = null;
    if (/^x\d+$/.test(cleanRoot)) {
      const targetFrame = resolveCrossFrame(current, cleanRoot);
      sub = await evaluateFrameWithTimeout(targetFrame, `(${SNAPSHOT_SCRIPT})`.concat(`(${JSON.stringify({
        nodes: MAX_SNAPSHOT_NODES, chars: MAX_SNAPSHOT_CHARS, viewportOnly: false, frameId: cleanRoot, snapToken
      })})`));
    } else {
      const frameLoc = frameScopeFor(current, { frame: cleanRoot });
      sub = await frameLoc.locator(':root').evaluate((_el, opts) => {
        // eslint-disable-next-line no-eval
        return (0, eval)(`(${opts.script})`)(opts.args);
      }, { script: SNAPSHOT_SCRIPT, args: { nodes: MAX_SNAPSHOT_NODES, chars: MAX_SNAPSHOT_CHARS, viewportOnly: false, frameId: cleanRoot, snapToken } }).catch(() => null);
    }
    if (sub) {
      current.refFrames = { ...(current.refFrames || {}), ...(sub.refFrames || {}) };
      current.refFingerprints = { ...(current.refFingerprints || {}), ...(sub.refFingerprints || {}) };
      const lines = Array.isArray(sub.lines) ? sub.lines : [];
      const header = [`子树快照 [frame=${cleanRoot}]`, `可交互元素: ${Number(sub.interactive) || 0}`];
      return { text: header.concat('', lines).join('\n'), raw: sub, diffApplied: false };
    }
  }

  const result = await page.evaluate(`(${SNAPSHOT_SCRIPT})`.concat(`(${JSON.stringify({
    nodes: MAX_SNAPSHOT_NODES,
    chars: MAX_SNAPSHOT_CHARS,
    viewportOnly: effectiveViewportOnly,
    snapToken
  })})`));

  result.lines ||= [];
  result.marks ||= [];
  result.items ||= [];
  result.modals ||= [];
  result.refFrames ||= {};
  result.refFingerprints ||= {};
  result.occludedInteractive = Number(result.occludedInteractive) || 0;

  // 补充扫描未被同源 contentDocument 覆盖的已加载跨源/动态子帧（跳过敏感页与人机验证帧）。
  const crossFrames = {};
  const allFrames = typeof page.frames === 'function' ? page.frames() : [];
  const mainFrame = typeof page.mainFrame === 'function' ? page.mainFrame() : null;
  let crossIndex = 0;
  let nextCounter = Number(result.nextCounter ?? result.interactive) || 0;
  let remainNodes = Math.max(0, MAX_SNAPSHOT_NODES - result.lines.length);
  let remainChars = Math.max(0, MAX_SNAPSHOT_CHARS - result.lines.reduce((acc, l) => acc + l.length + 1, 0));

  for (const frame of allFrames) {
    if (!frame || frame === mainFrame || frame.isDetached?.()) continue;
    if (remainNodes <= 5 || remainChars <= 200) break;
    const fUrl = String(typeof frame.url === 'function' ? frame.url() : '').trim();
    if (!fUrl || fUrl === 'about:blank' || fUrl.startsWith('javascript:')) continue;
    if (sensitivePageUrl(fUrl, SENSITIVE_RULES) || CAPTCHA_FRAME_URL_RE.test(fUrl)) continue;
    const candidateId = `x${crossIndex + 1}`;
    const sub = await evaluateFrameWithTimeout(frame, `(${SNAPSHOT_SCRIPT})`.concat(`(${JSON.stringify({
      nodes: Math.min(120, remainNodes),
      chars: Math.min(4000, remainChars),
      viewportOnly: Boolean(viewportOnly),
      startCounter: nextCounter,
      frameId: candidateId,
      snapToken,
      skipIfTokenMatches: true
    })})`));
    if (!sub || sub.skipped) continue;
    const subInteractive = Number(sub.interactive) || 0;
    const subLines = Array.isArray(sub.lines) ? sub.lines : [];
    if (subInteractive === 0 && subLines.length === 0) continue;

    crossIndex += 1;
    const fName = typeof frame.name === 'function' ? String(frame.name() || '') : '';
    crossFrames[candidateId] = { id: candidateId, url: fUrl, name: fName };
    nextCounter = Number(sub.nextCounter) || (nextCounter + subInteractive);
    result.interactive += subInteractive;
    result.inViewInteractive = (Number(result.inViewInteractive) || 0) + (Number(sub.inViewInteractive) || 0);
    result.occludedInteractive += Number(sub.occludedInteractive) || 0;
    result.offscreenInteractive = (Number(result.offscreenInteractive) || 0) + (Number(sub.offscreenInteractive) || 0);
    result.empty = result.interactive === 0;
    Object.assign(result.refFrames, sub.refFrames || {});
    Object.assign(result.refFingerprints, sub.refFingerprints || {});
    if (Array.isArray(sub.items) && sub.items.length > 0) {
      result.items.push(...sub.items);
    }
    if (Array.isArray(sub.modals)) {
      for (const m of sub.modals) {
        if (m && !result.modals.includes(m)) result.modals.push(m);
      }
    }
    const headerLine = `- iframe [frame=${candidateId}]${fName ? ` ${JSON.stringify(fName)}` : ''} ${JSON.stringify(sanitizeDiagnosticUrl(fUrl))}`;
    result.lines.push(headerLine);
    remainNodes -= 1;
    remainChars -= headerLine.length + 1;
    for (const line of subLines) {
      const indented = `  ${line}`;
      result.lines.push(indented);
      remainNodes -= 1;
      remainChars -= indented.length + 1;
    }
    if (Array.isArray(sub.marks) && sub.marks.length > 0 && result.marks.length < 80) {
      const frameEl = typeof frame.frameElement === 'function' ? await frame.frameElement().catch(() => null) : null;
      const fBox = frameEl ? await frameEl.boundingBox().catch(() => null) : null;
      if (fBox && fBox.width > 0 && fBox.height > 0) {
        for (const m of sub.marks) {
          if (result.marks.length >= 80) break;
          result.marks.push({
            ...m,
            x: Math.round(fBox.x + m.x),
            y: Math.round(fBox.y + m.y),
            cx: Math.round(fBox.x + m.cx),
            cy: Math.round(fBox.y + m.cy)
          });
        }
      }
    }
  }

  current.refFrames = result.refFrames;
  current.refFingerprints = result.refFingerprints;
  current.crossFrames = crossFrames;

  const currentUrl = String(result.url || page.url() || '');
  const prevUrl = current.lastSnapshotUrl;
  const prevItems = current.lastSnapshotItems;
  const currentItemsMap = itemsToMap(result.items);
  let diffResult = null;
  if (diff && prevUrl && prevUrl === currentUrl && prevItems) {
    diffResult = computeSnapshotDiff(prevItems, currentItemsMap);
  }
  current.lastSnapshotUrl = currentUrl;
  current.lastSnapshotItems = currentItemsMap;
  current.lastSubtreeHashes = buildSubtreeHashes(result.items);

  const scroll = result.scroll || {};
  const remainBelow = Math.max(0, (scroll.height || 0) - ((scroll.y || 0) + (scroll.viewportHeight || 0)));
  const scrollInfo = scroll.viewportWidth
    ? `视口: ${scroll.viewportWidth}×${scroll.viewportHeight} | 滚动: ${scroll.percent ?? 100}% (y=${scroll.y || 0}/${scroll.height || 0}px${remainBelow > 24 ? `，下方还有 ${remainBelow}px 可滚` : ''})`
    : '';
  const diag = sessionDiagnostics(current);
  const diagParts = [];
  if (diag.consoleErrors > 0) diagParts.push(`控制台错误=${diag.consoleErrors}`);
  if (diag.failedRequests > 0) diagParts.push(`失败请求=${diag.failedRequests}`);
  const interactiveBreakdown = [
    `视口内 ${result.inViewInteractive ?? result.interactive}`,
    ...(result.occludedInteractive ? [`被遮挡 ${result.occludedInteractive}`] : []),
    ...(result.offscreenInteractive ? [`视口外 ${result.offscreenInteractive}`] : [])
  ].join('，');
  const header = [
    `页面: ${result.title || '(无标题)'}`,
    `地址: ${result.url}`,
    ...(scrollInfo ? [scrollInfo + (diagParts.length ? ` | ${diagParts.join('，')}` : '')] : []),
    ...(result.modals.length > 0 ? [`活动模态框: ${result.modals.map((m) => JSON.stringify(m)).join('、')}（底层页面元素可能被遮挡，优先操作模态框内元素）`] : []),
    `可交互元素: ${result.interactive}（${interactiveBreakdown}；用 [ref=eN]、targetText 或 @(x,y) 操作）`
  ];
  if (result.empty) {
    header.push('这个页面没有可点击元素。不要重复打开同一地址做验收；说明缺了什么并结束这一步。');
  }
  if (result.freshTask) {
    header.push('这是没有工作区和附件的新任务页。要验收缩略图或删除，先在页面上选好工作区并放入附件，不要回到源码里把同一文件再读一遍。');
  }

  const bodyLines = diffResult && !diffResult.fallback ? diffResult.diffLines : result.lines;
  const foldHint = formatFoldHint({
    scroll,
    offscreenInteractive: result.offscreenInteractive,
    scope: normalizedScope
  });
  const sections = header.concat('', bodyLines, ...(foldHint ? ['', foldHint] : []));
  if (includeAria) {
    const aria = await captureAriaTree(page);
    if (aria) {
      sections.push('', '[无障碍结构树 (ARIA)]', aria);
    }
  }
  return { text: sections.join('\n'), raw: result, diffApplied: Boolean(diffResult && !diffResult.fallback), subtreeHashes: current.lastSubtreeHashes };
}

async function snapshot(current, includeAria = false, viewportOnly = false, diff = false, extra = {}) {
  const { text } = await snapshotData(current, { includeAria, viewportOnly, diff, scope: extra.scope, root: extra.root });
  return text;
}

async function captureActionBaseline(current) {
  const page = current?.page;
  const diag = sessionDiagnostics(current);
  const tabCount = current?.tabs
    ? [...current.tabs.values()].filter((p) => p && !p.isClosed()).length
    : (page && !page.isClosed() ? 1 : 0);
  let scrollY = null;
  if (page && !page.isClosed()) {
    scrollY = await page.evaluate(() => Math.round(window.scrollY || document.documentElement?.scrollTop || 0)).catch(() => null);
  }
  return {
    url: page && !page.isClosed() ? page.url() : '',
    consoleErrors: diag.consoleErrors,
    failedRequests: diag.failedRequests,
    dialogCount: (current?.dialogs || []).length,
    tabCount,
    activeTabId: current?.activeTabId || null,
    scrollY
  };
}

async function buildActionDelta(current, baseline) {
  if (!baseline || !current?.page || current.page.isClosed()) return '';
  const page = current.page;
  const notes = [];
  const nextUrl = page.url();
  if (baseline.url && nextUrl && nextUrl !== baseline.url) {
    notes.push(`页面跳转: ${sanitizeDiagnosticUrl(baseline.url)} → ${sanitizeDiagnosticUrl(nextUrl)}`);
  }
  const openTabs = current?.tabs
    ? [...current.tabs.values()].filter((p) => p && !p.isClosed()).length
    : 1;
  if (typeof baseline.tabCount === 'number' && openTabs > baseline.tabCount) {
    notes.push(`新开标签 ${current.activeTabId || `共 ${openTabs} 个`}`);
  } else if (baseline.activeTabId && current.activeTabId && current.activeTabId !== baseline.activeTabId) {
    notes.push(`切换标签 ${baseline.activeTabId} → ${current.activeTabId}`);
  }
  const diag = sessionDiagnostics(current);
  if (diag.consoleErrors > baseline.consoleErrors) {
    const latestErr = (current.console || []).filter((e) => e.type === 'error' || e.type === 'pageerror').slice(-1)[0];
    notes.push(`新增控制台报错 +${diag.consoleErrors - baseline.consoleErrors}${latestErr ? `（${sanitizeDiagnosticText(latestErr.text).slice(0, 100)}）` : ''}`);
  }
  if (diag.failedRequests > baseline.failedRequests) {
    const latestFail = (current.network || []).filter((e) => e.failure || (e.status && e.status >= 400)).slice(-1)[0];
    notes.push(`新增失败请求 +${diag.failedRequests - baseline.failedRequests}${latestFail ? `（${latestFail.method} ${sanitizeDiagnosticUrl(latestFail.url)} → ${latestFail.status || latestFail.failure}）` : ''}`);
  }
  const dialogs = current.dialogs || [];
  if (dialogs.length > baseline.dialogCount) {
    const latestDlg = dialogs[dialogs.length - 1];
    notes.push(`捕获弹窗 [${latestDlg.type}] ${latestDlg.handled}：${latestDlg.message.slice(0, 80)}`);
  }
  const domState = await page.evaluate(() => {
    const isVisible = (el) => {
      if (!el || el.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) return false;
      const st = getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0) return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };
    const clean = (v, max = 60) => String(v || '').replace(/\s+/g, ' ').trim().slice(0, max);

    let modalHint = '';
    const modal = document.querySelector('[role="dialog"]:not([hidden]), dialog[open], [aria-modal="true"]:not([hidden])');
    if (modal && isVisible(modal)) {
      modalHint = clean(modal.getAttribute('aria-label') || modal.querySelector('h1,h2,h3,h4')?.textContent || modal.innerText, 60);
    }

    const alerts = [];
    const seenAlerts = new Set();
    const alertNodes = document.querySelectorAll('[role="alert"], [role="status"], [aria-live="assertive"], .ant-message-notice, .el-message, [aria-invalid="true"]');
    for (const el of alertNodes) {
      if (alerts.length >= 3 || !isVisible(el)) continue;
      let msg = '';
      if (el.getAttribute('aria-invalid') === 'true') {
        const errId = el.getAttribute('aria-errormessage') || el.getAttribute('aria-describedby') || '';
        const errNode = errId ? document.getElementById(errId.split(' ')[0]) : null;
        const fieldName = clean(el.getAttribute('aria-label') || el.getAttribute('name') || el.getAttribute('placeholder') || el.tagName.toLowerCase(), 32);
        const errText = clean(errNode?.textContent || el.validationMessage || '', 60);
        msg = errText ? `${fieldName}: ${errText}` : `${fieldName} 校验失败`;
      } else {
        msg = clean(el.innerText || el.textContent, 80);
      }
      if (msg && !seenAlerts.has(msg)) {
        seenAlerts.add(msg);
        alerts.push(msg);
      }
    }

    const optionSet = new Set();
    const optionSelectors = '[role="listbox"] [role="option"], .ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option, .el-select-dropdown .el-select-dropdown__item';
    for (const opt of document.querySelectorAll(optionSelectors)) {
      if (isVisible(opt)) optionSet.add(opt);
    }

    let focused = null;
    const active = document.activeElement;
    if (active && active !== document.body && active !== document.documentElement
      && !active.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) {
      const tag = String(active.tagName || '').toLowerCase();
      const role = String(active.getAttribute?.('role') || '').toLowerCase();
      const label = clean(
        active.getAttribute?.('aria-label')
        || (active.labels && active.labels[0]?.textContent)
        || active.getAttribute?.('placeholder')
        || active.getAttribute?.('name')
        || (['button', 'a'].includes(tag) ? active.innerText : ''),
        40
      );
      focused = { tag, role, label };
    }

    const scrollY = Math.round(window.scrollY || document.documentElement?.scrollTop || 0);
    return { modalHint, alerts, dropdownOptionCount: optionSet.size, focused, scrollY };
  }).catch(() => null);

  if (domState) {
    if (domState.modalHint) notes.push(`当前活动弹窗: "${sanitizeDiagnosticText(domState.modalHint)}"`);
    if (domState.alerts?.length) {
      notes.push(`页面提示/校验: ${domState.alerts.map((a) => JSON.stringify(sanitizeDiagnosticText(a))).join('、')}`);
    }
    if (domState.dropdownOptionCount > 0) {
      notes.push(`已展开下拉选项 ${domState.dropdownOptionCount} 项`);
    }
    if (domState.focused) {
      const fKind = domState.focused.role || domState.focused.tag;
      const fLabel = domState.focused.label ? ` "${sanitizeDiagnosticText(domState.focused.label)}"` : '';
      notes.push(`当前聚焦: ${fKind}${fLabel}`);
    }
    if (baseline.scrollY != null && domState.scrollY != null && Math.abs(domState.scrollY - baseline.scrollY) >= 24) {
      notes.push(`滚动变化: y=${baseline.scrollY} → ${domState.scrollY}px`);
    }
  }
  return notes.length ? '\n[动作变化] ' + notes.join('；') : '';
}

async function attachObserveAfter(current, args, baseReply) {
  if (!args?.observeAfter || !args?.observePath) return baseReply;
  const observed = await handlers.observe({
    path: args.observePath,
    viewportOnly: true,
    aria: false
  }, current);
  return {
    ...baseReply,
    text: `${baseReply.text}\n\n--- 操作后最新视口观察 ---\n${observed.text}`,
    screenshot: observed.screenshot || baseReply.screenshot,
    url: observed.url || baseReply.url,
    title: observed.title || baseReply.title,
    gate: observed.gate || baseReply.gate
  };
}

async function screenshotMasks(page) {
  const masks = [page.locator(SENSITIVE_FIELD_SELECTOR)];
  const mainOrigin = new URL(page.url()).origin;
  const frames = await page.frames();
  const childFrames = frames.filter(frame => frame.parentFrame() === page.mainFrame());
  const crossOriginFrames = new Set(childFrames.map(frame => frame.url()).filter(url => {
      try { return new URL(url).origin !== mainOrigin; }
      catch { return true; }
    }));
  const framesByName = new Map(childFrames.filter(frame => frame.name()).map(frame => [frame.name(), frame.url()]));
  const iframes = await page.locator('iframe').evaluateAll(elements => elements.map(el => ({
    src: el.src || '', name: el.name || '', srcdoc: el.hasAttribute('srcdoc')
  })));
  iframes.forEach((frame, index) => {
    const frameUrl = framesByName.get(frame.name) || (childFrames.length === iframes.length
      ? childFrames[index].url() : frame.src);
    if (frame.srcdoc || crossOriginFrames.has(frameUrl)) masks.push(page.locator('iframe').nth(index));
  });
  return masks;
}

function frameChainFor(current, args) {
  if (Array.isArray(args?.frame)) return args.frame.map(String).filter(Boolean);
  if (typeof args?.frame === 'string' && args.frame.trim()) {
    return args.frame.split(/[>/]/).map((s) => s.trim()).filter(Boolean);
  }
  if (args?.ref && current?.refFrames && Array.isArray(current.refFrames[args.ref])) {
    return current.refFrames[args.ref];
  }
  return [];
}

function resolveCrossFrame(current, fid) {
  const page = pageOf(current);
  const meta = current?.crossFrames?.[fid];
  const frames = typeof page.frames === 'function'
    ? page.frames().filter((f) => f && f !== page.mainFrame?.() && !f.isDetached?.())
    : [];
  if (meta) {
    if (meta.url) {
      const exactUrl = frames.find((f) => f.url() === meta.url);
      if (exactUrl) return exactUrl;
    }
    if (meta.name) {
      const byName = frames.find((f) => typeof f.name === 'function' && f.name() === meta.name);
      if (byName) return byName;
    }
    if (meta.url) {
      try {
        const parsed = new URL(meta.url);
        const prefix = parsed.origin + parsed.pathname;
        const byPrefix = frames.find((f) => String(f.url() || '').startsWith(prefix));
        if (byPrefix) return byPrefix;
      } catch {
        // URL 非标准时跳过前缀匹配
      }
    }
  }
  throw new Error(`找不到跨源子帧 ${fid}（可能已卸载或重新导航），请重新 snapshot 或 observe。`);
}

function frameScopeFor(current, args) {
  const page = pageOf(current);
  const chain = frameChainFor(current, args);
  let scope = page;
  for (let i = 0; i < chain.length; i += 1) {
    const fid = chain[i];
    if (/^x\d+$/.test(fid)) {
      if (i !== 0) throw new Error(`跨源帧 ${fid} 只能作为顶层帧标识`);
      scope = resolveCrossFrame(current, fid);
    } else if (/^f\d+$/.test(fid)) {
      scope = scope.frameLocator(`iframe[data-pilot-frame="${fid}"]`).first();
    } else {
      throw new Error(`frame 格式不对：${fid}（应形如 f1、f1>f2 或 x1）`);
    }
  }
  return scope;
}

function locatorFor(current, args) {
  const scope = frameScopeFor(current, args);
  if (args.ref) {
    if (!/^e\d+$/.test(String(args.ref))) throw new Error(`ref 格式不对：${args.ref}（应形如 e3，来自最近一次 snapshot 或 observe）`);
    return scope.locator(`[data-pilot-ref="${args.ref}"]`).first();
  }
  if (args.selector) return scope.locator(String(args.selector)).first();
  if (args.role) {
    const role = String(args.role).trim().toLowerCase();
    const opts = args.targetText ? { name: String(args.targetText), exact: Boolean(args.exact) } : {};
    return scope.getByRole(role, opts).first();
  }
  if (args.targetText) {
    const text = String(args.targetText);
    const exact = Boolean(args.exact);
    return scope.getByRole('button', { name: text, exact })
      .or(scope.getByRole('link', { name: text, exact }))
      .or(scope.getByLabel(text, { exact }))
      .or(scope.getByPlaceholder(text, { exact }))
      .or(scope.getByText(text, { exact }))
      .first();
  }
  throw new Error('需要 ref（来自 snapshot）、selector、targetText 或 role。');
}

/** 浏览器关闭或用户点击「停止控制」时，正在等的点击/输入立刻停，不等超时；正常点击触发的跳转不误杀。 */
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

async function settle(page, current = null) {
  await predictiveSettle(page, current);
}

async function describePage(current) {
  const page = pageOf(current);
  let title = '';
  try {
    title = await page.title();
  } catch {
    // 页面正在导航
  }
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
    const captcha = await page.evaluate(() => {
      const selectors = [
        'iframe[src*="recaptcha" i]', 'iframe[src*="hcaptcha" i]',
        'iframe[src*="challenges.cloudflare.com" i]',
        '.g-recaptcha', '.h-captcha', '.cf-turnstile', 'altcha-widget', '#challenge-form'
      ];
      if (selectors.some((sel) => document.querySelector(sel))) return true;
      const title = String(document.title || '');
      return /just a moment|attention required|verify you are human/i.test(title);
    });
    if (captcha) {
      return { kind: 'captcha', reason: '检测到人机验证或 CAPTCHA，请由用户接管页面手动完成。' };
    }
  } catch {
    // 页面正在跳转或不可脚本探测时忽略
  }
  return null;
}

function readHeadBytes(file, max = 512) {
  const fd = openSync(file, 'r');
  try {
    const buf = Buffer.alloc(max);
    const read = readSync(fd, buf, 0, max, 0);
    return buf.subarray(0, read);
  } finally {
    closeSync(fd);
  }
}

async function elementMissing(error, args) {
  const text = String(error.message || error).split('\n')[0];
  const label = args.ref || args.selector || args.targetText || args.role || '目标元素';
  if (/waiting for locator|Timeout/i.test(text)) {
    return new Error(`找不到可操作的元素（${label}）：${text}。页面可能已变化，请重新 observe 或 snapshot 后再操作。`);
  }
  return error;
}

function healNote(recovered) {
  return recovered ? '（元素重渲染后已自动重定位）' : '';
}

function parseBooleanValue(value) {
  if (typeof value === 'boolean') return value;
  if (typeof value === 'number') return value !== 0;
  if (typeof value === 'string') {
    const normalized = value.trim().toLowerCase();
    if (['false', '0', 'no', 'off', 'unchecked', ''].includes(normalized)) return false;
    return true;
  }
  return Boolean(value);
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

async function toggleOnLocator(current, page, locator, desired, { hitPosition } = {}) {
  const info = await locator.evaluate((el) => {
    const role = (el.getAttribute('role') || '').toLowerCase();
    const isNativeOrAria = (el.tagName === 'INPUT' && (el.type === 'checkbox' || el.type === 'radio'))
      || ['checkbox', 'menuitemcheckbox', 'switch', 'radio'].includes(role);
    const currentState = el.tagName === 'INPUT' ? Boolean(el.checked)
      : (el.getAttribute('aria-checked') === 'true' || el.getAttribute('aria-pressed') === 'true');
    return { isNativeOrAria, current: currentState };
  }).catch(() => ({ isNativeOrAria: true, current: !desired }));

  await stopIfPageGone(page, async () => {
    if (info.isNativeOrAria && typeof locator.setChecked === 'function') {
      await locator.setChecked(desired, { timeout: ACTION_TIMEOUT_MS });
    } else if (info.current !== desired) {
      await locator.click(hitPosition ? { position: hitPosition, timeout: ACTION_TIMEOUT_MS } : { timeout: ACTION_TIMEOUT_MS });
    }
  }, current);

  return locator.evaluate((el) => {
    if (el.tagName === 'INPUT') return Boolean(el.checked);
    return el.getAttribute('aria-checked') === 'true' || el.getAttribute('aria-pressed') === 'true';
  }).catch(() => desired);
}

async function fillOnLocator(current, page, locator, text, { hitPosition } = {}) {
  const meta = await locator.evaluate((el, patternSource) => {
    const sensitive = el.hasAttribute('data-sensitive') || el.type === 'hidden'
      || new RegExp(patternSource, 'i').test([el.type, el.autocomplete, el.name, el.id].join(' '));
    return {
      isNative: el.tagName === 'INPUT' || el.tagName === 'TEXTAREA',
      inputType: String(el.type || '').toLowerCase(),
      sensitive
    };
  }, SENSITIVE_FIELD_PATTERN_SOURCE).catch(() => ({ isNative: true, inputType: 'text', sensitive: false }));

  const replaceViaKeyboard = () => stopIfPageGone(page, async () => {
    await locator.click(hitPosition ? { position: hitPosition, timeout: ACTION_TIMEOUT_MS } : { timeout: ACTION_TIMEOUT_MS });
    await page.keyboard.press('ControlOrMeta+A');
    await page.keyboard.press('Backspace');
    if (text) await page.keyboard.insertText(text);
  }, current);

  if (meta.isNative) {
    await stopIfPageGone(page, () => locator.fill(text, { timeout: ACTION_TIMEOUT_MS }), current);
    if (!meta.sensitive && !['number', 'date', 'datetime-local', 'time', 'month', 'week', 'range', 'color'].includes(meta.inputType)) {
      const readback = await locator.inputValue().catch(() => null);
      if (readback !== null && readback !== text) await replaceViaKeyboard();
    }
  } else {
    await replaceViaKeyboard();
  }
  return meta;
}

async function inspectVisibleCustomOptions(scope, controlsId = '') {
  const pools = [];
  if (controlsId) {
    const escaped = escapeAttrValue(controlsId);
    const scopedSelector = CUSTOM_OPTION_SELECTOR.split(', ').map((sel) => `[id="${escaped}"] ${sel}`).join(', ');
    pools.push(scope.locator(scopedSelector));
  }
  pools.push(scope.locator(CUSTOM_OPTION_SELECTOR));

  const readOptions = (elements) => elements.map((el, idx) => {
    const style = getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    const visible = style.display !== 'none' && style.visibility !== 'hidden'
      && Number(style.opacity) !== 0 && rect.width > 0 && rect.height > 0;
    const disabled = Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true'
      || Boolean(el.classList?.contains('ant-select-item-option-disabled'))
      || Boolean(el.classList?.contains('is-disabled'));
    const text = String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
    const dataVal = String(el.getAttribute('data-value') || el.getAttribute('value') || '').trim();
    return { idx, visible, disabled, text, dataVal };
  });

  const collected = [];
  for (const pool of pools) {
    const items = await pool.evaluateAll(readOptions).catch(() => []);
    const visibleOnes = items.filter((item) => item.visible && !item.disabled);
    if (visibleOnes.length > 0) {
      collected.push({ pool, options: visibleOnes });
    }
  }
  return collected;
}

async function findMatchingCustomOption(scope, wantedText, controlsId = '') {
  const needle = String(wantedText || '').trim();
  const needleLower = needle.toLowerCase();
  const groups = await inspectVisibleCustomOptions(scope, controlsId);
  const allVisibleTexts = [];

  for (const { pool, options } of groups) {
    for (const opt of options) {
      if (opt.text && !allVisibleTexts.includes(opt.text)) allVisibleTexts.push(opt.text);
    }
    const exact = options.find((opt) => opt.text === needle || (opt.dataVal && opt.dataVal === needle));
    if (exact) return { option: pool.nth(exact.idx), text: exact.text || needle, visibleTexts: allVisibleTexts };
    const ciExact = options.find((opt) => opt.text.toLowerCase() === needleLower
      || (opt.dataVal && opt.dataVal.toLowerCase() === needleLower));
    if (ciExact) return { option: pool.nth(ciExact.idx), text: ciExact.text || needle, visibleTexts: allVisibleTexts };
    const ciContains = options.find((opt) => opt.text.toLowerCase().includes(needleLower));
    if (ciContains) return { option: pool.nth(ciContains.idx), text: ciContains.text || needle, visibleTexts: allVisibleTexts };
  }
  return { option: null, text: '', visibleTexts: allVisibleTexts };
}

async function selectOnLocator(current, page, locator, values, { hitPosition, frameScope } = {}) {
  const scope = frameScope || page;
  const meta = await locator.evaluate((el) => {
    const tag = String(el.tagName || '').toLowerCase();
    const role = String(el.getAttribute('role') || '').toLowerCase();
    const expanded = el.getAttribute('aria-expanded') === 'true';
    const controlsId = el.getAttribute('aria-controls') || el.getAttribute('aria-owns') || '';
    const isInput = tag === 'input' || tag === 'textarea' || Boolean(el.isContentEditable);
    const hasNestedInput = !isInput && Boolean(el.querySelector?.('input:not([type="hidden"]):not([disabled])'));
    return { isNativeSelect: tag === 'select', tag, role, expanded, controlsId, isInput, hasNestedInput };
  }).catch(() => ({ isNativeSelect: true }));

  if (meta.isNativeSelect) {
    return stopIfPageGone(page, () => locator.selectOption(values, { timeout: ACTION_TIMEOUT_MS }), current);
  }

  const chosen = [];
  for (let i = 0; i < values.length; i += 1) {
    const wanted = String(values[i]);
    const isExpanded = i === 0
      ? Boolean(meta.expanded)
      : await locator.evaluate((el) => el.getAttribute('aria-expanded') === 'true').catch(() => false);

    if (!isExpanded) {
      await stopIfPageGone(page, () => locator.click(
        hitPosition ? { position: hitPosition, timeout: ACTION_TIMEOUT_MS } : { timeout: ACTION_TIMEOUT_MS }
      ), current);
      const waitDeadline = Date.now() + 600;
      while (Date.now() < waitDeadline && !page.isClosed?.() && !current.controlAborted) {
        const groups = await inspectVisibleCustomOptions(scope, meta.controlsId);
        if (groups.length > 0) break;
        await new Promise((resolve) => setTimeout(resolve, 50));
      }
    }

    let found = await findMatchingCustomOption(scope, wanted, meta.controlsId);
    if (!found.option && (meta.isInput || meta.hasNestedInput)) {
      const searchTarget = meta.isInput
        ? locator
        : locator.locator('input:not([type="hidden"]):not([disabled])').first();
      await stopIfPageGone(page, async () => {
        if (typeof searchTarget.fill === 'function') {
          await searchTarget.fill(wanted, { timeout: ACTION_TIMEOUT_MS }).catch(async () => {
            await searchTarget.click({ timeout: ACTION_TIMEOUT_MS });
            await page.keyboard.insertText(wanted);
          });
        } else {
          await searchTarget.click({ timeout: ACTION_TIMEOUT_MS });
          await page.keyboard.insertText(wanted);
        }
      }, current);
      await new Promise((resolve) => setTimeout(resolve, 180));
      found = await findMatchingCustomOption(scope, wanted, meta.controlsId);
    }

    if (!found.option) {
      const preview = found.visibleTexts.slice(0, 8).map((t) => JSON.stringify(t)).join('、');
      throw new Error(`在自定义下拉框中找不到选项 ${JSON.stringify(wanted)}${preview ? `（当前可见选项：${preview}）` : '（当前未展开可见选项）'}。`);
    }

    await stopIfPageGone(page, () => found.option.click({ timeout: ACTION_TIMEOUT_MS }), current);
    chosen.push(found.text || wanted);
  }
  return chosen;
}

async function setCheckedState(current, args, desired) {
  refuseOffAllowlist(current);
  const baseline = await captureActionBaseline(current);
  const kind = desired ? 'check' : 'uncheck';
  const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, kind);
  let actual;
  try {
    actual = await toggleOnLocator(current, page, locator, desired, { hitPosition });
  } catch (error) {
    throw await elementMissing(error, args);
  }
  await settle(page, current);
  const delta = await buildActionDelta(current, baseline);
  return attachObserveAfter(current, args, {
    text: `${desired ? '已勾选' : '已取消勾选'} ${args.ref || args.selector || args.targetText || args.role}（checked=${actual}）${healNote(recovered)}\n${await describePage(current)}${delta}`
  });
}

async function finishNavigate(current, page, response, args = null) {
  page.__pilotLoading = false;
  const status = response ? response.status() : 0;
  const gate = await detectHumanGate(page);
  const diag = sessionDiagnostics(current);
  if (current.agentControlled) await syncControlOverlay(current, page);
  await reportNavigation(current, page.url());
  await publishSnapshot(current);
  scheduleMirrorRefresh(current);
  const meta = await pageMetadata(current);
  const reply = {
    text: `已打开，HTTP ${status || '未知'}\n${await describePage(current)}${gate ? `\n提示：${gate.reason}` : ''}`,
    url: page.url(),
    title: meta.title || await pageTitle(page),
    loading: false,
    canGoBack: meta.canGoBack,
    canGoForward: meta.canGoForward,
    gate,
    ...diag
  };
  return args ? attachObserveAfter(current, args, reply) : reply;
}

async function navigateHistory(current, method, movedText, emptyText) {
  const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
  current.historyNavigating = true;
  page.__pilotLoading = true;
  page.__pilotStopRequested = false;
  let response;
  let abortResolve = null;
  const abortPromise = new Promise((resolve) => { abortResolve = resolve; });
  const abortFn = () => abortResolve?.({ aborted: true, response: null });
  page.__pilotAbortNav = abortFn;
  try {
    const histPromise = page[method]({ waitUntil: 'domcontentloaded', timeout: NAVIGATION_TIMEOUT_MS })
      .then((res) => ({ aborted: false, response: res }))
      .catch((error) => {
        if (page.__pilotStopRequested) return { aborted: true, response: null };
        throw error;
      });
    histPromise.catch(() => {});
    const outcome = await Promise.race([histPromise, abortPromise]);
    response = outcome.response;
    if (!outcome.aborted && !page.__pilotStopRequested) {
      await Promise.race([
        page.waitForLoadState('load', { timeout: 3000 }).catch(() => {}),
        abortPromise
      ]);
    }
    const origin = loopbackOrigin(page.url());
    if (origin && !current.externalOrigin) current.currentLoopbackOrigin = origin;
    else if (current.externalOrigin && !origin && Number(current.userBrowseUntil || 0) > Date.now()
      && await publicHttps(page.url(), undefined, HOST_RULES)) {
      current.externalOrigin = new URL(page.url()).origin;
    }
  } finally {
    if (page.__pilotAbortNav === abortFn) page.__pilotAbortNav = null;
    page.__pilotLoading = false;
    page.__pilotStopRequested = false;
    current.historyNavigating = false;
  }
  await reportNavigation(current, page.url());
  await publishSnapshot(current);
  scheduleMirrorRefresh(current);
  const meta = await pageMetadata(current);
  return {
    text: `${response ? movedText : emptyText}\n${await describePage(current)}`,
    url: page.url(),
    title: meta.title || await pageTitle(page),
    loading: false,
    canGoBack: meta.canGoBack,
    canGoForward: meta.canGoForward,
    ...sessionDiagnostics(current)
  };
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

const handlers = {
  async open_window() {
    presentHeaded = true;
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
        refuseExternalTarget(args.url);
      }
      const { current: active, page } = await ensureActivePage(current);
      page.__pilotLoading = true;
      page.__pilotStopRequested = false;
      let externalResponse;
      try {
        externalResponse = await smartGoto(page, String(args.url));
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
    if (args.approvedExternal) {
      if (!await publicHttps(args.url, undefined, HOST_RULES)) throw new Error(externalBlockedReason(args.url));
      current.externalOrigin = new URL(args.url).origin;
    } else {
      const origin = args.url ? loopbackOrigin(args.url) : null;
      if (!origin || current.externalOrigin) {
        throw new Error(`只允许打开本机地址（http(s)://localhost、127.0.0.1、[::1]）：${args.url}`);
      }
      current.allowedLoopbackOrigins.add(origin);
      current.currentLoopbackOrigin = origin;
    }
    const { current: active, page } = await ensureActivePage(current);
    let response;
    page.__pilotLoading = true;
    page.__pilotStopRequested = false;
    try {
      const currentHref = page.url();
      const targetHref = String(args.url);
      let sameTarget = currentHref === targetHref;
      if (!sameTarget) {
        try { sameTarget = new URL(currentHref).href === new URL(targetHref).href; } catch { /* ignore */ }
      }
      if (!sameTarget) {
        response = await smartGoto(page, targetHref);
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
      try { landedParsed = new URL(landedUrl); expectedParsed = new URL(active.externalOrigin); } catch { /* ignore */ }
      if (landedParsed && expectedParsed && landedParsed.origin !== expectedParsed.origin) {
        if (sameSiteHost(landedParsed.hostname, expectedParsed.hostname)
          && hostDecision(landedParsed.hostname, HOST_RULES) === 'allow') {
          active.externalOrigin = landedParsed.origin;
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

  /*
   * 用户在面板里直接操作页面（内置浏览器）：坐标是页面坐标系（与镜像帧同尺度）。
   * 与智能体的 click 分开：用户动作不打 reportAction 涟漪，也不该被「接管」开关拦截。
   */
  async mouse(args, current) {
    const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
    const rawAction = String(args?.action || 'click').trim().toLowerCase();
    if (rawAction === 'drag') {
      const sx = Math.round(Number(args?.x) || 0);
      const sy = Math.round(Number(args?.y) || 0);
      const tx = Math.round(Number(args?.targetX ?? args?.x) || 0);
      const ty = Math.round(Number(args?.targetY ?? args?.y) || 0);
      await page.mouse.move(sx, sy);
      await page.mouse.down();
      await page.mouse.move(tx, ty, { steps: 10 });
      await page.mouse.up();
      scheduleMirrorRefresh(current);
      await reportNavigation(current, page.url());
      return { text: '已拖拽', url: page.url() };
    }
    const pointer = normalizePointerCommand(args);
    if (pointer.action === 'move') {
      await page.mouse.move(pointer.x, pointer.y);
      return { text: '已移动', url: page.url() };
    }
    if (pointer.action === 'wheel') {
      await page.mouse.move(pointer.x, pointer.y);
      await page.mouse.wheel(pointer.deltaX, pointer.deltaY);
      scheduleMirrorRefresh(current);
      return { text: '已滚动', url: page.url() };
    }
    await page.mouse.click(pointer.x, pointer.y, { button: pointer.button, clickCount: pointer.clickCount });
    scheduleMirrorRefresh(current);
    await reportNavigation(current, page.url());
    return { text: pointer.button === 'right' ? '已右键点击' : '已点击', url: page.url() };
  },

  /** 面板里的「选择元素」：返回点击位置元素的描述，用户可以把这段当引用发给模型。 */
  async pick(args, current) {
    const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
    const blocked = sensitiveMessage(page, '已隐藏元素详情', '');
    if (blocked) throw new Error(blocked);
    const info = await page.evaluate(PICK_FN, { x: Math.round(Number(args.x) || 0), y: Math.round(Number(args.y) || 0) });
    if (!info) throw new Error('这个位置没有取到元素');
    const attrs = Object.entries(info.attrs || {}).map(([name, value]) => `${name}=${JSON.stringify(value)}`).join(' ');
    const lines = [
      `页面元素：${info.tag}${info.role ? `（role=${info.role}）` : ''}${info.text ? ` 文本 ${JSON.stringify(info.text)}` : ''}`,
      `选择器：${info.selector}`
    ];
    if (info.rect) lines.push(`位置与尺寸：(${info.rect.x}, ${info.rect.y}) ${info.rect.w}×${info.rect.h}`);
    if (attrs) lines.push(`属性：${attrs}`);
    return { text: lines.join('\n') };
  },

  /**
   * 面板尺寸变化：把页面视口设成面板大小。
   *
   * <p>内嵌浏览器的关键一步——视口跟着面板走，页面按真实宽度做响应式排版，
   * 镜像帧的比例也就等于面板比例，画面铺满而不留大片空白，点击坐标还能 1:1 对上。
   */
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

  /** 面板里的「停止加载」：抢占队列并走 CDP Page.stopLoading + window.stop() 立刻中断慢速导航。 */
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
        } catch {
          // 页面可能正在销毁
        } finally {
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

  /** 面板里的键盘输入：按键（Enter/Backspace/方向键…）与整段文本分别走 press / insertText。 */
  async keys(args, current) {
    const page = pageOf(current, '当前没有活动标签页，请先在地址栏输入网址访问。');
    const presses = Array.isArray(args.keys) ? args.keys : [];
    for (const key of presses) {
      await page.keyboard.press(String(key));
    }
    if (typeof args.text === 'string' && args.text) {
      await page.keyboard.insertText(args.text);
    }
    if (args.key) {
      await page.keyboard.press(String(args.key));
    }
    scheduleMirrorRefresh(current);
    if (args.key === 'Enter' || presses.includes('Enter')) {
      await reportNavigation(current, page.url());
    }
    return { text: '已输入', url: page.url() };
  },

  async snapshot(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏页面内容');
    const gate = await detectHumanGate(page);
    return {
      text: blocked || sanitizeDiagnosticText(await snapshot(current, args?.aria === true, args?.viewportOnly === true, args?.diff === true, { scope: args?.scope, root: args?.root })),
      url: page.url(),
      title: await pageTitle(page),
      gate,
      ...sessionDiagnostics(current)
    };
  },

  /** 视觉+DOM 双模一体化观测：一次调用同时输出 Set-of-Marks 编号截图与视口交互元素清单。 */
  async observe(args, current) {
    if (!args.path) throw new Error('observe 需要 path。');
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏页面内容');
    const gate = await detectHumanGate(page);
    const sensitive = Boolean(blocked);
    let snapText = blocked;
    let marks = [];
    if (!sensitive) {
      const snap = await snapshotData(current, {
        includeAria: args?.aria === true,
        viewportOnly: args?.viewportOnly !== false,
        diff: args?.diff === true,
        scope: args?.scope,
        root: args?.root
      });
      snapText = sanitizeDiagnosticText(snap.text);
      marks = snap.raw?.marks || [];
    }
    mkdirSync(dirname(args.path), { recursive: true });
    let shotPath = String(args.path);
    const masks = sensitive ? [page.locator('body')] : await screenshotMasks(page);
    const shotOpts = {
      path: shotPath,
      type: 'png',
      fullPage: Boolean(args.fullPage),
      mask: masks,
      maskColor: SENSITIVE_MASK_COLOR,
      style: AGENT_OVERLAY_STYLE
    };
    const drawMarks = !sensitive && args.annotate !== false && marks.length > 0;
    try {
      if (drawMarks) await drawSomMarks(page, marks);
      await page.screenshot(shotOpts);
      if (statSync(shotPath).size > MAX_SCREENSHOT_BYTES) {
        shotPath = shotPath.replace(/\.png$/i, '') + '.jpg';
        await page.screenshot({ ...shotOpts, path: shotPath, type: 'jpeg', quality: 72 });
      }
    } finally {
      if (drawMarks) await clearSomMarks(page);
    }
    const somHint = drawMarks
      ? `\n[视觉标注] 截图已用彩色编号标出视口内 ${marks.length} 个可交互元素（e1..e${marks.length}），编号与下方 [ref=eN] 一一对应。`
      : '';
    return {
      text: `${snapText}${somHint}${gate ? `\n门控提示：${gate.reason}` : ''}`,
      screenshot: shotPath,
      url: page.url(),
      title: await pageTitle(page),
      sensitive,
      gate,
      ...sessionDiagnostics(current)
    };
  },

  // 固定的只读诊断，无任意表达式、事件触发、DOM 写入或网络请求。
  async inspect(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏布局和元素信息');
    if (blocked) return { text: blocked, url: page.url() };
    const overview = await page.evaluate(() => {
      const candidates = [...document.querySelectorAll('main,aside,header,footer,nav,[role="main"],[data-pilot-ref],button,input,textarea,select')]
        .filter((el) => !el.closest('[data-pilot-agent-overlay]'));
      const visible = candidates.filter(el => {
        const rect = el.getBoundingClientRect();
        return rect.width > 0 && rect.height > 0 && getComputedStyle(el).visibility !== 'hidden';
      });
      return {
        viewport: { width: innerWidth, height: innerHeight, devicePixelRatio,
          scrollWidth: document.documentElement.scrollWidth, scrollHeight: document.documentElement.scrollHeight },
        elements: visible.slice(0, 30).map(el => {
          const rect = el.getBoundingClientRect();
          return { tag: el.tagName.toLowerCase(), id: el.id, ref: el.getAttribute('data-pilot-ref'),
            label: (el.getAttribute('aria-label') || el.getAttribute('placeholder') || (el.matches('button,a') ? el.textContent : '') || '').trim().slice(0, 80),
            rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height } };
        }),
        truncated: visible.length > 30
      };
    });
    let element = null;
    if (args.ref || args.selector) {
      element = await locatorFor(current, args).evaluate(el => {
        const rect = el.getBoundingClientRect(), style = getComputedStyle(el);
        const properties = ['display', 'visibility', 'position', 'z-index', 'overflow-x', 'overflow-y',
          'color', 'background-color', 'font-size', 'line-height', 'padding', 'margin', 'transform'];
        return { tag: el.tagName.toLowerCase(), rect: { x: rect.x, y: rect.y, width: rect.width, height: rect.height },
          style: Object.fromEntries(properties.map(key => [key, style.getPropertyValue(key)])) };
      });
    }
    const cleanUrl = sanitizeDiagnosticUrl(page.url());
    const cleanTitle = await pageTitle(page);
    const payload = {
      url: cleanUrl,
      title: cleanTitle,
      ...overview,
      element
    };
    if (args.layout === true) {
      const rawAudit = await page.evaluate(auditPageLayout, {
        maxNodes: MAX_AUDIT_NODES,
        maxPerCategory: MAX_AUDIT_ISSUES_PER_CATEGORY
      });
      const { summary, layoutAudit } = summarizeLayoutAudit(rawAudit, collectRuntimeAudit(current));
      payload.summary = summary;
      payload.layoutAudit = layoutAudit;
      payload.hint = '需要具体元素的计算样式时继续 inspect(ref 或 selector)；建议结合 screenshot 视觉目检完成 Look-and-Fix 闭环，无需 evaluate。';
    } else {
      payload.hint = '需要具体元素的计算样式时继续 inspect(ref 或 selector)；位置和尺寸不需要 evaluate。';
    }
    return {
      text: JSON.stringify(payload),
      url: cleanUrl,
      title: cleanTitle
    };
  },

  async click(args, current) {
    refuseOffAllowlist(current);
    const baseline = await captureActionBaseline(current);
    const receiptTracker = createReceiptTracker(current, baseline);
    const button = args.button === 'right' ? 'right' : 'left';
    const clickCount = Number(args.clickCount) === 2 ? 2 : 1;
    const hasLocatorArg = Boolean(args.ref || args.selector || args.targetText || args.role);
    if (!hasLocatorArg && Number.isFinite(Number(args.x)) && Number.isFinite(Number(args.y))) {
      const kind = clickCount === 2 ? 'dblclick' : button === 'right' ? 'right_click' : 'click';
      const { page, x, y, hitSummary } = await prepareCoordinates(current, args.x, args.y, kind);
      await movePointerSmoothly(page, x, y, current, { stepDelayMs: 2 }).catch(() => {});
      await stopIfPageGone(page, () => page.mouse.click(x, y, { button, clickCount }), current);
      await settle(page, current);
      const diagAfter = sessionDiagnostics(current);
      const receipt = await receiptTracker.finish({ afterConsoleErrors: diagAfter.consoleErrors, afterFailedRequests: diagAfter.failedRequests });
      const delta = await buildActionDelta(current, baseline);
      return attachObserveAfter(current, args, {
        receipt,
        text: `已按坐标点击 (${x}, ${y})${hitSummary ? `（命中 ${hitSummary}）` : ''}\n${await describePage(current)}${delta}${formatReceiptSummary(receipt)}`
      });
    }
    const { locator, page, hitPosition, recovered, reanchor, x, y } = await prepareTarget(current, args, 'click', { requireHitTest: true });
    if (Number.isFinite(x) && Number.isFinite(y)) {
      await movePointerSmoothly(page, x, y, current, { stepDelayMs: 2 }).catch(() => {});
    }
    const clickOpts = { timeout: ACTION_TIMEOUT_MS, button, clickCount };
    if (hitPosition) clickOpts.position = hitPosition;
    try {
      await stopIfPageGone(page, async () => {
        try {
          await locator.click(clickOpts);
        } catch (err) {
          if (current.controlAborted || !hitPosition) throw err;
          // 轻微布局偏移导致相对偏移点超时时，自动回退中心点击
          await locator.click({ timeout: Math.min(ACTION_TIMEOUT_MS, 4000), button, clickCount });
        }
      }, current);
    } catch (error) {
      await receiptTracker.finish().catch(() => {});
      throw await elementMissing(error, args);
    }
    await settle(current.page && !current.page.isClosed() ? current.page : page, current);
    const state = current.page === page ? await locator.evaluate((el) => {
      if (el.tagName === 'INPUT' && (el.type === 'checkbox' || el.type === 'radio')) {
        return el.checked ? 'checked=true' : 'checked=false';
      }
      const expanded = el.getAttribute('aria-expanded');
      if (expanded) return `aria-expanded=${expanded}`;
      const pressed = el.getAttribute('aria-pressed');
      if (pressed) return `aria-pressed=${pressed}`;
      return '';
    }).catch(() => '') : '';
    const targetName = args.ref || args.selector || args.targetText || args.role;
    const diagAfter = sessionDiagnostics(current);
    const receipt = await receiptTracker.finish({
      reanchored: reanchor,
      afterConsoleErrors: diagAfter.consoleErrors,
      afterFailedRequests: diagAfter.failedRequests
    });
    const delta = await buildActionDelta(current, baseline);
    return attachObserveAfter(current, args, {
      receipt,
      text: `已点击 ${targetName}${state ? `（${state}）` : ''}${healNote(recovered)}\n${await describePage(current)}${delta}${formatReceiptSummary(receipt)}`
    });
  },

  async hover(args, current) {
    refuseOffAllowlist(current);
    const hasLocatorArg = Boolean(args.ref || args.selector || args.targetText || args.role);
    if (!hasLocatorArg && Number.isFinite(Number(args.x)) && Number.isFinite(Number(args.y))) {
      const { page, x, y, hitSummary } = await prepareCoordinates(current, args.x, args.y, 'hover');
      await stopIfPageGone(page, () => page.mouse.move(x, y), current);
      return { text: `已按坐标悬停 (${x}, ${y})${hitSummary ? `（命中 ${hitSummary}）` : ''}\n${await describePage(current)}` };
    }
    const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, 'hover', { requireHitTest: true });
    const hoverOpts = { timeout: ACTION_TIMEOUT_MS };
    if (hitPosition) hoverOpts.position = hitPosition;
    try {
      await stopIfPageGone(page, () => locator.hover(hoverOpts), current);
    } catch (error) {
      throw await elementMissing(error, args);
    }
    return { text: `已悬停 ${args.ref || args.selector || args.targetText || args.role}${healNote(recovered)}\n${await describePage(current)}` };
  },

  async text(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏页面文本');
    if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(page.url()) };
    const text = await page.evaluate(PAGE_TEXT_FN).catch(() => '');
    const clipped = text.length > 8000 ? text.slice(0, 8000) + '\n…（已截断）' : text;
    return { text: sanitizeDiagnosticText(clipped || '页面没有可读文本'), url: sanitizeDiagnosticUrl(page.url()), title: await pageTitle(page) };
  },

  async links(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏链接');
    if (blocked) return { text: blocked, url: sanitizeDiagnosticUrl(page.url()) };
    const links = await page.evaluate(() => Array.from(document.querySelectorAll('a[href]')).slice(0, 80).map((node) => ({
      text: (node.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80),
      href: node.href
    })));
    const lines = links.map((link) => `${sanitizeDiagnosticText(link.text) || '(无文本)'}  ${sanitizeDiagnosticUrl(link.href)}`);
    return { text: lines.length ? lines.join('\n') : '页面上没有链接', url: sanitizeDiagnosticUrl(page.url()), title: await pageTitle(page) };
  },

  async new_tab(args, current) {
    if (current.desktop) {
      const desktop = readDesktop();
      if (!desktop) throw new Error('桌面浏览器未连接。');
      const viewport = current.page?.viewportSize() || DEFAULT_VIEWPORT;
      const { created, page } = await openAndAttachDesktopTab(desktop, current, {
        sessionId: current.id,
        fresh: true,
        background: args.background !== false,
        agentId: args.agentId || null,
        label: args.label || null
      }, { viewport });
      if (args.url) {
        const nav = await handlers.navigate({ ...args, url: args.url }, current);
        const snap = await collectTabsSnapshot(current);
        return { ...nav, tabId: created.tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, text: `已新建标签 ${created.tabId} 并打开\n${await describePage(current)}` };
      }
      const snap = await collectTabsSnapshot(current);
      return { text: `已新建标签 ${created.tabId}`, tabId: created.tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, url: page.url() };
    }
    const page = await current.context.newPage();
    attachPage(current, page, { owned: true });
    const tabId = current.activeTabId;
    if (args.url) {
      const nav = await handlers.navigate({ ...args, url: args.url }, current);
      const snap = await collectTabsSnapshot(current);
      return { ...nav, tabId, activeTabId: snap.activeTabId, tabs: snap.tabs, text: `已新建并切换到标签 ${tabId}\n${await describePage(current)}` };
    }
    await reportNavigation(current, page.url());
    await publishSnapshot(current);
    const snap = await collectTabsSnapshot(current);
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
      attachPage(current, page);
      const snap = await collectTabsSnapshot(current);
      return {
        text: `已在后台使用标签 ${tab.id}。你正在看的页面没有被换掉。`,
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
    if (switchedOrigin && !current.externalOrigin) current.currentLoopbackOrigin = switchedOrigin;
    await reportNavigation(current, target.url());
    await publishSnapshot(current);
    const snap = await collectTabsSnapshot(current);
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
    return {
      text: `已关闭标签 ${tabId}${current.activeTabId ? `（当前标签：${current.activeTabId}）` : ''}`,
      activeTabId: snap.activeTabId,
      tabs: snap.tabs
    };
  },

  async download(args, current) {
    refuseOffAllowlist(current);
    if (!args.path) throw new Error('download 需要 path。');
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已限制自动下载', '请由用户接管后自行检查下载。');
    if (blocked) throw new Error(blocked);
    const { locator, hitPosition, recovered } = await prepareTarget(current, args, 'download', { requireHitTest: true });
    const clickOpts = { timeout: ACTION_TIMEOUT_MS };
    if (hitPosition) clickOpts.position = hitPosition;
    const [download] = await Promise.all([
      page.waitForEvent('download', { timeout: ACTION_TIMEOUT_MS }),
      stopIfPageGone(page, () => locator.click(clickOpts), current)
    ]);
    const suggested = sanitizeDownloadFilename(download.suggestedFilename(), 'download');

    const downloadUrl = download.url();
    const responseMeta = current.downloadResponses?.get(downloadUrl);
    let mimeType = responseMeta?.contentType || '';
    if (!mimeType && /^data:/i.test(downloadUrl)) {
      const match = /^data:([^;,]+)/i.exec(downloadUrl);
      if (match) mimeType = match[1];
    }
    const redirects = responseMeta?.redirects && responseMeta.redirects.length > 1 ? responseMeta.redirects : [];

    let tempPath = null;
    let headBytes = null;
    let sizeBytes = null;
    try {
      tempPath = await download.path().catch(() => null);
      if (tempPath && existsSync(tempPath)) {
        sizeBytes = statSync(tempPath).size;
        headBytes = readHeadBytes(tempPath, 512);
      }
    } catch {
      // 流模式暂未落盘时，saveAs 后再次复查
    }

    const safety = inspectDownloadSafety({
      filename: suggested,
      mimeType,
      headBytes,
      sizeBytes,
      maxBytes: MAX_DOWNLOAD_BYTES
    });
    if (!safety.allowed) {
      await download.cancel().catch(() => {});
      await download.delete().catch(() => {});
      throw new Error(safety.reason);
    }

    const destPath = join(dirname(String(args.path)), `${Date.now()}-${++downloadSequence}-${suggested}`);
    mkdirSync(dirname(destPath), { recursive: true });
    await download.saveAs(destPath);

    const savedSize = existsSync(destPath) ? statSync(destPath).size : (sizeBytes ?? 0);
    const savedHead = existsSync(destPath) ? readHeadBytes(destPath, 512) : headBytes;
    const postSafety = inspectDownloadSafety({
      filename: suggested,
      mimeType,
      headBytes: savedHead,
      sizeBytes: savedSize,
      maxBytes: MAX_DOWNLOAD_BYTES
    });
    if (!postSafety.allowed) {
      rmSync(destPath, { force: true });
      throw new Error(postSafety.reason);
    }

    const source = sanitizeDiagnosticUrl(page.url());
    const lines = [
      `已下载文件：${suggested}${healNote(recovered)}`,
      `文件大小：${savedSize} 字节`,
      `安全审查依据：${postSafety.basis}`,
      `来源页面：${source}`,
      `保存位置：${destPath}`
    ];
    if (redirects.length) lines.push(`重定向链：${redirects.join(' → ')}`);
    return {
      text: lines.join('\n'),
      url: source,
      title: await pageTitle(page),
      download: {
        name: suggested,
        path: destPath,
        mimeType: postSafety.mimeType || mimeType,
        sizeBytes: savedSize,
        basis: postSafety.basis,
        redirects
      }
    };
  },

  async fill(args, current) {
    refuseOffAllowlist(current);
    if (typeof args.text !== 'string') throw new Error('fill 需要 text。');
    const baseline = await captureActionBaseline(current);
    const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, 'fill');
    let meta;
    try {
      meta = await fillOnLocator(current, page, locator, args.text, { hitPosition });
      if (args.submit) await stopIfPageGone(page, () => page.keyboard.press('Enter'), current);
    } catch (error) {
      throw await elementMissing(error, args);
    }
    await settle(page, current);
    let verifyNote = '';
    if (meta.sensitive) {
      verifyNote = '（敏感值已遮挡）';
    } else if (meta.isNative) {
      const actual = await locator.inputValue().catch(() => null);
      if (actual !== null && actual !== args.text) {
        verifyNote = `（实际值已规范化/截断，长度 ${actual.length}）`;
      }
    }
    const targetName = args.ref || args.selector || args.targetText || args.role;
    const delta = await buildActionDelta(current, baseline);
    return attachObserveAfter(current, args, {
      text: `已填入 ${targetName}${args.submit ? '并提交' : ''}${verifyNote}${healNote(recovered)}\n${await describePage(current)}${delta}`
    });
  },

  async fill_form(args, current) {
    refuseOffAllowlist(current);
    const fields = Array.isArray(args.fields) ? args.fields : [];
    if (fields.length === 0 || fields.length > 50) {
      throw new Error('fill_form 的 fields 必须是包含 1–50 项字段对象的数组。');
    }
    const baseline = await captureActionBaseline(current);
    const summaries = [];
    for (let i = 0; i < fields.length; i += 1) {
      if (current.controlAborted) {
        throw new Error(`用户已停止自动控制，表单填写在 ${i}/${fields.length} 项后中止。`);
      }
      const rawField = fields[i] && typeof fields[i] === 'object' ? fields[i] : {};
      const fieldArgs = {
        ref: rawField.ref,
        selector: rawField.selector,
        targetText: rawField.targetText ?? rawField.label,
        role: rawField.role,
        frame: rawField.frame ?? args.frame,
        exact: rawField.exact
      };
      const fieldName = rawField.label || rawField.targetText || rawField.ref || rawField.selector || `第 ${i + 1} 项`;
      const { locator, page, hitPosition, recovered } = await prepareTarget(current, fieldArgs, 'fill');
      const info = await locator.evaluate((el, patternSource) => {
        const tag = String(el.tagName || '').toLowerCase();
        const inputType = String(el.type || '').toLowerCase();
        const role = String(el.getAttribute('role') || '').toLowerCase();
        const hasPopup = String(el.getAttribute('aria-haspopup') || '').toLowerCase();
        const sensitive = el.hasAttribute('data-sensitive') || inputType === 'hidden'
          || new RegExp(patternSource, 'i').test([el.type, el.autocomplete, el.name, el.id].join(' '));
        const isToggle = (tag === 'input' && (inputType === 'checkbox' || inputType === 'radio'))
          || ['checkbox', 'radio', 'switch', 'menuitemcheckbox', 'menuitemradio'].includes(role);
        const isSelect = tag === 'select' || role === 'combobox' || role === 'listbox' || hasPopup === 'listbox';
        return { tag, inputType, role, sensitive, isToggle, isSelect };
      }, SENSITIVE_FIELD_PATTERN_SOURCE).catch(() => ({
        tag: 'input', inputType: 'text', role: '', sensitive: false, isToggle: false, isSelect: false
      }));

      const explicitKind = String(rawField.kind || '').trim().toLowerCase();
      const mode = ['checkbox', 'radio', 'switch', 'toggle'].includes(explicitKind) ? 'toggle'
        : ['select', 'combobox', 'dropdown'].includes(explicitKind) ? 'select'
        : ['text', 'textarea', 'fill', 'input'].includes(explicitKind) ? 'fill'
        : info.isToggle ? 'toggle'
        : info.isSelect ? 'select'
        : 'fill';

      try {
        if (mode === 'toggle') {
          const desired = parseBooleanValue(rawField.value);
          const actual = await toggleOnLocator(current, page, locator, desired, { hitPosition });
          summaries.push(`- ${fieldName}: ${actual ? '已勾选' : '已取消勾选'}${healNote(recovered)}`);
        } else if (mode === 'select') {
          const vals = Array.isArray(rawField.value) ? rawField.value.map(String) : [String(rawField.value ?? '')];
          const chosen = await selectOnLocator(current, page, locator, vals, {
            hitPosition,
            frameScope: frameScopeFor(current, fieldArgs)
          });
          summaries.push(`- ${fieldName}: 已选择 ${info.sensitive ? '[已遮挡]' : JSON.stringify(chosen)}${healNote(recovered)}`);
        } else {
          const valStr = rawField.value == null ? '' : String(rawField.value);
          const meta = await fillOnLocator(current, page, locator, valStr, { hitPosition });
          const isSensitive = info.sensitive || meta.sensitive;
          const displayVal = isSensitive
            ? '[已遮挡]'
            : JSON.stringify(valStr.length > 40 ? `${valStr.slice(0, 40)}…` : valStr);
          summaries.push(`- ${fieldName}: 已填入 ${displayVal}${healNote(recovered)}`);
        }
      } catch (error) {
        throw await elementMissing(error, fieldArgs);
      }
    }

    let submitNote = '';
    if (args.submitRef || args.submitSelector) {
      const submitArgs = { ref: args.submitRef, selector: args.submitSelector, frame: args.frame };
      const { locator, page, hitPosition, recovered } = await prepareTarget(current, submitArgs, 'click', { requireHitTest: true });
      const clickOpts = { timeout: ACTION_TIMEOUT_MS };
      if (hitPosition) clickOpts.position = hitPosition;
      await stopIfPageGone(page, () => locator.click(clickOpts), current);
      submitNote = `并点击提交${healNote(recovered)}`;
    } else if (args.submit === true) {
      await stopIfPageGone(pageOf(current), () => pageOf(current).keyboard.press('Enter'), current);
      submitNote = '并按 Enter 提交';
    }

    await settle(pageOf(current), current);
    const delta = await buildActionDelta(current, baseline);
    return attachObserveAfter(current, args, {
      text: `已完成表单填写（${fields.length} 项${submitNote}）\n${summaries.join('\n')}\n${await describePage(current)}${delta}`
    });
  },

  async type(args, current) {
    refuseOffAllowlist(current);
    if (typeof args.text !== 'string') throw new Error('type 需要 text。');
    const baseline = await captureActionBaseline(current);
    const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, 'type');
    const clickOpts = { timeout: ACTION_TIMEOUT_MS };
    if (hitPosition) clickOpts.position = hitPosition;
    try {
      await stopIfPageGone(page, async () => {
        await locator.click(clickOpts);
        if (args.clear) {
          await page.keyboard.press('ControlOrMeta+A');
          await page.keyboard.press('Backspace');
        }
        const chunks = args.text.match(/[\x20-\x7e]+|[^\x20-\x7e]+/g) || [];
        for (const chunk of chunks) {
          if (chunk === '\n') await page.keyboard.press('Enter');
          else if (/^[\x20-\x7e]+$/.test(chunk)) await page.keyboard.type(chunk, { delay: 15 });
          else await page.keyboard.insertText(chunk);
        }
        if (args.submit) await page.keyboard.press('Enter');
      }, current);
    } catch (error) {
      throw await elementMissing(error, args);
    }
    await settle(page, current);
    const targetName = args.ref || args.selector || args.targetText || args.role;
    const delta = await buildActionDelta(current, baseline);
    return attachObserveAfter(current, args, {
      text: `已逐字输入到 ${targetName}${args.submit ? '并提交' : ''}${healNote(recovered)}\n${await describePage(current)}${delta}`
    });
  },

  async press(args, current) {
    refuseOffAllowlist(current);
    if (!args.key) throw new Error('press 需要 key，例如 Enter、Escape、Control+A。');
    const baseline = await captureActionBaseline(current);
    await pageOf(current).keyboard.press(String(args.key));
    await settle(pageOf(current), current);
    const delta = await buildActionDelta(current, baseline);
    return attachObserveAfter(current, args, {
      text: `已按下 ${args.key}\n${await describePage(current)}${delta}`
    });
  },

  async select(args, current) {
    refuseOffAllowlist(current);
    const values = Array.isArray(args.values) ? args.values.map(String) : [];
    if (values.length === 0) throw new Error('select 需要 values。');
    const baseline = await captureActionBaseline(current);
    const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, 'select');
    try {
      const chosen = await selectOnLocator(current, page, locator, values, {
        hitPosition,
        frameScope: frameScopeFor(current, args)
      });
      await settle(page, current);
      const delta = await buildActionDelta(current, baseline);
      return attachObserveAfter(current, args, {
        text: `已选择 ${JSON.stringify(chosen)}${healNote(recovered)}\n${await describePage(current)}${delta}`
      });
    } catch (error) {
      throw await elementMissing(error, args);
    }
  },

  async emulate(args, current) {
    const { current: active, page } = await ensureActivePage(current);
    const applied = [];
    const mediaOpts = {};

    if (args.colorScheme !== undefined && args.colorScheme !== null && args.colorScheme !== '') {
      const scheme = String(args.colorScheme).trim().toLowerCase();
      if (!['dark', 'light', 'no-preference'].includes(scheme)) {
        throw new Error(`emulate 的 colorScheme 必须是 dark、light 或 no-preference（收到：${args.colorScheme}）。`);
      }
      mediaOpts.colorScheme = scheme;
      applied.push(`colorScheme=${scheme}`);
    }
    if (args.reducedMotion !== undefined && args.reducedMotion !== null && args.reducedMotion !== '') {
      const motion = String(args.reducedMotion).trim().toLowerCase();
      if (!['reduce', 'no-preference'].includes(motion)) {
        throw new Error(`emulate 的 reducedMotion 必须是 reduce 或 no-preference（收到：${args.reducedMotion}）。`);
      }
      mediaOpts.reducedMotion = motion;
      applied.push(`reducedMotion=${motion}`);
    }
    if (Object.keys(mediaOpts).length > 0) {
      await page.emulateMedia(mediaOpts);
    }

    if (typeof args.offline === 'boolean') {
      if (active.external || active.desktop) {
        applied.push('offline 仅支持隔离本地会话（已跳过）');
      } else {
        await active.context.setOffline(args.offline);
        applied.push(`offline=${args.offline}`);
      }
    }

    if (args.device !== undefined && args.device !== null && args.device !== '') {
      const device = String(args.device).trim().toLowerCase();
      const preset = DEVICE_VIEWPORTS[device];
      if (!preset) {
        throw new Error(`emulate 的 device 必须是 desktop、tablet 或 mobile（收到：${args.device}）。`);
      }
      await handlers.resize({ width: preset.width, height: preset.height }, active);
      applied.push(`device=${device}(${preset.width}×${preset.height})`);
    }

    if (applied.length === 0) {
      throw new Error('emulate 至少需要指定 colorScheme、reducedMotion、offline 或 device 之一。');
    }

    await publishSnapshot(active);
    scheduleMirrorRefresh(active);
    await settle(page, active);
    return attachObserveAfter(active, args, {
      text: `已应用环境模拟：${applied.join('，')}\n${await describePage(active)}`
    });
  },

  async check(args, current) {
    return setCheckedState(current, args, true);
  },

  async uncheck(args, current) {
    return setCheckedState(current, args, false);
  },

  async scroll(args, current) {
    refuseOffAllowlist(current);
    const page = pageOf(current);
    const dir = String(args.direction || 'down').toLowerCase();
    const vp = page.viewportSize() || DEFAULT_VIEWPORT;
    const step = Number.isFinite(Number(args.amount)) && Number(args.amount) > 0
      ? Math.round(Number(args.amount))
      : Math.round(vp.height * 0.75);
    const dx = dir === 'left' ? -step : dir === 'right' ? step : 0;
    const dy = dir === 'up' ? -step : dir === 'down' ? step : 0;

    if (args.ref || args.selector) {
      if (!args.direction && args.amount == null) {
        const { page: targetPage, recovered } = await prepareTarget(current, args, 'scroll');
        await settle(targetPage, current);
        return { text: `已滚动至目标元素 ${args.ref || args.selector}${healNote(recovered)}\n${await describePage(current)}` };
      }
      const { locator, recovered } = await prepareTarget(current, args, 'scroll');
      const moved = await locator.evaluate((el, { dx: deltaX, dy: deltaY }) => {
        el.scrollBy({ left: deltaX, top: deltaY, behavior: 'instant' });
        return { scrollTop: Math.round(el.scrollTop), scrollLeft: Math.round(el.scrollLeft) };
      }, { dx, dy });
      await settle(page, current);
      return { text: `已滚动容器 ${args.ref || args.selector}（top=${moved.scrollTop}, left=${moved.scrollLeft}）${healNote(recovered)}\n${await describePage(current)}` };
    }

    if (Number.isFinite(Number(args.x)) && Number.isFinite(Number(args.y))) {
      const { x, y } = await prepareCoordinates(current, args.x, args.y, 'scroll', `${dir} ${step}px`);
      await page.mouse.move(x, y);
      await page.mouse.wheel(dx, dy);
      await settle(page, current);
      return { text: `已在 (${x}, ${y}) 处向 ${dir} 滚动 ${step}px\n${await describePage(current)}` };
    }

    const pos = await page.evaluate(({ dx: deltaX, dy: deltaY }) => {
      window.scrollBy({ left: deltaX, top: deltaY, behavior: 'instant' });
      return {
        scrollX: Math.round(window.scrollX),
        scrollY: Math.round(window.scrollY),
        maxY: Math.max(0, Math.round(document.documentElement.scrollHeight - window.innerHeight))
      };
    }, { dx, dy });
    if (current.agentControlled) await syncControlOverlay(current, page);
    await settle(page, current);
    return attachObserveAfter(current, args, {
      text: `已向 ${dir} 滚动（scrollY=${pos.scrollY}/${pos.maxY}）\n${await describePage(current)}`
    });
  },

  async drag(args, current) {
    refuseOffAllowlist(current);
    const page = pageOf(current);
    const hasSrcDom = Boolean(args.ref || args.selector);
    const hasDstDom = Boolean(args.targetRef || args.targetSelector);
    let srcLoc = null;
    let dstLoc = null;
    let sx;
    let sy;
    let tx;
    let ty;
    let draggableAttr = false;
    let anyRecovered = false;

    if (hasSrcDom) {
      const src = await prepareTarget(current, args, 'drag', { requireHitTest: true });
      srcLoc = src.locator;
      sx = src.x;
      sy = src.y;
      if (src.recovered) anyRecovered = true;
      draggableAttr = await srcLoc.evaluate((el) => el.getAttribute('draggable') === 'true').catch(() => false);
    } else if (Number.isFinite(Number(args.x)) && Number.isFinite(Number(args.y))) {
      const coordSrc = await prepareCoordinates(current, args.x, args.y, 'drag', '起点');
      sx = coordSrc.x;
      sy = coordSrc.y;
    } else {
      throw new Error('drag 需要起点（ref/selector 或 x, y）。');
    }

    const dstArgs = {
      ref: args.targetRef,
      selector: args.targetSelector,
      frame: args.targetFrame || args.frame
    };
    if (hasDstDom) {
      const dst = await prepareTarget(current, dstArgs, 'drag', { requireHitTest: true });
      dstLoc = dst.locator;
      tx = dst.x;
      ty = dst.y;
      if (dst.recovered) anyRecovered = true;
      if (srcLoc && !draggableAttr) {
        const refreshed = await srcLoc.boundingBox().catch(() => null);
        if (refreshed) {
          sx = Math.round(refreshed.x + refreshed.width / 2);
          sy = Math.round(refreshed.y + refreshed.height / 2);
        }
      }
    } else if (Number.isFinite(Number(args.targetX)) && Number.isFinite(Number(args.targetY))) {
      const vp = page.viewportSize() || DEFAULT_VIEWPORT;
      tx = Math.min(Math.max(0, vp.width - 1), Math.max(0, Math.round(Number(args.targetX))));
      ty = Math.min(Math.max(0, vp.height - 1), Math.max(0, Math.round(Number(args.targetY))));
    } else {
      throw new Error('drag 需要终点（targetRef/targetSelector 或 targetX, targetY）。');
    }

    const steps = Math.min(40, Math.max(2, Math.round(Number(args.steps) || 12)));
    try {
      await stopIfPageGone(page, async () => {
        if (srcLoc && dstLoc && draggableAttr) {
          await srcLoc.dragTo(dstLoc, { timeout: ACTION_TIMEOUT_MS });
        } else {
          await page.mouse.move(sx, sy);
          await page.mouse.down();
          await page.mouse.move(tx, ty, { steps });
          await page.mouse.up();
        }
      }, current);
    } catch (error) {
      throw await elementMissing(error, args);
    }
    await prepareCoordinates(current, tx, ty, 'drag', '落点');
    await settle(page, current);
    return { text: `已从 (${sx}, ${sy}) 拖拽至 (${tx}, ${ty})${healNote(anyRecovered)}\n${await describePage(current)}` };
  },

  async dialog(args, current) {
    if (typeof args.accept === 'boolean') {
      current.nextDialog = { accept: args.accept, promptText: String(args.promptText ?? '') };
      const modeText = args.accept
        ? `确认${args.promptText !== undefined && args.promptText !== '' ? `（输入 ${JSON.stringify(String(args.promptText))}）` : ''}`
        : '取消';
      return { text: `已预设下一次原生弹窗（alert/confirm/prompt）：${modeText}` };
    }
    const items = (current.dialogs || []).slice(-10);
    if (!items.length) return { text: '当前会话尚未捕获浏览器原生弹窗。' };
    return {
      text: items.map((d) => `[${d.type}] ${d.handled}${d.promptText ? ` (${JSON.stringify(d.promptText)})` : ''}: ${d.message}`).join('\n')
    };
  },

  async upload(args, current) {
    refuseOffAllowlist(current);
    const files = Array.isArray(args.files) ? args.files.map(String) : [];
    if (files.length === 0) throw new Error('upload 需要 files（绝对路径）。');
    for (const file of files) {
      if (!existsSync(file)) throw new Error(`文件不存在：${file}`);
    }
    const page = pageOf(current);
    const { locator, recovered: initialRecovered } = await resolveTargetLocator(current, args);
    const isFileInput = await locator.evaluate((el) => el.tagName === 'INPUT' && String(el.type || '').toLowerCase() === 'file')
      .catch(() => false);
    let recovered = Boolean(initialRecovered);
    try {
      if (isFileInput) {
        const prepared = await prepareTarget(current, args, 'upload', { skipVisibility: true });
        recovered = recovered || Boolean(prepared.recovered);
        await stopIfPageGone(page, () => prepared.locator.setInputFiles(files, { timeout: ACTION_TIMEOUT_MS }), current);
      } else {
        const prepared = await prepareTarget(current, args, 'upload', { requireHitTest: true });
        recovered = recovered || Boolean(prepared.recovered);
        const clickOpts = { timeout: ACTION_TIMEOUT_MS };
        if (prepared.hitPosition) clickOpts.position = prepared.hitPosition;
        const [chooser] = await Promise.all([
          page.waitForEvent('filechooser', { timeout: ACTION_TIMEOUT_MS }),
          stopIfPageGone(page, () => prepared.locator.click(clickOpts), current)
        ]);
        await chooser.setFiles(files);
      }
    } catch (error) {
      throw await elementMissing(error, args);
    }
    await settle(page, current);
    return { text: `已向 ${args.ref || args.selector} 上传 ${files.length} 个文件${healNote(recovered)}\n${await describePage(current)}` };
  },

  async screenshot(args, current) {
    if (!args.path) throw new Error('screenshot 需要 path。');
    const page = pageOf(current);
    mkdirSync(dirname(args.path), { recursive: true });
    let path = String(args.path);
    const sensitive = sensitivePageUrl(page.url(), SENSITIVE_RULES);
    const masks = sensitive
      ? [page.locator('body'), ...(args.ref || args.selector ? [locatorFor(current, args)] : [])]
      : await screenshotMasks(page);
    const options = { path, type: 'png', fullPage: Boolean(args.fullPage), mask: masks,
      maskColor: SENSITIVE_MASK_COLOR, style: AGENT_OVERLAY_STYLE };
    const capture = (opts) => {
      if (args.ref || args.selector || args.targetText || args.role) {
        const { fullPage: _ignored, ...elementOpts } = opts;
        return locatorFor(current, args).screenshot(elementOpts);
      }
      return page.screenshot(opts);
    };
    const drawMarks = Boolean(args.annotate) && !sensitive && !args.ref && !args.selector && !args.targetText && !args.role;
    let markCount = 0;
    try {
      if (drawMarks) {
        const snap = await snapshotData(current, { includeAria: false, viewportOnly: true });
        const marks = snap.raw?.marks || [];
        markCount = marks.length;
        if (markCount > 0) await drawSomMarks(page, marks);
      }
      await capture(options);
      if (statSync(path).size > MAX_SCREENSHOT_BYTES) {
        path = path.replace(/\.png$/i, '') + '.jpg';
        await capture({ ...options, path, type: 'jpeg', quality: 70 });
      }
    } finally {
      if (drawMarks && markCount > 0) await clearSomMarks(page);
    }
    return {
      text: `已截图${sensitive ? '（敏感登录/支付页已整页遮挡）' : markCount > 0 ? `（已叠加 ${markCount} 个元素编号标注）` : ''}\n${await describePage(current)}`,
      screenshot: path,
      url: page.url(),
      title: await pageTitle(page),
      sensitive,
      ...sessionDiagnostics(current)
    };
  },

  async console(args, current) {
    const entries = scopedDiagnosticEntries(current, current.console);
    if (args.clear) current.console.length = 0;
    const filtered = args.level ? entries.filter((entry) => entry.type === args.level) : entries;
    const file = sessionLogPath(current);
    const diag = sessionDiagnostics(current);
    if (filtered.length === 0) return { text: `控制台没有记录。\n完整日志: ${file}`, ...diag };
    const shown = filtered.slice(-100);
    return {
      text: `控制台记录 ${filtered.length} 条（显示最近 ${shown.length} 条）。完整日志: ${file}\n`
        + shown.map((entry) => `[${entry.type}] ${sanitizeDiagnosticText(entry.text)}${entry.at ? ' @ ' + sanitizeDiagnosticUrl(entry.at) : ''}`).join('\n'),
      ...diag
    };
  },

  async network(args, current) {
    let entries = scopedDiagnosticEntries(current, current.network);
    if (args.failedOnly) entries = entries.filter((entry) => entry.failure || (entry.status && entry.status >= 400));
    if (args.filter) {
      const needle = String(args.filter).toLowerCase();
      entries = entries.filter((entry) => entry.url.toLowerCase().includes(needle));
    }
    if (args.clear) current.network.length = 0;
    const includeBody = Boolean(args.includeBody);
    const file = sessionLogPath(current);
    const diag = sessionDiagnostics(current);
    if (entries.length === 0) return { text: `没有匹配的网络请求。\n完整日志: ${file}`, ...diag };
    const shown = entries.slice(-100);
    return {
      text: `网络请求 ${entries.length} 条（显示最近 ${shown.length} 条）。完整日志: ${file}\n`
        + shown.map((entry) => {
          const timing = entry.durationMs != null ? ` ${entry.durationMs}ms` : '';
          const status = entry.failure ? 'FAILED ' + sanitizeDiagnosticText(entry.failure)
            : entry.status === null ? '(等待响应)' : entry.status;
          const line = `${entry.method} ${sanitizeDiagnosticUrl(entry.url)} → ${status}${timing} [${entry.type}]`;
          return includeBody && entry.bodyPreview ? `${line}\n    body: ${entry.bodyPreview}` : line;
        }).join('\n'),
      ...diag
    };
  },

  async storage_state(args, current) {
    if (current.external || current.desktop) {
      throw new Error('storage_state 仅支持隔离的本地浏览器会话，不能导出/覆盖用户桌面或外部 Chrome 登录态。');
    }
    const mode = String(args.mode || 'list').toLowerCase();
    const rawName = String(args.name || 'default').trim();
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(rawName)) {
      throw new Error('storage_state 的 name 只允许 1-64 位字母、数字、下划线或连字符。');
    }
    const stateDir = join(process.cwd(), 'browser-states');
    mkdirSync(stateDir, { recursive: true });
    const filePath = join(stateDir, `${rawName}.json`);
    if (mode === 'list') {
      const names = readdirSync(stateDir).filter((f) => f.endsWith('.json')).map((f) => f.slice(0, -5)).sort();
      return { text: names.length ? `已保存的浏览器状态（${names.length} 份）：\n${names.map((n) => `- ${n}`).join('\n')}` : '当前没有已保存的浏览器状态。' };
    }
    if (mode === 'clear') {
      if (existsSync(filePath)) rmSync(filePath, { force: true });
      return { text: `已清理浏览器状态：${rawName}` };
    }
    if (mode === 'save') {
      await current.context.storageState({ path: filePath });
      return { text: `已保存浏览器会话状态（storageState）：${rawName}` };
    }
    if (mode === 'load') {
      if (!existsSync(filePath)) {
        throw new Error(`找不到已保存的浏览器状态：${rawName}`);
      }
      const parsed = JSON.parse(readFileSync(filePath, 'utf8'));
      if (Array.isArray(parsed?.cookies) && parsed.cookies.length > 0) {
        await current.context.addCookies(parsed.cookies);
      }
      if (Array.isArray(parsed?.origins) && parsed.origins.length > 0) {
        const origins = parsed.origins;
        await current.context.addInitScript((savedOrigins) => {
          for (const item of savedOrigins) {
            if (item && item.origin === window.location.origin && Array.isArray(item.localStorage)) {
              for (const kv of item.localStorage) {
                try { window.localStorage.setItem(kv.name, kv.value); } catch { /* ignore */ }
              }
            }
          }
        }, origins);
        const page = current.page;
        if (page && !page.isClosed()) {
          await page.evaluate((savedOrigins) => {
            for (const item of savedOrigins) {
              if (item && item.origin === window.location.origin && Array.isArray(item.localStorage)) {
                for (const kv of item.localStorage) {
                  try { window.localStorage.setItem(kv.name, kv.value); } catch { /* ignore */ }
                }
              }
            }
          }, origins).catch(() => {});
        }
      }
      return { text: `已加载浏览器会话状态（storageState）：${rawName}` };
    }
    throw new Error(`未知 storage_state mode：${mode}（支持 save / load / clear / list）`);
  },

  async mock_route(args, current) {
    if (current.external || current.desktop || current.externalOrigin) {
      throw new Error('mock_route 仅支持本机回环隔离会话，不能拦截外部网站或共享浏览器请求。');
    }
    const mode = String(args.mode || 'list').toLowerCase();
    current.mockRoutes ||= [];
    if (mode === 'list') {
      if (current.mockRoutes.length === 0) return { text: '当前没有活动的本地网络 Mock 规则。' };
      return {
        text: `已配置 ${current.mockRoutes.length} 条本地网络 Mock：\n`
          + current.mockRoutes.map((r, i) => `${i + 1}. [${r.method}] ${r.urlPattern} → HTTP ${r.status} (${r.contentType})`).join('\n')
      };
    }
    if (mode === 'clear') {
      current.mockRoutes.length = 0;
      return { text: '已清空全部本地网络 Mock 规则。' };
    }
    if (mode === 'add') {
      const urlPattern = String(args.urlPattern || '').trim();
      if (!urlPattern) throw new Error('mock_route(add) 需要 urlPattern（URL 子串或含 * 的通配模式）。');
      const status = Math.min(599, Math.max(100, Math.round(Number(args.status) || 200)));
      const method = String(args.method || '*').trim().toUpperCase();
      const contentType = String(args.contentType || 'application/json; charset=utf-8').trim();
      const body = args.body == null ? '' : String(args.body);
      const regex = urlPattern.includes('*')
        ? new RegExp('^' + urlPattern.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*') + '$')
        : null;
      current.mockRoutes.push({ urlPattern, regex, method, status, contentType, body });
      if (current.mockRoutes.length > 32) current.mockRoutes.shift();
      return { text: `已添加本地网络 Mock：[${method}] ${urlPattern} → HTTP ${status}` };
    }
    throw new Error(`未知 mock_route mode：${mode}（支持 add / clear / list）`);
  },

  async wait(args, current) {
    const page = pageOf(current);
    const timeout = Math.min(Math.max(Number(args.ms) || 0, 0), 15000);
    if (args.loadState) {
      const state = String(args.loadState).trim().toLowerCase();
      if (!['domcontentloaded', 'load', 'networkidle'].includes(state)) {
        throw new Error(`wait 的 loadState 必须是 domcontentloaded、load 或 networkidle（收到：${args.loadState}）。`);
      }
      try {
        await stopIfPageGone(page, () => page.waitForLoadState(state, { timeout: timeout || 8000 }), current);
      } catch (error) {
        if (current?.controlAborted) throw error;
        throw new Error(`等待页面加载状态 ${state} 超时。`);
      }
      return { text: `页面加载状态已达成：${state}` };
    }
    if (args.responseUrl) {
      const needle = String(args.responseUrl);
      let resp;
      try {
        resp = await stopIfPageGone(page, () => page.waitForResponse(
          (r) => String(r.url() || '').includes(needle),
          { timeout: timeout || 8000 }
        ), current);
      } catch (error) {
        if (current?.controlAborted) throw error;
        throw new Error(`等待匹配 ${JSON.stringify(needle)} 的响应超时。`);
      }
      const status = typeof resp?.status === 'function' ? resp.status() : '';
      const respUrl = typeof resp?.url === 'function' ? sanitizeDiagnosticUrl(resp.url()) : needle;
      return { text: `响应已完成：${status ? `HTTP ${status} ` : ''}${respUrl}` };
    }
    if (args.url) {
      const target = String(args.url);
      try {
        await stopIfPageGone(page, () => page.waitForURL((u) => {
          const href = typeof u === 'string' ? u : u.href;
          return href === target || href.includes(target);
        }, { timeout: timeout || 8000 }), current);
      } catch (error) {
        if (current?.controlAborted) throw error;
        throw new Error(`等待 URL 包含 ${JSON.stringify(target)} 超时（当前：${sanitizeDiagnosticUrl(page.url())}）。`);
      }
      return { text: `URL 已匹配：${sanitizeDiagnosticUrl(page.url())}` };
    }
    if (args.text) {
      const state = args.state === 'hidden' ? 'hidden' : 'visible';
      try {
        await stopIfPageGone(page, () => page.getByText(String(args.text)).first().waitFor({ state, timeout: timeout || 8000 }), current);
      } catch (error) {
        if (current?.controlAborted) throw error;
        throw new Error(`等待文本 ${JSON.stringify(args.text)}（${state}）超时。`);
      }
      return { text: `文本状态已达成（${state}）：${args.text}` };
    }
    if (args.selector) {
      const state = args.state === 'hidden' ? 'hidden' : 'visible';
      try {
        await stopIfPageGone(page, () => page.locator(String(args.selector)).first().waitFor({ state, timeout: timeout || 8000 }), current);
      } catch (error) {
        if (current?.controlAborted) throw error;
        throw new Error(`等待元素 ${args.selector}（${state}）超时。`);
      }
      return { text: `元素状态已达成（${state}）：${args.selector}` };
    }
    await stopIfPageGone(page, () => page.waitForTimeout(timeout || 1000), current);
    return { text: `已等待 ${timeout || 1000}ms` };
  },

  async batch(args, current) {
    refuseOffAllowlist(current);
    const steps = Array.isArray(args.steps) ? args.steps : [];
    if (steps.length === 0 || steps.length > 50) {
      throw new Error('batch 的 steps 必须是 1–50 条动作数组。');
    }
    const allowed = new Set(['click', 'dblclick', 'right_click', 'hover', 'fill', 'type', 'press',
      'select', 'check', 'uncheck', 'scroll', 'drag', 'wait', 'dialog']);
    const stopOnError = args.stopOnError !== false;
    const delayMs = Math.min(1000, Math.max(0, Math.round(Number(args.delayMs) || 0)));
    pageOf(current);
    const summary = [];

    for (let i = 0; i < steps.length; i += 1) {
      if (current.controlAborted) {
        throw new Error(`用户已停止自动控制，批量操作在 ${i}/${steps.length} 步后中止。`);
      }
      const rawStep = steps[i] && typeof steps[i] === 'object' ? steps[i] : {};
      const rawAction = String(rawStep.op || rawStep.action || '').toLowerCase();
      if (!allowed.has(rawAction)) {
        throw new Error(`batch 第 ${i + 1} 步不支持动作：${rawAction || '(空)'}`);
      }
      const stepArgs = { ...rawStep };
      let op = rawAction;
      if (rawAction === 'dblclick') {
        op = 'click';
        stepArgs.clickCount = 2;
      } else if (rawAction === 'right_click') {
        op = 'click';
        stepArgs.button = 'right';
      }
      if (current.agentControlled) {
        current.controlStatus = `批量 ${i + 1}/${steps.length}：${controlStatusLabel(op, stepArgs)}`;
        await syncControlOverlay(current, pageOf(current));
      }
      try {
        const res = await handlers[op](stepArgs, current);
        const firstLine = String(res?.text || op).split('\n')[0];
        summary.push(`${i + 1}. [OK] ${firstLine}`);
      } catch (error) {
        if (current.controlAborted) {
          throw error;
        }
        const msg = sanitizeDiagnosticText(String(error?.message || error).split('\n')[0]);
        if (stopOnError) {
          throw new Error(`批量操作第 ${i + 1}/${steps.length} 步 (${rawAction}) 失败：${msg}`);
        }
        summary.push(`${i + 1}. [ERR] ${rawAction}: ${msg}`);
      }
      if (delayMs > 0 && i + 1 < steps.length) {
        if (current.controlAborted) {
          throw new Error(`用户已停止自动控制，批量操作在 ${i + 1}/${steps.length} 步后中止。`);
        }
        const activePage = pageOf(current);
        await stopIfPageGone(activePage, () => activePage.waitForTimeout(delayMs), current, { allowNavigate: true });
      }
    }
    const header = `已完成批量操作 ${steps.length} 步\n${await describePage(current)}`;
    return attachObserveAfter(current, args, { text: `${header}\n${summary.join('\n')}` });
  },

  async record(args, current) {
    const mode = String(args.mode || 'status').toLowerCase();
    const page = current.page && !current.page.isClosed() ? current.page : null;
    if (mode === 'start') {
      const vp = page?.viewportSize() || DEFAULT_VIEWPORT;
      current.recording = {
        startedAt: Date.now(),
        width: vp.width,
        height: vp.height,
        quality: Math.min(75, Math.max(30, Math.round(Number(args.quality) || 55))),
        maxFrames: 180,
        minIntervalMs: 250,
        lastFrameAt: 0,
        capturing: false,
        frames: [],
        actions: []
      };
      if (page) {
        await captureRecordingFrame(current, 'record-start', true);
      }
      return {
        text: '已开始录制浏览器操作过程。',
        url: page ? page.url() : '',
        title: page ? await pageTitle(page) : ''
      };
    }
    if (mode === 'stop') {
      const rec = current.recording;
      if (!rec) {
        return { text: '当前没有进行中的浏览器录屏。' };
      }
      for (let wait = 0; wait < 16 && rec.capturing; wait += 1) {
        await new Promise((resolve) => setTimeout(resolve, 30));
      }
      if (page) {
        await captureRecordingFrame(current, 'record-stop', true);
      }
      current.recording = null;
      const endedAt = Date.now();
      let frames = rec.frames.slice();
      const buildPayload = (frameList) => JSON.stringify({
        version: 1,
        startedAt: rec.startedAt,
        endedAt,
        durationMs: Math.max(0, endedAt - rec.startedAt),
        viewport: { width: rec.width, height: rec.height },
        frames: frameList,
        actions: rec.actions
      });
      let serialized = buildPayload(frames);
      while (Buffer.byteLength(serialized, 'utf8') > 8 * 1024 * 1024 && frames.length > 2) {
        frames = frames.filter((_, idx) => idx === 0 || idx === frames.length - 1 || idx % 2 === 0);
        serialized = buildPayload(frames);
      }
      const outPath = args.path ? String(args.path) : join(process.cwd(), 'browser-recordings', `rec-${rec.startedAt}.replay.json`);
      mkdirSync(dirname(outPath), { recursive: true });
      writeFileSync(outPath, serialized, 'utf8');
      return {
        text: `已保存过程录像（${frames.length} 帧，${rec.actions.length} 条动作，耗时 ${Math.max(0, endedAt - rec.startedAt)}ms）\n录像文件: ${outPath}`,
        recording: {
          path: outPath,
          frames: frames.length,
          actions: rec.actions.length,
          durationMs: Math.max(0, endedAt - rec.startedAt)
        },
        url: page ? page.url() : '',
        title: page ? await pageTitle(page) : '',
        ...sessionDiagnostics(current)
      };
    }
    if (!current.recording) {
      return { text: '当前未在录制过程录像。' };
    }
    const rec = current.recording;
    return { text: `正在录制中（已采集 ${rec.frames.length} 帧，${rec.actions.length} 条动作）` };
  },

  async evaluate(args, current) {
    refuseOffAllowlist(current);
    if (!args.expression) throw new Error('evaluate 需要 expression。');
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已禁止执行页面脚本', '请由用户接管完成操作后继续。');
    if (blocked) throw new Error(blocked);
    const value = await resilientEvaluate(page, String(args.expression), undefined, current, {
      timeoutMs: Number(args.timeoutMs) || 12_000
    });
    let text = typeof value === 'string' ? value : JSON.stringify(value, null, 2);
    if (text === undefined) text = 'undefined';
    if (text.length > 8000) text = text.slice(0, 8000) + '\n…（已截断）';
    return { text };
  },

  /** 三平台事务型剪贴板富文本粘贴（备份→写入→平台粘贴→自动还原剪贴板），专治飞书/Notion/在线表格/Canvas。 */
  async paste(args, current) {
    refuseOffAllowlist(current);
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已禁止向敏感页粘贴内容', '请由用户亲自完成输入。');
    if (blocked) throw new Error(blocked);
    if (args.ref || args.selector || args.targetText || args.role) {
      const { locator, hitPosition } = await prepareTarget(current, args, 'fill', { requireHitTest: true });
      await locator.click(hitPosition ? { timeout: ACTION_TIMEOUT_MS, position: hitPosition } : { timeout: ACTION_TIMEOUT_MS });
    }
    const res = await transactionalPaste({
      page,
      text: args.text ?? '',
      html: args.html ?? '',
      desktopClipboard: desktopClipboardBridge(current),
      headless: Boolean(current.browser?.__headless ?? (headlessMode() && !current.desktop && !current.external))
    });
    await settle(page, current);
    return attachObserveAfter(current, args, {
      text: `已完成粘贴（通道=${res.mode}${res.restoredClipboard ? '，原剪贴板已还原' : ''}）\n${await describePage(current)}`
    });
  },

  /** 受安全护栏保护的直连 Stealth CDP 通道（支持 pilotStealth.status/disable/enable 与普通 CDP 命令）。 */
  async cdp(args, current) {
    refuseOffAllowlist(current);
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已禁止在敏感页执行原始 CDP', '请由用户接管完成操作。');
    if (blocked) throw new Error(blocked);
    const stealth = stealthSessionOf(current, page);
    const result = await stealth.sendCdp(args.method, args.params || {}, {
      allowProfileClear: Boolean(args.allowProfileClear)
    });
    let text = result === undefined ? 'ok' : JSON.stringify(result, null, 2);
    if (text.length > 8000) text = text.slice(0, 8000) + '\n…（已截断）';
    return { text };
  },

  /** 页内鉴权 fetch（复用页面 Cookie/CORS/SW，支持 saveAs 直接落盘二进制文件）。 */
  async fetch(args, current) {
    refuseOffAllowlist(current);
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已禁止在敏感页执行页内 fetch', '请由用户接管。');
    if (blocked) throw new Error(blocked);
    const res = await executePageFetch(page, args.url, {
      method: args.method,
      headers: args.headers,
      body: args.body,
      saveAs: args.saveAs,
      timeout: args.timeoutMs
    }, allowedFetchSaveRoots(args.workspaceRoot));
    let text = JSON.stringify(res, null, 2);
    if (text.length > 8000) text = text.slice(0, 8000) + '\n…（已截断）';
    return { text };
  },

  /** TaskSpace 归属状态机：status / adopt / release / finish({ keep })，严格保护用户自建标签不被误关。 */
  async task_space(args, current) {
    const mode = String(args.mode || 'status').toLowerCase();
    current.tabOrigins ||= new WeakMap();
    current.adoptedPages ||= new WeakSet();
    current.ownedPages ||= new Set();
    const snap = await collectTabsSnapshot(current);
    const listWithOrigin = snap.tabs.map((t) => {
      const p = current.tabs?.get(t.id);
      const origin = p ? (current.tabOrigins.get(p) || (current.ownedPages.has(p) ? 'agent' : 'unknown')) : 'unknown';
      const adopted = Boolean(p && current.adoptedPages.has(p));
      return { ...t, openedBy: origin, adopted };
    });
    if (mode === 'status') {
      const ownership = current.controlAborted ? 'agentDelegatedToUser' : (current.agentControlled ? 'agent' : 'user');
      return {
        text: JSON.stringify({ spaceId: current.id, ownership, activeTabId: snap.activeTabId, tabs: listWithOrigin }, null, 2),
        tabs: snap.tabs,
        activeTabId: snap.activeTabId
      };
    }
    if (mode === 'adopt') {
      const targetId = String(args.tabId || snap.activeTabId || '').trim();
      const targetPage = current.tabs?.get(targetId);
      if (!targetPage || targetPage.isClosed?.()) throw new Error(`找不到可接管的标签：${targetId}`);
      current.adoptedPages.add(targetPage);
      current.activeTabId = targetId;
      current.page = targetPage;
      return { text: `已接管标签 ${targetId}（受用户保护，任务结束不会自动关闭）`, activeTabId: targetId };
    }
    if (mode === 'release') {
      const targetId = String(args.tabId || snap.activeTabId || '').trim();
      const targetPage = current.tabs?.get(targetId);
      if (!targetPage) throw new Error(`找不到标签：${targetId}`);
      current.adoptedPages.delete(targetPage);
      current.ownedPages.delete(targetPage);
      current.tabOrigins.set(targetPage, 'user');
      return { text: `已将标签 ${targetId} 归还用户（保持打开，后续不自动关闭）` };
    }
    if (mode === 'finish') {
      const keepSet = new Set(Array.isArray(args.keep) ? args.keep.map(String) : []);
      const closed = [];
      const preserved = [];
      if (current.tabs) {
        for (const [id, p] of [...current.tabs.entries()]) {
          if (!p || p.isClosed?.()) continue;
          const origin = current.tabOrigins.get(p) || (current.ownedPages.has(p) ? 'agent' : 'unknown');
          const userOwned = origin !== 'agent' || current.adoptedPages.has(p);
          if (keepSet.has(id) || userOwned) {
            preserved.push({ tabId: id, reason: keepSet.has(id) ? 'kept' : 'user-protected' });
            continue;
          }
          if (current.tabs.size <= 1) {
            preserved.push({ tabId: id, reason: 'last-tab' });
            continue;
          }
          await p.close().catch(() => {});
          closed.push(id);
        }
      }
      current.agentControlled = false;
      current.controlStatus = '';
      await removeControlOverlay(current.page).catch(() => {});
      await notifyDesktopControl(current).catch(() => {});
      emitControlState(current);
      return {
        text: JSON.stringify({ finished: true, closedTabs: closed, preservedTabs: preserved }, null, 2)
      };
    }
    throw new Error(`未知 task_space mode：${mode}`);
  },

  /** 单轮多步沙箱脚本编排引擎：在一轮工具调用中执行条件分支、等待、抓取、粘贴与观测。 */
  async script(args, current) {
    const allowEval = args.allowEvaluate !== false;
    let latestShot = null;
    const ensureNotAborted = () => {
      if (current.controlAborted) {
        const err = new Error('用户已停止自动控制，脚本已立即中止。');
        err.code = 'PILOT_SCRIPT_ABORTED';
        throw err;
      }
    };
    const makeTargetArgs = (target, extra = {}) => {
      const base = { ...extra };
      if (typeof target === 'string') {
        const raw = target.trim();
        if (/^@?e\d+$/i.test(raw)) base.ref = raw.replace(/^@/, '');
        else if (raw.startsWith('text=')) base.targetText = raw.slice(5).replace(/^["']|["']$/g, '');
        else base.selector = raw;
      } else if (target && typeof target === 'object') {
        Object.assign(base, target);
      }
      return base;
    };
    const pageSdk = {
      url: async () => sanitizeDiagnosticUrl(pageOf(current).url()),
      title: async () => pageTitle(pageOf(current)),
      goto: async (url, opts = {}) => {
        ensureNotAborted();
        return handlers.navigate({ url, approvedExternal: Boolean(args.approvedExternal || opts.external) }, current);
      },
      reload: async () => { ensureNotAborted(); return handlers.reload({}, current); },
      snapshot: async (opts = {}) => {
        ensureNotAborted();
        const res = await handlers.snapshot({ aria: opts.aria === true, viewportOnly: opts.scope === 'viewport' || opts.viewportOnly === true, diff: opts.diff === true, scope: opts.scope, root: opts.root }, current);
        return res.text;
      },
      screenshot: async (opts = {}) => {
        ensureNotAborted();
        const shotPath = opts.path || args.screenshotPath;
        if (!shotPath) throw new Error('script 内 screenshot 需要可用的截图路径');
        const res = await handlers.screenshot({ path: shotPath, fullPage: Boolean(opts.fullPage), annotate: Boolean(opts.annotate) }, current);
        latestShot = res.screenshot || shotPath;
        return latestShot;
      },
      click: async (target, opts = {}) => { ensureNotAborted(); return handlers.click(makeTargetArgs(target, { label: opts.label }), current); },
      dblclick: async (target, opts = {}) => { ensureNotAborted(); return handlers.click(makeTargetArgs(target, { clickCount: 2, label: opts.label }), current); },
      hover: async (target, opts = {}) => { ensureNotAborted(); return handlers.hover(makeTargetArgs(target, { label: opts.label }), current); },
      fill: async (target, text, opts = {}) => { ensureNotAborted(); return handlers.fill(makeTargetArgs(target, { text: String(text ?? ''), submit: Boolean(opts.submit) }), current); },
      selectOption: async (target, values) => { ensureNotAborted(); return handlers.select(makeTargetArgs(target, { values: Array.isArray(values) ? values : [String(values)] }), current); },
      press: async (targetOrKey, maybeKey) => {
        ensureNotAborted();
        if (maybeKey !== undefined) {
          await handlers.click(makeTargetArgs(targetOrKey), current);
          return handlers.press({ key: String(maybeKey) }, current);
        }
        return handlers.press({ key: String(targetOrKey) }, current);
      },
      scroll: async (direction = 'down', amount) => { ensureNotAborted(); return handlers.scroll({ direction, amount }, current); },
      waitForURL: async (url, opts = {}) => { ensureNotAborted(); return handlers.wait({ url: String(url), ms: opts.timeout || 10_000 }, current); },
      waitForSelector: async (selector, opts = {}) => { ensureNotAborted(); return handlers.wait({ selector: String(selector), state: opts.state || 'visible', ms: opts.timeout || 10_000 }, current); },
      waitForLoadState: async (loadState = 'load', opts = {}) => { ensureNotAborted(); return handlers.wait({ loadState, ms: opts.timeout || 10_000 }, current); },
      waitForTimeout: async (ms) => { ensureNotAborted(); return handlers.wait({ ms: Number(ms) || 100 }, current); },
      waitForEvent: async (eventName, opts = {}) => {
        ensureNotAborted();
        const name = String(eventName || '');
        if (!['popup', 'download'].includes(name)) throw new Error(`waitForEvent 仅支持 popup / download，不支持：${name}`);
        const timeout = Math.max(500, Math.min(30_000, Number(opts.timeout) || 15_000));
        const ev = await pageOf(current).waitForEvent(name, { timeout });
        if (name === 'popup') {
          attachPage(current, ev, { owned: true });
          return { tabId: current.activeTabId, url: sanitizeDiagnosticUrl(ev.url()) };
        }
        return { url: sanitizeDiagnosticUrl(ev.url()), suggestedFilename: ev.suggestedFilename?.() || '' };
      },
      acceptDialog: async (promptText) => handlers.dialog({ accept: true, promptText: promptText ?? '' }, current),
      dismissDialog: async () => handlers.dialog({ accept: false }, current),
      mouse: {
        move: async (x, y) => { ensureNotAborted(); refuseOffAllowlist(current); await movePointerSmoothly(pageOf(current), x, y, current, { stepDelayMs: 2 }); },
        click: async (x, y, opts = {}) => { ensureNotAborted(); return handlers.click({ x, y, button: opts.button, clickCount: opts.clickCount, label: opts.label }, current); },
        wheel: async (dx, dy) => { ensureNotAborted(); refuseOffAllowlist(current); await pageOf(current).mouse.wheel(Number(dx) || 0, Number(dy) || 0); }
      },
      keyboard: {
        press: async (key) => { ensureNotAborted(); refuseOffAllowlist(current); await pageOf(current).keyboard.press(String(key)); },
        type: async (text) => { ensureNotAborted(); refuseOffAllowlist(current); await pageOf(current).keyboard.type(String(text)); },
        insertText: async (text) => { ensureNotAborted(); refuseOffAllowlist(current); await pageOf(current).keyboard.insertText(String(text)); },
        paste: async (input) => {
          ensureNotAborted();
          const payload = typeof input === 'string' ? { text: input } : (input || {});
          return handlers.paste(payload, current);
        }
      },
      fetch: async (url, opts = {}) => {
        ensureNotAborted();
        refuseOffAllowlist(current);
        const page = pageOf(current);
        const blocked = sensitiveMessage(page, '已禁止在敏感页执行页内 fetch', '');
        if (blocked) throw new Error(blocked);
        return executePageFetch(page, url, opts, allowedFetchSaveRoots(args.workspaceRoot));
      },
      evaluate: async (fnOrExpr, arg) => {
        ensureNotAborted();
        refuseOffAllowlist(current);
        if (!allowEval) throw new Error('当前子代理脚本禁止调用 page.evaluate()');
        const page = pageOf(current);
        const blocked = sensitiveMessage(page, '已禁止在敏感页执行页面脚本', '');
        if (blocked) throw new Error(blocked);
        return resilientEvaluate(page, fnOrExpr, arg, current, { timeoutMs: 12_000 });
      },
      cdp: async (method, params = {}) => {
        ensureNotAborted();
        refuseOffAllowlist(current);
        if (!allowEval) throw new Error('当前子代理脚本禁止调用 page.cdp()');
        const page = pageOf(current);
        const blocked = sensitiveMessage(page, '已禁止在敏感页执行原始 CDP', '');
        if (blocked) throw new Error(blocked);
        return stealthSessionOf(current, page).sendCdp(method, params, { allowProfileClear: false });
      }
    };
    const taskSdk = {
      spaceId: current.id,
      tabs: async () => (await collectTabsSnapshot(current)).tabs,
      newPage: async (url) => handlers.new_tab({ url, approvedExternal: Boolean(args.approvedExternal) }, current),
      switchTab: async (tabId) => handlers.switch_tab({ tabId }, current),
      adopt: async (tabId) => handlers.task_space({ mode: 'adopt', tabId }, current),
      release: async (tabId) => handlers.task_space({ mode: 'release', tabId }, current),
      finish: async (opts = {}) => handlers.task_space({ mode: 'finish', keep: opts.keep || [] }, current)
    };
    const ran = await runSandboxedBrowserScript({
      script: args.script,
      task: taskSdk,
      page: pageSdk,
      timeoutMs: Number(args.timeoutMs) || 60_000,
      isAborted: () => Boolean(current.controlAborted || current.dead)
    });
    return {
      text: `${ran.text}\n${await describePage(current)}`,
      ...(latestShot ? { screenshot: latestShot } : {})
    };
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
    return { text: current.agentControlled ? `已开启控制锁定：${current.controlStatus}` : '已释放控制锁定' };
  },

  async 'stop-control'(args, current) {
    await triggerControlStop(current, args.source || 'ui');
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

  // ---- 镜像与窗口控制 -------------------------------------------------------------------
  async 'mirror-start'(args, current) {
    current.mirrorWidth = Math.min(1920, Math.max(320, Math.round(Number(args.maxWidth) || DEFAULT_MIRROR_WIDTH)));
    current.mirrorQuality = Math.min(90, Math.max(20, Math.round(Number(args.quality) || DEFAULT_MIRROR_QUALITY)));
    current.mirror = true;
    current.capture = args.capture !== false;
    if (current.capture) {
      await ensureScreencast(current);
      await publishSnapshot(current);
    } else {
      clearMirrorRefresh(current);
      await stopScreencast(current);
    }
    await reportNavigation(current, current.page && !current.page.isClosed() ? current.page.url() : '');
    return { text: current.capture ? '镜像已开启' : '截图已暂停' };
  },

  async 'mirror-stop'(args, current) {
    current.mirror = false;
    clearMirrorRefresh(current);
    await stopScreencast(current);
    return { text: '镜像已停止' };
  },

  async focus(args, current) {
    await pageOf(current).bringToFront();
    return { text: '已置前' };
  }
};

const AGENT_DRIVING_OPS = new Set([
  'navigate', 'new_tab', 'reload', 'back', 'forward', 'click', 'hover', 'fill', 'fill_form', 'type', 'press',
  'paste', 'select', 'check', 'uncheck', 'scroll', 'drag', 'dialog', 'batch', 'script', 'upload', 'download',
  'evaluate', 'cdp', 'fetch', 'task_space', 'switch_tab', 'close_tab', 'resize', 'emulate'
]);

const CONTROL_ONLY_OPS = new Set([
  'mirror-start', 'mirror-stop', 'focus', 'clear-overlay', 'invalidate-refs', 'control-state', 'stop-control', 'stop'
]);

function controlStatusLabel(op, request) {
  const target = request.ref || request.selector || request.targetText || request.role
    || (Number.isFinite(Number(request.x)) ? `(${request.x},${request.y})` : '');
  const suffix = target ? ` ${String(target).slice(0, 32)}` : '';
  switch (op) {
    case 'navigate': return '打开页面';
    case 'new_tab': return '新建标签';
    case 'reload': return '刷新页面';
    case 'back': return '返回上一页';
    case 'forward': return '前进下一页';
    case 'click': return `点击${suffix}`;
    case 'hover': return `悬停${suffix}`;
    case 'fill': return `填写${suffix}`;
    case 'fill_form': return `填写表单（${Array.isArray(request.fields) ? request.fields.length : 0} 项）`;
    case 'type': return `输入${suffix}`;
    case 'press': return `按键 ${String(request.key || '')}`.trim();
    case 'select': return `选择${suffix}`;
    case 'check': return `勾选${suffix}`;
    case 'uncheck': return `取消勾选${suffix}`;
    case 'scroll': return `滚动 ${String(request.direction || '页面')}`;
    case 'drag': return `拖拽${suffix}`;
    case 'dialog': return '预设弹窗处理';
    case 'batch': return `批量执行 ${Array.isArray(request.steps) ? request.steps.length : 0} 步`;
    case 'script': return '执行编排脚本';
    case 'paste': return `粘贴内容${suffix}`;
    case 'cdp': return `执行 CDP ${String(request.method || '').slice(0, 32)}`.trim();
    case 'fetch': return '执行页内请求';
    case 'task_space': return `管理任务空间 (${String(request.mode || 'status')})`;
    case 'upload': return `上传文件${suffix}`;
    case 'download': return `下载文件${suffix}`;
    case 'evaluate': return '执行检查脚本';
    case 'switch_tab': return '切换标签';
    case 'close_tab': return '关闭标签';
    case 'resize': return '调整视口';
    case 'emulate': return `切换模拟环境${request.device ? ` ${String(request.device)}` : ''}`.trim();
    default: return '正在自动执行操作';
  }
}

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
          if (existing.persistent && persistentContextState?.context === existing.context) {
            persistentContextState.inUse = false;
            persistentContextState = null;
          }
          await existing.context.close();
        }
      } catch {
        // 浏览器已退出
      }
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
  if (request.userInitiated && op === 'navigate' && !loopbackOrigin(request.url)) {
    request.approvedExternal = true;
  }
  let current;
  const existing = sessions.get(request.session);
  // 外部 CDP 会话本身就是用户的真实浏览器，不再另开隔离上下文。
  const switchingToExternal = op === 'navigate' && request.approvedExternal && !existing?.externalOrigin && !existing?.external;
  const switchingBackToLocal = Boolean(request.userInitiated && op === 'navigate' && loopbackOrigin(request.url)
    && existing?.externalOrigin && !existing.external && !existing.desktop);
  if (switchingToExternal || switchingBackToLocal) {
    // 切换上下文前先校验外网目标，避免无效/被拒地址把用户当前本机标签误关。
    if (switchingToExternal && !await publicHttps(request.url, undefined, HOST_RULES)) {
      throw new Error(externalBlockedReason(request.url));
    }
    // 外网/本地上下文切换：无损迁移录屏与镜像订阅态，避免用户在访问外网后无法切回本机开发地址。
    const carriedRecording = existing?.recording || null;
    const carriedMirror = Boolean(existing?.mirror || mirrorRequested.has(request.session));
    const carriedCapture = existing ? existing.capture !== false : mirrorCapture.get(request.session) !== false;
    const carriedWidth = existing?.mirrorWidth || DEFAULT_MIRROR_WIDTH;
    const carriedQuality = existing?.mirrorQuality || DEFAULT_MIRROR_QUALITY;
    if (existing && !existing.desktop) {
      existing.recording = null;
      existing.dead = true;
      clearMirrorRefresh(existing);
      await stopScreencast(existing).catch(() => {});
      if (existing.persistent && persistentContextState?.context === existing.context) {
        persistentContextState = null;
      }
      sessions.delete(request.session);
      await existing.context.close().catch(() => {});
    }
    current = switchingToExternal
      ? await createLocalSession(request.session, await getBrowser(), { externalSession: true })
      : await createSession(request.session);
    current.recording = carriedRecording;
    current.mirror = carriedMirror;
    current.capture = carriedCapture;
    current.mirrorWidth = carriedWidth;
    current.mirrorQuality = carriedQuality;
    if (current.mirror && current.capture !== false) {
      await ensureScreencast(current);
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
    current.agentControlled = true;
    current.controlStatus = status;
    if (newlyActivated) {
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
        if (result.url === undefined || result.title === undefined || result.loading === undefined
          || result.canGoBack === undefined || result.canGoForward === undefined) {
          const meta = await pageMetadata(current);
          if (!result.url && meta.url) result.url = meta.url;
          if (result.title === undefined) result.title = meta.title;
          if (result.loading === undefined) result.loading = meta.loading;
          if (result.canGoBack === undefined) result.canGoBack = meta.canGoBack;
          if (result.canGoForward === undefined) result.canGoForward = meta.canGoForward;
        }
        if (result.consoleErrors === undefined) {
          const diag = sessionDiagnostics(current);
          result.consoleErrors = diag.consoleErrors;
          result.failedRequests = diag.failedRequests;
          result.blockedOrigins = diag.blockedOrigins;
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
  if (request.op === 'stop-control' || request.op === 'stop') {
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
  registerLocalTab,
  resolveTargetLocator,
  scopedDiagnosticEntries,
  sessionDiagnostics,
  settle,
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

const invokedDirectly = isInvokedDirectly();
if (!invokedDirectly) {
  // 测试只借用快照脚本，不占用标准输入。
} else {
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
    if (persistentContextState?.context) {
      await persistentContextState.context.close().catch(() => {});
      persistentContextState = null;
    }
    for (const slot of ['default', 'headed']) {
      const browser = managedBrowsers[slot] ? await managedBrowsers[slot] : null;
      if (browser) await browser.close();
    }
  } catch {
    // 退出时忽略
  }
  process.exit(0);
});
process.on('unhandledRejection', (error) => {
  process.stderr.write('unhandledRejection: ' + String(error && error.stack ? error.stack : error) + '\n');
});
send({ id: 0, ok: true, text: 'ready' });
}
