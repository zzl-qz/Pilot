import { defaultKeymap, history, historyKeymap } from '@codemirror/commands';
import {
  HighlightStyle, bracketMatching, foldGutter, foldKeymap, indentOnInput, syntaxHighlighting
} from '@codemirror/language';
import { lintGutter, lintKeymap, linter, type Diagnostic } from '@codemirror/lint';
import { highlightSelectionMatches, search, searchKeymap } from '@codemirror/search';
import { EditorState, Prec, RangeSet, StateEffect, StateField, type Compartment, type Extension, type Text } from '@codemirror/state';
import {
  Decoration,
  EditorView,
  GutterMarker,
  drawSelection,
  dropCursor,
  gutter,
  highlightActiveLine,
  highlightActiveLineGutter,
  highlightSpecialChars,
  keymap,
  lineNumbers,
  type DecorationSet
} from '@codemirror/view';
import { tags } from '@lezer/highlight';
import type { BreakpointSpec, IdeDiagnostic, IdeDiagnosticSeverity } from '../../lib/ide/ide-api.js';
import type { IdeKeymapScheme } from '../../lib/ide/ide-keymap.js';
import {
  createGutterRunExtension,
  createIdeCodeFoldingExtension,
  gutterRunnablesField,
  type GutterRunClickPayload
} from './ide-code-folding.js';
import {
  createInlineHunkReviewExtension,
  type InlineHunkReviewHandlers
} from './ide-inline-hunk-review.js';
import { createDocCommentRenderExtension } from './ide-doc-comment-render.js';
import type { IdeDocMarkerRule } from './ide-doc-markers.js';
import {
  createIdeLspExtension,
  type IdeLspExtensionHandlers
} from './ide-lsp-extensions.js';
import { buildStreamLanguageExtension, type StreamLanguageKey } from './ide-stream-languages.js';
import {
  buildIdeEditorKeyBindings,
  createAutoBracketsExtension,
  createWinAltJSelectNextExtension
} from './ide-auto-brackets.js';
import { createIndentGuidesExtension } from './ide-indent-guides.js';
import {
  DEFAULT_INDENT_SPEC,
  createIndentSpecExtension,
  createSmartIndentExtension,
  type IndentSpec
} from './ide-indentation.js';

export type IdeLanguageId =
  | 'java' | 'typescript' | 'tsx' | 'javascript' | 'jsx'
  | 'python' | 'go' | 'rust' | 'cpp' | 'css'
  | 'html' | 'json' | 'markdown' | 'sql' | 'xml' | 'yaml'
  | StreamLanguageKey;

export interface BreakpointGutterHandlers {
  onToggle: (line: number) => void;
  onEdit: (line: number, anchor: { top: number; left: number }) => void;
}

export interface IdeEditorNavHandlers {
  onSave: () => void;
  onDefinition: (view: EditorView) => void;
  onReferences: (view: EditorView) => void;
  onToggleBp: (view: EditorView) => void;
  onOutline: () => void;
  onRecent: () => void;
  onGoToLine?: () => void;
  onFindInFiles?: (view?: EditorView) => void;
  onCloseTab?: () => void;
}

const LANGUAGE_CACHE = new Map<IdeLanguageId, Promise<Extension | null>>();
const IDENT_CHAR_RE = /[A-Za-z0-9_$]/;

export interface IdeRevealMarker {
  path: string;
  nonce: number;
}

/**
 * 跳转定位请求的消费判据：同一 tab 的 revealNonce 只允许消费一次。
 * 光标移动、输入与拖拽选区都不会产生新 nonce，因此不会再被强制居中或折叠选区。
 */
export function claimIdeRevealMarker(
  consumed: IdeRevealMarker | null,
  path: string,
  nonce: number
): IdeRevealMarker | null {
  if (!path || !Number.isFinite(nonce) || nonce <= 0) return null;
  if (consumed && consumed.path === path && consumed.nonce === nonce) return null;
  return { path, nonce };
}

