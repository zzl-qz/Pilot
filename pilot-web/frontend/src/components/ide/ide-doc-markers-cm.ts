import { RangeSetBuilder, type Extension } from '@codemirror/state';
import { Decoration, EditorView, ViewPlugin, type DecorationSet, type ViewUpdate } from '@codemirror/view';
import { isMacPlatform } from '../../lib/ide/ide-keymap.js';
import {
  buildDocMarkerLookup,
  buildInlineMarkerRegex,
  isBoundaryAfter,
  isBoundaryBefore,
  resolveCommentSlice,
  type IdeDocMarkerRule
} from './ide-doc-markers.js';

function buildVisibleMarkerDecorations(
  view: EditorView,
  rules: readonly IdeDocMarkerRule[]
): DecorationSet {
  const re = buildInlineMarkerRegex(rules);
  if (!re || view.state.doc.lines === 0) return Decoration.none;
  const lookup = buildDocMarkerLookup(rules);
  const builder = new RangeSetBuilder<Decoration>();
  const seenLines = new Set<number>();

  for (const { from, to } of view.visibleRanges) {
    let ln = view.state.doc.lineAt(from).number;
    const endLn = view.state.doc.lineAt(to).number;
    while (ln <= endLn) {
      if (!seenLines.has(ln)) {
        seenLines.add(ln);
        const info = view.state.doc.line(ln);
        const trimmed = info.text.trim();
        const assumeDocCont = trimmed.startsWith('*') && !trimmed.startsWith('*/');
        const slice = resolveCommentSlice(info.text, assumeDocCont);
        if (slice) {
          const segment = info.text.slice(slice.start, slice.end);
          re.lastIndex = 0;
          let m: RegExpExecArray | null;
          while ((m = re.exec(segment)) !== null) {
            const s = slice.start + m.index;
            const e = s + m[0].length;
            if (m[1] && (!isBoundaryBefore(info.text, s) || !isBoundaryAfter(info.text, e))) continue;
            const rule = lookup.get((m[1] ?? 'todo').toLowerCase());
            if (!rule) continue;
            const hint = isMacPlatform() ? '⌘+点击查看全部' : 'Ctrl+点击查看全部';
            builder.add(
              info.from + s,
              info.from + e,
              Decoration.mark({
                class: `cm-ide-marker-hit is-${rule.tone}`,
                attributes: { 'data-marker-tag': rule.tag, title: `${rule.label} · ${hint} @${rule.tag} 标记` }
              })
            );
          }
        }
      }
      ln += 1;
    }
  }
  return builder.finish();
}

/** 在普通行内注释与展开的文档注释源码中高亮 `@todo` / `@focus` / 自定义标识，支持 Mod+点击直达底部标记面板。 */
export function createCommentMarkerHighlightExtension(
  getRules: (state: EditorView['state']) => readonly IdeDocMarkerRule[],
  onMarkerClick?: (tag: string) => void
): Extension {
  const plugin = ViewPlugin.fromClass(
    class {
      decorations: DecorationSet;
      private lastRules: readonly IdeDocMarkerRule[];
      constructor(view: EditorView) {
        this.lastRules = getRules(view.state);
        this.decorations = buildVisibleMarkerDecorations(view, this.lastRules);
      }
      update(update: ViewUpdate): void {
        const nextRules = getRules(update.state);
        if (update.docChanged || update.viewportChanged || nextRules !== this.lastRules) {
          this.lastRules = nextRules;
          this.decorations = buildVisibleMarkerDecorations(update.view, nextRules);
        }
      }
    },
    { decorations: (p) => p.decorations }
  );

  const clickHandler = EditorView.domEventHandlers({
    mousedown(event) {
      if (!onMarkerClick || event.button !== 0 || event.shiftKey || event.altKey) return false;
      const mod = isMacPlatform() ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey;
      if (!mod) return false;
      const target = event.target instanceof Element ? event.target.closest<HTMLElement>('[data-marker-tag]') : null;
      const tag = target?.dataset.markerTag;
      if (!tag) return false;
      event.preventDefault();
      event.stopPropagation();
      onMarkerClick(tag);
      return true;
    }
  });

  return [plugin, clickHandler];
}
