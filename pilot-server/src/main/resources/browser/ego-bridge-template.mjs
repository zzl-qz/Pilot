// Pilot -> Ego Lite Bridge Runner (executed via `ego-browser nodejs` stdin).
// Host prepends `const __PILOT_REQ__ = {...};` before this template.

function egoSelectorFor(cmd) {
  if (cmd.ref) {
    const r = String(cmd.ref).trim();
    return r.startsWith('@') || r.startsWith('ref=') ? r : `@${r}`;
  }
  if (cmd.selector) return String(cmd.selector).trim();
  if (cmd.role) {
    const role = String(cmd.role).trim();
    const name = cmd.targetText ? `[name*=${JSON.stringify(String(cmd.targetText))}]` : '';
    return `loc=role:${role}${name}`;
  }
  if (cmd.targetText) return `text=${JSON.stringify(String(cmd.targetText))}`;
  return '';
}

async function resolveEgoPage(task, pageLabel) {
  const tabs = await task.tabs();
  if (pageLabel) {
    const found = tabs.find((t) => t.label === pageLabel);
    if (found) return { page: task.page(pageLabel), label: pageLabel };
  }
  const active = tabs.find((t) => t.active);
  if (active && active.label) return { page: task.page(active.label), label: active.label };
  if (active && !active.label && active.page) {
    const adopted = await task.adopt(active.page);
    return { page: adopted, label: adopted.label };
  }
  const firstLabeled = tabs.find((t) => t.label);
  if (firstLabeled) return { page: task.page(firstLabeled.label), label: firstLabeled.label };
  const created = await task.newPage();
  return { page: created, label: created.label };
}

