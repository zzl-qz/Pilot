/**
 * Pilot 自研物理拟真输入 + 三平台事务型原生剪贴板引擎（Humanized Input & Transactional Clipboard）。
 *
 * 核心能力：
 * 1. Minimum-Jerk（最小加加速度）平滑指针轨迹：s(t) = 10t^3 - 15t^4 + 6t^5，自然触发 hover 菜单且精准命中终点；
 * 2. 真实滚轮优先滚入视口（mouse.wheel）：先派发平滑滚轮步进，滚不动再回退 DOM scrollIntoView；
 * 3. 三平台事务型富文本粘贴 keyboard.paste({ text, html })：
 *    备份原剪贴板 → 写入 text/html → 发送平台原生粘贴快捷键（macOS ⌘V / Win&Linux Ctrl+V）→ finally 无条件还原用户原剪贴板；
 *    Electron 桌面端直走原生 clipboard API，非 Electron 跨平台探测原生工具，无头容器降级页内富文本 ClipboardEvent/insertText。
 */

import { execFile, spawn } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

/** 生成 Minimum-Jerk 最小加加速度平滑轨迹点（终态精确落在 (x1, y1)）。 */
export function computeMinimumJerkPath(x0, y0, x1, y1, options = {}) {
  const sx = Number(x0);
  const sy = Number(y0);
  const ex = Number(x1);
  const ey = Number(y1);
  if (!Number.isFinite(ex) || !Number.isFinite(ey)) return [];
  if (!Number.isFinite(sx) || !Number.isFinite(sy)) return [{ x: Math.round(ex), y: Math.round(ey) }];

  const dx = ex - sx;
  const dy = ey - sy;
  const dist = Math.hypot(dx, dy);
  if (dist < 4) return [{ x: Math.round(ex), y: Math.round(ey) }];

  const steps = Math.max(2, Math.min(20, Number(options.steps) || Math.min(12, Math.max(4, Math.round(dist / 75)))));
  // 轻微垂直法向弧度，避免完全笔直的机械直线，同时在起点与终点严格归零。
  const arcMag = options.straight ? 0 : Math.min(10, dist * 0.03);
  const nx = -dy / dist;
  const ny = dx / dist;

  const points = [];
  for (let i = 1; i <= steps; i += 1) {
    const t = i / steps;
    const s = t * t * t * (10 + t * (-15 + 6 * t));
    const arc = Math.sin(Math.PI * t) * arcMag;
    const px = i === steps ? ex : sx + dx * s + nx * arc;
    const py = i === steps ? ey : sy + dy * s + ny * arc;
    points.push({ x: Math.round(px), y: Math.round(py) });
  }
  return points;
}

/** 沿 Minimum-Jerk 轨迹移动鼠标，并实时记录最后指针坐标以便后续平滑衔接。 */
export async function movePointerSmoothly(page, x1, y1, current = null, options = {}) {
  const start = current?.lastPointer || null;
  const pts = start && !options.instant
    ? computeMinimumJerkPath(start.x, start.y, x1, y1, options)
    : [{ x: Math.round(x1), y: Math.round(y1) }];
  const stepDelayMs = Math.max(0, Math.min(18, Number(options.stepDelayMs) ?? 4));
  const onStep = typeof options.onStep === 'function' ? options.onStep : null;
  for (let i = 0; i < pts.length; i += 1) {
    if (current?.controlAborted || page.isClosed?.()) break;
    await page.mouse.move(pts[i].x, pts[i].y);
    if (onStep && (i === 0 || i === pts.length - 1 || i % 2 === 0)) {
      await onStep(pts[i]).catch(() => {});
    }
    if (stepDelayMs > 0 && i < pts.length - 1) {
      await new Promise((r) => setTimeout(r, stepDelayMs));
    }
  }
  if (current) {
    current.lastPointer = { x: Math.round(x1), y: Math.round(y1) };
  }
}

/**
 * 真实滚轮优先将目标元素滚入视口（对标 ego wheel-first 自动滚动）：
 * 仅在元素超出视口可见带时启动，最多执行 maxTicks 次平滑滚轮步进；若滚轮未产生位移则回退 DOM scrollIntoView。
 */
