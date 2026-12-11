import { apiJson } from '../../api.js';
import { normalizePath } from '../../lib/diff.js';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import {
  useIdeStore,
  type PausedLocation
} from '../../lib/ide/ide-store.js';
import type {
  ActiveRun,
  DebugFrame,
  DebugSession,
  DebugVariable,
  IdeDiagnostic,
  RunConfig,
  RunConfigInput,
  StacktraceAnalysis
} from '../../lib/ide/ide-api.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';

export interface ExtendedRunConfig extends RunConfig {
  debugCommand?: string;
  workdir?: string;
  debugKind?: string;
  beforeLaunchCommand?: string;
  compoundIds?: string[];
  sourceFile?: string;
  modulePath?: string;
}

export interface RunConfigFormDraft {
  id?: string;
  name: string;
  kind: string;
  command: string;
  debugCommand: string;
  debugKind: string;
  workdir: string;
  beforeLaunchCommand: string;
  compoundIds: string[];
}

export interface RichStacktraceFrame {
  raw: string;
  language?: string;
  path?: string;
  fileName?: string;
  line?: number;
  column?: number;
  symbol?: string;
  inWorkspace: boolean;
  rootCause: boolean;
}

interface RichStacktraceSnippet {
  path: string;
  focusLine: number;
  startLine: number;
  endLine: number;
  symbol?: string;
  code: string;
}

export interface RichStacktraceAnalysis {
  language: string;
  summary: string;
  causes: string[];
  frames: RichStacktraceFrame[];
  inProjectCount: number;
  snippets: RichStacktraceSnippet[];
  aiPrompt: string;
}

export interface DebugConsoleEntry {
  id: string;
  category: 'stdout' | 'stderr' | 'console' | 'system';
  text: string;
  timestamp: number;
}

interface ParsedDebugSseEvent {
  kind: 'paused' | 'resumed' | 'output' | 'terminated' | 'state' | 'breakpoint' | 'unknown';
  path?: string;
  line?: number;
  frameId?: string | number;
  threadId?: string | number;
  reason?: string;
  status?: string;
  category?: DebugConsoleEntry['category'];
  text?: string;
  error?: string;
  sessionPatch?: Partial<DebugSession>;
}

export interface IdeLayoutPrefs {
  leftWidth: number;
  bottomHeight: number;
  agentWidth: number;
  leftCollapsed: boolean;
}

export const IDE_LAYOUT_STORAGE_KEY = 'pilot.ide.layout.v1';

export const IDE_DEFAULT_LAYOUT: IdeLayoutPrefs = {
  leftWidth: 256,
  bottomHeight: 268,
  agentWidth: 390,
  leftCollapsed: false
};

export const RUN_CONFIG_KIND_OPTIONS: ReadonlyArray<{ value: string; label: string; short: string }> = [
  { value: 'spring_boot', label: 'Spring Boot', short: 'Spring' },
  { value: 'java_main', label: 'Java Main', short: 'Java' },
  { value: 'maven', label: 'Maven', short: 'Maven' },
  { value: 'gradle', label: 'Gradle', short: 'Gradle' },
  { value: 'npm', label: 'npm Script', short: 'npm' },
  { value: 'node', label: 'Node.js', short: 'Node' },
  { value: 'python', label: 'Python', short: 'Py' },
  { value: 'go', label: 'Go', short: 'Go' },
  { value: 'rust', label: 'Rust / Cargo', short: 'Rust' },
  { value: 'shell', label: 'Shell 命令', short: 'Shell' },
  { value: 'compound', label: '多模块组合 (Compound)', short: 'Compound' }
];

export const DEBUG_KIND_OPTIONS: ReadonlyArray<{ value: string; label: string }> = [
  { value: '', label: '自动推断' },
  { value: 'java_jdi', label: 'Java JDWP (JDI)' },
  { value: 'node_inspector', label: 'Node Inspector (CDP)' },
  { value: 'none', label: '不支持调试' }
];

const ACTIVE_RUN_STATUS_SET = new Set(['running', 'starting', 'stopping', 'active', 'paused']);
const JAVA_CMD_RE = /^java(?:\.exe)?\s+/i;
const NODE_CMD_RE = /^node(?:\.exe)?\s+/i;

type JsonRecord = Record<string, unknown>;
const isRecord = (v: unknown): v is JsonRecord => Boolean(v) && typeof v === 'object' && !Array.isArray(v);

