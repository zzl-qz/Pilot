import DOMPurify from 'dompurify';
import { useStore } from '../store.js';
import { isImeComposing } from './ime-guard.js';

const CONTROL_CHARS_RE = /[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]+/g;
const ANSI_OSC_RE = /\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/g;
const ANSI_CSI_RE = /\u001b\[[0-?]*[ -/]*[@-~]/g;
const MAX_QUOTE_LEN = 2000;
const MAX_IMAGE_BASE64_LEN = 8 * 1024 * 1024;
const BASE64_RE = /^[A-Za-z0-9+/]+=*$/;
const FORBID_HTML_TAGS = ['script', 'iframe', 'object', 'embed', 'form', 'base', 'meta', 'link', 'style'];
const FORBID_HTML_ATTRS = ['onerror', 'onload', 'onclick', 'onmouseover', 'onfocus', 'onblur', 'formaction'];

export type UnifiedAnnotation =
  | { kind: 'webpage'; url: string; title?: string; quote: string; selector?: string; paragraph?: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'pdf'; path: string; page: number; quote: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'html'; title: string; path?: string; quote: string; selector?: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'notebook'; path: string; cellIndex: number; cellType: 'code' | 'markdown' | 'raw'; quote: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'thread'; role?: 'user' | 'assistant'; sequence?: number | null; quote: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'code'; path: string; startLine?: number | null; endLine?: number | null; quote: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'diff'; path: string; line?: number | null; quote: string; comment?: string; mode: 'comment' | 'quote' }
  | { kind: 'artifact'; title: string; path?: string; quote: string; comment?: string; mode: 'comment' | 'quote' };

export interface SandboxUserActionEvent { action: string; label: string; payload: unknown }
export interface SandboxAnnotateEvent { quote: string; selector: string; comment: string; mode: 'comment' | 'quote' }

export interface NotebookOutput {
  kind: 'stream' | 'rich' | 'error';
  streamName?: 'stdout' | 'stderr';
  text?: string; html?: string; imageDataUri?: string;
  ename?: string; evalue?: string; traceback?: string;
}

export interface NotebookCell {
  index: number; cellType: 'code' | 'markdown' | 'raw';
  source: string; executionCount: number | null; outputs: NotebookOutput[];
}

export interface ParsedNotebook {
  ok: boolean; error?: string; nbformat: number;
  language: string; kernelName: string; cells: NotebookCell[];
}

/** 剔除控制字符（保留换行与制表符），用于跨边界批注文本。 */
export function stripControlChars(value: string): string {
  return String(value || '').replace(CONTROL_CHARS_RE, '');
}

/** 剥离终端 ANSI 颜色与 OSC 控制序列。 */
export function stripAnsi(value: string): string {
  return stripControlChars(String(value || '').replace(ANSI_OSC_RE, '').replace(ANSI_CSI_RE, ''));
}

/** 批注输入框回车提交守卫：排除 IME 组合态、Safari 刚结束组词的 80ms 窗口与 Shift/Alt 组合键。 */
export function isCommentEnterSubmit(
  event: { key?: string; shiftKey?: boolean; altKey?: boolean; isComposing?: boolean; keyCode?: number; nativeEvent?: { isComposing?: boolean; keyCode?: number } },
  composing: boolean,
  compositionEndedAt: number
): boolean {
  if (event.key !== 'Enter' || event.shiftKey || event.altKey) return false;
  if (composing || isImeComposing(event)) return false;
  return Date.now() - compositionEndedAt > 80;
}

/** 安全清洗 HTML：浏览器优先 DOMPurify，无 DOM 环境（SSR/单测）走严格标签与事件剥离兜底。 */
export function sanitizeRichHtml(rawHtml: string): string {
  const input = String(rawHtml || '');
  if (!input.trim()) return '';
  if (typeof DOMPurify?.sanitize === 'function') {
    return DOMPurify.sanitize(input, {
      USE_PROFILES: { html: true },
      FORBID_TAGS: FORBID_HTML_TAGS,
      FORBID_ATTR: FORBID_HTML_ATTRS
    });
  }
  return input
    .replace(/<(script|style|iframe|object|embed|svg|math|form)\b[^>]*>[\s\S]*?<\/\1\s*>/gi, '')
    .replace(/<(?:script|style|iframe|object|embed|svg|math|form|base|meta|link)\b[^>]*\/?>/gi, '')
    .replace(/\s+on[a-z]+\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    .replace(/\b(href|src|action|formaction)\s*=\s*(["'])\s*(?:javascript|vbscript|data:text\/html)[^"']*\2/gi, '$1="#"')
    .replace(/\b(href|src|action|formaction)\s*=\s*(?:javascript|vbscript|data:text\/html)[^\s>]*/gi, '$1="#"');
}

function cellTypeLabel(cellType: 'code' | 'markdown' | 'raw'): string {
  if (cellType === 'code') return '代码';
  if (cellType === 'markdown') return 'Markdown';
  return '原始';
}

function formatLineSpan(start?: number | null, end?: number | null): string {
  const s = typeof start === 'number' && Number.isFinite(start) && start > 0 ? Math.floor(start) : null;
  const e = typeof end === 'number' && Number.isFinite(end) && end > 0 ? Math.floor(end) : null;
  if (s != null && e != null) return s === e ? `L${s}` : `L${Math.min(s, e)}-L${Math.max(s, e)}`;
  if (s != null) return `L${s}`;
  return '';
}

function formatAnchorLine(item: UnifiedAnnotation): string {
  if (item.kind === 'webpage') {
    const title = stripControlChars(item.title || '').trim();
    const url = stripControlChars(item.url).trim();
    const head = title ? `${title} (${url})` : url;
    const selector = stripControlChars(item.selector || '').trim();
    const paragraph = stripControlChars(item.paragraph || '').trim();
    const extras = [selector ? `选择器 \`${selector}\`` : '', paragraph ? `段落：${paragraph}` : ''].filter(Boolean);
    return `网页正文：${head}${extras.length ? ` · ${extras.join(' · ')}` : ''}`;
  }
  if (item.kind === 'pdf') {
    const pageNo = Math.max(1, Math.floor(Number(item.page) || 1));
    return `PDF 文档：\`${stripControlChars(item.path).trim()}\` · PDF 第 ${pageNo} 页`;
  }
  if (item.kind === 'html') {
    const title = stripControlChars(item.title || '').trim() || 'HTML 产物';
    const path = stripControlChars(item.path || '').trim();
    const selector = stripControlChars(item.selector || '').trim();
    return `HTML 产物：${title}${path ? ` (\`${path}\`)` : ''}${selector ? ` · 选择器 \`${selector}\`` : ''}`;
  }
  if (item.kind === 'thread') {
    const who = item.role === 'user' ? '用户' : '助手';
    const seq = typeof item.sequence === 'number' && Number.isFinite(item.sequence) ? ` #${item.sequence}` : '';
    return `对话记录（${who}${seq}）`;
  }
  if (item.kind === 'code') {
    const path = stripControlChars(item.path || '').trim() || '当前文件';
    const span = formatLineSpan(item.startLine, item.endLine);
    return `工作区文件：\`${path}\`${span ? ` (${span})` : ''}`;
  }
  if (item.kind === 'diff') {
    const path = stripControlChars(item.path || '').trim() || '工作区变更';
    const lineNo = typeof item.line === 'number' && Number.isFinite(item.line) && item.line > 0 ? Math.floor(item.line) : null;
    return `代码变更 Diff：\`${path}\`${lineNo ? ` · 第 ${lineNo} 行` : ''}`;
  }
  if (item.kind === 'artifact') {
    const title = stripControlChars(item.title || '').trim() || '任务产物';
    const path = stripControlChars(item.path || '').trim();
    return `任务产物：${title}${path ? ` (\`${path}\`)` : ''}`;
  }
  const cellNo = Math.max(1, Math.floor(Number(item.cellIndex) || 0) + 1);
  return `Notebook：\`${stripControlChars(item.path).trim()}\` · Notebook 单元格 #${cellNo} (${cellTypeLabel(item.cellType)})`;
}

function cleanQuoteLines(raw: string): string[] {
  const clean = stripControlChars(raw).replace(/\r\n?/g, '\n').trim().slice(0, MAX_QUOTE_LEN);
  return clean ? clean.split('\n').map((line) => line.trimEnd()) : [];
}

/** 将单条统一锚点批注/引用格式化为中文 Markdown 片段。 */
export function formatUnifiedAnnotationPrompt(item: UnifiedAnnotation): string {
  const quoteLines = cleanQuoteLines(item.quote);
  const comment = stripControlChars(item.comment || '').replace(/\r\n?/g, '\n').trim();
  if (!quoteLines.length && !comment) return '';
  const modeTag = item.mode === 'comment' ? '批注' : '引用';
  const lines = [`> [${modeTag}] ${formatAnchorLine(item)}`];
  for (const line of quoteLines) lines.push(`> ${line}`);
  if (comment) lines.push(`批注意见：${comment}`);
  return lines.join('\n');
}

/** 将多条统一锚点批注/引用汇编为编号 Markdown 批次，单条时输出精简块。 */
export function formatUnifiedAnnotationsBatch(items: readonly UnifiedAnnotation[]): string {
  const valid = items.filter((item) => stripControlChars(item.quote).trim().length > 0 || stripControlChars(item.comment || '').trim().length > 0);
  if (!valid.length) return '';
  if (valid.length === 1) return formatUnifiedAnnotationPrompt(valid[0]);
  const sections = valid.map((item, idx) => {
    const modeTag = item.mode === 'comment' ? '批注' : '引用';
    const block = [`${idx + 1}. [${modeTag}] ${formatAnchorLine(item)}`];
    for (const line of cleanQuoteLines(item.quote)) block.push(`   > ${line}`);
    const comment = stripControlChars(item.comment || '').replace(/\r\n?/g, '\n').trim();
    if (comment) block.push(`   批注意见：${comment}`);
    return block.join('\n');
  });
  return `请结合以下 ${valid.length} 条正文锚点批注处理并回应：\n\n${sections.join('\n\n')}`;
}

/** 将批注追加到 Pilot 主输入框（或转交 onSendToChat），自动聚焦并提示。 */
export function sendUnifiedAnnotationToComposer(
  items: UnifiedAnnotation | readonly UnifiedAnnotation[],
  options?: { onSendToChat?: (prompt: string) => void; notice?: string; showNotice?: boolean }
): { sent: boolean; prompt: string; count: number } {
  const list = Array.isArray(items) ? items : [items];
  const prompt = formatUnifiedAnnotationsBatch(list);
  if (!prompt) return { sent: false, prompt: '', count: 0 };
  const state = useStore.getState();
  const count = list.length;
  const fallbackNotice = count === 1 ? '已将锚点内容填入输入框' : `已将 ${count} 条批注填入输入框`;
  if (options?.onSendToChat) {
    options.onSendToChat(prompt);
    if (options.showNotice !== false) state.showNotice(options.notice || fallbackNotice);
    return { sent: true, prompt, count };
  }
  const composer = state.composerApi;
  if (!composer) {
    state.showNotice('当前输入框不可用，请切换到对话视图后重试');
    return { sent: false, prompt: '', count: 0 };
  }
  const existing = typeof composer.getText === 'function' ? composer.getText() : '';
  if (!existing.includes(prompt)) composer.appendText(existing.trim() ? `\n\n${prompt}` : prompt);
  if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => composer.focus());
  else composer.focus();
  if (options?.showNotice !== false) state.showNotice(options?.notice || fallbackNotice);
  return { sent: true, prompt, count };
}

function joinSourceField(value: unknown): string {
  if (typeof value === 'string') return value;
  if (Array.isArray(value)) return value.map((item) => (typeof item === 'string' ? item : '')).join('');
  return '';
}

function toSafeImageDataUri(mime: 'image/png' | 'image/jpeg', raw: unknown): string | undefined {
  const joined = joinSourceField(raw).replace(/\s+/g, '');
  if (!joined || joined.length > MAX_IMAGE_BASE64_LEN || !BASE64_RE.test(joined)) return undefined;
  return `data:${mime};base64,${joined}`;
}

function parseNotebookOutput(raw: unknown): NotebookOutput | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const obj = raw as Record<string, unknown>;
  const type = String(obj.output_type || '');
  if (type === 'stream') {
    return { kind: 'stream', streamName: obj.name === 'stderr' ? 'stderr' : 'stdout', text: stripAnsi(joinSourceField(obj.text)) };
  }
  if (type === 'error' || type === 'pyerr') {
    const tb = Array.isArray(obj.traceback) ? obj.traceback.map((line) => stripAnsi(String(line))).join('\n') : '';
    return { kind: 'error', ename: stripAnsi(String(obj.ename || 'Error')), evalue: stripAnsi(String(obj.evalue || '')), traceback: tb };
  }
  if (type === 'execute_result' || type === 'display_data' || type === 'pyout') {
    const data = obj.data && typeof obj.data === 'object' && !Array.isArray(obj.data) ? (obj.data as Record<string, unknown>) : obj;
    const pngUri = toSafeImageDataUri('image/png', data['image/png'] ?? data.png);
    const jpegUri = pngUri ? undefined : toSafeImageDataUri('image/jpeg', data['image/jpeg'] ?? data.jpeg);
    const rawHtml = joinSourceField(data['text/html'] ?? data.html);
    const html = rawHtml.trim() ? sanitizeRichHtml(rawHtml) : undefined;
    const rawText = joinSourceField(data['text/plain'] ?? data.text);
    const text = rawText ? stripAnsi(rawText) : undefined;
    if (!pngUri && !jpegUri && !html && !text) return null;
    return { kind: 'rich', imageDataUri: pngUri || jpegUri, html, text };
  }
  return null;
}

/** 解析 Jupyter `.ipynb`（兼容 nbformat v3/v4），内置图像 Base64 校验、HTML 清洗与 ANSI 剥离。 */
export function parseNotebookJson(rawText: string): ParsedNotebook {
  const fail = (error: string): ParsedNotebook => ({ ok: false, error, nbformat: 0, language: 'python', kernelName: '', cells: [] });
  let parsed: unknown;
  try {
    parsed = JSON.parse(String(rawText || ''));
  } catch (err) {
    return fail(`Notebook JSON 解析失败：${err instanceof Error ? err.message : 'JSON 语法无效'}`);
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return fail('Notebook 根节点必须为 JSON 对象');
  const root = parsed as Record<string, unknown>;
  const nbformat = Number(root.nbformat) || 4;
  let rawCells: unknown[] | null = null;
  if (Array.isArray(root.cells)) {
    rawCells = root.cells;
  } else if (Array.isArray(root.worksheets)) {
    rawCells = root.worksheets.flatMap((ws) => {
      if (!ws || typeof ws !== 'object') return [];
      const list = (ws as Record<string, unknown>).cells;
      return Array.isArray(list) ? list : [];
    });
  }
  if (!rawCells) return fail('缺少有效的 Notebook cells 或 worksheets 字段');
  const metadata = (root.metadata && typeof root.metadata === 'object' ? root.metadata : {}) as Record<string, unknown>;
  const kernelspec = (metadata.kernelspec && typeof metadata.kernelspec === 'object' ? metadata.kernelspec : {}) as Record<string, unknown>;
  const langInfo = (metadata.language_info && typeof metadata.language_info === 'object' ? metadata.language_info : {}) as Record<string, unknown>;
  const language = stripControlChars(String(langInfo.name || kernelspec.language || 'python')).trim() || 'python';
  const kernelName = stripControlChars(String(kernelspec.display_name || kernelspec.name || '')).trim();
  const cells: NotebookCell[] = [];
  for (const item of rawCells) {
    if (!item || typeof item !== 'object' || Array.isArray(item)) continue;
    const rec = item as Record<string, unknown>;
    const rawType = String(rec.cell_type || 'raw');
    let cellType: 'code' | 'markdown' | 'raw' = 'raw';
    let source = joinSourceField(rec.source ?? rec.input);
    if (rawType === 'code') cellType = 'code';
    else if (rawType === 'markdown') cellType = 'markdown';
    else if (rawType === 'heading') {
      cellType = 'markdown';
      source = `${'#'.repeat(Math.min(6, Math.max(1, Number(rec.level) || 1)))} ${source}`;
    }
    const execRaw = rec.execution_count ?? rec.prompt_number;
    const executionCount = typeof execRaw === 'number' && Number.isFinite(execRaw) ? execRaw : null;
    const outputs = (Array.isArray(rec.outputs) ? rec.outputs : []).map(parseNotebookOutput).filter((out): out is NotebookOutput => out !== null);
    cells.push({ index: cells.length, cellType, source, executionCount, outputs });
  }
  return { ok: true, nbformat, language, kernelName, cells };
}
