import type { Text } from '@codemirror/state';
import { DEFAULT_DOC_MARKER_RULES, buildDocMarkerLookup, type IdeDocMarkerRule, type IdeDocMarkerTone } from './ide-doc-markers.js';

type DocCommentKind = 'block' | 'rust-outer' | 'rust-inner';

export interface DocCommentSpan {
  id: string; from: number; to: number; startLine: number; endLine: number;
  indentCols: number; kind: DocCommentKind; raw: string;
}

export type DocInlineNode =
  | { kind: 'text'; text: string }
  | { kind: 'code'; text: string }
  | { kind: 'link'; label: string; target: string }
  | { kind: 'strong'; children: DocInlineNode[] }
  | { kind: 'em'; children: DocInlineNode[] }
  | { kind: 'anchor'; href: string; children: DocInlineNode[] }
  | { kind: 'marker'; tag: string; label: string; tone: IdeDocMarkerTone }
  | { kind: 'br' };

export type DocBlockNode =
  | { kind: 'paragraph'; inlines: DocInlineNode[] }
  | { kind: 'code'; text: string; language?: string }
  | { kind: 'list'; ordered: boolean; items: DocInlineNode[][] };

export interface DocTagEntry { tag: string; name?: string; inlines: DocInlineNode[]; marker?: IdeDocMarkerRule; }
export interface ParsedDocComment { blocks: DocBlockNode[]; tags: DocTagEntry[]; }

export const DOC_SCAN_MAX_LINES = 6000;
export const DOC_SCAN_MAX_BLOCKS = 300;
export const DOC_SCAN_MAX_BLOCK_BYTES = 24 * 1024;

const SUPPORTED_LANGUAGES = new Set([
  'java', 'kotlin', 'typescript', 'tsx', 'javascript', 'jsx',
  'cpp', 'csharp', 'php', 'swift', 'dart', 'rust'
]);
const NAMED_PARAM_TAGS = new Set(['param', 'throws', 'exception']);
const BLOCK_TAG_RE = /^@(param|returns?|throws|exception|see|deprecated|since|author|default|example)\b(.*)$/i;
const ANY_AT_TAG_RE = /^@([a-z][a-z0-9_-]{0,23})(?![A-Za-z0-9_-])(.*)$/i;
const CJK_CHAR_RE = /[\u3000-\u303F\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\uFF00-\uFFEF]/;
const HTML_ENTITIES: Record<string, string> = {
  amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: '\u00A0'
};

export function supportsDocCommentRendering(langId: string | null | undefined): boolean {
  return Boolean(langId && SUPPORTED_LANGUAGES.has(langId.toLowerCase()));
}

export function isSafeDocHref(rawHref: string): boolean {
  const clean = rawHref.trim();
  return Boolean(clean && /^(?:https?:|mailto:)/i.test(clean));
}

function computeIndentCols(lineText: string, tabSize = 4): number {
  let cols = 0;
  for (let i = 0; i < lineText.length; i += 1) {
    if (lineText[i] === ' ') cols += 1;
    else if (lineText[i] === '\t') cols += tabSize - (cols % tabSize);
    else break;
  }
  return cols;
}