function strField(rec: JsonRecord, ...keys: string[]): string {
  for (const key of keys) {
    const val = rec[key];
    if (typeof val === 'string' && val.length > 0) return val;
  }
  return '';
}

function numField(rec: JsonRecord, ...keys: string[]): number | undefined {
  for (const key of keys) {
    const val = rec[key];
    if (typeof val === 'number' && Number.isFinite(val)) return val;
  }
  return undefined;
}

export function clampPaneSize(value: number, min: number, max: number): number {
  if (!Number.isFinite(value)) return min;
  return Math.max(min, Math.min(max, Math.round(value)));
}

/** 绑定全局分栏拖拽监听并在松手/取消/卸载时自动复位光标与事件。 */
export function bindWindowPointerDrag(
  onMove: (event: PointerEvent) => void,
  onEnd: () => void
): () => void {
  const controller = new AbortController();
  document.body.classList.add('is-resizing');
  window.addEventListener('pointermove', onMove, { signal: controller.signal });
  window.addEventListener('pointerup', onEnd, { signal: controller.signal });
  window.addEventListener('pointercancel', onEnd, { signal: controller.signal });
  return () => {
    document.body.classList.remove('is-resizing');
    controller.abort();
  };
}

export function readIdeLayoutPrefs(): IdeLayoutPrefs {
  try {
    const raw = safeLocalStorage().getItem(IDE_LAYOUT_STORAGE_KEY);
    if (!raw) return { ...IDE_DEFAULT_LAYOUT };
    const parsed = JSON.parse(raw) as Partial<IdeLayoutPrefs> | null;
    if (!parsed || typeof parsed !== 'object') return { ...IDE_DEFAULT_LAYOUT };
    return {
      leftWidth: clampPaneSize(parsed.leftWidth ?? IDE_DEFAULT_LAYOUT.leftWidth, 180, 440),
      bottomHeight: clampPaneSize(parsed.bottomHeight ?? IDE_DEFAULT_LAYOUT.bottomHeight, 150, 560),
      agentWidth: clampPaneSize(parsed.agentWidth ?? IDE_DEFAULT_LAYOUT.agentWidth, 300, 640),
      leftCollapsed: Boolean(parsed.leftCollapsed)
    };
  } catch {
    return { ...IDE_DEFAULT_LAYOUT };
  }
}

export function writeIdeLayoutPrefs(prefs: IdeLayoutPrefs): void {
  try {
    safeLocalStorage().trySetItem(IDE_LAYOUT_STORAGE_KEY, JSON.stringify(prefs));
  } catch (error) {
    console.debug('[ide-layout-save]', error);
  }
}

export function formatIdeModeShortcut(platform?: string): string {
  return formatIdeShortcut('toggle-ide-mode', 'jetbrains', platform);
}

export function runConfigKindBadge(kind: string | undefined): string {
  const lower = String(kind || 'shell').toLowerCase();
  const matched = RUN_CONFIG_KIND_OPTIONS.find((item) => item.value === lower);
  return matched ? matched.short : lower || 'Run';
}

export function isActiveRunStatus(status: string | null | undefined): boolean {
  return ACTIVE_RUN_STATUS_SET.has(String(status || '').trim().toLowerCase());
}

/** 查找某个运行配置（含 Compound 复合配置的子项）对应的活跃运行任务，带环保护。 */
export function findActiveRunForConfig(
  config: ExtendedRunConfig | null | undefined,
  runningByConfig: ReadonlyMap<string, ActiveRun>,
  allConfigs: readonly ExtendedRunConfig[],
  visited: Set<string> = new Set()
): ActiveRun | null {
  if (!config || visited.has(config.id)) return null;
  const direct = runningByConfig.get(config.id);
  if (direct) return direct;
  if (String(config.kind || '').toLowerCase() !== 'compound') return null;
  visited.add(config.id);
  for (const childId of config.compoundIds ?? []) {
    const child = allConfigs.find((item) => item.id === childId);
    const match = findActiveRunForConfig(child, runningByConfig, allConfigs, visited);
    if (match) return match;
  }
  return null;
}