/** 仅按行切片读取选区内至多 maxLines 行，避免大文件拖选时每帧整篇 split('\n')。 */
export function sliceDocLineSnippet(doc: Text, startLine: number, endLine: number, maxLines = 80): string {
  const from = Math.max(1, Math.min(startLine, doc.lines));
  const to = Math.max(from, Math.min(endLine, doc.lines));
  const clampedEnd = Math.min(to, from + maxLines - 1);
  const width = String(clampedEnd).length;
  const rows: string[] = [];
  for (let ln = from; ln <= clampedEnd; ln += 1) rows.push(`${String(ln).padStart(width, ' ')} | ${doc.line(ln).text}`);
  if (to > clampedEnd) rows.push(`... (已省略其余 ${to - clampedEnd} 行)`);
  return rows.join('\n');
}

/** 基于选区坐标计算就近悬浮胶囊锚点，优先置于选区上方并避让容器边界。 */
export function resolveSelectionAnchor(
  view: EditorView,
  stageEl: HTMLElement | null,
  from: number,
  to: number
): { top: number; left: number } | null {
  if (!stageEl) return null;
  const stageRect = stageEl.getBoundingClientRect();
  if (stageRect.width <= 0 || stageRect.height <= 0) return null;
  const fromCoords = view.coordsAtPos(from);
  const toCoords = view.coordsAtPos(to);
  const ref = fromCoords ?? toCoords;
  if (!ref) return null;
  const aboveTop = (fromCoords ? fromCoords.top : ref.top) - stageRect.top - 44;
  const belowTop = (toCoords ? toCoords.bottom : ref.bottom) - stageRect.top + 8;
  const top = aboveTop >= 8 ? aboveTop : Math.min(belowTop, Math.max(8, stageRect.height - 50));
  const left = Math.max(12, Math.min(ref.left - stageRect.left, Math.max(12, stageRect.width - 260)));
  return { top: Math.round(top), left: Math.round(left) };
}

export function extractWordAtPosition(
  doc: Pick<Text, 'length' | 'lineAt'>,
  pos: number
): { symbol: string; line: number; column: number } {
  const safePos = Math.max(0, Math.min(pos, doc.length));
  const line = doc.lineAt(safePos);
  const offset = safePos - line.from;
  let start = offset;
  let end = offset;
  while (start > 0 && IDENT_CHAR_RE.test(line.text[start - 1])) start -= 1;
  while (end < line.text.length && IDENT_CHAR_RE.test(line.text[end])) end += 1;
  return { symbol: line.text.slice(start, end), line: line.number, column: offset + 1 };
}

export function detectLanguageId(path: string): IdeLanguageId | null {
  const clean = String(path || '').trim().toLowerCase();
  const base = clean.split(/[\\/]/).pop() || clean;
  if (base === 'pom.xml' || base.endsWith('.xml') || base.endsWith('.svg') || base.endsWith('.xsd') || base.endsWith('.xsl') || base.endsWith('.plist')) return 'xml';
  if (base === 'dockerfile' || base.startsWith('dockerfile.')) return 'dockerfile';
  if (base === 'makefile' || base === 'gnumakefile' || base === 'mvnw' || base === 'gradlew') return 'shell';
  if (base === '.gitignore' || base === '.gitattributes' || base === '.dockerignore' || base === '.editorconfig' || base === '.npmrc' || base.startsWith('.env')) return 'toml';
  if (base === 'go.mod' || base === 'go.sum') return 'go';
  if (base === 'cargo.toml' || base === 'cargo.lock' || base === 'pyproject.toml') return 'toml';
  if (base === '.eslintrc' || base === '.prettierrc') return 'json';
  const dot = base.lastIndexOf('.');
  if (dot < 0) return null;
  const ext = base.slice(dot + 1);
  if (ext === 'java') return 'java';
  if (ext === 'ts' || ext === 'mts' || ext === 'cts') return 'typescript';
  if (ext === 'tsx') return 'tsx';
  if (ext === 'js' || ext === 'mjs' || ext === 'cjs') return 'javascript';
  if (ext === 'jsx') return 'jsx';
  if (ext === 'py' || ext === 'pyi') return 'python';
  if (ext === 'go') return 'go';
  if (ext === 'rs') return 'rust';
  if (['c', 'h', 'cc', 'cpp', 'cxx', 'hpp', 'hh'].includes(ext)) return 'cpp';
  if (ext === 'css' || ext === 'scss' || ext === 'less') return 'css';
  if (ext === 'html' || ext === 'htm' || ext === 'xhtml' || ext === 'vue' || ext === 'svelte' || ext === 'astro') return 'html';
  if (['json', 'jsonc', 'jsonl', 'ndjson', 'geojson', 'ipynb'].includes(ext)) return 'json';
  if (ext === 'md' || ext === 'markdown' || ext === 'mdx') return 'markdown';
  if (ext === 'sql') return 'sql';
  if (ext === 'yml' || ext === 'yaml') return 'yaml';
  if (['sh', 'bash', 'zsh', 'fish', 'ps1', 'psm1', 'bat', 'cmd'].includes(ext)) return 'shell';
  if (['toml', 'ini', 'conf', 'cfg', 'properties', 'env'].includes(ext)) return 'toml';
  if (ext === 'diff' || ext === 'patch') return 'diff';
  if (ext === 'log') return 'log';
  if (ext === 'kt' || ext === 'kts') return 'kotlin';
  if (ext === 'cs') return 'csharp';
  if (ext === 'swift') return 'swift';
  if (ext === 'dart') return 'dart';
  if (ext === 'rb') return 'ruby';
  if (ext === 'php') return 'php';
  if (ext === 'proto') return 'protobuf';
  if (ext === 'graphql' || ext === 'gql') return 'graphql';
  if (ext === 'prisma') return 'prisma';
  if (ext === 'tf' || ext === 'hcl' || ext === 'tfvars') return 'hcl';
  if (ext === 'lua') return 'lua';
  if (ext === 'mmd' || ext === 'mermaid') return 'mermaid';
  if (ext === 'scala' || ext === 'groovy' || ext === 'gradle') return 'java';
  if (ext === 'csv' || ext === 'tsv') return null;
  return null;
}

