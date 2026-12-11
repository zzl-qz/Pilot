import { detectCodeLanguage } from '../../lib/code-highlight.js';

export interface LineSelectionRange {
  start: number;
  end: number;
  count: number;
}

export interface LineSelectionState {
  anchor: number;
  focus: number;
}

export type PreviewPairPromptKind = 'explain' | 'review' | 'ask';

export interface PreviewPairPromptOptions {
  path: string;
  start: number;
  end: number;
  snippet: string;
  question?: string;
}

export interface PreviewComposerQuoteOptions {
  path: string;
  start: number;
  end: number;
  snippet: string;
}

function clampLine(value: number, maxLine: number): number {
  const n = Number.isFinite(value) ? Math.trunc(value) : 1;
  return Math.min(maxLine, Math.max(1, n));
}

function normalizeUnboundedRange(start: number, end: number): { start: number; end: number; count: number } {
  const a = Number.isFinite(start) ? Math.max(1, Math.trunc(start)) : 1;
  const b = Number.isFinite(end) ? Math.max(1, Math.trunc(end)) : a;
  const lo = Math.min(a, b);
  const hi = Math.max(a, b);
  return { start: lo, end: hi, count: hi - lo + 1 };
}

function normalizeDisplayPath(path: string): string {
  const normalized = String(path || '').trim().replace(/\\/g, '/').replace(/\/+$/, '');
  return normalized || '当前文件';
}

function extractBaseName(path: string): string {
  const normalized = normalizeDisplayPath(path);
  const idx = normalized.lastIndexOf('/');
  return idx >= 0 ? normalized.slice(idx + 1) || normalized : normalized;
}

