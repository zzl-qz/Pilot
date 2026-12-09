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

export interface CommandFileLink {
  path: string;
  line: number;
  column: number | null;
  raw: string;
}

export interface CommandTextLinkPart {
  text: string;
  link: CommandFileLink | null;
}

export interface CommandLogRenderChunk {
  link: CommandFileLink | null;
  parts: AnsiHighlightedPart[];
}

export interface CommandPromptTask extends CommandTaskLike {
  workdir?: string | null;
  reason?: string | null;
}

export type CommandFailurePromptMode = 'fix' | 'quote';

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

/* ---------- 终端源码路径/行号解析与诊断修复提示 ---------- */

const ALLOWED_SOURCE_EXTENSIONS = new Set([
  'ts', 'tsx', 'mts', 'cts',
  'js', 'jsx', 'mjs', 'cjs',
  'java', 'kt', 'kts', 'scala', 'groovy', 'gradle',
  'py', 'pyi',
  'go', 'rs',
  'c', 'cc', 'cpp', 'cxx', 'h', 'hh', 'hpp', 'hxx', 'm', 'mm',
  'cs', 'fs', 'vb',
  'rb', 'php', 'swift', 'dart', 'lua', 'r', 'ex', 'exs', 'erl', 'clj', 'zig', 'nim', 'pl', 'pm',
  'vue', 'svelte', 'astro',
  'css', 'scss', 'sass', 'less',
  'html', 'htm', 'xhtml', 'svg',
  'json', 'jsonc', 'json5', 'yaml', 'yml', 'toml', 'xml', 'ini', 'conf', 'properties',
  'sql', 'graphql', 'gql', 'proto', 'prisma',
  'sh', 'bash', 'zsh', 'fish', 'ps1', 'bat', 'cmd',
  'md', 'mdx', 'markdown'
]);

const MAX_LINE_NUMBER = 1_000_000;
const MAX_COLUMN_NUMBER = 100_000;
const FORBIDDEN_PREV_CHAR_RE = /[A-Za-z0-9_./\\:@%~-]/;
const MAX_FAILURE_PROMPT_LINES = 60;
const MAX_FAILURE_PROMPT_CHARS = 3200;

interface ScannedFileLink {
  start: number;
  end: number;
  link: CommandFileLink;
}

