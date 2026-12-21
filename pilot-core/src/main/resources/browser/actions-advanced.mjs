// 高级编排处理器（wait / batch / evaluate / cdp / fetch / task_space / script；从 browser-sidecar 拆出）。
import { existsSync, readdirSync, rmSync } from 'node:fs';
import { movePointerSmoothly } from './input-clipboard.mjs';
import { executePageFetch, runSandboxedBrowserScript } from './script-runner.mjs';
import { WAIT_TEXT_IN_ELEMENT_FN, WAIT_TEXT_MATCH_FN, buildDiagnosticTail, resilientEvaluate } from './settle-engine.mjs';
import { sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';
import { ACTION_TIMEOUT_MS, SENSITIVE_FIELD_PATTERN_SOURCE, controlStatusLabel, describeRequest, scopedDiagnosticEntries, sensitiveMessage, sessionDiagnostics } from './sidecar-helpers.mjs';

export function createAdvancedHandlers(ctx) {
  const handlers = new Proxy({}, { get: (_t, prop) => ctx.handlers[prop] });
  const allowedFetchSaveRoots = (...a) => ctx.allowedFetchSaveRoots(...a);
  const attachObserveAfter = (...a) => ctx.attachObserveAfter(...a);
  const attachPage = (...a) => ctx.attachPage(...a);
  const collectTabsSnapshot = (...a) => ctx.collectTabsSnapshot(...a);
  const describePage = (...a) => ctx.describePage(...a);
  const emitControlState = (...a) => ctx.emitControlState(...a);
  const ensureActivePage = (...a) => ctx.ensureActivePage(...a);
  const frameScopeFor = (...a) => ctx.frameScopeFor(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const pageTitle = (...a) => ctx.pageTitle(...a);
  const refuseOffAllowlist = (...a) => ctx.refuseOffAllowlist(...a);
  const removeControlOverlay = (...a) => ctx.removeControlOverlay(...a);
  const resolveTargetLocator = (...a) => ctx.resolveTargetLocator(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const settle = (...a) => ctx.settle(...a);
  const stealthSessionOf = (...a) => ctx.stealthSessionOf(...a);
  const stopIfPageGone = (...a) => ctx.stopIfPageGone(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);
  const notifyDesktopControl = (...a) => ctx.notifyDesktopControl(...a);

  return {
  async wait(args, current) {
    const page = pageOf(current);
    const timeout = Math.min(Math.max(Number(args.ms) || 0, 0), 15000);
    const waitFailure = (error, message) => {
      if (current.controlAborted || page.isClosed() || page !== current.page) return error;
      const blocked = sensitiveMessage(page, '已隐藏等待详情');
      if (blocked) return new Error(blocked);
      const pending = scopedDiagnosticEntries(current, current.network)
        .filter(e => e.status == null && !e.failure && ['fetch', 'xhr', 'document'].includes(e.type));
      const details = pending.slice(0, 3).map(describeRequest).join('、');
      const url = sanitizeDiagnosticUrl(page.url()).split(/[?#]/, 1)[0];
      return new Error(`${message} 当前页 ${url}，待响应 ${pending.length} 条${details ? '（' + details + '）' : ''}。可用 network 查询已返回的响应。`);
    };
    if (args.loadState) {
      const state = String(args.loadState).trim().toLowerCase();
      if (!['domcontentloaded', 'load', 'networkidle'].includes(state)) {
        throw new Error(`wait 的 loadState 必须是 domcontentloaded、load 或 networkidle（收到：${args.loadState}）。`);
      }
      try {
        await stopIfPageGone(page, () => page.waitForLoadState(state, { timeout: timeout || 8000 }), current);
      } catch (error) {
        throw waitFailure(error, `等待页面加载状态 ${state} 超时。`);
      }
      return { text: `页面加载状态已达成：${state}` };
    }
    if (args.responseUrl) {
      const needle = String(args.responseUrl);
      const method = String(args.method || '').trim().toUpperCase();
      let resp;
      try {
        resp = await stopIfPageGone(page, () => page.waitForResponse(
          (r) => String(r.url() || '').includes(needle)
            && (!method || method === '*' || r.request().method() === method),
          { timeout: timeout || 8000 }
        ), current);
      } catch (error) {
        throw waitFailure(error, `等待匹配 ${JSON.stringify(needle.split(/[?#]/, 1)[0])} 的响应超时。`);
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
        throw waitFailure(error, `等待 URL 包含 ${JSON.stringify(target.split(/[?#]/, 1)[0])} 超时。`);
      }
      return { text: `URL 已匹配：${sanitizeDiagnosticUrl(page.url())}` };
    }
    if (args.text || args.selector) {
      const state = ['hidden', 'attached', 'detached'].includes(args.state) ? args.state : 'visible';
      const value = String(args.text || args.selector);
      const kind = args.text ? '文本' : '元素';
      const waitTimeout = timeout || 8000;
      const scope = frameScopeFor(current, args);
      const evalScopeText = async (includeHidden) => {
        if (typeof scope?.evaluate === 'function') {
          return scope.evaluate(WAIT_TEXT_MATCH_FN, { needle: value, includeHidden }).catch(() => ({ matched: false }));
        }
        if (typeof scope?.locator === 'function') {
          return scope.locator(':root').evaluate(WAIT_TEXT_IN_ELEMENT_FN, { needle: value, includeHidden })
            .catch(() => ({ matched: false }));
        }
        return { matched: false };
      };
      let matchNote = '';
      try {
        await stopIfPageGone(page, async () => {
          if (!args.text || state === 'hidden' || state === 'detached') {
            const matches = args.text ? scope.getByText(value) : scope.locator(value);
            // 可见性针对全部匹配项，DOM 挂载状态仍包括隐藏节点。
            const targets = state === 'visible' || state === 'hidden' ? matches.filter({ visible: true }) : matches;
            return targets.first().waitFor({ state, timeout: waitTimeout });
          }
          const includeHidden = state === 'attached';
          const initial = await evalScopeText(includeHidden);
          if (initial?.matched) {
            if (initial.source === 'select_option') matchNote = '，命中可见 <select> 选项';
            else if (initial.source === 'input_value') matchNote = '，命中可见输入框值';
            return;
          }
          const matches = scope.getByText(value);
          const targets = state === 'visible' ? matches.filter({ visible: true }) : matches;
          let finished = false;
          const nativeWait = targets.first().waitFor({ state, timeout: waitTimeout })
            .then(() => ({ source: 'text' }));
          const pollWait = (async () => {
            const deadline = Date.now() + waitTimeout;
            while (!finished && Date.now() < deadline && !current.controlAborted && !page.isClosed()) {
              await new Promise((resolve) => setTimeout(resolve, 60));
              if (finished || current.controlAborted || page.isClosed()) break;
              const hit = await evalScopeText(includeHidden);
              if (hit?.matched) return hit;
            }
            return new Promise((_resolve, reject) => {
              if (finished) return;
              reject(new Error(`Timeout ${waitTimeout}ms exceeded.`));
            });
          })();
          // 防止胜出方返回后落败方抛出 unhandledRejection
          nativeWait.catch(() => {});
          pollWait.catch(() => {});
          try {
            const winner = await Promise.any([nativeWait, pollWait]);
            if (winner?.source === 'select_option') matchNote = '，命中可见 <select> 选项';
            else if (winner?.source === 'input_value') matchNote = '，命中可见输入框值';
          } catch (aggErr) {
            const firstErr = Array.isArray(aggErr?.errors) && aggErr.errors.length ? aggErr.errors[0] : aggErr;
            throw firstErr;
          } finally {
            finished = true;
          }
        }, current);
      } catch (error) {
        throw waitFailure(error, `等待${kind} ${JSON.stringify(value)}（${state}）超时。`);
      }
      return { text: `${kind}状态已达成（${state}${matchNote}）：${value}` };
    }
    await stopIfPageGone(page, () => page.waitForTimeout(timeout || 1000), current);
    return { text: `已等待 ${timeout || 1000}ms` };
  },

  async assert_value(args, current) {
    const page = pageOf(current);
    const blocked = sensitiveMessage(page, '已隐藏表单值校验');
    if (blocked) throw new Error(blocked);
    const expected = args.value !== undefined ? String(args.value) : String(args.expected ?? '');
    const contains = Boolean(args.contains);
    const absent = Boolean(args.absent);
    const waitMs = Math.min(Math.max(Number(args.ms) || 0, 0), 15000);
    const deadline = Date.now() + waitMs;
    const readActual = async () => {
      const { locator } = await resolveTargetLocator(current, args);
      return locator.evaluate((el, patternSource) => {
        const tag = String(el.tagName || '').toLowerCase();
        const type = String(el.type || '').toLowerCase();
        const sensitive = el.hasAttribute?.('data-sensitive') || type === 'password'
          || new RegExp(patternSource, 'i').test([el.type, el.autocomplete, el.name, el.id].join(' '));
        if (sensitive) return { sensitive: true, value: '', labels: [] };
        if (tag === 'input' && (type === 'checkbox' || type === 'radio')) {
          return { sensitive: false, value: String(Boolean(el.checked)), labels: [] };
        }
        if (tag === 'select') {
          const selected = Array.from(el.selectedOptions || []);
          const labels = selected.map((o) => String(o.textContent || o.label || '').trim()).filter(Boolean);
          return { sensitive: false, value: String(el.value ?? ''), labels };
        }
        if (tag === 'input' || tag === 'textarea') {
          return { sensitive: false, value: String(el.value ?? ''), labels: [] };
        }
        return { sensitive: false, value: String(el.textContent || '').trim(), labels: [] };
      }, SENSITIVE_FIELD_PATTERN_SOURCE);
    };
    const matches = (info) => {
      const candidates = [info.value, ...(info.labels || [])];
      const hit = candidates.some((c) => (contains ? c.includes(expected) : c === expected));
      return absent ? !hit : hit;
    };
    let info = await readActual();
    if (info.sensitive) throw new Error('assert_value 禁止读取敏感字段值');
    while (!matches(info) && Date.now() < deadline && !current.controlAborted && !page.isClosed()) {
      await new Promise((resolve) => setTimeout(resolve, 60));
      info = await readActual();
    }
    if (!matches(info)) {
      const shown = info.labels?.length ? `${info.value} (${info.labels.join(', ')})` : info.value;
      throw new Error(`assert_value 失败：实际值 ${JSON.stringify(shown)}，预期${absent ? '不' : ''}${contains ? '包含' : '等于'} ${JSON.stringify(expected)}`);
    }
    return { text: `assert_value 通过：${args.ref || args.selector || args.targetText || '目标'} ${absent ? '不含' : '匹配'} ${JSON.stringify(expected)}` };
  },

  async assert_selector(args, current) {
    const page = pageOf(current);
    const selector = String(args.selector || '').trim();
    if (!selector) throw new Error('assert_selector 需要 selector');
    const state = ['hidden', 'attached', 'detached'].includes(args.state) ? args.state : 'visible';
    const waitMs = Math.min(Math.max(Number(args.ms) || 0, 0), 15000);
    const scope = frameScopeFor(current, args);
    const locator = scope.locator(selector);
    if (args.count != null || args.minCount != null) {
      const deadline = Date.now() + waitMs;
      let count = await locator.count();
      const ok = () => (args.count != null ? count === Number(args.count) : count >= Number(args.minCount));
      while (!ok() && Date.now() < deadline && !current.controlAborted && !page.isClosed()) {
        await new Promise((resolve) => setTimeout(resolve, 60));
        count = await locator.count();
      }
      if (!ok()) {
        const expectDesc = args.count != null ? `等于 ${args.count}` : `至少 ${args.minCount}`;
        throw new Error(`assert_selector 失败：${selector} 匹配 ${count} 个，预期${expectDesc}`);
      }
      return { text: `assert_selector 通过：${selector} 匹配 ${count} 个` };
    }
    const target = state === 'visible' || state === 'hidden' ? locator.filter({ visible: true }).first() : locator.first();
    await stopIfPageGone(page, () => target.waitFor({ state, timeout: waitMs || 3000 }), current);
    return { text: `assert_selector 通过：${selector}（${state}）` };
  },

  async batch(args, current) {
    refuseOffAllowlist(current);
    const steps = Array.isArray(args.steps) ? args.steps : [];
    if (steps.length === 0 || steps.length > 50) {
      throw new Error('batch 的 steps 必须是 1–50 条动作数组。');
    }
    const allowed = new Set(['click', 'dblclick', 'right_click', 'hover', 'fill', 'type', 'press',
      'select', 'check', 'uncheck', 'scroll', 'drag', 'wait', 'dialog', 'assert_value', 'assert_selector']);
    const stopOnError = args.stopOnError !== false;
    const delayMs = Math.min(1000, Math.max(0, Math.round(Number(args.delayMs) || 0)));
    pageOf(current);
    const summary = [];
    if (current.agentControlled) {
      current.controlStatus = `批量执行 ${steps.length} 步`;
      await syncControlOverlay(current, pageOf(current));
    }

    for (let i = 0; i < steps.length; i += 1) {
      if (current.controlAborted) {
        throw new Error(`用户已停止自动控制，批量操作在 ${i}/${steps.length} 步后中止。`);
      }
      const rawStep = steps[i] && typeof steps[i] === 'object' ? steps[i] : {};
      const rawAction = String(rawStep.op || rawStep.action || '').toLowerCase();
      if (!allowed.has(rawAction)) {
        throw new Error(`batch 第 ${i + 1} 步不支持动作：${rawAction || '(空)'}`);
      }
      const stepArgs = { ...rawStep, _fastBatch: i + 1 < steps.length };
      let op = rawAction;
      if (rawAction === 'dblclick') {
        op = 'click';
        stepArgs.clickCount = 2;
      } else if (rawAction === 'right_click') {
        op = 'click';
        stepArgs.button = 'right';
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
    const diagTail = buildDiagnosticTail(current);
    const header = `已完成批量操作 ${steps.length} 步\n${await describePage(current)}`;
    return attachObserveAfter(current, args, {
      text: `${header}\n${summary.join('\n')}${diagTail.text}`,
      diagnostics: diagTail.summary,
      ...sessionDiagnostics(current)
    });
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
      let ownership = 'user';
      if (current.controlAborted) ownership = 'agentDelegatedToUser';
      else if (current.agentControlled) ownership = 'agent';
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
    const ensureNotSensitiveForMutate = (detail) => {
      const blocked = sensitiveMessage(pageOf(current), detail, '请由用户接管完成操作后继续。');
      if (blocked) throw new Error(blocked);
    };
    const pageSdk = {
      url: async () => sanitizeDiagnosticUrl(pageOf(current).url()),
      title: async () => pageTitle(pageOf(current)),
      goto: async (url, opts = {}) => {
        ensureNotAborted();
        // 严禁脚本通过 opts.external 伪造 approvedExternal 绕过域名白名单与人工审批，只信任宿主核准的 args.approvedExternal
        return handlers.navigate({
          url,
          approvedExternal: Boolean(args.approvedExternal),
          timeoutMs: opts.timeout || opts.timeoutMs
        }, current);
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
      click: async (target, opts = {}) => { ensureNotAborted(); ensureNotSensitiveForMutate('已禁止脚本在敏感页自动点击'); return handlers.click(makeTargetArgs(target, { label: opts.label }), current); },
      dblclick: async (target, opts = {}) => { ensureNotAborted(); ensureNotSensitiveForMutate('已禁止脚本在敏感页自动双击'); return handlers.click(makeTargetArgs(target, { clickCount: 2, label: opts.label }), current); },
      hover: async (target, opts = {}) => { ensureNotAborted(); return handlers.hover(makeTargetArgs(target, { label: opts.label }), current); },
      fill: async (target, text, opts = {}) => { ensureNotAborted(); ensureNotSensitiveForMutate('已禁止脚本在敏感页自动填表'); return handlers.fill(makeTargetArgs(target, { text: String(text ?? ''), submit: Boolean(opts.submit) }), current); },
      selectOption: async (target, values) => { ensureNotAborted(); ensureNotSensitiveForMutate('已禁止脚本在敏感页自动选择'); return handlers.select(makeTargetArgs(target, { values: Array.isArray(values) ? values : [String(values)] }), current); },
      press: async (targetOrKey, maybeKey) => {
        ensureNotAborted();
        ensureNotSensitiveForMutate('已禁止脚本在敏感页发送按键');
        if (maybeKey !== undefined) {
          await handlers.click(makeTargetArgs(targetOrKey), current);
          return handlers.press({ key: String(maybeKey) }, current);
        }
        return handlers.press({ key: String(targetOrKey) }, current);
      },
      scroll: async (direction = 'down', amount) => { ensureNotAborted(); return handlers.scroll({ direction, amount }, current); },
      drag: async (source, target, opts = {}) => {
        ensureNotAborted();
        ensureNotSensitiveForMutate('已禁止脚本在敏感页自动拖拽');
        const dragArgs = makeTargetArgs(source, { frame: opts.frame, steps: opts.steps, label: opts.label });
        if (typeof target === 'string') {
          const raw = target.trim();
          if (/^@?e\d+$/i.test(raw)) dragArgs.targetRef = raw.replace(/^@/, '');
          else dragArgs.targetSelector = raw;
        } else if (target && typeof target === 'object') {
          if (target.ref) dragArgs.targetRef = target.ref;
          if (target.selector) dragArgs.targetSelector = target.selector;
          if (target.x !== undefined) dragArgs.targetX = target.x;
          if (target.y !== undefined) dragArgs.targetY = target.y;
          if (target.frame) dragArgs.targetFrame = target.frame;
        }
        return handlers.drag(dragArgs, current);
      },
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
        down: async (opts = {}) => { ensureNotAborted(); refuseOffAllowlist(current); await pageOf(current).mouse.down({ button: opts.button || 'left', clickCount: opts.clickCount || 1 }); },
        up: async (opts = {}) => { ensureNotAborted(); refuseOffAllowlist(current); await pageOf(current).mouse.up({ button: opts.button || 'left', clickCount: opts.clickCount || 1 }); },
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
  }
  };
}
