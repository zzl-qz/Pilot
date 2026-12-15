import type { Extension, Text } from '@codemirror/state';
import { EditorView, hoverTooltip, keymap } from '@codemirror/view';

interface LspHoverResult {
  available: boolean;
  engine: string;
  language: string;
  contents: string;
  range?: { startLine: number; startColumn: number; endLine: number; endColumn: number };
}

interface LspTextEdit {
  startLine: number;
  startColumn: number;
  endLine: number;
  endColumn: number;
  newText: string;
}

export interface LspCodeActionItem {
  title: string;
  kind: string;
  isPreferred: boolean;
  edits: LspTextEdit[];
}

export interface LspQuickFixPayload {
  line: number;
  column: number;
  anchor: { top: number; left: number };
  actions: LspCodeActionItem[];
}

export interface IdeLspExtensionHandlers {
  fetchHover: (line: number, column: number) => Promise<LspHoverResult | null>;
  onQuickFix?: (
    line: number,
    column: number,
    anchor: { top: number; left: number },
    range?: { endLine: number; endColumn: number }
  ) => void;
}

/** 将 LSP 的 1-based 行列范围批量转为 CodeMirror 变更事务（按倒序安全应用，避免偏移错位）。 */
export function buildCodeMirrorChangesFromLspEdits(
  doc: Pick<Text, 'lines' | 'line' | 'length'>,
  edits: readonly LspTextEdit[]
): Array<{ from: number; to: number; insert: string }> {
  if (doc.lines === 0 || edits.length === 0) return [];
  const toOffset = (line1: number, col1: number): number => {
    const clampedLine = Math.min(doc.lines, Math.max(1, Math.trunc(line1 || 1)));
    const info = doc.line(clampedLine);
    const colOffset = Math.max(0, Math.trunc((col1 || 1) - 1));
    return Math.min(info.to, info.from + colOffset);
  };
  const mapped = edits.map((edit) => {
    const from = toOffset(edit.startLine, edit.startColumn);
    const to = Math.max(from, toOffset(edit.endLine, edit.endColumn));
    return { from, to, insert: edit.newText ?? '' };
  });
  return mapped.sort((a, b) => (a.from !== b.from ? a.from - b.from : a.to - b.to));
}

/** 从 LSP Hover 返回文本提取简洁结构化的代码块与说明段落（零 HTML 注入风险）。 */
export function parseHoverBlocks(raw: string): Array<{ kind: 'code' | 'text'; content: string }> {
  const clean = (raw || '').replace(/\r\n/g, '\n').trim();
  if (!clean) return [];
  const blocks: Array<{ kind: 'code' | 'text'; content: string }> = [];
  const fenceRe = /```[A-Za-z0-9_+-]*\n([\s\S]*?)```/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = fenceRe.exec(clean)) !== null) {
    const before = clean.slice(lastIndex, match.index).trim();
    if (before) blocks.push({ kind: 'text', content: before });
    const code = match[1].trim();
    if (code) blocks.push({ kind: 'code', content: code });
    lastIndex = fenceRe.lastIndex;
  }
  const tail = clean.slice(lastIndex).trim();
  if (tail) blocks.push({ kind: 'text', content: tail });
  return blocks;
}

/** 创建 CodeMirror 6 真 LSP 悬停提示与 Alt+Enter（JetBrains IDEA 经典快速修复/自动导包）快捷键扩展。 */
export function createIdeLspExtension(handlers?: IdeLspExtensionHandlers): Extension {
  if (!handlers) return [];

  const hoverExt = hoverTooltip(async (view, pos) => {
    const lineInfo = view.state.doc.lineAt(pos);
    const col = pos - lineInfo.from + 1;
    const ch = lineInfo.text[col - 1] ?? lineInfo.text[col - 2] ?? '';
    if (!/[A-Za-z0-9_$]/.test(ch)) return null;
    try {
      const result = await handlers.fetchHover(lineInfo.number, col);
      if (!result || !result.available || !result.contents.trim()) return null;
      const blocks = parseHoverBlocks(result.contents);
      if (blocks.length === 0) return null;
      return {
        pos,
        above: true,
        create() {
          const dom = document.createElement('div');
          dom.className = 'ide-lsp-hover';
          const badge = document.createElement('div');
          badge.className = 'ide-lsp-hover-badge';
          badge.textContent = result.engine === 'lsp' ? `LSP · ${result.language || 'type'}` : '符号信息';
          dom.appendChild(badge);
          for (const block of blocks) {
            const el = document.createElement(block.kind === 'code' ? 'pre' : 'div');
            el.className = block.kind === 'code' ? 'ide-lsp-hover-code' : 'ide-lsp-hover-text';
            el.textContent = block.content;
            dom.appendChild(el);
          }
          return { dom };
        }
      };
    } catch {
      return null;
    }
  }, { hoverTime: 360 });

  const triggerQuickFix = (view: EditorView): boolean => {
    if (!handlers.onQuickFix || view.composing) return false;
    const sel = view.state.selection.main;
    const fromInfo = view.state.doc.lineAt(sel.from);
    const toInfo = view.state.doc.lineAt(sel.to);
    const col = sel.from - fromInfo.from + 1;
    const endCol = sel.to - toInfo.from + 1;
    const coords = view.coordsAtPos(sel.head);
    const hostRect = view.dom.getBoundingClientRect();
    const top = coords ? Math.max(8, Math.min(coords.bottom - hostRect.top + 4, Math.max(8, hostRect.height - 160))) : 32;
    const left = coords ? Math.max(8, Math.min(coords.left - hostRect.left, Math.max(8, hostRect.width - 280))) : 48;
    const range = sel.from !== sel.to ? { endLine: toInfo.number, endColumn: endCol } : undefined;
    handlers.onQuickFix(fromInfo.number, col, { top, left }, range);
    return true;
  };

  const quickFixKeys = keymap.of([
    { key: 'Mod-.', run: triggerQuickFix },
    { key: 'Alt-Enter', run: triggerQuickFix }
  ]);

  return [hoverExt, quickFixKeys];
}
