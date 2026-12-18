interface InlineThoughtSegment {
  kind: 'text' | 'reasoning';
  text: string;
}

interface TagPair {
  open: string;
  close: string;
}

const FENCE = '```';
const TAGS: readonly TagPair[] = [
  { open: '<think>', close: '</think>' },
  { open: '<thinking>', close: '</thinking>' },
  { open: '<thought>', close: '</thought>' }
];

function isBoundaryChar(ch: string | undefined): boolean {
  return Boolean(ch && !/\s/.test(ch) && ch !== '*');
}

/** 将粘连在一起的粗体思考小标题（如 `**Title 1****Title 2**`）拆成独立段落，保留 Markdown 分隔线与代码。 */
export function formatReasoningMarkdown(raw: string | null | undefined): string {
  const text = String(raw || '');
  if (text.length < 6 || !text.includes('****')) return text;
  let out = '';
  let i = 0;
  while (i < text.length) {
    if (
      i > 0
      && i + 4 < text.length
      && text.startsWith('****', i)
      && isBoundaryChar(text[i - 1])
      && isBoundaryChar(text[i + 4])
    ) {
      out += '**\n\n**';
      i += 4;
      continue;
    }
    out += text[i];
    i += 1;
  }
  return out;
}

/** 判断文本中是否混入了未剥离的内联思考标签。 */
export function containsInlineThoughtTag(text: string | null | undefined): boolean {
  if (!text) return false;
  const lower = text.toLowerCase();
  return TAGS.some((tag) => lower.includes(tag.open));
}

function findEarliestOpen(lower: string, from: number): { index: number; tag: TagPair } | null {
  let best: { index: number; tag: TagPair } | null = null;
  for (const tag of TAGS) {
    const idx = lower.indexOf(tag.open, from);
    if (idx >= 0 && (!best || idx < best.index)) {
      best = { index: idx, tag };
    }
  }
  return best;
}

/**
 * 线性扫描剥离正文中残留的 `<think>` / `<thinking>` / `<thought>` 块，跳过代码围栏与反引号行内代码；
 * 同时兼容流式输出中尚未闭合的思考块。
 */
export function splitInlineThoughts(raw: string | null | undefined): InlineThoughtSegment[] {
  const source = String(raw || '');
  if (!containsInlineThoughtTag(source)) {
    return source ? [{ kind: 'text', text: source }] : [];
  }
  const lower = source.toLowerCase();
  const segments: InlineThoughtSegment[] = [];
  const push = (kind: 'text' | 'reasoning', chunk: string) => {
    if (!chunk) return;
    const normalized = kind === 'reasoning' ? formatReasoningMarkdown(chunk) : chunk;
    const prev = segments[segments.length - 1];
    if (prev && prev.kind === kind) {
      prev.text += normalized;
    } else {
      segments.push({ kind, text: normalized });
    }
  };

  let pos = 0;
  let inFence = false;
  while (pos < source.length) {
    if (inFence) {
      const fenceEnd = source.indexOf(FENCE, pos);
      if (fenceEnd < 0) {
        push('text', source.slice(pos));
        break;
      }
      push('text', source.slice(pos, fenceEnd + FENCE.length));
      pos = fenceEnd + FENCE.length;
      inFence = false;
      continue;
    }
    const fenceAt = source.indexOf(FENCE, pos);
    const openMatch = findEarliestOpen(lower, pos);
    if (fenceAt < 0 && !openMatch) {
      push('text', source.slice(pos));
      break;
    }
    if (fenceAt >= 0 && (!openMatch || fenceAt < openMatch.index)) {
      push('text', source.slice(pos, fenceAt + FENCE.length));
      pos = fenceAt + FENCE.length;
      inFence = true;
      continue;
    }
    const { index: openAt, tag } = openMatch!;
    if (openAt > 0 && source[openAt - 1] === '`') {
      push('text', source.slice(pos, openAt + tag.open.length));
      pos = openAt + tag.open.length;
      continue;
    }
    if (openAt > pos) {
      push('text', source.slice(pos, openAt));
    }
    const bodyStart = openAt + tag.open.length;
    const closeAt = lower.indexOf(tag.close, bodyStart);
    if (closeAt < 0) {
      push('reasoning', source.slice(bodyStart));
      break;
    }
    push('reasoning', source.slice(bodyStart, closeAt));
    pos = closeAt + tag.close.length;
  }
  return segments;
}

/** 提取适合折叠行显示的清爽单行思考标题/预览，去掉 Markdown 粗体/标题符号。 */
export function summarizeThoughtPreview(raw: string | null | undefined, latest = false): string {
  const formatted = formatReasoningMarkdown(raw);
  const lines = formatted
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => line.replace(/^#{1,6}\s+/, '').replace(/^\*{1,2}(.+?)\*{1,2}$/, '$1').replace(/\*\*/g, '').trim())
    .filter(Boolean);
  if (lines.length === 0) return '';
  return latest ? lines[lines.length - 1] : lines[0];
}
