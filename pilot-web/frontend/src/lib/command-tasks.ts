import type { CommandLog, CommandLogChunk } from '../types/runtime.js';
const ACTIVE_STATUSES = new Set(['RUNNING', 'STOPPING']);
const STATUS_LABELS: Record<string, string> = {
  RUNNING: '运行中',
  STOPPING: '停止中',
  COMPLETED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
  TIMED_OUT: '已超时',
  INTERRUPTED: '已中断',
  OUTPUT_LIMIT: '输出已达上限'
};

function normalizedStatus(status: unknown) {
  return String(status || '').trim().toUpperCase();
}

/** 同时接受状态字符串和后端任务对象：传错形态时给出「未知」而不是静默判成非运行中。 */
function statusOf(value: string | { status?: string } | null | undefined) {
  return typeof value === 'string' ? value : (value?.status || '');
}

export type CommandTaskTone = 'running' | 'ok' | 'danger' | 'cancelled';
export type CommandTaskFilter = 'all' | 'running' | 'error';

export interface CommandTaskLike {
  taskId?: string;
  id?: string;
  command?: string;
  status?: string;
  exitCode?: number | null;
}

export interface AnsiSegment {
  text: string;
  classes: string[];
}

export interface AnsiHighlightedPart {
  text: string;
  classes: string[];
  match: boolean;
}

const ANSI_FG_COLORS: Record<number, string> = {
  30: 'ansi-gray',
  31: 'ansi-red',
  32: 'ansi-green',
  33: 'ansi-yellow',
  34: 'ansi-blue',
  35: 'ansi-magenta',
  36: 'ansi-cyan',
  37: 'ansi-white',
  90: 'ansi-gray',
  91: 'ansi-red',
  92: 'ansi-green',
  93: 'ansi-yellow',
  94: 'ansi-blue',
  95: 'ansi-magenta',
  96: 'ansi-cyan',
  97: 'ansi-white'
};

interface AnsiStyleState {
  bold: boolean;
  dim: boolean;
  italic: boolean;
  underline: boolean;
  fg: string;
}

const EMPTY_STYLE: AnsiStyleState = {
  bold: false,
  dim: false,
  italic: false,
  underline: false,
  fg: ''
};

export function isCommandActive(value: string | { status?: string } | null | undefined) {
  return ACTIVE_STATUSES.has(normalizedStatus(statusOf(value)));
}

export function commandStatusLabel(value: string | { status?: string } | null | undefined) {
  return STATUS_LABELS[normalizedStatus(statusOf(value))] || '未知状态';
}

export function commandTaskTone(task: CommandTaskLike | null | undefined): CommandTaskTone {
  const status = normalizedStatus(task?.status);
  if (ACTIVE_STATUSES.has(status)) return 'running';
  if (status === 'CANCELLED' || status === 'STOPPED') return 'cancelled';
  if (status === 'FAILED' || status === 'TIMED_OUT' || status === 'INTERRUPTED' || status === 'OUTPUT_LIMIT') {
    return 'danger';
  }
  if (task?.exitCode != null && task.exitCode !== 0) return 'danger';
  if (status === 'COMPLETED' || task?.exitCode === 0) return 'ok';
  return 'cancelled';
}

export function isCommandError(task: CommandTaskLike | null | undefined): boolean {
  const tone = commandTaskTone(task);
  return tone === 'danger' || tone === 'cancelled';
}

export function countCommandTasks(tasks: readonly CommandTaskLike[]) {
  let running = 0;
  let error = 0;
  for (const task of tasks) {
    const tone = commandTaskTone(task);
    if (tone === 'running') running += 1;
    else if (tone === 'danger' || tone === 'cancelled') error += 1;
  }
  return { all: tasks.length, running, error };
}

export function filterCommandTasks<T extends CommandTaskLike>(tasks: readonly T[], filter: CommandTaskFilter): T[] {
  if (filter === 'running') return tasks.filter((task) => isCommandActive(task));
  if (filter === 'error') return tasks.filter((task) => isCommandError(task));
  return [...tasks];
}

