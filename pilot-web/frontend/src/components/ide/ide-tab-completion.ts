import { EditorState, Prec, StateEffect, StateField, type Extension, type TransactionSpec } from '@codemirror/state';
import { Decoration, EditorView, ViewPlugin, WidgetType, keymap, type ViewUpdate } from '@codemirror/view';
import { apiJson } from '../../api.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';

export interface IdeCompletionPrefs {
  enabled: boolean;
  model: string;
}

const COMPLETION_PREFS_KEY = 'pilot.ide.completion.prefs.v1';

export function readIdeCompletionPrefs(): IdeCompletionPrefs {
  try {
    const raw = safeLocalStorage().getItem(COMPLETION_PREFS_KEY);
    if (!raw) return { enabled: true, model: '' };
    const parsed = JSON.parse(raw) as Partial<IdeCompletionPrefs> | null;
    return {
      enabled: parsed?.enabled !== false,
      model: typeof parsed?.model === 'string' ? parsed.model.trim() : ''
    };
  } catch {
    return { enabled: true, model: '' };
  }
}

export function writeIdeCompletionPrefs(prefs: IdeCompletionPrefs): void {
  try {
    safeLocalStorage().trySetItem(COMPLETION_PREFS_KEY, JSON.stringify({
      enabled: prefs.enabled !== false,
      model: (prefs.model || '').trim()
    }));
  } catch (err) {
    console.debug('[ide-completion-prefs]', err);
  }
}

interface GhostTextState { pos: number; text: string }
interface GhostCommandTarget { readonly state: EditorState; dispatch(spec: TransactionSpec): void }

interface TabCompletionRequest {
  workspace?: string;
  path: string;
  language: string;
  prefix: string;
  suffix: string;
  cursorLine: number;
  cursorColumn: number;
  maxLines: number;
  model?: string;
}

interface TabCompletionResponse {
  completion?: string;
  model?: string;
  cached?: boolean;
  latencyMs?: number;
  status?: string;
}

interface TabCompletionOptions {
  sessionId?: string | null;
  workspace?: string;
  path: string;
  language?: string | null;
  enabled?: boolean | (() => boolean);
  model?: string | (() => string);
  onResult?: (meta: { model: string; latencyMs: number; cached: boolean; status: string }) => void;
  debounceMs?: number;
  maxLines?: number;
  requestTimeoutMs?: number;
  fetcher?: (url: string, body: TabCompletionRequest, signal: AbortSignal) => Promise<TabCompletionResponse | null>;
}

const DEFAULT_DEBOUNCE_MS = 320;
const DEFAULT_MAX_LINES = 12;
const DEFAULT_TIMEOUT_MS = 8000;
const MAX_PREFIX_CHARS = 4000;
const MAX_SUFFIX_CHARS = 1500;
const NEXT_CHUNK_RE = /^([ \t]*(?:[\p{L}\p{N}_$]+|[^\s\p{L}\p{N}_$]+)|[ \t]+)/u;

class GhostTextWidget extends WidgetType {
  readonly text: string;
  constructor(text: string) { super(); this.text = text; }

  override eq(other: WidgetType): boolean {
    return other instanceof GhostTextWidget && other.text === this.text;
  }

  override toDOM(): HTMLElement {
    const el = document.createElement('span');
    el.className = 'cm-pilot-ghost-text';
    el.setAttribute('aria-hidden', 'true');
    el.textContent = this.text;
    return el;
  }

  override ignoreEvent(): boolean { return true; }
}

const ghostTextTheme = EditorView.baseTheme({
  '.cm-pilot-ghost-text': {
    color: 'var(--ink-tertiary)',
    fontStyle: 'italic',
    fontFamily: 'var(--font-mono)',
    opacity: '0.78',
    whiteSpace: 'pre',
    pointerEvents: 'none',
    userSelect: 'none'
  }
});

/** 更新或清空编辑器内联 Ghost Text 补全预测。 */
export const setGhostTextEffect = StateEffect.define<GhostTextState | null>();

/** 持有当前光标处的 Ghost Text 状态：文档变更或光标移离时自动清空，除非显式通过 effect 更新。 */
export const ghostTextField = StateField.define<GhostTextState | null>({
  create: () => null,
  update(value, tr) {
    for (const effect of tr.effects) {
      if (effect.is(setGhostTextEffect)) {
        const next = effect.value;
        if (!next || !next.text || next.pos < 0 || next.pos > tr.state.doc.length) return null;
        return { pos: next.pos, text: next.text };
      }
    }
    if (!value || tr.docChanged) return null;
    const main = tr.state.selection.main;
    if (!main.empty || main.head !== value.pos) return null;
    return value;
  },
  provide: (field) => EditorView.decorations.from(field, (ghost) => {
    if (!ghost || !ghost.text) return Decoration.none;
    return Decoration.set([
      Decoration.widget({ widget: new GhostTextWidget(ghost.text), side: 1 }).range(ghost.pos)
    ]);
  })
});