async function importLanguage(id: IdeLanguageId): Promise<Extension | null> {
  try {
    switch (id) {
      case 'java': return (await import('@codemirror/lang-java')).java();
      case 'typescript': return (await import('@codemirror/lang-javascript')).javascript({ typescript: true });
      case 'tsx': return (await import('@codemirror/lang-javascript')).javascript({ typescript: true, jsx: true });
      case 'javascript': return (await import('@codemirror/lang-javascript')).javascript();
      case 'jsx': return (await import('@codemirror/lang-javascript')).javascript({ jsx: true });
      case 'python': return (await import('@codemirror/lang-python')).python();
      case 'go': return (await import('@codemirror/lang-go')).go();
      case 'rust': return (await import('@codemirror/lang-rust')).rust();
      case 'cpp': return (await import('@codemirror/lang-cpp')).cpp();
      case 'css': return (await import('@codemirror/lang-css')).css();
      case 'html': return (await import('@codemirror/lang-html')).html();
      case 'json': return (await import('@codemirror/lang-json')).json();
      case 'markdown': return (await import('@codemirror/lang-markdown')).markdown();
      case 'sql': return (await import('@codemirror/lang-sql')).sql();
      case 'xml': return (await import('@codemirror/lang-xml')).xml();
      case 'yaml': return (await import('@codemirror/lang-yaml')).yaml();
      default: return buildStreamLanguageExtension(id);
    }
  } catch (error) {
    void error;
    return null;
  }
}

export function loadLanguageExtension(path: string): Promise<Extension | null> {
  const id = detectLanguageId(path);
  if (!id) return Promise.resolve(null);
  const cached = LANGUAGE_CACHE.get(id);
  if (cached) return cached;
  const loader = importLanguage(id);
  LANGUAGE_CACHE.set(id, loader);
  return loader;
}

