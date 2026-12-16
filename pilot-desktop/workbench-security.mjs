const DEFAULT_WORKBENCH_PORT = '9999';

export function workbenchAddress(value) {
  let url;
  try { url = new URL(value); } catch { /* 由下面的校验给出统一提示 */ }
  if (!url || !['http:', 'https:'].includes(url.protocol) || url.username || url.password) {
    throw new Error('Pilot 工作台地址必须是无用户名密码的 HTTP 或 HTTPS 地址');
  }
  return url;
}

/** 自动开窗传入实际 URL，独立启动时可沿用服务端端口。 */
export function configuredWorkbenchUrl({ PILOT_URL, SERVER_PORT } = process.env) {
  if (PILOT_URL?.trim()) return workbenchAddress(PILOT_URL).href;
  const port = SERVER_PORT?.trim() || DEFAULT_WORKBENCH_PORT;
  if (!/^\d+$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
    throw new Error('独立启动 Pilot 桌面时，SERVER_PORT 必须为 1 至 65535，或通过 PILOT_URL 指定服务地址');
  }
  return workbenchAddress(`http://127.0.0.1:${port}`).href;
}

/**
 * 抽取工作台控制令牌并清理 URL 查询参数：优先使用私有环境变量 {@code PILOT_CONTROL_TOKEN}，
 * 兼容旧版 {@code ?controlToken=} 并将该参数从实际加载 URL 中剥离，避免令牌落入历史记录或错误页。
 */
export function extractWorkbenchBootstrap(rawUrl, env = process.env) {
  const parsed = workbenchAddress(rawUrl);
  const queryToken = parsed.searchParams.get('controlToken')?.trim() || '';
  if (parsed.searchParams.has('controlToken')) parsed.searchParams.delete('controlToken');
  const envToken = typeof env?.PILOT_CONTROL_TOKEN === 'string' ? env.PILOT_CONTROL_TOKEN.trim() : '';
  return { url: parsed.href, controlToken: envToken || queryToken };
}

/** 在加载工作台前将控制令牌写入 Electron 会话的 HttpOnly SameSite=Strict Cookie，不经 URL 传递。 */
export async function installLocalControlCookie(electronSession, origin, controlToken) {
  if (!controlToken || !electronSession?.cookies?.set) return false;
  await electronSession.cookies.set({
    url: origin,
    name: 'PILOT_LOCAL_GUARD',
    value: controlToken,
    path: '/',
    httpOnly: true,
    sameSite: 'strict',
    secure: origin.startsWith('https:')
  });
  return true;
}

/** 工作台与普通网页分开：窗口、主框架和 Chromium 实际 origin 必须同时可信。 */
export function workbenchOrigin(value) {
  return workbenchAddress(value).origin;
}

export function isWorkbenchUrl(value, appUrl) {
  try { return workbenchOrigin(value) === workbenchOrigin(appUrl); }
  catch { return false; }
}

export function trustedWorkbench(event, window, appUrl, options = {}) {
  try {
    if (!window || window.isDestroyed()) return false;
    const contents = window.webContents;
    const frame = event?.senderFrame;
    if (!contents || contents.isDestroyed() || event?.sender !== contents) return false;
    if (typeof options.resolveWindow === 'function' && options.resolveWindow(event.sender) !== window) return false;
    if (!frame || frame.detached || frame !== contents.mainFrame) return false;
    const expectedOrigin = workbenchOrigin(appUrl);
    if (frame.origin !== expectedOrigin) return false;
    if (typeof frame.url === 'string' && !isWorkbenchUrl(frame.url, appUrl)) return false;
    return isWorkbenchUrl(contents.getURL(), appUrl);
  } catch { return false; }
}

/** 校验悬浮提醒窗 IPC：必须来自当前存活的提醒窗主框架且仍处于内置 data:text/html 文档。 */
export function trustedAlertFrame(event, alertContents, options = {}) {
  try {
    if (!alertContents || alertContents.isDestroyed?.()) return false;
    if (event?.sender !== alertContents) return false;
    if (typeof options.resolveWindow === 'function') {
      const owner = options.resolveWindow(event.sender);
      if (!owner || owner.isDestroyed?.() || owner.webContents !== alertContents) return false;
    }
    const frame = event?.senderFrame;
    if (!frame || frame.detached || frame !== alertContents.mainFrame) return false;
    const currentUrl = typeof alertContents.getURL === 'function' ? alertContents.getURL() : '';
    if (!currentUrl.startsWith('data:text/html')) return false;
    if (typeof frame.url === 'string' && !frame.url.startsWith('data:text/html')) return false;
    return true;
  } catch { return false; }
}

