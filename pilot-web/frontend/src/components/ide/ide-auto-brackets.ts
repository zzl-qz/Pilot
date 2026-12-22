import {
  copyLineDown, deleteLine, moveLineDown, moveLineUp, selectParentSyntax, toggleBlockComment, toggleComment
} from '@codemirror/commands';
import { foldAll, foldCode, unfoldAll, unfoldCode } from '@codemirror/language';
import { openSearchPanel, selectNextOccurrence } from '@codemirror/search';
import { EditorSelection, Prec, type ChangeSpec, type Extension, type SelectionRange } from '@codemirror/state';
import { EditorView, keymap, type KeyBinding } from '@codemirror/view';
import { isMacPlatform, type IdeKeymapScheme } from '../../lib/ide/ide-keymap.js';
import type { IdeEditorNavHandlers } from './codemirror-theme.js';

const OPEN_TO_CLOSE: Record<string, string> = {
  '(': ')',
  '[': ']',
  '{': '}',
  '"': '"',
  "'": "'",
  '`': '`'
};

const CLOSING_CHARS = new Set([')', ']', '}', '"', "'", '`']);
const QUOTE_CHARS = new Set(['"', "'", '`']);
const WORD_CHAR_RE = /[A-Za-z0-9_$]/;
const BRACKET_FOLLOW_OK_RE = /^[\s)\]},;.:?!'"`]*$/;

/** 判断光标前后文是否适合自动补全开括号或引号（零外部依赖，轻量贴近 IDEA 手感）。 */
export function shouldAutoClosePair(openChar: string, charBefore: string, charAfter: string): boolean {
  if (!OPEN_TO_CLOSE[openChar]) return false;
  if (QUOTE_CHARS.has(openChar)) {
    if (charBefore === '\\') return false;
    if (charBefore && (WORD_CHAR_RE.test(charBefore) || charBefore === openChar)) return false;
    if (charAfter && WORD_CHAR_RE.test(charAfter)) return false;
    return true;
  }
  if (charAfter && !BRACKET_FOLLOW_OK_RE.test(charAfter)) return false;
  return true;
}

/** 处理自动闭合括号/引号输入（支持选区包裹、闭合符自动越过、普通配对插入）。 */
export function handleAutoBracketInput(
  view: EditorView,
  from: number,
  to: number,
  text: string
): boolean {
  if (text.length !== 1 || view.state.readOnly) return false;
  const ch = text;
  const closeChar = OPEN_TO_CLOSE[ch];
  const isClosing = CLOSING_CHARS.has(ch);
  if (!closeChar && !isClosing) return false;

  const { state } = view;
  const ranges = state.selection.ranges;

  // 1. 有选中文本且输入开括号/引号：包裹所有选区（与 IDEA Surround With 行为一致）
  if (closeChar && ranges.some((r) => !r.empty)) {
    const changes: ChangeSpec[] = [];
    const nextRanges: SelectionRange[] = [];
    let delta = 0;
    for (const r of ranges) {
      if (r.empty) {
        changes.push({ from: r.from, to: r.to, insert: ch });
        const pos = r.from + delta + 1;
        nextRanges.push(EditorSelection.cursor(pos));
        delta += 1;
      } else {
        const selected = state.sliceDoc(r.from, r.to);
        changes.push({ from: r.from, to: r.to, insert: `${ch}${selected}${closeChar}` });
        const innerStart = r.from + delta + 1;
        const innerEnd = innerStart + selected.length;
        nextRanges.push(EditorSelection.range(innerStart, innerEnd));
        delta += 2;
      }
    }
    view.dispatch({
      changes,
      selection: EditorSelection.create(nextRanges, state.selection.mainIndex),
      userEvent: 'input.type'
    });
    return true;
  }

  // 仅单光标直接替换场景做越过/配对（多光标交由原生输入避免错位）
  if (ranges.length !== 1 || from !== to) return false;
  const nextChar = state.sliceDoc(from, Math.min(state.doc.length, from + 1));
  const prevChar = from > 0 ? state.sliceDoc(from - 1, from) : '';

  // 2. 输入闭合字符且紧随其后已是相同闭合字符：直接越过不重复插入
  if (isClosing && nextChar === ch && (!QUOTE_CHARS.has(ch) || prevChar !== '\\')) {
    view.dispatch({ selection: EditorSelection.cursor(from + 1), userEvent: 'input.type' });
    return true;
  }

  // 3. 输入开括号/引号：满足上下文守卫时自动成对插入并把光标置于中间
  if (closeChar && shouldAutoClosePair(ch, prevChar, nextChar)) {
    view.dispatch({
      changes: { from, to, insert: `${ch}${closeChar}` },
      selection: EditorSelection.cursor(from + 1),
      userEvent: 'input.type'
    });
    return true;
  }
  return false;
}