async function dispatchEgoOp(task, page, cmd, req) {
  const op = String(cmd.op || '');
  const sel = egoSelectorFor(cmd);

  if (op === 'navigate') {
    await page.goto(String(cmd.url || ''));
    const url = await page.url();
    const title = await page.title();
    return { text: `已打开（Ego Lite）\nURL: ${url}\n标题: ${title}`, url, title };
  }
  if (op === 'reload') {
    await page.reload();
    return { text: `已刷新（Ego Lite）\nURL: ${await page.url()}` };
  }
  if (op === 'back' || op === 'forward') {
    await page.evaluate((dir) => { if (dir === 'back') history.back(); else history.forward(); }, op);
    await page.waitForLoadState('domcontentloaded', { timeout: 5000 }).catch(() => {});
    return { text: `${op === 'back' ? '已后退' : '已前进'}（Ego Lite）\nURL: ${await page.url()}` };
  }
  if (op === 'describe') {
    const url = await page.url();
    const title = await page.title();
    return { text: `URL: ${url}\n标题: ${title}`, url, title };
  }
  if (op === 'text') {
    const content = await page.evaluate(() => String(document.body?.innerText || '').trim().slice(0, 12000));
    return { text: content || '(页面无正文文本)' };
  }
  if (op === 'links') {
    const links = await page.evaluate(() => Array.from(document.querySelectorAll('a[href]')).slice(0, 80)
      .map((a) => `${(a.innerText || a.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 60)} -> ${a.href}`));
    return { text: links.length ? links.join('\n') : '当前页面没有链接' };
  }
  if (op === 'snapshot' || op === 'observe') {
    const opts = {};
    if (cmd.scope === 'full_page' || cmd.scope === 'subtree') opts.scope = cmd.scope;
    if (cmd.root) opts.root = String(cmd.root);
    const snap = await page.snapshot(opts);
    let shot = null;
    if (op === 'observe' && cmd.screenshotPath) {
      shot = await page.screenshot({ path: String(cmd.screenshotPath) });
    }
    return { text: String(snap || ''), screenshot: shot };
  }
  if (op === 'screenshot') {
    const opts = {};
    if (cmd.path) opts.path = String(cmd.path);
    if (cmd.fullPage) opts.fullPage = true;
    const saved = await page.screenshot(opts);
    return { text: `已截图（Ego Lite）：${saved}`, screenshot: saved };
  }
  if (op === 'click') {
    const labelOpt = cmd.label ? { label: String(cmd.label) } : undefined;
    if (cmd.x != null && cmd.y != null && !sel) {
      await page.mouse.click(Number(cmd.x), Number(cmd.y), {
        ...(labelOpt || {}),
        ...(cmd.button ? { button: String(cmd.button) } : {}),
        ...(cmd.clickCount ? { clickCount: Number(cmd.clickCount) } : {})
      });
      return { text: `已点击坐标 (${cmd.x}, ${cmd.y})` };
    }
    if (Number(cmd.clickCount) === 2) {
      await page.dblclick(sel, labelOpt);
      return { text: `已双击 ${sel}` };
    }
    await page.click(sel, {
      ...(labelOpt || {}),
      ...(cmd.button ? { button: String(cmd.button) } : {})
    });
    return { text: `已点击 ${sel}` };
  }
  if (op === 'hover') {
    const labelOpt = cmd.label ? { label: String(cmd.label) } : undefined;
    if (cmd.x != null && cmd.y != null && !sel) {
      await page.mouse.move(Number(cmd.x), Number(cmd.y), labelOpt);
      return { text: `已悬停 (${cmd.x}, ${cmd.y})` };
    }
    await page.hover(sel, labelOpt);
    return { text: `已悬停 ${sel}` };
  }
  if (op === 'fill') {
    await page.fill(sel, String(cmd.text ?? ''));
    if (cmd.submit) await page.keyboard.press('Enter');
    return { text: `已填写 ${sel}` };
  }
  if (op === 'type') {
    if (sel) await page.focus(sel);
    await page.keyboard.type(String(cmd.text ?? ''));
    return { text: '已键入文本' };
  }
  if (op === 'paste') {
    if (sel) await page.click(sel);
    const payload = cmd.html ? { text: String(cmd.text ?? ''), html: String(cmd.html) } : String(cmd.text ?? '');
    await page.keyboard.paste(payload);
    return { text: '已完成原生粘贴（Ego Lite 剪贴板通道）' };
  }
  if (op === 'press') {
    if (sel) await page.press(sel, String(cmd.key || ''));
    else await page.keyboard.press(String(cmd.key || ''));
    return { text: `已按键 ${cmd.key}` };
  }
  if (op === 'select') {
    const vals = Array.isArray(cmd.values) ? cmd.values.map(String) : [];
    await page.selectOption(sel, vals.length === 1 ? vals[0] : vals);
    return { text: `已选择 ${sel}: ${vals.join(', ')}` };
  }
  if (op === 'check' || op === 'uncheck') {
    const desired = op === 'check';
    await page.click(sel);
    return { text: `${desired ? '已勾选' : '已取消勾选'} ${sel}` };
  }
  if (op === 'drag') {
    const labelOpt = cmd.label ? { label: String(cmd.label) } : undefined;
    if (cmd.toRef || cmd.toSelector) {
      const targetSel = cmd.toRef ? egoSelectorFor({ ref: cmd.toRef }) : String(cmd.toSelector);
      await page.dragAndDrop(sel, targetSel, labelOpt);
      return { text: `已拖拽 ${sel} → ${targetSel}` };
    }
    await page.mouse.move(Number(cmd.x) || 0, Number(cmd.y) || 0, labelOpt);
    await page.mouse.down();
    await page.mouse.move(Number(cmd.toX) || 0, Number(cmd.toY) || 0, labelOpt);
    await page.mouse.up();
    return { text: `已坐标拖拽 (${cmd.x},${cmd.y}) → (${cmd.toX},${cmd.toY})` };
  }
  if (op === 'upload') {
    const files = Array.isArray(cmd.files) ? cmd.files.map(String) : [];
    await page.setInputFiles(sel, files);
    return { text: `已向 ${sel} 上传 ${files.length} 个文件` };
  }
  if (op === 'dialog') {
    if (cmd.accept === false) await page.dismissDialog();
    else await page.acceptDialog(cmd.promptText ? String(cmd.promptText) : undefined);
    return { text: `已处理对话框（${cmd.accept === false ? '取消' : '确认'}）` };
  }
  if (op === 'fill_form') {
    const fields = Array.isArray(cmd.fields) ? cmd.fields : [];
    const lines = [];
    for (const f of fields) {
      const fSel = egoSelectorFor(f);
      const kind = String(f.kind || '').toLowerCase();
      if (kind === 'select') {
        await page.selectOption(fSel, String(f.value ?? ''));
      } else if (kind === 'checkbox' || kind === 'radio') {
        if (f.value !== false && f.value !== 'false') await page.click(fSel);
      } else {
        await page.fill(fSel, String(f.value ?? ''));
      }
      lines.push(`- ${fSel || f.label || 'field'}: ok`);
    }
    if (cmd.submitRef || cmd.submitSelector) {
      await page.click(cmd.submitRef ? egoSelectorFor({ ref: cmd.submitRef }) : String(cmd.submitSelector));
    } else if (cmd.submit) {
      await page.keyboard.press('Enter');
    }
    return { text: `已填写 ${fields.length} 个表单项（Ego Lite）\n${lines.join('\n')}` };
  }
  if (op === 'batch') {
    const steps = Array.isArray(cmd.steps) ? cmd.steps : [];
    const summary = [];
    for (let i = 0; i < steps.length; i += 1) {
      const raw = steps[i] || {};
      const stepOp = String(raw.op || raw.action || '').toLowerCase();
      const normalized = { ...raw, op: stepOp === 'dblclick' || stepOp === 'right_click' ? 'click' : stepOp };
      if (stepOp === 'dblclick') normalized.clickCount = 2;
      if (stepOp === 'right_click') normalized.button = 'right';
      const r = await dispatchEgoOp(task, page, normalized, req);
      summary.push(`${i + 1}. [OK] ${String(r.text || stepOp).split('\n')[0]}`);
    }
    return { text: `已完成批量操作 ${steps.length} 步（Ego Lite）\n${summary.join('\n')}` };
  }
  if (op === 'scroll') {
    const amount = Number(cmd.amount) || 600;
    const dir = String(cmd.direction || 'down').toLowerCase();
    const dy = dir === 'up' || dir === 'top' ? -amount : dir === 'left' || dir === 'right' ? 0 : amount;
    const dx = dir === 'left' ? -amount : dir === 'right' ? amount : 0;
    await page.mouse.wheel(dx, dy);
    return { text: `已滚动 (${dx}, ${dy})` };
  }
  if (op === 'wait') {
    const timeout = Number(cmd.ms) || 8000;
    if (cmd.url) await page.waitForURL(String(cmd.url), { timeout });
    else if (cmd.selector) await page.waitForSelector(String(cmd.selector), { state: cmd.state || 'visible', timeout });
    else if (cmd.loadState) await page.waitForLoadState(String(cmd.loadState), { timeout });
    else await page.waitForTimeout(Number(cmd.ms) || 1000);
    return { text: '等待完成' };
  }
  if (op === 'evaluate') {
    const val = await page.evaluate(String(cmd.expression || ''));
    return { text: typeof val === 'string' ? val : JSON.stringify(val) };
  }
  if (op === 'cdp') {
    const res = await page.cdp(String(cmd.method || ''), cmd.params || {});
    return { text: res === undefined ? 'ok' : JSON.stringify(res, null, 2) };
  }
  if (op === 'fetch') {
    const opts = {};
    if (cmd.method) opts.method = String(cmd.method);
    if (cmd.headers) opts.headers = cmd.headers;
    if (cmd.body != null) opts.body = String(cmd.body);
    if (cmd.saveAs) opts.saveAs = String(cmd.saveAs);
    const res = await page.fetch(String(cmd.url || ''), opts);
    return { text: JSON.stringify(res, null, 2) };
  }
  if (op === 'tabs') {
    const tabs = await task.tabs();
    return { text: JSON.stringify(tabs.map((t) => ({ id: t.label || t.targetId, title: t.title, url: t.url, active: t.active, openedBy: t.openedBy })), null, 2) };
  }
  if (op === 'new_tab') {
    const created = await task.newPage();
    if (cmd.url) await created.goto(String(cmd.url));
    return { text: `已新建标签 ${created.label}`, activePageLabel: created.label, url: await created.url(), title: await created.title() };
  }
  if (op === 'switch_tab') {
    const target = String(cmd.tabId || '').trim();
    const p = task.page(target);
    return { text: `已切换标签 ${target}`, activePageLabel: target, url: await p.url(), title: await p.title() };
  }
  if (op === 'close_tab') {
    const target = String(cmd.tabId || '').trim();
    await task.page(target).close();
    return { text: `已关闭标签 ${target}` };
  }
  if (op === 'task_space') {
    const mode = String(cmd.mode || 'status').toLowerCase();
    if (mode === 'status') {
      const tabs = await task.tabs();
      return {
        text: JSON.stringify({
          spaceId: task.spaceId,
          ownership: task.ownership,
          tabs: tabs.map((t) => ({ id: t.label || t.targetId, title: t.title, url: t.url, active: t.active, openedBy: t.openedBy }))
        }, null, 2)
      };
    }
    if (mode === 'release') {
      await task.release(String(cmd.tabId || req.pageLabel || 'p1'));
      return { text: `已归还标签 ${cmd.tabId || req.pageLabel || 'p1'}` };
    }
    if (mode === 'finish') {
      const keep = Array.isArray(cmd.keep) ? cmd.keep.map(String) : [];
      await task.finish({ keep });
      return { text: JSON.stringify({ finished: true, keep }, null, 2) };
    }
    if (mode === 'adopt') {
      const tabs = await task.tabs();
      const target = tabs.find((t) => !t.label && (!cmd.tabId || t.targetId === cmd.tabId));
      if (!target) return { text: '当前无待接管的未纳管标签' };
      const adopted = await task.adopt(target.page);
      return { text: `已接管标签 ${adopted.label}`, activePageLabel: adopted.label };
    }
  }
  if (op === 'script') {
    const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
    const sleep = (ms) => new Promise((r) => setTimeout(r, Math.max(0, Number(ms) || 0)));
    const fn = new AsyncFunction('task', 'page', 'mouse', 'keyboard', 'sleep', String(cmd.script || ''));
    const ret = await fn(task, page, page.mouse, page.keyboard, sleep);
    return { text: ret === undefined ? '脚本执行完成' : (typeof ret === 'string' ? ret : JSON.stringify(ret, null, 2)) };
  }
  if (op === 'close') {
    await task.finish({ keep: [] });
    return { text: '已结束 Ego Lite 任务空间' };
  }
  throw new Error(`Ego Lite 桥接暂不支持动作：${op}`);
}

