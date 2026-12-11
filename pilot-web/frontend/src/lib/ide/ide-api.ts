import { apiJson } from '../../api.js';
import type * as IdeTypes from './ide-types.js';

export type * from './ide-types.js';

type ActiveRun = IdeTypes.ActiveRun;
type BreakpointSpec = IdeTypes.BreakpointSpec;
type DebugAiSnapshot = IdeTypes.DebugAiSnapshot;
type DebugAttachPayload = IdeTypes.DebugAttachPayload;
type DebugControlAction = IdeTypes.DebugControlAction;
type DebugEvaluateResult = IdeTypes.DebugEvaluateResult;
type DebugFrame = IdeTypes.DebugFrame;
type DebugLaunchPayload = IdeTypes.DebugLaunchPayload;
type DebugSession = IdeTypes.DebugSession;
type DebugVariable = IdeTypes.DebugVariable;
type DefinitionLocation = IdeTypes.DefinitionLocation;
type IdeDiagnostic = IdeTypes.IdeDiagnostic;
type IdeDiagnosticSeverity = IdeTypes.IdeDiagnosticSeverity;
type OutlineSymbol = IdeTypes.OutlineSymbol;
type ReferenceHit = IdeTypes.ReferenceHit;
type ReferencesResponse = IdeTypes.ReferencesResponse;
type RunConfig = IdeTypes.RunConfig;
type RunConfigInput = IdeTypes.RunConfigInput;
type SearchEverywhereItem = IdeTypes.SearchEverywhereItem;
type SearchEverywhereResponse = IdeTypes.SearchEverywhereResponse;
type SearchEverywhereScope = IdeTypes.SearchEverywhereScope;
type StacktraceAnalysis = IdeTypes.StacktraceAnalysis;

type JsonRecord = Record<string, unknown>;
type SymbolTarget = { path: string; line: number; column?: number; symbol?: string };
type StartRunOpts = { mode?: 'run' | 'debug'; debugPort?: number };

const LONG_TIMEOUT_MS = 60000;
const SYMBOL_KINDS = new Set([
  'symbol', 'class', 'interface', 'record', 'struct', 'trait', 'type',
  'method', 'constructor', 'function', 'enum', 'field', 'property', 'const', 'variable'
]);
const ideBase = (sessionId: string) => `/api/sessions/${encodeURIComponent(sessionId)}/ide`;
const debugBase = (sessionId: string, debugId: string) => `${ideBase(sessionId)}/debug/${encodeURIComponent(debugId)}`;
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

function normalizeRuntimeWire(raw?: string): string | undefined {
  const lower = String(raw || '').trim().toLowerCase();
  if (!lower) return undefined;
  if (['java', 'jvm', 'jdwp', 'jdi', 'java_jdi', 'java-jdi'].includes(lower)) return 'java';
  if (['node', 'nodejs', 'js', 'javascript', 'ts', 'typescript', 'node_inspector', 'node-inspector', 'cdp', 'v8'].includes(lower)) {
    return 'node';
  }
  return lower;
}

function toWireBreakpointSpec(bp: BreakpointSpec) {
  return {
    line: Math.max(1, Math.trunc(bp.line)),
    ...(bp.condition?.trim() ? { condition: bp.condition.trim() } : {}),
    ...(bp.logMessage?.trim() ? { logMessage: bp.logMessage.trim() } : {}),
    enabled: bp.enabled !== false
  };
}

