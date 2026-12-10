/**
 * Pilot 自研「零 Runtime.enable 隐身直连 CDP 适配层」（Pilot Stealth CDP Adapter）。
 *
 * 行业痛点：标准 Playwright/Puppeteer 会自动调用主世界 Runtime.enable，强风控站点（Cloudflare/DataDome/Akamai）
 * 通过 console.log(new Error()) / getter 序列化侧信道毫秒级识破自动化。
 *
 * 我们的自研实现：
 * 1. 独立维护页级直连 CDPSession，隐身模式下绝不调用 Runtime.enable；
 * 2. 通过 Page.getFrameTree + Page.createIsolatedWorld 惰性创建隔离世界并缓存 executionContextId，
 *    所有快照采集、探针读取与只读脚本均在隔离世界通过 Runtime.evaluate(contextId) 执行，主世界零泄漏；
 * 3. 提供显式 stealth 开关（对标 egoAutomated.disable），需要深度调试控制台对象时才显式关闭隐身；
 * 4. 统一修正 UA 与 Client Hints（清理 HeadlessChrome 与 Electron/ 指纹泄露），并经安全守卫执行原始 CDP。
 */

import { checkCdpCommandSafety } from './script-runner.mjs';

const ISOLATED_WORLD_NAME = 'pilot_stealth_iso';