/** 100% 语义 Token 语法高亮（自动跟随 Pilot light/dark 主题，保证 WCAG AA 对比度）。 */
export const pilotHighlightStyle = HighlightStyle.define([
  { tag: [tags.keyword, tags.controlKeyword, tags.moduleKeyword, tags.definitionKeyword], color: 'var(--status-violet-ink)', fontWeight: '500' },
  { tag: [tags.operatorKeyword, tags.modifier, tags.self], color: 'var(--status-violet-ink)' },
  { tag: [tags.comment, tags.lineComment, tags.blockComment, tags.docComment], color: 'var(--ink-tertiary)', fontStyle: 'italic' },
  { tag: [tags.string, tags.docString, tags.character, tags.attributeValue], color: 'var(--ft-doc)' },
  { tag: [tags.number, tags.integer, tags.float, tags.bool, tags.null, tags.atom, tags.regexp], color: 'var(--ft-data)' },
  { tag: [tags.typeName, tags.className, tags.namespace, tags.annotation, tags.macroName], color: 'var(--ft-image)' },
  { tag: [tags.function(tags.variableName), tags.function(tags.propertyName), tags.definition(tags.variableName)], color: 'var(--ft-code)' },
  { tag: [tags.propertyName, tags.attributeName, tags.labelName], color: 'var(--ink-primary)' },
  { tag: [tags.tagName, tags.link, tags.heading], color: 'var(--accent-primary)', fontWeight: '600' },
  { tag: [tags.operator, tags.punctuation, tags.bracket, tags.brace, tags.paren, tags.squareBracket], color: 'var(--ink-secondary)' },
  { tag: [tags.inserted], color: 'var(--status-ok-ink)' },
  { tag: [tags.deleted, tags.invalid], color: 'var(--status-danger-ink)' },
  { tag: [tags.changed], color: 'var(--status-warn-ink)' },
  { tag: [tags.emphasis], fontStyle: 'italic' },
  { tag: [tags.strong], fontWeight: '600' }
]);

