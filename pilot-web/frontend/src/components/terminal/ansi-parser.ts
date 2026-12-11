/**
 * 纯 TypeScript ANSI / VT100 终端行缓冲与解析器。
 * 支持 SGR 语义样式类（fg-0..7 / fg-bright / bg-0..7 / bold / dim / italic / underline / reset）、
 * 控制字符（\r / \n / \b / \t）、CSI 清屏/擦行/光标移动，以及 OSC 0/2 标题提取。
 */

interface StyleState {
  fg: number | null; fgBright: boolean; bg: number | null;
  bold: boolean; dim: boolean; italic: boolean; underline: boolean;
}

interface BufferLine { chars: string[]; styles: string[]; }
export interface RenderedTerminalLine { spans: { text: string; classes: string }[]; }
export interface TerminalBufferState {
  lines: BufferLine[]; row: number; col: number; style: StyleState;
  styleKey: string; pending: string; viewportRows: number;
}

const MAX_SCROLLBACK_LINES = 1000;
const MAX_PENDING_ESC = 512;
const TAB_WIDTH = 8;
const OSC_TITLE_RE = /\x1b\][02];([^\x07\x1b]*)(?:\x07|\x1b\\)/g;
const CTRL_STRIP_RE = /[\x00-\x1f\x7f]/g;

const emptyStyle = (): StyleState => ({ fg: null, fgBright: false, bg: null, bold: false, dim: false, italic: false, underline: false });
const emptyLine = (): BufferLine => ({ chars: [], styles: [] });
const sanitizeOscTitle = (raw: string): string => raw.replace(CTRL_STRIP_RE, '').trim().slice(0, 120);

function computeStyleKey(s: StyleState): string {
  const out: string[] = [];
  if (s.fg !== null) out.push(`fg-${s.fg}`);
  if (s.fgBright) out.push('fg-bright');
  if (s.bg !== null) out.push(`bg-${s.bg}`);
  if (s.bold) out.push('bold');
  if (s.dim) out.push('dim');
  if (s.italic) out.push('italic');
  if (s.underline) out.push('underline');
  return out.join(' ');
}

/** 提取文本中最后一个 OSC 0 或 OSC 2 动态标题（兼容 BEL 与 ST 终止符）。 */
export function extractOscTitle(raw: string): string | null {
  if (!raw || !raw.includes('\x1b]')) return null;
  let last: string | null = null;
  OSC_TITLE_RE.lastIndex = 0;
  let match = OSC_TITLE_RE.exec(raw);
  while (match !== null) {
    const clean = sanitizeOscTitle(match[1]);
    if (clean) last = clean;
    match = OSC_TITLE_RE.exec(raw);
  }
  return last;
}

/** 创建空的增量终端缓冲区。 */
export function createTerminalBuffer(viewportRows = 30): TerminalBufferState {
  return { lines: [emptyLine()], row: 0, col: 0, style: emptyStyle(), styleKey: '', pending: '', viewportRows: Math.max(5, viewportRows) };
}

/** 清空当前终端缓冲区显示并重置光标。 */
export function clearTerminalBuffer(state: TerminalBufferState): void {
  state.lines = [emptyLine()]; state.row = 0; state.col = 0; state.pending = '';
}

function ensureLine(state: TerminalBufferState, row: number): BufferLine {
  while (state.lines.length <= row) state.lines.push(emptyLine());
  if (state.lines.length > MAX_SCROLLBACK_LINES) {
    const drop = state.lines.length - MAX_SCROLLBACK_LINES;
    state.lines.splice(0, drop);
    state.row = Math.max(0, state.row - drop);
    return state.lines[Math.min(state.row, state.lines.length - 1)];
  }
  return state.lines[row];
}

function writeChar(state: TerminalBufferState, ch: string): void {
  const line = ensureLine(state, state.row);
  while (line.chars.length < state.col) { line.chars.push(' '); line.styles.push(''); }
  line.chars[state.col] = ch;
  line.styles[state.col] = state.styleKey;
  state.col += 1;
}

function applySgr(state: TerminalBufferState, paramStr: string): void {
  const tokens = paramStr ? paramStr.split(';') : ['0'];
  for (let idx = 0; idx < tokens.length; idx += 1) {
    const code = Number.parseInt(tokens[idx] || '0', 10);
    if (Number.isNaN(code)) continue;
    if (code === 0) { state.style = emptyStyle(); continue; }
    if (code === 38 || code === 48) {
      const mode = tokens[idx + 1];
      if (mode === '5') {
        const idxColor = Number.parseInt(tokens[idx + 2] || '', 10);
        if (code === 38 && idxColor >= 0 && idxColor <= 15) {
          state.style.fg = idxColor % 8;
          state.style.fgBright = idxColor >= 8;
        }
        idx += 2;
      } else if (mode === '2') {
        idx += 4;
      }
      continue;
    }
    const s = state.style;
    if (code === 1) s.bold = true;
    else if (code === 2) s.dim = true;
    else if (code === 3) s.italic = true;
    else if (code === 4) s.underline = true;
    else if (code === 22) { s.bold = false; s.dim = false; }
    else if (code === 23) s.italic = false;
    else if (code === 24) s.underline = false;
    else if (code === 39) { s.fg = null; s.fgBright = false; }
    else if (code === 49) s.bg = null;
    else if (code >= 30 && code <= 37) { s.fg = code - 30; s.fgBright = false; }
    else if (code >= 90 && code <= 97) { s.fg = code - 90; s.fgBright = true; }
    else if (code >= 40 && code <= 47) s.bg = code - 40;
    else if (code >= 100 && code <= 107) s.bg = code - 100;
  }
  state.styleKey = computeStyleKey(state.style);
}