function activeGhostAtCursor(state: EditorState): GhostTextState | null {
  const ghost = state.field(ghostTextField, false);
  if (!ghost || !ghost.text) return null;
  const main = state.selection.main;
  if (!main.empty || main.head !== ghost.pos) return null;
  return ghost;
}

function matchFirstLineChunkLength(text: string): number {
  const nl = text.indexOf('\n');
  const firstLine = nl >= 0 ? text.slice(0, nl) : text;
  const match = NEXT_CHUNK_RE.exec(firstLine);
  return match && match[1].length > 0 ? match[1].length : firstLine.length;
}

/** 切分下一个可按词/按行接受的补全片段（供 Mod-ArrowRight 渐进采纳）。 */
export function extractNextAcceptChunk(ghostText: string): { accepted: string; remaining: string } {
  if (!ghostText) return { accepted: '', remaining: '' };
  if (ghostText.startsWith('\n')) {
    const rest = ghostText.slice(1);
    if (!rest || rest.startsWith('\n')) return { accepted: '\n', remaining: rest };
    const chunkLen = 1 + matchFirstLineChunkLength(rest);
    return { accepted: ghostText.slice(0, chunkLen), remaining: ghostText.slice(chunkLen) };
  }
  const chunkLen = matchFirstLineChunkLength(ghostText);
  return { accepted: ghostText.slice(0, chunkLen), remaining: ghostText.slice(chunkLen) };
}

/** 采纳全部 Ghost Text 并将光标移动到补全末尾；无激活预测时返回 false 放行默认缩进。 */
export function acceptGhostText(target: GhostCommandTarget): boolean {
  const ghost = activeGhostAtCursor(target.state);
  if (!ghost) return false;
  const endPos = ghost.pos + ghost.text.length;
  target.dispatch({
    changes: { from: ghost.pos, to: ghost.pos, insert: ghost.text },
    selection: { anchor: endPos },
    effects: setGhostTextEffect.of(null),
    userEvent: 'input.complete'
  });
  return true;
}

/** 按词/当前行片段部分采纳 Ghost Text，并更新剩余预测位置；无激活预测时返回 false。 */
export function acceptGhostWord(target: GhostCommandTarget): boolean {
  const ghost = activeGhostAtCursor(target.state);
  if (!ghost) return false;
  const { accepted, remaining } = extractNextAcceptChunk(ghost.text);
  if (!accepted) return false;
  const nextPos = ghost.pos + accepted.length;
  target.dispatch({
    changes: { from: ghost.pos, to: ghost.pos, insert: accepted },
    selection: { anchor: nextPos },
    effects: setGhostTextEffect.of(remaining ? { pos: nextPos, text: remaining } : null),
    userEvent: 'input.complete'
  });
  return true;
}

/** 取消当前 Ghost Text 预测；无激活预测时返回 false 以便 Escape 正常透传。 */
export function dismissGhostText(target: GhostCommandTarget): boolean {
  const ghost = target.state.field(ghostTextField, false);
  if (!ghost) return false;
  target.dispatch({ effects: setGhostTextEffect.of(null) });
  return true;
}

/** 根据会话 ID 构造补全端点（无会话时走草稿端点 `/api/ide/complete`）。 */
export function buildCompletionEndpoint(sessionId?: string | null): string {
  const clean = sessionId?.trim();
  return clean ? `/api/ide/sessions/${encodeURIComponent(clean)}/complete` : '/api/ide/complete';
}

const tabCompletionKeymap = Prec.high(keymap.of([
  { key: 'Tab', run: acceptGhostText },
  { key: 'Mod-ArrowRight', run: acceptGhostWord },
  { key: 'Escape', run: dismissGhostText }
]));

function isEnabled(flag: TabCompletionOptions['enabled']): boolean {
  return typeof flag === 'function' ? Boolean(flag()) : flag !== false;
}

function canRequestCompletion(view: EditorView, enabledFlag: TabCompletionOptions['enabled']): boolean {
  if (!isEnabled(enabledFlag) || view.state.readOnly || view.composing) return false;
  const main = view.state.selection.main;
  if (!main.empty || view.state.doc.length === 0) return false;
  return view.state.doc.lineAt(main.head).text.trim().length > 0;
}

