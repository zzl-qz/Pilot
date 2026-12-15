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

function pointerLabelFor(op, cmd) {
  if (cmd.label && String(cmd.label).trim()) return String(cmd.label).trim().slice(0, 32);
  const rawHint = String(cmd.targetText || cmd.role || '').replace(/\s+/g, ' ').trim();
  const hint = rawHint ? rawHint.slice(0, 12) : '';
  if (op === 'dblclick') return hint ? `双击「${hint}」` : '双击元素';
  if (op === 'right_click') return hint ? `右键「${hint}」` : '打开右键菜单';
  if (op === 'click') return hint ? `点击「${hint}」` : '点击页面元素';
  if (op === 'hover') return hint ? `悬停「${hint}」` : '悬停查看';
  if (op === 'drag') return '拖拽元素';
  if (op === 'scroll') {
    const dir = String(cmd.direction || 'down').toLowerCase();
    if (dir === 'up' || dir === 'top') return '向上滚动页面';
    if (dir === 'left' || dir === 'right') return '横向滚动页面';
    return '向下滚动页面';
  }
  return '';
}

async function resolveTaskSpace(req) {
  const op = String(req.command?.op || '').toLowerCase();
  const lifecycleReleaseOp = op === 'release_control' || op === 'handoff' || op === 'close';
  const hasSpaceId = req.spaceId !== null && req.spaceId !== undefined && req.spaceId !== '';

  if (typeof listTaskSpaces === 'function' && hasSpaceId) {
    const spaces = await listTaskSpaces();
    const entry = Array.isArray(spaces)
      ? spaces.find((s) => s && String(s.id) === String(req.spaceId))
      : undefined;
    if (!entry) {
      if (lifecycleReleaseOp) return { task: null, alreadyGone: true };
      return { task: await taskSpace(req.spaceName) };
    }
    if (op === 'release_control' || op === 'handoff') {
      if (entry.ownership !== 'agent') return { task: null, alreadyReleased: true };
      return { task: await taskSpace(entry.id) };
    }
    if (op === 'close') {
      if (entry.ownership === 'user' && typeof claimTaskSpace === 'function') {
        return { task: await claimTaskSpace(entry.id) };
      }
      if (entry.ownership === 'agentDelegatedToUser' && typeof takeOverTaskSpace === 'function') {
        return { task: await takeOverTaskSpace(entry.id) };
      }
      return { task: await taskSpace(entry.id) };
    }
    if (entry.ownership === 'agent') {
      return { task: await taskSpace(entry.id) };
    }
    if (req.reclaim) {
      if (entry.ownership === 'user' && typeof claimTaskSpace === 'function') {
        return { task: await claimTaskSpace(entry.id) };
      }
      if (entry.ownership === 'agentDelegatedToUser' && typeof takeOverTaskSpace === 'function') {
        return { task: await takeOverTaskSpace(entry.id) };
      }
      return { task: await taskSpace(entry.id) };
    }
    return { task: null, userTookOver: true, ownership: entry.ownership };
  }

  if (lifecycleReleaseOp && !hasSpaceId) {
    return { task: null, alreadyGone: true };
  }
  return { task: await taskSpace(hasSpaceId ? req.spaceId : req.spaceName) };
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
  const firstUnlabeled = tabs.find((t) => !t.label && t.page);
  if (firstUnlabeled) {
    const adopted = await task.adopt(firstUnlabeled.page);
    return { page: adopted, label: adopted.label };
  }
  if (typeof task.userPage === 'function') {
    const userPage = task.userPage();
    if (userPage) {
      const adopted = await task.adopt(userPage);
      return { page: adopted, label: adopted.label };
    }
  }
  const created = await task.newPage();
  return { page: created, label: created.label };
}

function formatReceiptNote(receipt) {
  if (!receipt || typeof receipt !== 'object') return '';
  const notes = [];
  if (Array.isArray(receipt.popups) && receipt.popups.length > 0) {
    const labels = receipt.popups.map((p) => p?.label || p?.targetId || 'new-tab').join(', ');
    notes.push(`[新打开标签页: ${labels} — 可通过 switch_tab 切换]`);
  }
  if (receipt.dialog && typeof receipt.dialog === 'object') {
    const kind = receipt.dialog.type || 'dialog';
    const msg = String(receipt.dialog.message || '').replace(/\s+/g, ' ').trim().slice(0, 120);
    notes.push(`[页面弹出对话框(${kind}): ${msg || '(无文本)'} — 请先调用 dialog 处理]`);
  }
  return notes.length ? `\n${notes.join('\n')}` : '';
}

