/**
 * Pilot 自研「五信号预测收敛等待引擎」（5-Signal Predictive Quiescence Settle Engine）。
 *
 * 五信号并行判定：
 * 1. 短周期业务 XHR/Fetch 在途计数（自动过滤 SSE、WebSocket、长轮询与常见埋点/HMR 心跳）；
 * 2. 主文档 DOM MutationObserver 指数静默窗口（忽略 Pilot 覆盖层）；
 * 3. 有限时长 Web/CSS Animation 结算态（排除 Infinity 无限旋转加载器）；
 * 4. 双帧 requestAnimationFrame 零大幅布局偏移确认；
 * 5. 未提交导航与失控脚本超时熔断（超时自动 Page.stopLoading 保持旧页可用，输出结构化自愈错误）。
 */

import { sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';
import { activePageTabId, describeRequest, scopedDiagnosticEntries } from './sidecar-helpers.mjs';
import { COLLECT_VISIBLE_TEXT_DEEP_SOURCE, QUERY_ALL_DEEP_SOURCE } from './trimodal-anchor.mjs';

const TRACKER_OR_HEARTBEAT_RE = /(?:google-analytics\.com|googletagmanager\.com|doubleclick\.net|hm\.baidu\.com|sentry\.io|mixpanel\.com|segment\.io|amplitude\.com|\/__vite_ping|\/sockjs-node|\/hot-update\.|\/telemetry|\/analytics\/collect|\/beacon)/i;

/** 判断一条在途请求是否属于需要等待的短周期业务请求。 */
export function isBusinessInflight(info, now = Date.now(), maxAgeMs = 8000) {
  if (!info) return false;
  if (info.type !== 'fetch' && info.type !== 'xhr' && info.type !== 'document') return false;
  if (now - Number(info.startedAt || 0) > maxAgeMs) return false;
  if (info.url && TRACKER_OR_HEARTBEAT_RE.test(String(info.url))) return false;
  return true;
}

/** 统计活跃短周期业务请求数，并惰性清理超时流请求。 */
export function countBusinessInflight(inflightMap, now = Date.now(), maxAgeMs = 8000) {
  if (!inflightMap || typeof inflightMap.entries !== 'function' || inflightMap.size === 0) return 0;
  let count = 0;
  for (const [req, info] of inflightMap.entries()) {
    if (!info || now - Number(info.startedAt || 0) > maxAgeMs) {
      inflightMap.delete(req);
      continue;
    }
    if (isBusinessInflight(info, now, maxAgeMs)) count += 1;
  }
  return count;
}

/** 页内执行函数：合并信号 2（DOM 静默）、信号 3（有限动画结算）与信号 4（双帧布局稳定）。 */
export const PAGE_QUIESCENCE_FN = ({ quietMs = 100, maxMs = 600 } = {}) => new Promise((resolve) => {
  const target = document.body || document.documentElement;
  if (!target || typeof MutationObserver !== 'function') {
    setTimeout(() => resolve({ reason: 'fallback' }), Math.min(quietMs, maxMs));
    return;
  }
  const startedAt = performance.now();
  let done = false;
  let quietTimer = null;
  let raf1 = 0;
  let raf2 = 0;

  const finiteAnimationsRemaining = () => {
    if (typeof document.getAnimations !== 'function') return 0;
    try {
      return document.getAnimations().filter((anim) => {
        if (anim.playState !== 'running') return false;
        const timing = anim.effect?.getComputedTiming?.();
        const end = timing?.endTime;
        return typeof end === 'number' && Number.isFinite(end) && end > (timing?.localTime || 0) + 16 && end < 1500;
      }).length;
    } catch {
      return 0;
    }
  };

  const finish = (reason) => {
    if (done) return;
    done = true;
    clearTimeout(quietTimer);
    clearTimeout(hardTimer);
    if (raf1) cancelAnimationFrame(raf1);
    if (raf2) cancelAnimationFrame(raf2);
    observer.disconnect();
    resolve({ reason, elapsedMs: Math.round(performance.now() - startedAt) });
  };

  const verifyStableFrames = () => {
    if (done) return;
    const h1 = document.documentElement?.scrollHeight || 0;
    raf1 = requestAnimationFrame(() => {
      if (done) return;
      raf2 = requestAnimationFrame(() => {
        if (done) return;
        const h2 = document.documentElement?.scrollHeight || 0;
        const activeAnims = finiteAnimationsRemaining();
        const elapsed = performance.now() - startedAt;
        if ((Math.abs(h2 - h1) >= 24 || activeAnims > 0) && elapsed + 60 < maxMs) {
          arm();
          return;
        }
        finish('quiescent');
      });
    });
  };

  const arm = () => {
    clearTimeout(quietTimer);
    quietTimer = setTimeout(verifyStableFrames, quietMs);
  };

  const observer = new MutationObserver((records) => {
    for (const rec of records) {
      const node = rec.target;
      if (node && node.nodeType === 1 && node.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) {
        continue;
      }
      arm();
      break;
    }
  });

  const hardTimer = setTimeout(() => finish('budget'), maxMs);
  observer.observe(target, { childList: true, subtree: true, attributes: true, characterData: true });
  arm();
});

/** 执行五信号预测收敛等待，可被 Stop 抢占或页面关闭即时中断。 */
export async function predictiveSettle(page, current = null, options = {}) {
  if (!page || page.isClosed?.() || current?.controlAborted) return { settled: false, reason: 'aborted' };
  const budgetMs = Math.max(120, Math.min(5000, Number(options.budgetMs) || 1800));
  const quietMs = Math.max(40, Math.min(300, Number(options.quietMs) || 100));
  const deadline = Date.now() + budgetMs;

  if (typeof page.waitForLoadState === 'function') {
    await page.waitForLoadState('domcontentloaded', { timeout: Math.min(2500, budgetMs) }).catch(() => {});
  }

  // 给刚触发的异步 fetch/XHR 留一个最小事件到达缓冲，防止请求发出前抢跑。
  if (current && countBusinessInflight(current.inflightRequests) === 0 && !page.isClosed?.() && !current.controlAborted) {
    await new Promise((resolve) => setTimeout(resolve, 40));
  }

  let lastProbe = { reason: 'ok', elapsedMs: 0 };
  for (let pass = 0; pass < 2; pass += 1) {
    if (page.isClosed?.() || current?.controlAborted) return { settled: false, reason: 'aborted' };
    if (current && countBusinessInflight(current.inflightRequests) > 0) {
      const netDeadline = Math.min(deadline, Date.now() + 1200);
      while (Date.now() < netDeadline && !page.isClosed?.() && !current.controlAborted) {
        if (countBusinessInflight(current.inflightRequests) === 0) break;
        await new Promise((resolve) => setTimeout(resolve, 30));
      }
    }
    const remainMs = Math.max(0, deadline - Date.now());
    const domBudget = Math.min(520, remainMs);
    if (domBudget < 30 || page.isClosed?.() || current?.controlAborted) break;

    if (typeof page.evaluate === 'function') {
      lastProbe = await page.evaluate(PAGE_QUIESCENCE_FN, { quietMs, maxMs: domBudget }).catch(async () => {
        if (!page.isClosed?.()) await page.waitForTimeout?.(Math.min(quietMs, domBudget)).catch(() => {});
        return { reason: 'eval-fallback', elapsedMs: quietMs };
      });
    } else if (typeof page.waitForTimeout === 'function') {
      await page.waitForTimeout(Math.min(quietMs, domBudget)).catch(() => {});
    }

    if (!current || countBusinessInflight(current.inflightRequests) === 0 || Date.now() >= deadline - 50) {
      break;
    }
  }
  return { settled: true, ...lastProbe };
}

/** 尽量通过 CDP Page.stopLoading + window.stop() 中止挂起导航，保住当前文档继续可用。 */
export async function stopPendingNavigation(page, current = null) {
  let stopped = false;
  if (current?.cdp && current.cdpPage === page) {
    await current.cdp.send('Page.stopLoading').then(() => { stopped = true; }).catch(() => {});
  }
  if (!stopped && current?.context?.newCDPSession && page && !page.isClosed?.()) {
    const cdp = await current.context.newCDPSession(page).catch(() => null);
    if (cdp) {
      try {
        await cdp.send('Page.stopLoading');
        stopped = true;
      } catch {
        // 忽略已销毁页
      } finally {
        await cdp.detach().catch(() => {});
      }
    }
  }
  if (page && !page.isClosed?.() && typeof page.evaluate === 'function') {
    await Promise.race([
      page.evaluate('window.stop()').then(() => { stopped = true; }).catch(() => {}),
      new Promise((resolve) => setTimeout(resolve, 250))
    ]);
  }
  return stopped;
}

/**
 * 防卡死韧性导航（对标并对齐 ego 未提交导航中止机制）：
 * 超时未提交时自动 stopLoading 保留原文档可用，并抛出带 code='PILOT_PAGE_UNRESPONSIVE' 的结构化错误。
 */
export async function resilientGoto(page, targetHref, current = null, options = {}) {
  const timeoutMs = Math.max(1000, Math.min(60000, Number(options.timeoutMs) || 30000));
  const previousUrl = typeof page.url === 'function' ? page.url() : '';
  let abortResolve = null;
  const abortPromise = new Promise((resolve) => { abortResolve = resolve; });
  const abortFn = () => abortResolve?.({ aborted: true, response: null });
  page.__pilotAbortNav = abortFn;
  try {
    const gotoPromise = page.goto(targetHref, { waitUntil: 'domcontentloaded', timeout: timeoutMs })
      .then((response) => ({ aborted: false, timedOut: false, response }))
      .catch((error) => {
        if (page.__pilotStopRequested) return { aborted: true, timedOut: false, response: null };
        const msg = String(error?.message || error || '');
        if (/timeout/i.test(msg)) return { aborted: false, timedOut: true, error, response: null };
        throw error;
      });
    gotoPromise.catch(() => {});
    const outcome = await Promise.race([gotoPromise, abortPromise]);
    if (outcome.aborted || page.__pilotStopRequested) return outcome.response || null;
    if (outcome.timedOut) {
      const stopped = await stopPendingNavigation(page, current);
      const liveUrl = typeof page.url === 'function' ? page.url() : previousUrl;
      const err = new Error(
        `导航超时（${timeoutMs}ms）：目标 ${targetHref} 未完成提交，已${stopped ? '中止挂起加载并保留当前页' : '尝试停止加载'}（当前文档：${liveUrl || 'about:blank'}）。可增大 timeout 重试或检查服务响应。`
      );
      err.code = 'PILOT_PAGE_UNRESPONSIVE';
      err.stopped = stopped;
      err.currentUrl = liveUrl;
      throw err;
    }
    await Promise.race([
      page.waitForLoadState('load', { timeout: 3500 }).catch(() => {}),
      abortPromise
    ]);
    if (page.__pilotStopRequested) return outcome.response || null;
    await predictiveSettle(page, current, { budgetMs: 700, quietMs: 90 });
    return outcome.response;
  } finally {
    if (page.__pilotAbortNav === abortFn) page.__pilotAbortNav = null;
  }
}

/**
 * 韧性页内求值：对失控/阻塞脚本提供明确超时与 executionStopped / mayHaveLateEffects 诊断。
 */
export async function resilientEvaluate(page, fnOrExpr, arg, current = null, options = {}) {
  const timeoutMs = Math.max(500, Math.min(30000, Number(options.timeoutMs) || 12000));
  let timer = null;
  const run = arg === undefined ? page.evaluate(fnOrExpr) : page.evaluate(fnOrExpr, arg);
  const timeoutPromise = new Promise((_, reject) => {
    timer = setTimeout(() => {
      const err = new Error(`页面脚本执行超过 ${timeoutMs}ms 超时（PILOT_EVAL_TIMEOUT），可能存在阻塞循环或未决 Promise。`);
      err.code = 'PILOT_EVAL_TIMEOUT';
      reject(err);
    }, timeoutMs);
  });
  try {
    return await Promise.race([run, timeoutPromise]);
  } catch (error) {
    if (error?.code === 'PILOT_EVAL_TIMEOUT') {
      const stopped = await stopPendingNavigation(page, current).catch(() => false);
      error.executionStopped = Boolean(stopped);
      error.mayHaveLateEffects = true;
    }
    throw error;
  } finally {
    if (timer) clearTimeout(timer);
  }
}

/** 页内等待文本匹配器：穿透 open Shadow DOM 检查可见 <select> 选项、可见非敏感输入框值与可见文本。 */
export const WAIT_TEXT_MATCH_FN = new Function('arg', `
  const { needle, includeHidden } = arg;
  ${QUERY_ALL_DEEP_SOURCE}
  ${COLLECT_VISIBLE_TEXT_DEEP_SOURCE}
  const SENSITIVE_RE = /password|token|csrf|secret|otp|card|cvv|cvc|security|ssn|one-time-code/i;
  const isVisibleBox = (el) => {
    if (!el || el.nodeType !== 1) return false;
    if (el.hidden) return false;
    if (el.closest?.('[data-pilot-agent-overlay], [data-pilot-som-overlay]')) return false;
    if (typeof getComputedStyle === 'function') {
      const st = getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0) return false;
    }
    const r = typeof el.getBoundingClientRect === 'function' ? el.getBoundingClientRect() : null;
    if (r) return r.width > 0 && r.height > 0;
    return el.offsetParent !== null;
  };
  for (const sel of queryAllDeep(document, 'select')) {
    if (!includeHidden && !isVisibleBox(sel)) continue;
    const selectedOpts = Array.from(sel.selectedOptions || []);
    for (const opt of selectedOpts) {
      const txt = String(opt?.textContent || opt?.label || '').trim();
      if (txt.includes(needle)) return { matched: true, source: 'select_option', selected: true };
    }
    for (const opt of Array.from(sel.options || [])) {
      const txt = String(opt?.textContent || opt?.label || '').trim();
      if (txt.includes(needle)) return { matched: true, source: 'select_option', selected: Boolean(opt.selected) };
    }
  }
  for (const field of queryAllDeep(document, 'input, textarea')) {
    if (!includeHidden && !isVisibleBox(field)) continue;
    const type = String(field.type || field.getAttribute?.('type') || '').toLowerCase();
    if (type === 'password' || type === 'hidden' || field.hasAttribute?.('data-sensitive')) continue;
    const meta = [field.autocomplete, field.name, field.id].filter(Boolean).join(' ');
    if (SENSITIVE_RE.test(meta)) continue;
    if (typeof field.value === 'string' && field.value.includes(needle)) {
      return { matched: true, source: 'input_value' };
    }
  }
  if (!includeHidden) {
    const deepText = collectVisibleTextDeep(document.body || document.documentElement);
    if (deepText && deepText.includes(needle)) return { matched: true, source: 'shadow_text' };
  }
  return { matched: false };
`);

export const WAIT_TEXT_IN_ELEMENT_FN = new Function('_el', 'arg', `return (${WAIT_TEXT_MATCH_FN.toString()})(arg);`);

/** 聚合精简诊断尾块（前 5 条 consoleErrors/pageErrors/failedRequests、活跃标签与最近弹窗），供 observe 与 batch 内嵌返回。 */
export function buildDiagnosticTail(session, { maxItems = 5 } = {}) {
  const empty = {
    text: '',
    summary: { consoleErrors: [], pageErrors: [], failedRequests: [], activeTabId: '', tabCount: 0, recentDialogs: [] }
  };
  if (!session) return empty;
  const clip = (raw, max = 120) => {
    const clean = sanitizeDiagnosticText(String(raw || '').replace(/\s+/g, ' ').trim());
    return clean.length > max ? `${clean.slice(0, max)}…` : clean;
  };
  const consoleScoped = scopedDiagnosticEntries(session, session.console);
  const consoleErrors = consoleScoped.filter((e) => e.type === 'error').slice(-maxItems).map((e) => clip(e.text));
  const pageErrors = consoleScoped.filter((e) => e.type === 'pageerror').slice(-maxItems).map((e) => clip(e.text));
  const failedRequests = scopedDiagnosticEntries(session, session.network)
    .filter((e) => e.failure || (e.status && e.status >= 400))
    .slice(-maxItems)
    .map((e) => clip(describeRequest(e), 140));
  const recentDialogs = scopedDiagnosticEntries(session, session.dialogs)
    .slice(-3)
    .map((d) => clip(`[${d.type}] ${d.handled}: ${d.message}`, 100));
  const activeTabId = String(activePageTabId(session) || '');
  let tabCount = 0;
  if (session.tabs && typeof session.tabs.values === 'function') {
    for (const p of session.tabs.values()) {
      if (p && !p.isClosed?.()) tabCount += 1;
    }
  } else if (session.page && !session.page.isClosed?.()) {
    tabCount = 1;
  }
  const lines = [];
  if (tabCount > 1) {
    lines.push(`标签: 活跃 ${activeTabId || '?'} / 共 ${tabCount} 个`);
  }
  if (consoleErrors.length) {
    lines.push(`控制台错误(${consoleErrors.length}): ${consoleErrors.map((s) => JSON.stringify(s)).join(' | ')}`);
  }
  if (pageErrors.length) {
    lines.push(`页面异常(${pageErrors.length}): ${pageErrors.map((s) => JSON.stringify(s)).join(' | ')}`);
  }
  if (failedRequests.length) {
    lines.push(`失败请求(${failedRequests.length}): ${failedRequests.join(' | ')}`);
  }
  if (recentDialogs.length) {
    lines.push(`最近弹窗: ${recentDialogs.join(' | ')}`);
  }
  return {
    text: lines.length ? `\n[诊断摘要]\n${lines.map((l) => `- ${l}`).join('\n')}` : '',
    summary: { consoleErrors, pageErrors, failedRequests, activeTabId, tabCount, recentDialogs }
  };
}