try {
  const task = await taskSpace(__PILOT_REQ__.spaceId ?? __PILOT_REQ__.spaceName);
  const resolved = await resolveEgoPage(task, __PILOT_REQ__.pageLabel);
  const out = await dispatchEgoOp(task, resolved.page, __PILOT_REQ__.command || {}, __PILOT_REQ__);
  const activeLabel = out.activePageLabel || resolved.label;
  let finalText = String(out.text ?? '');
  let finalShot = out.screenshot || null;
  if (__PILOT_REQ__.command?.observeAfter && __PILOT_REQ__.command?.op !== 'close') {
    try {
      const obsPage = task.page(activeLabel);
      const afterSnap = await obsPage.snapshot();
      if (afterSnap) finalText += `\n\n[操作后页面观测]\n${afterSnap}`;
      if (!finalShot && __PILOT_REQ__.command?.observeAfterScreenshotPath) {
        finalShot = await obsPage.screenshot({ path: String(__PILOT_REQ__.command.observeAfterScreenshotPath) });
      }
    } catch (obsError) {
      // 页面已关闭或导航中断时跳过操作后观测
      process.stderr.write(`[ego-bridge] observeAfter skipped: ${obsError?.message || obsError}\n`);
    }
  }
  let url = out.url ?? '';
  let title = out.title ?? '';
  if (!url && __PILOT_REQ__.command?.op !== 'close') {
    try { url = await task.page(activeLabel).url(); } catch { /* closed */ }
  }
  if (!title && __PILOT_REQ__.command?.op !== 'close') {
    try { title = await task.page(activeLabel).title(); } catch { /* closed */ }
  }
  console.log('__PILOT_EGO_RESULT__:' + JSON.stringify({
    ok: true,
    text: finalText,
    screenshot: finalShot,
    url,
    title,
    spaceId: task.spaceId,
    activePageLabel: activeLabel
  }));
} catch (error) {
  console.log('__PILOT_EGO_RESULT__:' + JSON.stringify({
    ok: false,
    error: String(error?.message || error)
  }));
  process.exitCode = 1;
}