function defaultFetcher(
  url: string,
  body: TabCompletionRequest,
  signal: AbortSignal,
  timeoutMs: number
): Promise<TabCompletionResponse | null> {
  return apiJson<TabCompletionResponse>(
    url,
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal },
    timeoutMs
  );
}

class TabCompletionPlugin {
  private timer: ReturnType<typeof setTimeout> | null = null;
  private controller: AbortController | null = null;
  private seq = 0;
  private readonly options: TabCompletionOptions;
  private readonly debounceMs: number;
  private readonly maxLines: number;
  private readonly timeoutMs: number;

  constructor(options: TabCompletionOptions) {
    this.options = options;
    this.debounceMs = Math.max(0, options.debounceMs ?? DEFAULT_DEBOUNCE_MS);
    this.maxLines = Math.max(1, Math.min(24, Math.trunc(options.maxLines ?? DEFAULT_MAX_LINES)));
    this.timeoutMs = Math.max(1000, options.requestTimeoutMs ?? DEFAULT_TIMEOUT_MS);
  }

  update(update: ViewUpdate): void {
    if (!isEnabled(this.options.enabled) || update.state.readOnly) {
      this.cancelPending();
      return;
    }
    if (update.docChanged) {
      this.cancelPending();
      const userTyped = update.transactions.some((tr) => tr.isUserEvent('input.type'));
      if (!userTyped || !canRequestCompletion(update.view, this.options.enabled)) return;
      const expectedSeq = this.seq;
      this.timer = setTimeout(() => {
        this.timer = null;
        void this.request(update.view, expectedSeq);
      }, this.debounceMs);
      return;
    }
    if (update.selectionSet) this.cancelPending();
  }

  destroy(): void { this.cancelPending(); }

  private cancelPending(): void {
    this.seq += 1;
    if (this.timer !== null) { clearTimeout(this.timer); this.timer = null; }
    if (this.controller !== null) { this.controller.abort(); this.controller = null; }
  }

  private async request(view: EditorView, expectedSeq: number): Promise<void> {
    if (this.seq !== expectedSeq || !canRequestCompletion(view, this.options.enabled)) return;
    const docSnapshot = view.state.doc;
    const cursorPos = view.state.selection.main.head;
    const line = docSnapshot.lineAt(cursorPos);
    const rawModel = typeof this.options.model === 'function' ? this.options.model() : (this.options.model || '');
    const preferredModel = rawModel.trim();
    const payload: TabCompletionRequest = {
      workspace: this.options.workspace || undefined,
      path: this.options.path,
      language: this.options.language || '',
      prefix: docSnapshot.sliceString(Math.max(0, cursorPos - MAX_PREFIX_CHARS), cursorPos),
      suffix: docSnapshot.sliceString(cursorPos, Math.min(docSnapshot.length, cursorPos + MAX_SUFFIX_CHARS)),
      cursorLine: line.number,
      cursorColumn: cursorPos - line.from + 1,
      maxLines: this.maxLines,
      ...(preferredModel ? { model: preferredModel } : {})
    };
    const url = buildCompletionEndpoint(this.options.sessionId);
    const controller = new AbortController();
    this.controller = controller;
    let response: TabCompletionResponse | null = null;
    try {
      response = this.options.fetcher
        ? await this.options.fetcher(url, payload, controller.signal)
        : await defaultFetcher(url, payload, controller.signal, this.timeoutMs);
    } catch (error) {
      void error;
      return;
    } finally {
      if (this.controller === controller) this.controller = null;
    }
    if (controller.signal.aborted || this.seq !== expectedSeq) return;
    if (response && this.options.onResult) {
      this.options.onResult({
        model: typeof response.model === 'string' ? response.model : preferredModel,
        latencyMs: typeof response.latencyMs === 'number' ? response.latencyMs : 0,
        cached: Boolean(response.cached),
        status: typeof response.status === 'string' ? response.status : 'ok'
      });
    }
    if (!canRequestCompletion(view, this.options.enabled) || view.state.doc !== docSnapshot) return;
    const main = view.state.selection.main;
    if (!main.empty || main.head !== cursorPos) return;
    const text = typeof response?.completion === 'string' ? response.completion : '';
    if (text) view.dispatch({ effects: setGhostTextEffect.of({ pos: cursorPos, text }) });
  }
}

/** 创建 CodeMirror 6 AI Tab 补全扩展（Ghost Text 渲染 + Tab / Mod-ArrowRight / Escape + 防抖请求）。 */
export function createTabCompletionExtension(options: TabCompletionOptions): Extension {
  return [
    ghostTextField,
    ghostTextTheme,
    tabCompletionKeymap,
    ViewPlugin.define(() => new TabCompletionPlugin(options))
  ];
}