/** 判定某个运行配置支持的调试引擎（严格对齐后端 RunConfigurationService 逻辑）。 */
export function resolveRunDebugKind(
  config: ExtendedRunConfig | null | undefined,
  allConfigs: readonly ExtendedRunConfig[] = []
): 'java_jdi' | 'node_inspector' | 'none' {
  if (!config) return 'none';
  const kind = String(config.kind || '').toLowerCase();
  if (kind === 'compound') {
    const childIds = Array.isArray(config.compoundIds) ? config.compoundIds : [];
    for (const childId of childIds) {
      const child = allConfigs.find((item) => item.id === childId);
      if (child && child.id !== config.id) {
        const sub = resolveRunDebugKind(child);
        if (sub !== 'none') return sub;
      }
    }
    return 'none';
  }
  const explicit = String(config.debugKind || '').toLowerCase();
  if (explicit === 'java_jdi' || explicit === 'node_inspector') return explicit;
  if (explicit === 'none' && !config.debugCommand?.trim()) return 'none';
  const debugCmd = String(config.debugCommand || '');
  if (debugCmd.includes('-agentlib:jdwp')) return 'java_jdi';
  if (debugCmd.includes('--inspect')) return 'node_inspector';
  const cmd = String(config.command || '').trim();
  if (kind === 'spring_boot' && (cmd.includes('spring-boot:run') || cmd.includes('bootRun') || debugCmd.trim())) {
    return 'java_jdi';
  }
  if (kind === 'java_main' || JAVA_CMD_RE.test(cmd)) return 'java_jdi';
  if (kind === 'node' || NODE_CMD_RE.test(cmd)) return 'node_inspector';
  return 'none';
}

function normalizeActiveRunRecord(raw: unknown, fallbackConfigId = '', fallbackMode: 'run' | 'debug' = 'run'): ActiveRun | null {
  if (!isRecord(raw)) return null;
  const taskId = strField(raw, 'taskId', 'id');
  const configId = strField(raw, 'configId') || fallbackConfigId;
  const runId = strField(raw, 'runId') || taskId || configId;
  if (!runId && !configId) return null;
  const modeRaw = strField(raw, 'mode').toLowerCase();
  return {
    runId,
    configId,
    name: strField(raw, 'name') || configId,
    mode: modeRaw === 'debug' ? 'debug' : fallbackMode,
    status: strField(raw, 'status') || 'RUNNING',
    taskId: taskId || undefined,
    debugId: strField(raw, 'debugId') || undefined,
    debugKind: strField(raw, 'debugKind') || undefined,
    debugPort: numField(raw, 'debugPort', 'port'),
    pid: numField(raw, 'pid'),
    startedAt: strField(raw, 'startedAt') || undefined,
    exitCode: typeof raw.exitCode === 'number' ? raw.exitCode : null
  };
}

/** 兼容后端 StartRunResult `{ configId, mode, runs: ActiveRun[] }` 与扁平 `ActiveRun` 形态。 */
export function extractStartedRuns(raw: unknown, fallbackConfigId = '', fallbackMode: 'run' | 'debug' = 'run'): ActiveRun[] {
  if (!isRecord(raw)) return [];
  const mode = strField(raw, 'mode').toLowerCase() === 'debug' ? 'debug' : fallbackMode;
  const topConfigId = strField(raw, 'configId') || fallbackConfigId;
  if (Array.isArray(raw.runs)) {
    return raw.runs
      .map((item) => normalizeActiveRunRecord(item, topConfigId, mode))
      .filter((item): item is ActiveRun => item !== null);
  }
  const single = normalizeActiveRunRecord(raw, topConfigId, mode);
  return single ? [single] : [];
}

/** 将表单草稿构造为 RunConfigurationController.SaveRequest 兼容载荷。 */
export function buildSaveRunConfigPayload(draft: RunConfigFormDraft): RunConfigInput & Record<string, unknown> {
  const name = draft.name.trim();
  const kind = draft.kind.trim().toLowerCase() || 'shell';
  const isCompound = kind === 'compound';
  const workdir = draft.workdir.trim().replace(/\\/g, '/');
  return {
    ...(draft.id?.trim() ? { id: draft.id.trim() } : {}),
    name,
    kind,
    command: isCompound ? '' : draft.command.trim(),
    debugCommand: isCompound ? '' : draft.debugCommand.trim(),
    debugKind: isCompound ? 'none' : draft.debugKind.trim(),
    workdir,
    cwd: workdir || undefined,
    beforeLaunchCommand: isCompound ? '' : draft.beforeLaunchCommand.trim(),
    compoundIds: isCompound ? draft.compoundIds : []
  };
}

