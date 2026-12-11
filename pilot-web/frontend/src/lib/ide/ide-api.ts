import { apiJson } from '../../api.js';

export type SearchEverywhereScope = 'all' | 'files' | 'symbols';

export interface SearchEverywhereItem {
  kind: 'file' | 'symbol' | 'action' | 'run';
  name: string;
  path: string;
  line?: number;
  column?: number;
  detail?: string;
  symbolKind?: string;
  score?: number;
  actionId?: string;
  configId?: string;
}

export interface SearchEverywhereResponse {
  query: string;
  scope: SearchEverywhereScope;
  items: SearchEverywhereItem[];
}

export interface OutlineSymbol {
  name: string;
  kind: string;
  line: number;
  endLine?: number;
  column?: number;
  container?: string;
  signature?: string;
  children?: OutlineSymbol[];
}

export interface DefinitionLocation {
  path: string;
  line: number;
  column?: number;
  endLine?: number;
  symbol?: string;
  preview?: string;
}

export interface ReferenceHit {
  path: string;
  line: number;
  column?: number;
  preview: string;
  symbol?: string;
}

export interface ReferencesResponse {
  symbol: string;
  items: ReferenceHit[];
}

export type IdeDiagnosticSeverity = 'error' | 'warning' | 'info' | 'hint';

export interface IdeDiagnostic {
  path: string;
  line: number;
  column?: number;
  endLine?: number;
  endColumn?: number;
  severity: IdeDiagnosticSeverity;
  message: string;
  source?: string;
  code?: string;
}

interface StacktraceFrame {
  raw: string;
  path?: string;
  line?: number;
  column?: number;
  symbol?: string;
  inWorkspace: boolean;
}

export interface StacktraceAnalysis {
  summary?: string;
  frames: StacktraceFrame[];
}

export interface RunConfig {
  id: string;
  name: string;
  kind: string;
  command: string;
  args?: string[];
  cwd?: string;
  env?: Record<string, string>;
  mainClass?: string;
  debugPort?: number;
  autoDetected?: boolean;
  readOnly?: boolean;
}

export type RunConfigInput = Omit<RunConfig, 'id'> & { id?: string };

export interface ActiveRun {
  runId: string;
  configId: string;
  name: string;
  mode: 'run' | 'debug';
  status: string;
  taskId?: string;
  debugId?: string;
  debugPort?: number;
  pid?: number;
  startedAt?: string;
  exitCode?: number | null;
}

export interface BreakpointSpec {
  path: string;
  line: number;
  enabled: boolean;
  condition?: string;
  logMessage?: string;
  verified?: boolean;
}

export type DebugControlAction =
  | 'resume'
  | 'step-over'
  | 'step-into'
  | 'step-out'
  | 'pause'
  | 'terminate';

export interface DebugSession {
  id: string;
  name?: string;
  kind?: string;
  status: string;
  port?: number;
  host?: string;
  threadId?: string | number;
  pausedPath?: string;
  pausedLine?: number;
  pausedFrameId?: string | number;
  error?: string;
}

export interface DebugLaunchPayload {
  configId?: string;
  kind?: string;
  name?: string;
  command?: string;
  cwd?: string;
  mainClass?: string;
  port?: number;
  breakpoints?: BreakpointSpec[];
}

export interface DebugAttachPayload {
  kind?: string;
  host?: string;
  port: number;
  name?: string;
  breakpoints?: BreakpointSpec[];
}

export interface DebugFrame {
  id: string | number;
  name: string;
  path?: string;
  line: number;
  column?: number;
  threadId?: string | number;
  source?: string;
}

export interface DebugVariable {
  name: string;
  value: string;
  type?: string;
  variablesReference?: string | number;
  evaluateName?: string;
}

export interface DebugEvaluateResult {
  expression: string;
  result: string;
  type?: string;
  error?: string;
}

export interface DebugAiSnapshot {
  debugId: string;
  summary: string;
  prompt: string;
  path?: string;
  line?: number;
  frames?: DebugFrame[];
  variables?: DebugVariable[];
}

type JsonRecord = Record<string, unknown>;
type SymbolTarget = { path: string; line: number; column?: number; symbol?: string };

