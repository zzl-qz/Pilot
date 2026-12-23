import { EditorState, RangeSet, RangeSetBuilder, StateEffect, StateField, type Extension, type Range, type Transaction } from '@codemirror/state';
import { Decoration, EditorView, GutterMarker, WidgetType, gutter, keymap, type DecorationSet } from '@codemirror/view';
import { parseDocComment, scanDocComments, supportsDocCommentRendering, type DocBlockNode, type DocCommentSpan, type DocInlineNode, type DocTagEntry, type ParsedDocComment } from './ide-doc-comment-parser.js';
import { DEFAULT_DOC_MARKER_RULES, type IdeDocMarkerRule, type IdeDocMarkerTone } from './ide-doc-markers.js';
import { createCommentMarkerHighlightExtension } from './ide-doc-markers-cm.js';
import { inlineHunkReviewStateField } from './ide-inline-hunk-review.js';

interface DocCommentsState { langId: string | null; enabled: boolean; spans: readonly DocCommentSpan[]; expandedFroms: ReadonlySet<number>; markerRules: readonly IdeDocMarkerRule[]; }
interface DocCommentRenderOptions { initialLangId?: string | null; initialEnabled?: boolean; initialMarkerRules?: readonly IdeDocMarkerRule[]; onToggleGlobal?: () => void; onMarkerClick?: (tag: string) => void; }

export const setDocCommentLanguageEffect = StateEffect.define<string | null>();
export const setDocCommentsEnabledEffect = StateEffect.define<boolean>();
export const setDocMarkerRulesEffect = StateEffect.define<readonly IdeDocMarkerRule[]>();
export const toggleDocCommentEffect = StateEffect.define<number>();
export const revealDocLineEffect = StateEffect.define<number>();

const SVG_NS = 'http://www.w3.org/2000/svg';
const PENCIL_ICON_PATH = 'M11.6 2.4a1.4 1.4 0 0 1 2 2L5.8 12.2l-3 .8.8-3L11.6 2.4Z M9.8 4.2l2 2';
const READER_ICON_PATH = 'M2.5 3.4h4.2c.7 0 1.3.6 1.3 1.3v7.9c0-.5-.5-.9-1-.9H2.5V3.4Z M13.5 3.4H9.3c-.7 0-1.3.6-1.3 1.3v7.9c0-.5.5-.9 1-.9h4.5V3.4Z';

const TAG_LABELS: Record<string, string> = {
  param: 'Params', return: 'Returns', throws: 'Throws', exception: 'Throws',
  see: 'See Also', deprecated: 'Deprecated', since: 'Since', author: 'Author', default: 'Default', example: 'Example'
};

function createSizedSvg(pathD: string): SVGSVGElement {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '0 0 16 16');
  svg.setAttribute('width', '12');
  svg.setAttribute('height', '12');
  svg.setAttribute('fill', 'none'); svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '1.45'); svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round'); svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(SVG_NS, 'path');
  path.setAttribute('d', pathD);
  svg.appendChild(path);
  return svg;
}

function createMarkerPill(
  tag: string,
  label: string,
  tone: IdeDocMarkerTone,
  onMarkerClick?: (tag: string) => void
): HTMLElement {
  const pill = document.createElement('span');
  pill.className = `ide-doc-marker-pill is-${tone}`;
  pill.setAttribute('role', 'button');
  pill.setAttribute('tabindex', '0');
  pill.setAttribute('data-marker-tag', tag);
  pill.title = `${label} · 点击在底部标记面板查看全部 @${tag}`;
  pill.textContent = `@${tag}`;
  if (onMarkerClick) {
    const trigger = (e: Event) => { e.preventDefault(); e.stopPropagation(); onMarkerClick(tag); };
    pill.addEventListener('mousedown', trigger);
    pill.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') trigger(e); });
  }
  return pill;
}

