import { indentLess, indentMore, indentSelection, insertNewlineAndIndent } from '@codemirror/commands';
import { getIndentUnit, getIndentation, indentUnit, syntaxTree } from '@codemirror/language';
import { EditorSelection, EditorState, Prec, type Extension, type Text } from '@codemirror/state';
import { EditorView, keymap } from '@codemirror/view';
import { isMacPlatform } from '../../lib/ide/ide-keymap.js';
import { isImeComposing } from '../../lib/ime-guard.js';

export interface IndentSpec {
  kind: 'spaces' | 'tabs';
  size: 2 | 4;
}

export const DEFAULT_INDENT_SPEC: IndentSpec = { kind: 'spaces', size: 2 };

const MAX_DETECT_NON_EMPTY_LINES = 400;
const BLOCK_SCAN_LIMIT = 150;
const FOUR_SPACE_LANGS = new Set([
  'java', 'kotlin', 'python', 'rust', 'csharp', 'php', 'cpp', 'c', 'swift', 'sql', 'scala', 'groovy'
]);
const FOUR_SPACE_EXTS = new Set([
  'java', 'kt', 'kts', 'py', 'pyi', 'rs', 'cs', 'php', 'c', 'h', 'cc', 'cpp', 'cxx', 'hpp', 'hh',
  'swift', 'sql', 'scala', 'groovy', 'gradle'
]);
const BRACKET_PAIRS: Record<string, string> = { '{': '}', '[': ']', '(': ')' };

export function indentUnitString(spec: IndentSpec): string {
  return spec.kind === 'tabs' ? '\t' : ' '.repeat(spec.size);
}

export function formatIndentLabel(spec: IndentSpec): string {
  return spec.kind === 'tabs' ? `Tab: ${spec.size}` : `${spec.size} 空格`;
}

export function cycleIndentSpec(spec: IndentSpec): IndentSpec {
  if (spec.kind === 'spaces' && spec.size === 4) return { kind: 'spaces', size: 2 };
  if (spec.kind === 'spaces' && spec.size === 2) return { kind: 'tabs', size: 4 };
  return { kind: 'spaces', size: 4 };
}

export function measureIndentColumns(text: string, tabSize: number): number {
  const step = Math.max(1, tabSize || 4);
  let col = 0;
  for (let i = 0; i < text.length; i += 1) {
    if (text[i] === '\t') col += step - (col % step);
    else col += 1;
  }
  return col;
}

export function getDefaultIndentForLanguage(langId: string | null | undefined, filePath?: string): IndentSpec {
  const lang = String(langId || '').trim().toLowerCase();
  const base = String(filePath || '').trim().toLowerCase().split(/[\\/]/).pop() || '';
  if (lang === 'go' || base === 'makefile' || base === 'gnumakefile' || base.endsWith('.mk')) {
    return { kind: 'tabs', size: 4 };
  }
  if (FOUR_SPACE_LANGS.has(lang)) return { kind: 'spaces', size: 4 };
  const dot = base.lastIndexOf('.');
  if (dot >= 0 && FOUR_SPACE_EXTS.has(base.slice(dot + 1))) return { kind: 'spaces', size: 4 };
  return { kind: 'spaces', size: 2 };
}

/**
 * 自动识别文件真实缩进（跳过 Javadoc / 块注释 ` * ` 续行避免 +1 偏移误判），
 * 空文件或无缩进行时按语言/文件名兜底。
 */