const LONG_TIMEOUT_MS = 60000;
const ideBase = (sessionId: string) => `/api/sessions/${encodeURIComponent(sessionId)}/ide`;
const debugBase = (sessionId: string, debugId: string) =>
  `${ideBase(sessionId)}/debug/${encodeURIComponent(debugId)}`;
const normPath = (path: string) => path.replace(/\\/g, '/').replace(/^\.\//, '');
const isRecord = (v: unknown): v is JsonRecord => Boolean(v) && typeof v === 'object' && !Array.isArray(v);

function postJson<T>(url: string, body: unknown, opts?: { signal?: AbortSignal; timeoutMs?: number }) {
  return apiJson<T>(
    url,
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: opts?.signal },
    opts?.timeoutMs
  );
}

function readStr(rec: JsonRecord, ...keys: string[]): string {
  for (const key of keys) {
    const val = rec[key];
    if (typeof val === 'string' && val.length > 0) return val;
  }
  return '';
}

function readNum(rec: JsonRecord, ...keys: string[]): number | undefined {
  for (const key of keys) {
    const val = rec[key];
    if (typeof val === 'number' && Number.isFinite(val)) return val;
  }
  return undefined;
}

function readList(payload: unknown, ...keys: string[]): unknown[] {
  if (Array.isArray(payload)) return payload;
  if (!isRecord(payload)) return [];
  for (const key of keys) {
    if (Array.isArray(payload[key])) return payload[key] as unknown[];
  }
  return [];
}

function normalizeSearchItem(raw: unknown): SearchEverywhereItem | null {
  if (typeof raw === 'string') {
    const clean = normPath(raw);
    return { kind: 'file', name: clean.split('/').pop() || clean, path: clean };
  }
  if (!isRecord(raw)) return null;
  const rawKind = readStr(raw, 'kind', 'type').toLowerCase();
  let kind: SearchEverywhereItem['kind'] = 'file';
  if (['symbol', 'class', 'interface', 'method', 'function', 'enum', 'field'].includes(rawKind)) kind = 'symbol';
  else if (rawKind === 'run' || rawKind === 'config') kind = 'run';
  else if (rawKind === 'action' || rawKind === 'command') kind = 'action';
  const path = normPath(readStr(raw, 'path', 'file', 'relativePath'));
  const name = readStr(raw, 'name', 'symbol', 'label') || path.split('/').pop() || path;
  if (!name && !path) return null;
  return {
    kind, name, path,
    line: readNum(raw, 'line', 'startLine'),
    column: readNum(raw, 'column', 'col'),
    detail: readStr(raw, 'detail', 'container', 'preview', 'description') || undefined,
    symbolKind: readStr(raw, 'symbolKind', 'kind') || undefined,
    score: readNum(raw, 'score'),
    actionId: readStr(raw, 'actionId') || undefined,
    configId: readStr(raw, 'configId') || undefined
  };
}

function normalizeOutlineSymbol(raw: unknown): OutlineSymbol | null {
  if (!isRecord(raw)) return null;
  const name = readStr(raw, 'name', 'symbol');
  if (!name) return null;
  const children = Array.isArray(raw.children)
    ? raw.children.map(normalizeOutlineSymbol).filter((x): x is OutlineSymbol => x !== null)
    : [];
  return {
    name,
    kind: readStr(raw, 'kind', 'type') || 'symbol',
    line: readNum(raw, 'line', 'startLine') ?? 1,
    endLine: readNum(raw, 'endLine'),
    column: readNum(raw, 'column', 'col'),
    container: readStr(raw, 'container', 'parent') || undefined,
    signature: readStr(raw, 'signature', 'detail') || undefined,
    children: children.length > 0 ? children : undefined
  };
}

function normalizeSeverity(value: string): IdeDiagnosticSeverity {
  const lower = value.toLowerCase();
  if (lower.startsWith('err') || lower === 'fatal') return 'error';
  if (lower.startsWith('warn')) return 'warning';
  if (lower === 'hint') return 'hint';
  return 'info';
}

function normalizeDiagnostic(raw: unknown): IdeDiagnostic | null {
  if (!isRecord(raw)) return null;
  const message = readStr(raw, 'message', 'detail', 'text');
  if (!message) return null;
  return {
    path: normPath(readStr(raw, 'path', 'file', 'relativePath')),
    line: Math.max(1, readNum(raw, 'line', 'startLine') ?? 1),
    column: readNum(raw, 'column', 'startColumn', 'col'),
    endLine: readNum(raw, 'endLine'),
    endColumn: readNum(raw, 'endColumn'),
    severity: normalizeSeverity(readStr(raw, 'severity', 'level') || 'error'),
    message,
    source: readStr(raw, 'source', 'tool') || undefined,
    code: readStr(raw, 'code', 'rule') || undefined
  };
}