/** 100% Pilot 语义变量驱动的 CodeMirror 6 编辑器主题（零硬编码色值、零强制覆盖）。 */
export function createPilotEditorTheme(): Extension {
  return [
    EditorView.theme({
      '&': { height: '100%', backgroundColor: 'var(--surface-canvas)', color: 'var(--ink-primary)', fontFamily: 'var(--font-mono)', fontSize: 'var(--text-md)' },
      '&.cm-focused': { outline: 'none' },
      '.cm-scroller': { fontFamily: 'var(--font-mono)', lineHeight: '1.6', overflow: 'auto' },
      '.cm-content': { caretColor: 'var(--accent-primary)', paddingBlock: 'var(--space-2)' },
      '.cm-cursor, .cm-dropCursor': { borderLeftColor: 'var(--accent-primary)', borderLeftWidth: '2px' },
      '&.cm-focused > .cm-scroller > .cm-selectionLayer .cm-selectionBackground, .cm-selectionBackground, .cm-content ::selection': {
        backgroundColor: 'color-mix(in srgb, var(--accent-primary) 22%, transparent)'
      },
      '.cm-activeLine': { backgroundColor: 'color-mix(in srgb, var(--surface-hover) 90%, transparent)' },
      '.cm-gutters': { backgroundColor: 'var(--surface-subtle)', color: 'var(--ink-tertiary)', borderRight: '1px solid var(--border-subtle)', userSelect: 'none' },
      '.cm-activeLineGutter': { backgroundColor: 'var(--surface-active)', color: 'var(--ink-primary)' },
      '.cm-lineNumbers .cm-gutterElement': { paddingInline: 'var(--space-2) var(--space-1)', minWidth: '34px', fontSize: 'var(--text-xs)', cursor: 'pointer' },
      '.cm-foldGutter .cm-gutterElement': { paddingInline: 'var(--space-1)', color: 'var(--ink-tertiary)' },
      '.cm-matchingBracket, .cm-nonmatchingBracket': { backgroundColor: 'var(--accent-surface)', outline: '1px solid var(--accent-border)', borderRadius: '2px' },
      '.cm-selectionMatch': { backgroundColor: 'color-mix(in srgb, var(--accent-primary) 14%, transparent)' },
      '.cm-panels': { backgroundColor: 'var(--surface-subtle)', color: 'var(--ink-primary)', borderTop: '1px solid var(--border-subtle)', borderBottom: '1px solid var(--border-subtle)', zIndex: '5' },
      '.cm-search': { display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 'var(--space-1)', padding: 'var(--space-1) var(--space-2)', fontFamily: 'var(--font-sans)', fontSize: 'var(--text-sm)' },
      '.cm-search input[name="search"], .cm-search input[name="replace"]': { boxSizing: 'border-box', width: 'clamp(96px, 15vw, 180px)', height: 'var(--control-sm)', padding: '0 var(--space-2)', backgroundColor: 'var(--surface-canvas)', color: 'var(--ink-primary)', border: '1px solid var(--border-default)', borderRadius: 'var(--radius-xs)', fontSize: 'var(--text-sm)' },
      '.cm-search input[name="search"]:focus, .cm-search input[name="replace"]:focus': { outline: 'none', borderColor: 'var(--border-focus)', boxShadow: 'var(--focus-shadow)' },
      '.cm-search label': { display: 'inline-flex', alignItems: 'center', gap: '2px', color: 'var(--ink-secondary)', whiteSpace: 'nowrap', fontSize: 'var(--text-xs)' },
      '.cm-search label input': { accentColor: 'var(--accent-primary)' },
      '.cm-search button, .cm-search button[name="close"]': { backgroundImage: 'none', backgroundColor: 'var(--surface-canvas)', color: 'var(--ink-primary)', border: '1px solid var(--border-default)', borderRadius: 'var(--radius-xs)', padding: '2px var(--space-2)', fontSize: 'var(--text-xs)', cursor: 'pointer' },
      '.cm-search button:hover': { backgroundColor: 'var(--surface-hover)', borderColor: 'var(--border-strong)' },
      '.cm-tooltip': { backgroundColor: 'var(--surface-popover)', color: 'var(--ink-primary)', border: '1px solid var(--border-default)', borderRadius: 'var(--radius-sm)', boxShadow: 'var(--shadow-pop)', fontFamily: 'var(--font-sans)', fontSize: 'var(--text-sm)' },
      '.cm-diagnostic': { padding: 'var(--space-1) var(--space-2)', borderLeft: '3px solid var(--border-default)' },
      '.cm-diagnostic-error': { borderLeftColor: 'var(--status-danger-ink)', backgroundColor: 'var(--status-danger-bg)' },
      '.cm-diagnostic-warning': { borderLeftColor: 'var(--status-warn-ink)', backgroundColor: 'var(--status-warn-bg)' },
      '.cm-diagnostic-info': { borderLeftColor: 'var(--accent-primary)', backgroundColor: 'var(--accent-surface-solid)' },
      '.cm-lintRange-error': { textDecorationLine: 'underline', textDecorationStyle: 'wavy', textDecorationColor: 'var(--status-danger-ink)', backgroundImage: 'none' },
      '.cm-lintRange-warning': { textDecorationLine: 'underline', textDecorationStyle: 'wavy', textDecorationColor: 'var(--status-warn-ink)', backgroundImage: 'none' },
      '.cm-lintRange-info, .cm-lintRange-hint': { textDecorationLine: 'underline', textDecorationStyle: 'dotted', textDecorationColor: 'var(--accent-primary)', backgroundImage: 'none' },
      '.cm-ide-paused-line': { backgroundColor: 'color-mix(in srgb, var(--status-warn-ink) 16%, var(--surface-canvas))', boxShadow: 'inset 3px 0 0 var(--status-warn-ink)' },
      '.cm-changedLine': { backgroundColor: 'color-mix(in srgb, var(--status-ok-ink) 10%, var(--surface-canvas))' },
      '.cm-changedText': { backgroundColor: 'var(--diff-word-add-bg)' },
      '.cm-deletedChunk': { backgroundColor: 'color-mix(in srgb, var(--status-danger-ink) 10%, var(--surface-canvas))' },
      '.cm-deletedChunk .cm-changedText': { backgroundColor: 'var(--diff-word-del-bg)' },
      '.cm-merge-revert button, .cm-chunkButtons button': {
        backgroundColor: 'var(--surface-popover)',
        color: 'var(--ink-primary)',
        border: '1px solid var(--border-default)',
        borderRadius: 'var(--radius-xs)',
        fontFamily: 'var(--font-sans)',
        fontSize: 'var(--text-xs)',
        padding: '2px var(--space-2)',
        cursor: 'pointer'
      },
      '.cm-merge-revert button:hover, .cm-chunkButtons button:hover': {
        backgroundColor: 'var(--surface-hover)',
        borderColor: 'var(--border-strong)'
      }
    }),
    syntaxHighlighting(pilotHighlightStyle)
  ];
}

class BreakpointMarker extends GutterMarker {
  readonly spec: BreakpointSpec;
  constructor(spec: BreakpointSpec) { super(); this.spec = spec; }

