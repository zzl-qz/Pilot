import type { MarkdownBlock } from '../../types/content.js';
import DOMPurify from 'dompurify';
/**
 * Markdown 渲染引擎：从旧版原生实现原样搬运（块级流式解析 + 代码块复制按钮 + katex + mermaid）。
 * katex / mermaid 依旧从 /vendor 下的静态脚本加载，行为与旧版一致。
 */

import { writeClipboard as tryWriteClipboard } from '../clipboard.js';
import { tokenizeCodeLine } from '../code-highlight.js';
import {
  extractHrefLine,
  extractWidgetTitle,
  isPreviewableHtmlSnippet,
  isStreamingRichCandidate,
  languageLabel,
  outputKind,
  parseCallout,
  parseExternalFileReference,
  resolveFileReference,
  sandboxDownloadFileName as formatHtmlDownloadFileName
} from './content-format.js';
import {
  consumeHtmlBlock,
  findNextInlineHtml,
  isHtmlBlockStart,
  sanitizeHref,
  sanitizeImageSrc,
  type MarkdownBlockLike,
  type MarkdownRenderOptions
} from './gfm-html.js';
import type { SandboxMountHandle } from './sandbox-widget.js';

const CODE_HIGHLIGHT_MAX_CHARS = 60_000;
const FENCE_HIGHLIGHT_LANG: Record<string, string> = {
  java: 'java', kt: 'java', kotlin: 'java', kts: 'java', cs: 'java', csharp: 'java',
  ts: 'ts', typescript: 'ts', tsx: 'ts', js: 'ts', javascript: 'ts', jsx: 'ts', mjs: 'ts', cjs: 'ts',
  py: 'py', python: 'py',
  go: 'go', golang: 'go',
  rs: 'rust', rust: 'rust',
  c: 'c', h: 'c', cpp: 'c', 'c++': 'c', cc: 'c', hpp: 'c',
  json: 'json', jsonc: 'json',
  yml: 'yaml', yaml: 'yaml',
  xml: 'xml', html: 'xml', htm: 'xml', xhtml: 'xml', svg: 'xml',
  'html-widget': 'xml', 'live-html': 'xml', interactive: 'xml', widget: 'xml', 'svg-widget': 'xml',
  css: 'css', scss: 'css', less: 'css',
  sql: 'sql',
  sh: 'sh', bash: 'sh', zsh: 'sh', shell: 'sh', ps1: 'sh', powershell: 'sh', cmd: 'sh', bat: 'sh'
};
const codeBlockTextStore = new WeakMap<Node, string>();
const sandboxHandleStore = new WeakMap<Element, SandboxMountHandle>();

/** 释放指定 Markdown 容器内所有已挂载的沙箱 iframe 与宿主监听器（不静态引入 sandbox-widget，保持懒加载拆包）。 */
export function cleanupMarkdownSandboxes(root: ParentNode | null | undefined) {
  if (!root || typeof root.querySelectorAll !== 'function') return;
  for (const host of root.querySelectorAll('.md-preview.is-sandbox')) {
    const handle = sandboxHandleStore.get(host);
    if (handle) {
      sandboxHandleStore.delete(host);
      handle.destroy();
    }
  }
}

/** 块级增量替换后，及时回收已被移出文档树的旧沙箱句柄，杜绝监听器泄漏。 */
export function destroyDetachedSandboxes(hosts: Iterable<Element>) {
  for (const host of hosts) {
    if (host.isConnected) continue;
    const handle = sandboxHandleStore.get(host);
    if (handle) {
      sandboxHandleStore.delete(host);
      handle.destroy();
    }
  }
}

function normalizeHighlightLang(language: string): string | null {
  const key = (language || '').trim().toLowerCase();
  return key ? (FENCE_HIGHLIGHT_LANG[key] ?? null) : null;
}

function clearNode(node: HTMLElement) {
  if (typeof node.replaceChildren === 'function') {
    node.replaceChildren();
  } else {
    node.textContent = '';
  }
}

function populateCodeElement(el: HTMLElement, code: string, language: string) {
  const highlightLang = normalizeHighlightLang(language);
  if (el.childNodes?.length) clearNode(el);
  if (!highlightLang || !code || code.length > CODE_HIGHLIGHT_MAX_CHARS) {
    el.textContent = code;
    return;
  }
  const fragment = document.createDocumentFragment();
  const lines = code.split('\n');
  for (let i = 0; i < lines.length; i += 1) {
    if (i > 0) fragment.append(document.createTextNode('\n'));
    const tokens = tokenizeCodeLine(lines[i], highlightLang);
    for (const token of tokens) {
      if (token.kind === 'plain') {
        fragment.append(document.createTextNode(token.text));
      } else {
        const span = document.createElement('span');
        span.className = `tok-${token.kind}`;
        span.textContent = token.text;
        fragment.append(span);
      }
    }
  }
  el.append(fragment);
}

let notify: (text: string) => void = () => {};
/** React 侧把 showNotice 注入进来，渲染引擎不依赖框架。 */
export function setMarkdownNotifier(fn: (text: string) => void) { notify = fn; }

export interface SandboxModalPayload {
  source: string;
  title: string;
  fileName?: string;
  centerSvg?: boolean;
}

let getWorkspace = () => '';
let openFile: (path: string, line?: number | null) => void = () => {};
let openSandboxModal: ((payload: SandboxModalPayload) => void) | null = null;
let openSandboxPanel: ((payload: SandboxModalPayload) => void) | null = null;
/** 注入工作区、打开文件与全屏/右侧沙箱预览的回调，避免渲染引擎直接依赖 store。 */
export function setMarkdownContext(ctx: {
  getWorkspace?: () => string;
  openFile?: (path: string, line?: number | null) => void;
  openSandboxModal?: ((payload: SandboxModalPayload) => void) | null;
  openSandboxPanel?: ((payload: SandboxModalPayload) => void) | null;
}) {
  if (ctx?.getWorkspace) getWorkspace = ctx.getWorkspace;
  if (ctx?.openFile) openFile = ctx.openFile;
  if (ctx && 'openSandboxModal' in ctx) openSandboxModal = ctx.openSandboxModal ?? null;
  if (ctx && 'openSandboxPanel' in ctx) openSandboxPanel = ctx.openSandboxPanel ?? null;
}

/**
 * 代码块头部的复制按钮：文案按钮，点击后短暂反馈，失败走 notice。
 * 之前这里调用的是一个从未定义过的 copyControl，带代码块的回复一渲染就抛
 * ReferenceError，整条消息中断——这也是代码块看起来「渲染不出来」的原因。
 */
function copyControl(label: string, getText: () => string, options: { tip?: boolean } = {}) {
  const { tip = true } = options;
  const node = document.createElement('button');
  node.type = 'button';
  node.className = 'md-code-toggle';
  node.textContent = label;
  if (tip) {
    node.dataset.tip = label;
  }
  node.addEventListener('click', async () => {
    try {
      if (!await tryWriteClipboard(getText())) {
        notify('复制失败');
        return;
      }
      node.textContent = '已复制';
      setTimeout(() => { node.textContent = label; }, 1200);
    } catch {
      notify('复制失败');
    }
  });
  return node;
}


