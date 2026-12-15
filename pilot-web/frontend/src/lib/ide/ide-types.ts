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

export interface DefinitionsResponse {
  symbol: string;
  locations: DefinitionLocation[];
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
  workdir?: string;
  debugCommand?: string;
  debugKind?: string;
  beforeLaunchCommand?: string;
  compoundIds?: string[];
  sourceFile?: string;
  modulePath?: string;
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
  debugKind?: string;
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
  runtime?: string;
  configId?: string;
  kind?: string;
  name?: string;
  command?: string;
  script?: string;
  mainClass?: string;
  classpath?: string;
  workdir?: string;
  cwd?: string;
  args?: string[];
  vmArgs?: string[];
  env?: Record<string, string>;
  stopOnEntry?: boolean;
  timeoutMs?: number;
  port?: number;
  initialBreakpoints?: Record<string, BreakpointSpec[]>;
  breakpoints?: BreakpointSpec[];
}

export interface DebugAttachPayload {
  runtime?: string;
  kind?: string;
  host?: string;
  port: number;
  timeoutMs?: number;
  name?: string;
  initialBreakpoints?: Record<string, BreakpointSpec[]>;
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
  inProject?: boolean;
}

export interface DebugVariable {
  name: string;
  value: string;
  type?: string;
  variablesReference?: string | number;
  expandable?: boolean;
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

export interface TextSearchMatch {
  path: string;
  line: number;
  column: number;
  matchLength: number;
  lineText: string;
  beforeLines: string[];
  afterLines: string[];
}

export interface FindInFilesResponse {
  query: string;
  totalMatches: number;
  fileCount: number;
  truncated: boolean;
  items: TextSearchMatch[];
}

export interface FsMutationResult {
  path: string;
  directory?: boolean;
  action?: string;
}

export interface IdeNavLocation {
  path: string;
  line: number;
  column: number;
}