  override eq(other: GutterMarker): boolean {
    if (!(other instanceof BreakpointMarker)) return false;
    const a = this.spec;
    const b = other.spec;
    return a.line === b.line && a.enabled === b.enabled && a.condition === b.condition
      && a.logMessage === b.logMessage && a.verified === b.verified;
  }

  override toDOM(): HTMLElement {
    const el = document.createElement('span');
    const isLogpoint = Boolean(this.spec.logMessage);
    const isConditional = Boolean(this.spec.condition);
    const classes = ['ide-bp-dot'];
    if (!this.spec.enabled) classes.push('is-disabled');
    else if (isLogpoint) classes.push('is-logpoint');
    else if (isConditional) classes.push('is-conditional');
    el.className = classes.join(' ');
    if (isConditional && !isLogpoint) el.textContent = '?';
    const parts = [`第 ${this.spec.line} 行断点`];
    if (!this.spec.enabled) parts.push('已禁用');
    if (this.spec.condition) parts.push(`条件: ${this.spec.condition}`);
    if (this.spec.logMessage) parts.push(`日志: ${this.spec.logMessage}`);
    parts.push('点击移除 · 右键或 Shift+点击编辑条件');
    el.title = parts.join(' · ');
    return el;
  }
}

class BreakpointSpacerMarker extends GutterMarker {
  override toDOM(): HTMLElement {
    const el = document.createElement('span');
    el.className = 'ide-bp-spacer';
    return el;
  }
}

const bpSpacer = new BreakpointSpacerMarker();
export const setBreakpointsEffect = StateEffect.define<readonly BreakpointSpec[]>();

function buildBreakpointSet(doc: Text, list: readonly BreakpointSpec[]): RangeSet<GutterMarker> {
  if (doc.lines === 0 || list.length === 0) return RangeSet.empty;
  const sorted = [...list].sort((a, b) => a.line - b.line);
  const ranges = [];
  const seen = new Set<number>();
  for (const bp of sorted) {
    if (!Number.isFinite(bp.line) || bp.line < 1 || bp.line > doc.lines) continue;
    const lineNo = Math.trunc(bp.line);
    if (seen.has(lineNo)) continue;
    seen.add(lineNo);
    ranges.push(new BreakpointMarker(bp).range(doc.line(lineNo).from));
  }
  return RangeSet.of(ranges, true);
}

export const breakpointsField = StateField.define<RangeSet<GutterMarker>>({
  create: () => RangeSet.empty,
  update(value, tr) {
    let next = tr.docChanged ? value.map(tr.changes) : value;
    for (const effect of tr.effects) {
      if (effect.is(setBreakpointsEffect)) next = buildBreakpointSet(tr.state.doc, effect.value);
    }
    return next;
  }
});

export function resolveBreakpointPopoverAnchor(
  hostRect: { top: number; left: number; width: number; height: number },
  targetRect: { top?: number; bottom: number; left: number; height?: number },
  pointer?: { clientX?: number; clientY?: number }
): { top: number; left: number } {
  const targetHeight = targetRect.height ?? (targetRect.top != null ? targetRect.bottom - targetRect.top : 0);
  const usePointerY = targetHeight > 48 && pointer?.clientY != null && Number.isFinite(pointer.clientY);
  const rawTop = usePointerY ? pointer!.clientY! - hostRect.top + 8 : targetRect.bottom - hostRect.top + 4;
  const rawLeft = usePointerY && pointer?.clientX != null && Number.isFinite(pointer.clientX)
    ? pointer.clientX - hostRect.left + 12
    : targetRect.left - hostRect.left + 20;
  const maxTop = hostRect.height > 260
    ? hostRect.height - 236
    : hostRect.height - Math.min(236, Math.max(0, hostRect.height - 16));
  const maxLeft = hostRect.width > 330
    ? hostRect.width - 316
    : hostRect.width - Math.min(316, Math.max(0, hostRect.width - 16));
  return {
    top: Math.max(8, Math.min(rawTop, maxTop)),
    left: Math.max(8, Math.min(rawLeft, maxLeft))
  };
}

