import { getIndentUnit } from '@codemirror/language';
import { RangeSetBuilder, type Extension } from '@codemirror/state';
import { Decoration, EditorView, ViewPlugin, type DecorationSet, type ViewUpdate } from '@codemirror/view';

const MAX_GUIDE_LEVELS = 24;

/**
 * 计算单行前导空白中的缩进参考线区间（按 indentUnit 倍数切分，兼容空格与制表符）。
 * 每个区间 `[from, to]` 对应一个完整缩进层级，左边缘绘制 1px 极克制细竖线。
 */
export function computeLineIndentGuideSpans(
  lineText: string,
  step: number,
  tabSize: number
): Array<{ from: number; to: number }> {
  const unit = Math.max(1, Math.trunc(step) || 2);
  const tab = Math.max(1, Math.trunc(tabSize) || 4);
  const spans: Array<{ from: number; to: number }> = [];

  let col = 0;
  let spanStartOffset = 0;
  let spanStartCol = 0;

  for (let i = 0; i < lineText.length && spans.length < MAX_GUIDE_LEVELS; i += 1) {
    const ch = lineText[i];
    if (ch !== ' ' && ch !== '\t') break;
    col += ch === '\t' ? (tab - (col % tab)) : 1;
    if (col - spanStartCol >= unit) {
      spans.push({ from: spanStartOffset, to: i + 1 });
      spanStartOffset = i + 1;
      spanStartCol = col;
    }
  }
  return spans;
}

const guideMark = Decoration.mark({ class: 'cm-ide-indent-guide' });

function buildVisibleIndentGuides(view: EditorView): DecorationSet {
  const builder = new RangeSetBuilder<Decoration>();
  const { state } = view;
  const step = Math.max(1, getIndentUnit(state));
  const tabSize = state.tabSize;
  const seenLines = new Set<number>();

  for (const { from, to } of view.visibleRanges) {
    let ln = state.doc.lineAt(from).number;
    const endLn = state.doc.lineAt(to).number;
    while (ln <= endLn) {
      if (!seenLines.has(ln)) {
        seenLines.add(ln);
        const line = state.doc.line(ln);
        if (line.length > 0 && (line.text[0] === ' ' || line.text[0] === '\t')) {
          const spans = computeLineIndentGuideSpans(line.text, step, tabSize);
          for (const span of spans) {
            builder.add(line.from + span.from, line.from + span.to, guideMark);
          }
        }
      }
      ln += 1;
    }
  }
  return builder.finish();
}

const indentGuidesPlugin = ViewPlugin.fromClass(
  class {
    decorations: DecorationSet;
    constructor(view: EditorView) {
      this.decorations = buildVisibleIndentGuides(view);
    }
    update(update: ViewUpdate): void {
      if (
        update.docChanged
        || update.viewportChanged
        || getIndentUnit(update.state) !== getIndentUnit(update.startState)
        || update.state.tabSize !== update.startState.tabSize
      ) {
        this.decorations = buildVisibleIndentGuides(update.view);
      }
    }
  },
  { decorations: (plugin) => plugin.decorations }
);

const indentGuidesTheme = EditorView.baseTheme({
  '.cm-ide-indent-guide': {
    position: 'relative'
  },
  '.cm-ide-indent-guide::before': {
    content: '""',
    position: 'absolute',
    left: '0',
    top: '-0.35em',
    bottom: '-0.35em',
    width: '0',
    borderLeft: '1px solid var(--border-subtle)',
    pointerEvents: 'none',
    userSelect: 'none'
  }
});

/** 轻量垂直缩进参考线扩展（零外部依赖、仅可视区渲染、纯语义 Token `var(--border-subtle)`）。 */
export function createIndentGuidesExtension(): Extension {
  return [indentGuidesPlugin, indentGuidesTheme];
}