function applyCsi(state: TerminalBufferState, params: string, cmd: string): void {
  if (params.startsWith('?') || params.startsWith('>')) return;
  const nums = params ? params.split(';').map((n) => Number.parseInt(n || '0', 10)) : [];
  const p1 = Number.isNaN(nums[0]) ? 0 : (nums[0] ?? 0);
  const p2 = Number.isNaN(nums[1]) ? 0 : (nums[1] ?? 0);
  if (cmd === 'm') { applySgr(state, params); return; }
  if (cmd === 'J') {
    if (p1 === 2 || p1 === 3) { clearTerminalBuffer(state); return; }
    if (p1 === 0) {
      const line = ensureLine(state, state.row);
      line.chars.length = Math.min(line.chars.length, state.col);
      line.styles.length = line.chars.length;
      state.lines.length = state.row + 1;
    }
    return;
  }
  if (cmd === 'K') {
    const line = ensureLine(state, state.row);
    if (p1 === 2) { line.chars.length = 0; line.styles.length = 0; }
    else if (p1 === 1) {
      for (let i = 0; i < Math.min(state.col, line.chars.length); i += 1) { line.chars[i] = ' '; line.styles[i] = ''; }
    } else {
      line.chars.length = Math.min(line.chars.length, state.col);
      line.styles.length = line.chars.length;
    }
    return;
  }
  if (cmd === 'H' || cmd === 'f') {
    const base = Math.max(0, state.lines.length - state.viewportRows);
    state.row = base + Math.max(0, (p1 || 1) - 1);
    state.col = Math.max(0, (p2 || 1) - 1);
    ensureLine(state, state.row);
    return;
  }
  if (cmd === 'A') state.row = Math.max(0, state.row - Math.max(1, p1));
  else if (cmd === 'B') { state.row += Math.max(1, p1); ensureLine(state, state.row); }
  else if (cmd === 'C') state.col += Math.max(1, p1);
  else if (cmd === 'D') state.col = Math.max(0, state.col - Math.max(1, p1));
  else if (cmd === 'G') state.col = Math.max(0, (p1 || 1) - 1);
  else if (cmd === 'P') {
    const line = ensureLine(state, state.row);
    const del = Math.max(1, p1);
    line.chars.splice(state.col, del);
    line.styles.splice(state.col, del);
  }
}

function parseOsc(input: string, start: number): { next: number; title: string | null } | null {
  for (let i = start + 2; i < input.length; i += 1) {
    const ch = input[i];
    if (ch === '\x07' || (ch === '\x1b' && input[i + 1] === '\\')) {
      const body = input.slice(start + 2, i);
      const next = ch === '\x07' ? i + 1 : i + 2;
      const hasTitle = body.startsWith('0;') || body.startsWith('2;');
      const clean = hasTitle ? sanitizeOscTitle(body.slice(2)) : '';
      return { next, title: clean || null };
    }
  }
  return null;
}

/** 将增量输出块喂入缓冲区，返回本块解析出的最新 OSC 0/2 动态标题（若无则返回 null）。 */
export function feedTerminalBuffer(state: TerminalBufferState, chunk: string): string | null {
  if (!chunk) return null;
  const input = state.pending + chunk;
  state.pending = '';
  let latestTitle: string | null = null;
  let i = 0;
  while (i < input.length) {
    const ch = input[i];
    if (ch === '\x1b') {
      if (i + 1 >= input.length) { state.pending = input.slice(i); break; }
      const next = input[i + 1];
      if (next === '[') {
        let j = i + 2;
        while (j < input.length && !(input.charCodeAt(j) >= 0x40 && input.charCodeAt(j) <= 0x7e)) j += 1;
        if (j >= input.length) {
          if (input.length - i <= MAX_PENDING_ESC) state.pending = input.slice(i);
          break;
        }
        applyCsi(state, input.slice(i + 2, j), input[j]);
        i = j + 1;
        continue;
      }
      if (next === ']') {
        const osc = parseOsc(input, i);
        if (!osc) {
          if (input.length - i <= MAX_PENDING_ESC) state.pending = input.slice(i);
          break;
        }
        if (osc.title) latestTitle = osc.title;
        i = osc.next;
        continue;
      }
      if (next === '(' || next === ')') {
        if (i + 2 >= input.length) { state.pending = input.slice(i); break; }
        i += 3;
        continue;
      }
      i += 2;
      continue;
    }
    if (ch === '\r') { state.col = 0; i += 1; continue; }
    if (ch === '\n') { state.row += 1; state.col = 0; ensureLine(state, state.row); i += 1; continue; }
    if (ch === '\b') { state.col = Math.max(0, state.col - 1); i += 1; continue; }
    if (ch === '\t') {
      const spaces = TAB_WIDTH - (state.col % TAB_WIDTH);
      for (let k = 0; k < spaces; k += 1) writeChar(state, ' ');
      i += 1;
      continue;
    }
    if (ch.charCodeAt(0) >= 0x20 && ch !== '\x7f') writeChar(state, ch);
    i += 1;
  }
  return latestTitle;
}

/** 将缓冲区行转换为合并相邻样式后的轻量渲染模型。 */
export function renderTerminalLines(state: TerminalBufferState): RenderedTerminalLine[] {
  return state.lines.map((line) => {
    const spans: { text: string; classes: string }[] = [];
    let curClasses = '';
    let curText = '';
    for (let i = 0; i < line.chars.length; i += 1) {
      const cls = line.styles[i] || '';
      if (cls !== curClasses && curText) { spans.push({ text: curText, classes: curClasses }); curText = ''; }
      curClasses = cls;
      curText += line.chars[i];
    }
    if (curText) spans.push({ text: curText, classes: curClasses });
    return { spans };
  });
}