const FENCE_PATTERN = /^\s{0,3}(`{3,}|~{3,})[ \t]*([\w+#.-]*)(.*)$/;
const HEADING_PATTERN = /^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$/;
const RULE_PATTERN = /^\s{0,3}([-*_])(\s*\1){2,}\s*$/;
const QUOTE_PATTERN = /^\s{0,3}>\s?/;
const LIST_PATTERN = /^\s{0,3}([-*+]|\d+[.)])\s+(.*)$/;
const NESTED_LIST_PATTERN = /^([ \t]*)([-*+]|\d+[.)])\s+(.*)$/;
const TABLE_DIVIDER = /^:?-{2,}:?$/;
const MAX_QUOTE_DEPTH = 20;
const MAX_LIST_DEPTH = 12;
const MAX_TABLE_ROWS = 200;
const MAX_TABLE_COLUMNS = 30;

function matchFenceStart(line: string): { marker: string; length: number; language: string; meta: string } | null {
  const match = line.match(FENCE_PATTERN);
  if (!match) return null;
  const marker = match[1][0];
  const rest = (match[3] || '').trim();
  if (marker === '`' && rest.includes('`')) return null;
  return {
    marker,
    length: match[1].length,
    language: match[2] || '',
    meta: rest
  };
}

/**
 * 把模型返回的 Markdown 渲染成 DOM。只构造节点、不拼 innerHTML，天然免疫 HTML 注入。
 * 支持：围栏代码块、标题、表格、引用、有序/无序列表、分隔线、粗体/斜体/删除线/行内代码/链接。
 * 流式期间未闭合的代码围栏会一直按代码渲染，避免逐字闪烁。
 */
function renderMarkdown(text: unknown, options?: MarkdownRenderOptions) {
  const fragment = document.createDocumentFragment();
  for (const node of markdownBlocks(String(text).replace(/\r\n/g, '\n').split('\n'), options)) {
    fragment.append(node);
  }
  return fragment;
}

function markdownBlocks(lines: string[], options?: MarkdownRenderOptions) {
  return markdownBlockRecords(lines, 0, options ?? 0).map((record) => record.node);
}

/**
 * 与 markdownBlocks 同样的块划分，但额外带出每个块的绝对行区间。
 *
 * <p>行区间是流式增量渲染的依据：只要一个块的输入没变，它对应 DOM 就可以原样留着。
 * offset 用于解析「从中间某个位置切出来的行片段」时把行号还原成整篇坐标。
 */
function markdownBlockRecords(
  lines: string[],
  offset = 0,
  depthOrOptions: number | (MarkdownRenderOptions & { streaming?: boolean; depth?: number }) = 0
): MarkdownBlock[] {
  const depth = typeof depthOrOptions === 'number' ? depthOrOptions : (depthOrOptions?.depth ?? 0);
  const streaming = typeof depthOrOptions === 'object' && Boolean(depthOrOptions?.streaming);
  const options: MarkdownRenderOptions | undefined = typeof depthOrOptions === 'object' ? depthOrOptions : undefined;
  const records: MarkdownBlock[] = [];
  let i = 0;

  /**
   * blocks 的每一次 Push 都带上当前块的起止行；end 是不包含的下标。
   *
   * <p>end 必须由调用方在「已经消费完这个块」之后显式传入，不能默认取 i：
   * 忘了推进 i 的写法会让 block 变成零长度区间，流式增量渲染就无法把变化映射回这个块，
   * 结果是旧的半截节点留在 DOM 里、新的完整节点追加在后面（标题、分隔线最明显）。
   * 这里直接拒绝非法区间，改错会立刻在测试里炸出来，不会退化成静默的重复渲染。
   */
  const push = (node: Node, start: number, end: number,
    extra?: Partial<Omit<MarkdownBlock, 'node' | 'start' | 'end'>>) => {
    if (!(end > start)) {
      throw new Error(`Markdown 块区间必须非空：start=${start} end=${end}`);
    }
    records.push({ node, start: start + offset, end: end + offset, ...extra });
  };

  while (i < lines.length) {
    const line = lines[i];

    if (!line.trim()) {
      i++;
      continue;
    }

    const start = i;

    if (line.trim() === '$$') {
      const math = [];
      i++;
      let closed = false;
      while (i < lines.length && lines[i].trim() !== '$$') {
        math.push(lines[i]);
        i++;
      }
      if (i < lines.length) {
        i++;
        closed = true;
      }
      const tex = math.join('\n');
      if (streaming && !closed) {
        push(codeBlock(tex, 'math', { deferRichPreview: true }), start, i, {
          settled: false, kind: 'math-streaming', language: 'math', code: tex
        });
      } else {
        push(mathBlock(tex), start, i, { settled: true, kind: 'math' });
      }
      continue;
    }

    const source = sourceBlockAt(lines, i, options);
    if (source) {
      i = source.next;
      const code = source.lines.join('\n');
      const deferRichPreview = streaming && !source.closed;
      push(codeBlock(code, source.language, { deferRichPreview }), start, i, {
        settled: !deferRichPreview, kind: 'code', language: source.language, code
      });
      continue;
    }

    const fence = matchFenceStart(line);
    if (fence) {
      const { marker, length, language, meta } = fence;
      i++;
      const code = [];
      let closed = false;
      while (i < lines.length) {
        const closing = lines[i].match(/^\s{0,3}(`{3,}|~{3,})\s*$/);
        if (closing && closing[1][0] === marker && closing[1].length >= length) {
          i++;
          closed = true;
          break;
        }
        code.push(lines[i]);
        i++;
      }
      const joined = code.join('\n');
      const kind = outputKind(language, joined, meta);
      const deferRichPreview = streaming && !closed && isStreamingRichCandidate(language, joined, meta);
      push(codeBlock(joined, language, { deferRichPreview, meta }), start, i, {
        settled: !deferRichPreview, kind: deferRichPreview ? `${kind}-streaming` : kind, language, code: joined
      });
      continue;
    }

    const htmlBlock = consumeHtmlBlock(
      lines,
      i,
      offset,
      markdownBlockRecords as unknown as (subLines: string[], subOffset?: number, opts?: unknown) => MarkdownBlockLike[],
      inlineFragment,
      options
    );
    if (htmlBlock) {
      i = htmlBlock.nextIndex;
      push(htmlBlock.node, start, i);
      continue;
    }

    if (RULE_PATTERN.test(line)) {
      i++;
      push(document.createElement('hr'), start, i);
      continue;
    }

    const heading = line.match(HEADING_PATTERN);
    if (heading) {
      const node = document.createElement('h' + heading[1].length);
      node.append(inlineFragment(heading[2], options));
      i++;
      push(node, start, i);
      continue;
    }

    if (isTableStart(lines, i)) {
      const table = buildTable(lines, i, options);
      i = table.next;
      push(table.node, start, i);
      continue;
    }

    if (QUOTE_PATTERN.test(line)) {
      const quoted = [];
      while (i < lines.length && QUOTE_PATTERN.test(lines[i])) {
        quoted.push(lines[i].replace(QUOTE_PATTERN, ''));
        i++;
      }
      const blockquote = document.createElement('blockquote');
      const callout = parseCallout(quoted);
      const content = callout ? callout.lines : quoted;
      if (callout) {
        blockquote.className = `md-callout is-${callout.kind}`;
        const label = document.createElement('strong');
        label.className = 'md-callout-label';
        label.textContent = callout.label;
        blockquote.append(label);
      }
      if (depth >= MAX_QUOTE_DEPTH) blockquote.append(document.createTextNode(content.join('\n')));
      else for (const node of markdownBlockRecords(content, 0, { ...options, depth: depth + 1 }).map((record) => record.node)) blockquote.append(node);
      push(blockquote, start, i);
      continue;
    }

    if (LIST_PATTERN.test(line)) {
      const list = buildList(lines, i, options);
      i = list.next;
      push(list.node, start, i);
      continue;
    }

    const paragraph = [];
    while (i < lines.length) {
      const current = lines[i];
      if (!current.trim()) {
        break;
      }
      if (matchFenceStart(current) || RULE_PATTERN.test(current)
          || HEADING_PATTERN.test(current) || QUOTE_PATTERN.test(current)
          || LIST_PATTERN.test(current) || isTableStart(lines, i)
          || isHtmlBlockStart(current)) {
        break;
      }
      paragraph.push(current.trim());
      i++;
    }
    if (!paragraph.length) {
      i++;
      continue;
    }
    const mergedParts: string[] = [];
    for (const part of paragraph) {
      const prev = mergedParts[mergedParts.length - 1];
      if (prev && prev.trimEnd().endsWith(']') && part.trimStart().startsWith('(')) {
        mergedParts[mergedParts.length - 1] = `${prev}\n${part}`;
      } else {
        mergedParts.push(part);
      }
    }
    const node = document.createElement('p');
    mergedParts.forEach((part, index) => {
      if (index) {
        node.append(document.createElement('br'));
      }
      node.append(inlineFragment(part, options));
    });
    push(node, start, i);
  }

  return records;
}

/** 模型有时会直接输出 XML/SVG 源码而不加 Markdown 围栏。空行不能把一份 SVG 拆开。 */
function sourceBlockAt(lines: string[], start: number, options?: MarkdownRenderOptions) {
  const first = lines[start].trim();
  const svg = /^<svg\b[^>]*\bxmlns\s*=/i.test(first) && !options?.resolveImageUrl && !/\bon[a-z]+\s*=|<script\b|javascript:/i.test(first);
  const html = /^<(!doctype\s+html|html)\b/i.test(first);
  if (!svg && !html) {
    return null;
  }
  const closer = svg ? '</svg>' : '</html>';
  let end = start;
  let closed = false;
  while (end < lines.length && end - start < 4000) {
    if (lines[end].toLowerCase().includes(closer)) {
      end++;
      closed = true;
      break;
    }
    end++;
  }
  if (!closed) {
    end = lines.length;
  }
  const taken = lines.slice(start, end);
  const tagLines = taken.filter((line) => /^\s*<\/?[\w:!?-]+(?:\s|\/?>)/.test(line));
  if (tagLines.length < 3) {
    return null;
  }
  return { lines: taken, next: end, language: svg ? 'svg' : 'html', closed };
}

function safeSvg(source: string) {
  const doc = new DOMParser().parseFromString(source, 'image/svg+xml');
  const svg = doc.documentElement;
  if (!svg || svg.nodeName.toLowerCase() !== 'svg' || doc.querySelector('parsererror')) {
    return null;
  }
  // XML 解析保留原有的格式检查，并接受省略 xmlns 的常见模型输出。
  const cleaned = DOMPurify.sanitize(source, {
    USE_PROFILES: { svg: true, svgFilters: true },
    RETURN_DOM_FRAGMENT: true
  });
  cleaned.querySelectorAll('style').forEach((style) => style.remove());
  return cleaned.firstElementChild instanceof SVGSVGElement ? cleaned.firstElementChild : null;
}

