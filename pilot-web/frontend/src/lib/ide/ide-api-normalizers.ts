import type {
  ActiveRun, BreakpointSpec, DebugFrame, DebugSession, DebugVariable,
  IdeDiagnostic, IdeDiagnosticSeverity, OutlineSymbol, SearchEverywhereItem
} from './ide-types.js';

export type JsonRecord = Record<string, unknown>;

const SYMBOL_KINDS = new Set([
  'symbol', 'class', 'interface', 'record', 'struct', 'trait', 'type',
  'method', 'constructor', 'function', 'enum', 'field', 'property', 'const', 'variable'
]);

export const normPath = (path: string) => path.replace(/\\/g, '/').replace(/^\.\//, '');
export const isRecord = (v: unknown): v is JsonRecord => Boolean(v) && typeof v === 'object' && !Array.isArray(v);

export function readStr(rec: JsonRecord, ...keys: string[]): string {
  for (const key of keys) {
    const val = rec[key];
    if (typeof val === 'string' && val.length > 0) return val;
  }
  return '';
}

export function readNum(rec: JsonRecord, ...keys: string[]): number | undefined {
  for (const key of keys) {
    const val = rec[key];
    if (typeof val === 'number' && Number.isFinite(val)) return val;
  }
  return undefined;
}

export function readList(payload: unknown, ...keys: string[]): unknown[] {
  if (Array.isArray(payload)) return payload;
  if (!isRecord(payload)) return [];
  for (const key of keys) {
    if (Array.isArray(payload[key])) return payload[key] as unknown[];
  }
  return [];
}

export function normalizeRuntimeWire(raw?: string): string | undefined {
  const lower = String(raw || '').trim().toLowerCase();
  if (!lower) return undefined;
  if (['java', 'jvm', 'jdwp', 'jdi', 'java_jdi', 'java-jdi'].includes(lower)) return 'java';
  if (['node', 'nodejs', 'js', 'javascript', 'ts', 'typescript', 'node_inspector', 'node-inspector', 'cdp', 'v8'].includes(lower)) {
    return 'node';
  }
  return lower;
}

export function toWireBreakpointSpec(bp: BreakpointSpec) {
  return {
    line: Math.max(1, Math.trunc(bp.line)),
    ...(bp.condition?.trim() ? { condition: bp.condition.trim() } : {}),
    ...(bp.logMessage?.trim() ? { logMessage: bp.logMessage.trim() } : {}),
    enabled: bp.enabled !== false
  };
}

export function groupInitialBreakpoints(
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

export function normalizeSearchItem(raw: unknown): SearchEverywhereItem | null {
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

export function normalizeOutlineSymbol(raw: unknown): OutlineSymbol | null {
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

function readPositiveInt(value: number | undefined): number | undefined {
  if (value == null || !Number.isFinite(value)) return undefined;
  const n = Math.trunc(value);
  return n > 0 ? n : undefined;
}

export function normalizeDiagnostic(raw: unknown): IdeDiagnostic | null {
  if (!isRecord(raw)) return null;
  const message = readStr(raw, 'message', 'detail', 'text');
  if (!message) return null;
  const range = isRecord(raw.range) ? raw.range : null;
  const rangeStart = range && isRecord(range.start) ? range.start : null;
  const rangeEnd = range && isRecord(range.end) ? range.end : null;
  const lspStartLine = rangeStart ? readNum(rangeStart, 'line') : undefined;
  const lspStartCol = rangeStart ? readNum(rangeStart, 'character', 'column') : undefined;
  const lspEndLine = rangeEnd ? readNum(rangeEnd, 'line') : undefined;
  const lspEndCol = rangeEnd ? readNum(rangeEnd, 'character', 'column') : undefined;
  const line = readPositiveInt(readNum(raw, 'line', 'startLine')) ?? (lspStartLine != null ? Math.max(1, Math.trunc(lspStartLine) + 1) : 1);
  const column = readPositiveInt(readNum(raw, 'column', 'startColumn', 'col')) ?? (lspStartCol != null ? Math.max(1, Math.trunc(lspStartCol) + 1) : undefined);
  const endLine = readPositiveInt(readNum(raw, 'endLine', 'end_line')) ?? (lspEndLine != null ? Math.max(1, Math.trunc(lspEndLine) + 1) : undefined);
  const endColumn = readPositiveInt(readNum(raw, 'endColumn', 'endCol', 'end_column')) ?? (lspEndCol != null ? Math.max(1, Math.trunc(lspEndCol) + 1) : undefined);
  return {
    path: normPath(readStr(raw, 'path', 'file', 'relativePath')),
    line,
    column,
    endLine,
    endColumn,
    severity: normalizeSeverity(readStr(raw, 'severity', 'level') || 'error'),
    message,
    source: readStr(raw, 'source', 'tool') || undefined,
    code: readStr(raw, 'code', 'rule') || undefined
  };
}

export function normalizeActiveRun(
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

export function normalizeDebugFrame(raw: unknown, idx = 0): DebugFrame | null {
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

export function normalizeDebugVariable(raw: unknown): DebugVariable | null {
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

export function normalizeDebugSession(raw: unknown): DebugSession {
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
