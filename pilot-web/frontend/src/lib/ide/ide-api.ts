import { ApiError, apiJson } from '../../api.js';
import {
  extractNormalizedRuns, groupInitialBreakpoints, isRecord, normalizeActiveRun,
  normalizeDebugFrame, normalizeDebugSession, normalizeDebugVariable, normalizeDiagnostic,
  normalizeOutlineSymbol, normalizeRuntimeWire, normalizeSearchItem, normPath,
  readList, readNum, readStr, toWireBreakpointSpec
} from './ide-api-normalizers.js';
import type {
  ActiveRun, BreakpointSpec, DebugAiSnapshot, DebugAttachPayload,
  DebugControlAction, DebugEvaluateResult, DebugFrame, DebugLaunchPayload,
  DebugSession, DebugVariable, DefinitionLocation, FindInFilesResponse,
  FsMutationResult, IdeDiagnostic, OutlineSymbol, ReferenceHit,
  ReferencesResponse, RunConfig, RunConfigInput, SearchEverywhereItem,
  SearchEverywhereResponse, SearchEverywhereScope, StacktraceAnalysis, TextSearchMatch
} from './ide-types.js';

export type * from './ide-types.js';
export { extractNormalizedRuns };

type SymbolTarget = { path: string; line: number; column?: number; symbol?: string; content?: string };
type StartRunOpts = { mode?: 'run' | 'debug'; debugPort?: number };

const LONG_TIMEOUT_MS = 60000;
const ideBase = (sessionId: string) => `/api/sessions/${encodeURIComponent(sessionId)}/ide`;
const debugBase = (sessionId: string, debugId: string) => `${ideBase(sessionId)}/debug/${encodeURIComponent(debugId)}`;

function postJson<T>(url: string, body: unknown, opts?: { signal?: AbortSignal; timeoutMs?: number }) {
  return apiJson<T>(
    url,
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: opts?.signal },
    opts?.timeoutMs
  );
}

function buildSymbolQuery(params: SymbolTarget): URLSearchParams {
  const q = new URLSearchParams({ path: normPath(params.path), line: String(Math.max(1, Math.trunc(params.line))) });
  if (params.column != null && Number.isFinite(params.column)) q.set('column', String(Math.max(1, Math.trunc(params.column))));
  if (params.symbol?.trim()) q.set('symbol', params.symbol.trim());
  return q;
}

function isLegacyMethodFallback(error: unknown): boolean {
  let status = 0;
  if (error instanceof ApiError) status = error.status;
  else if (typeof error === 'object' && error !== null && 'status' in error) status = Number((error as { status?: unknown }).status);
  return status === 404 || status === 405;
}

async function requestSymbolEndpoint(
  endpointUrl: string,
  params: SymbolTarget,
  signal?: AbortSignal
): Promise<unknown> {
  if (params.content !== undefined) {
    const body = {
      path: normPath(params.path),
      line: Math.max(1, Math.trunc(params.line)),
      ...(params.column != null && Number.isFinite(params.column) ? { column: Math.max(1, Math.trunc(params.column)) } : {}),
      ...(params.symbol?.trim() ? { symbol: params.symbol.trim() } : {}),
      content: params.content
    };
    try {
      return await postJson<unknown>(endpointUrl, body, { signal });
    } catch (error) {
      if (signal?.aborted || !isLegacyMethodFallback(error)) throw error;
    }
  }
  return apiJson<unknown>(`${endpointUrl}?${buildSymbolQuery(params)}`, { signal });
}