function escapeRegExp(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function normalizeSlashes(rawPath: string): string {
  const slash = rawPath.replace(/\\/g, '/');
  const unc = slash.startsWith('//');
  const body = slash.slice(unc ? 2 : 0).replace(/\/{2,}/g, '/');
  return unc ? `//${body}` : body;
}

function isWindowsPath(slashPath: string): boolean {
  return /^(?:[A-Za-z]:\/|\/\/)/.test(slashPath);
}

function isAbsoluteSlashPath(slashPath: string): boolean {
  return slashPath.startsWith('/') || isWindowsPath(slashPath);
}

/** macOS 下 /var、/tmp、/etc 实际指向 /private/* 符号链接，剥离该前缀以统一工作区比对。 */
function canonicalizeMacPrivate(slashPath: string): string {
  return slashPath.replace(/^\/private(\/(?:var|tmp|etc)(?:\/|$))/, '$1');
}

function normalizeWorkspaceRoot(workspace: string | undefined): string {
  const trimmed = String(workspace || '').trim();
  if (!trimmed) return '';
  const slash = normalizeSlashes(trimmed);
  if (slash === '/' || /^[A-Za-z]:\/$/.test(slash)) return slash;
  return slash.replace(/\/+$/, '');
}

function stripWorkspacePrefix(absPath: string, workspaceRoot: string): string | null {
  if (!workspaceRoot) return null;
  if (isWindowsPath(workspaceRoot)) {
    const wsPrefix = workspaceRoot.endsWith('/') ? workspaceRoot : `${workspaceRoot}/`;
    if (absPath.toLowerCase().startsWith(wsPrefix.toLowerCase())) {
      return absPath.slice(wsPrefix.length);
    }
    return null;
  }
  const candAbs = canonicalizeMacPrivate(absPath);
  const candWs = canonicalizeMacPrivate(workspaceRoot);
  const wsPrefix = candWs === '/' ? '/' : `${candWs}/`;
  if (candAbs.startsWith(wsPrefix)) {
    return candAbs.slice(wsPrefix.length);
  }
  return null;
}

function hasAllowedSourceExtension(relPath: string): boolean {
  const fileName = relPath.split('/').pop() || '';
  const dotIndex = fileName.lastIndexOf('.');
  if (dotIndex <= 0 || dotIndex === fileName.length - 1) return false;
  const ext = fileName.slice(dotIndex + 1).toLowerCase();
  return ALLOWED_SOURCE_EXTENSIONS.has(ext);
}

function decodeFileUriToPath(rawUri: string): string | null {
  const stripped = rawUri.replace(/^file:\/\//i, '').replace(/^localhost(?=\/)/i, '');
  let decoded: string;
  try {
    decoded = decodeURIComponent(stripped);
  } catch {
    return null;
  }
  // Windows file:///C:/... 在 URL 规范里带前导斜杠，还原为 C:/... 便于统一前缀比对
  if (/^\/+[A-Za-z]:[\\/]/.test(decoded)) {
    return decoded.replace(/^\/+/, '');
  }
  return decoded;
}

function normalizeCommandFilePath(rawPath: string, workspace?: string, workdir?: string): string | null {
  const trimmed = String(rawPath || '').trim();
  if (!trimmed || /[\0\r\n]/.test(trimmed)) return null;

  let candidate = trimmed;
  if (/^file:\/\//i.test(candidate)) {
    const decoded = decodeFileUriToPath(candidate);
    if (!decoded) return null;
    candidate = decoded;
  } else if (/^[A-Za-z][A-Za-z0-9+.-]*:\/\//.test(candidate) || /^node:/i.test(candidate)) {
    return null;
  }

  const slash = normalizeSlashes(candidate);
  const rawSegments = slash.split('/');
  if (rawSegments.some((seg) => seg === '..')) return null;

  const wsRoot = normalizeWorkspaceRoot(workspace);
  let relPath: string;
  let fromAbsolute = false;

  if (isAbsoluteSlashPath(slash)) {
    fromAbsolute = true;
    const stripped = stripWorkspacePrefix(slash, wsRoot);
    if (!stripped) return null;
    relPath = stripped;
  } else {
    relPath = slash;
  }

  const cleanSegments = relPath.split('/').filter((seg) => seg !== '' && seg !== '.');
  if (!cleanSegments.length) return null;
  if (cleanSegments.some((seg) => seg === '..' || seg.toLowerCase() === 'node_modules')) return null;

  relPath = cleanSegments.join('/');

  // 相对路径若运行在工作区子目录（workdir），补全工作区相对前缀以便 openPreview 直接命中文件
  if (!fromAbsolute && wsRoot && workdir) {
    const wdRoot = normalizeWorkspaceRoot(workdir);
    if (wdRoot && isAbsoluteSlashPath(wdRoot)) {
      const wdRel = stripWorkspacePrefix(wdRoot, wsRoot);
      if (wdRel) {
        const wdPrefix = `${wdRel}/`;
        const alreadyPrefixed = isWindowsPath(wsRoot)
          ? relPath.toLowerCase().startsWith(wdPrefix.toLowerCase())
          : relPath.startsWith(wdPrefix);
        if (!alreadyPrefixed) {
          relPath = `${wdRel}/${relPath}`;
        }
      }
    }
  }

  if (!hasAllowedSourceExtension(relPath)) return null;
  return relPath;
}

function parsePositiveInt(raw: string | undefined, max: number): number | null {
  if (!raw) return null;
  const num = Number(raw);
  if (!Number.isSafeInteger(num) || num < 1 || num > max) return null;
  return num;
}

function workspaceWithSpacesPattern(workspace: string | undefined): string {
  const wsRoot = normalizeWorkspaceRoot(workspace);
  if (!wsRoot || !/\s/.test(wsRoot)) return '';

  const variants = new Set<string>([wsRoot]);
  if (!isWindowsPath(wsRoot)) {
    const stripped = canonicalizeMacPrivate(wsRoot);
    if (stripped !== wsRoot) variants.add(stripped);
    else if (/^\/(?:var|tmp|etc)(?:\/|$)/.test(wsRoot)) variants.add(`/private${wsRoot}`);
  }

  const win = isWindowsPath(wsRoot);
  const patterns: string[] = [];
  for (const variant of variants) {
    const escaped = variant.split('').map((ch) => {
      if (ch === '/') return '[\\\\/]';
      if (win && /[A-Za-z]/.test(ch)) return `[${ch.toLowerCase()}${ch.toUpperCase()}]`;
      return escapeRegExp(ch);
    }).join('');
    patterns.push(escaped);
  }
  return patterns.join('|');
}

const LOCATOR_PATTERN = '(?::\\[(\\d+)(?:,\\s*(\\d+))?\\]|:(\\d+)(?::(\\d+))?(?![A-Za-z0-9_])|\\((\\d+)(?:,\\s*(\\d+))?\\))';
const UNQUOTED_PATH_CHAR = '[^\\s"\'`<>()\\[\\]:,;=?|*]';
const BASE_FILE_LINK_SOURCE = [
  // 1) Python Traceback: File "/abs/path/app/main.py", line 42
  '\\bFile\\s+(["\'])([^\'"\\r\\n]+)\\1,\\s*line\\s+(\\d+)(?![A-Za-z0-9_])',
  // 2) 非文件 URL 或 node: 内置模块（整段吞掉，避免误匹配其尾部路径）
  '(?:[hH][tT][tT][pP][sS]?|[wW][sS][sS]?|[fF][tT][pP]|data|webpack|vite):\\/\\/[^\\s"\'`<>()\\[\\]]+|node:[^\\s"\'`<>()\\[\\]]+',
  // 3) file:// URI（Node --test / V8 ESM 堆栈，支持 Unix 与 Windows 盘符）
  `([fF][iI][lL][eE]:\\/\\/(?:\\/+[A-Za-z]:)?${UNQUOTED_PATH_CHAR}+)${LOCATOR_PATTERN}`,
  // 4) 标准路径（POSIX 绝对 / Windows 盘符 / 相对路径）+ 行列定位器
  `((?:[A-Za-z]:[\\\\/])?${UNQUOTED_PATH_CHAR}+)${LOCATOR_PATTERN}`
].join('|');

function buildScannerRegex(workspace?: string): { regex: RegExp; hasWsSpaceBranch: boolean } {
  const wsSpace = workspaceWithSpacesPattern(workspace);
  if (!wsSpace) {
    return { regex: new RegExp(BASE_FILE_LINK_SOURCE, 'g'), hasWsSpaceBranch: false };
  }
  const wsBranch = `((?:${wsSpace})[\\\\/]${UNQUOTED_PATH_CHAR}+)${LOCATOR_PATTERN}`;
  const combined = [
    '\\bFile\\s+(["\'])([^\'"\\r\\n]+)\\1,\\s*line\\s+(\\d+)(?![A-Za-z0-9_])',
    '(?:[hH][tT][tT][pP][sS]?|[wW][sS][sS]?|[fF][tT][pP]|data|webpack|vite):\\/\\/[^\\s"\'`<>()\\[\\]]+|node:[^\\s"\'`<>()\\[\\]]+',
    `([fF][iI][lL][eE]:\\/\\/(?:\\/+[A-Za-z]:)?${UNQUOTED_PATH_CHAR}+)${LOCATOR_PATTERN}`,
    wsBranch,
    `((?:[A-Za-z]:[\\\\/])?${UNQUOTED_PATH_CHAR}+)${LOCATOR_PATTERN}`
  ].join('|');
  return { regex: new RegExp(combined, 'g'), hasWsSpaceBranch: true };
}

function extractLocator(match: RegExpExecArray, baseIndex: number): { line: number | null; column: number | null } {
  const lineRaw = match[baseIndex] || match[baseIndex + 2] || match[baseIndex + 4];
  const colRaw = match[baseIndex + 1] || match[baseIndex + 3] || match[baseIndex + 5];
  return {
    line: parsePositiveInt(lineRaw, MAX_LINE_NUMBER),
    column: parsePositiveInt(colRaw, MAX_COLUMN_NUMBER)
  };
}

function scanFileLinks(text: string, workspace?: string, workdir?: string): ScannedFileLink[] {
  if (!text) return [];
  const { regex, hasWsSpaceBranch } = buildScannerRegex(workspace);
  const results: ScannedFileLink[] = [];
  let match: RegExpExecArray | null;

  while ((match = regex.exec(text)) !== null) {
    const start = match.index;
    const raw = match[0];
    const end = start + raw.length;
    if (start > 0 && FORBIDDEN_PREV_CHAR_RE.test(text[start - 1])) {
      continue;
    }

    let rawPath: string | undefined;
    let line: number | null = null;
    let column: number | null = null;

    if (match[2] !== undefined) {
      // Branch 1: Python Traceback
      rawPath = match[2];
      line = parsePositiveInt(match[3], MAX_LINE_NUMBER);
    } else if (match[4] !== undefined) {
      // Branch 3: file:// URI
      rawPath = match[4];
      ({ line, column } = extractLocator(match, 5));
    } else if (hasWsSpaceBranch && match[11] !== undefined) {
      // Branch 4a: 含空格的工作区绝对路径
      rawPath = match[11];
      ({ line, column } = extractLocator(match, 12));
    } else {
      const pathIdx = hasWsSpaceBranch ? 18 : 11;
      if (match[pathIdx] !== undefined) {
        rawPath = match[pathIdx];
        ({ line, column } = extractLocator(match, pathIdx + 1));
      } else {
        // Branch 2: 非文件 URL 或 node: 内置模块，直接跳过整段
        continue;
      }
    }

    if (!rawPath || line == null) continue;
    const normalizedPath = normalizeCommandFilePath(rawPath, workspace, workdir);
    if (!normalizedPath) continue;

    results.push({
      start,
      end,
      link: { path: normalizedPath, line, column, raw }
    });
  }

  return results;
}

/**
 * 解析终端报错片段中的首个工作区源码路径与行号（跨平台支持 `/`、`\`、macOS `/private/var`、Windows 盘符与 `file://`）。
 * 自动过滤 URL、`node:internal`、`node_modules`、外部绝对路径、`..` 穿越及非源码时间戳/版本号。
 */
export function parseCommandFileLink(
  segmentText: string,
  workspace?: string,
  workdir?: string
): CommandFileLink | null {
  const input = String(segmentText || '');
  if (!input) return null;
  const matches = scanFileLinks(input, workspace, workdir);
  return matches.length ? matches[0].link : null;
}

/** 将单段文本切分为普通文本与可点击源码定位片段，保证拼接后与原文完全一致。 */
export function splitTextWithFileLinks(
  text: string,
  workspace?: string,
  workdir?: string
): CommandTextLinkPart[] {
  const input = String(text || '');
  if (!input) return [];
  const matches = scanFileLinks(input, workspace, workdir);
  if (!matches.length) return [{ text: input, link: null }];

  const parts: CommandTextLinkPart[] = [];
  let cursor = 0;
  for (const hit of matches) {
    if (hit.start > cursor) {
      parts.push({ text: input.slice(cursor, hit.start), link: null });
    }
    parts.push({ text: input.slice(hit.start, hit.end), link: hit.link });
    cursor = hit.end;
  }
  if (cursor < input.length) {
    parts.push({ text: input.slice(cursor), link: null });
  }
  return parts;
}

/**
 * 在已叠加 ANSI 颜色与搜索高亮的行片段上识别并包裹工作区源码链接：
 * 按整行纯文本匹配，既兼容 `tsc --pretty` 将文件名与行号拆成多个 ANSI 颜色段，也保留内部 `<mark>` 高亮。
 */
export function sliceLineWithFileLinks(
  parts: readonly AnsiHighlightedPart[],
  workspace?: string,
  workdir?: string
): CommandLogRenderChunk[] {
  if (!parts.length) return [];
  const plain = parts.map((part) => part.text).join('');
  const links = scanFileLinks(plain, workspace, workdir);
  if (!links.length) return [{ link: null, parts: [...parts] }];

  const chunks: CommandLogRenderChunk[] = [];
  const pushPart = (link: CommandFileLink | null, part: AnsiHighlightedPart) => {
    if (!part.text) return;
    const prev = chunks[chunks.length - 1];
    if (prev && prev.link === link) {
      prev.parts.push(part);
    } else {
      chunks.push({ link, parts: [part] });
    }
  };

  let globalOffset = 0;
  let linkIndex = 0;

  for (const part of parts) {
    const partLen = part.text.length;
    let localPos = 0;
    while (localPos < partLen) {
      while (linkIndex < links.length && links[linkIndex].end <= globalOffset + localPos) {
        linkIndex += 1;
      }
      const currentPos = globalOffset + localPos;
      if (linkIndex >= links.length || links[linkIndex].start >= globalOffset + partLen) {
        pushPart(null, { text: part.text.slice(localPos), classes: part.classes, match: part.match });
        break;
      }
      const hit = links[linkIndex];
      if (currentPos < hit.start) {
        const end = Math.min(partLen, hit.start - globalOffset);
        pushPart(null, { text: part.text.slice(localPos, end), classes: part.classes, match: part.match });
        localPos = end;
      } else {
        const end = Math.min(partLen, hit.end - globalOffset);
        pushPart(hit.link, { text: part.text.slice(localPos, end), classes: part.classes, match: part.match });
        localPos = end;
      }
    }
    globalOffset += partLen;
  }

  return chunks;
}

function extractFailureLogTail(rawLog: string | null | undefined) {
  const clean = stripAnsi(rawLog).replace(/\r\n/g, '\n').replace(/\n+$/, '');
  if (!clean.trim()) {
    return { excerpt: '', omittedLines: 0, omittedChars: false };
  }
  const allLines = clean.split('\n');
  let omittedLines = 0;
  let selected = allLines;
  if (allLines.length > MAX_FAILURE_PROMPT_LINES) {
    omittedLines = allLines.length - MAX_FAILURE_PROMPT_LINES;
    selected = allLines.slice(-MAX_FAILURE_PROMPT_LINES);
  }
  let excerpt = selected.join('\n');
  let omittedChars = false;
  if (excerpt.length > MAX_FAILURE_PROMPT_CHARS) {
    omittedChars = true;
    let start = excerpt.length - MAX_FAILURE_PROMPT_CHARS;
    if (start > 0 && start < excerpt.length) {
      const code = excerpt.charCodeAt(start);
      if (code >= 0xdc00 && code <= 0xdfff) start += 1;
    }
    excerpt = excerpt.slice(start);
  }
  return { excerpt, omittedLines, omittedChars };
}

/**
 * 构造失败命令的诊断修复 / 报错引用提示词：
 * 抽取命令文本、退出码、工作目录与去除 ANSI 后的尾部关键报错（最多 60 行 / 3200 字符）。
 */
export function buildCommandFailurePrompt(
  task: CommandPromptTask | null | undefined,
  plainLog: string | null | undefined,
  mode: CommandFailurePromptMode = 'fix'
): string {
  const command = String(task?.command || task?.taskId || task?.id || '').trim() || '未知命令';
  const statusText = commandStatusLabel(task);
  const exitText = task?.exitCode != null ? `退出码 ${task.exitCode}` : '';
  const statusSummary = exitText ? `${statusText}（${exitText}）` : statusText;
  const workdir = String(task?.workdir || '').trim();
  const reason = String(task?.reason || '').trim();

  const { excerpt, omittedLines, omittedChars } = extractFailureLogTail(plainLog);
  const omissionNote = omittedLines > 0 && omittedChars
    ? `已省略前部 ${omittedLines} 行及超长前缀，保留尾部关键报错`
    : omittedLines > 0
      ? `已省略前部 ${omittedLines} 行，保留尾部 ${MAX_FAILURE_PROMPT_LINES} 行`
      : omittedChars
        ? `已省略前部输出，保留尾部 ${MAX_FAILURE_PROMPT_CHARS} 字符`
        : '';

  const fence = excerpt.includes('```') ? '~~~~' : '```';
  const logSection = excerpt
    ? `${omissionNote ? `尾部关键报错（${omissionNote}）：` : '关键报错输出：'}\n${fence}text\n${excerpt}\n${fence}`
    : '（该命令未产生终端日志输出）';

  if (mode === 'quote') {
    const headerLines = [
      `> 命令报错引用：\`${command}\``,
      `> 状态：${statusSummary}`
    ];
    if (workdir) headerLines.push(`> 工作目录：\`${workdir}\``);
    if (reason) headerLines.push(`> 失败原因：${reason}`);
    return `${headerLines.join('\n')}\n\n${logSection}`;
  }

  const metaLines = [
    `- 命令：\`${command}\``,
    `- 状态：${statusSummary}`
  ];
  if (workdir) metaLines.push(`- 工作目录：\`${workdir}\``);
  if (reason) metaLines.push(`- 失败原因：${reason}`);

  return [
    `以下命令执行失败，请定位报错根因、修复相关代码，并重新运行 \`${command}\` 验证通过：`,
    '',
    ...metaLines,
    '',
    logSection
  ].join('\n');
}
