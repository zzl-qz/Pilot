/**
 * Pilot 单轮脚本编排沙箱引擎 + 动作回执（Action Receipts）+ CDP 安全守卫。
 *
 * 灵感融合：
 * - Ego-browser `nodejs` 单轮脚本范式 + `clearing-state.md` 整档清空高危守卫 + Action Receipts；
 * - Antigravity 宿主强校验与毫秒级 Stop 抢占边界。
 *
 * 严格安全边界：
 * - 运行在隔离 Node `vm` 上下文：无 process / require / fs / child_process 暴露；
 * - 仅暴露受 Pilot 主机清单、支付硬拦截、路径白名单与 Stop 抢占保护的 task/page SDK；
 * - 显式拦截未授权整档清空 cookies/cache 的 CDP 命令（Network.clearBrowserCookies 等）。
 */

import vm from 'node:vm';
import { existsSync, mkdirSync, realpathSync, writeFileSync } from 'node:fs';
import { dirname, isAbsolute, resolve } from 'node:path';
import { sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';

const PROFILE_WIDE_CDP_METHODS = new Map([
  ['Network.clearBrowserCookies', '请改用 Storage.clearDataForOrigin（指定 origin 与 storageTypes="cookies"）或 Network.deleteCookies 清理单站点 Cookie'],
  ['Network.clearBrowserCache', '请改用 Page.reload({ ignoreCache: true }) 或 Storage.clearDataForOrigin({ storageTypes: "cache_storage" })']
]);

const FORBIDDEN_CDP_METHODS = new Set([
  'Browser.close',
  'Browser.crash',
  'Browser.crashGpuProcess',
  'Browser.setDownloadBehavior'
]);

const MAX_SCRIPT_CHARS = 32_000;
const MAX_SCRIPT_LOGS = 80;
const MAX_SCRIPT_OUTPUT_CHARS = 16_000;

/**
 * 校验单条原始 CDP 调用是否安全（对标 ego clearing-state.md 与最小权限原则）。
 * 返回 null 表示放行，返回字符串表示拒绝原因。
 */
export function checkCdpCommandSafety(method, params = {}, options = {}) {
  const name = String(method || '').trim();
  if (!name || !/^[A-Za-z][A-Za-z0-9]*\.[A-Za-z][A-Za-z0-9]*$/.test(name)) {
    return `无效的 CDP 方法名：${name || '(空)'}（应形如 Domain.method）`;
  }
  if (params && typeof params === 'object' && Object.prototype.hasOwnProperty.call(params, 'sessionId')) {
    return `CDP 参数不允许手工传入 sessionId（${name}）：目标会话由宿主自动路由`;
  }
  if (FORBIDDEN_CDP_METHODS.has(name)) {
    return `出于安全与稳定性限制，禁止调用 ${name}`;
  }
  if (PROFILE_WIDE_CDP_METHODS.has(name) && !options.allowProfileClear) {
    return `已拦截整档破坏性命令 ${name}（会清空整个浏览器档案的所有站点登录态/缓存且不可恢复）。${PROFILE_WIDE_CDP_METHODS.get(name)}`;
  }
  if (name === 'Storage.clearCookies' && !params?.browserContextId && !options.allowProfileClear) {
    return '已拦截无 browserContextId 的 Storage.clearCookies（会清空整个档案全部站点 Cookie）。请改用 Storage.clearDataForOrigin 或 Network.deleteCookies';
  }
  return null;
}

/**
 * 动作回执跟踪器：记录一次交互前后触发的新弹窗标签、JS 对话框、URL 跳转、重锚定与错误增量。
 */
export function createReceiptTracker(current, options = {}) {
  const opts = options && typeof options === 'object' ? options : {};
  const beforeUrl = current?.page && !current.page.isClosed?.() ? current.page.url() : '';
  const beforeDialogCount = (current?.dialogs || []).length;
  const beforeConsoleErrors = Number(opts.consoleErrors) || 0;
  const beforeFailedRequests = Number(opts.failedRequests) || 0;
  const popups = [];
  const context = current?.context;

  const onPage = (popupPage) => {
    if (!popupPage || popupPage === current?.page) return;
    popups.push(popupPage);
  };
  if (context && typeof context.on === 'function') {
    context.on('page', onPage);
  }

  return {
    async finish(params) {
      const {
        reanchored = null,
        afterConsoleErrors = beforeConsoleErrors,
        afterFailedRequests = beforeFailedRequests
      } = params && typeof params === 'object' ? params : {};
      if (context && typeof context.off === 'function') {
        context.off('page', onPage);
      }
      const afterUrl = current?.page && !current.page.isClosed?.() ? current.page.url() : '';
      const dialogs = current?.dialogs || [];
      const latestDialog = dialogs.length > beforeDialogCount ? dialogs[dialogs.length - 1] : null;
      const popupSummaries = [];
      for (const p of popups) {
        if (!p || p.isClosed?.()) continue;
        let tabId = '';
        if (current?.tabs) {
          for (const [id, candidate] of current.tabs.entries()) {
            if (candidate === p) { tabId = id; break; }
          }
        }
        const title = await p.title?.().catch(() => '') || '';
        popupSummaries.push({
          tabId: tabId || undefined,
          url: sanitizeDiagnosticUrl(p.url?.() || ''),
          title: sanitizeDiagnosticText(title).slice(0, 80)
        });
      }
      return {
        url: sanitizeDiagnosticUrl(afterUrl),
        urlChanged: Boolean(beforeUrl && afterUrl && beforeUrl !== afterUrl),
        popups: popupSummaries,
        dialog: latestDialog
          ? {
              type: latestDialog.type,
              message: sanitizeDiagnosticText(latestDialog.message || '').slice(0, 160),
              handled: latestDialog.handled
            }
          : null,
        reanchored: reanchored || null,
        consoleErrorsDelta: Math.max(0, afterConsoleErrors - beforeConsoleErrors),
        failedRequestsDelta: Math.max(0, afterFailedRequests - beforeFailedRequests)
      };
    }
  };
}

/** 格式化动作回执为紧凑可读的一行摘要，便于 LLM 与人类直接阅读。 */
export function formatReceiptSummary(receipt) {
  if (!receipt) return '';
  const parts = [];
  if (receipt.reanchored?.score) {
    parts.push(`重锚定(${receipt.reanchored.from || 'ref'} 置信度=${receipt.reanchored.score})`);
  }
  if (Array.isArray(receipt.popups) && receipt.popups.length > 0) {
    const desc = receipt.popups.map((p) => `${p.tabId ? `[${p.tabId}] ` : ''}${p.url || 'about:blank'}`).join(', ');
    parts.push(`弹出新标签: ${desc}`);
  }
  if (receipt.dialog) {
    parts.push(`对话框[${receipt.dialog.type}/${receipt.dialog.handled}]: ${receipt.dialog.message}`);
  }
  if (receipt.consoleErrorsDelta > 0) parts.push(`控制台错误+${receipt.consoleErrorsDelta}`);
  if (receipt.failedRequestsDelta > 0) parts.push(`失败请求+${receipt.failedRequestsDelta}`);
  return parts.length ? `\n[动作回执] ${parts.join(' | ')}` : '';
}

function formatLogArg(value) {
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

function canonicalPath(p) {
  let cursor = resolve(String(p));
  const tail = [];
  while (!existsSync(cursor)) {
    const parent = dirname(cursor);
    if (!parent || parent === cursor) return resolve(String(p));
    tail.unshift(cursor.slice(parent.length).replace(/^[/\\]+/, ''));
    cursor = parent;
  }
  try {
    return resolve(realpathSync(cursor), ...tail);
  } catch {
    return resolve(String(p));
  }
}

/** 校验 `page.fetch(..., { saveAs })` 的写入路径必须在允许目录内，防止任意路径写入。 */
export function resolveSafeSavePath(rawPath, allowedRoots = []) {
  const input = String(rawPath || '').trim();
  if (!input) return null;
  const roots = (Array.isArray(allowedRoots) ? allowedRoots : []).filter(Boolean).map((r) => canonicalPath(r));
  if (roots.length === 0) {
    throw new Error('当前会话未配置允许的文件输出目录，已拒绝 saveAs 写入');
  }
  const resolved = canonicalPath(isAbsolute(input) ? input : resolve(roots[0], input));
  const inside = roots.some((root) => resolved === root || resolved.startsWith(root + '/') || resolved.startsWith(root + '\\'));
  if (!inside) {
    throw new Error(`saveAs 目标路径超出允许范围（仅允许写入工作区或浏览器产物目录）：${resolved}`);
  }
  return resolved;
}

/**
 * 通过当前页面上下文执行 `window.fetch`（保留站点 Cookie、CORS 与 ServiceWorker 语义），
 * 并支持 `saveAs` 直接落盘二进制文件而不将大文件转成文本污染上下文。
 */
export async function executePageFetch(page, rawUrl, options = {}, allowedSaveRoots = []) {
  const url = String(rawUrl || '').trim();
  if (!url) throw new Error('page.fetch 需要 url');
  const timeoutMs = Math.max(500, Math.min(30000, Number(options.timeout) || 12000));
  const savePath = options.saveAs ? resolveSafeSavePath(options.saveAs, allowedSaveRoots) : null;
  const maxBodyBytes = savePath ? 25 * 1024 * 1024 : 512 * 1024;

  const payload = await page.evaluate(async ({ url: targetUrl, method, headers, body, timeout, binary, maxBytes }) => {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeout);
    try {
      const init = {
        method: method || 'GET',
        headers: headers || undefined,
        body: body !== undefined ? body : undefined,
        credentials: 'include',
        signal: controller.signal
      };
      const resp = await window.fetch(targetUrl, init);
      const outHeaders = {};
      resp.headers.forEach((v, k) => { outHeaders[k] = v; });
      if (binary) {
        const buf = await resp.arrayBuffer();
        if (buf.byteLength > maxBytes) {
          return { ok: false, error: `响应体 ${buf.byteLength} 字节超过上限 ${maxBytes} 字节` };
        }
        const bytes = new Uint8Array(buf);
        let bin = '';
        const chunk = 0x8000;
        for (let i = 0; i < bytes.length; i += chunk) {
          bin += String.fromCharCode(...bytes.subarray(i, i + chunk));
        }
        return {
          ok: resp.ok,
          status: resp.status,
          statusText: resp.statusText,
          url: resp.url,
          headers: outHeaders,
          base64: btoa(bin),
          sizeBytes: buf.byteLength
        };
      }
      const text = await resp.text();
      return {
        ok: resp.ok,
        status: resp.status,
        statusText: resp.statusText,
        url: resp.url,
        headers: outHeaders,
        body: text.length > maxBytes ? text.slice(0, maxBytes) + '\n…（已截断）' : text
      };
    } finally {
      clearTimeout(timer);
    }
  }, {
    url,
    method: options.method ? String(options.method).toUpperCase() : 'GET',
    headers: options.headers && typeof options.headers === 'object' ? options.headers : undefined,
    body: typeof options.body === 'string' ? options.body : undefined,
    timeout: timeoutMs,
    binary: Boolean(savePath),
    maxBytes: maxBodyBytes
  });

  if (payload?.error) throw new Error(payload.error);
  if (savePath && typeof payload?.base64 === 'string') {
    mkdirSync(dirname(savePath), { recursive: true });
    const buffer = Buffer.from(payload.base64, 'base64');
    writeFileSync(savePath, buffer);
    return {
      ok: payload.ok,
      status: payload.status,
      statusText: payload.statusText,
      url: sanitizeDiagnosticUrl(payload.url || url),
      headers: payload.headers || {},
      savedPath: savePath,
      sizeBytes: buffer.length
    };
  }
  return {
    ok: payload.ok,
    status: payload.status,
    statusText: payload.statusText,
    url: sanitizeDiagnosticUrl(payload.url || url),
    headers: payload.headers || {},
    body: sanitizeDiagnosticText(payload.body || '')
  };
}

/**
 * 在隔离 Node vm 沙箱中执行单轮多步浏览器编排脚本。
 * 暴露 `task`, `page`, `sleep`, `console`；全程支持 AbortSignal / Stop 毫秒级抢占。
 */
export async function runSandboxedBrowserScript({
  script,
  task,
  page,
  timeoutMs = 60_000,
  isAborted = () => false
}) {
  const source = String(script || '').trim();
  if (!source) throw new Error('script 不能为空');
  if (source.length > MAX_SCRIPT_CHARS) {
    throw new Error(`script 长度超过上限（${source.length} > ${MAX_SCRIPT_CHARS} 字符）`);
  }

  const effectiveTimeout = Math.max(1000, Math.min(180_000, Number(timeoutMs) || 60_000));
  const logs = [];
  const pushLog = (prefix, args) => {
    if (logs.length >= MAX_SCRIPT_LOGS) return;
    const line = (prefix ? `${prefix} ` : '') + args.map(formatLogArg).join(' ');
    logs.push(sanitizeDiagnosticText(line).slice(0, 2000));
  };

  const guardAbort = () => {
    if (isAborted()) {
      const err = new Error('脚本已被用户停止控制或取消信号中断。');
      err.code = 'PILOT_SCRIPT_ABORTED';
      throw err;
    }
  };

  const sleep = (ms) => new Promise((resolve, reject) => {
    guardAbort();
    const clamped = Math.max(0, Math.min(15_000, Number(ms) || 0));
    const started = Date.now();
    const tick = setInterval(() => {
      if (isAborted()) {
        clearInterval(tick);
        const err = new Error('脚本等待期间被用户停止控制中断。');
        err.code = 'PILOT_SCRIPT_ABORTED';
        reject(err);
        return;
      }
      if (Date.now() - started >= clamped) {
        clearInterval(tick);
        resolve();
      }
    }, 30);
  });

  const sandbox = Object.create(null);
  const context = vm.createContext(sandbox, {
    name: 'pilot-browser-script',
    codeGeneration: { strings: false, wasm: false }
  });
  const vmBuiltins = vm.runInContext('({ Promise, Error, Array, Object })', context);
  const wrappedCache = new WeakMap();
  const isPromiseLike = (v) => v !== null && (typeof v === 'object' || typeof v === 'function') && typeof v.then === 'function';
  const BLOCKED_PROPS = new Set(['constructor', '__proto__', 'prototype', '__defineGetter__', '__defineSetter__', '__lookupGetter__', '__lookupSetter__']);

  const sanitizeError = (err) => {
    const out = new vmBuiltins.Error(sanitizeDiagnosticText(String(err?.message || err || 'Script error')));
    if (err?.name) out.name = String(err.name);
    if (err?.code !== undefined) out.code = String(err.code);
    if (err?.stopped !== undefined) out.stopped = Boolean(err.stopped);
    if (err?.mayHaveLateEffects !== undefined) out.mayHaveLateEffects = Boolean(err.mayHaveLateEffects);
    if (err?.currentUrl !== undefined) out.currentUrl = sanitizeDiagnosticUrl(String(err.currentUrl));
    return out;
  };

  const wrapValue = (value, seen = new WeakMap()) => {
    if (value === null || value === undefined) return value;
    const kind = typeof value;
    if (kind !== 'object' && kind !== 'function') return value;
    if (isPromiseLike(value)) {
      return new vmBuiltins.Promise((resolve, reject) => {
        Promise.resolve(value).then(
          (res) => resolve(wrapValue(res)),
          (err) => reject(sanitizeError(err))
        );
      });
    }
    if (Array.isArray(value)) {
      if (seen.has(value)) return seen.get(value);
      const arr = new vmBuiltins.Array();
      seen.set(value, arr);
      for (let i = 0; i < value.length; i += 1) {
        arr.push(wrapValue(value[i], seen));
      }
      return arr;
    }
    if (wrappedCache.has(value)) return wrappedCache.get(value);
    const isConstructible = value === URL || value === URLSearchParams;
    let target;
    if (isConstructible) {
      target = function () {};
    } else if (kind === 'function') {
      target = () => {};
    } else {
      target = Object.create(null);
    }
    const proxy = new Proxy(target, {
      getPrototypeOf: () => null,
      setPrototypeOf: () => false,
      get(_t, prop) {
        if (BLOCKED_PROPS.has(prop)) return undefined;
        const member = Reflect.get(value, prop, value);
        if (typeof member === 'function') {
          return wrapValue(member.bind(value));
        }
        return wrapValue(member, seen);
      },
      has(_t, prop) {
        if (BLOCKED_PROPS.has(prop)) return false;
        return Reflect.has(value, prop);
      },
      ownKeys(t) {
        if (kind === 'function') return Reflect.ownKeys(t);
        return Reflect.ownKeys(value).filter((k) => !BLOCKED_PROPS.has(k));
      },
      getOwnPropertyDescriptor(t, prop) {
        if (kind === 'function') return Reflect.getOwnPropertyDescriptor(t, prop);
        if (BLOCKED_PROPS.has(prop)) return undefined;
        const desc = Reflect.getOwnPropertyDescriptor(value, prop);
        if (!desc) return undefined;
        return { configurable: true, enumerable: desc.enumerable, writable: false, value: proxy[prop] };
      },
      apply(_t, _thisArg, argArray) {
        try {
          return wrapValue(Reflect.apply(value, undefined, argArray));
        } catch (err) {
          throw sanitizeError(err);
        }
      },
      construct(_t, argArray) {
        try {
          return wrapValue(Reflect.construct(value, argArray));
        } catch (err) {
          throw sanitizeError(err);
        }
      }
    });
    wrappedCache.set(value, proxy);
    return proxy;
  };

  sandbox.task = wrapValue(task);
  sandbox.page = wrapValue(page);
  sandbox.sleep = wrapValue(sleep);
  sandbox.URL = wrapValue(URL);
  sandbox.URLSearchParams = wrapValue(URLSearchParams);
  sandbox.console = Object.freeze({
    log: wrapValue((...args) => pushLog('', args)),
    info: wrapValue((...args) => pushLog('[info]', args)),
    warn: wrapValue((...args) => pushLog('[warn]', args)),
    error: wrapValue((...args) => pushLog('[error]', args))
  });

  // 包装为 async IIFE，支持顶层 await 与显式 return 值
  const wrapped = `(async () => {\n${source}\n})()`;
  const compiled = new vm.Script(wrapped, { filename: 'pilot-browser-script.mjs' });

  let timer = null;
  let abortPoller = null;
  const startedAt = Date.now();
  try {
    const execPromise = Promise.resolve().then(() => compiled.runInContext(context, { timeout: Math.min(effectiveTimeout, 5000) }));
    const guardPromise = new Promise((_, reject) => {
      timer = setTimeout(() => {
        const err = new Error(`浏览器脚本总耗时超过 ${effectiveTimeout}ms 上限，已中止。`);
        err.code = 'PILOT_SCRIPT_TIMEOUT';
        reject(err);
      }, effectiveTimeout);
      abortPoller = setInterval(() => {
        if (isAborted()) {
          const err = new Error('脚本已被用户停止控制或取消信号中断。');
          err.code = 'PILOT_SCRIPT_ABORTED';
          reject(err);
        }
      }, 40);
    });
    const returnValue = await Promise.race([execPromise, guardPromise]);
    // 跨 VM 领域值隔离归一化，避免将沙箱原型链泄漏回宿主进程
    let hostResult;
    if (returnValue !== undefined) {
      try {
        hostResult = JSON.parse(JSON.stringify(returnValue));
      } catch {
        hostResult = String(returnValue);
      }
    }
    const elapsedMs = Date.now() - startedAt;
    const outputParts = [];
    if (logs.length > 0) outputParts.push(logs.join('\n'));
    if (hostResult !== undefined) {
      outputParts.push(typeof hostResult === 'string' ? hostResult : JSON.stringify(hostResult, null, 2));
    }
    let text = sanitizeDiagnosticText(outputParts.join('\n\n'));
    if (text.length > MAX_SCRIPT_OUTPUT_CHARS) {
      text = text.slice(0, MAX_SCRIPT_OUTPUT_CHARS) + '\n…（脚本输出已截断）';
    }
    return {
      ok: true,
      elapsedMs,
      logs,
      result: hostResult,
      text: text || `脚本执行完成（${elapsedMs}ms，无显式输出）`
    };
  } finally {
    if (timer) clearTimeout(timer);
    if (abortPoller) clearInterval(abortPoller);
  }
}