function appendInlineNodes(parent: HTMLElement, nodes: readonly DocInlineNode[], onMarkerClick?: (tag: string) => void): void {
  for (const node of nodes) {
    if (node.kind === 'text') parent.appendChild(document.createTextNode(node.text));
    else if (node.kind === 'br') parent.appendChild(document.createElement('br'));
    else if (node.kind === 'code') {
      const code = document.createElement('code');
      code.className = 'ide-doc-inline-code';
      code.textContent = node.text;
      parent.appendChild(code);
    } else if (node.kind === 'link') {
      const link = document.createElement('code');
      link.className = 'ide-doc-inline-link';
      link.textContent = node.label;
      if (node.target && node.target !== node.label) link.title = node.target;
      parent.appendChild(link);
    } else if (node.kind === 'marker') {
      parent.appendChild(createMarkerPill(node.tag, node.label, node.tone, onMarkerClick));
    } else if (node.kind === 'strong' || node.kind === 'em') {
      const el = document.createElement(node.kind);
      appendInlineNodes(el, node.children, onMarkerClick);
      parent.appendChild(el);
    } else if (node.kind === 'anchor') {
      const a = document.createElement('a');
      a.className = 'ide-doc-anchor'; a.href = node.href; a.target = '_blank'; a.rel = 'noopener noreferrer';
      appendInlineNodes(a, node.children, onMarkerClick);
      parent.appendChild(a);
    }
  }
}

function renderBlockNode(block: DocBlockNode, onMarkerClick?: (tag: string) => void): HTMLElement {
  if (block.kind === 'paragraph') {
    const p = document.createElement('p');
    p.className = 'ide-doc-para';
    appendInlineNodes(p, block.inlines, onMarkerClick);
    return p;
  }
  if (block.kind === 'code') {
    const pre = document.createElement('pre');
    pre.className = 'ide-doc-pre';
    const code = document.createElement('code');
    code.textContent = block.text;
    pre.appendChild(code);
    return pre;
  }
  const list = document.createElement(block.ordered ? 'ol' : 'ul');
  list.className = 'ide-doc-list';
  for (const itemInlines of block.items) {
    const li = document.createElement('li');
    appendInlineNodes(li, itemInlines, onMarkerClick);
    list.appendChild(li);
  }
  return list;
}

function renderTagTable(tags: readonly DocTagEntry[], onMarkerClick?: (tag: string) => void): HTMLElement {
  const wrap = document.createElement('div');
  wrap.className = 'ide-doc-tags';
  const grouped = new Map<string, { marker?: IdeDocMarkerRule; entries: DocTagEntry[] }>();
  for (const entry of tags) {
    const label = entry.marker ? `@${entry.marker.tag}` : (TAG_LABELS[entry.tag] ?? `@${entry.tag}`);
    const bucket = grouped.get(label);
    if (bucket) bucket.entries.push(entry);
    else grouped.set(label, { marker: entry.marker, entries: [entry] });
  }
  for (const [label, group] of grouped) {
    const row = document.createElement('div');
    row.className = group.marker ? `ide-doc-tag-row is-marker-row is-${group.marker.tone}` : 'ide-doc-tag-row';
    const key = document.createElement('span');
    key.className = 'ide-doc-tag-key';
    if (group.marker) key.appendChild(createMarkerPill(group.marker.tag, group.marker.label, group.marker.tone, onMarkerClick));
    else key.textContent = `${label}:`;
    const val = document.createElement('div');
    val.className = 'ide-doc-tag-val';
    for (const entry of group.entries) {
      const item = document.createElement('div');
      item.className = 'ide-doc-tag-item';
      if (entry.name) {
        const chip = document.createElement('code');
        chip.className = 'ide-doc-inline-code is-tag-name';
        chip.textContent = entry.name;
        item.appendChild(chip);
        if (entry.inlines.length > 0) item.appendChild(document.createTextNode(' — '));
      }
      appendInlineNodes(item, entry.inlines, onMarkerClick);
      val.appendChild(item);
    }
    row.append(key, val);
    wrap.appendChild(row);
  }
  return wrap;
}