function normalizeDebugSession(raw: unknown): DebugSession {
  if (!isRecord(raw)) return { id: '', status: 'unknown' };
  const paused = isRecord(raw.pausedLocation) ? raw.pausedLocation : null;
  const pausedPathRaw = readStr(raw, 'pausedPath', 'path') || (paused ? readStr(paused, 'path', 'file') : '');
  return {
    id: readStr(raw, 'id', 'debugId', 'sessionId'),
    name: readStr(raw, 'name', 'label') || undefined,
    kind: readStr(raw, 'kind', 'runtime', 'type') || undefined,
    status: readStr(raw, 'status', 'state') || 'running',
    port: readNum(raw, 'port', 'debugPort'),
    host: readStr(raw, 'host') || undefined,
    threadId: (raw.threadId ?? paused?.threadId) as string | number | undefined,
    pausedPath: pausedPathRaw ? normPath(pausedPathRaw) : undefined,
    pausedLine: readNum(raw, 'pausedLine', 'line') ?? (paused ? readNum(paused, 'line') : undefined),
    pausedFrameId: (raw.pausedFrameId ?? raw.frameId ?? paused?.frameId) as string | number | undefined,
    error: readStr(raw, 'error', 'message') || undefined
  };
}

function buildSymbolQuery(params: SymbolTarget): URLSearchParams {
  const q = new URLSearchParams({ path: normPath(params.path), line: String(Math.max(1, Math.trunc(params.line))) });
  if (params.column != null && Number.isFinite(params.column)) q.set('column', String(Math.max(1, Math.trunc(params.column))));
  if (params.symbol?.trim()) q.set('symbol', params.symbol.trim());
  return q;
}

function requirePayload<T>(res: T | null, label: string): T {
  if (!res) throw new Error(`${label}失败：服务端返回空响应`);
  return res;
}

