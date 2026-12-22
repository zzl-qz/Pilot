// Chromium 发现、沙箱降级、桌面/外部 CDP 连接与持久化档案启动器（从 browser-sidecar 拆出）。
import { existsSync, mkdirSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import {
  buildChromiumLaunchArgs, hostDecision, isBareIpAddress, isLinkLocalOrMetadataHost, isPrivateLanIpv4, normalizeHost
} from './browser-policy.mjs';
import { DEFAULT_VIEWPORT } from './sidecar-helpers.mjs';

export function createBrowserLauncher(ctx) {
  const { EXTERNAL_CDP, HOST_RULES, managedBrowsers, require, sessions } = ctx;
  let playwright = null;
  let desktopPromise = null;
  let externalPromise = null;
  let persistentContextState = null;
  const attachPage = (...a) => ctx.attachPage(...a);
  const clearMirrorRefresh = (...a) => ctx.clearMirrorRefresh(...a);
  const send = (...a) => ctx.send(...a);
  const stopScreencast = (...a) => ctx.stopScreencast(...a);

  function loadPlaywright() {
    if (!playwright) {
      playwright = require('playwright-core');
    }
    return playwright;
  }

  /** 打开外网或私有局域网被拒时按主机清单与红线区分原因，否则模型分不清是清单外还是网址本身不合格。 */
  function externalBlockedReason(value) {
    let parsed;
    try {
      parsed = new URL(value);
    } catch {
      return '目标不是可访问的公开 HTTPS 域名或受控 RFC1918 私有局域网地址';
    }
    if (parsed.username || parsed.password) {
      return '目标 URL 不允许包含用户名或密码凭据';
    }
    const host = normalizeHost(parsed.hostname);
    if (isLinkLocalOrMetadataHost(host)) {
      return `已拦截受保护的云元数据或链路本地地址：${host}`;
    }
    const decision = hostDecision(host, HOST_RULES);
    if (decision === 'deny') return `主机 ${host} 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开`;
    if (isPrivateLanIpv4(host)) {
      return `私有局域网地址 ${host} 未在放行清单（PILOT_BROWSER_ALLOW_HOSTS）中且未经本次审批，不能打开`;
    }
    if (isBareIpAddress(host)) {
      return `已拒绝未授权的公网或非 RFC1918 裸 IP 地址：${host}`;
    }
    if (decision === 'blocked') return `主机 ${host} 不在放行清单（PILOT_BROWSER_ALLOW_HOSTS）里，不能打开`;
    return '目标不是可访问的公开 HTTPS 域名';
  }

  function candidateExecutables() {
    const list = [];
    if (process.env.PILOT_BROWSER_PATH) list.push(process.env.PILOT_BROWSER_PATH);
    const bundled = [];
    try {
      bundled.push(loadPlaywright().chromium.executablePath());
    } catch (ignored) { /* 没装 Playwright 自带 Chromium 就继续找系统浏览器 */ void ignored; }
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
    } catch (ignored) { /* 忽略受限 proc 读取 */ void ignored; }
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

  async function launchWithSandboxFallback(executables, failurePrefix, starter) {
    const failures = [];
    for (const executablePath of executables) {
      const initialArgs = launchArgs(false);
      const attempts = initialArgs.includes('--no-sandbox')
        ? [initialArgs]
        : [initialArgs, launchArgs(true)];
      for (let idx = 0; idx < attempts.length; idx++) {
        try {
          return await starter(executablePath, attempts[idx]);
        } catch (error) {
          if (idx === 0 && attempts.length > 1 && isSandboxLaunchFailure(error)) {
            continue;
          }
          failures.push(`${executablePath}: ${String(error.message || error).split('\n')[0]}`);
          break;
        }
      }
    }
    throw new Error(failurePrefix + failures.join('；'));
  }

  async function launchManagedBrowser({ headless, onDisconnect }) {
    const { chromium } = loadPlaywright();
    const executables = candidateExecutables();
    if (executables.length === 0) {
      let expected = '';
      try { expected = chromium.executablePath(); } catch (ignored) { /* playwright-core 不可用时不强求给出期望路径 */ void ignored; }
      throw new Error(`没有找到可用的内置 Chromium${expected ? `（期望位置：${expected}）` : ''}。首次启动会自动下载完整版 Chromium（约 400MB）；也可以用 PILOT_BROWSER_PATH 指向已有的浏览器可执行文件。`);
    }
    return launchWithSandboxFallback(executables, '浏览器启动失败：', async (executablePath, args) => {
      const browser = await chromium.launch({
        executablePath,
        headless,
        args,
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
    });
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
    await ctx.handlers.resize(viewport, current);
    return { created, page };
  }

  async function launchPersistentContextManaged(profileDir, { headless, contextOptions }) {
    const { chromium } = loadPlaywright();
    const executables = candidateExecutables();
    if (executables.length === 0) {
      let expected = '';
      try { expected = chromium.executablePath(); } catch (ignored) { /* playwright-core 不可用时不强求给出期望路径 */ void ignored; }
      throw new Error(`没有找到可用的内置 Chromium${expected ? `（期望位置：${expected}）` : ''}。`);
    }
    mkdirSync(profileDir, { recursive: true });
    return launchWithSandboxFallback(executables, '持久档案上下文启动失败：', async (executablePath, args) => {
      const context = await chromium.launchPersistentContext(profileDir, {
        executablePath,
        headless,
        args,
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
    });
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

  async function closeAll() {
    if (persistentContextState?.context) {
      await persistentContextState.context.close().catch(() => {});
      persistentContextState = null;
    }
    for (const slot of ['default', 'headed']) {
      const browser = managedBrowsers[slot] ? await managedBrowsers[slot] : null;
      if (browser) await browser.close();
    }
  }

  return {
    loadPlaywright, externalBlockedReason, candidateExecutables, detectLinuxContainerOrUsernsDisabled,
    launchArgs, isSandboxLaunchFailure, headlessMode, launchManagedBrowser, cachedBrowser,
    getBrowser, getHeadedBrowser, readDesktop, connectDesktop, connectExternal, waitForDesktopPage,
    desktopRequest, desktopTabsForSession, openDesktopTab, openAndAttachDesktopTab,
    launchPersistentContextManaged, buildLocalContextOptions, closeAll,
    getPresentHeaded: () => presentHeaded, setPresentHeaded: (v) => { presentHeaded = v; },
    getPersistentContextState: () => persistentContextState, setPersistentContextState: (v) => { persistentContextState = v; },
    resetExternalConnection: () => { externalPromise = null; }
  };
}
