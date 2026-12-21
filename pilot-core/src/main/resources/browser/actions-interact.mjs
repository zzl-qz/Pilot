// DOM 交互处理器（鼠标、键盘、点击、表单、滚动、拖拽、粘贴与弹窗；从 browser-sidecar 拆出）。
import { movePointerSmoothly, transactionalPaste } from './input-clipboard.mjs';
import { createReceiptTracker, formatReceiptSummary } from './script-runner.mjs';
import { ACTION_TIMEOUT_MS, DEFAULT_VIEWPORT, SENSITIVE_FIELD_PATTERN_SOURCE, clickWithInterceptFallback, elementMissing, healNote, normalizePointerCommand, parseBooleanValue, scopedDiagnosticEntries, sensitiveMessage, sessionDiagnostics } from './sidecar-helpers.mjs';

export function createInteractHandlers(ctx) {
  const attachObserveAfter = (...a) => ctx.attachObserveAfter(...a);
  const buildActionDelta = (...a) => ctx.buildActionDelta(...a);
  const captureActionBaseline = (...a) => ctx.captureActionBaseline(...a);
  const describePage = (...a) => ctx.describePage(...a);
  const desktopClipboardBridge = (...a) => ctx.desktopClipboardBridge(...a);
  const emitActionEvent = (...a) => ctx.emitActionEvent(...a);
  const fillOnLocator = (...a) => ctx.fillOnLocator(...a);
  const frameScopeFor = (...a) => ctx.frameScopeFor(...a);
  const headlessMode = (...a) => ctx.headlessMode(...a);
  const moveOverlayCursor = (...a) => ctx.moveOverlayCursor?.(...a);
  const pageOf = (...a) => ctx.pageOf(...a);
  const prepareCoordinates = (...a) => ctx.prepareCoordinates(...a);
  const prepareTarget = (...a) => ctx.prepareTarget(...a);
  const refuseOffAllowlist = (...a) => ctx.refuseOffAllowlist(...a);
  const reportNavigation = (...a) => ctx.reportNavigation(...a);
  const scheduleMirrorRefresh = (...a) => ctx.scheduleMirrorRefresh(...a);
  const selectOnLocator = (...a) => ctx.selectOnLocator(...a);
  const setCheckedState = (...a) => ctx.setCheckedState(...a);
  const settle = (...a) => ctx.settle(...a);
  const shouldRenderPageOverlay = (...a) => (typeof ctx.shouldRenderPageOverlay === 'function' ? ctx.shouldRenderPageOverlay(...a) : true);
  const stopIfPageGone = (...a) => ctx.stopIfPageGone(...a);
  const syncControlOverlay = (...a) => ctx.syncControlOverlay(...a);
  const toggleOnLocator = (...a) => ctx.toggleOnLocator(...a);

  function smoothPointerOptions(current, page, args = null) {
    if (args?._fastBatch) return { instant: true, stepDelayMs: 0 };
    if (current?.agentControlled && shouldRenderPageOverlay(current)) {
      return {
        stepDelayMs: 5,
        onStep: (pt) => moveOverlayCursor(current, page, pt.x, pt.y)
      };
    }
    return { stepDelayMs: 4 };
  }

  function stepSettle(page, current, args) {
    return args?._fastBatch ? settle(page, current, { budgetMs: 450, quietMs: 55 }) : settle(page, current);
  }

  return {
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

  async click(args, current) {
    refuseOffAllowlist(current);
    const inlineDlg = String(args.onDialog || args.dialogAction || '').trim().toLowerCase();
    if (inlineDlg === 'accept' || inlineDlg === 'dismiss') {
      current.nextDialog = { accept: inlineDlg === 'accept', promptText: String(args.promptText ?? '') };
    }
    const fast = Boolean(args._fastBatch);
    const baseline = fast ? null : await captureActionBaseline(current);
    const receiptTracker = createReceiptTracker(current, baseline || sessionDiagnostics(current));
    const button = args.button === 'right' ? 'right' : 'left';
    const clickCount = Number(args.clickCount) === 2 ? 2 : 1;
    const hasLocatorArg = Boolean(args.ref || args.selector || args.targetText || args.role);
    if (!hasLocatorArg && Number.isFinite(Number(args.x)) && Number.isFinite(Number(args.y))) {
      let kind = 'click';
      if (clickCount === 2) kind = 'dblclick';
      else if (button === 'right') kind = 'right_click';
      const { page, x, y, hitSummary } = await prepareCoordinates(current, args.x, args.y, kind);
      await movePointerSmoothly(page, x, y, current, smoothPointerOptions(current, page, args)).catch(() => {});
      await stopIfPageGone(page, () => page.mouse.click(x, y, { button, clickCount }), current);
      await stepSettle(page, current, args);
      const diagAfter = sessionDiagnostics(current);
      const receipt = await receiptTracker.finish({ afterConsoleErrors: diagAfter.consoleErrors, afterFailedRequests: diagAfter.failedRequests });
      const delta = fast ? '' : await buildActionDelta(current, baseline);
      return attachObserveAfter(current, args, {
        receipt,
        text: `已按坐标点击 (${x}, ${y})${hitSummary ? `（命中 ${hitSummary}）` : ''}\n${await describePage(current)}${delta}${formatReceiptSummary(receipt)}`
      });
    }
    const { locator, page, hitPosition, recovered, reanchor, x, y } = await prepareTarget(current, args, 'click', { requireHitTest: true });
    if (Number.isFinite(x) && Number.isFinite(y)) {
      await movePointerSmoothly(page, x, y, current, smoothPointerOptions(current, page, args)).catch(() => {});
    }
    const clickOpts = { timeout: ACTION_TIMEOUT_MS, button, clickCount };
    if (args.force === true) clickOpts.force = true;
    if (hitPosition && !clickOpts.force) clickOpts.position = hitPosition;
    try {
      await stopIfPageGone(page, () => clickWithInterceptFallback(locator, clickOpts, current), current);
    } catch (error) {
      await receiptTracker.finish().catch(() => {});
      throw await elementMissing(error, args);
    }
    await stepSettle(current.page && !current.page.isClosed() ? current.page : page, current, args);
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
    const delta = fast ? '' : await buildActionDelta(current, baseline);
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
      await movePointerSmoothly(page, x, y, current, smoothPointerOptions(current, page)).catch(() => {});
      await stopIfPageGone(page, () => page.mouse.move(x, y), current);
      return { text: `已按坐标悬停 (${x}, ${y})${hitSummary ? `（命中 ${hitSummary}）` : ''}\n${await describePage(current)}` };
    }
    const { locator, page, hitPosition, recovered, x, y } = await prepareTarget(current, args, 'hover', { requireHitTest: true });
    if (Number.isFinite(x) && Number.isFinite(y)) {
      await movePointerSmoothly(page, x, y, current, smoothPointerOptions(current, page)).catch(() => {});
    }
    const hoverOpts = { timeout: ACTION_TIMEOUT_MS };
    if (hitPosition) hoverOpts.position = hitPosition;
    try {
      await stopIfPageGone(page, () => locator.hover(hoverOpts), current);
    } catch (error) {
      throw await elementMissing(error, args);
    }
    return { text: `已悬停 ${args.ref || args.selector || args.targetText || args.role}${healNote(recovered)}\n${await describePage(current)}` };
  },

  async fill(args, current) {
    refuseOffAllowlist(current);
    if (typeof args.text !== 'string') throw new Error('fill 需要 text。');
    const fast = Boolean(args._fastBatch);
    const baseline = fast ? null : await captureActionBaseline(current);
    const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, 'fill');
    let meta;
    try {
      meta = await fillOnLocator(current, page, locator, args.text, { hitPosition });
      if (args.submit) await stopIfPageGone(page, () => page.keyboard.press('Enter'), current);
    } catch (error) {
      throw await elementMissing(error, args);
    }
    await stepSettle(page, current, args);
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
    const delta = fast ? '' : await buildActionDelta(current, baseline);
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
      let mode = 'fill';
      if (['checkbox', 'radio', 'switch', 'toggle'].includes(explicitKind)) mode = 'toggle';
      else if (['select', 'combobox', 'dropdown'].includes(explicitKind)) mode = 'select';
      else if (['text', 'textarea', 'fill', 'input'].includes(explicitKind)) mode = 'fill';
      else if (info.isToggle) mode = 'toggle';
      else if (info.isSelect) mode = 'select';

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

    await stepSettle(pageOf(current), current, args);
    const delta = args._fastBatch ? '' : await buildActionDelta(current, baseline);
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
    await stepSettle(pageOf(current), current, args);
    const delta = args._fastBatch ? '' : await buildActionDelta(current, baseline);
    return attachObserveAfter(current, args, {
      text: `已按下 ${args.key}\n${await describePage(current)}${delta}`
    });
  },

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

  async select(args, current) {
    refuseOffAllowlist(current);
    const values = Array.isArray(args.values) ? args.values.map(String) : [];
    if (values.length === 0) throw new Error('select 需要 values。');
    const fast = Boolean(args._fastBatch);
    const baseline = fast ? null : await captureActionBaseline(current);
    const { locator, page, hitPosition, recovered } = await prepareTarget(current, args, 'select');
    try {
      const chosen = await selectOnLocator(current, page, locator, values, {
        hitPosition,
        frameScope: frameScopeFor(current, args)
      });
      await stepSettle(page, current, args);
      const delta = fast ? '' : await buildActionDelta(current, baseline);
      return attachObserveAfter(current, args, {
        text: `已选择 ${JSON.stringify(chosen)}${healNote(recovered)}\n${await describePage(current)}${delta}`
      });
    } catch (error) {
      throw await elementMissing(error, args);
    }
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
    let dx = 0;
    if (dir === 'left') dx = -step;
    else if (dir === 'right') dx = step;
    let dy = 0;
    if (dir === 'up') dy = -step;
    else if (dir === 'down') dy = step;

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

    const smoothSteps = args._fastBatch ? 1 : Math.max(1, Math.min(6, Math.round(Math.max(Math.abs(dx), Math.abs(dy)) / 90)));
    let pos = null;
    if (smoothSteps <= 1) {
      pos = await page.evaluate(({ dx: deltaX, dy: deltaY }) => {
        window.scrollBy({ left: deltaX, top: deltaY, behavior: 'instant' });
        return {
          scrollX: Math.round(window.scrollX),
          scrollY: Math.round(window.scrollY),
          maxY: Math.max(0, Math.round(document.documentElement.scrollHeight - window.innerHeight))
        };
      }, { dx, dy });
    } else {
      let movedX = 0;
      let movedY = 0;
      for (let i = 1; i <= smoothSteps; i += 1) {
        if (current.controlAborted || page.isClosed()) break;
        const t = i / smoothSteps;
        // easeOutCubic：起滚灵敏、收尾柔和，避免录像与镜像画面瞬跳
        const eased = 1 - Math.pow(1 - t, 3);
        const targetX = i === smoothSteps ? dx : Math.round(dx * eased);
        const targetY = i === smoothSteps ? dy : Math.round(dy * eased);
        const stepX = targetX - movedX;
        const stepY = targetY - movedY;
        movedX = targetX;
        movedY = targetY;
        pos = await page.evaluate(({ dx: sx, dy: sy }) => {
          window.scrollBy({ left: sx, top: sy, behavior: 'instant' });
          return {
            scrollX: Math.round(window.scrollX),
            scrollY: Math.round(window.scrollY),
            maxY: Math.max(0, Math.round(document.documentElement.scrollHeight - window.innerHeight))
          };
        }, { dx: stepX, dy: stepY });
        if (i < smoothSteps) {
          await new Promise((r) => setTimeout(r, 28));
        }
      }
      if (!pos) {
        pos = await page.evaluate(() => ({
          scrollX: Math.round(window.scrollX),
          scrollY: Math.round(window.scrollY),
          maxY: Math.max(0, Math.round(document.documentElement.scrollHeight - window.innerHeight))
        }));
      }
    }
    if (current.agentControlled) {
      const cx = Math.round(vp.width / 2);
      const cy = Math.round(vp.height / 2);
      const dirLabels = { up: '向上', left: '向左', right: '向右' };
      const dirText = dirLabels[dir] || '向下';
      const scrollStatus = `${dirText}滚动（${pos.scrollY}/${pos.maxY}）`;
      await syncControlOverlay(current, page, { x: cx, y: cy, box: null, status: scrollStatus, pulse: false });
      await emitActionEvent(current, page, { kind: 'scroll', status: scrollStatus, x: cx, y: cy, box: null, ref: '', viewport: vp });
    }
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
      await movePointerSmoothly(page, sx, sy, current, { stepDelayMs: 2 }).catch(() => {});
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
      current.lastPointer = { x: tx, y: ty };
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
    const items = scopedDiagnosticEntries(current, current.dialogs).slice(-10);
    if (!items.length) return { text: '当前会话尚未捕获浏览器原生弹窗。' };
    return {
      text: items.map((d) => `[${d.type}] ${d.handled}${d.promptText ? ` (${JSON.stringify(d.promptText)})` : ''}: ${d.message}`).join('\n')
    };
  }
  };
}