function codeLineCountLabel(text: string): string {
  if (!text) return '';
  const count = text.split('\n').length;
  return count >= 2 ? `${count} 行` : '';
}

let sandboxModulePromise: Promise<typeof import('./sandbox-widget.js')> | null = null;
function loadSandboxModule() {
  sandboxModulePromise ??= import('./sandbox-widget.js');
  return sandboxModulePromise;
}

/** 根据标题与是否居中 SVG 推导下载文件名，SVG 块直接输出 .svg，避免 .html.svg 双后缀。 */
export function sandboxDownloadFileName(title: unknown, centerSvg = false): string {
  const htmlName = formatHtmlDownloadFileName(title);
  if (!centerSvg) return htmlName;
  const stripped = htmlName.replace(/\.html?$/i, '');
  return /\.svg$/i.test(stripped) ? stripped : `${stripped}.svg`;
}

function downloadHtmlControl(getText: () => string, title: string, centerSvg = false, label = '下载') {
  const node = document.createElement('button');
  node.type = 'button';
  node.className = 'md-code-toggle';
  node.textContent = label;
  node.addEventListener('click', async () => {
    const content = getText();
    const fileName = sandboxDownloadFileName(title, centerSvg);
    const mimeType = centerSvg ? 'image/svg+xml;charset=utf-8' : 'text/html;charset=utf-8';
    const { saveTextFile } = await import('../transcript.js');
    if (saveTextFile(content, fileName, document, mimeType)) {
      notify(`已下载 ${fileName}`);
      return;
    }
    if (await tryWriteClipboard(content)) {
      notify(centerSvg ? '当前环境不支持直接下载，已复制 SVG 源码' : '当前环境不支持直接下载，已复制 HTML 源码');
    } else {
      notify('下载不可用，请手动复制源码');
    }
  });
  return node;
}

function openPanelControl(getText: () => string, title: string, centerSvg: boolean) {
  const panelBtn = document.createElement('button');
  panelBtn.type = 'button';
  panelBtn.className = 'md-code-toggle is-canvas-open';
  panelBtn.textContent = '在右侧画布打开';
  panelBtn.addEventListener('click', () => {
    openSandboxPanel?.({
      source: getText(),
      title,
      fileName: sandboxDownloadFileName(title, centerSvg),
      centerSvg
    });
  });
  return panelBtn;
}

function appendSandboxActions(
  head: HTMLElement,
  getText: () => string,
  title: string,
  centerSvg: boolean,
  options: { includeCopy?: boolean } = {}
) {
  if (openSandboxModal) {
    const full = document.createElement('button');
    full.type = 'button';
    full.className = 'md-code-toggle';
    full.textContent = '全屏';
    full.addEventListener('click', () => {
      openSandboxModal?.({
        source: getText(),
        title,
        fileName: sandboxDownloadFileName(title, centerSvg),
        centerSvg
      });
    });
    head.append(full);
  }
  if (options.includeCopy) {
    head.append(copyControl('复制代码', getText, { tip: false }));
  }
  head.append(downloadHtmlControl(getText, title, centerSvg));
}

function streamingCanvasLineLabel(text: string): string {
  const count = text ? text.split('\n').length : 0;
  return count > 0 ? `已接收 ${count} 行 · 完成后自动进入交互预览` : '正在准备交互画布环境…';
}

function isStreamingCanvasBlock(language: string, kind: string, meta: string): boolean {
  if (kind === 'widget' || kind === 'html') return true;
  const lang = language.trim().toLowerCase();
  if (lang === 'html' || lang === 'htm' || lang === 'xhtml'
    || lang === 'html-widget' || lang === 'live-html' || lang === 'interactive'
    || lang === 'widget' || lang === 'svg-widget') {
    return true;
  }
  return /\b(?:interactive|widget|live)\b/i.test(meta);
}

function codeBlock(code: string, language: string, options: { deferRichPreview?: boolean; meta?: string } = {}) {
  const text = code.replace(/\n+$/, '');
  const meta = options.meta || '';
  const kind = outputKind(language, text, meta);
  const defer = Boolean(options.deferRichPreview);
  const isSandboxKind = kind === 'widget' || kind === 'html';
  const streamingCanvas = defer && isStreamingCanvasBlock(language, kind, meta);
  const snippetPreviewable = !defer && !isSandboxKind && isPreviewableHtmlSnippet(language, text, meta);
  const centerSvg = language.trim().toLowerCase() === 'svg-widget'
    || (isSandboxKind && /^<svg\b/i.test(text.trim()));
  const widgetTitle = (isSandboxKind || snippetPreviewable || streamingCanvas) ? extractWidgetTitle(meta, text) : '';

  const figure = document.createElement('figure');
  figure.className = 'md-code'
    + (!defer && kind !== 'code' && kind !== 'diff' ? ' is-rich' : '')
    + (!defer && isSandboxKind ? ' is-sandbox' : '')
    + (defer ? ' is-streaming-rich' : '')
    + (streamingCanvas ? ' is-streaming-canvas' : '');
  figure.dataset.codeLang = language;
  figure.dataset.codeKind = defer ? `${kind}-streaming` : (snippetPreviewable ? 'html-snippet' : kind);
  codeBlockTextStore.set(figure, text);

  const head = document.createElement('figcaption');
  head.className = 'md-code-head';
  const label = document.createElement('span');
  label.className = 'md-code-language';
  const labelKey = kind === 'code'
    ? language
    : kind === 'widget'
      ? (language.trim().toLowerCase() === 'svg-widget' ? 'svg-widget' : 'widget')
      : kind;
  const baseLabel = languageLabel(labelKey);
  label.textContent = defer ? `${baseLabel} · 生成中` : baseLabel;
  const lineBadge = document.createElement('span');
  lineBadge.className = 'md-code-lines';
  lineBadge.textContent = codeLineCountLabel(text);
  const source = sourcePre(text, language);
  if (widgetTitle) {
    const titleEl = document.createElement('span');
    titleEl.className = 'md-code-title';
    titleEl.textContent = widgetTitle;
    head.append(titleEl);
  }
  head.append(label, lineBadge);
  const getText = () => codeBlockTextStore.get(figure) ?? text;
  const cardTitle = widgetTitle || baseLabel;

  if (streamingCanvas) {
    source.hidden = true;
    const streamingBody = document.createElement('div');
    streamingBody.className = 'md-sandbox-streaming';
    const shimmerBar = document.createElement('div');
    shimmerBar.className = 'md-sandbox-streaming-bar pilot-shimmer';
    const streamingHead = document.createElement('div');
    streamingHead.className = 'md-sandbox-streaming-head';
    const streamingTitle = document.createElement('span');
    streamingTitle.className = 'md-sandbox-streaming-title';
    streamingTitle.textContent = '正在生成交互画布…';
    const streamingMeta = document.createElement('span');
    streamingMeta.className = 'md-sandbox-streaming-meta';
    streamingMeta.textContent = streamingCanvasLineLabel(text);
    streamingHead.append(streamingTitle, streamingMeta);
    streamingBody.append(shimmerBar, streamingHead);
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'md-code-toggle';
    toggle.textContent = '源码';
    toggle.addEventListener('click', () => {
      const showCode = source.hidden;
      source.hidden = !showCode;
      streamingBody.hidden = showCode;
      toggle.textContent = showCode ? '画布状态' : '源码';
    });
    head.append(toggle);
    figure.append(head, streamingBody, source);
    return figure;
  }

  if (!defer && isSandboxKind) {
    source.hidden = true;
    const preview = document.createElement('div');
    preview.className = 'md-preview is-sandbox';
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'md-code-toggle';
    toggle.textContent = '源码';
    const setView = (showCode: boolean) => {
      source.hidden = !showCode;
      preview.hidden = showCode;
      toggle.textContent = showCode ? '预览' : '源码';
    };
    toggle.addEventListener('click', () => setView(Boolean(source.hidden)));
    paintWhenAttached(preview, () => {
      void loadSandboxModule().then(({ mountSandboxFrame }) => {
        if (!preview.isConnected) return;
        sandboxHandleStore.get(preview)?.destroy();
        const mounted = mountSandboxFrame(preview, {
          source: text,
          title: cardTitle,
          mode: 'inline',
          centerSvg,
          onShowSource: () => setView(true)
        });
        sandboxHandleStore.set(preview, mounted);
      }).catch(() => {
        setView(true);
      });
    });
    if (openSandboxPanel) {
      head.append(openPanelControl(getText, cardTitle, centerSvg));
    }
    head.append(toggle);
    appendSandboxActions(head, getText, cardTitle, centerSvg, { includeCopy: true });
    figure.append(head, preview, source);
    return figure;
  }

  if (snippetPreviewable) {
    let preview: HTMLDivElement | null = null;
    let handle: SandboxMountHandle | null = null;
    let mounting = false;
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'md-code-toggle';
    toggle.textContent = '交互视图';
    const setView = (showPreview: boolean) => {
      if (showPreview && !preview && !mounting) {
        mounting = true;
        preview = document.createElement('div');
        preview.className = 'md-preview is-sandbox';
        source.parentNode?.insertBefore(preview, source);
        const target = preview;
        void loadSandboxModule().then(({ mountSandboxFrame }) => {
          mounting = false;
          if (!target.isConnected) {
            if (preview === target) preview = null;
            return;
          }
          sandboxHandleStore.get(target)?.destroy();
          handle = mountSandboxFrame(target, {
            source: getText(),
            title: cardTitle,
            mode: 'inline',
            centerSvg: /^<svg\b/i.test(getText().trim()),
            onShowSource: () => setView(false)
          });
          sandboxHandleStore.set(target, handle);
        }).catch(() => {
          mounting = false;
          target.remove();
          if (preview === target) preview = null;
          handle = null;
          setView(false);
        });
      } else if (showPreview && handle) {
        handle.updateTheme();
      }
      source.hidden = showPreview;
      if (preview) preview.hidden = !showPreview;
      figure.classList.toggle('is-sandbox', showPreview);
      toggle.textContent = showPreview ? '源码' : '交互视图';
    };
    toggle.addEventListener('click', () => setView(!source.hidden));
    const snippetCenterSvg = /^<svg\b/i.test(text.trim());
    if (openSandboxPanel) {
      head.append(openPanelControl(getText, cardTitle, snippetCenterSvg));
    }
    head.append(toggle);
    appendSandboxActions(head, getText, cardTitle, snippetCenterSvg, { includeCopy: true });
    figure.append(head, source);
    return figure;
  }

  const preview = defer ? null : buildPreview(kind, text, source);
  if (preview) {
    source.hidden = true;
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'md-code-toggle';
    toggle.textContent = '代码';
    toggle.addEventListener('click', () => {
      const showCode = source.hidden;
      source.hidden = !showCode;
      preview.hidden = showCode;
      toggle.textContent = showCode ? '预览' : '代码';
    });
    head.append(toggle, copyControl('复制代码', getText, { tip: false }));
    figure.append(head, preview, source);
    return figure;
  }
  head.append(copyControl('复制代码', getText, { tip: false }));
  figure.append(head, source);
  return figure;
}