export async function wheelScrollTargetIntoView(page, locator, current = null, options = {}) {
  if (!page || !locator || page.isClosed?.()) return { scrolled: false, mode: 'none' };
  const maxTicks = Math.max(1, Math.min(8, Number(options.maxTicks) || 5));
  const margin = Math.max(24, Number(options.margin) || 72);

  const readState = async () => {
    const vp = page.viewportSize?.() || await page.evaluate(() => ({ width: window.innerWidth, height: window.innerHeight })).catch(() => ({ width: 1280, height: 800 }));
    const box = await locator.boundingBox?.().catch(() => null);
    return { vp, box };
  };

  let { vp, box } = await readState();
  if (!box) {
    await locator.evaluate((el) => el.scrollIntoView?.({ block: 'center', inline: 'center', behavior: 'instant' })).catch(() => {});
    return { scrolled: true, mode: 'dom-fallback' };
  }
  const inView = (b, v) => b.y >= margin && (b.y + b.height) <= (v.height - margin)
    && b.x >= 0 && (b.x + b.width) <= v.width;
  if (inView(box, vp)) return { scrolled: false, mode: 'already-visible' };

  // 先把指针置于视口中央安全区域再发送真实滚轮
  const wheelX = Math.round(vp.width / 2);
  const wheelY = Math.round(vp.height / 2);
  await page.mouse.move(wheelX, wheelY).catch(() => {});
  let movedByWheel = false;

  for (let tick = 0; tick < maxTicks; tick += 1) {
    if (current?.controlAborted || page.isClosed?.()) break;
    const targetCenterY = box.y + box.height / 2;
    const deltaY = Math.max(-720, Math.min(720, Math.round(targetCenterY - vp.height / 2)));
    const targetCenterX = box.x + box.width / 2;
    const deltaX = (box.x < 0 || box.x + box.width > vp.width)
      ? Math.max(-480, Math.min(480, Math.round(targetCenterX - vp.width / 2)))
      : 0;
    if (Math.abs(deltaY) < 16 && Math.abs(deltaX) < 16) break;

    const prevY = box.y;
    const prevX = box.x;
    await page.mouse.wheel(deltaX, deltaY).catch(() => {});
    await new Promise((r) => setTimeout(r, 45));

    const next = await readState();
    if (!next.box) break;
    const moved = Math.abs(next.box.y - prevY) >= 4 || Math.abs(next.box.x - prevX) >= 4;
    box = next.box;
    vp = next.vp;
    if (!moved) break;
    movedByWheel = true;
    if (inView(box, vp)) return { scrolled: true, mode: 'wheel' };
  }

  if (!inView(box, vp)) {
    await locator.evaluate((el) => el.scrollIntoView?.({ block: 'center', inline: 'center', behavior: 'instant' })).catch(() => {});
    return { scrolled: true, mode: movedByWheel ? 'wheel+dom-fallback' : 'dom-fallback' };
  }
  return { scrolled: movedByWheel, mode: movedByWheel ? 'wheel' : 'none' };
}

/** 根据运行平台返回原生粘贴快捷键（macOS Meta+v，Windows/Linux Control+v）。 */
export function nativePasteShortcut(platform = process.platform) {
  return platform === 'darwin' ? 'Meta+v' : 'Control+v';
}

/** 构造 Windows CF_HTML 剪贴板头，确保富文本粘贴在 Windows Chrome/Edge/Electron 中生效。 */
export function buildWindowsCfHtml(htmlFragment) {
  const fragment = String(htmlFragment ?? '');
  const prefix = '<html><body><!--StartFragment-->';
  const suffix = '<!--EndFragment--></body></html>';
  const body = prefix + fragment + suffix;
  const headerTemplate =
    'Version:0.9\r\n'
    + 'StartHTML:0000000000\r\n'
    + 'EndHTML:0000000000\r\n'
    + 'StartFragment:0000000000\r\n'
    + 'EndFragment:0000000000\r\n';
  const startHtml = Buffer.byteLength(headerTemplate, 'utf8');
  const startFragment = startHtml + Buffer.byteLength(prefix, 'utf8');
  const endFragment = startFragment + Buffer.byteLength(fragment, 'utf8');
  const endHtml = startHtml + Buffer.byteLength(body, 'utf8');
  const pad = (n) => String(n).padStart(10, '0');
  const header =
    'Version:0.9\r\n'
    + `StartHTML:${pad(startHtml)}\r\n`
    + `EndHTML:${pad(endHtml)}\r\n`
    + `StartFragment:${pad(startFragment)}\r\n`
    + `EndFragment:${pad(endFragment)}\r\n`;
  return header + body;
}