export function createEmptyRunConfigDraft(seed?: ExtendedRunConfig | null): RunConfigFormDraft {
  if (!seed) {
    return {
      name: '',
      kind: 'shell',
      command: '',
      debugCommand: '',
      debugKind: '',
      workdir: '',
      beforeLaunchCommand: '',
      compoundIds: []
    };
  }
  return {
    id: seed.autoDetected ? undefined : seed.id,
    name: seed.autoDetected ? `${seed.name} (自定义)` : seed.name,
    kind: seed.kind || 'shell',
    command: seed.command || '',
    debugCommand: seed.debugCommand || '',
    debugKind: seed.debugKind || '',
    workdir: seed.workdir ?? seed.cwd ?? '',
    beforeLaunchCommand: seed.beforeLaunchCommand || '',
    compoundIds: Array.isArray(seed.compoundIds) ? [...seed.compoundIds] : []
  };
}

/** 构造堆栈分析 AI 提示词兜底文案（优先采用后端 StackTraceAnalyzer 生成的带±20行源码上下文提示词）。 */
export function buildStacktraceFallbackPrompt(summary: string, frames: readonly RichStacktraceFrame[], rawText: string): string {
  const projectFrames = frames.filter((f) => f.inWorkspace && f.path);
  const lines = [
    '请基于以下异常堆栈定位根因，并给出最小化修复方案：',
    '',
    `## 异常摘要`,
    `- 错误头：${summary || '（无摘要）'}`
  ];
  if (projectFrames.length > 0) {
    lines.push('', `## 项目源码调用帧（共 ${projectFrames.length} 处）`);
    projectFrames.slice(0, 10).forEach((frame, idx) => {
      const loc = frame.line ? `${frame.path}:${frame.line}` : frame.path;
      const sym = frame.symbol ? ` — \`${frame.symbol}\`` : '';
      const tag = frame.rootCause ? '（根因段）' : '';
      lines.push(`${idx + 1}. \`${loc}\`${sym}${tag}`);
    });
  }
  const clipped = rawText.trim().split('\n').slice(0, 60).join('\n').slice(0, 4000);
  if (clipped) {
    lines.push('', '## 原始堆栈节选', '```text', clipped, '```');
  }
  return lines.join('\n');
}

export function normalizeRichStacktrace(raw: unknown, rawText: string): RichStacktraceAnalysis {
  const rec = isRecord(raw) ? raw : {};
  const rawFrames = Array.isArray(rec.frames) ? rec.frames : [];
  const frames: RichStacktraceFrame[] = [];
  for (const item of rawFrames) {
    if (!isRecord(item)) continue;
    const rawPath = strField(item, 'path', 'file', 'relativePath');
    const cleanPath = rawPath ? normalizePath(rawPath) : '';
    let inWorkspace = Boolean(cleanPath);
    if (typeof item.inProject === 'boolean') inWorkspace = item.inProject;
    else if (typeof item.inWorkspace === 'boolean') inWorkspace = item.inWorkspace;
    frames.push({
      raw: strField(item, 'raw', 'text', 'lineText') || cleanPath,
      language: strField(item, 'language') || undefined,
      path: cleanPath || undefined,
      fileName: strField(item, 'fileName') || undefined,
      line: numField(item, 'line'),
      column: numField(item, 'column', 'col'),
      symbol: strField(item, 'symbol', 'method', 'function') || undefined,
      inWorkspace,
      rootCause: item.rootCause === true
    });
  }
  const causes = Array.isArray(rec.causes)
    ? rec.causes.filter((c): c is string => typeof c === 'string' && c.trim().length > 0)
    : [];
  const snippets: RichStacktraceSnippet[] = Array.isArray(rec.snippets)
    ? rec.snippets
      .filter(isRecord)
      .map((s) => ({
        path: normalizePath(strField(s, 'path')),
        focusLine: numField(s, 'focusLine', 'line') ?? 1,
        startLine: numField(s, 'startLine') ?? 1,
        endLine: numField(s, 'endLine') ?? 1,
        symbol: strField(s, 'symbol') || undefined,
        code: strField(s, 'code')
      }))
      .filter((s) => Boolean(s.path && s.code))
    : [];
  const summary = strField(rec, 'summary', 'headline', 'message') || causes[0] || rawText.trim().split('\n')[0] || '';
  const language = strField(rec, 'language') || 'unknown';
  const inProjectCount = numField(rec, 'inProjectCount') ?? frames.filter((f) => f.inWorkspace).length;
  const aiPrompt = strField(rec, 'aiPrompt', 'prompt') || buildStacktraceFallbackPrompt(summary, frames, rawText);
  return { language, summary, causes, frames, inProjectCount, snippets, aiPrompt };
}