export function detectFileIndent(
  content: string,
  langId: string | null | undefined,
  filePath?: string
): IndentSpec {
  const fallback = getDefaultIndentForLanguage(langId, filePath);
  if (!content) return fallback;
  const lang = String(langId || '').trim().toLowerCase();
  const lines = content.split(/\r?\n/);

  let scanned = 0;
  let tabLines = 0;
  let spaceLines = 0;
  let delta2 = 0;
  let delta4 = 0;
  let absOdd2 = 0;
  let absMod4 = 0;
  let prevSpaceIndent = 0;

  for (let i = 0; i < lines.length && scanned < MAX_DETECT_NON_EMPTY_LINES; i += 1) {
    const line = lines[i];
    if (!line || /^[\t ]+$/.test(line)) continue;
    scanned += 1;

    // 跳过块注释 / Javadoc 续行（如 ` * ...` / ` */`），避免 +1 空格偏移干扰缩进投票
    if (lang !== 'markdown' && /^[\t ]*\*(?:\/|[\t ]|$)/.test(line)) continue;

    if (line[0] === '\t') {
      tabLines += 1;
      continue;
    }

    let spaces = 0;
    while (spaces < line.length && line[spaces] === ' ') spaces += 1;
    if (spaces === 0) {
      prevSpaceIndent = 0;
      continue;
    }
    if (spaces < line.length && line[spaces] === '\t') {
      tabLines += 1;
      continue;
    }

    spaceLines += 1;
    const delta = spaces - prevSpaceIndent;
    if (delta === 2) delta2 += 1;
    else if (delta === 4) delta4 += 1;

    if (spaces % 4 === 0) absMod4 += 1;
    else if (spaces % 4 === 2) absOdd2 += 1;
    prevSpaceIndent = spaces;
  }

  if (tabLines === 0 && spaceLines === 0) return fallback;
  if (tabLines > spaceLines) return { kind: 'tabs', size: 4 };
  if (tabLines === spaceLines && fallback.kind === 'tabs') return fallback;

  if (absMod4 === 0 && absOdd2 === 0 && delta4 === 0 && delta2 === 0) return fallback;

  const totalDelta = delta4 + delta2;
  if (totalDelta > 0) {
    if (delta4 > 0 && delta2 === 0 && absOdd2 === 0) return { kind: 'spaces', size: 4 };
    if (delta2 > 0 && delta4 === 0) return { kind: 'spaces', size: 2 };
    if (delta4 >= delta2 * 2 && absMod4 >= absOdd2 * 4) return { kind: 'spaces', size: 4 };
    if (delta2 >= delta4) return { kind: 'spaces', size: 2 };
    return absOdd2 <= absMod4 * 0.15 ? { kind: 'spaces', size: 4 } : { kind: 'spaces', size: 2 };
  }

  if (absMod4 > 0 && absOdd2 <= absMod4 * 0.15) return { kind: 'spaces', size: 4 };
  if (absOdd2 > 0) return { kind: 'spaces', size: 2 };
  return fallback;
}

export function createIndentSpecExtension(spec: IndentSpec): Extension {
  return [
    indentUnit.of(indentUnitString(spec)),
    EditorState.tabSize.of(spec.size)
  ];
}

function hasFollowingBlockCommentClose(doc: Text, lineNumber: number): boolean {
  const maxLine = Math.min(doc.lines, lineNumber + 40);
  for (let ln = lineNumber + 1; ln <= maxLine; ln += 1) {
    const text = doc.line(ln).text;
    if (!text.trim()) continue;
    const openIdx = text.indexOf('/*');
    const closeIdx = text.indexOf('*/');
    if (openIdx >= 0 && (closeIdx < 0 || openIdx < closeIdx)) return false;
    if (closeIdx >= 0) return true;
    if (!/^[\t ]*\*/.test(text)) return false;
  }
  return false;
}

function findBlockCommentOpenIndent(doc: Text, lineNumber: number, fallbackLead: string): string {
  const minLine = Math.max(1, lineNumber - BLOCK_SCAN_LIMIT);
  for (let ln = lineNumber - 1; ln >= minLine; ln -= 1) {
    const text = doc.line(ln).text;
    const openMatch = /^([\t ]*)\/\*/.exec(text);
    if (openMatch && !text.slice(openMatch[0].length).includes('*/')) return openMatch[1];
    if (text.includes('*/')) break;
  }
  return fallbackLead.endsWith(' ') ? fallbackLead.slice(0, -1) : fallbackLead;
}

function isBlockCommentContinuationContext(
  state: EditorState,
  lineNumber: number,
  pos: number,
  starLead: string
): boolean {
  const nodeName = syntaxTree(state).resolveInner(pos, -1).name;
  if (/Comment/i.test(nodeName)) return true;
  const minLine = Math.max(1, lineNumber - BLOCK_SCAN_LIMIT);
  let seenNonEmpty = false;
  for (let ln = lineNumber - 1; ln >= minLine; ln -= 1) {
    const text = state.doc.line(ln).text;
    if (!text.trim()) continue;
    seenNonEmpty = true;
    const openIdx = text.lastIndexOf('/*');
    const closeIdx = text.lastIndexOf('*/');
    if (openIdx >= 0 && openIdx > closeIdx) return true;
    if (closeIdx >= 0) return false;
    if (!/^[\t ]*\*(?:[\t ]|$)/.test(text)) return false;
  }
  return !seenNonEmpty && starLead.length > 0;
}

function isPositionInStringOrComment(state: EditorState, pos: number): boolean {
  const leftName = syntaxTree(state).resolveInner(pos, -1).name;
  const rightName = syntaxTree(state).resolveInner(pos, 1).name;
  return /String|Template|Comment/i.test(leftName) && /String|Template|Comment/i.test(rightName);
}