function buildPreview(kind: string, text: string, source: HTMLElement) {
  if (kind === 'svg') {
    const svg = safeSvg(text);
    if (!svg) {
      return null;
    }
    const preview = document.createElement('div');
    preview.className = 'md-preview';
    preview.append(svg);
    return preview;
  }
  if (kind === 'mermaid') {
    const preview = document.createElement('div');
    preview.className = 'md-preview is-mermaid';
    paintWhenAttached(preview, () => renderMermaid(preview, text, source));
    return preview;
  }
  if (kind === 'math') {
    const preview = document.createElement('div');
    preview.className = 'md-preview is-math';
    paintWhenAttached(preview, () => renderMath(preview, text, true));
    return preview;
  }
  return null;
}

function mathBlock(tex: string) {
  const node = document.createElement('div');
  node.className = 'md-math';
  paintWhenAttached(node, () => renderMath(node, tex, true));
  return node;
}

function paintWhenAttached(node: HTMLElement, paint: () => void) {
  queueMicrotask(() => {
    if (node.isConnected) {
      paint();
    }
  });
}

async function renderMermaid(host: HTMLElement, source: string, code: HTMLElement) {
  const mermaid = window.mermaid;
  if (!mermaid) {
    host.hidden = true;
    code.hidden = false;
    return;
  }
  try {
    mermaid.initialize({
      startOnLoad: false,
      securityLevel: 'strict',
      theme: document.documentElement.dataset.theme === 'light' ? 'default' : 'dark'
    });
    const id = 'pilot-mermaid-' + Math.random().toString(36).slice(2);
    const drawn = await mermaid.render(id, source);
    host.replaceChildren();
    const wrap = document.createElement('div');
    wrap.className = 'md-mermaid';
    const safe = DOMPurify.sanitize(drawn.svg, { USE_PROFILES: { svg: true, svgFilters: true }, RETURN_DOM_FRAGMENT: true });
    safe.querySelectorAll('style').forEach((style) => style.remove());
    wrap.append(safe);
    host.append(wrap);
  } catch {
    host.hidden = true;
    code.hidden = false;
  }
}

async function renderMath(host: HTMLElement, tex: string, display: boolean) {
  const katex = window.katex;
  if (!katex) {
    host.textContent = tex;
    return;
  }
  try {
    host.replaceChildren();
    katex.render(tex, host, { throwOnError: false, displayMode: display });
  } catch {
    host.textContent = tex;
  }
}

function populateDiffPre(pre: HTMLElement, code: string) {
  if (pre.childNodes?.length) clearNode(pre);
  pre.className = 'is-diff';
  const fragment = document.createDocumentFragment();
  code.split('\n').forEach((line) => {
    const row = document.createElement('span');
    row.className = 'diff-line';
    if (line.startsWith('@@')) {
      row.classList.add('is-hunk');
    } else if (line.startsWith('+') && !line.startsWith('+++')) {
      row.classList.add('is-add');
    } else if (line.startsWith('-') && !line.startsWith('---')) {
      row.classList.add('is-del');
    }
    row.textContent = line.length ? line : ' ';
    fragment.append(row);
  });
  pre.append(fragment);
}

function sourcePre(code: string, language: string) {
  const pre = document.createElement('pre');
  if (outputKind(language, code) === 'diff') {
    populateDiffPre(pre, code);
    return pre;
  }
  const el = document.createElement('code');
  if (language) {
    el.dataset.lang = language;
  }
  populateCodeElement(el, code, language);
  pre.append(el);
  return pre;
}

function countConsecutive(text: string, index: number, ch: string): number {
  let end = index;
  while (end < text.length && text[end] === ch) end += 1;
  return end - index;
}

function findClosingBackticks(text: string, openIndex: number, tickLen: number): number {
  let i = openIndex + tickLen;
  while (i < text.length && text[i] !== '\n') {
    if (text[i] === '`') {
      const run = countConsecutive(text, i, '`');
      if (run === tickLen) return i;
      i += run;
      continue;
    }
    i += 1;
  }
  return -1;
}

function hasUnescapedPipe(line: string): boolean {
  let slashes = 0;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (ch === '`' && slashes % 2 === 0) {
      const tickLen = countConsecutive(line, i, '`');
      const closeAt = findClosingBackticks(line, i, tickLen);
      slashes = 0;
      if (closeAt >= 0) {
        i = closeAt + tickLen - 1;
        continue;
      }
      i += tickLen - 1;
      continue;
    }
    if (ch === '\\') {
      slashes += 1;
    } else {
      if (ch === '|' && slashes % 2 === 0) return true;
      slashes = 0;
    }
  }
  return false;
}

function splitRow(line: string) {
  let value = line.trim();
  if (value.startsWith('|')) {
    value = value.slice(1);
  }
  if (value.endsWith('|')) {
    let slashes = 0;
    for (let i = value.length - 2; i >= 0 && value[i] === '\\'; i -= 1) slashes += 1;
    if (slashes % 2 === 0) value = value.slice(0, -1);
  }
  const cells: string[] = [];
  let current = '';
  let codeCloseAt = -1;
  for (let i = 0; i < value.length; i += 1) {
    const ch = value[i];
    if (ch === '\\') {
      let end = i;
      while (end < value.length && value[end] === '\\') end += 1;
      const count = end - i;
      if (end < value.length && value[end] === '|') {
        if (count % 2 === 1) {
          current += `${'\\'.repeat(count - 1)}|`;
          i = end;
        } else {
          current += '\\'.repeat(count);
          i = end - 1;
        }
      } else {
        current += value.slice(i, end);
        i = end - 1;
      }
      continue;
    }
    if (ch === '`' && i >= codeCloseAt) {
      const tickLen = countConsecutive(value, i, '`');
      const closeAt = findClosingBackticks(value, i, tickLen);
      if (closeAt >= 0) codeCloseAt = closeAt + tickLen;
      current += value.slice(i, i + tickLen);
      i += tickLen - 1;
      continue;
    }
    if (ch === '|' && i >= codeCloseAt) {
      cells.push(current.trim());
      current = '';
      continue;
    }
    current += ch;
  }
  cells.push(current.trim());
  return cells;
}

function isTableStart(lines: string[], index: number) {
  const header = lines[index];
  if (!header || !hasUnescapedPipe(header)) {
    return false;
  }
  const divider = lines[index + 1];
  if (!divider || !divider.includes('-')) {
    return false;
  }
  const cells = splitRow(divider);
  return cells.length > 0 && cells.every((cell) => TABLE_DIVIDER.test(cell.replace(/\s/g, '')));
}