function createBreakpointGutterDomHandlers(handlers?: BreakpointGutterHandlers) {
  const resolveAnchor = (view: EditorView, event: Event) => {
    const hostRect = view.dom.getBoundingClientRect();
    const target = event.target instanceof HTMLElement ? event.target.getBoundingClientRect() : hostRect;
    const mouse = event as Partial<MouseEvent>;
    return resolveBreakpointPopoverAnchor(hostRect, target, {
      clientX: typeof mouse.clientX === 'number' ? mouse.clientX : undefined,
      clientY: typeof mouse.clientY === 'number' ? mouse.clientY : undefined
    });
  };
  return {
    mousedown(view: EditorView, line: { from: number }, event: Event) {
      if (!handlers) return false;
      const mouse = event as MouseEvent;
      if (mouse.button !== 0 || mouse.metaKey || mouse.ctrlKey || mouse.altKey) return false;
      const lineNo = view.state.doc.lineAt(line.from).number;
      mouse.preventDefault();
      if (mouse.shiftKey) {
        handlers.onEdit(lineNo, resolveAnchor(view, event));
        return true;
      }
      handlers.onToggle(lineNo);
      return true;
    },
    contextmenu(view: EditorView, line: { from: number }, event: Event) {
      if (!handlers) return false;
      event.preventDefault();
      handlers.onEdit(view.state.doc.lineAt(line.from).number, resolveAnchor(view, event));
      return true;
    }
  };
}

export function createBreakpointGutterExtension(handlers?: BreakpointGutterHandlers): Extension {
  return [
    breakpointsField,
    gutter({
      class: 'cm-ide-bp-gutter',
      renderEmptyElements: true,
      markers: (view) => view.state.field(breakpointsField),
      initialSpacer: () => bpSpacer,
      domEventHandlers: createBreakpointGutterDomHandlers(handlers)
    })
  ];
}

export const setPausedLineEffect = StateEffect.define<number | null>();
const pausedLineDeco = Decoration.line({ attributes: { class: 'cm-ide-paused-line' } });

export const pausedLineField = StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update(value, tr) {
    let next = tr.docChanged ? value.map(tr.changes) : value;
    for (const effect of tr.effects) {
      if (!effect.is(setPausedLineEffect)) continue;
      if (effect.value == null || !Number.isFinite(effect.value) || tr.state.doc.lines === 0) {
        next = Decoration.none;
      } else {
        const clamped = Math.min(tr.state.doc.lines, Math.max(1, Math.trunc(effect.value)));
        next = Decoration.set([pausedLineDeco.range(tr.state.doc.line(clamped).from)]);
      }
    }
    return next;
  },
  provide: (field) => EditorView.decorations.from(field)
});

export function createPausedLineExtension(): Extension {
  return pausedLineField;
}

export function toCodeMirrorDiagnostics(doc: Text, diagnostics: readonly IdeDiagnostic[]): Diagnostic[] {
  if (doc.lines === 0 || diagnostics.length === 0) return [];
  const out: Diagnostic[] = [];
  for (const item of diagnostics) {
    const startLineNo = Math.min(doc.lines, Math.max(1, Math.trunc(item.line || 1)));
    const startLine = doc.line(startLineNo);
    const colOffset = item.column != null && item.column > 1 ? Math.trunc(item.column - 1) : 0;
    const from = Math.min(startLine.to, startLine.from + colOffset);
    let to = from;
    if (item.endLine != null && item.endLine >= startLineNo) {
      const endLine = doc.line(Math.min(doc.lines, Math.trunc(item.endLine)));
      const endColOffset = item.endColumn != null && item.endColumn > 0 ? Math.trunc(item.endColumn - 1) : endLine.length;
      to = Math.min(endLine.to, endLine.from + endColOffset);
    } else if (item.endColumn != null && item.endColumn > (item.column ?? 1)) {
      to = Math.min(startLine.to, startLine.from + Math.trunc(item.endColumn - 1));
    } else {
      to = startLine.to > from ? startLine.to : Math.min(doc.length, from + 1);
    }
    const severity: IdeDiagnosticSeverity = item.severity;
    out.push({
      from: Math.max(0, Math.min(from, doc.length)),
      to: Math.max(Math.min(from, doc.length), Math.min(to, doc.length)),
      severity,
      message: item.message,
      source: item.source
    });
  }
  return out;
}