/** 纯 DOM 构建只读文档注释卡片（零 innerHTML，严格基于受控 AST）。 */
export function renderDocCommentDom(
  parsed: ParsedDocComment,
  span: Pick<DocCommentSpan, 'from' | 'startLine' | 'endLine' | 'indentCols'>,
  onRequestEdit?: () => void,
  onMarkerClick?: (tag: string) => void
): HTMLElement {
  const root = document.createElement('div');
  root.className = 'ide-doc-rendered';
  root.setAttribute('role', 'region');
  root.setAttribute('aria-label', `第 ${span.startLine} 行只读文档注释`);
  root.setAttribute('data-doc-from', String(span.from));
  root.setAttribute('data-doc-lines', `${span.startLine}-${span.endLine}`);
  if (span.indentCols > 0) root.style.setProperty('--doc-indent-ch', String(span.indentCols));

  const card = document.createElement('div');
  card.className = 'ide-doc-rendered-card';

  const body = document.createElement('div');
  body.className = 'ide-doc-rendered-body';
  for (const block of parsed.blocks) body.appendChild(renderBlockNode(block, onMarkerClick));
  if (parsed.tags.length > 0) body.appendChild(renderTagTable(parsed.tags, onMarkerClick));
  card.appendChild(body);

  if (onRequestEdit) {
    const editBtn = document.createElement('span');
    editBtn.className = 'ide-doc-rendered-edit-btn';
    editBtn.setAttribute('role', 'button');
    editBtn.setAttribute('tabindex', '0');
    editBtn.title = '切换为编辑源码 (Ctrl+Alt+Q)';
    editBtn.setAttribute('aria-label', '编辑文档注释源码');
    editBtn.appendChild(createSizedSvg(PENCIL_ICON_PATH));
    editBtn.addEventListener('mousedown', (e) => {
      e.preventDefault();
      e.stopPropagation();
      onRequestEdit();
    });
    editBtn.addEventListener('keydown', (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      e.preventDefault();
      e.stopPropagation();
      onRequestEdit();
    });
    card.appendChild(editBtn);
  }

  root.appendChild(card);
  return root;
}

function spanOverlapsHunkReview(state: EditorState, span: DocCommentSpan): boolean {
  const review = state.field(inlineHunkReviewStateField, false);
  if (!review || review.hunks.length === 0) return false;
  for (const hunk of review.hunks) {
    const hunkStartLine = hunk.currStart + 1;
    const hunkEndLine = Math.max(hunkStartLine, hunk.currEnd);
    if (hunkStartLine <= span.endLine && hunkEndLine >= span.startLine) return true;
  }
  return false;
}

export function isDocSpanRendered(state: EditorState, docState: DocCommentsState, span: DocCommentSpan): boolean {
  if (!docState.enabled) return false;
  if (docState.expandedFroms.has(span.from)) return false;
  return !spanOverlapsHunkReview(state, span);
}

class RenderedDocCommentWidget extends WidgetType {
  readonly span: DocCommentSpan;
  readonly parsed: ParsedDocComment;
  readonly rulesSig: string;
  readonly onMarkerClick?: (tag: string) => void;

  constructor(span: DocCommentSpan, parsed: ParsedDocComment, rulesSig: string, onMarkerClick?: (tag: string) => void) {
    super();
    this.span = span; this.parsed = parsed; this.rulesSig = rulesSig; this.onMarkerClick = onMarkerClick;
  }

  override eq(other: WidgetType): boolean {
    return other instanceof RenderedDocCommentWidget
      && other.span.raw === this.span.raw
      && other.span.indentCols === this.span.indentCols
      && other.span.kind === this.span.kind
      && other.rulesSig === this.rulesSig;
  }

  override toDOM(view: EditorView): HTMLElement {
    return renderDocCommentDom(this.parsed, this.span, () => {
      const targetPos = this.span.from;
      view.dispatch({
        effects: [toggleDocCommentEffect.of(targetPos), EditorView.scrollIntoView(targetPos, { y: 'nearest' })],
        selection: { anchor: targetPos }
      });
      view.focus();
    }, this.onMarkerClick);
  }

  override ignoreEvent(event: Event): boolean {
    return event.type !== 'keydown';
  }
}

class DocToggleGutterMarker extends GutterMarker {
  readonly from: number;
  readonly rendered: boolean;

  constructor(from: number, rendered: boolean) {
    super();
    this.from = from;
    this.rendered = rendered;
  }

  override eq(other: GutterMarker): boolean {
    return other instanceof DocToggleGutterMarker
      && other.from === this.from
      && other.rendered === this.rendered;
  }