function buildTable(lines: string[], start: number, options?: MarkdownRenderOptions) {
  const originalHeader = splitRow(lines[start]);
  const header = originalHeader.slice(0, MAX_TABLE_COLUMNS);
  const aligns = splitRow(lines[start + 1]).map((cell) => {
    const value = cell.replace(/\s/g, '');
    if (value.startsWith(':') && value.endsWith(':')) {
      return 'center';
    }
    if (value.endsWith(':')) {
      return 'right';
    }
    return '';
  });

  const table = document.createElement('table');
  const thead = document.createElement('thead');
  const headRow = document.createElement('tr');
  header.forEach((cell, index) => {
    const th = document.createElement('th');
    if (aligns[index]) {
      th.style.textAlign = aligns[index];
    }
    th.append(inlineFragment(cell, options));
    headRow.append(th);
  });
  thead.append(headRow);
  table.append(thead);

  const tbody = document.createElement('tbody');
  let i = start + 2;
  while (i < lines.length && lines[i].trim() && hasUnescapedPipe(lines[i])) {
    if (i - start - 2 >= MAX_TABLE_ROWS) break;
    const cells = splitRow(lines[i]).slice(0, MAX_TABLE_COLUMNS);
    const row = document.createElement('tr');
    header.forEach((_ignored, index) => {
      const td = document.createElement('td');
      if (aligns[index]) {
        td.style.textAlign = aligns[index];
      }
      td.append(inlineFragment(cells[index] || '', options));
      row.append(td);
    });
    tbody.append(row);
    i++;
  }
  const truncatedRows = i < lines.length && lines[i].trim() && hasUnescapedPipe(lines[i]);
  if (truncatedRows) while (i < lines.length && lines[i].trim() && hasUnescapedPipe(lines[i])) i++;
  table.append(tbody);
  const wrap = document.createElement('div');
  wrap.className = 'md-table-wrap';
  wrap.append(table);
  if (originalHeader.length > MAX_TABLE_COLUMNS || truncatedRows) {
    const notice = document.createElement('p');
    notice.className = 'md-table-truncated';
    notice.textContent = `表格内容已截断（最多 ${MAX_TABLE_ROWS} 行、${MAX_TABLE_COLUMNS} 列）`;
    wrap.append(notice);
  }
  return { node: wrap, next: i };
}

function listIndentWidth(rawIndent: string): number {
  let width = 0;
  for (const ch of rawIndent) width += ch === '\t' ? 4 : 1;
  return width;
}

function buildList(lines: string[], start: number, options?: MarkdownRenderOptions, depth = 0) {
  const firstMatch = lines[start].match(NESTED_LIST_PATTERN);
  const rootIndent = firstMatch ? listIndentWidth(firstMatch[1]) : 0;
  const ordered = Boolean(firstMatch && /^\d/.test(firstMatch[2]));
  const list = document.createElement(ordered ? 'ol' : 'ul');
  if (ordered && firstMatch) {
    const first = Number(firstMatch[2].match(/^(\d+)/)![1]);
    if (Number.isSafeInteger(first) && first !== 1) list.setAttribute('start', String(first));
  }
  let i = start;
  let lastLi: HTMLLIElement | null = null;
  while (i < lines.length) {
    if (!lines[i].trim()) {
      let next = i;
      while (next < lines.length && !lines[next].trim()) {
        next++;
      }
      if (next >= lines.length) break;
      const nextItem = lines[next].match(NESTED_LIST_PATTERN);
      if (!nextItem) break;
      const nextIndent = listIndentWidth(nextItem[1]);
      const nextOrdered = /^\d/.test(nextItem[2]);
      if (nextIndent > rootIndent && lastLi && depth < MAX_LIST_DEPTH) {
        const sub = buildList(lines, next, options, depth + 1);
        lastLi.append(sub.node);
        i = sub.next;
        continue;
      }
      if (nextIndent !== rootIndent || nextOrdered !== ordered) break;
      i = next;
    }
    const item = lines[i].match(NESTED_LIST_PATTERN);
    if (!item) break;
    const indent = listIndentWidth(item[1]);
    const itemOrdered = /^\d/.test(item[2]);
    if (indent > rootIndent) {
      if (!lastLi || depth >= MAX_LIST_DEPTH) break;
      const sub = buildList(lines, i, options, depth + 1);
      lastLi.append(sub.node);
      i = sub.next;
      continue;
    }
    if (indent < rootIndent || itemOrdered !== ordered) break;
    const li = document.createElement('li');
    const task = item[3].match(/^\[([ xX])\]\s+(.*)$/);
    if (task) {
      li.className = 'md-task-item';
      const checkbox = document.createElement('input');
      checkbox.type = 'checkbox';
      checkbox.checked = task[1].toLowerCase() === 'x';
      checkbox.disabled = true;
      checkbox.setAttribute('aria-label', checkbox.checked ? '已完成' : '未完成');
      li.append(checkbox, inlineFragment(task[2], options));
    } else {
      li.append(inlineFragment(item[3], options));
    }
    list.append(li);
    lastLi = li;
    i++;
  }
  return { node: list, next: i };
}

type InlineMatch =
  | { kind: 'escape'; index: number; end: number; char: string }
  | { kind: 'math'; index: number; end: number; tex: string; raw: string }
  | { kind: 'code'; index: number; end: number; code: string }
  | { kind: 'autolink'; index: number; end: number; href: string }
  | { kind: 'bold-italic'; index: number; end: number; content: string }
  | { kind: 'bold'; index: number; end: number; content: string }
  | { kind: 'italic'; index: number; end: number; content: string }
  | { kind: 'strike'; index: number; end: number; content: string }
  | { kind: 'image'; index: number; end: number; alt: string; href: string; title?: string; raw: string }
  | { kind: 'link'; index: number; end: number; label: string; href: string; title?: string; raw: string };

const ESCAPABLE_INLINE_CHARS = '*`[]$_~';
const ASCII_WORD_CHAR = /^[A-Za-z0-9_]$/;
const ASCII_ALNUM_CHAR = /^[A-Za-z0-9]$/;
const AUTOLINK_PATTERN = /^<(https?:\/\/[^\s<>]+|mailto:[^\s<>@]+@[^\s<>]+)>/i;

function isWhitespaceChar(ch: string | undefined): boolean {
  return ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r';
}

function appendPlainText(fragment: DocumentFragment, slice: string) {
  if (!slice) return;
  if (!slice.includes('\n')) {
    fragment.append(document.createTextNode(slice));
    return;
  }
  const parts = slice.split('\n');
  parts.forEach((part, idx) => {
    if (idx > 0) fragment.append(document.createElement('br'));
    if (part) fragment.append(document.createTextNode(part));
  });
}

function inlineFragment(text: string, options?: MarkdownRenderOptions) {
  const fragment = document.createDocumentFragment();
  let last = 0;
  let index = 0;
  while (index < text.length) {
    const htmlMatch = findNextInlineHtml(text, index, inlineFragment, options);
    const mdMatch = findInlineToken(text, index, options);
    if (!htmlMatch && !mdMatch) break;
    if (htmlMatch && (!mdMatch || htmlMatch.index < mdMatch.index)) {
      if (htmlMatch.index > last) appendPlainText(fragment, text.slice(last, htmlMatch.index));
      fragment.append(htmlMatch.node);
      last = htmlMatch.end;
      index = htmlMatch.end;
      continue;
    }
    if (!mdMatch) break;
    if (mdMatch.index > last) appendPlainText(fragment, text.slice(last, mdMatch.index));
    fragment.append(renderInlineMatch(mdMatch, options));
    last = mdMatch.end;
    index = mdMatch.end;
  }
  if (last < text.length) appendPlainText(fragment, text.slice(last));
  return fragment;
}

function isLikelyInlineMath(tex: string): boolean {
  if (!tex || tex.includes('\n')) return false;
  if (isWhitespaceChar(tex[0]) || isWhitespaceChar(tex[tex.length - 1])) return false;
  if (/^[A-Z_][A-Z0-9_]*[\/\\]/.test(tex) || tex.includes('://')) return false;
  if (/[\\^]/.test(tex)) return true;
  if (!tex.includes('_')) return false;
  // 仅靠 `_` 触发时，排除路径/环境变量与自然语言词组，避免 `$HOME/foo_bar and $PATH` 误识别。
  if (/[\/\\]/.test(tex)) return false;
  if (/\s+[A-Za-z]{2,}\s+/.test(tex)) return false;
  return true;
}