/** 调用后端 /analyze-stacktrace 并保留完整的 language / causes / snippets / aiPrompt，同步回写 ideStore。 */
export async function analyzeStacktraceRich(sessionId: string, text: string, signal?: AbortSignal): Promise<RichStacktraceAnalysis> {
  const url = `/api/sessions/${encodeURIComponent(sessionId)}/ide/analyze-stacktrace`;
  const raw = await apiJson<unknown>(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ text }),
    signal
  });
  const rich = normalizeRichStacktrace(raw, text);
  const storePayload: StacktraceAnalysis = {
    summary: rich.summary,
    frames: rich.frames.map((f) => ({
      raw: f.raw,
      path: f.path,
      line: f.line,
      column: f.column,
      symbol: f.symbol,
      inWorkspace: f.inWorkspace
    }))
  };
  useIdeStore.setState({ stacktraceAnalysis: storePayload });
  return rich;
}

/** 将一条或多条结构化诊断转换为高质量 AI 修复提示词。 */
export function buildDiagnosticsAiPrompt(items: readonly IdeDiagnostic[], scopeLabel?: string): string {
  const list = items.slice(0, 20);
  if (list.length === 1) {
    const d = list[0];
    const loc = d.column ? `${d.path}:${d.line}:${d.column}` : `${d.path}:${d.line}`;
    const meta = [d.severity.toUpperCase(), d.source, d.code].filter(Boolean).join(' · ');
    return [
      `请修复以下静态诊断问题，修改对应源码并重新运行检查验证通过：`,
      '',
      `- 位置：\`${loc}\``,
      meta ? `- 级别与来源：${meta}` : '',
      `- 详情：${d.message}`
    ].filter(Boolean).join('\n');
  }
  const header = scopeLabel
    ? `请批量修复以下 ${list.length} 条诊断问题（${scopeLabel}），逐项定位根因并验证通过：`
    : `请批量修复以下 ${list.length} 条项目诊断问题，逐项定位根因并验证通过：`;
  const rows = list.map((d, idx) => {
    const loc = d.column ? `${d.path}:${d.line}:${d.column}` : `${d.path}:${d.line}`;
    const tag = [d.severity.toUpperCase(), d.code].filter(Boolean).join(' ');
    return `${idx + 1}. [${tag}] \`${loc}\` — ${d.message}`;
  });
  return [header, '', ...rows].join('\n');
}

/** 构造断点现场 AI 诊断兜底提示词（若后端 /ai-snapshot 未返回完整 prompt）。 */
export function buildDebugSnapshotFallbackPrompt(
  session: DebugSession | null,
  paused: PausedLocation | null,
  frames: readonly DebugFrame[],
  variables: readonly DebugVariable[]
): string {
  const lines = ['请分析以下实时调试断点现场，定位潜在缺陷或异常状态的原因，并给出修复建议：', ''];
  if (session) {
    lines.push(`- 调试会话：${session.name || session.id}（${session.kind || 'debug'} · ${session.status}）`);
  }
  if (paused) {
    lines.push(`- 当前暂停位置：\`${paused.path}:${paused.line}\`（Thread ${paused.threadId}, Frame ${paused.frameId}）`);
  }
  if (frames.length > 0) {
    lines.push('', '## 调用栈');
    frames.slice(0, 12).forEach((frame, idx) => {
      const loc = frame.path ? `${frame.path}:${frame.line}` : `L${frame.line}`;
      lines.push(`${idx + 1}. \`${frame.name}\` @ \`${loc}\``);
    });
  }
  if (variables.length > 0) {
    lines.push('', '## 当前帧局部变量');
    variables.slice(0, 25).forEach((v) => {
      const typeLabel = v.type ? ` (${v.type})` : '';
      lines.push(`- \`${v.name}\`${typeLabel} = \`${v.value}\``);
    });
  }
  return lines.join('\n');
}