function groupInitialBreakpoints(
  grouped?: Record<string, BreakpointSpec[]>,
  flat?: BreakpointSpec[]
): Record<string, ReturnType<typeof toWireBreakpointSpec>[]> | undefined {
  const out: Record<string, ReturnType<typeof toWireBreakpointSpec>[]> = {};
  if (grouped) {
    for (const [rawPath, list] of Object.entries(grouped)) {
      const clean = normPath(rawPath);
      if (!clean || !Array.isArray(list)) continue;
      const items = list.filter((bp) => bp.enabled !== false).map(toWireBreakpointSpec);
      if (items.length > 0) out[clean] = items;
    }
  }
  if (flat) {
    for (const bp of flat) {
      if (bp.enabled === false) continue;
      const clean = normPath(bp.path);
      if (!clean) continue;
      (out[clean] ??= []).push(toWireBreakpointSpec(bp));
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

function normalizeSearchItem(raw: unknown): SearchEverywhereItem | null {
  if (typeof raw === 'string') {
    const clean = normPath(raw);
    return { kind: 'file', name: clean.split('/').pop() || clean, path: clean };
  }
  if (!isRecord(raw)) return null;
  const rawType = readStr(raw, 'type').toLowerCase();
  const rawKind = readStr(raw, 'kind').toLowerCase();
  let kind: SearchEverywhereItem['kind'] = 'file';
  if (rawType === 'symbol' || (!rawType && SYMBOL_KINDS.has(rawKind))) kind = 'symbol';
  else if (rawType === 'run' || rawKind === 'run' || rawKind === 'config') kind = 'run';
  else if (rawType === 'action' || rawKind === 'action' || rawKind === 'command') kind = 'action';
  const path = normPath(readStr(raw, 'path', 'file', 'relativePath'));
  const name = readStr(raw, 'name', 'symbol', 'label') || path.split('/').pop() || path;
  if (!name && !path) return null;
  return {
    kind, name, path,
    line: readNum(raw, 'line', 'startLine'),
    column: readNum(raw, 'column', 'col'),
    detail: readStr(raw, 'detail', 'containerName', 'container', 'signature', 'preview', 'description') || undefined,
    symbolKind: kind === 'symbol' ? (readStr(raw, 'symbolKind', 'kind') || undefined) : undefined,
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
    container: readStr(raw, 'containerName', 'container', 'parent') || undefined,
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

function normalizeActiveRun(
  raw: unknown,
  fallbackConfigId = '',
  fallbackMode: 'run' | 'debug' = 'run',
  nameByConfig?: Map<string, string>
): ActiveRun | null {
  if (!isRecord(raw)) return null;
  const taskId = readStr(raw, 'taskId', 'id');
  const configId = readStr(raw, 'configId') || fallbackConfigId;
  const runId = readStr(raw, 'runId') || taskId || configId;
  if (!runId && !configId) return null;
  const modeRaw = readStr(raw, 'mode').toLowerCase();
  return {
    runId, configId,
    name: readStr(raw, 'name') || nameByConfig?.get(configId) || configId,
    mode: modeRaw === 'debug' ? 'debug' : fallbackMode,
    status: readStr(raw, 'status') || 'RUNNING',
    taskId: taskId || undefined,
    debugId: readStr(raw, 'debugId') || undefined,
    debugKind: readStr(raw, 'debugKind') || undefined,
    debugPort: readNum(raw, 'debugPort', 'port'),
    pid: readNum(raw, 'pid'),
    startedAt: readStr(raw, 'startedAt') || undefined,
    exitCode: typeof raw.exitCode === 'number' ? raw.exitCode : null
  };
}

/** 统一解包后端 `StartRunResult { configId, mode, runs }` 或单条 `ActiveRun`。 */
export function extractNormalizedRuns(
  raw: unknown,
  fallbackConfigId = '',
  fallbackMode: 'run' | 'debug' = 'run',
  nameByConfig?: Map<string, string>
): ActiveRun[] {
  if (!isRecord(raw)) return [];
  const mode = readStr(raw, 'mode').toLowerCase() === 'debug' ? 'debug' : fallbackMode;
  const topCfg = readStr(raw, 'configId') || fallbackConfigId;
  if (Array.isArray(raw.runs)) {
    return raw.runs
      .map((item) => normalizeActiveRun(item, topCfg, mode, nameByConfig))
      .filter((x): x is ActiveRun => x !== null);
  }
  const single = normalizeActiveRun(raw, topCfg, mode, nameByConfig);
  return single ? [single] : [];
}

function normalizeDebugFrame(raw: unknown, idx = 0): DebugFrame | null {
  if (!isRecord(raw)) return null;
  const id = (raw.frameId ?? raw.id ?? idx) as string | number;
  const pathRaw = readStr(raw, 'sourcePath', 'path', 'file');
  return {
    id,
    name: readStr(raw, 'name', 'method', 'function') || `frame#${idx}`,
    path: pathRaw ? normPath(pathRaw) : undefined,
    line: Math.max(0, readNum(raw, 'line') ?? 0),
    column: readNum(raw, 'column', 'col'),
    threadId: raw.threadId as string | number | undefined,
    source: readStr(raw, 'source', 'className') || undefined,
    inProject: typeof raw.inProject === 'boolean' ? raw.inProject : undefined
  };
}

function normalizeDebugVariable(raw: unknown): DebugVariable | null {
  if (!isRecord(raw)) return null;
  const name = readStr(raw, 'name');
  if (!name) return null;
  const value = typeof raw.value === 'string' ? raw.value : String(raw.value ?? '');
  return {
    name, value,
    type: readStr(raw, 'type') || undefined,
    variablesReference: (raw.variablesReference as string | number | undefined) ?? undefined,
    expandable: typeof raw.expandable === 'boolean' ? raw.expandable : undefined,
    evaluateName: readStr(raw, 'evaluateName') || undefined
  };
}

function normalizeDebugSession(raw: unknown): DebugSession {
  if (!isRecord(raw)) return { id: '', status: 'unknown' };
  const base = isRecord(raw.summary) ? raw.summary : raw;
  let paused: JsonRecord | null = null;
  if (isRecord(base.currentLocation)) paused = base.currentLocation;
  else if (isRecord(base.pausedLocation)) paused = base.pausedLocation;
  else if (isRecord(base.location)) paused = base.location;
  const pausedPathRaw = readStr(base, 'pausedPath', 'path') || (paused ? readStr(paused, 'sourcePath', 'path', 'file') : '');
  return {
    id: readStr(base, 'debugId', 'id', 'sessionId'),
    name: readStr(base, 'label', 'name') || undefined,
    kind: readStr(base, 'runtime', 'kind', 'type') || undefined,
    status: readStr(base, 'state', 'status').toLowerCase() || 'running',
    port: readNum(base, 'port', 'debugPort'),
    host: readStr(base, 'host') || undefined,
    threadId: (base.currentThreadId ?? base.threadId ?? paused?.threadId) as string | number | undefined,
    pausedPath: pausedPathRaw ? normPath(pausedPathRaw) : undefined,
    pausedLine: readNum(base, 'pausedLine', 'line') ?? (paused ? readNum(paused, 'line') : undefined),
    pausedFrameId: (base.pausedFrameId ?? base.frameId ?? paused?.frameId ?? paused?.id) as string | number | undefined,
    error: readStr(base, 'error', 'message') || undefined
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
    const frames = [];
    for (const item of readList(raw, 'frames', 'items', 'locations')) {
      if (!isRecord(item)) continue;
      const filePath = normPath(readStr(item, 'path', 'file', 'relativePath'));
      let inWorkspace = Boolean(filePath);
      if (typeof item.inProject === 'boolean') inWorkspace = item.inProject;
      else if (typeof item.inWorkspace === 'boolean') inWorkspace = item.inWorkspace;
      frames.push({
        raw: readStr(item, 'raw', 'text', 'lineText') || filePath,
        path: filePath || undefined,
        line: readNum(item, 'line'),
        column: readNum(item, 'column', 'col'),
        symbol: readStr(item, 'symbol', 'method', 'function') || undefined,
        inWorkspace
      });
    }
    return { summary: isRecord(raw) ? readStr(raw, 'summary', 'headline', 'message') || undefined : undefined, frames };
  },

  async listRunConfigs(sessionId: string, signal?: AbortSignal): Promise<{ configs: RunConfig[]; activeRuns: ActiveRun[] }> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/run-configs`, { signal });
    const configs = readList(raw, 'configs', 'configurations', 'items') as RunConfig[];
    const nameByConfig = new Map(configs.map((c) => [c.id, c.name]));
    const activeRuns = (isRecord(raw) ? readList(raw, 'activeRuns', 'runs') : [])
      .map((item) => normalizeActiveRun(item, '', 'run', nameByConfig))
      .filter((x): x is ActiveRun => x !== null);
    return { configs, activeRuns };
  },

  async saveRunConfig(sessionId: string, config: RunConfigInput): Promise<RunConfig> {
    const body = { ...config, workdir: config.workdir ?? config.cwd ?? '' };
    return requirePayload(await postJson<RunConfig>(`${ideBase(sessionId)}/run-configs`, body), '保存运行配置');
  },

  async deleteRunConfig(sessionId: string, configId: string): Promise<void> {
    await apiJson<null>(`${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}`, { method: 'DELETE' });
  },

  async startRunConfig(sessionId: string, configId: string, opts?: StartRunOpts): Promise<unknown> {
    const url = `${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}/start`;
    return requirePayload(await postJson<unknown>(url, opts ?? { mode: 'run' }, { timeoutMs: LONG_TIMEOUT_MS }), '启动运行配置');
  },

  async restartRunConfig(sessionId: string, configId: string, opts?: StartRunOpts): Promise<unknown> {
    const url = `${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}/restart`;
    return requirePayload(await postJson<unknown>(url, opts ?? {}, { timeoutMs: LONG_TIMEOUT_MS }), '重启运行配置');
  },

  async stopRunConfig(sessionId: string, configId: string): Promise<ActiveRun[]> {
    const raw = await postJson<unknown>(`${ideBase(sessionId)}/run-configs/${encodeURIComponent(configId)}/stop`, {});
    if (isRecord(raw) && Array.isArray(raw.stoppedRuns)) {
      return raw.stoppedRuns.map((item) => normalizeActiveRun(item, configId)).filter((x): x is ActiveRun => x !== null);
    }
    const single = normalizeActiveRun(raw, configId);
    return single ? [single] : [];
  },

  async listDebugSessions(sessionId: string, signal?: AbortSignal): Promise<DebugSession[]> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/debug/sessions`, { signal });
    return readList(raw, 'sessions', 'items').map(normalizeDebugSession).filter((s) => Boolean(s.id));
  },

  async launchDebug(sessionId: string, payload: DebugLaunchPayload): Promise<DebugSession> {
    const wire = {
      runtime: normalizeRuntimeWire(payload.runtime ?? payload.kind) ?? (payload.mainClass ? 'java' : 'node'),
      mainClass: payload.mainClass || undefined,
      classpath: payload.classpath || undefined,
      script: payload.script || undefined,
      workdir: payload.workdir ?? payload.cwd ?? undefined,
      args: payload.args,
      vmArgs: payload.vmArgs,
      env: payload.env,
      stopOnEntry: payload.stopOnEntry,
      initialBreakpoints: groupInitialBreakpoints(payload.initialBreakpoints, payload.breakpoints),
      timeoutMs: payload.timeoutMs
    };
    return normalizeDebugSession(await postJson<unknown>(`${ideBase(sessionId)}/debug/launch`, wire, { timeoutMs: LONG_TIMEOUT_MS }));
  },

  async attachDebug(sessionId: string, payload: DebugAttachPayload): Promise<DebugSession> {
    const wire = {
      runtime: normalizeRuntimeWire(payload.runtime ?? payload.kind) ?? (payload.port === 9229 ? 'node' : 'java'),
      host: payload.host || '127.0.0.1',
      port: payload.port,
      timeoutMs: payload.timeoutMs,
      initialBreakpoints: groupInitialBreakpoints(payload.initialBreakpoints, payload.breakpoints)
    };
    return normalizeDebugSession(await postJson<unknown>(`${ideBase(sessionId)}/debug/attach`, wire, { timeoutMs: LONG_TIMEOUT_MS }));
  },

  async getDebugState(sessionId: string, debugId: string, signal?: AbortSignal): Promise<DebugSession> {
    return normalizeDebugSession(await apiJson<unknown>(debugBase(sessionId, debugId), { signal }));
  },

  async getDebugDetail(sessionId: string, debugId: string, signal?: AbortSignal): Promise<{
    session: DebugSession;
    recentOutput: Array<{ seq: number; stream: string; text: string }>;
  }> {
    const raw = await apiJson<unknown>(debugBase(sessionId, debugId), { signal });
    const recentOutput: Array<{ seq: number; stream: string; text: string }> = [];
    for (const item of readList(raw, 'recentOutput')) {
      if (!isRecord(item)) continue;
      const text = readStr(item, 'text');
      if (text) recentOutput.push({ seq: readNum(item, 'seq') ?? 0, stream: readStr(item, 'stream') || 'stdout', text });
    }
    return { session: normalizeDebugSession(raw), recentOutput };
  },

  debugEventsUrl(sessionId: string, debugId: string): string {
    return `${debugBase(sessionId, debugId)}/events`;
  },

  async syncBreakpoints(sessionId: string, debugId: string, path: string, breakpoints: BreakpointSpec[]): Promise<BreakpointSpec[]> {
    const cleanPath = normPath(path);
    const wireBps = breakpoints.map(toWireBreakpointSpec);
    const raw = await postJson<unknown>(`${debugBase(sessionId, debugId)}/breakpoints`, { path: cleanPath, breakpoints: wireBps });
    const returned = readList(raw, 'breakpoints', 'items');
    if (returned.length === 0) return breakpoints;
    const byLine = new Map<number, boolean>();
    for (const item of returned) {
      if (!isRecord(item)) continue;
      const line = readNum(item, 'line');
      if (line != null && typeof item.verified === 'boolean') byLine.set(line, item.verified);
    }
    return breakpoints.map((bp) => (byLine.has(bp.line) ? { ...bp, path: cleanPath, verified: byLine.get(bp.line) } : bp));
  },

  async debugAction(sessionId: string, debugId: string, action: DebugControlAction): Promise<DebugSession | null> {
    const raw = await postJson<unknown>(`${debugBase(sessionId, debugId)}/${action}`, {});
    return raw ? normalizeDebugSession(raw) : null;
  },

  async debugFrames(sessionId: string, debugId: string, threadId?: string | number): Promise<DebugFrame[]> {
    const suffix = threadId != null && String(threadId).trim() ? `?threadId=${encodeURIComponent(String(threadId))}` : '';
    const raw = await apiJson<unknown>(`${debugBase(sessionId, debugId)}/frames${suffix}`);
    return readList(raw, 'frames', 'stackFrames', 'items')
      .map((item, idx) => normalizeDebugFrame(item, idx))
      .filter((x): x is DebugFrame => x !== null);
  },

  async debugVariables(sessionId: string, debugId: string, frameId: string | number, variablesReference?: string | number): Promise<DebugVariable[]> {
    const params = new URLSearchParams({ frameId: String(frameId) });
    if (variablesReference != null) params.set('variablesReference', String(variablesReference));
    const raw = await apiJson<unknown>(`${debugBase(sessionId, debugId)}/variables?${params}`);
    return readList(raw, 'variables', 'items')
      .map(normalizeDebugVariable)
      .filter((x): x is DebugVariable => x !== null);
  },

  async debugEvaluate(sessionId: string, debugId: string, frameId: string | number, expression: string): Promise<DebugEvaluateResult> {
    const raw = await postJson<unknown>(`${debugBase(sessionId, debugId)}/evaluate`, { frameId: String(frameId), expression });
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
    const loc = isRecord(raw.location) ? raw.location : null;
    const pathRaw = readStr(raw, 'path', 'file') || (loc ? readStr(loc, 'sourcePath', 'path', 'file') : '');
    const line = readNum(raw, 'line') ?? (loc ? readNum(loc, 'line') : undefined);
    const frames = readList(raw, 'callStack', 'frames')
      .map((item, idx) => normalizeDebugFrame(item, idx))
      .filter((x): x is DebugFrame => x !== null);
    const variables = readList(raw, 'locals', 'variables')
      .map(normalizeDebugVariable)
      .filter((x): x is DebugVariable => x !== null);
    const summary = readStr(raw, 'summary', 'headline')
      || (pathRaw && line ? `${readStr(raw, 'reason') || 'paused'} @ ${normPath(pathRaw)}:${line}` : readStr(raw, 'reason'));
    return {
      debugId: readStr(raw, 'debugId') || debugId,
      summary,
      prompt: readStr(raw, 'prompt', 'markdown', 'text', 'summary'),
      path: pathRaw ? normPath(pathRaw) : undefined,
      line,
      frames,
      variables
    };
  }
};