function parseIsoOrEpoch(value: string | number | null | undefined): number {
  if (typeof value === 'number') return Number.isFinite(value) ? value : 0;
  if (!value) return 0;
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : 0;
}

/** 格式化命令耗时：运行中计算到当前时刻，结束态按 startedAt→finishedAt。 */
export function formatCommandDuration(
  task: { startedAt?: string | number | null; finishedAt?: string | number | null } | null | undefined,
  running: boolean,
  now = Date.now()
): string {
  const start = parseIsoOrEpoch(task?.startedAt);
  if (!start) return '';
  const end = parseIsoOrEpoch(task?.finishedAt) || (running ? now : 0);
  if (!end || end < start) return '';
  const ms = end - start;
  if (ms < 1000) return `${ms}ms`;
  if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`;
  const totalSeconds = Math.floor(ms / 1000);
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  return `${minutes}m ${seconds}s`;
}

/**
 * 命令输出里带的是终端控制序列：直接塞进 <pre> 会显示成一堆 `[0m`、`[32m`。
 * 这里剥掉颜色、光标移动、窗口标题（OSC）和进度条用的裸回车，只留人能读的文字。
 */
export function stripAnsi(text: unknown): string {
  return String(text || '')
    .replace(/\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/g, '')
    .replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    .replace(/\u001b[()#][0-9A-Za-z]/g, '')
    .replace(/\u001b[@-Z\\-_]/g, '')
    .replace(/\u001b\[[0-?]*[ -/]*/g, '')
    .replace(/\u001b/g, '')
    .replace(/\r(?!\n)/g, '');
}

function styleClasses(style: AnsiStyleState): string[] {
  const classes: string[] = [];
  if (style.bold) classes.push('ansi-bold');
  if (style.dim) classes.push('ansi-dim');
  if (style.italic) classes.push('ansi-italic');
  if (style.underline) classes.push('ansi-underline');
  if (style.fg) classes.push(style.fg);
  return classes;
}

function sameClasses(a: readonly string[], b: readonly string[]) {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function mapIndexedColor(index: number): string {
  if (!Number.isInteger(index) || index < 0) return '';
  if (index <= 7) return ANSI_FG_COLORS[30 + index] || '';
  if (index <= 15) return ANSI_FG_COLORS[90 + (index - 8)] || '';
  if (index >= 232 && index <= 247) return 'ansi-gray';
  if (index >= 248 && index <= 255) return 'ansi-white';
  return '';
}

function applySgrSequence(style: AnsiStyleState, rawParams: string): AnsiStyleState {
  const next = { ...style };
  const tokens = rawParams === '' ? ['0'] : rawParams.split(';');
  for (let i = 0; i < tokens.length; i += 1) {
    const token = tokens[i];
    if (token === '') {
      Object.assign(next, EMPTY_STYLE);
      continue;
    }
    if (token.includes(':')) {
      const sub = token.split(':').map((part) => (part === '' ? 0 : Number(part)));
      if (sub[0] === 38) {
        next.fg = sub[1] === 5 && sub.length >= 3 ? mapIndexedColor(sub[2]) : '';
      }
      // 忽略 38:2 / 48:2 / 48:5 扩展色或未支持子参数，避免误触发粗体/淡色
      continue;
    }
    const code = Number(token);
    if (!Number.isInteger(code)) continue;
    if (code === 0) {
      Object.assign(next, EMPTY_STYLE);
    } else if (code === 1) {
      next.bold = true;
    } else if (code === 2) {
      next.dim = true;
    } else if (code === 3) {
      next.italic = true;
    } else if (code === 4) {
      next.underline = true;
    } else if (code === 22) {
      next.bold = false;
      next.dim = false;
    } else if (code === 23) {
      next.italic = false;
    } else if (code === 24) {
      next.underline = false;
    } else if (code === 39) {
      next.fg = '';
    } else if (ANSI_FG_COLORS[code]) {
      next.fg = ANSI_FG_COLORS[code];
    } else if (code === 38 || code === 48) {
      const mode = Number(tokens[i + 1]);
      if (mode === 5) {
        if (code === 38) {
          next.fg = i + 2 < tokens.length ? mapIndexedColor(Number(tokens[i + 2])) : '';
        }
        i += 2;
      } else if (mode === 2) {
        if (code === 38) next.fg = '';
        i += 4;
      }
    }
  }
  return next;
}

const ANSI_TOKEN_RE = /\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)|\u001b\[([0-?]*[ -/]*)([@-~])|\u001b[()#][0-9A-Za-z]|\u001b[@-Z\\-_]|\u001b\[[0-?]*[ -/]*|\u001b/g;

/**
 * 轻量纯 TS ANSI SGR 解析器：
 * 解析 0/1/2/3/4/22/23/24/30-37/39/90-97 与扩展色序列为语义样式段，
 * 同时安全剥离非 SGR CSI / OSC / 裸回车控制字符，确保正文与 `stripAnsi` 完全一致。
 */
export function parseAnsiSegments(text: unknown): AnsiSegment[] {
  const input = String(text || '').replace(/\r(?!\n)/g, '');
  if (!input) return [];

  const segments: AnsiSegment[] = [];
  let style: AnsiStyleState = { ...EMPTY_STYLE };
  let cursor = 0;

  const pushText = (chunk: string) => {
    if (!chunk) return;
    const classes = styleClasses(style);
    const prev = segments[segments.length - 1];
    if (prev && sameClasses(prev.classes, classes)) {
      prev.text += chunk;
    } else {
      segments.push({ text: chunk, classes });
    }
  };

  ANSI_TOKEN_RE.lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = ANSI_TOKEN_RE.exec(input)) !== null) {
    if (match.index > cursor) {
      pushText(input.slice(cursor, match.index));
    }
    const csiParams = match[1];
    const csiFinal = match[2];
    if (csiFinal === 'm' && csiParams !== undefined && /^[0-9;:]*$/.test(csiParams)) {
      style = applySgrSequence(style, csiParams);
    }
    cursor = ANSI_TOKEN_RE.lastIndex;
  }

  if (cursor < input.length) {
    pushText(input.slice(cursor));
  }
  return segments;
}

/** 按行拆分 ANSI 段，保留跨行未重置的样式状态。 */
export function splitAnsiLines(segments: readonly AnsiSegment[]): AnsiSegment[][] {
  if (!segments.length) return [];
  const lines: AnsiSegment[][] = [[]];
  for (const segment of segments) {
    const normalized = segment.text.replace(/\r\n/g, '\n');
    const parts = normalized.split('\n');
    for (let i = 0; i < parts.length; i += 1) {
      if (i > 0) lines.push([]);
      const part = parts[i];
      if (part) {
        lines[lines.length - 1].push({ text: part, classes: segment.classes });
      }
    }
  }
  if (lines.length > 1 && lines[lines.length - 1].length === 0) {
    lines.pop();
  }
  return lines;
}

export function findHighlightRanges(text: string, query: string): Array<[number, number]> {
  const needle = query.trim();
  if (!needle || !text) return [];
  const haystack = text.toLowerCase();
  const lowerNeedle = needle.toLowerCase();
  const ranges: Array<[number, number]> = [];
  let from = 0;
  while (from <= haystack.length - lowerNeedle.length) {
    const index = haystack.indexOf(lowerNeedle, from);
    if (index === -1) break;
    ranges.push([index, index + lowerNeedle.length]);
    from = index + lowerNeedle.length;
  }
  return ranges;
}

/** 在单行 ANSI 段上叠加大小写不敏感关键词高亮，支持跨样式片段匹配。 */
export function sliceLineWithMatches(
  segments: readonly AnsiSegment[],
  query: string
): { parts: AnsiHighlightedPart[]; matchCount: number } {
  const needle = query.trim();
  if (!needle) {
    return {
      parts: segments.map((segment) => ({ text: segment.text, classes: segment.classes, match: false })),
      matchCount: 0
    };
  }
  const plain = segments.map((segment) => segment.text).join('');
  const ranges = findHighlightRanges(plain, needle);
  if (!ranges.length) {
    return {
      parts: segments.map((segment) => ({ text: segment.text, classes: segment.classes, match: false })),
      matchCount: 0
    };
  }

  const parts: AnsiHighlightedPart[] = [];
  let globalOffset = 0;
  let rangeIndex = 0;

  for (const segment of segments) {
    const segLen = segment.text.length;
    let localPos = 0;
    while (localPos < segLen) {
      while (rangeIndex < ranges.length && ranges[rangeIndex][1] <= globalOffset + localPos) {
        rangeIndex += 1;
      }
      const currentPos = globalOffset + localPos;
      if (rangeIndex >= ranges.length || ranges[rangeIndex][0] >= globalOffset + segLen) {
        parts.push({ text: segment.text.slice(localPos), classes: segment.classes, match: false });
        break;
      }
      const [matchStart, matchEnd] = ranges[rangeIndex];
      if (currentPos < matchStart) {
        const end = Math.min(segLen, matchStart - globalOffset);
        parts.push({ text: segment.text.slice(localPos, end), classes: segment.classes, match: false });
        localPos = end;
      } else {
        const end = Math.min(segLen, matchEnd - globalOffset);
        parts.push({ text: segment.text.slice(localPos, end), classes: segment.classes, match: true });
        localPos = end;
      }
    }
    globalOffset += segLen;
  }
  return { parts, matchCount: ranges.length };
}

function validOffset(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

function codePointLength(text: string) {
  let count = 0;
  for (let index = 0; index < text.length; count++) {
    index += (text.codePointAt(index) ?? 0) > 0xffff ? 2 : 1;
  }
  return count;
}

/**
 * 合并增量日志；服务端游标按 Unicode 码点计数，始终以 nextOffset 为准。
 * text 保留最近 limit 个 UTF-16 单元，trimmed 统计已省略的码点数。
 */
export function mergeCommandLog(current: Partial<CommandLog> | null | undefined, chunk: CommandLogChunk | null | undefined, limit = 200000): CommandLog {
  const result = {
    text: String(current?.text || ''),
    offset: validOffset(current?.offset) ? current.offset : 0,
    trimmed: validOffset(current?.trimmed) ? current.trimmed : 0,
    truncated: Boolean(current?.truncated || chunk?.truncated),
    eof: Boolean(current?.eof)
  };
  if (!validOffset(chunk?.offset) || !validOffset(chunk?.nextOffset)
      || chunk.nextOffset < chunk.offset || chunk.nextOffset < result.offset) {
    return result;
  }

  const incoming = String(chunk.text || '');
  if (chunk.offset > result.offset) {
    // 缺失的区间不能和已有内容直接拼接，保留新片段并说明省略了前面的内容。
    result.trimmed += codePointLength(result.text) + chunk.offset - result.offset;
    result.text = incoming;
  } else if (chunk.nextOffset > result.offset) {
    const overlap = result.offset - chunk.offset;
    result.text += overlap ? Array.from(incoming).slice(overlap).join('') : incoming;
  }

  // 同游标的重复响应不能清除 EOF；只有追加新内容才可能重新变成未结束。
  result.eof = chunk.nextOffset === result.offset
    ? result.eof || Boolean(chunk.eof)
    : Boolean(chunk.eof);
  result.offset = chunk.nextOffset;

  const maxLength = Number.isFinite(limit) ? Math.max(0, Math.floor(limit)) : 200000;
  let removed = Math.max(0, result.text.length - maxLength);
  if (removed && removed < result.text.length) {
    const previous = result.text.charCodeAt(removed - 1);
    const first = result.text.charCodeAt(removed);
    if (previous >= 0xd800 && previous <= 0xdbff && first >= 0xdc00 && first <= 0xdfff) removed++;
  }
  if (removed) {
    result.trimmed += codePointLength(result.text.slice(0, removed));
    result.text = result.text.slice(removed);
  }
  return result;
}