  override toDOM(): HTMLElement {
    const el = document.createElement('span');
    el.className = `ide-doc-gutter-btn${this.rendered ? ' is-rendered' : ' is-editing'}`;
    el.setAttribute('role', 'button');
    el.title = this.rendered ? '切换为源码编辑 (Ctrl+Alt+Q)' : '切换为只读渲染视图 (Ctrl+Alt+Q)';
    el.setAttribute('aria-label', el.title);
    el.appendChild(createSizedSvg(this.rendered ? PENCIL_ICON_PATH : READER_ICON_PATH));
    return el;
  }
}

function remapExpandedPositions(
  prevExpanded: ReadonlySet<number>,
  spans: readonly DocCommentSpan[],
  tr: Transaction
): Set<number> {
  const next = new Set<number>();
  if (prevExpanded.size === 0 || spans.length === 0) return next;
  const mappedPositions: number[] = [];
  for (const pos of prevExpanded) mappedPositions.push(tr.docChanged ? tr.changes.mapPos(pos, 1) : pos);
  for (const span of spans) {
    for (const pos of mappedPositions) {
      if (pos >= span.from && pos <= span.to) { next.add(span.from); break; }
    }
  }
  return next;
}

export function createDocCommentsStateField(
  initialLangId: string | null = null,
  initialEnabled = true,
  initialMarkerRules: readonly IdeDocMarkerRule[] = DEFAULT_DOC_MARKER_RULES
): StateField<DocCommentsState> {
  return StateField.define<DocCommentsState>({
    create(state) {
      const spans = initialEnabled && supportsDocCommentRendering(initialLangId)
        ? scanDocComments(state.doc, initialLangId)
        : [];
      return { langId: initialLangId, enabled: initialEnabled, spans, expandedFroms: new Set<number>(), markerRules: initialMarkerRules };
    },
    update(value, tr) {
      let langId = value.langId;
      let enabled = value.enabled;
      let markerRules = value.markerRules;
      let langChanged = false;
      let enabledChanged = false;
      let rulesChanged = false;
      const toggledFroms: number[] = [];
      const revealLines: number[] = [];

      for (const effect of tr.effects) {
        if (effect.is(setDocCommentLanguageEffect) && effect.value !== langId) {
          langId = effect.value; langChanged = true;
        } else if (effect.is(setDocCommentsEnabledEffect) && effect.value !== enabled) {
          enabled = effect.value; enabledChanged = true;
        } else if (effect.is(setDocMarkerRulesEffect) && effect.value !== markerRules) {
          markerRules = effect.value; rulesChanged = true;
        } else if (effect.is(toggleDocCommentEffect)) {
          toggledFroms.push(effect.value);
        } else if (effect.is(revealDocLineEffect)) {
          revealLines.push(effect.value);
        }
      }

      const needRescan = tr.docChanged || langChanged || enabledChanged;
      let spans = value.spans;
      if (needRescan) {
        spans = enabled && supportsDocCommentRendering(langId) ? scanDocComments(tr.state.doc, langId) : [];
      }

      if (!needRescan && !rulesChanged && toggledFroms.length === 0 && revealLines.length === 0 && !tr.selection) return value;

      const expanded = enabledChanged && !enabled
        ? new Set<number>()
        : remapExpandedPositions(value.expandedFroms, spans, tr);

      for (const targetFrom of toggledFroms) {
        const hit = spans.find((s) => targetFrom >= s.from && targetFrom <= s.to);
        if (!hit) continue;
        if (expanded.has(hit.from)) expanded.delete(hit.from);
        else expanded.add(hit.from);
      }

      for (const targetLine of revealLines) {
        for (const span of spans) {
          if (targetLine >= span.startLine && targetLine <= span.endLine) expanded.add(span.from);
        }
      }

      // 搜索命中或跳行将选区置入渲染块内部时，自动展开对应块确保目标行可见
      if (enabled && tr.selection && toggledFroms.length === 0) {
        const main = tr.selection.main;
        for (const span of spans) {
          if (expanded.has(span.from)) continue;
          const rangeOverlap = !main.empty && main.from < span.to && main.to > span.from;
          const strictInside = main.empty && main.head > span.from && main.head < span.to;
          if (rangeOverlap || strictInside) expanded.add(span.from);
        }
      }

      return { langId, enabled, spans, expandedFroms: expanded, markerRules };
    }
  });
}