/** 规范化隐身 UA：去除 HeadlessChrome 与 Electron/ 版本特征，保持 Chrome 主版本一致。 */
export function normalizeStealthUserAgent(rawUa) {
  const input = String(rawUa || '').trim();
  if (!input) return '';
  return input
    .replace(/\bHeadlessChrome\//g, 'Chrome/')
    .replace(/\s+Electron\/[0-9.]+/g, '')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/** 构造与 UA 一致的 Client Hints 元数据，防止 navigator.userAgentData 暴露 Headless/Electron。 */
export function buildStealthUserAgentMetadata(cleanUa, platform = process.platform) {
  const chromeMatch = /Chrome\/(\d+)\.(\d+\.\d+\.\d+)/.exec(cleanUa || '');
  const major = chromeMatch ? chromeMatch[1] : '136';
  const full = chromeMatch ? `${major}.${chromeMatch[2]}` : '136.0.0.0';
  const platformName = platform === 'darwin' ? 'macOS' : platform === 'win32' ? 'Windows' : 'Linux';
  return {
    brands: [
      { brand: 'Chromium', version: major },
      { brand: 'Google Chrome', version: major },
      { brand: 'Not.A/Brand', version: '24' }
    ],
    fullVersionList: [
      { brand: 'Chromium', version: full },
      { brand: 'Google Chrome', version: full },
      { brand: 'Not.A/Brand', version: '24.0.0.0' }
    ],
    fullVersion: full,
    platform: platformName,
    platformVersion: platform === 'darwin' ? '15.0.0' : platform === 'win32' ? '15.0.0' : '6.8.0',
    architecture: process.arch === 'arm64' ? 'arm' : 'x86',
    model: '',
    mobile: false
  };
}

/** 注入文档初始化脚本：仅当 Blink 未原生关闭 navigator.webdriver 时在原型链修正，避免在 navigator 实例留下自有属性篡改痕迹；同时清理残余 cdc_ 标记。 */
export const STEALTH_INIT_SCRIPT = `(() => {
  try {
    if (navigator.webdriver === true) {
      const proto = Object.getPrototypeOf(navigator);
      if (proto && Object.prototype.hasOwnProperty.call(proto, 'webdriver')) {
        Object.defineProperty(proto, 'webdriver', { get: () => false, configurable: true });
      }
    }
  } catch {}
  try {
    for (const key of Object.keys(window)) {
      if (/^cdc_[a-z0-9_]+$/i.test(key)) {
        try { delete window[key]; } catch {}
      }
    }
  } catch {}
})();`;

/**
 * 页级隐身 CDP 会话管理器：
 * - 零 Runtime.enable 惰性隔离世界求值（evaluateIsolated）
 * - 支持显式切换隐身/调试态（setStealthEnabled）
 * - 受安全策略保护的直连 CDP 通道（sendCdp）
 */
export class StealthCdpSession {
  constructor(page, context, options = {}) {
    this.page = page;
    this.context = context;
    this.externalTransport = options.transport || null;
    this.stealth = options.stealth !== false;
    this.cdp = null;
    this.worlds = new Map();
    this.runtimeEnabled = false;
    this.uaApplied = false;
    this.closed = false;
  }

  async ensureSession() {
    if (this.closed || (this.page && this.page.isClosed?.())) {
      throw new Error('页面已关闭，无法建立 CDP 会话');
    }
    if (this.cdp) return this.cdp;
    if (this.externalTransport) {
      this.cdp = this.externalTransport;
    } else {
      if (!this.context || typeof this.context.newCDPSession !== 'function') {
        throw new Error('当前浏览器后端不支持直连 CDP 会话');
      }
      this.cdp = await this.context.newCDPSession(this.page);
    }
    const cdp = this.cdp;
    // 仅启用 Page 域用于 frame 生命周期失效通知，绝不在隐身模式下调用 Runtime.enable。
    await cdp.send('Page.enable').catch(() => {});
    cdp.on?.('Page.frameNavigated', (evt) => {
      const fid = evt?.frame?.id;
      if (fid) this.worlds.delete(fid);
      else this.worlds.clear();
    });
    cdp.on?.('Page.frameDetached', (evt) => {
      if (evt?.frameId) this.worlds.delete(evt.frameId);
    });
    this.page?.once?.('close', () => { this.closed = true; this.worlds.clear(); this.cdp = null; });
    return cdp;
  }

  /** 应用去 Electron/Headless 特征的 UA 与 Client Hints，并注入防检测文档脚本。 */
  async applyAntiFingerprint(platform = process.platform) {
    if (this.uaApplied) return;
    const cdp = await this.ensureSession();
    try {
      const version = await cdp.send('Browser.getVersion').catch(() => null);
      const rawUa = version?.userAgent || '';
      const cleanUa = normalizeStealthUserAgent(rawUa);
      if (cleanUa && cleanUa !== rawUa) {
        await cdp.send('Emulation.setUserAgentOverride', {
          userAgent: cleanUa,
          userAgentMetadata: buildStealthUserAgentMetadata(cleanUa, platform)
        }).catch(() => {});
      }
      await cdp.send('Page.addScriptToEvaluateOnNewDocument', { source: STEALTH_INIT_SCRIPT }).catch(() => {});
      this.uaApplied = true;
    } catch {
      // 某些受限目标不支持 Browser.getVersion 时跳过
    }
  }

  /** 显式切换隐身模式：关闭隐身后允许 Runtime.enable 以便读取深层控制台对象。 */
  async setStealthEnabled(enabled) {
    const next = Boolean(enabled);
    this.stealth = next;
    if (next && this.runtimeEnabled && this.cdp) {
      await this.cdp.send('Runtime.disable').catch(() => {});
      this.runtimeEnabled = false;
    }
    return { stealth: this.stealth, runtimeEnabled: this.runtimeEnabled };
  }

  async resolveMainFrameId() {
    const cdp = await this.ensureSession();
    const { frameTree } = await cdp.send('Page.getFrameTree');
    const frameId = frameTree?.frame?.id;
    if (!frameId) throw new Error('无法解析主文档 frameId');
    return frameId;
  }

  async ensureIsolatedWorld(frameId = null) {
    const cdp = await this.ensureSession();
    const fid = frameId || await this.resolveMainFrameId();
    const cached = this.worlds.get(fid);
    if (cached) return { frameId: fid, contextId: cached };
    const created = await cdp.send('Page.createIsolatedWorld', {
      frameId: fid,
      worldName: ISOLATED_WORLD_NAME,
      grantUniveralAccess: false
    });
    const contextId = created?.executionContextId;
    if (!Number.isInteger(contextId)) {
      throw new Error('创建隔离执行世界失败');
    }
    this.worlds.set(fid, contextId);
    return { frameId: fid, contextId };
  }

  /**
   * 零 Runtime.enable 隔离世界求值：
   * 全程不向主世界注入变量、不激活主世界 Runtime.enable，自动处理帧切换导致的 context 失效重试。
   */
  async evaluateIsolated(expression, { frameId = null, awaitPromise = true, timeoutMs = 10_000 } = {}) {
    const cdp = await this.ensureSession();
    const runOnce = async () => {
      const { frameId: fid, contextId } = await this.ensureIsolatedWorld(frameId);
      const res = await cdp.send('Runtime.evaluate', {
        contextId,
        expression: String(expression),
        returnByValue: true,
        awaitPromise: Boolean(awaitPromise),
        timeout: Math.max(500, Math.min(30_000, Number(timeoutMs) || 10_000))
      });
      if (res?.exceptionDetails) {
        const desc = res.exceptionDetails.exception?.description || res.exceptionDetails.text || '隔离世界求值异常';
        throw new Error(desc);
      }
      return { frameId: fid, value: res?.result?.value };
    };
    try {
      const { value } = await runOnce();
      return value;
    } catch (error) {
      const msg = String(error?.message || error || '');
      if (/Cannot find context|Execution context was destroyed/i.test(msg)) {
        if (frameId) this.worlds.delete(frameId);
        else this.worlds.clear();
        const { value } = await runOnce();
        return value;
      }
      throw error;
    }
  }

  /** 受安全护栏保护的直连 CDP 通道（对标 ego page.cdp()，自动拦截整档清空与隐身冲突）。 */
  async sendCdp(method, params = {}, options = {}) {
    const problem = checkCdpCommandSafety(method, params, options);
    if (problem) throw new Error(problem);
    const name = String(method).trim();
    if (name === 'pilotStealth.disable') return this.setStealthEnabled(false);
    if (name === 'pilotStealth.enable') return this.setStealthEnabled(true);
    if (name === 'pilotStealth.status') return { stealth: this.stealth, runtimeEnabled: this.runtimeEnabled };
    if (name === 'pilotStealth.evaluateIsolated') {
      const expr = params && typeof params === 'object' ? params.expression : '';
      if (!expr) throw new Error('pilotStealth.evaluateIsolated 需要 params.expression');
      const value = await this.evaluateIsolated(expr, {
        frameId: params.frameId || null,
        awaitPromise: params.awaitPromise !== false,
        timeoutMs: params.timeoutMs
      });
      return { value, isolated: true, runtimeEnabled: this.runtimeEnabled };
    }
    if (name === 'Runtime.enable' && this.stealth && !options.allowDisableStealth) {
      throw new Error('当前处于 Stealth 隐身模式，已阻止 Runtime.enable 以防被站点风控检测。如确需调试控制台对象，请先调用 pilotStealth.disable。');
    }
    const cdp = await this.ensureSession();
    const result = await cdp.send(name, params && typeof params === 'object' ? params : {});
    if (name === 'Runtime.enable') this.runtimeEnabled = true;
    if (name === 'Runtime.disable') this.runtimeEnabled = false;
    return result;
  }

  async detach() {
    this.closed = true;
    this.worlds.clear();
    const cdp = this.cdp;
    this.cdp = null;
    if (cdp) await cdp.detach?.().catch?.(() => {});
  }
}

/**
 * 零 Playwright 依赖的轻量级直连 CDP WebSocket 传输层（基于 Node 22+ 原生 WebSocket）。
 * 可与 StealthCdpSession 组合实现 100% 零 Runtime.enable 隐身连接，彻底规避强风控站点侧信道检测。
 */
export async function createRawCdpTransport(wsUrl, timeoutMs = 10_000) {
  if (typeof WebSocket !== 'function') {
    throw new Error('当前 Node 运行时不支持原生 WebSocket');
  }
  const ws = new WebSocket(wsUrl);
  let seq = 0;
  const pending = new Map();
  const listeners = new Map();

  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`连接 CDP WebSocket 超时：${wsUrl}`)), timeoutMs);
    ws.addEventListener('open', () => { clearTimeout(timer); resolve(); }, { once: true });
    ws.addEventListener('error', (err) => { clearTimeout(timer); reject(err?.error || new Error('CDP WebSocket 连接失败')); }, { once: true });
  });

  ws.addEventListener('message', (event) => {
    let msg;
    try { msg = JSON.parse(String(event.data || '')); } catch { return; }
    if (msg.id && pending.has(msg.id)) {
      const entry = pending.get(msg.id);
      pending.delete(msg.id);
      clearTimeout(entry.timer);
      if (msg.error) entry.reject(new Error(msg.error.message || JSON.stringify(msg.error)));
      else entry.resolve(msg.result || {});
      return;
    }
    if (msg.method && listeners.has(msg.method)) {
      for (const fn of listeners.get(msg.method)) {
        try { fn(msg.params || {}); } catch { /* ignore */ }
      }
    }
  });

  ws.addEventListener('close', () => {
    for (const [, entry] of pending) {
      clearTimeout(entry.timer);
      entry.reject(new Error('CDP WebSocket 已关闭'));
    }
    pending.clear();
  });

  return {
    send(method, params = {}) {
      const id = ++seq;
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          pending.delete(id);
          reject(new Error(`CDP 命令超时：${method}`));
        }, timeoutMs);
        pending.set(id, { resolve, reject, timer });
        ws.send(JSON.stringify({ id, method, params }));
      });
    },
    on(event, fn) {
      if (!listeners.has(event)) listeners.set(event, new Set());
      listeners.get(event).add(fn);
    },
    async detach() {
      try { ws.close(); } catch { /* ignore */ }
    }
  };
}