/** 空配对（() / [] / {} / "" / '' / ``）按 Backspace 时成对删除。 */
export function deleteEmptyBracketPair(view: EditorView): boolean {
  const { state } = view;
  if (state.readOnly || state.selection.ranges.length !== 1) return false;
  const range = state.selection.main;
  if (!range.empty || range.from <= 0 || range.from >= state.doc.length) return false;
  const prev = state.sliceDoc(range.from - 1, range.from);
  const next = state.sliceDoc(range.from, range.from + 1);
  if (OPEN_TO_CLOSE[prev] !== next) return false;
  view.dispatch({
    changes: { from: range.from - 1, to: range.from + 1, insert: '' },
    selection: EditorSelection.cursor(range.from - 1),
    userEvent: 'delete.backward'
  });
  return true;
}

/** 轻量 CodeMirror 6 自动闭合括号与引号扩展（零新增依赖）。 */
export function createAutoBracketsExtension(): Extension {
  return [
    EditorView.inputHandler.of((view, from, to, text) => handleAutoBracketInput(view, from, to, text)),
    Prec.high(keymap.of([{ key: 'Backspace', run: deleteEmptyBracketPair }]))
  ];
}

/**
 * IntelliJ IDEA 经典智能复制（Mod+D）：
 * - 存在非空选区时：就地紧随选区之后复制选中文本，并将选区移至新副本；
 * - 无选区时：复制当前整行到下一行（copyLineDown）。
 */
export function ideaDuplicateSelectionOrLine(view: EditorView): boolean {
  const { state } = view;
  if (state.readOnly) return false;
  const hasSelection = state.selection.ranges.some((r) => !r.empty);
  if (!hasSelection) return copyLineDown(view);

  const changes: ChangeSpec[] = [];
  const nextRanges: SelectionRange[] = [];
  let delta = 0;
  for (const r of state.selection.ranges) {
    if (r.empty) {
      const line = state.doc.lineAt(r.from);
      const insert = `\n${line.text}`;
      changes.push({ from: line.to, insert });
      delta += insert.length;
      nextRanges.push(EditorSelection.cursor(r.from + delta));
    } else {
      const text = state.sliceDoc(r.from, r.to);
      changes.push({ from: r.to, insert: text });
      const newFrom = r.to + delta;
      const newTo = newFrom + text.length;
      nextRanges.push(EditorSelection.range(newFrom, newTo));
      delta += text.length;
    }
  }
  view.dispatch({
    changes,
    selection: EditorSelection.create(nextRanges, state.selection.mainIndex),
    userEvent: 'input.paste'
  });
  return true;
}

/** 打开 CodeMirror 查找替换面板并自动聚焦替换输入框（IDEA Cmd+R / Ctrl+R）。 */
export function openReplacePanel(view: EditorView | null): boolean {
  if (!view) return false;
  openSearchPanel(view);
  const focusReplace = () => {
    const replaceInput = view.dom.querySelector<HTMLInputElement>('.cm-search input[name="replace"]');
    if (replaceInput) {
      replaceInput.focus();
      replaceInput.select();
    }
  };
  if (typeof requestAnimationFrame === 'function') requestAnimationFrame(focusReplace);
  else focusReplace();
  return true;
}