function hasMeaningfulBlockContent(raw: string): boolean {
  for (const line of raw.replace(/^\s*\/\*\*/, '').replace(/\*\/\s*$/, '').split('\n')) {
    const cleaned = line.replace(/^\s*\*+/, '').trim();
    if (cleaned && !/^[*\-=~_#]+$/.test(cleaned)) return true;
  }
  return false;
}

interface LexState {
  quote: null | '"' | "'" | '`' | '"""' | 'rust-raw';
  rustHashes: number;
  inBlock: boolean;
}

function advanceLexicalLine(text: string, state: LexState): void {
  let i = 0;
  while (i < text.length) {
    if (state.inBlock) {
      const end = text.indexOf('*/', i);
      if (end < 0) return;
      state.inBlock = false; i = end + 2; continue;
    }
    if (state.quote === '"""') {
      const end = text.indexOf('"""', i);
      if (end < 0) return;
      state.quote = null; i = end + 3; continue;
    }
    if (state.quote === 'rust-raw') {
      const closer = `"${'#'.repeat(state.rustHashes)}`;
      const end = text.indexOf(closer, i);
      if (end < 0) return;
      state.quote = null; state.rustHashes = 0; i = end + closer.length; continue;
    }
    if (state.quote) {
      if (text[i] === '\\') { i += 2; continue; }
      if (text[i] === state.quote) state.quote = null;
      i += 1; continue;
    }
    const ch = text[i];
    const next = text[i + 1];
    if (ch === '/' && next === '/') return;
    if (ch === '/' && next === '*') { state.inBlock = true; i += 2; continue; }
    if (ch === '"' && next === '"' && text[i + 2] === '"') { state.quote = '"""'; i += 3; continue; }
    if (ch === 'r' && (next === '"' || next === '#')) {
      let hashes = 0;
      let j = i + 1;
      while (text[j] === '#') { hashes += 1; j += 1; }
      if (text[j] === '"') { state.quote = 'rust-raw'; state.rustHashes = hashes; i = j + 1; continue; }
    }
    if (ch === '"' || ch === "'" || ch === '`') state.quote = ch;
    i += 1;
  }
  if (state.quote === '"' || state.quote === "'") state.quote = null;
}

/**
 * 扫描文档中的独立块级文档注释（`/** ... *\/` 与 Rust `///` / `//!` 连续块），
 * 跳过字符串字面量、行注释、空注释与纯装饰分隔线，并在行数/块数/单块体积达到上限时优雅截断。
 */
export function scanDocComments(
  doc: Pick<Text, 'lines' | 'line'>,
  langId: string | null | undefined
): DocCommentSpan[] {
  if (!supportsDocCommentRendering(langId) || doc.lines === 0) return [];
  const isRust = langId?.toLowerCase() === 'rust';
  const maxLines = Math.min(doc.lines, DOC_SCAN_MAX_LINES);
  const spans: DocCommentSpan[] = [];
  const lex: LexState = { quote: null, rustHashes: 0, inBlock: false };
  let activeBlock: { from: number; startLine: number; indentCols: number; lines: string[] } | null = null;
  let rustGroup: {
    kind: 'rust-outer' | 'rust-inner'; from: number; to: number;
    startLine: number; endLine: number; indentCols: number; lines: string[];
  } | null = null;

  const flushRustGroup = () => {
    if (!rustGroup) return;
    const raw = rustGroup.lines.join('\n');
    const hasText = rustGroup.lines.some((l) => l.replace(/^\s*\/\/[\/!]/, '').trim().length > 0);
    if (hasText && raw.length <= DOC_SCAN_MAX_BLOCK_BYTES && spans.length < DOC_SCAN_MAX_BLOCKS) {
      spans.push({ id: `${rustGroup.startLine}:${rustGroup.endLine}:${rustGroup.kind}`, from: rustGroup.from, to: rustGroup.to, startLine: rustGroup.startLine, endLine: rustGroup.endLine, indentCols: rustGroup.indentCols, kind: rustGroup.kind, raw });
    }
    rustGroup = null;
  };

  for (let ln = 1; ln <= maxLines && spans.length < DOC_SCAN_MAX_BLOCKS; ln += 1) {
    const info = doc.line(ln);
    const text = info.text;

    if (activeBlock) {
      activeBlock.lines.push(text);
      const closeIdx = text.indexOf('*/');
      if (closeIdx >= 0) {
        const trailing = text.slice(closeIdx + 2).trim();
        const raw = activeBlock.lines.join('\n');
        if (!trailing && raw.length <= DOC_SCAN_MAX_BLOCK_BYTES && hasMeaningfulBlockContent(raw)) {
          spans.push({ id: `${activeBlock.startLine}:${ln}:block`, from: activeBlock.from, to: info.to, startLine: activeBlock.startLine, endLine: ln, indentCols: activeBlock.indentCols, kind: 'block', raw });
        }
        activeBlock = null;
        if (trailing) advanceLexicalLine(trailing, lex);
      }
      continue;
    }

    if (!lex.quote && !lex.inBlock) {
      const leadMatch = /^([ \t]*)/.exec(text);
      const rest = text.slice(leadMatch ? leadMatch[1].length : 0);

      if (isRust && ((rest.startsWith('///') && !rest.startsWith('////')) || rest.startsWith('//!'))) {
        const kind: 'rust-outer' | 'rust-inner' = rest.startsWith('//!') ? 'rust-inner' : 'rust-outer';
        const indentCols = computeIndentCols(text);
        if (rustGroup && rustGroup.kind === kind && rustGroup.indentCols === indentCols && rustGroup.endLine === ln - 1) {
          rustGroup.endLine = ln; rustGroup.to = info.to; rustGroup.lines.push(text);
        } else {
          flushRustGroup();
          rustGroup = { kind, from: info.from, to: info.to, startLine: ln, endLine: ln, indentCols, lines: [text] };
        }
        continue;
      }

      flushRustGroup();

      if (rest.startsWith('/**') && rest[3] !== '/' && rest[3] !== '*') {
        const indentCols = computeIndentCols(text);
        const closeIdx = rest.indexOf('*/', 3);
        if (closeIdx >= 0) {
          const trailing = rest.slice(closeIdx + 2).trim();
          if (!trailing && text.length <= DOC_SCAN_MAX_BLOCK_BYTES && hasMeaningfulBlockContent(text)) {
            spans.push({ id: `${ln}:${ln}:block`, from: info.from, to: info.to, startLine: ln, endLine: ln, indentCols, kind: 'block', raw: text });
          } else if (trailing) advanceLexicalLine(trailing, lex);
          continue;
        }
        activeBlock = { from: info.from, startLine: ln, indentCols, lines: [text] };
        continue;
      }
    } else flushRustGroup();

    advanceLexicalLine(text, lex);
  }

  flushRustGroup();
  return spans;
}

function stripDocLines(raw: string, kind: DocCommentKind): string[] {
  const normalized = raw.replace(/\r\n/g, '\n');
  if (kind === 'rust-outer' || kind === 'rust-inner') {
    const prefix = kind === 'rust-inner' ? /^\s*\/\/! ?/ : /^\s*\/\/\/ ?/;
    return normalized.split('\n').map((line) => line.replace(prefix, ''));
  }
  const lines = normalized.split('\n');
  const out: string[] = [];
  for (let i = 0; i < lines.length; i += 1) {
    let line = lines[i];
    if (i === 0) line = line.replace(/^\s*\/\*\* ?/, '');
    if (i === lines.length - 1) line = line.replace(/\*\/\s*$/, '');
    if (i > 0) line = line.replace(/^\s*\* ?/, '');
    out.push(line);
  }
  while (out.length > 0 && out[0].trim() === '') out.shift();
  while (out.length > 0 && out[out.length - 1].trim() === '') out.pop();
  return out;
}

function decodeHtmlEntities(input: string): string {
  return input.replace(/&(#x[0-9a-f]+|#\d+|[a-z]+);/gi, (full, body: string) => {
    const lower = body.toLowerCase();
    if (lower in HTML_ENTITIES) return HTML_ENTITIES[lower];
    const isHex = lower.startsWith('#x');
    if (isHex || lower.startsWith('#')) {
      const code = parseInt(lower.slice(isHex ? 2 : 1), isHex ? 16 : 10);
      return Number.isFinite(code) && code > 0 && code <= 0x10FFFF ? String.fromCodePoint(code) : full;
    }
    return full;
  });
}

function readBalancedBrace(text: string, openBraceIdx: number): { content: string; endIdx: number } | null {
  if (text[openBraceIdx] !== '{') return null;
  let depth = 0;
  for (let i = openBraceIdx; i < text.length; i += 1) {
    if (text[i] === '{') depth += 1;
    else if (text[i] === '}') {
      depth -= 1;
      if (depth === 0) return { content: text.slice(openBraceIdx + 1, i), endIdx: i + 1 };
    }
  }
  return null;
}

function parseLinkBody(body: string): { label: string; target: string } {
  const trimmed = body.trim();
  if (!trimmed) return { label: '', target: '' };
  let splitIdx = -1;
  let parenDepth = 0;
  for (let i = 0; i < trimmed.length; i += 1) {
    const ch = trimmed[i];
    if (ch === '(') parenDepth += 1;
    else if (ch === ')' && parenDepth > 0) parenDepth -= 1;
    else if (parenDepth === 0 && /\s/.test(ch)) { splitIdx = i; break; }
  }
  const target = splitIdx >= 0 ? trimmed.slice(0, splitIdx) : trimmed;
  const explicitLabel = splitIdx >= 0 ? trimmed.slice(splitIdx).trim() : '';
  if (explicitLabel) return { label: explicitLabel, target };
  if (target.startsWith('#')) return { label: target.slice(1), target };
  return { label: target.replace('#', '.'), target };
}

function extractHrefAttr(attrText: string): string {
  const m = /\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/i.exec(attrText);
  return m ? decodeHtmlEntities(m[1] ?? m[2] ?? m[3] ?? '') : '';
}

function pushTextNode(nodes: DocInlineNode[], raw: string): void {
  if (!raw) return;
  const decoded = decodeHtmlEntities(raw);
  const last = nodes[nodes.length - 1];
  if (last && last.kind === 'text') last.text += decoded;
  else nodes.push({ kind: 'text', text: decoded });
}

/** 将行内文本安全解析为受控内联 AST（支持平衡花括号 Javadoc 标签、白名单 HTML、Markdown 与 @todo/@focus/自定义标识）。 */
export function parseDocInlines(
  input: string,
  depth = 0,
  markerLookup: ReadonlyMap<string, IdeDocMarkerRule> = buildDocMarkerLookup(DEFAULT_DOC_MARKER_RULES)
): DocInlineNode[] {
  if (!input) return [];
  if (depth > 6) return [{ kind: 'text', text: decodeHtmlEntities(input) }];
  const nodes: DocInlineNode[] = [];
  let i = 0;

  while (i < input.length) {
    if (input[i] === '@' && markerLookup.size > 0 && (i === 0 || !/[A-Za-z0-9._+-]/.test(input[i - 1]))) {
      const m = /^@([a-z][a-z0-9_-]{0,23})(?![A-Za-z0-9_-])/i.exec(input.slice(i));
      const rule = m ? markerLookup.get(m[1].toLowerCase()) : undefined;
      if (m && rule) {
        nodes.push({ kind: 'marker', tag: rule.tag, label: rule.label, tone: rule.tone });
        i += m[0].length; continue;
      }
    }

    if (input[i] === '{' && input[i + 1] === '@') {
      const balanced = readBalancedBrace(input, i);
      const m = balanced ? /^@(code|literal|linkplain|link|value)(?:\s+([\s\S]*))?$/i.exec(balanced.content) : null;
      if (balanced && m) {
        const kind = m[1].toLowerCase();
        const body = (m[2] ?? '').trim();
        if (kind === 'code' || kind === 'value') nodes.push({ kind: 'code', text: body });
        else if (kind === 'literal') pushTextNode(nodes, body);
        else {
          const link = parseLinkBody(body);
          if (link.label) nodes.push({ kind: 'link', label: link.label, target: link.target });
        }
        i = balanced.endIdx; continue;
      }
    }

    if (input[i] === '`') {
      const end = input.indexOf('`', i + 1);
      if (end > i + 1) { nodes.push({ kind: 'code', text: input.slice(i + 1, end) }); i = end + 1; continue; }
    }

    if (input[i] === '*' && input[i + 1] === '*') {
      const end = input.indexOf('**', i + 2);
      if (end > i + 2) {
        nodes.push({ kind: 'strong', children: parseDocInlines(input.slice(i + 2, end), depth + 1, markerLookup) });
        i = end + 2; continue;
      }
    }

    if (input[i] === '[') {
      const closeBracket = input.indexOf(']', i + 1);
      if (closeBracket > i + 1 && input[closeBracket + 1] === '(') {
        const closeParen = input.indexOf(')', closeBracket + 2);
        if (closeParen > closeBracket + 2) {
          const label = input.slice(i + 1, closeBracket);
          const href = input.slice(closeBracket + 2, closeParen).trim();
          if (isSafeDocHref(href)) nodes.push({ kind: 'anchor', href, children: parseDocInlines(label, depth + 1, markerLookup) });
          else pushTextNode(nodes, label);
          i = closeParen + 1; continue;
        }
      }
    }

    if (input[i] === '<') {
      const slice = input.slice(i);
      const brMatch = /^<br\s*\/?>/i.exec(slice);
      if (brMatch) { nodes.push({ kind: 'br' }); i += brMatch[0].length; continue; }
      const openMatch = /^<(code|b|strong|i|em|a)(\s[^>]*)?>/i.exec(slice);
      if (openMatch) {
        const tag = openMatch[1].toLowerCase();
        const contentStart = i + openMatch[0].length;
        const closeIdx = input.toLowerCase().indexOf(`</${tag}>`, contentStart);
        if (closeIdx >= 0) {
          const inner = input.slice(contentStart, closeIdx);
          if (tag === 'code') nodes.push({ kind: 'code', text: decodeHtmlEntities(inner) });
          else if (tag === 'b' || tag === 'strong') nodes.push({ kind: 'strong', children: parseDocInlines(inner, depth + 1, markerLookup) });
          else if (tag === 'i' || tag === 'em') nodes.push({ kind: 'em', children: parseDocInlines(inner, depth + 1, markerLookup) });
          else {
            const href = extractHrefAttr(openMatch[2] ?? '');
            const children = parseDocInlines(inner, depth + 1, markerLookup);
            if (isSafeDocHref(href)) nodes.push({ kind: 'anchor', href, children });
            else nodes.push(...children);
          }
          i = closeIdx + tag.length + 3; continue;
        }
      }
      const pTagMatch = /^<\/?p\b[^>]*>/i.exec(slice);
      if (pTagMatch) { i += pTagMatch[0].length; continue; }
    }

    let nextPos = i + 1;
    while (nextPos < input.length && !'{`*[<@'.includes(input[nextPos])) nextPos += 1;
    pushTextNode(nodes, input.slice(i, nextPos));
    i = nextPos;
  }
  return nodes;
}

function joinParagraphLines(lines: string[]): string {
  let acc = '';
  for (const raw of lines) {
    const piece = raw.trim();
    if (!piece) continue;
    if (!acc) { acc = piece; continue; }
    const joiner = CJK_CHAR_RE.test(acc[acc.length - 1]) && CJK_CHAR_RE.test(piece[0]) ? '' : ' ';
    acc += joiner + piece;
  }
  return acc;
}

function dedentCodeBlock(raw: string): string {
  const lines = raw.replace(/\r\n/g, '\n').split('\n');
  while (lines.length > 0 && lines[0].trim() === '') lines.shift();
  while (lines.length > 0 && lines[lines.length - 1].trim() === '') lines.pop();
  let minIndent = Infinity;
  for (const line of lines) {
    if (!line.trim()) continue;
    const len = (/^([ \t]*)/.exec(line)?.[1].length) ?? 0;
    if (len < minIndent) minIndent = len;
  }
  if (!Number.isFinite(minIndent) || minIndent <= 0) return lines.join('\n');
  return lines.map((line) => (line.trim() ? line.slice(minIndent) : '')).join('\n');
}

function unwrapPreBody(rawBody: string): string {
  const trimmed = rawBody.trim();
  if (trimmed.startsWith('{@code')) {
    const balanced = readBalancedBrace(trimmed, 0);
    if (balanced && balanced.endIdx === trimmed.length) {
      return dedentCodeBlock(balanced.content.replace(/^@code\s?/, ''));
    }
  }
  const codeWrap = /^<code\b[^>]*>([\s\S]*?)<\/code>$/i.exec(trimmed);
  if (codeWrap) return dedentCodeBlock(decodeHtmlEntities(codeWrap[1]));
  return dedentCodeBlock(decodeHtmlEntities(rawBody));
}

function matchBlockTagLine(trimmed: string, markerLookup: ReadonlyMap<string, IdeDocMarkerRule>): { tag: string; rest: string; marker?: IdeDocMarkerRule } | null {
  const std = BLOCK_TAG_RE.exec(trimmed);
  if (std) {
    const rawTag = std[1].toLowerCase();
    const tag = rawTag === 'returns' ? 'return' : rawTag;
    return { tag, rest: std[2].trim(), marker: markerLookup.get(tag) };
  }
  const custom = ANY_AT_TAG_RE.exec(trimmed);
  const rule = custom ? markerLookup.get(custom[1].toLowerCase()) : undefined;
  if (custom && rule) return { tag: rule.tag, rest: custom[2].replace(/^[:：]\s*/, '').trim(), marker: rule };
  return null;
}

function splitBodyAndTagLines(lines: string[], markerLookup: ReadonlyMap<string, IdeDocMarkerRule>): { bodyLines: string[]; tagLines: string[] } {
  const bodyLines: string[] = [];
  const tagLines: string[] = [];
  let inPre = false;
  let inFence = false;
  let inTags = false;
  for (const line of lines) {
    const trimmed = line.trim();
    if (!inPre && /^```/.test(trimmed)) inFence = !inFence;
    if (!inFence) {
      if (/<pre\b[^>]*>/i.test(line)) inPre = true;
      if (/<\/pre>/i.test(line)) inPre = false;
    }
    if (!inPre && !inFence && matchBlockTagLine(trimmed, markerLookup)) inTags = true;
    if (inTags) tagLines.push(line);
    else bodyLines.push(line);
  }
  return { bodyLines, tagLines };
}

function parseTagSection(tagLines: string[], markerLookup: ReadonlyMap<string, IdeDocMarkerRule>): DocTagEntry[] {
  const rawTags: Array<{ tag: string; marker?: IdeDocMarkerRule; lines: string[] }> = [];
  for (const line of tagLines) {
    const trimmed = line.trim();
    const m = matchBlockTagLine(trimmed, markerLookup);
    if (m) rawTags.push({ tag: m.tag, marker: m.marker, lines: [m.rest] });
    else if (rawTags.length > 0 && trimmed) rawTags[rawTags.length - 1].lines.push(trimmed);
  }
  return rawTags.map((entry) => {
    const joined = joinParagraphLines(entry.lines);
    if (NAMED_PARAM_TAGS.has(entry.tag)) {
      const parts = /^(\S+)(?:\s+([\s\S]*))?$/.exec(joined);
      if (parts) return { tag: entry.tag, name: parts[1], inlines: parseDocInlines(parts[2] ?? '', 0, markerLookup), marker: entry.marker };
    }
    return { tag: entry.tag, inlines: parseDocInlines(joined, 0, markerLookup), marker: entry.marker };
  });
}

function parseBodyBlocks(bodyLines: string[], markerLookup: ReadonlyMap<string, IdeDocMarkerRule>): DocBlockNode[] {
  const blocks: DocBlockNode[] = [];
  let paraLines: string[] = [];
  let listState: { ordered: boolean; items: string[] } | null = null;

  const flushParagraph = () => {
    const joined = joinParagraphLines(paraLines);
    paraLines = [];
    if (!joined) return;
    const inlines = parseDocInlines(joined, 0, markerLookup);
    if (inlines.length > 0) blocks.push({ kind: 'paragraph', inlines });
  };

  const flushList = () => {
    if (!listState) return;
    const items = listState.items.map((item) => parseDocInlines(item.trim(), 0, markerLookup)).filter((n) => n.length > 0);
    if (items.length > 0) blocks.push({ kind: 'list', ordered: listState.ordered, items });
    listState = null;
  };

  for (let idx = 0; idx < bodyLines.length; idx += 1) {
    const line = bodyLines[idx];
    const trimmed = line.trim();

    const fenceOpen = /^```([A-Za-z0-9_+-]*)\s*$/.exec(trimmed);
    if (fenceOpen) {
      flushParagraph(); flushList();
      const codeLines: string[] = [];
      idx += 1;
      while (idx < bodyLines.length && !/^```\s*$/.test(bodyLines[idx].trim())) {
        codeLines.push(bodyLines[idx]); idx += 1;
      }
      blocks.push({ kind: 'code', text: dedentCodeBlock(codeLines.join('\n')), language: fenceOpen[1] || undefined });
      continue;
    }

    const preOpen = /<pre\b[^>]*>/i.exec(line);
    if (preOpen) {
      const before = line.slice(0, preOpen.index).trim();
      if (before) paraLines.push(before);
      flushParagraph(); flushList();
      const startIdx = idx;
      const preChunks: string[] = [];
      let remainder = line.slice(preOpen.index + preOpen[0].length);
      let closed = false;
      let afterClose = '';
      while (true) {
        const closeMatch = /<\/pre>/i.exec(remainder);
        if (closeMatch) {
          preChunks.push(remainder.slice(0, closeMatch.index));
          afterClose = remainder.slice(closeMatch.index + closeMatch[0].length).trim();
          closed = true; break;
        }
        preChunks.push(remainder);
        if (idx + 1 >= bodyLines.length) break;
        idx += 1; remainder = bodyLines[idx];
      }
      if (closed) {
        blocks.push({ kind: 'code', text: unwrapPreBody(preChunks.join('\n')) });
        if (afterClose) paraLines.push(afterClose);
      } else { idx = startIdx; paraLines.push(line); }
      continue;
    }

    if (!trimmed) { flushParagraph(); flushList(); continue; }
    if (/^<(ul|ol)\b[^>]*>$/i.test(trimmed)) {
      flushParagraph(); flushList(); listState = { ordered: /^<ol\b/i.test(trimmed), items: [] }; continue;
    }
    if (/^<\/(ul|ol)>$/i.test(trimmed)) { flushList(); continue; }

    const htmlLi = /^<li\b[^>]*>([\s\S]*?)(?:<\/li>)?$/i.exec(trimmed);
    if (htmlLi) {
      flushParagraph();
      if (!listState) listState = { ordered: false, items: [] };
      listState.items.push(htmlLi[1].trim());
      continue;
    }

    const mdUl = /^[-*+]\s+(.+)$/.exec(trimmed);
    const mdOl = /^\d+\.\s+(.+)$/.exec(trimmed);
    if (mdUl || mdOl) {
      flushParagraph();
      const ordered = Boolean(mdOl);
      const itemText = (mdOl ? mdOl[1] : mdUl![1]).trim();
      if (!listState || listState.ordered !== ordered) { flushList(); listState = { ordered, items: [] }; }
      listState.items.push(itemText);
      continue;
    }

    if (/<\/?p\b[^>]*>/i.test(trimmed)) {
      flushList();
      const segments = trimmed.split(/<\/?p\b[^>]*>/i);
      for (let s = 0; s < segments.length; s += 1) {
        if (s > 0) flushParagraph();
        const seg = segments[s].trim();
        if (seg) paraLines.push(seg);
      }
      continue;
    }

    if (listState) {
      const lastIdx = listState.items.length - 1;
      listState.items[lastIdx] = joinParagraphLines([listState.items[lastIdx], trimmed]);
      continue;
    }
    paraLines.push(trimmed);
  }

  flushParagraph();
  flushList();
  return blocks;
}

/** 将扫描到的文档注释原文解析为结构化安全 AST（块级内容 + @tag 元数据表，支持 @todo/@focus 及自定义标识）。 */
export function parseDocComment(
  span: Pick<DocCommentSpan, 'raw' | 'kind'>,
  markerRules: readonly IdeDocMarkerRule[] = DEFAULT_DOC_MARKER_RULES
): ParsedDocComment {
  const lines = stripDocLines(span.raw, span.kind);
  const lookup = buildDocMarkerLookup(markerRules);
  const { bodyLines, tagLines } = splitBodyAndTagLines(lines, lookup);
  return { blocks: parseBodyBlocks(bodyLines, lookup), tags: parseTagSection(tagLines, lookup) };
}