function dispatchInsertAt(
  view: EditorView,
  from: number,
  to: number,
  insert: string,
  cursorPos: number
): boolean {
  view.dispatch({
    changes: { from, to, insert },
    selection: EditorSelection.cursor(cursorPos),
    userEvent: 'input',
    scrollIntoView: true
  });
  return true;
}

// IDEA 级智能回车：
// 1) Javadoc `/**` 完整三行展开（兼容后方已有闭合符）；
// 2) 块注释 / Javadoc 续行 ` * ` 与闭合后精确对齐回开注释列；
// 3) `//` 行注释对齐保护，防止 Lezer 回退成 2 空格；
// 4) `{|}` / `[|]` / `(|)` 三行展开（兼容 Lezer 与 StreamLanguage/纯文本）；
// 5) 其余情况委托 CodeMirror `insertNewlineAndIndent`（遵循文件真实 `indentUnit`）。
export function smartInsertNewlineAndIndent(view: EditorView): boolean {
  if (view.composing || view.state.readOnly) return false;
  const { state } = view;
  if (state.selection.ranges.length !== 1) return insertNewlineAndIndent(view);
  const range = state.selection.main;
  const line = state.doc.lineAt(range.from);
  const endLine = state.doc.lineAt(range.to);
  if (line.number !== endLine.number) return insertNewlineAndIndent(view);

  const before = line.text.slice(0, range.from - line.from);
  const after = line.text.slice(range.to - line.from);
  const lead = (/^[\t ]*/.exec(line.text) ?? [''])[0];
  const unit = state.facet(indentUnit) || '  ';
  const afterTrimmed = after.trimStart();
  const afterTrimLen = after.length - afterTrimmed.length;

  // 1. Javadoc 完整块展开：`/**|` 或 `/** | */`
  const docOpen = /^([\t ]*)\/\*\*[\t ]*$/.exec(before);
  if (docOpen) {
    const baseIndent = docOpen[1];
    const closeAfter = /^[\t ]*\*\/([\t ]*)$/.exec(after);
    if (closeAfter) {
      const replaceFrom = line.from + baseIndent.length + 3;
      const insert = `\n${baseIndent} * \n${baseIndent} */${closeAfter[1]}`;
      return dispatchInsertAt(view, replaceFrom, line.to, insert, replaceFrom + 1 + baseIndent.length + 3);
    }
    if (/^[\t ]*$/.test(after)) {
      if (hasFollowingBlockCommentClose(state.doc, line.number)) {
        const insert = `\n${baseIndent} * `;
        return dispatchInsertAt(view, range.from, range.to + afterTrimLen, insert, range.from + insert.length);
      }
      const replaceFrom = line.from + baseIndent.length + 3;
      const insert = `\n${baseIndent} * \n${baseIndent} */`;
      return dispatchInsertAt(view, replaceFrom, line.to, insert, replaceFrom + 1 + baseIndent.length + 3);
    }
  }

  // 2a. 块注释闭合行 ` */|` 或 ` * text */|`：去掉 +1 空格偏移对齐回开注释列
  if (/^([\t ]*)\*\/[\t ]*$/.test(before) || /^([\t ]*)\*(?:[^*]|\*(?!\/))*\*\/[\t ]*$/.test(before)) {
    const targetIndent = findBlockCommentOpenIndent(state.doc, line.number, lead);
    const insert = `\n${targetIndent}`;
    return dispatchInsertAt(view, range.from, range.to + afterTrimLen, insert, range.from + insert.length);
  }

  // 2b. 未闭合块注释首行 `/* ...|`
  const blockOpen = /^([\t ]*)\/\*/.exec(before);
  if (blockOpen && !before.slice(blockOpen[0].length).includes('*/')) {
    const baseIndent = blockOpen[1];
    const closeAfter = /^[\t ]*\*\/([\t ]*)$/.exec(after);
    if (closeAfter && before.trimEnd() === `${baseIndent}/*`) {
      const replaceFrom = line.from + baseIndent.length + 2;
      const insert = `\n${baseIndent} * \n${baseIndent} */${closeAfter[1]}`;
      return dispatchInsertAt(view, replaceFrom, line.to, insert, replaceFrom + 1 + baseIndent.length + 3);
    }
    const insert = `\n${baseIndent} * `;
    return dispatchInsertAt(view, range.from, range.to + afterTrimLen, insert, range.from + insert.length);
  }

  // 2c. 块注释 / Javadoc 续行 ` * ...|`
  const starCont = /^([\t ]*)\*(?:[\t ]|$)/.exec(before);
  if (starCont && !before.includes('*/') && isBlockCommentContinuationContext(state, line.number, range.from, starCont[1])) {
    const insert = `\n${starCont[1]}* `;
    return dispatchInsertAt(view, range.from, range.to + afterTrimLen, insert, range.from + insert.length);
  }

  // 3. 行注释 `//` 对齐保护
  if (/^[\t ]*\/\//.test(before)) {
    const isClosingBlock = /^[}\])]/.test(afterTrimmed);
    const leadCols = measureIndentColumns(lead, state.tabSize);
    const computed = getIndentation(state, range.from);
    if (!isClosingBlock && (computed == null || computed < leadCols)) {
      const insert = `\n${lead}`;
      return dispatchInsertAt(view, range.from, range.to + afterTrimLen, insert, range.from + insert.length);
    }
  }

  // 4. 括号对 `{|}` / `[|]` / `(|)` 三行展开，及无 Lezer 缩进时的开括号行自动缩进
  const beforeTrimRight = before.replace(/[\t ]+$/, '');
  const prevChar = beforeTrimRight.slice(-1);
  const nextChar = afterTrimmed.slice(0, 1);
  if (BRACKET_PAIRS[prevChar] && !isPositionInStringOrComment(state, range.from)) {
    if (BRACKET_PAIRS[prevChar] === nextChar) {
      const replaceFrom = line.from + beforeTrimRight.length;
      const innerIndent = `${lead}${unit}`;
      const insert = `\n${innerIndent}\n${lead}`;
      return dispatchInsertAt(view, replaceFrom, range.to + afterTrimLen, insert, replaceFrom + 1 + innerIndent.length);
    }
    if (getIndentation(state, range.from) == null) {
      const insert = `\n${lead}${unit}`;
      return dispatchInsertAt(view, range.from, range.to + afterTrimLen, insert, range.from + insert.length);
    }
  }

  // 5. 常规回车委托 CodeMirror 原生缩进（遵循文件真实 indentUnit）
  return insertNewlineAndIndent(view);
}