const requirePayload = <T,>(res: T | null, label: string): T => {
  if (!res) throw new Error(`${label}失败：服务端返回空响应`);
  return res;
};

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
    const raw = await requestSymbolEndpoint(`${ideBase(sessionId)}/definition`, params, signal);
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
    const raw = await requestSymbolEndpoint(`${ideBase(sessionId)}/references`, params, signal);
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
  },

  async findInFiles(
    sessionId: string,
    query: string,
    opts?: { caseSensitive?: boolean; wholeWord?: boolean; regex?: boolean; glob?: string; limit?: number; signal?: AbortSignal }
  ): Promise<FindInFilesResponse> {
    const params = new URLSearchParams({ q: query });
    if (opts?.caseSensitive) params.set('caseSensitive', 'true');
    if (opts?.wholeWord) params.set('wholeWord', 'true');
    if (opts?.regex) params.set('regex', 'true');
    if (opts?.glob?.trim()) params.set('glob', opts.glob.trim());
    if (opts?.limit != null) params.set('limit', String(opts.limit));
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/find-in-files?${params}`, { signal: opts?.signal });
    const items: TextSearchMatch[] = readList(raw, 'items')
      .filter(isRecord)
      .map((entry): TextSearchMatch | null => {
        const filePath = normPath(readStr(entry, 'path'));
        if (!filePath) return null;
        return {
          path: filePath,
          line: Math.max(1, readNum(entry, 'line') ?? 1),
          column: Math.max(1, readNum(entry, 'column') ?? 1),
          matchLength: Math.max(1, readNum(entry, 'matchLength') ?? 1),
          lineText: readStr(entry, 'lineText'),
          beforeLines: Array.isArray(entry.beforeLines) ? entry.beforeLines.map(String) : [],
          afterLines: Array.isArray(entry.afterLines) ? entry.afterLines.map(String) : []
        };
      })
      .filter((x): x is TextSearchMatch => x !== null);
    const rec = isRecord(raw) ? raw : {};
    return {
      query: readStr(rec, 'query') || query,
      totalMatches: readNum(rec, 'totalMatches') ?? items.length,
      fileCount: readNum(rec, 'fileCount') ?? new Set(items.map((x) => x.path)).size,
      truncated: Boolean(rec.truncated),
      items
    };
  },

  async createPath(sessionId: string, path: string, directory: boolean): Promise<FsMutationResult> {
    return requirePayload(
      await postJson<FsMutationResult>(`${ideBase(sessionId)}/fs/create`, { path: normPath(path), directory }),
      directory ? '新建目录' : '新建文件'
    );
  },

  async renamePath(sessionId: string, fromPath: string, toPath: string): Promise<FsMutationResult> {
    return requirePayload(
      await postJson<FsMutationResult>(`${ideBase(sessionId)}/fs/rename`, { fromPath: normPath(fromPath), toPath: normPath(toPath) }),
      '重命名'
    );
  },

  async deletePath(sessionId: string, path: string): Promise<FsMutationResult> {
    return requirePayload(
      await postJson<FsMutationResult>(`${ideBase(sessionId)}/fs/delete`, { path: normPath(path) }),
      '删除路径'
    );
  },

  async inspectPort(sessionId: string, port: number): Promise<{ occupied: boolean; port: number; pid?: number; processName?: string; selfProcess?: boolean }> {
    const raw = await apiJson<Record<string, unknown>>(`${ideBase(sessionId)}/run-configs/port/${Math.trunc(port)}`);
    return {
      occupied: Boolean(raw?.occupied),
      port: typeof raw?.port === 'number' ? raw.port : port,
      pid: typeof raw?.pid === 'number' ? raw.pid : undefined,
      processName: typeof raw?.processName === 'string' ? raw.processName : undefined,
      selfProcess: Boolean(raw?.selfProcess)
    };
  },

  async releasePort(sessionId: string, port: number): Promise<{ port: number; released: boolean; pid: number; processName: string; message: string }> {
    const raw = await postJson<Record<string, unknown>>(`${ideBase(sessionId)}/run-configs/port/${Math.trunc(port)}/release`, {});
    return {
      port: typeof raw?.port === 'number' ? raw.port : port,
      released: Boolean(raw?.released),
      pid: typeof raw?.pid === 'number' ? raw.pid : -1,
      processName: typeof raw?.processName === 'string' ? raw.processName : '',
      message: typeof raw?.message === 'string' ? raw.message : ''
    };
  },

  async lspStatus(sessionId: string): Promise<Array<{ language: string; status: string; installHint: string }>> {
    const raw = await apiJson<unknown>(`${ideBase(sessionId)}/lsp/status`);
    return readList(raw, 'servers').filter(isRecord).map((item) => ({
      language: readStr(item, 'language'),
      status: readStr(item, 'status'),
      installHint: readStr(item, 'installHint')
    })).filter((s) => Boolean(s.language));
  },

  async lspHover(
    sessionId: string,
    params: { path: string; line: number; column: number; content?: string }
  ): Promise<{ available: boolean; engine: string; language: string; contents: string }> {
    const raw = await postJson<Record<string, unknown>>(`${ideBase(sessionId)}/lsp/hover`, {
      ...params, path: normPath(params.path)
    });
    return {
      available: Boolean(raw?.available),
      engine: typeof raw?.engine === 'string' ? raw.engine : 'none',
      language: typeof raw?.language === 'string' ? raw.language : '',
      contents: typeof raw?.contents === 'string' ? raw.contents : ''
    };
  },

  async lspCodeActions(
    sessionId: string,
    params: { path: string; line: number; column: number; endLine?: number; endColumn?: number; content?: string }
  ): Promise<{ available: boolean; language: string; actions: Array<{ title: string; kind: string; isPreferred: boolean; edits: Array<{ startLine: number; startColumn: number; endLine: number; endColumn: number; newText: string }> }> }> {
    const raw = await postJson<Record<string, unknown>>(`${ideBase(sessionId)}/lsp/code-actions`, {
      ...params, path: normPath(params.path)
    });
    const list = readList(raw, 'actions').filter(isRecord).map((act) => ({
      title: readStr(act, 'title'),
      kind: readStr(act, 'kind'),
      isPreferred: Boolean(act.isPreferred),
      edits: readList(act, 'edits').filter(isRecord).map((e) => ({
        startLine: readNum(e, 'startLine') ?? 1,
        startColumn: readNum(e, 'startColumn') ?? 1,
        endLine: readNum(e, 'endLine') ?? 1,
        endColumn: readNum(e, 'endColumn') ?? 1,
        newText: typeof e.newText === 'string' ? e.newText : ''
      }))
    })).filter((act) => Boolean(act.title) && act.edits.length > 0);
    return {
      available: Boolean(raw?.available),
      language: typeof raw?.language === 'string' ? raw.language : '',
      actions: list
    };
  },

  async lspLiveDiagnostics(
    sessionId: string,
    params: { path: string; content?: string }
  ): Promise<{ available: boolean; language: string; items: IdeDiagnostic[] }> {
    const raw = await postJson<Record<string, unknown>>(`${ideBase(sessionId)}/lsp/diagnostics`, {
      path: normPath(params.path), content: params.content
    });
    return {
      available: Boolean(raw?.available),
      language: typeof raw?.language === 'string' ? raw.language : '',
      items: readList(raw, 'items').map(normalizeDiagnostic).filter((x): x is IdeDiagnostic => x !== null)
    };
  }
};