async function execWithStdin(file, args, stdinText = null, timeoutMs = 2500) {
  return new Promise((resolve, reject) => {
    const child = execFile(file, args, { timeout: timeoutMs, maxBuffer: 4 * 1024 * 1024 }, (error, stdout, stderr) => {
      if (error) reject(Object.assign(error, { stderr }));
      else resolve(String(stdout ?? ''));
    });
    if (stdinText !== null && child.stdin) {
      child.stdin.end(String(stdinText), 'utf8');
    }
  });
}

async function execWriteDetachedStdio(file, args, stdinText, timeoutMs = 2500) {
  return new Promise((resolve, reject) => {
    const child = spawn(file, args, { stdio: ['pipe', 'ignore', 'ignore'] });
    const timer = setTimeout(() => {
      if (!child.killed && child.exitCode === null) {
        child.kill('SIGKILL');
      }
      reject(new Error(`${file} timed out`));
    }, timeoutMs);
    child.once('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });
    child.once('close', (code) => {
      clearTimeout(timer);
      if (code === 0) resolve('');
      else reject(new Error(`${file} exited with ${code}`));
    });
    if (child.stdin) child.stdin.end(String(stdinText ?? ''), 'utf8');
  });
}

const DARWIN_WRITE_RICH_JXA = [
  'ObjC.import("AppKit");',
  'ObjC.import("Foundation");',
  'function run(argv) {',
  '  const data = $.NSData.dataWithContentsOfFile(argv[0]);',
  '  const raw = ObjC.unwrap($.NSString.alloc.initWithDataEncoding(data, $.NSUTF8StringEncoding));',
  '  const payload = JSON.parse(raw);',
  '  const pb = $.NSPasteboard.generalPasteboard;',
  '  pb.clearContents;',
  '  if (payload.html) pb.setStringForType(payload.html, $.NSPasteboardTypeHTML);',
  '  pb.setStringForType(payload.text || "", $.NSPasteboardTypeString);',
  '}'
].join('\n');

const DARWIN_READ_HTML_JXA = [
  'ObjC.import("AppKit");',
  'const pb = $.NSPasteboard.generalPasteboard;',
  'const val = pb.stringForType($.NSPasteboardTypeHTML);',
  'val ? ObjC.unwrap(val) : "";'
].join('\n');

const WIN_WRITE_TEXT_PS = '[Console]::InputEncoding=[System.Text.UTF8Encoding]::new($false); $t=[Console]::In.ReadToEnd(); Set-Clipboard -Value $t';
const WIN_WRITE_RICH_PS = [
  '[Console]::InputEncoding=[System.Text.UTF8Encoding]::new($false);',
  'Add-Type -AssemblyName System.Windows.Forms;',
  '$p=[Console]::In.ReadToEnd() | ConvertFrom-Json;',
  '$d=New-Object System.Windows.Forms.DataObject;',
  '$d.SetData([System.Windows.Forms.DataFormats]::UnicodeText, [string]$p.text);',
  '$d.SetData([System.Windows.Forms.DataFormats]::Html, [string]$p.cfHtml);',
  '[System.Windows.Forms.Clipboard]::SetDataObject($d, $true);'
].join(' ');
const WIN_READ_TEXT_PS = '[Console]::OutputEncoding=[System.Text.UTF8Encoding]::new($false); Get-Clipboard -Raw';

/** Windows 优先探测 pwsh.exe，缺失时回退 powershell.exe。 */
export async function resolveWindowsPowerShell(execFn = execFileAsync) {
  for (const shell of ['pwsh.exe', 'powershell.exe']) {
    try {
      await execFn(shell, ['-NoProfile', '-NonInteractive', '-Command', '1'], { timeout: 1200 });
      return shell;
    } catch (err) {
      void err;
    }
  }
  return 'powershell.exe';
}

/** 读取/写入/恢复非 Electron 宿主剪贴板的跨平台适配器（macOS / Windows / Linux），大内容统一走 stdin/临时文件。 */
export async function probeOsClipboardAdapter(platform = process.platform, deps = {}) {
  const runExecFile = deps.execFileAsync || execFileAsync;
  const runWithStdin = deps.execWithStdin || execWithStdin;
  const runDetached = deps.execWriteDetachedStdio || execWriteDetachedStdio;

  if (platform === 'darwin') {
    const writeRichViaTempFile = async (text, html) => {
      const dir = mkdtempSync(join(tmpdir(), 'pilot-clip-'));
      const payloadFile = join(dir, 'payload.json');
      try {
        writeFileSync(payloadFile, JSON.stringify({ text: String(text ?? ''), html: String(html ?? '') }), 'utf8');
        await runWithStdin('osascript', ['-l', 'JavaScript', '-', payloadFile], DARWIN_WRITE_RICH_JXA, 3000);
      } finally {
        rmSync(dir, { recursive: true, force: true });
      }
    };
    return {
      kind: 'darwin-pbcopy',
      async read() {
        const text = await runWithStdin('pbpaste', []).catch(() => '');
        const html = await runWithStdin('osascript', ['-l', 'JavaScript', '-'], DARWIN_READ_HTML_JXA, 1500)
          .then((v) => v.trimEnd())
          .catch(() => '');
        return { text, html, hasContent: Boolean(text || html) };
      },
      async write({ text = '', html = '' }) {
        if (html) {
          await writeRichViaTempFile(text, html);
          return;
        }
        await runWithStdin('pbcopy', [], String(text));
      },
      async restore(saved) {
        if (saved?.html) {
          await writeRichViaTempFile(saved.text ?? '', saved.html).catch(() => {});
          return;
        }
        if (saved && saved.hasContent === false && !saved.text) return;
        await runWithStdin('pbcopy', [], String(saved?.text ?? '')).catch(() => {});
      }
    };
  }
  if (platform === 'win32') {
    const shell = await resolveWindowsPowerShell(runExecFile);
    return {
      kind: shell === 'pwsh.exe' ? 'win32-pwsh' : 'win32-powershell',
      shell,
      async read() {
        const text = await runWithStdin(shell, ['-NoProfile', '-NonInteractive', '-Command', WIN_READ_TEXT_PS])
          .catch(() => '');
        return { text, hasContent: Boolean(text) };
      },
      async write({ text = '', html = '' }) {
        if (html) {
          const cfHtml = buildWindowsCfHtml(html);
          const payload = JSON.stringify({ text: String(text), cfHtml });
          await runWithStdin(shell, ['-NoProfile', '-NonInteractive', '-STA', '-Command', WIN_WRITE_RICH_PS], payload, 4000);
          return;
        }
        await runWithStdin(shell, ['-NoProfile', '-NonInteractive', '-Command', WIN_WRITE_TEXT_PS], String(text), 3500);
      },
      async restore(saved) {
        if (saved?.html) {
          const payload = JSON.stringify({ text: String(saved.text ?? ''), cfHtml: buildWindowsCfHtml(saved.html) });
          await runWithStdin(shell, ['-NoProfile', '-NonInteractive', '-STA', '-Command', WIN_WRITE_RICH_PS], payload, 3500)
            .catch(() => {});
          return;
        }
        if (saved && saved.hasContent === false && !saved.text) return;
        await runWithStdin(shell, ['-NoProfile', '-NonInteractive', '-Command', WIN_WRITE_TEXT_PS], String(saved?.text ?? ''), 3000)
          .catch(() => {});
      }
    };
  }
  // Linux：依次能力探测 Wayland (wl-clipboard) → X11 (xclip) → X11 (xsel)
  if (process.env.WAYLAND_DISPLAY) {
    try {
      await runExecFile('wl-paste', ['--version'], { timeout: 800 });
      return {
        kind: 'linux-wayland',
        async read() {
          const text = await runWithStdin('wl-paste', ['--no-newline']).catch(() => '');
          return { text };
        },
        async write({ text = '', html = '' }) {
          if (html) await runWithStdin('wl-copy', ['--type', 'text/html'], String(html));
          else await runWithStdin('wl-copy', [], String(text));
        },
        async restore(saved) {
          await runWithStdin('wl-copy', [], String(saved?.text ?? '')).catch(() => {});
        }
      };
    } catch (err) {
      // 回落 X11
      void err;
    }
  }
  if (process.env.DISPLAY) {
    try {
      await runExecFile('xclip', ['-version'], { timeout: 800 });
      return {
        kind: 'linux-xclip',
        async read() {
          const text = await runWithStdin('xclip', ['-selection', 'clipboard', '-o']).catch(() => '');
          return { text };
        },
        async write({ text = '', html = '' }) {
          if (html) await runDetached('xclip', ['-selection', 'clipboard', '-t', 'text/html', '-i'], String(html));
          else await runDetached('xclip', ['-selection', 'clipboard', '-i'], String(text));
        },
        async restore(saved) {
          await runDetached('xclip', ['-selection', 'clipboard', '-i'], String(saved?.text ?? '')).catch(() => {});
        }
      };
    } catch (err) {
      // 回落 xsel
      void err;
    }
    try {
      await runExecFile('xsel', ['--version'], { timeout: 800 });
      return {
        kind: 'linux-xsel',
        async read() {
          const text = await runWithStdin('xsel', ['--clipboard', '--output']).catch(() => '');
          return { text };
        },
        async write({ text = '' }) {
          await runDetached('xsel', ['--clipboard', '--input'], String(text));
        },
        async restore(saved) {
          await runDetached('xsel', ['--clipboard', '--input'], String(saved?.text ?? '')).catch(() => {});
        }
      };
    } catch (err) {
      // 无可用 X11 工具
      void err;
    }
  }
  return null;
}

/** 纯无头/无系统剪贴板降级方案：派发富文本 ClipboardEvent('paste')，若未消费再回落 insertText。 */
export async function dispatchSyntheticPaste(page, { text = '', html = '' }) {
  const consumed = await page.evaluate(({ plain, rich }) => {
    const active = document.activeElement || document.body;
    if (!active) return false;
    try {
      const dt = new DataTransfer();
      if (plain) dt.setData('text/plain', plain);
      if (rich) dt.setData('text/html', rich);
      const evt = new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true });
      const notPrevented = active.dispatchEvent(evt);
      if (!notPrevented) return true;
      if (rich && typeof document.execCommand === 'function' && active.isContentEditable) {
        return document.execCommand('insertHTML', false, rich);
      }
      return false;
    } catch {
      return false;
    }
  }, { plain: String(text), rich: String(html || '') }).catch(() => false);

  if (!consumed && text) {
    await page.keyboard.insertText(String(text));
  }
  return { ok: true, mode: consumed ? 'synthetic-paste-event' : 'keyboard-insertText', restoredClipboard: false };
}