function sanitizeDownloadFilename(name) {
  const base = String(name || 'download.bin').split(/[\\/]/).pop() || 'download.bin';
  const cleaned = base.replace(/[\u0000-\u001f<>:"|?*]+/g, '_').trim();
  return cleaned && cleaned !== '.' && cleaned !== '..' ? cleaned.slice(0, 120) : 'download.bin';
}

function resolveDownloadSavePath(rawTarget, suggested) {
  const target = String(rawTarget || '').trim();
  if (!target) {
    const tmp = String(process.env?.TMPDIR || process.env?.TEMP || '/tmp').replace(/[\\/]+$/, '');
    return `${tmp}/pilot-ego-${Date.now()}-${suggested}`;
  }
  if (/(?:^|[\\/])download-placeholder$/.test(target)) {
    const sep = target.includes('\\') && !target.includes('/') ? '\\' : '/';
    const dir = target.slice(0, target.length - 'download-placeholder'.length).replace(/[\\/]+$/, '');
    return dir ? `${dir}${sep}${suggested}` : suggested;
  }
  return target;
}

async function resolveCheckedState(page, cmd) {
  if (!cmd.selector) return null;
  try {
    return await page.evaluate((selector) => {
      const el = document.querySelector(selector);
      if (!el) return null;
      if (typeof el.checked === 'boolean') return el.checked;
      const aria = el.getAttribute?.('aria-checked');
      if (aria === 'true') return true;
      if (aria === 'false') return false;
      return null;
    }, String(cmd.selector).trim());
  } catch {
    return null;
  }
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
  if (op === 'open') {
    const created = await task.newPage();
    if (cmd.url) await created.goto(String(cmd.url));
    await created.cdp('Page.bringToFront').catch(() => {});
    const url = await created.url();
    const title = await created.title();
    return { text: `已打开新标签 ${created.label}（Ego Lite）\nURL: ${url}\n标题: ${title}`, activePageLabel: created.label, url, title };
  }
  if (op === 'focus') {
    await page.cdp('Page.bringToFront').catch(() => {});
    return { text: '已置前 Ego Lite 当前标签页' };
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
    const shotPath = cmd.path || cmd.screenshotPath;
    if (op === 'observe' && shotPath) {
      shot = await page.screenshot({ path: String(shotPath) });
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
    const clickOp = Number(cmd.clickCount) === 2 ? 'dblclick' : cmd.button === 'right' ? 'right_click' : 'click';
    const labelText = pointerLabelFor(clickOp, cmd);
    const labelOpt = labelText ? { label: labelText } : undefined;
    if (cmd.x != null && cmd.y != null && !sel) {
      const receipt = await page.mouse.click(Number(cmd.x), Number(cmd.y), {
        ...(labelOpt || {}),
        ...(cmd.button ? { button: String(cmd.button) } : {}),
        ...(cmd.clickCount ? { clickCount: Number(cmd.clickCount) } : {})
      });
      return { text: `已点击坐标 (${cmd.x}, ${cmd.y})${formatReceiptNote(receipt)}` };
    }
    if (Number(cmd.clickCount) === 2) {
      const receipt = await page.dblclick(sel, labelOpt);
      return { text: `已双击 ${sel}${formatReceiptNote(receipt)}` };
    }
    const receipt = await page.click(sel, {
      ...(labelOpt || {}),
      ...(cmd.button ? { button: String(cmd.button) } : {})
    });
    return { text: `已点击 ${sel}${formatReceiptNote(receipt)}` };
  }
  if (op === 'hover') {
    const labelText = pointerLabelFor('hover', cmd);
    const labelOpt = labelText ? { label: labelText } : undefined;
    if (cmd.x != null && cmd.y != null && !sel) {
      await page.mouse.move(Number(cmd.x), Number(cmd.y), labelOpt);
      return { text: `已悬停 (${cmd.x}, ${cmd.y})` };
    }
    await page.hover(sel, labelOpt);
    return { text: `已悬停 ${sel}` };
  }
  if (op === 'fill') {
    const receipt = await page.fill(sel, String(cmd.text ?? ''));
    if (cmd.submit) await page.keyboard.press('Enter');
    return { text: `已填写 ${sel}${formatReceiptNote(receipt)}` };
  }
  if (op === 'type') {
    if (sel) await page.focus(sel);
    await page.keyboard.type(String(cmd.text ?? ''));
    return { text: '已键入文本' };
  }
  if (op === 'paste') {
    if (sel) await page.click(sel, { label: pointerLabelFor('click', cmd) || '定位粘贴区域' });
    const payload = cmd.html ? { text: String(cmd.text ?? ''), html: String(cmd.html) } : String(cmd.text ?? '');
    await page.keyboard.paste(payload);
    return { text: '已完成原生粘贴（Ego Lite 剪贴板通道）' };
  }
  if (op === 'press') {
    const receipt = sel ? await page.press(sel, String(cmd.key || '')) : await page.keyboard.press(String(cmd.key || ''));
    return { text: `已按键 ${cmd.key}${formatReceiptNote(receipt)}` };
  }
  if (op === 'select') {
    const vals = Array.isArray(cmd.values) ? cmd.values.map(String) : [];
    const receipt = await page.selectOption(sel, vals.length === 1 ? vals[0] : vals);
    return { text: `已选择 ${sel}: ${vals.join(', ')}${formatReceiptNote(receipt)}` };
  }
  if (op === 'check' || op === 'uncheck') {
    const desired = op === 'check';
    const current = await resolveCheckedState(page, cmd);
    if (current === desired) {
      return { text: `${sel} 已处于${desired ? '勾选' : '未勾选'}状态，无需重复点击` };
    }
    const receipt = await page.click(sel, { label: desired ? '勾选选项' : '取消勾选' });
    return { text: `${desired ? '已勾选' : '已取消勾选'} ${sel}${formatReceiptNote(receipt)}` };
  }
  if (op === 'drag') {
    const labelText = pointerLabelFor('drag', cmd);
    const labelOpt = labelText ? { label: labelText } : undefined;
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
    try {
      const receipt = await page.setInputFiles(sel, files);
      return { text: `已向 ${sel} 上传 ${files.length} 个文件${formatReceiptNote(receipt)}` };
    } catch (directError) {
      if (typeof page.waitForFileChooser !== 'function') throw directError;
      const chooserPromise = page.waitForFileChooser({ timeout: 8000 });
      await page.click(sel, { label: '打开文件选择器' });
      const chooser = await chooserPromise;
      const receipt = await chooser.setFiles(files);
      return { text: `已通过文件选择器上传 ${files.length} 个文件${formatReceiptNote(receipt)}` };
    }
  }
  if (op === 'download') {
    const timeout = Number(cmd.ms) || 30000;
    const downloadPromise = page.waitForEvent('download', { timeout });
    await page.click(sel, { label: pointerLabelFor('click', cmd) || '触发文件下载' });
    const download = await downloadPromise;
    const suggested = sanitizeDownloadFilename(download.suggestedFilename?.());
    const savePath = resolveDownloadSavePath(cmd.path, suggested);
    await download.saveAs(savePath);
    return { text: `已下载文件（Ego Lite）\n文件名: ${suggested}\n保存路径: ${savePath}\n来源: ${download.url?.() || ''}` };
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
    if (dir === 'top' || dir === 'bottom') {
      await page.evaluate((toTop) => {
        window.scrollTo({ top: toTop ? 0 : document.documentElement.scrollHeight, behavior: 'instant' });
      }, dir === 'top');
      return { text: dir === 'top' ? '已滚动至页面顶部' : '已滚动至页面底部' };
    }
    if (sel) {
      await page.hover(sel, { label: '定位滚动区域' }).catch(() => {});
    }
    const dy = dir === 'up' ? -amount : dir === 'left' || dir === 'right' ? 0 : amount;
    const dx = dir === 'left' ? -amount : dir === 'right' ? amount : 0;
    const labelText = pointerLabelFor('scroll', cmd);
    await page.mouse.wheel(dx, dy, labelText ? { label: labelText } : undefined);
    return { text: `已滚动 (${dx}, ${dy})` };
  }
  if (op === 'wait') {
    const timeout = Number(cmd.ms) || 8000;
    if (cmd.url) {
      await page.waitForURL(String(cmd.url), { timeout });
    } else if (cmd.text) {
      const targetText = String(cmd.text);
      const state = cmd.gone ? 'hidden' : (cmd.state || 'visible');
      await page.waitForSelector(`text=${targetText}`, { state, timeout });
    } else if (cmd.selector) {
      await page.waitForSelector(String(cmd.selector), { state: cmd.state || 'visible', timeout });
    } else if (cmd.loadState) {
      await page.waitForLoadState(String(cmd.loadState), { timeout });
    } else {
      await page.waitForTimeout(Number(cmd.ms) || 1000);
    }
    return { text: '等待完成' };
  }
  if (op === 'inspect') {
    const report = await page.evaluate((selector) => {
      const viewport = { width: window.innerWidth, height: window.innerHeight, scrollX: window.scrollX, scrollY: window.scrollY };
      const horizontalOverflow = document.documentElement.scrollWidth > window.innerWidth + 1;
      const brokenImages = Array.from(document.images || [])
        .filter((img) => img.complete && img.naturalWidth === 0)
        .slice(0, 8)
        .map((img) => img.src || img.alt || '(img)');
      let target = null;
      if (selector) {
        const el = document.querySelector(selector);
        if (el) {
          const rect = el.getBoundingClientRect();
          target = {
            tag: el.tagName.toLowerCase(),
            text: String(el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 120),
            disabled: Boolean(el.disabled || el.getAttribute?.('aria-disabled') === 'true'),
            focused: document.activeElement === el,
            rect: { x: Math.round(rect.x), y: Math.round(rect.y), width: Math.round(rect.width), height: Math.round(rect.height) }
          };
        }
      }
      return { viewport, horizontalOverflow, brokenImages, target };
    }, cmd.selector ? String(cmd.selector).trim() : null);
    let shot = null;
    if (cmd.path) {
      shot = await page.screenshot({ path: String(cmd.path), ...(cmd.fullPage ? { fullPage: true } : {}) });
    }
    return { text: `页面检查（Ego Lite）\n${JSON.stringify(report, null, 2)}`, screenshot: shot };
  }
  if (op === 'resize') {
    const width = Math.max(320, Math.min(3840, Number(cmd.width) || 1280));
    const height = Math.max(240, Math.min(2400, Number(cmd.height) || 800));
    await page.cdp('Emulation.setDeviceMetricsOverride', {
      width, height, deviceScaleFactor: 1, mobile: width <= 520
    });
    return { text: `已调整视口尺寸为 ${width}×${height}（Ego Lite）` };
  }
  if (op === 'emulate') {
    const applied = [];
    if (cmd.colorScheme && cmd.colorScheme !== 'no-preference') {
      await page.cdp('Emulation.setEmulatedMedia', {
        features: [{ name: 'prefers-color-scheme', value: String(cmd.colorScheme) }]
      });
      applied.push(`colorScheme=${cmd.colorScheme}`);
    }
    if (cmd.device) {
      const presets = { mobile: [390, 844, true], tablet: [768, 1024, true], desktop: [1280, 800, false] };
      const preset = presets[String(cmd.device).toLowerCase()];
      if (preset) {
        await page.cdp('Emulation.setDeviceMetricsOverride', {
          width: preset[0], height: preset[1], deviceScaleFactor: 1, mobile: preset[2]
        });
        applied.push(`device=${cmd.device}(${preset[0]}x${preset[1]})`);
      }
    }
    return { text: applied.length ? `已应用模拟配置（Ego Lite）：${applied.join('，')}` : '模拟配置未变更' };
  }
  if (op === 'network') {
    const filter = cmd.filter ? String(cmd.filter).toLowerCase() : '';
    const entries = await page.evaluate((needle) => {
      const list = performance.getEntriesByType('resource') || [];
      return list
        .filter((e) => !needle || String(e.name || '').toLowerCase().includes(needle))
        .slice(-40)
        .map((e) => ({
          url: e.name,
          initiatorType: e.initiatorType,
          durationMs: Math.round(e.duration || 0),
          transferSize: e.transferSize ?? null,
          responseStatus: e.responseStatus ?? null
        }));
    }, filter);
    if (!entries.length) {
      return { text: filter ? `未命中包含 "${cmd.filter}" 的资源/请求记录（Ego Lite Performance API）` : '当前页面暂无资源请求记录' };
    }
    const lines = entries.map((e) => `[${e.initiatorType}${e.responseStatus ? ` ${e.responseStatus}` : ''}] ${e.url} (${e.durationMs}ms)`);
    return { text: `页面网络记录（Ego Lite，共 ${entries.length} 条；不含请求/响应体）：\n${lines.join('\n')}` };
  }
  if (op === 'console') {
    return {
      text: 'Ego Lite 为防止站点检测自动化，默认隐藏 CDP Console 日志通道；如需检查页面报错，请用 snapshot / observe 观察页面提示，或在主会话通过受控脚本检查。'
    };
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
    await created.cdp('Page.bringToFront').catch(() => {});
    return { text: `已新建标签 ${created.label}`, activePageLabel: created.label, url: await created.url(), title: await created.title() };
  }
  if (op === 'switch_tab') {
    const target = String(cmd.tabId || '').trim();
    const p = task.page(target);
    await p.cdp('Page.bringToFront').catch(() => {});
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
  if (op === 'release_control') {
    await task.finish({ keep: 'all' });
    return { text: '已释放 Ego Lite 控制并保留结果页' };
  }
  if (op === 'handoff') {
    await task.handOff();
    return { text: '已将 Ego Lite 控制权移交用户' };
  }
  if (op === 'close') {
    await task.finish({ keep: [] });
    return { text: '已结束 Ego Lite 任务空间' };
  }
  throw new Error(`Ego Lite 桥接暂不支持动作：${op}`);
}

try {
  const op = String(__PILOT_REQ__.command?.op || '').toLowerCase();
  const spaceState = await resolveTaskSpace(__PILOT_REQ__);
  if (spaceState.userTookOver) {
    console.log('__PILOT_EGO_RESULT__:' + JSON.stringify({
      ok: false,
      userTookOver: true,
      error: '用户已在 Ego Lite 窗口接管或结束控制，已停止自动操作。请等待用户确认后再继续。'
    }));
    process.exitCode = 1;
  } else if (spaceState.alreadyGone || spaceState.alreadyReleased) {
    console.log('__PILOT_EGO_RESULT__:' + JSON.stringify({
      ok: true,
      text: spaceState.alreadyGone ? 'Ego Lite 任务空间已关闭' : 'Ego Lite 控制权已释放',
      screenshot: null,
      url: '',
      title: '',
      spaceId: __PILOT_REQ__.spaceId ?? null,
      activePageLabel: __PILOT_REQ__.pageLabel || 'p1'
    }));
  } else {
    const task = spaceState.task;
    const lifecycleOp = op === 'release_control' || op === 'handoff' || op === 'close';
    const resolved = lifecycleOp ? { page: null, label: __PILOT_REQ__.pageLabel || 'p1' }
      : await resolveEgoPage(task, __PILOT_REQ__.pageLabel);
    const out = await dispatchEgoOp(task, resolved.page, __PILOT_REQ__.command || {}, __PILOT_REQ__);
    const activeLabel = out.activePageLabel || resolved.label;
    let finalText = String(out.text ?? '');
    let finalShot = out.screenshot || null;
    if (__PILOT_REQ__.command?.observeAfter && !lifecycleOp) {
      try {
        const obsPage = task.page(activeLabel);
        const afterSnap = await obsPage.snapshot();
        if (afterSnap) finalText += `\n\n[操作后页面观测]\n${afterSnap}`;
        const obsShotPath = __PILOT_REQ__.command?.observePath || __PILOT_REQ__.command?.observeAfterScreenshotPath;
        if (!finalShot && obsShotPath) {
          finalShot = await obsPage.screenshot({ path: String(obsShotPath) });
        }
      } catch (obsError) {
        // 页面已关闭或导航中断时跳过操作后观测
        process.stderr.write(`[ego-bridge] observeAfter skipped: ${obsError?.message || obsError}\n`);
      }
    }
    let url = out.url ?? '';
    let title = out.title ?? '';
    if (!url && !lifecycleOp) {
      try { url = await task.page(activeLabel).url(); } catch { /* closed */ }
    }
    if (!title && !lifecycleOp) {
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
  }
} catch (error) {
  console.log('__PILOT_EGO_RESULT__:' + JSON.stringify({
    ok: false,
    error: String(error?.message || error)
  }));
  process.exitCode = 1;
}