/**
 * 智能 Tab：
 * - 非空/多行选区，或光标位于行首前导空白区 → 整行按 indentUnit 缩进（indentMore）；
 * - 光标位于行内非空白字符之后 → 插入 1 个 `\t`（tabs）或补齐到下一个制表位空格数（spaces）。
 */
export function smartIndentTab(view: EditorView): boolean {
  if (view.composing || view.state.readOnly) return false;
  const { state } = view;
  const { ranges } = state.selection;
  const hasSelection = ranges.some((r) => !r.empty);
  if (hasSelection) return indentMore(view);

  const allInLeadingWhitespace = ranges.every((r) => {
    const line = state.doc.lineAt(r.head);
    return /^[\t ]*$/.test(line.text.slice(0, r.head - line.from));
  });
  if (allInLeadingWhitespace) return indentMore(view);

  const unit = state.facet(indentUnit);
  const useTabs = unit === '\t';
  const step = Math.max(1, getIndentUnit(state));
  const tr = state.changeByRange((range) => {
    const line = state.doc.lineAt(range.from);
    const before = line.text.slice(0, range.from - line.from);
    let insert = '\t';
    if (!useTabs) {
      const col = measureIndentColumns(before, state.tabSize);
      insert = ' '.repeat(step - (col % step));
    }
    return {
      changes: { from: range.from, to: range.to, insert },
      range: EditorSelection.cursor(range.from + insert.length)
    };
  });
  view.dispatch({ ...tr, userEvent: 'input', scrollIntoView: true });
  return true;
}

/** 自动缩进当前行或选中代码块（IDEA Mod+Alt+I）。 */
export function autoIndentSelection(view: EditorView): boolean {
  if (view.composing || view.state.readOnly) return false;
  return indentSelection(view);
}

/** 注册智能回车、智能 Tab/Shift-Tab 与 Mod+Alt+I 自动缩进（含物理键码 KeyI 与 IME/repeat/AltGraph 守卫）。 */
export function createSmartIndentExtension(): Extension {
  return [
    Prec.high(keymap.of([
      { key: 'Enter', run: smartInsertNewlineAndIndent },
      { key: 'Tab', run: smartIndentTab, shift: indentLess },
      { key: 'Mod-Alt-i', run: autoIndentSelection }
    ])),
    EditorView.domEventHandlers({
      keydown(event, view) {
        if (isImeComposing(event) || event.repeat || event.getModifierState?.('AltGraph')) return false;
        const mac = isMacPlatform();
        const mod = mac ? (event.metaKey && !event.ctrlKey) : (event.ctrlKey && !event.metaKey);
        if (mod && event.altKey && !event.shiftKey && event.code === 'KeyI') {
          if (view.state.readOnly) return false;
          event.preventDefault();
          return autoIndentSelection(view);
        }
        return false;
      }
    })
  ];
}