/** 解析调试 SSE 事件流：同时兼容命名事件与通用 message JSON（以及 DAP stopped/continued 别名）。 */
export function parseDebugSseEvent(eventName: string, rawData: string): ParsedDebugSseEvent {
  let payload: JsonRecord = {};
  const trimmed = String(rawData || '').trim();
  if (trimmed) {
    try {
      const parsed = JSON.parse(trimmed) as unknown;
      if (isRecord(parsed)) payload = parsed;
      else payload = { text: String(parsed) };
    } catch {
      payload = { text: trimmed };
    }
  }
  const typeRaw = (eventName && eventName !== 'message'
    ? eventName
    : strField(payload, 'type', 'event', 'kind')
  ).toLowerCase();

  let locRec: JsonRecord | null = null;
  if (isRecord(payload.location)) locRec = payload.location;
  else if (isRecord(payload.pausedLocation)) locRec = payload.pausedLocation;
  else if (isRecord(payload.currentLocation)) locRec = payload.currentLocation;
  const nested = isRecord(payload.payload) ? payload.payload : null;
  const pathRaw = strField(payload, 'path', 'pausedPath', 'sourcePath', 'file')
    || (locRec ? strField(locRec, 'sourcePath', 'path', 'file') : '')
    || (nested ? strField(nested, 'path', 'sourcePath', 'file') : '');
  const path = pathRaw ? normalizePath(pathRaw) : undefined;
  const line = numField(payload, 'line', 'pausedLine')
    ?? (locRec ? numField(locRec, 'line') : undefined)
    ?? (nested ? numField(nested, 'line') : undefined);
  const frameId = (payload.frameId ?? payload.pausedFrameId ?? locRec?.frameId ?? locRec?.id) as string | number | undefined;
  const threadId = (payload.threadId ?? payload.currentThreadId ?? locRec?.threadId) as string | number | undefined;

  if (typeRaw === 'paused' || typeRaw === 'stopped' || typeRaw === 'breakpoint_hit') {
    return {
      kind: 'paused',
      path,
      line,
      frameId: frameId ?? 0,
      threadId: threadId ?? 0,
      reason: strField(payload, 'reason', 'description') || 'paused',
      status: 'paused'
    };
  }
  if (typeRaw === 'resumed' || typeRaw === 'continued' || typeRaw === 'running') {
    return { kind: 'resumed', threadId, status: 'running' };
  }
  if (typeRaw === 'terminated' || typeRaw === 'exited' || typeRaw === 'disconnected') {
    return {
      kind: 'terminated',
      status: 'terminated',
      text: strField(payload, 'message', 'reason', 'text') || '调试会话已结束',
      error: strField(payload, 'error') || undefined
    };
  }
  if (typeRaw === 'output' || typeRaw === 'console' || typeRaw === 'log') {
    const rawCat = (
      strField(payload, 'category', 'stream', 'level')
      || (nested ? strField(nested, 'stream', 'category', 'level') : '')
      || strField(payload, 'reason')
    ).toLowerCase();
    let category: DebugConsoleEntry['category'] = 'stdout';
    if (rawCat === 'stderr' || rawCat === 'error') category = 'stderr';
    else if (rawCat === 'console' || rawCat === 'debug' || rawCat === 'logpoint') category = 'console';
    else if (rawCat === 'system') category = 'system';
    const text = strField(payload, 'output', 'text', 'message', 'data')
      || (nested ? strField(nested, 'text', 'output', 'message', 'data') : '');
    return {
      kind: 'output',
      category,
      text
    };
  }
  if (typeRaw === 'breakpoint' || typeRaw === 'breakpoint_verified') {
    return { kind: 'breakpoint', path, line };
  }
  if (typeRaw === 'state' || typeRaw === 'session') {
    const status = strField(payload, 'status', 'state') || undefined;
    return {
      kind: 'state',
      status,
      path,
      line,
      frameId,
      threadId,
      sessionPatch: {
        ...(status ? { status } : {}),
        ...(path ? { pausedPath: path } : {}),
        ...(line !== undefined ? { pausedLine: line } : {}),
        ...(frameId !== undefined ? { pausedFrameId: frameId } : {}),
        ...(threadId !== undefined ? { threadId } : {})
      }
    };
  }
  return { kind: 'unknown', text: strField(payload, 'text', 'message') || undefined };
}