function buildDocDecorations(state: EditorState, docState: DocCommentsState, onMarkerClick?: (tag: string) => void): DecorationSet {
  if (!docState.enabled || docState.spans.length === 0) return Decoration.none;
  const rulesSig = docState.markerRules.map((r) => `${r.tag}:${r.tone}:${r.enabled ? 1 : 0}:${r.label}`).join('|');
  const builder = new RangeSetBuilder<Decoration>();
  for (const span of docState.spans) {
    if (!isDocSpanRendered(state, docState, span)) continue;
    const parsed = parseDocComment(span, docState.markerRules);
    if (parsed.blocks.length === 0 && parsed.tags.length === 0) continue;
    builder.add(
      span.from,
      span.to,
      Decoration.replace({ widget: new RenderedDocCommentWidget(span, parsed, rulesSig, onMarkerClick), block: true })
    );
  }
  return builder.finish();
}

function buildAtomicRanges(state: EditorState, docState: DocCommentsState): RangeSet<Decoration> {
  if (!docState.enabled || docState.spans.length === 0) return RangeSet.empty;
  const ranges: Array<Range<Decoration>> = [];
  const marker = Decoration.mark({});
  for (const span of docState.spans) {
    if (!isDocSpanRendered(state, docState, span)) continue;
    ranges.push(marker.range(span.from, span.to));
  }
  return ranges.length > 0 ? RangeSet.of(ranges, true) : RangeSet.empty;
}

function buildDocGutterMarkers(state: EditorState, docState: DocCommentsState): RangeSet<GutterMarker> {
  if (!docState.enabled || docState.spans.length === 0 || state.doc.lines === 0) return RangeSet.empty;
  const ranges: Array<Range<GutterMarker>> = [];
  for (const span of docState.spans) {
    if (isDocSpanRendered(state, docState, span)) continue;
    if (span.startLine < 1 || span.startLine > state.doc.lines) continue;
    const lineStart = state.doc.line(span.startLine).from;
    ranges.push(new DocToggleGutterMarker(span.from, false).range(lineStart));
  }
  return ranges.length > 0 ? RangeSet.of(ranges, true) : RangeSet.empty;
}

function shouldBlockReadOnlyDocEdit(tr: Transaction, docState: DocCommentsState): boolean {
  if (!tr.docChanged || !docState.enabled || docState.spans.length === 0) return false;
  const isDelete = tr.isUserEvent('delete');
  const isUserType = tr.isUserEvent('input.type') || tr.isUserEvent('input.paste') || tr.isUserEvent('input.drop');
  if (!isDelete && !isUserType) return false;

  const renderedSpans = docState.spans.filter((span) => isDocSpanRendered(tr.startState, docState, span));
  if (renderedSpans.length === 0) return false;

  let blocked = false;
  tr.changes.iterChangedRanges((fromA, toA) => {
    if (blocked) return;
    for (const span of renderedSpans) {
      if (fromA === toA) {
        if (fromA > span.from && fromA < span.to) { blocked = true; return; }
      } else {
        const overlapsInterior = fromA < span.to && toA > span.from;
        const touchesBoundaryDelete = isDelete && (toA === span.from || fromA === span.to);
        if (overlapsInterior || touchesBoundaryDelete) { blocked = true; return; }
      }
    }
  });
  return blocked;
}

function findNearbyDocSpan(state: EditorState, docState: DocCommentsState): DocCommentSpan | null {
  if (docState.spans.length === 0) return null;
  const line = state.doc.lineAt(state.selection.main.head).number;
  for (const span of docState.spans) {
    if (line >= span.startLine && line <= span.endLine) return span;
  }
  for (const span of docState.spans) {
    if (line === span.endLine + 1 || line === span.startLine - 1) return span;
  }
  return null;
}

