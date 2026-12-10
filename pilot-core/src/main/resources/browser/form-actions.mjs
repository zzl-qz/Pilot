// 表单控件交互（勾选/输入/下拉）与导航完成态收尾（从 browser-sidecar 拆出）。
import { loopbackOrigin, publicHttps } from './browser-policy.mjs';
import {
  ACTION_TIMEOUT_MS, CUSTOM_OPTION_SELECTOR, NAVIGATION_TIMEOUT_MS, SENSITIVE_FIELD_PATTERN_SOURCE,
  elementMissing, escapeAttrValue, healNote, sessionDiagnostics
} from './sidecar-helpers.mjs';

export function createFormActions(ctx) {
  const HOST_RULES = ctx.HOST_RULES;
  const prepareTarget = (...a) => ctx.prepareTarget(...a);
  const attachObserveAfter = (...a) => ctx.attachObserveAfter(...a);
  const captureActionBaseline = (...a) => ctx.captureActionBaseline(...a);
  const buildActionDelta = (...a) => ctx.buildActionDelta(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const pageTitle = (...a) => ctx.pageTitle(...a);
  const pageMetadata = (...a) => ctx.pageMetadata(...a);
  const describePage = (...a) => ctx.describePage(...a);
  const detectHumanGate = (...a) => ctx.detectHumanGate(...a);
  const reportNavigation = (...a) => ctx.reportNavigation(...a);
  const reportTabs = (...a) => ctx.reportTabs(...a);
  const publishSnapshot = (...a) => ctx.publishSnapshot(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const settle = (...a) => ctx.settle(...a);
  const stopIfPageGone = (...a) => ctx.stopIfPageGone(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);
  const refuseOffAllowlist = (...a) => ctx.refuseOffAllowlist(...a);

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
    await reportTabs(current);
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

  return {
    toggleOnLocator, fillOnLocator, inspectVisibleCustomOptions, findMatchingCustomOption,
    selectOnLocator, setCheckedState, finishNavigate, navigateHistory
  };
}