function matchInlineMath(text: string, index: number): { end: number; tex: string } | { noCloseUntil: number } {
  const prev = text[index - 1];
  const next = text[index + 1];
  if (!next || isWhitespaceChar(next) || (prev && ASCII_ALNUM_CHAR.test(prev))) {
    return { noCloseUntil: index + 1 };
  }
  let end = index + 1;
  while (end < text.length && text[end] !== '\n') {
    if (text[end] === '\\' && end + 1 < text.length) {
      end += 2;
      continue;
    }
    if (text[end] === '$') {
      if (text[end + 1] === '$') return { noCloseUntil: end + 2 };
      const beforeClose = text[end - 1];
      const afterClose = text[end + 1];
      const validCloser = !isWhitespaceChar(beforeClose) && (!afterClose || !ASCII_ALNUM_CHAR.test(afterClose));
      if (validCloser && end > index + 1) {
        return { end: end + 1, tex: text.slice(index + 1, end) };
      }
      // 遇到像 `$HOME and $x^2$` 里的新开 `$`，停止当前候选以便后续 `$x^2$` 正常解析。
      if (isWhitespaceChar(beforeClose) && afterClose && !isWhitespaceChar(afterClose)) {
        return { noCloseUntil: end };
      }
      return { noCloseUntil: end + 1 };
    }
    end += 1;
  }
  return { noCloseUntil: end };
}

function matchCodeSpan(text: string, index: number): { end: number; code: string } | null {
  const tickLen = countConsecutive(text, index, '`');
  const closeAt = findClosingBackticks(text, index, tickLen);
  if (closeAt < 0) return null;
  let content = text.slice(index + tickLen, closeAt);
  if (content.length >= 2 && content.startsWith(' ') && content.endsWith(' ') && /[^ ]/.test(content)) {
    content = content.slice(1, -1);
  }
  return { end: closeAt + tickLen, code: content };
}