/**
 * 创建 JetBrains IDEA 风格文档注释默认只读渲染扩展：
 * - 块级只读卡片渲染（底层文档零修改、支持划选复制与防误删）；
 * - 独立槽位铅笔/阅读图标单块切换 + Ctrl+Alt+Q 快捷键；
 * - 跳行、查找、Hunk 审阅重叠自动展开为源码。
 */
export function createDocCommentRenderExtension(options: DocCommentRenderOptions = {}): {
  extension: Extension;
  stateField: StateField<DocCommentsState>;
} {
  const stateField = createDocCommentsStateField(
    options.initialLangId ?? null,
    options.initialEnabled ?? true,
    options.initialMarkerRules ?? DEFAULT_DOC_MARKER_RULES
  );

  const decorationsField = StateField.define<DecorationSet>({
    create: (state) => buildDocDecorations(state, state.field(stateField), options.onMarkerClick),
    update(prev, tr) {
      const prevDocState = tr.startState.field(stateField);
      const nextDocState = tr.state.field(stateField);
      const prevReview = tr.startState.field(inlineHunkReviewStateField, false);
      const nextReview = tr.state.field(inlineHunkReviewStateField, false);
      if (prevDocState === nextDocState && prevReview === nextReview && !tr.docChanged) return prev;
      return buildDocDecorations(tr.state, nextDocState, options.onMarkerClick);
    },
    provide: (field) => EditorView.decorations.from(field)
  });

  const atomicExt = EditorView.atomicRanges.of((view) => buildAtomicRanges(view.state, view.state.field(stateField)));

  const readOnlyGuard = EditorState.transactionFilter.of((tr) => {
    const docState = tr.startState.field(stateField, false);
    if (!docState) return tr;
    return shouldBlockReadOnlyDocEdit(tr, docState) ? [] : tr;
  });

  const docGutter = gutter({
    class: 'cm-ide-doc-gutter',
    markers: (view) => buildDocGutterMarkers(view.state, view.state.field(stateField)),
    widgetMarker(_view, widget) {
      if (widget instanceof RenderedDocCommentWidget) return new DocToggleGutterMarker(widget.span.from, true);
      return null;
    },
    domEventHandlers: {
      mousedown(view, line, event) {
        const mouse = event as MouseEvent;
        if (mouse.button !== 0) return false;
        const docState = view.state.field(stateField, false);
        if (!docState || !docState.enabled) return false;
        const lineNo = view.state.doc.lineAt(line.from).number;
        const span = docState.spans.find((s) => s.from === line.from || s.startLine === lineNo);
        if (!span) return false;
        mouse.preventDefault();
        mouse.stopPropagation();
        const wasRendered = isDocSpanRendered(view.state, docState, span);
        if (wasRendered) {
          view.dispatch({
            effects: [toggleDocCommentEffect.of(span.from), EditorView.scrollIntoView(span.from, { y: 'nearest' })],
            selection: { anchor: span.from }
          });
          view.focus();
        } else {
          view.dispatch({ effects: toggleDocCommentEffect.of(span.from) });
        }
        return true;
      }
    }
  });

  const hasDocsAttr = EditorView.editorAttributes.from(stateField, (docState) => ({
    class: docState.enabled && docState.spans.length > 0 ? 'cm-has-doc-comments' : 'cm-no-doc-comments'
  }));

  const toggleKeymap = keymap.of([{
    key: 'Ctrl-Alt-q',
    run(view) {
      const docState = view.state.field(stateField, false);
      if (docState && docState.enabled) {
        const target = findNearbyDocSpan(view.state, docState);
        if (target) {
          const wasRendered = isDocSpanRendered(view.state, docState, target);
          view.dispatch({
            effects: toggleDocCommentEffect.of(target.from),
            ...(wasRendered ? { selection: { anchor: target.from } } : {})
          });
          return true;
        }
      }
      if (options.onToggleGlobal) { options.onToggleGlobal(); return true; }
      return false;
    }
  }]);

  const rawMarkerHighlight = createCommentMarkerHighlightExtension(
    (s) => s.field(stateField).markerRules,
    options.onMarkerClick
  );

  return {
    stateField,
    extension: [stateField, decorationsField, atomicExt, readOnlyGuard, docGutter, hasDocsAttr, toggleKeymap, rawMarkerHighlight]
  };
}