/** 根据代码正文动态计算更长的 Markdown 反引号围栏，避免代码内含 ``` 时截断引用块。 */
function safeCodeFence(code: string): string {
  let maxTicks = 2;
  for (const match of code.matchAll(/`+/g)) {
    if (match[0].length > maxTicks) maxTicks = match[0].length;
  }
  return '`'.repeat(maxTicks + 1);
}

function formatFencedSnippet(path: string, snippet: string): string {
  const body = String(snippet || '').trimEnd();
  if (!body) return '';
  const fence = safeCodeFence(body);
  const lang = detectCodeLanguage(path) || '';
  return `${fence}${lang}\n${body}\n${fence}`;
}

/** 将 1-based 行号起止钳制到 `[1, totalLines]` 并自动交换倒序区间。 */
export function normalizeLineSelection(anchor: number, focus: number, totalLines: number): LineSelectionRange {
  if (!Number.isFinite(totalLines) || totalLines < 1) {
    return { start: 0, end: 0, count: 0 };
  }
  const limit = Math.floor(totalLines);
  const a = clampLine(anchor, limit);
  const b = clampLine(focus, limit);
  const start = Math.min(a, b);
  const end = Math.max(a, b);
  return { start, end, count: end - start + 1 };
}

/** 处理源码行点击后的选区转移：划词复制时不改变选区，Shift 延展区间，再次点击同一单行取消选中。 */
export function nextLineSelection(
  current: LineSelectionState | null,
  lineNo: number,
  options: { shiftKey?: boolean; totalLines: number; hasTextSelection?: boolean }
): LineSelectionState | null {
  if (options.hasTextSelection) return current;
  if (!Number.isFinite(options.totalLines) || options.totalLines < 1) return null;
  const clamped = normalizeLineSelection(lineNo, lineNo, options.totalLines).start;
  if (options.shiftKey && current) {
    const anchor = normalizeLineSelection(current.anchor, current.anchor, options.totalLines).start;
    return { anchor, focus: clamped };
  }
  if (current) {
    const norm = normalizeLineSelection(current.anchor, current.focus, options.totalLines);
    if (norm.count === 1 && norm.start === clamped) return null;
  }
  return { anchor: clamped, focus: clamped };
}

/** 格式化操作条上的简洁位置标签：单行 `Foo.java:L42`，多行 `Foo.java:L42–L68（27 行）`。 */
export function formatLineSelectionLabel(path: string, start: number, end: number): string {
  const name = extractBaseName(path);
  const range = normalizeUnboundedRange(start, end);
  if (range.count === 1) return `${name}:L${range.start}`;
  return `${name}:L${range.start}–L${range.end}（${range.count} 行）`;
}

/** 格式化完整路径定位引用（`path:L42` 或 `path:L42-L68`），供提示词与 tooltip 精确溯源。 */
export function formatPathLineReference(path: string, start: number, end: number): string {
  const cleanPath = normalizeDisplayPath(path);
  const range = normalizeUnboundedRange(start, end);
  if (range.count === 1) return `${cleanPath}:L${range.start}`;
  return `${cleanPath}:L${range.start}-L${range.end}`;
}

/** 提取带行号前缀的代码片段；超过 `maxLines` 时保留首尾关键行并明确标注省略行数，避免撑爆输入框。 */
export function extractSelectedCodeSnippet(
  lines: readonly string[],
  start: number,
  end: number,
  maxLines = 120
): string {
  if (!Array.isArray(lines) || lines.length === 0) return '';
  const range = normalizeLineSelection(start, end, lines.length);
  if (range.count <= 0) return '';

  const limit = Math.max(1, Math.floor(Number.isFinite(maxLines) ? maxLines : 120));
  const width = String(range.end).length;
  const formatLine = (lineNo: number) => {
    const raw = String(lines[lineNo - 1] ?? '').replace(/\r$/, '');
    return `${String(lineNo).padStart(width, ' ')} | ${raw}`;
  };

  if (range.count <= limit) {
    const out: string[] = [];
    for (let n = range.start; n <= range.end; n += 1) {
      out.push(formatLine(n));
    }
    return out.join('\n');
  }

  // 超长选区同时保留头部签名与尾部收敛逻辑，比纯截尾更能保留完整语境。
  const tailCount = limit >= 4 ? Math.min(20, Math.floor(limit / 4)) : 0;
  const headCount = limit - tailCount;
  const omittedCount = range.count - limit;
  const omittedStart = range.start + headCount;
  const omittedEnd = range.end - tailCount;

  const out: string[] = [];
  for (let n = range.start; n < omittedStart; n += 1) {
    out.push(formatLine(n));
  }
  out.push(
    tailCount > 0
      ? `… （已省略中间 ${omittedCount} 行，L${omittedStart}–L${omittedEnd}；如需完整上下文请直接读取文件）`
      : `… （已省略后续 ${omittedCount} 行，L${omittedStart}–L${omittedEnd}；如需完整上下文请直接读取文件）`
  );
  for (let n = omittedEnd + 1; n <= range.end; n += 1) {
    out.push(formatLine(n));
  }
  return out.join('\n');
}

/** 构造面向 Pilot 的高信噪比结对提问/审阅指令。 */
export function buildPreviewPairPrompt(
  kind: PreviewPairPromptKind,
  options: PreviewPairPromptOptions
): string {
  const ref = formatPathLineReference(options.path, options.start, options.end);
  const block = formatFencedSnippet(options.path, options.snippet);

  let lead: string;
  if (kind === 'explain') {
    lead = [
      `请以高级架构师视角讲解 \`${ref}\` 这段代码：`,
      '1. 设计意图与在当前模块中的职责边界；',
      '2. 核心数据流转与状态变化路径；',
      '3. 关键边界条件、异常处理及潜在踩坑点。'
    ].join('\n');
  } else if (kind === 'review') {
    lead = `/pair 请针对 \`${ref}\` 进行结对代码审阅，按 P0（正确性/安全/并发隐患）、P1（边界处理/契约风险）、P2（可读性/结构可维护性改进）逐条给出具体问题、修改建议以及背后的工程原则：`;
  } else {
    const cleanQuestion = String(options.question || '').trim() || '请结合上下文分析这段代码并给出建议。';
    lead = `针对 \`${ref}\`：\n${cleanQuestion}`;
  }

  return block ? `${lead}\n\n${block}` : lead;
}

/** 构造插入到主对话 Composer 的精炼代码引用文本。 */
export function buildPreviewComposerQuote(options: PreviewComposerQuoteOptions): string {
  const ref = formatPathLineReference(options.path, options.start, options.end);
  const block = formatFencedSnippet(options.path, options.snippet);
  if (!block) return `引用 \`${ref}\`：\n`;
  return `引用 \`${ref}\`：\n${block}\n`;
}

/** 行内代码编辑快捷键（Tab / Shift+Tab 缩进与 Enter 继承缩进），跨平台纯文本无外部依赖。 */
export function applyCodeEditorKey(
  value: string,
  selectionStart: number,
  selectionEnd: number,
  key: string,
  shiftKey = false
): { value: string; selectionStart: number; selectionEnd: number } | null {
  if (key === 'Tab') {
    const indent = '  ';
    if (selectionStart === selectionEnd && !shiftKey) {
      return {
        value: value.slice(0, selectionStart) + indent + value.slice(selectionEnd),
        selectionStart: selectionStart + indent.length,
        selectionEnd: selectionStart + indent.length
      };
    }
    const lineStart = value.lastIndexOf('\n', Math.max(0, selectionStart - 1)) + 1;
    const blockEndIndex = value.indexOf('\n', selectionEnd);
    const lineEnd = blockEndIndex === -1 ? value.length : blockEndIndex;
    const lines = value.slice(lineStart, lineEnd).split('\n');
    let firstDelta = 0;
    let totalDelta = 0;
    const updated = lines.map((line, index) => {
      if (shiftKey) {
        let removed = 0;
        if (line.startsWith(indent)) removed = indent.length;
        else if (line.startsWith(' ') || line.startsWith('\t')) removed = 1;
        if (index === 0) firstDelta = -removed;
        totalDelta -= removed;
        return line.slice(removed);
      }
      if (index === 0) firstDelta = indent.length;
      totalDelta += indent.length;
      return indent + line;
    });
    const nextValue = value.slice(0, lineStart) + updated.join('\n') + value.slice(lineEnd);
    return {
      value: nextValue,
      selectionStart: Math.max(lineStart, selectionStart + firstDelta),
      selectionEnd: Math.max(lineStart, selectionEnd + totalDelta)
    };
  }
  if (key === 'Enter' && !shiftKey) {
    const lineStart = value.lastIndexOf('\n', Math.max(0, selectionStart - 1)) + 1;
    const leading = value.slice(lineStart, selectionStart).match(/^[ \t]*/)?.[0] || '';
    if (!leading) return null;
    const inserted = `\n${leading}`;
    const caret = selectionStart + inserted.length;
    return {
      value: value.slice(0, selectionStart) + inserted + value.slice(selectionEnd),
      selectionStart: caret,
      selectionEnd: caret
    };
  }
  return null;
}