/**
 * 事务型粘贴主入口：
 * 1. Electron 桌面端优先通过 desktopClipboard 回调（直接走 electron.clipboard 全格式无损备份与还原）；
 * 2. 有头本机 Chromium 走三平台原生剪贴板适配器；
 * 3. 无头容器/无剪贴板环境自动降级页内富文本合成粘贴。
 */
export async function transactionalPaste({
  page,
  text = '',
  html = '',
  desktopClipboard = null,
  headless = false,
  platform = process.platform
}) {
  const plain = String(text ?? '');
  const rich = String(html ?? '');
  if (!plain && !rich) throw new Error('paste 需要 text 或 html');

  const chord = nativePasteShortcut(platform);
  if (desktopClipboard) {
    const saved = await desktopClipboard.read();
    try {
      await desktopClipboard.write({ text: plain, html: rich });
      await page.keyboard.press(chord);
      await new Promise((r) => setTimeout(r, 90));
      return { ok: true, mode: 'electron-native-clipboard', shortcut: chord, restoredClipboard: true };
    } finally {
      await desktopClipboard.restore(saved).catch(() => {});
    }
  }

  if (!headless) {
    const adapter = await probeOsClipboardAdapter(platform);
    if (adapter) {
      const saved = await adapter.read();
      try {
        await adapter.write({ text: plain, html: rich });
        await page.keyboard.press(chord);
        await new Promise((r) => setTimeout(r, 90));
        return { ok: true, mode: adapter.kind, shortcut: chord, restoredClipboard: true };
      } finally {
        await adapter.restore(saved).catch(() => {});
      }
    }
  }

  return dispatchSyntheticPaste(page, { text: plain, html: rich });
}