function parseLinkTitleAndClose(text: string, start: number): { title?: string; end: number } | null {
  let i = start;
  while (i < text.length && (text[i] === ' ' || text[i] === '\t')) i += 1;
  if (i >= text.length) return null;
  if (text[i] === ')') return { end: i + 1 };
  const quote = text[i];
  if (quote !== '"' && quote !== "'") return null;
  i += 1;
  const titleStart = i;
  while (i < text.length && text[i] !== '\n') {
    if (text[i] === '\\' && i + 1 < text.length) {
      i += 2;
      continue;
    }
    if (text[i] === quote) {
      const title = text.slice(titleStart, i).replace(/\\(["'\\])/g, '$1');
      let j = i + 1;
      while (j < text.length && (text[j] === ' ' || text[j] === '\t')) j += 1;
      if (text[j] === ')') return { title, end: j + 1 };
      return null;
    }
    i += 1;
  }
  return null;
}

function unwrapAngleHref(raw: string): string {
  const trimmed = raw.trim();
  if (trimmed.length >= 2 && trimmed.startsWith('<') && trimmed.endsWith('>')) {
    return trimmed.slice(1, -1).trim();
  }
  return trimmed;
}

function resolveOptionLinkFile(rawHref: string, options?: MarkdownRenderOptions): { resolved: string; line: number | null } | null {
  if (!options?.resolveLinkFile || !options.openFile) return null;
  const cleanHref = unwrapAngleHref(rawHref);
  if (!cleanHref || /^(?:https?:|mailto:|tel:|javascript:|vbscript:|data:|blob:)/i.test(cleanHref) || cleanHref.startsWith('#')) {
    return null;
  }
  const extracted = extractHrefLine(cleanHref);
  const primaryHref = extracted && extracted.line != null ? extracted.pathPart : cleanHref;
  let resolved = options.resolveLinkFile(primaryHref);
  if (!resolved && primaryHref !== cleanHref) {
    resolved = options.resolveLinkFile(cleanHref);
  }
  if (!resolved) return null;
  return { resolved, line: extracted?.line ?? null };
}

function isValidGapLinkTarget(href: string, options?: MarkdownRenderOptions): boolean {
  const cleanHref = unwrapAngleHref(href);
  if (!cleanHref) return false;
  const safeUrl = sanitizeHref(cleanHref);
  if (safeUrl && (/^(?:https?:|mailto:|tel:)/i.test(safeUrl) || safeUrl.startsWith('#'))) {
    return true;
  }
  if (parseExternalFileReference(href)) return true;
  const looksLikePath = /[\\/]/.test(cleanHref) || /\.[A-Za-z0-9]{1,10}(?::\d+(?::\d+)?(?:-\d+(?::\d+)?)?|#L?\d+(?:-L?\d+)?)?$/i.test(cleanHref);
  if (!looksLikePath) return false;
  if (resolveOptionLinkFile(cleanHref, options)) return true;
  return Boolean(resolveFileReference(href, options?.workspace ?? getWorkspace()));
}

function skipInlineEscapeOrCode(text: string, i: number): number {
  const ch = text[i];
  if (ch === '\\' && i + 1 < text.length) return i + 2;
  if (ch === '`') {
    const tickLen = countConsecutive(text, i, '`');
    const closeAt = findClosingBackticks(text, i, tickLen);
    return closeAt >= 0 ? closeAt + tickLen : i + tickLen;
  }
  return -1;
}

function matchMarkdownLink(
  text: string,
  start: number,
  isImage: boolean,
  options?: MarkdownRenderOptions
): { end: number; label: string; href: string; title?: string } | null {
  const openBracket = isImage ? start + 1 : start;
  if (text[openBracket] !== '[') return null;

  // 1. 平衡方括号扫描标签（支持内部行内代码与转义）
  let i = openBracket + 1;
  let bracketDepth = 1;
  let labelEnd = -1;
  while (i < text.length && text[i] !== '\n') {
    const skipped = skipInlineEscapeOrCode(text, i);
    if (skipped > 0) {
      i = skipped;
      continue;
    }
    const ch = text[i];
    if (ch === '[') {
      bracketDepth += 1;
    } else if (ch === ']') {
      bracketDepth -= 1;
      if (bracketDepth === 0) {
        labelEnd = i;
        break;
      }
    }
    i += 1;
  }
  if (labelEnd < 0) return null;
  const label = text.slice(openBracket + 1, labelEnd);
  if (!isImage && !label) return null;

  // 2. 允许 `]` 与 `(` 之间最多一个空白或单个换行（仅当紧跟合法链接目标时生效）
  let openParen = labelEnd + 1;
  let hadGap = false;
  if (text[openParen] !== '(') {
    let j = openParen;
    let sawNewline = false;
    while (j < text.length && (text[j] === ' ' || text[j] === '\t' || (!sawNewline && text[j] === '\n'))) {
      if (text[j] === '\n') sawNewline = true;
      j += 1;
    }
    if (j > openParen && text[j] === '(') {
      openParen = j;
      hadGap = true;
    } else {
      return null;
    }
  }

  // 3. 扫描链接目标与可选标题（支持 `<path with spaces>`、成对圆括号与含空格本地路径）
  let pos = openParen + 1;
  while (pos < text.length && (text[pos] === ' ' || text[pos] === '\t')) pos += 1;
  if (pos >= text.length || text[pos] === '\n') return null;

  let href = '';
  let title: string | undefined;
  let closeEnd = -1;

  if (text[pos] === '<') {
    const destStart = pos;
    pos += 1;
    let closedAngle = -1;
    while (pos < text.length && text[pos] !== '\n') {
      if (text[pos] === '\\' && pos + 1 < text.length) {
        pos += 2;
        continue;
      }
      if (text[pos] === '>') {
        closedAngle = pos;
        break;
      }
      pos += 1;
    }
    if (closedAngle < 0) return null;
    href = text.slice(destStart, closedAngle + 1);
    const tail = parseLinkTitleAndClose(text, closedAngle + 1);
    if (!tail) return null;
    title = tail.title;
    closeEnd = tail.end;
  } else {
    const destStart = pos;
    let parenDepth = 0;
    while (pos < text.length && text[pos] !== '\n') {
      const ch = text[pos];
      if (ch === '\\' && pos + 1 < text.length) {
        pos += 2;
        continue;
      }
      if (ch === '(') {
        parenDepth += 1;
        pos += 1;
        continue;
      }
      if (ch === ')') {
        if (parenDepth === 0) {
          href = text.slice(destStart, pos).trimEnd();
          closeEnd = pos + 1;
          break;
        }
        parenDepth -= 1;
        pos += 1;
        continue;
      }
      if (ch === ' ' || ch === '\t') {
        const tail = parseLinkTitleAndClose(text, pos);
        if (tail) {
          href = text.slice(destStart, pos);
          title = tail.title;
          closeEnd = tail.end;
          break;
        }
        // 允许未包尖括号但包含空格的本地文件路径（如 `My Docs/a.md`），不跨 `[` / `]` 误吞后续链接
        if (parenDepth === 0) {
          let scan = pos;
          let depth = 0;
          let foundClose = -1;
          while (scan < text.length && text[scan] !== '\n') {
            if (text[scan] === '[' || text[scan] === ']' || text[scan] === '"' || text[scan] === "'") break;
            if (text[scan] === '(') depth += 1;
            else if (text[scan] === ')') {
              if (depth === 0) {
                foundClose = scan;
                break;
              }
              depth -= 1;
            }
            scan += 1;
          }
          if (foundClose > pos) {
            const candidate = text.slice(destStart, foundClose).trimEnd();
            if (/[\\/]/.test(candidate) || /^file:/i.test(candidate)) {
              href = candidate;
              closeEnd = foundClose + 1;
              break;
            }
          }
        }
        return null;
      }
      pos += 1;
    }
  }

  if (closeEnd < 0 || !unwrapAngleHref(href)) return null;
  if (hadGap && !isValidGapLinkTarget(href, options)) return null;
  return { end: closeEnd, label, href, title };
}

function isSingleStarGlobOpen(text: string, index: number): boolean {
  const prev = text[index - 1];
  const next = text[index + 1];
  if (!next || isWhitespaceChar(next) || next === '*' || next === '/') return true;
  if (prev === '/' || prev === '\\') return true;
  if (next === '.' && /[A-Za-z0-9]/.test(text[index + 2] || '') && (!prev || isWhitespaceChar(prev) || prev === '/' || prev === '\\')) {
    return true;
  }
  return false;
}

function matchDelimitedSpan(
  text: string,
  index: number,
  delim: string,
  options?: MarkdownRenderOptions,
  wordBoundary = false
): { end: number; content: string } | null {
  const len = delim.length;
  if (!text.startsWith(delim, index)) return null;
  const prevOpen = text[index - 1];
  const afterOpen = text[index + len];
  if (!afterOpen || isWhitespaceChar(afterOpen)) return null;
  if (delim === '*' && isSingleStarGlobOpen(text, index)) return null;
  if (wordBoundary) {
    if (prevOpen && ASCII_WORD_CHAR.test(prevOpen)) return null;
    if (afterOpen === delim[0]) return null;
  }

  let i = index + len;
  while (i < text.length && text[i] !== '\n') {
    const skipped = skipInlineEscapeOrCode(text, i);
    if (skipped > 0) {
      i = skipped;
      continue;
    }
    const ch = text[i];
    if (ch === '[' || (ch === '!' && text[i + 1] === '[')) {
      const linked = matchMarkdownLink(text, i, ch === '!', options);
      if (linked) {
        i = linked.end;
        continue;
      }
    }
    if (text.startsWith(delim, i)) {
      const prevClose = text[i - 1];
      const afterClose = text[i + len];
      const validSingleStarClose = delim !== '*' || (prevClose !== '*' && prevClose !== '/' && prevClose !== '\\' && afterClose !== '*');
      const validWordClose = !wordBoundary || (!afterClose || !ASCII_WORD_CHAR.test(afterClose));
      if (i > index + len && !isWhitespaceChar(prevClose) && validSingleStarClose && validWordClose) {
        return { end: i + len, content: text.slice(index + len, i) };
      }
    }
    i += 1;
  }
  return null;
}

function findInlineToken(text: string, from: number, options?: MarkdownRenderOptions): InlineMatch | null {
  let noDollarUntil = -1;
  for (let index = from; index < text.length; index++) {
    const marker = text[index];

    if (marker === '\\' && index + 1 < text.length && ESCAPABLE_INLINE_CHARS.includes(text[index + 1])) {
      return { kind: 'escape', index, end: index + 2, char: text[index + 1] };
    }

    if (marker === '$' && index >= noDollarUntil && text[index - 1] !== '$' && text[index + 1] !== '$') {
      const math = matchInlineMath(text, index);
      if ('tex' in math) {
        return { kind: 'math', index, end: math.end, tex: math.tex, raw: text.slice(index, math.end) };
      }
      noDollarUntil = Math.max(noDollarUntil, math.noCloseUntil);
      continue;
    }

    if (marker === '`') {
      const code = matchCodeSpan(text, index);
      if (code) return { kind: 'code', index, end: code.end, code: code.code };
      index += countConsecutive(text, index, '`') - 1;
      continue;
    }

    if (marker === '<') {
      const auto = AUTOLINK_PATTERN.exec(text.slice(index));
      if (auto && sanitizeHref(auto[1])) {
        return { kind: 'autolink', index, end: index + auto[0].length, href: auto[1] };
      }
      continue;
    }

    if (marker === '!' && text[index + 1] === '[') {
      const img = matchMarkdownLink(text, index, true, options);
      if (img) {
        return {
          kind: 'image',
          index,
          end: img.end,
          alt: img.label,
          href: img.href,
          title: img.title,
          raw: text.slice(index, img.end)
        };
      }
      continue;
    }

    if (marker === '[') {
      const link = matchMarkdownLink(text, index, false, options);
      if (link) {
        return {
          kind: 'link',
          index,
          end: link.end,
          label: link.label,
          href: link.href,
          title: link.title,
          raw: text.slice(index, link.end)
        };
      }
      continue;
    }

    if (marker === '*') {
      const run = countConsecutive(text, index, '*');
      if (run === 3) {
        const both = matchDelimitedSpan(text, index, '***', options);
        if (both) return { kind: 'bold-italic', index, end: both.end, content: both.content };
      }
      if (run >= 2) {
        const bold = matchDelimitedSpan(text, index, '**', options);
        if (bold) return { kind: 'bold', index, end: bold.end, content: bold.content };
      }
      if (run === 1) {
        const italic = matchDelimitedSpan(text, index, '*', options);
        if (italic) return { kind: 'italic', index, end: italic.end, content: italic.content };
      }
      continue;
    }

    if (marker === '_') {
      const run = countConsecutive(text, index, '_');
      if (run === 2) {
        const bold = matchDelimitedSpan(text, index, '__', options, true);
        if (bold) return { kind: 'bold', index, end: bold.end, content: bold.content };
      }
      if (run === 1) {
        const italic = matchDelimitedSpan(text, index, '_', options, true);
        if (italic) return { kind: 'italic', index, end: italic.end, content: italic.content };
      }
      continue;
    }

    if (marker === '~' && text[index + 1] === '~') {
      const strike = matchDelimitedSpan(text, index, '~~', options);
      if (strike) return { kind: 'strike', index, end: strike.end, content: strike.content };
    }
  }
  return null;
}

function createFileRefButton(
  rawLabel: string,
  displayPath: string,
  line: number | null,
  external: boolean,
  onClick: () => void
) {
  const control = document.createElement('button');
  control.type = 'button';
  control.className = external ? 'file-ref is-external-path' : 'file-ref';
  const name = document.createElement('span');
  name.className = 'file-ref-name';
  let displayLabel = rawLabel.length > 2 && rawLabel.startsWith('`') && rawLabel.endsWith('`') && !rawLabel.slice(1, -1).includes('`')
    ? rawLabel.slice(1, -1)
    : rawLabel;
  let showLineBadge = Boolean(line);
  if (line) {
    const exactLine = String(line);
    // 避免 `[file.ts:12](...)` 出现 `file.ts:12 L12`，也避免 `[L15](file.ts:15)` 出现 `L15 L15`。
    if (new RegExp(`(?:#?L|第\\s*)${exactLine}\\s*行?$`, 'i').test(displayLabel.trim())) {
      showLineBadge = false;
    } else {
      const colonSuffix = new RegExp(`:${exactLine}(?::\\d+)?(?:-\\d+(?::\\d+)?)?$`);
      if (colonSuffix.test(displayLabel)) {
        displayLabel = displayLabel.replace(colonSuffix, '');
      }
    }
  }
  name.textContent = displayLabel;
  control.append(name);
  if (showLineBadge && line) {
    const lineEl = document.createElement('span');
    lineEl.className = 'file-ref-line';
    lineEl.textContent = `L${line}`;
    control.append(lineEl);
  }
  const fullTarget = displayPath + (line ? `:${line}` : '');
  control.title = fullTarget;
  control.setAttribute('aria-label', external ? `复制工作区外文件路径 ${fullTarget}` : `打开文件 ${fullTarget}`);
  control.addEventListener('click', onClick);
  return control;
}

function renderLinkMatch(
  match: Extract<InlineMatch, { kind: 'link' }>,
  options?: MarkdownRenderOptions
): Node {
  const { label, href, title, raw } = match;
  const cleanHref = unwrapAngleHref(href);

  // 1. 显式传入预览解析器（PreviewPanel / IdeFilePreviewPane）时优先使用，避免嵌套 `.md` 相对链接被全局工作区解析劫持。
  const previewFile = resolveOptionLinkFile(href, options);
  if (previewFile && options?.openFile) {
    const anchor = document.createElement('a');
    anchor.className = 'md-link';
    anchor.setAttribute('href', cleanHref);
    if (title) anchor.setAttribute('title', title);
    anchor.setAttribute('data-md-file', previewFile.resolved);
    if (previewFile.line != null) anchor.setAttribute('data-md-line', String(previewFile.line));
    anchor.addEventListener('click', (event) => {
      event.preventDefault();
      options.openFile?.(previewFile.resolved, previewFile.line);
    });
    anchor.append(inlineFragment(label, options));
    return anchor;
  }

  // 2. 当前工作区内文件链接（优先采用组件透传的 workspace，避免冷启动竞态）
  const activeWorkspace = options?.workspace ?? getWorkspace();
  const file = resolveFileReference(href, activeWorkspace);
  if (file) {
    const opener = options?.openFile ?? openFile;
    return createFileRefButton(label, file.path, file.line, false, () => opener(file.path, file.line));
  }

  // 3. 安全网页链接、mailto / tel 与页内 `#anchor`
  const safeUrl = sanitizeHref(cleanHref);
  if (safeUrl && /^https?:\/\//i.test(safeUrl)) {
    const anchor = document.createElement('a');
    anchor.setAttribute('href', safeUrl);
    if (title) anchor.setAttribute('title', title);
    anchor.append(inlineFragment(label, options));
    anchor.className = 'external-ref';
    anchor.setAttribute('target', '_blank');
    anchor.setAttribute('rel', 'noreferrer noopener');
    return anchor;
  }
  if (safeUrl && /^(?:mailto|tel):/i.test(safeUrl)) {
    const anchor = document.createElement('a');
    anchor.setAttribute('href', safeUrl);
    if (title) anchor.setAttribute('title', title);
    anchor.append(inlineFragment(label, options));
    anchor.className = 'external-ref';
    anchor.setAttribute('rel', 'noreferrer noopener');
    return anchor;
  }
  if (safeUrl && safeUrl.startsWith('#')) {
    const anchor = document.createElement('a');
    anchor.setAttribute('href', safeUrl);
    if (title) anchor.setAttribute('title', title);
    anchor.append(inlineFragment(label, options));
    anchor.className = 'md-link';
    return anchor;
  }

  // 4. 工作区外本地绝对路径优雅降级：仅展示与复制路径，严守安全边界不读取文件
  const external = parseExternalFileReference(href);
  if (external) {
    const fullTarget = external.path + (external.line ? `:${external.line}` : '');
    return createFileRefButton(label, external.path, external.line, true, async () => {
      try {
        if (await tryWriteClipboard(fullTarget)) {
          notify('文件不在当前工作区内，已复制路径');
        } else {
          notify('文件不在当前工作区内，复制路径失败');
        }
      } catch {
        notify('文件不在当前工作区内，复制路径失败');
      }
    });
  }

  return document.createTextNode(raw);
}

function renderInlineMatch(match: InlineMatch, options?: MarkdownRenderOptions): Node {
  if (match.kind === 'escape') {
    return document.createTextNode(match.char);
  }
  if (match.kind === 'math') {
    if (isLikelyInlineMath(match.tex)) {
      const node = document.createElement('span');
      node.className = 'md-math';
      paintWhenAttached(node, () => renderMath(node, match.tex, false));
      return node;
    }
    return document.createTextNode(match.raw);
  }
  if (match.kind === 'code') {
    const code = document.createElement('code');
    code.textContent = match.code;
    return code;
  }
  if (match.kind === 'autolink') {
    const safeUrl = sanitizeHref(match.href);
    if (!safeUrl) return document.createTextNode(`<${match.href}>`);
    const anchor = document.createElement('a');
    anchor.className = 'external-ref';
    anchor.setAttribute('href', safeUrl);
    if (/^https?:\/\//i.test(safeUrl)) {
      anchor.setAttribute('target', '_blank');
      anchor.textContent = safeUrl;
    } else {
      anchor.textContent = safeUrl.replace(/^mailto:/i, '');
    }
    anchor.setAttribute('rel', 'noreferrer noopener');
    return anchor;
  }
  if (match.kind === 'image') {
    const src = sanitizeImageSrc(unwrapAngleHref(match.href), options);
    if (src) {
      const node = document.createElement('img');
      node.className = 'md-image';
      node.setAttribute('alt', match.alt);
      node.setAttribute('src', src);
      if (match.title) node.setAttribute('title', match.title);
      return node;
    }
    return document.createTextNode(match.raw);
  }
  if (match.kind === 'bold-italic') {
    const strong = document.createElement('strong');
    const em = document.createElement('em');
    em.append(inlineFragment(match.content, options));
    strong.append(em);
    return strong;
  }
  if (match.kind === 'bold') {
    const strong = document.createElement('strong');
    strong.append(inlineFragment(match.content, options));
    return strong;
  }
  if (match.kind === 'strike') {
    const del = document.createElement('del');
    del.append(inlineFragment(match.content, options));
    return del;
  }
  if (match.kind === 'italic') {
    const em = document.createElement('em');
    em.append(inlineFragment(match.content, options));
    return em;
  }
  return renderLinkMatch(match, options);
}

/**
 * 流式尾块就地更新：避免每帧 replaceChild 销毁重建节点导致划选打断、横向滚动条归零与滚动锚点抖动。
 */
function patchMarkdownBlock(existing: Node, next: MarkdownBlock, _previous?: MarkdownBlock): boolean {
  if (!(existing instanceof HTMLElement) || !(next.node instanceof HTMLElement)) {
    return false;
  }
  // 1. 普通代码块 / 流式未闭合代码块 / 流式交互画布占位卡：保持 figure 原位，只更新代码体与行数
  if (existing.tagName === 'FIGURE' && next.node.tagName === 'FIGURE'
      && existing.classList.contains('md-code') && next.node.classList.contains('md-code')
      && !existing.classList.contains('is-rich') && !next.node.classList.contains('is-rich')
      && !existing.classList.contains('is-sandbox') && !next.node.classList.contains('is-sandbox')
      && existing.classList.contains('is-streaming-canvas') === next.node.classList.contains('is-streaming-canvas')
      && existing.dataset.codeKind === next.node.dataset.codeKind
      && existing.dataset.codeLang === next.node.dataset.codeLang
      && (existing.querySelector('.md-code-title')?.textContent ?? '') === (next.node.querySelector('.md-code-title')?.textContent ?? '')) {
    const nextCode = codeBlockTextStore.get(next.node);
    const existingPre = existing.querySelector('pre');
    if (nextCode == null || !existingPre) return false;
    const prevScrollLeft = existingPre.scrollLeft;
    const prevScrollTop = existingPre.scrollTop;
    codeBlockTextStore.set(existing, nextCode);
    const linesEl = existing.querySelector('.md-code-lines');
    if (linesEl) linesEl.textContent = codeLineCountLabel(nextCode);
    const streamMetaEl = existing.querySelector('.md-sandbox-streaming-meta');
    if (streamMetaEl) streamMetaEl.textContent = streamingCanvasLineLabel(nextCode);
    const language = existing.dataset.codeLang || '';
    if (outputKind(language, nextCode) === 'diff') {
      populateDiffPre(existingPre, nextCode);
      if (prevScrollLeft > 0) existingPre.scrollLeft = prevScrollLeft;
      if (prevScrollTop > 0) existingPre.scrollTop = prevScrollTop;
      return true;
    }
    const existingCodeEl = existingPre.querySelector('code');
    if (!existingCodeEl) return false;
    const nextCodeEl = next.node.querySelector('pre > code');
    // parseBlocks 已对 next.node 完成语法高亮，直接迁移其子节点即可，避免单帧内跑两遍词法高亮。
    if (nextCodeEl) existingCodeEl.replaceChildren(...Array.from(nextCodeEl.childNodes));
    else populateCodeElement(existingCodeEl, nextCode, language);
    if (prevScrollLeft > 0) existingPre.scrollLeft = prevScrollLeft;
    if (prevScrollTop > 0) existingPre.scrollTop = prevScrollTop;
    return true;
  }
  // 2. 普通段落：纯文本增长直接改 Text.data（用户划选不会断开），含行内格式则保留 <p> 节点本身替换子节点
  if (existing.tagName === 'P' && next.node.tagName === 'P') {
    if (existing.className !== next.node.className) {
      existing.className = next.node.className;
    }
    if (existing.childNodes.length === 1 && existing.firstChild?.nodeType === Node.TEXT_NODE
        && next.node.childNodes.length === 1 && next.node.firstChild?.nodeType === Node.TEXT_NODE) {
      const nextText = next.node.firstChild.nodeValue ?? '';
      if (existing.firstChild.nodeValue !== nextText) {
        existing.firstChild.nodeValue = nextText;
      }
      return true;
    }
    existing.replaceChildren(...Array.from(next.node.childNodes));
    return true;
  }
  // 3. 有序/无序列表：保留前缀未变的 <li> 节点，只更新变更项与新增项
  if ((existing.tagName === 'UL' || existing.tagName === 'OL') && existing.tagName === next.node.tagName
      && existing.getAttribute('start') === next.node.getAttribute('start')) {
    const nextItems = Array.from(next.node.children);
    while (existing.children.length > nextItems.length) {
      existing.lastElementChild?.remove();
    }
    for (let index = 0; index < nextItems.length; index += 1) {
      const nextItem = nextItems[index];
      const currentItem = existing.children[index];
      if (!currentItem) {
        existing.append(nextItem);
      } else if (currentItem.innerHTML !== nextItem.innerHTML || currentItem.className !== nextItem.className) {
        currentItem.className = nextItem.className;
        currentItem.replaceChildren(...Array.from(nextItem.childNodes));
      }
    }
    return true;
  }
  return false;
}

export { renderMarkdown, markdownBlocks, markdownBlockRecords, patchMarkdownBlock };
export type { MarkdownRenderOptions };