export function createIdeBaseReadonlyExtensions(
  languageCompartment: Compartment,
  indentCompartment?: Compartment,
  initialIndentSpec?: IndentSpec
): Extension[] {
  const indentExt = createIndentSpecExtension(initialIndentSpec ?? DEFAULT_INDENT_SPEC);
  return [
    lineNumbers(),
    highlightSpecialChars(),
    createIdeCodeFoldingExtension(),
    foldGutter(),
    createPilotEditorTheme(),
    languageCompartment.of([]),
    indentCompartment ? indentCompartment.of(indentExt) : indentExt,
    createIndentGuidesExtension(),
    EditorState.readOnly.of(true),
    EditorView.editable.of(false)
  ];
}

export function createIdeEditableExtensions(options: {
  keymapScheme: IdeKeymapScheme;
  readOnly: boolean;
  wordWrap?: boolean;
  languageCompartment: Compartment;
  readOnlyCompartment: Compartment;
  wordWrapCompartment?: Compartment;
  indentCompartment?: Compartment;
  initialIndentSpec?: IndentSpec;
  breakpointHandlers: BreakpointGutterHandlers;
  navHandlers: IdeEditorNavHandlers;
  onGutterRun?: (payload: GutterRunClickPayload) => void;
  docRender?: { langId?: string | null; enabled?: boolean; markerRules?: readonly IdeDocMarkerRule[]; onToggleGlobal?: () => void; onMarkerClick?: (tag: string) => void };
  hunkReviewHandlers?: InlineHunkReviewHandlers;
  lspHandlers?: IdeLspExtensionHandlers;
  extra: Extension[];
}): Extension[] {
  const { keymapScheme: scheme, navHandlers } = options;
  const navBindings = buildIdeEditorKeyBindings(scheme, navHandlers);
  const runnableAttrExt = EditorView.editorAttributes.from(gutterRunnablesField, (set) => ({
    class: set.size > 0 ? 'cm-has-runnables' : 'cm-no-runnables'
  }));
  const wrapExtension = options.wordWrap ? EditorView.lineWrapping : [];
  const wrapExt = options.wordWrapCompartment ? options.wordWrapCompartment.of(wrapExtension) : wrapExtension;
  const indentBase = createIndentSpecExtension(options.initialIndentSpec ?? DEFAULT_INDENT_SPEC);
  const indentExt = options.indentCompartment ? options.indentCompartment.of(indentBase) : indentBase;
  const docRenderExt = createDocCommentRenderExtension({
    initialLangId: options.docRender?.langId ?? null,
    initialEnabled: options.docRender?.enabled ?? false,
    initialMarkerRules: options.docRender?.markerRules,
    onToggleGlobal: options.docRender?.onToggleGlobal,
    onMarkerClick: options.docRender?.onMarkerClick
  }).extension;
  return [
    createBreakpointGutterExtension(options.breakpointHandlers),
    lineNumbers({ domEventHandlers: createBreakpointGutterDomHandlers(options.breakpointHandlers) }),
    createGutterRunExtension(options.onGutterRun),
    runnableAttrExt,
    docRenderExt,
    highlightActiveLineGutter(),
    highlightSpecialChars(),
    history(),
    createIdeCodeFoldingExtension(),
    foldGutter(),
    drawSelection(),
    dropCursor(),
    EditorState.allowMultipleSelections.of(true),
    indentExt,
    indentOnInput(),
    createIndentGuidesExtension(),
    bracketMatching(),
    createAutoBracketsExtension(),
    highlightActiveLine(),
    highlightSelectionMatches(),
    search({ top: true }),
    linter(null),
    lintGutter(),
    createPausedLineExtension(),
    createInlineHunkReviewExtension(options.hunkReviewHandlers),
    createIdeLspExtension(options.lspHandlers),
    createPilotEditorTheme(),
    options.languageCompartment.of([]),
    options.readOnlyCompartment.of([
      EditorState.readOnly.of(options.readOnly),
      EditorView.editable.of(!options.readOnly)
    ]),
    wrapExt,
    createWinAltJSelectNextExtension(scheme),
    createSmartIndentExtension(),
    Prec.high(keymap.of(navBindings)),
    keymap.of([...defaultKeymap, ...historyKeymap, ...searchKeymap, ...foldKeymap, ...lintKeymap]),
    ...options.extra
  ];
}