export const ideApi = {
  async searchEverywhere(
    sessionId: string,
    query: string,
    scope: SearchEverywhereScope = 'all',
    limit = 40,
    signal?: AbortSignal
  ): Promise<SearchEverywhereResponse> {
    const params = new URLSearchParams({ q: query, query, scope, limit: String(limit) });
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/search-everywhere?${params}`, { signal });
    const items = readList(raw, 'items', 'results', 'hits')
      .map(normalizeSearchItem).filter((x): x is SearchEverywhereItem => x !== null);
    if (items.length === 0 && isRecord(raw)) {
      for (const file of readList(raw, 'files')) {
        const parsed = normalizeSearchItem(file);
        if (parsed) items.push({ ...parsed, kind: 'file' });
      }
      for (const sym of readList(raw, 'symbols')) {
        const parsed = normalizeSearchItem(sym);
        if (parsed) items.push({ ...parsed, kind: 'symbol' });
      }
    }
    return { query, scope, items };
  },

  async outline(sessionId: string, path: string, signal?: AbortSignal): Promise<OutlineSymbol[]> {
    const params = new URLSearchParams({ path: normPath(path) });
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/outline?${params}`, { signal });
    return readList(raw, 'symbols', 'items', 'outline')
      .map(normalizeOutlineSymbol).filter((x): x is OutlineSymbol => x !== null);
  },

  async definition(sessionId: string, params: SymbolTarget, signal?: AbortSignal): Promise<DefinitionLocation[]> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/definition?${buildSymbolQuery(params)}`, { signal });
    const list = readList(raw, 'locations', 'definitions', 'items');
    if (list.length === 0 && isRecord(raw) && readStr(raw, 'path', 'file')) list.push(raw);
    const out: DefinitionLocation[] = [];
    for (const item of list) {
      if (!isRecord(item)) continue;
      const filePath = normPath(readStr(item, 'path', 'file', 'relativePath'));
      if (!filePath) continue;
      out.push({
        path: filePath,
        line: Math.max(1, readNum(item, 'line', 'startLine') ?? 1),
        column: readNum(item, 'column', 'col'),
        endLine: readNum(item, 'endLine'),
        symbol: readStr(item, 'symbol', 'name') || params.symbol,
        preview: readStr(item, 'preview', 'text', 'snippet') || undefined
      });
    }
    return out;
  },

  async references(sessionId: string, params: SymbolTarget, signal?: AbortSignal): Promise<ReferencesResponse> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/references?${buildSymbolQuery(params)}`, { signal });
    const list = readList(raw, 'references', 'items', 'hits', 'locations');
    const symbol = (isRecord(raw) && readStr(raw, 'symbol', 'name')) || params.symbol || '';
    const items: ReferenceHit[] = [];
    for (const entry of list) {
      if (!isRecord(entry)) continue;
      const filePath = normPath(readStr(entry, 'path', 'file', 'relativePath'));
      if (!filePath) continue;
      items.push({
        path: filePath,
        line: Math.max(1, readNum(entry, 'line', 'startLine') ?? 1),
        column: readNum(entry, 'column', 'col'),
        preview: readStr(entry, 'preview', 'text', 'lineText', 'snippet'),
        symbol: readStr(entry, 'symbol', 'name') || symbol || undefined
      });
    }
    return { symbol, items };
  },

  async diagnostics(sessionId: string, path?: string, signal?: AbortSignal): Promise<IdeDiagnostic[]> {
    const body = path ? { path: normPath(path) } : {};
    const raw = await postJson<unknown>(`${ideBase(sessionId)}/diagnostics`, body, { signal, timeoutMs: LONG_TIMEOUT_MS });
    return readList(raw, 'diagnostics', 'items', 'problems')
      .map(normalizeDiagnostic).filter((x): x is IdeDiagnostic => x !== null);
  },

  async analyzeStacktrace(sessionId: string, text: string, signal?: AbortSignal): Promise<StacktraceAnalysis> {
    const raw = await postJson<unknown>(`${ideBase(sessionId)}/analyze-stacktrace`, { text }, { signal });
    const frames: StacktraceFrame[] = [];
    for (const item of readList(raw, 'frames', 'items', 'locations')) {
      if (!isRecord(item)) continue;
      const filePath = normPath(readStr(item, 'path', 'file', 'relativePath'));
      frames.push({
        raw: readStr(item, 'raw', 'text', 'lineText') || filePath,
        path: filePath || undefined,
        line: readNum(item, 'line'),
        column: readNum(item, 'column', 'col'),
        symbol: readStr(item, 'symbol', 'method', 'function') || undefined,
        inWorkspace: item.inWorkspace === true || Boolean(filePath)
      });
    }
    return { summary: isRecord(raw) ? readStr(raw, 'summary', 'headline', 'message') || undefined : undefined, frames };
  },

  async listRunConfigs(sessionId: string, signal?: AbortSignal): Promise<{ configs: RunConfig[]; activeRuns: ActiveRun[] }> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/run-configs`, { signal });
    return {
      configs: readList(raw, 'configs', 'configurations', 'items') as RunConfig[],
      activeRuns: (isRecord(raw) ? readList(raw, 'activeRuns', 'runs') : []) as ActiveRun[]
    };
  },

  async saveRunConfig(sessionId: string, config: RunConfigInput): Promise<RunConfig> {
    return requirePayload(await postJson<RunConfig>(`${ideBase(sessionId)}/run-configs`, config), '保存运行配置');
  },

  async deleteRunConfig(sessionId: string, configId: string): Promise<void> {
    await apiJson<null>(`${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}`, { method: 'DELETE' });
  },

  async startRunConfig(sessionId: string, configId: string, opts?: { mode?: 'run' | 'debug'; debugPort?: number }): Promise<ActiveRun> {
    const url = `${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}/start`;
    return requirePayload(await postJson<ActiveRun>(url, opts ?? { mode: 'run' }, { timeoutMs: LONG_TIMEOUT_MS }), '启动运行配置');
  },

  async restartRunConfig(sessionId: string, configId: string): Promise<ActiveRun> {
    const url = `${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}/restart`;
    return requirePayload(await postJson<ActiveRun>(url, {}, { timeoutMs: LONG_TIMEOUT_MS }), '重启运行配置');
  },

  async stopRunConfig(sessionId: string, configId: string): Promise<ActiveRun | null> {
    return postJson<ActiveRun>(`${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}/stop`, {});
  },

  async listDebugSessions(sessionId: string, signal?: AbortSignal): Promise<DebugSession[]> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/debug/sessions`, { signal });
    return readList(raw, 'sessions', 'items').map(normalizeDebugSession).filter((s) => Boolean(s.id));
  },

  async launchDebug(sessionId: string, payload: DebugLaunchPayload): Promise<DebugSession> {
    return normalizeDebugSession(await postJson<unknown>(`${ideBase(sessionId)}/debug/launch`, payload, { timeoutMs: LONG_TIMEOUT_MS }));
  },

  async attachDebug(sessionId: string, payload: DebugAttachPayload): Promise<DebugSession> {
    return normalizeDebugSession(await postJson<unknown>(`${ideBase(sessionId)}/debug/attach`, payload, { timeoutMs: LONG_TIMEOUT_MS }));
  },

  async getDebugState(sessionId: string, debugId: string, signal?: AbortSignal): Promise<DebugSession> {
    return normalizeDebugSession(await apiJson<unknown>(debugBase(sessionId, debugId), { signal }));
  },

  debugEventsUrl(sessionId: string, debugId: string): string {
    return `${debugBase(sessionId, debugId)}/events`;
  },

  async syncBreakpoints(sessionId: string, debugId: string, path: string, breakpoints: BreakpointSpec[]): Promise<BreakpointSpec[]> {
    const raw = await postJson<unknown>(`${debugBase(sessionId, debugId)}/breakpoints`, { path: normPath(path), breakpoints });
    const list = readList(raw, 'breakpoints', 'items');
    return list.length > 0 ? (list as BreakpointSpec[]) : breakpoints;
  },

  async debugAction(sessionId: string, debugId: string, action: DebugControlAction): Promise<DebugSession | null> {
    const raw = await postJson<unknown>(`${debugBase(sessionId, debugId)}/${action}`, {});
    return raw ? normalizeDebugSession(raw) : null;
  },

  async debugFrames(sessionId: string, debugId: string, threadId?: string | number): Promise<DebugFrame[]> {
    const suffix = threadId != null && String(threadId).trim() ? `?threadId=${encodeURIComponent(String(threadId))}` : '';
    const raw = await apiJson<unknown>(`${debugBase(sessionId, debugId)}/frames${suffix}`);
    return readList(raw, 'frames', 'stackFrames', 'items') as DebugFrame[];
  },

  async debugVariables(sessionId: string, debugId: string, frameId: string | number, variablesReference?: string | number): Promise<DebugVariable[]> {
    const params = new URLSearchParams({ frameId: String(frameId) });
    if (variablesReference != null) params.set('variablesReference', String(variablesReference));
    const raw = await apiJson<unknown>(`${debugBase(sessionId, debugId)}/variables?${params}`);
    return readList(raw, 'variables', 'items') as DebugVariable[];
  },

  async debugEvaluate(sessionId: string, debugId: string, frameId: string | number, expression: string): Promise<DebugEvaluateResult> {
    const raw = await postJson<unknown>(`${debugBase(sessionId, debugId)}/evaluate`, { frameId, expression });
    if (!isRecord(raw)) return { expression, result: '' };
    return {
      expression,
      result: readStr(raw, 'result', 'value'),
      type: readStr(raw, 'type') || undefined,
      error: readStr(raw, 'error') || undefined
    };
  },

  async debugAiSnapshot(sessionId: string, debugId: string, frameId?: string | number): Promise<DebugAiSnapshot> {
    const suffix = frameId != null ? `?frameId=${encodeURIComponent(String(frameId))}` : '';
    const raw = await apiJson<unknown>(`${debugBase(sessionId, debugId)}/ai-snapshot${suffix}`);
    if (!isRecord(raw)) return { debugId, summary: '', prompt: '' };
    const pathRaw = readStr(raw, 'path', 'file');
    return {
      debugId: readStr(raw, 'debugId') || debugId,
      summary: readStr(raw, 'summary', 'headline'),
      prompt: readStr(raw, 'prompt', 'markdown', 'text', 'summary'),
      path: pathRaw ? normPath(pathRaw) : undefined,
      line: readNum(raw, 'line'),
      frames: readList(raw, 'frames') as DebugFrame[],
      variables: readList(raw, 'variables') as DebugVariable[]
    };
  }
};