const denied = () => ({ ok: false, error: '此操作只能从 Pilot 工作台主页面发起', code: 'UNTRUSTED_WORKBENCH' });

/** 全部接收和推送复用此入口；异步结果返回前重新校验，防止页面在等待期间离开。 */
export function workbenchIpc(ipcMain, getWindow, appUrl, options = {}) {
  const trusted = event => trustedWorkbench(event, getWindow(), appUrl, options);
  const current = () => {
    try {
      const contents = getWindow()?.webContents;
      return trusted({ sender: contents, senderFrame: contents?.mainFrame });
    } catch { return false; }
  };
  return {
    trusted,
    current,
    handle(channel, handler) {
      ipcMain.handle(channel, async (event, ...args) => {
        if (!trusted(event)) return denied();
        try {
          const value = await handler(event, ...args);
          return trusted(event) ? value : denied();
        } catch (error) {
          if (!trusted(event)) return denied();
          throw error;
        }
      });
    },
    on(channel, handler) {
      ipcMain.on(channel, (event, ...args) => {
        if (trusted(event)) handler(event, ...args);
      });
    },
    send(channel, ...args) {
      try {
        const window = getWindow();
        const sender = window?.webContents;
        const senderFrame = sender?.mainFrame;
        if (!trustedWorkbench({ sender, senderFrame }, window, appUrl, options)) return false;
        // 绑定刚刚校验过的框架，不能在导航切换期间转发给新的主文档。
        senderFrame.send(channel, ...args);
        return true;
      } catch { return false; }
    }
  };
}

/** 只限制工作台；普通浏览器页依旧可以访问 HTTP(S) 网站。 */
export function installWorkbenchNavigation(contents, appUrl, { openPage, notify } = {}) {
  const guard = (event, { redirect = false, urlArg = '', isMainFrameArg } = {}) => {
    const url = event?.url || urlArg;
    const mainFrame = event?.isMainFrame ?? isMainFrameArg ?? true;
    if (isWorkbenchUrl(url, appUrl) || (!mainFrame && ['about:blank', 'about:srcdoc'].includes(url))) return;
    event.preventDefault();
    // 子框架和重定向不自动创建标签，避免恶意页面通过循环请求制造窗口。
    if (mainFrame && !redirect && ['http:', 'https:'].includes(safeProtocol(url))) openPage?.(url);
    else if (mainFrame) notify?.('已阻止工作台离开可信地址；请直接打开目标网页链接');
  };
  contents.on('will-frame-navigate', event => guard(event));
  contents.on('will-navigate', (event, url) => guard(event, { urlArg: url }));
  contents.on('will-redirect', (event, url, _isInPlace, isMainFrame) => {
    guard(event, { redirect: true, urlArg: url, isMainFrameArg: isMainFrame });
  });
  contents.setWindowOpenHandler(({ url }) => {
    if (['http:', 'https:'].includes(safeProtocol(url))) {
      openPage?.(url);
    } else {
      notify?.('该链接类型不受支持，请使用 HTTP 或 HTTPS 网页地址');
    }
    return { action: 'deny' };
  });
}

/** 禁止无工作台职责的宿主容器窗口发生任意导航或弹窗。 */
export function installIsolatedNavigation(contents) {
  if (!contents) return;
  const block = event => event?.preventDefault?.();
  contents.on?.('will-frame-navigate', block);
  contents.on?.('will-navigate', block);
  contents.on?.('will-redirect', block);
  contents.setWindowOpenHandler?.(() => ({ action: 'deny' }));
}

function safeProtocol(value) {
  try {
    const url = new URL(value);
    return url.username || url.password ? '' : url.protocol;
  } catch { return ''; }
}

/** 校验外部网页地址：仅放行无凭据的 HTTP / HTTPS URL，拒绝 file/javascript/data 等协议。 */
export function validateExternalHttpUrl(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.trim()) return null;
  try {
    const url = new URL(rawUrl.trim());
    if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) return null;
    return url.href;
  } catch {
    return null;
  }
}
