import { RangeSetBuilder, StateEffect, StateField, type Extension } from '@codemirror/state';
import { Decoration, EditorView, WidgetType, keymap, type DecorationSet } from '@codemirror/view';

export interface InlineDiffHunk {
  id: string;
  baseStart: number;
  baseEnd: number;
  currStart: number;
  currEnd: number;
  removedLines: string[];
  addedLines: string[];
}

interface InlineHunkReviewState {
  baseContent: string;
  hunks: InlineDiffHunk[];
}

export interface InlineHunkReviewHandlers {
  onAccept: (hunk: InlineDiffHunk) => void;
  onReject: (hunk: InlineDiffHunk) => void;
}

const MAX_DIFF_CELLS = 450_000;

function splitLinesPreserve(text: string): string[] {
  if (!text) return [];
  return text.replace(/\r\n/g, '\n').split('\n');
}

/**
 * 计算基于最长公共子序列（带首尾公共前后缀快速剪枝）的行级改动块列表，
 * 用于在编辑器代码视图中原地呈现 Antigravity / Cursor 风格的逐块 Accept / Reject。
 */
export function computeInlineDiffHunks(baseText: string, currentText: string): InlineDiffHunk[] {
  const normBase = (baseText || '').replace(/\r\n/g, '\n');
  const normCurr = (currentText || '').replace(/\r\n/g, '\n');
  if (normBase === normCurr) return [];

  const a = splitLinesPreserve(normBase);
  const b = splitLinesPreserve(normCurr);

  // 先裁去完全相同的首尾公共行，将绝大多数编辑压到几十行内（亚毫秒级）
  let prefix = 0;
  const minLen = Math.min(a.length, b.length);
  while (prefix < minLen && a[prefix] === b[prefix]) prefix += 1;

  let suffix = 0;
  while (
    suffix < minLen - prefix
    && a[a.length - 1 - suffix] === b[b.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  const aMid = a.slice(prefix, a.length - suffix);
  const bMid = b.slice(prefix, b.length - suffix);
  const m = aMid.length;
  const n = bMid.length;

  if (m === 0 && n === 0) return [];

  // 超大重写文件直接退化为单个整块，确保编辑器 0 卡顿
  if (m * n > MAX_DIFF_CELLS) {
    return [{
      id: `hunk-${prefix}-${prefix + n}`,
      baseStart: prefix,
      baseEnd: prefix + m,
      currStart: prefix,
      currEnd: prefix + n,
      removedLines: aMid,
      addedLines: bMid
    }];
  }

  // LCS 动态规划表（Flat Int32Array，零 GC 抖动）
  const stride = n + 1;
  const dp = new Int32Array((m + 1) * stride);
  for (let i = m - 1; i >= 0; i -= 1) {
    const row = i * stride;
    const nextRow = (i + 1) * stride;
    for (let j = n - 1; j >= 0; j -= 1) {
      if (aMid[i] === bMid[j]) {
        dp[row + j] = dp[nextRow + j + 1] + 1;
      } else {
        const down = dp[nextRow + j];
        const right = dp[row + j + 1];
        dp[row + j] = down >= right ? down : right;
      }
    }
  }

  // 回溯出连续的改动块（相邻增删自动合并为一个 hunk）
  const hunks: InlineDiffHunk[] = [];
  let i = 0;
  let j = 0;
  while (i < m || j < n) {
    if (i < m && j < n && aMid[i] === bMid[j]) {
      i += 1;
      j += 1;
      continue;
    }
    const baseStart = prefix + i;
    const currStart = prefix + j;
    const removedLines: string[] = [];
    const addedLines: string[] = [];
    while (i < m || j < n) {
      if (i < m && j < n && aMid[i] === bMid[j]) break;
      if (i < m && (j === n || dp[(i + 1) * stride + j] >= dp[i * stride + j + 1])) {
        removedLines.push(aMid[i]);
        i += 1;
      } else if (j < n) {
        addedLines.push(bMid[j]);
        j += 1;
      }
    }
    hunks.push({
      id: `hunk-${baseStart}-${currStart}-${removedLines.length}-${addedLines.length}`,
      baseStart,
      baseEnd: prefix + i,
      currStart,
      currEnd: prefix + j,
      removedLines,
      addedLines
    });
  }
  return hunks;
}

/** 接受单个 Hunk：把该块写入基准版本 baseContent（当前文件内容不变，该块绿/红高亮随之消失）。 */
export function applyAcceptHunk(baseText: string, hunk: InlineDiffHunk): string {
  const eol = baseText.includes('\r\n') ? '\r\n' : '\n';
  const baseLines = splitLinesPreserve(baseText);
  const next = [
    ...baseLines.slice(0, hunk.baseStart),
    ...hunk.addedLines,
    ...baseLines.slice(hunk.baseEnd)
  ];
  return next.join(eol);
}

/** 撤销单个 Hunk：将当前文档对应区段恢复为 baseContent 原文。 */
export function applyRejectHunk(currentText: string, hunk: InlineDiffHunk): string {
  const eol = currentText.includes('\r\n') ? '\r\n' : '\n';
  const currLines = splitLinesPreserve(currentText);
  const next = [
    ...currLines.slice(0, hunk.currStart),
    ...hunk.removedLines,
    ...currLines.slice(hunk.currEnd)
  ];
  return next.join(eol);
}

/** 查找光标所在或最邻近的 Hunk，供快捷键 Alt+Y / Alt+N 操作。 */
export function findHunkAtLine(hunks: readonly InlineDiffHunk[], oneBasedLine: number): InlineDiffHunk | null {
  if (hunks.length === 0) return null;
  const zeroLine = Math.max(0, oneBasedLine - 1);
  for (const hunk of hunks) {
    const start = hunk.currStart;
    const end = Math.max(hunk.currStart, hunk.currEnd - 1);
    if (zeroLine >= start - 1 && zeroLine <= end + 1) return hunk;
  }
  return null;
}

/** 计算上一处或下一处 Hunk 的 1-based 目标行号（循环跳转）。 */
export function pickNeighborHunkLine(
  hunks: readonly InlineDiffHunk[],
  currentOneBasedLine: number,
  direction: 'next' | 'prev'
): number | null {
  if (hunks.length === 0) return null;
  const lines = hunks.map((h) => h.currStart + 1);
  if (direction === 'next') {
    const found = lines.find((ln) => ln > currentOneBasedLine);
    return found ?? lines[0];
  }
  for (let idx = lines.length - 1; idx >= 0; idx -= 1) {
    if (lines[idx] < currentOneBasedLine) return lines[idx];
  }
  return lines[lines.length - 1];
}

export const setInlineHunkReviewEffect = StateEffect.define<InlineHunkReviewState | null>();

const addedLineDeco = Decoration.line({ class: 'cm-ide-hunk-added' });

class InlineHunkActionWidget extends WidgetType {
  readonly hunk: InlineDiffHunk;
  readonly index: number;
  readonly total: number;
  readonly handlers: InlineHunkReviewHandlers;

  constructor(hunk: InlineDiffHunk, index: number, total: number, handlers: InlineHunkReviewHandlers) {
    super();
    this.hunk = hunk;
    this.index = index;
    this.total = total;
    this.handlers = handlers;
  }

  override eq(other: WidgetType): boolean {
    return other instanceof InlineHunkActionWidget
      && other.hunk.id === this.hunk.id
      && other.index === this.index
      && other.total === this.total
      && other.hunk.removedLines.length === this.hunk.removedLines.length
      && other.hunk.addedLines.length === this.hunk.addedLines.length;
  }

  override toDOM(): HTMLElement {
    const wrap = document.createElement('div');
    wrap.className = 'ide-inline-hunk-widget';
    wrap.setAttribute('data-hunk-id', this.hunk.id);

    const bar = document.createElement('div');
    bar.className = 'ide-inline-hunk-bar';

    const meta = document.createElement('span');
    meta.className = 'ide-inline-hunk-meta';
    const parts: string[] = [`改动 ${this.index + 1}/${this.total}`];
    if (this.hunk.addedLines.length > 0) parts.push(`+${this.hunk.addedLines.length}`);
    if (this.hunk.removedLines.length > 0) parts.push(`-${this.hunk.removedLines.length}`);
    meta.textContent = parts.join(' · ');
    bar.appendChild(meta);

    const actions = document.createElement('div');
    actions.className = 'ide-inline-hunk-actions';

    const rejectBtn = document.createElement('span');
    rejectBtn.className = 'ide-inline-hunk-btn is-reject';
    rejectBtn.setAttribute('role', 'button');
    rejectBtn.setAttribute('tabindex', '0');
    rejectBtn.setAttribute('aria-label', '撤销该改动块');
    rejectBtn.title = '撤销此块改动 (Alt+N)';
    rejectBtn.textContent = '撤销';
    rejectBtn.addEventListener('mousedown', (e) => {
      e.preventDefault();
      e.stopPropagation();
      this.handlers.onReject(this.hunk);
    });
    actions.appendChild(rejectBtn);

    const acceptBtn = document.createElement('span');
    acceptBtn.className = 'ide-inline-hunk-btn is-accept';
    acceptBtn.setAttribute('role', 'button');
    acceptBtn.setAttribute('tabindex', '0');
    acceptBtn.setAttribute('aria-label', '接受该改动块');
    acceptBtn.title = '接受此块改动 (Alt+Y)';
    acceptBtn.textContent = '接受 ✓';
    acceptBtn.addEventListener('mousedown', (e) => {
      e.preventDefault();
      e.stopPropagation();
      this.handlers.onAccept(this.hunk);
    });
    actions.appendChild(acceptBtn);

    bar.appendChild(actions);
    wrap.appendChild(bar);

    if (this.hunk.removedLines.length > 0) {
      const removedBox = document.createElement('div');
      removedBox.className = 'ide-inline-hunk-removed';
      const maxPreview = 18;
      const shown = this.hunk.removedLines.slice(0, maxPreview);
      for (const line of shown) {
        const row = document.createElement('div');
        row.className = 'ide-inline-hunk-del-line';
        const marker = document.createElement('span');
        marker.className = 'ide-inline-hunk-del-sign';
        marker.textContent = '-';
        const code = document.createElement('span');
        code.textContent = line || ' ';
        row.append(marker, code);
        removedBox.appendChild(row);
      }
      if (this.hunk.removedLines.length > maxPreview) {
        const more = document.createElement('div');
        more.className = 'ide-inline-hunk-more';
        more.textContent = `… 另外省略 ${this.hunk.removedLines.length - maxPreview} 行已删除代码`;
        removedBox.appendChild(more);
      }
      wrap.appendChild(removedBox);
    }

    return wrap;
  }

  override ignoreEvent(): boolean {
    return true;
  }
}

export const inlineHunkReviewStateField = StateField.define<InlineHunkReviewState | null>({
  create: () => null,
  update(value, tr) {
    let next = value;
    let explicitlySet = false;
    for (const effect of tr.effects) {
      if (effect.is(setInlineHunkReviewEffect)) {
        next = effect.value;
        explicitlySet = true;
      }
    }
    if (!next) return null;
    // 仅在审阅态激活且非本事务显式下发 hunks 时重算，普通编码零 LCS 开销
    if (tr.docChanged && !explicitlySet) {
      const hunks = computeInlineDiffHunks(next.baseContent, tr.state.doc.toString());
      return hunks.length > 0 ? { baseContent: next.baseContent, hunks } : null;
    }
    return next;
  }
});

/**
 * 创建 CodeMirror 6 原地逐块 Accept / Reject 扩展：
 * - 仅在激活审阅态（Pilot 改动或主动进入审阅）时渲染块级操作条与高亮；
 * - 绑定 Alt+Y（接受当前块）、Alt+N（撤销当前块）、Alt+] / Alt+[（跳下一处/上一处改动）。
 */
export function createInlineHunkReviewExtension(handlers?: InlineHunkReviewHandlers): Extension {
  const safeHandlers: InlineHunkReviewHandlers = handlers ?? {
    onAccept: () => {},
    onReject: () => {}
  };

  const decorationsField = StateField.define<DecorationSet>({
    create: () => Decoration.none,
    update(prev, tr) {
      const review = tr.state.field(inlineHunkReviewStateField, false);
      if (!review || review.hunks.length === 0 || tr.state.doc.lines === 0) return Decoration.none;
      if (!tr.docChanged && !tr.effects.some((e) => e.is(setInlineHunkReviewEffect))) return prev;
      const builder = new RangeSetBuilder<Decoration>();
      const total = review.hunks.length;
      const doc = tr.state.doc;

      for (let idx = 0; idx < total; idx += 1) {
        const hunk = review.hunks[idx];
        const anchorLineNo = Math.min(doc.lines, Math.max(1, hunk.currStart + 1));
        const anchorLine = doc.line(anchorLineNo);
        const widget = Decoration.widget({
          widget: new InlineHunkActionWidget(hunk, idx, total, safeHandlers),
          side: -1,
          block: true
        });
        builder.add(anchorLine.from, anchorLine.from, widget);

        for (let ln0 = hunk.currStart; ln0 < hunk.currEnd; ln0 += 1) {
          const ln1 = ln0 + 1;
          if (ln1 >= 1 && ln1 <= doc.lines) {
            const lineInfo = doc.line(ln1);
            builder.add(lineInfo.from, lineInfo.from, addedLineDeco);
          }
        }
      }
      return builder.finish();
    },
    provide: (field) => EditorView.decorations.from(field)
  });

  const navKeys = keymap.of([
    {
      key: 'Alt-y',
      run(view) {
        const review = view.state.field(inlineHunkReviewStateField, false);
        if (!review || review.hunks.length === 0) return false;
        const line = view.state.doc.lineAt(view.state.selection.main.head).number;
        const target = findHunkAtLine(review.hunks, line) ?? review.hunks[0];
        if (!target) return false;
        safeHandlers.onAccept(target);
        return true;
      }
    },
    {
      key: 'Alt-n',
      run(view) {
        const review = view.state.field(inlineHunkReviewStateField, false);
        if (!review || review.hunks.length === 0) return false;
        const line = view.state.doc.lineAt(view.state.selection.main.head).number;
        const target = findHunkAtLine(review.hunks, line) ?? review.hunks[0];
        if (!target) return false;
        safeHandlers.onReject(target);
        return true;
      }
    },
    {
      key: 'Alt-]',
      run(view) {
        const review = view.state.field(inlineHunkReviewStateField, false);
        if (!review || review.hunks.length === 0) return false;
        const line = view.state.doc.lineAt(view.state.selection.main.head).number;
        const targetLine = pickNeighborHunkLine(review.hunks, line, 'next');
        if (targetLine == null || targetLine > view.state.doc.lines) return false;
        const pos = view.state.doc.line(targetLine).from;
        view.dispatch({ selection: { anchor: pos }, effects: EditorView.scrollIntoView(pos, { y: 'center' }) });
        return true;
      }
    },
    {
      key: 'Alt-[',
      run(view) {
        const review = view.state.field(inlineHunkReviewStateField, false);
        if (!review || review.hunks.length === 0) return false;
        const line = view.state.doc.lineAt(view.state.selection.main.head).number;
        const targetLine = pickNeighborHunkLine(review.hunks, line, 'prev');
        if (targetLine == null || targetLine > view.state.doc.lines) return false;
        const pos = view.state.doc.line(targetLine).from;
        view.dispatch({ selection: { anchor: pos }, effects: EditorView.scrollIntoView(pos, { y: 'center' }) });
        return true;
      }
    }
  ]);

  return [inlineHunkReviewStateField, decorationsField, navKeys];
}