const selectionHistoryStack = new WeakMap<EditorView, { docLen: number; stack: EditorSelection[] }>();

/** 扩展选区（Alt+↑）：优先使用语法树 selectParentSyntax，无语法树或未变化时逐级扩至词→行→全文，并压入收缩栈。 */
export function expandSelection(view: EditorView): boolean {
  const before = view.state.selection;
  const beforeMain = before.main;
  const prevEntry = selectionHistoryStack.get(view);
  const stack = prevEntry && prevEntry.docLen === view.state.doc.length ? [...prevEntry.stack] : [];

  const syntaxExpanded = selectParentSyntax(view);
  const afterMain = view.state.selection.main;
  const grew = syntaxExpanded && (afterMain.from !== beforeMain.from || afterMain.to !== beforeMain.to);
  if (grew) {
    stack.push(before);
    selectionHistoryStack.set(view, { docLen: view.state.doc.length, stack: stack.slice(-24) });
    return true;
  }

  // 无语法树或已到节点边缘时的平滑回落：光标→当前标识符→整行→整篇文档
  const doc = view.state.doc;
  const line = doc.lineAt(beforeMain.head);
  let targetFrom = beforeMain.from;
  let targetTo = beforeMain.to;
  if (beforeMain.empty) {
    const offset = beforeMain.head - line.from;
    let s = offset;
    let e = offset;
    while (s > 0 && WORD_CHAR_RE.test(line.text[s - 1])) s -= 1;
    while (e < line.text.length && WORD_CHAR_RE.test(line.text[e])) e += 1;
    if (e > s) {
      targetFrom = line.from + s;
      targetTo = line.from + e;
    } else {
      targetFrom = line.from;
      targetTo = line.to;
    }
  } else if (beforeMain.from > line.from || beforeMain.to < line.to) {
    targetFrom = line.from;
    targetTo = line.to;
  } else if (beforeMain.from > 0 || beforeMain.to < doc.length) {
    targetFrom = 0;
    targetTo = doc.length;
  } else {
    return false;
  }

  stack.push(before);
  selectionHistoryStack.set(view, { docLen: doc.length, stack: stack.slice(-24) });
  view.dispatch({ selection: EditorSelection.range(targetFrom, targetTo), userEvent: 'select' });
  return true;
}

/** 收缩选区（Alt+↓）：按历史栈逐级还原上次扩展前的选区。 */
export function shrinkSelection(view: EditorView): boolean {
  const entry = selectionHistoryStack.get(view);
  if (!entry || entry.docLen !== view.state.doc.length || entry.stack.length === 0) return false;
  const prev = entry.stack.pop()!;
  view.dispatch({ selection: prev, userEvent: 'select' });
  return true;
}

/**
 * 构建完整跨平台编辑器快捷键表（JetBrains IDEA / VS Code × macOS / Windows / Linux）：
 * - JetBrains macOS：Mod+D 选区/整行复制、Mod+Backspace 删行、Ctrl+G 选下一匹配、Mod+R 替换、Mod+L 跳行
 * - JetBrains Win/Linux：Mod+D 选区/整行复制、Ctrl+Y 删行（保留 Ctrl+Backspace 删词）、Alt+J 选下一匹配、Mod+R 替换、Mod+G 跳行
 * - VS Code：Mod+D 选下一匹配、Mod+Shift+K 删行（保留 Ctrl+Y 重做）、Mod+H 替换、Ctrl+G 跳行
 */
export function buildIdeEditorKeyBindings(
  scheme: IdeKeymapScheme,
  navHandlers: IdeEditorNavHandlers,
  platform?: string
): KeyBinding[] {
  const mac = isMacPlatform(platform);
  const bindings: KeyBinding[] = [
    { key: 'Mod-s', run: () => { navHandlers.onSave(); return true; } },
    { key: 'Mod-d', run: scheme === 'vscode' ? selectNextOccurrence : ideaDuplicateSelectionOrLine },
    { key: 'Shift-Alt-ArrowUp', run: moveLineUp },
    { key: 'Shift-Alt-ArrowDown', run: moveLineDown },
    { key: 'Mod-/', run: toggleComment },
    { key: 'Mod-Shift-/', run: toggleBlockComment },
    { key: 'Mod--', run: foldCode },
    { key: 'Mod-=', run: unfoldCode },
    { key: 'Mod-Shift--', run: foldAll },
    { key: 'Mod-Shift-=', run: unfoldAll },
    { key: 'Mod-f', run: openSearchPanel },
    { key: 'Mod-h', run: openReplacePanel },
    { key: 'Mod-Alt-f', run: openReplacePanel },
    { key: 'Mod-Shift-f', run: (v) => { if (!navHandlers.onFindInFiles) return false; navHandlers.onFindInFiles(v); return true; } },
    { key: 'Alt-w', run: () => { if (!navHandlers.onCloseTab) return false; navHandlers.onCloseTab(); return true; } },
    { key: scheme === 'vscode' ? 'F12' : 'Mod-b', run: (v) => { navHandlers.onDefinition(v); return true; } },
    { key: scheme === 'vscode' ? 'Shift-F12' : 'Alt-F7', run: (v) => { navHandlers.onReferences(v); return true; } },
    { key: scheme === 'vscode' ? 'F9' : 'Mod-F8', run: (v) => { navHandlers.onToggleBp(v); return true; } },
    { key: 'Mod-Shift-o', run: () => { navHandlers.onOutline(); return true; } },
    { key: 'Mod-F12', run: () => { navHandlers.onOutline(); return true; } }
  ];

  if (scheme === 'jetbrains') {
    bindings.push({ key: 'Alt-ArrowUp', run: expandSelection });
    bindings.push({ key: 'Alt-ArrowDown', run: shrinkSelection });
    bindings.push({ key: mac ? 'Mod-Backspace' : 'Ctrl-y', run: deleteLine });
    bindings.push({ key: 'Mod-r', run: openReplacePanel });
    bindings.push({ key: 'Mod-e', run: () => { navHandlers.onRecent(); return true; } });
    if (mac) {
      bindings.push({ key: 'Mod-l', run: () => { if (!navHandlers.onGoToLine) return false; navHandlers.onGoToLine(); return true; } });
      bindings.push({ key: 'Ctrl-g', run: selectNextOccurrence });
    } else {
      bindings.push({ key: 'Mod-g', run: () => { if (!navHandlers.onGoToLine) return false; navHandlers.onGoToLine(); return true; } });
      bindings.push({ key: 'Alt-j', run: selectNextOccurrence });
    }
  } else {
    bindings.push({ key: 'Mod-Shift-k', run: deleteLine });
    bindings.push({ key: 'Ctrl-g', run: () => { if (!navHandlers.onGoToLine) return false; navHandlers.onGoToLine(); return true; } });
  }
  return bindings;
}

/** Windows/Linux JetBrains 键位下用物理键位 code=KeyJ 兜底 Alt+J 选择下一匹配项，防布局符号冲突。 */
export function createWinAltJSelectNextExtension(scheme: IdeKeymapScheme, platform?: string): Extension {
  if (scheme !== 'jetbrains' || isMacPlatform(platform)) return [];
  return EditorView.domEventHandlers({
    keydown(event, view) {
      if (event.isComposing || event.keyCode === 229 || event.repeat || event.getModifierState?.('AltGraph')) return false;
      if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey && event.code === 'KeyJ') {
        event.preventDefault();
        return selectNextOccurrence(view);
      }
      return false;
    }
  });
}
