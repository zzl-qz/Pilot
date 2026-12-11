import { sumChangeLines } from './changes.js';
import { commandStatusLabel, commandTaskTone, stripAnsi } from './command-tasks.js';
import { normalizePath } from './diff.js';

export type SmartContextId = 'diff' | 'errors' | 'browser' | 'plan';
export type MentionSubPickerKind = 'rules' | 'history' | 'symbol';
type ReferenceContextId = SmartContextId | MentionSubPickerKind;

export interface SmartContextChangeFile {
  path: string;
  status?: string;
  added?: number;
  removed?: number;
  countsKnown?: boolean;
  note?: string | null;
}

export interface SmartContextCommandTask {
  taskId?: string;
  id?: string;
  command?: string;
  status?: string;
  exitCode?: number | null;
  startedAt?: string | number | null;
  finishedAt?: string | number | null;
  reason?: string | null;
}

export interface SmartContextBrowserState {
  url?: string | null;
  title?: string | null;
  mode?: string | null;
}

export interface SmartContextPlanItem {
  step?: string;
  text?: string;
  status?: string;
  note?: string;
}

export interface SmartMentionSnapshot {
  changeReport?: { files?: readonly (SmartContextChangeFile | null | undefined)[] | null } | null;
  changedFiles?: readonly (SmartContextChangeFile | null | undefined)[] | null;
  commandTasks?: readonly (SmartContextCommandTask | null | undefined)[] | null;
  commandDetail?: SmartContextCommandTask | null;
  commandLog?: { text?: string | null } | null;
  commandLogTaskId?: string | null;
  mirror?: SmartContextBrowserState | null;
  ui?: { mirror?: SmartContextBrowserState | null } | null;
  planItems?: readonly (SmartContextPlanItem | null | undefined)[] | null;
}

export interface SmartContextSpec {
  id: ReferenceContextId;
  token: `@${ReferenceContextId}`;
  label: string;
  description: string;
  keywords: readonly string[];
}

export interface SmartContextMention extends SmartContextSpec {
  kind: 'context';
  status: string;
  active: boolean;
}

export const SMART_CONTEXT_SPECS: readonly SmartContextSpec[] = [
  {
    id: 'diff',
    token: '@diff',
    label: '当前改动',
    description: '引用工作区未提交的 Git 差异',
    keywords: ['diff', 'changes', 'git', '改动', '变更', '差异']
  },
  {
    id: 'errors',
    token: '@errors',
    label: '最近报错',
    description: '引用最近一次失败命令的报错输出',
    keywords: ['errors', 'error', 'fail', 'log', '报错', '错误', '失败', '日志']
  },
  {
    id: 'browser',
    token: '@browser',
    label: '当前网页',
    description: '引用内置或本机 Chrome 当前浏览页面',
    keywords: ['browser', 'page', 'web', 'url', '网页', '浏览器', '页面']
  },
  {
    id: 'plan',
    token: '@plan',
    label: '当前计划',
    description: '引用当前任务计划与待完成步骤',
    keywords: ['plan', 'todo', 'steps', '计划', '步骤']
  }
];

/** 服务端按需解析的规则与历史对话引用令牌（不改动 SMART_CONTEXT_SPECS 的 4 项客户端实时上下文契约）。 */
export const SERVER_REFERENCE_SPECS: readonly SmartContextSpec[] = [
  {
    id: 'rules',
    token: '@rules',
    label: '项目规则',
    description: '引用工作区 AGENTS.md / .pilot/rules 规范文件',
    keywords: ['rules', 'rule', 'agents', 'convention', '规则', '规范', '约定']
  },
  {
    id: 'history',
    token: '@history',
    label: '历史对话',
    description: '引用近期或指定关键词的历史对话精炼摘要（支持 @history:关键词）',
    keywords: ['history', 'session', 'past', 'chat', '历史', '对话', '会话']
  }
];

const SYMBOL_REFERENCE_SPEC: SmartContextSpec = {
  id: 'symbol',
  token: '@symbol',
  label: '代码符号',
  description: '检索工作区类、接口、函数与方法定义（支持 @symbol:名称）',
  keywords: ['symbol', 'sym', 'class', 'interface', 'func', 'function', 'method', '符号', '函数', '类', '方法']
};

const SUB_PICKER_QUERY_PATTERN = /^(rules|history|symbol):(.*)$/i;

const DEFAULT_FALLBACK_IDS: ReadonlySet<ReferenceContextId> = new Set(['diff', 'errors']);
const SMART_TOKEN_PATTERN = /@(diff|errors|browser|plan)(?![A-Za-z0-9_/@\\-]|\.[A-Za-z0-9_])/gi;
const INVALID_PREFIX_CHAR = /[A-Za-z0-9_./\\@-]/;
const MAX_DIFF_FILES = 20;
const MAX_PLAN_STEPS = 12;
const MAX_ERROR_LOG_LINES = 10;
const MAX_ERROR_LOG_CHARS = 600;

export function isSmartContextMention(value: unknown): value is SmartContextMention {
  return typeof value === 'object' && value !== null && (value as { kind?: unknown }).kind === 'context';
}

function truncateText(text: string, maxLength: number): string {
  const normalized = text.replace(/\s+/g, ' ').trim();
  if (normalized.length <= maxLength) return normalized;
  return `${normalized.slice(0, Math.max(1, maxLength - 1))}…`;
}

function resolveChangeFiles(snapshot: SmartMentionSnapshot | null | undefined): SmartContextChangeFile[] {
  const raw = snapshot?.changeReport?.files?.length
    ? snapshot.changeReport.files
    : snapshot?.changedFiles;
  if (!Array.isArray(raw)) return [];
  const files: SmartContextChangeFile[] = [];
  for (const item of raw) {
    if (!item || !item.path) continue;
    files.push({ ...item, path: normalizePath(item.path) });
  }
  return files;
}

function taskTimestamp(task: SmartContextCommandTask): number {
  for (const raw of [task.finishedAt, task.startedAt]) {
    if (typeof raw === 'number' && Number.isFinite(raw)) return raw;
    if (typeof raw === 'string' && raw.trim()) {
      const parsed = Date.parse(raw);
      if (Number.isFinite(parsed)) return parsed;
    }
  }
  return -1;
}

function resolveLatestFailedCommand(snapshot: SmartMentionSnapshot | null | undefined): SmartContextCommandTask | null {
  const candidates: SmartContextCommandTask[] = [];
  const seenIds = new Set<string>();
  const pushCandidate = (task: SmartContextCommandTask | null | undefined) => {
    if (!task) return;
    if (commandTaskTone(task) !== 'danger') return;
    const id = String(task.taskId || task.id || '');
    if (id) {
      if (seenIds.has(id)) return;
      seenIds.add(id);
    }
    candidates.push(task);
  };
  for (const task of snapshot?.commandTasks || []) pushCandidate(task);
  pushCandidate(snapshot?.commandDetail);
  if (!candidates.length) return null;

  let best = candidates[0];
  let bestTime = taskTimestamp(best);
  for (let i = 1; i < candidates.length; i += 1) {
    const time = taskTimestamp(candidates[i]);
    if (time > bestTime) {
      best = candidates[i];
      bestTime = time;
    }
  }
  return best;
}

function resolveFailedCommandLog(
  snapshot: SmartMentionSnapshot | null | undefined,
  failed: SmartContextCommandTask
): string {
  const raw = snapshot?.commandLog?.text;
  if (!raw || !raw.trim()) return '';
  const failedId = String(failed.taskId || failed.id || '');
  const logTaskId = String(snapshot?.commandLogTaskId || '');
  const detailId = String(snapshot?.commandDetail?.taskId || snapshot?.commandDetail?.id || '');
  if (failedId && logTaskId && logTaskId !== failedId) return '';
  if (failedId && !logTaskId && detailId && detailId !== failedId) return '';

  const lines = stripAnsi(raw)
    .split(/\r?\n/)
    .map((line) => line.trimEnd())
    .filter((line) => line.trim().length > 0);
  if (!lines.length) return '';

  const tail = lines.slice(-MAX_ERROR_LOG_LINES);
  let excerpt = tail.join('\n');
  if (excerpt.length > MAX_ERROR_LOG_CHARS) {
    excerpt = `…${excerpt.slice(-(MAX_ERROR_LOG_CHARS - 1))}`;
  }
  return excerpt;
}

function resolveBrowserPage(snapshot: SmartMentionSnapshot | null | undefined): {
  active: boolean;
  url: string;
  title: string;
} {
  const mirror = snapshot?.mirror ?? snapshot?.ui?.mirror ?? null;
  const url = String(mirror?.url || '').trim();
  const title = String(mirror?.title || '').trim();
  const active = Boolean(url && !/^about:blank$/i.test(url) && mirror?.mode !== 'closed');
  return { active, url: active ? url : '', title: active ? title : '' };
}

function isPlanStepDone(status: unknown): boolean {
  const normalized = String(status || '').trim().toLowerCase();
  return normalized === 'completed' || normalized === 'done';
}

function planStepStatusTag(status: unknown): string {
  const normalized = String(status || '').trim().toLowerCase();
  if (normalized === 'in_progress' || normalized === 'doing' || normalized === 'running') return '进行中';
  if (normalized === 'blocked' || normalized === 'failed') return '受阻';
  return '待办';
}

function resolvePlanState(snapshot: SmartMentionSnapshot | null | undefined): {
  total: number;
  done: number;
  remaining: { step: string; status: string; note: string }[];
} {
  const items: { step: string; status: string; note: string }[] = [];
  for (const item of snapshot?.planItems || []) {
    if (!item) continue;
    const step = String(item.step ?? item.text ?? '').trim();
    if (!step) continue;
    items.push({
      step,
      status: String(item.status || ''),
      note: String(item.note || '').trim()
    });
  }
  const remaining = items.filter((item) => !isPlanStepDone(item.status));
  return {
    total: items.length,
    done: items.length - remaining.length,
    remaining
  };
}

function buildSmartContextItem(
  spec: SmartContextSpec,
  snapshot: SmartMentionSnapshot | null | undefined
): SmartContextMention {
  if (spec.id === 'diff') {
    const files = resolveChangeFiles(snapshot);
    const active = files.length > 0;
    return {
      ...spec,
      kind: 'context',
      active,
      status: active ? `${files.length} 个文件` : '暂无改动'
    };
  }
  if (spec.id === 'errors') {
    const failed = resolveLatestFailedCommand(snapshot);
    if (!failed) {
      return { ...spec, kind: 'context', active: false, status: '暂无失败命令' };
    }
    const shortCmd = truncateText(String(failed.command || ''), 28);
    const codeText = failed.exitCode != null && failed.exitCode !== 0
      ? `exit ${failed.exitCode}`
      : commandStatusLabel(failed);
    return {
      ...spec,
      kind: 'context',
      active: true,
      status: shortCmd ? `${shortCmd} · ${codeText}` : codeText
    };
  }
  if (spec.id === 'browser') {
    const page = resolveBrowserPage(snapshot);
    if (!page.active) {
      return { ...spec, kind: 'context', active: false, status: '未打开页面' };
    }
    const label = page.title && page.title !== page.url
      ? truncateText(`${page.title} · ${page.url}`, 48)
      : truncateText(page.url, 48);
    return { ...spec, kind: 'context', active: true, status: label };
  }
  const plan = resolvePlanState(snapshot);
  if (!plan.total) {
    return { ...spec, kind: 'context', active: false, status: '暂无计划' };
  }
  return {
    ...spec,
    kind: 'context',
    active: true,
    status: plan.remaining.length > 0 ? `剩余 ${plan.remaining.length} 步` : `已完成 ${plan.total} 步`
  };
}

function matchSmartContextScore(item: SmartContextMention, needle: string): number | null {
  const idLower = item.id.toLowerCase();
  const labelLower = item.label.toLowerCase();
  if (idLower === needle || idLower.startsWith(needle) || labelLower.startsWith(needle)) {
    return 0;
  }
  if (item.keywords.some((keyword) => keyword.toLowerCase().startsWith(needle))) {
    return 1;
  }
  if (
    idLower.includes(needle)
    || labelLower.includes(needle)
    || item.keywords.some((keyword) => keyword.toLowerCase().includes(needle))
  ) {
    return 2;
  }
  return null;
}

/**
 * 过滤 `@` 智能实时上下文候选：
 * - 空查询优先展示有实时内容的项；全部为空时仍保留 `@diff` 与 `@errors` 便于发现；
 * - 非空查询按令牌名、中文标题与中英文关键词匹配（不区分大小写）。
 */
export function filterSmartContextMentions(
  query: unknown,
  snapshot?: SmartMentionSnapshot | null
): SmartContextMention[] {
  const all = SMART_CONTEXT_SPECS.map((spec) => buildSmartContextItem(spec, snapshot));
  const needle = String(query || '').trim().replace(/^@+/, '').toLowerCase();
  if (!needle) {
    const active = all.filter((item) => item.active);
    if (active.length) return active;
    return all.filter((item) => DEFAULT_FALLBACK_IDS.has(item.id));
  }
  const scored: { item: SmartContextMention; score: number; order: number }[] = [];
  all.forEach((item, order) => {
    const score = matchSmartContextScore(item, needle);
    if (score !== null) scored.push({ item, score, order });
  });
  scored.sort((a, b) => a.score - b.score || Number(b.item.active) - Number(a.item.active) || a.order - b.order);
  return scored.map((entry) => entry.item);
}

/** 过滤 `@rules` / `@history` 服务端引用项；裸 `@` 默认展示便于发现，有查询词时按令牌/标题/关键词匹配。 */
export function filterServerReferenceMentions(query: unknown): SmartContextMention[] {
  const needle = String(query || '').trim().replace(/^@+/, '').toLowerCase();
  const all = SERVER_REFERENCE_SPECS.map((spec): SmartContextMention => ({
    ...spec,
    kind: 'context',
    active: true,
    status: '服务端解析'
  }));
  if (!needle) return all;
  const scored: { item: SmartContextMention; score: number; order: number }[] = [];
  all.forEach((item, order) => {
    const score = matchSmartContextScore(item, needle);
    if (score !== null) scored.push({ item, score, order });
  });
  scored.sort((a, b) => a.score - b.score || a.order - b.order);
  return scored.map((entry) => entry.item);
}

/** 解析 `@rules:` / `@history:` / `@symbol:` 子选择器触发前缀及后续过滤词。 */
export function parseMentionSubQuery(rawQuery: unknown): { kind: MentionSubPickerKind; query: string } | null {
  const cleaned = String(rawQuery || '').replace(/^@+/, '');
  const match = SUB_PICKER_QUERY_PATTERN.exec(cleaned);
  if (!match) return null;
  return {
    kind: match[1].toLowerCase() as MentionSubPickerKind,
    query: match[2]
  };
}

/** 判断智能上下文令牌是否应展开为异步子选择器（插入 `@kind:` 而不直接关闭菜单）。 */
export function isMentionSubPickerTrigger(id: string): id is MentionSubPickerKind {
  return id === 'rules' || id === 'history' || id === 'symbol';
}

/** 过滤 `@symbol` 工作区代码符号引用项；无工作区文件且裸 `@` 时不额外插入以保持既有契约。 */
export function filterSymbolReferenceMentions(query: unknown, includeOnEmpty: boolean): SmartContextMention[] {
  const needle = String(query || '').trim().replace(/^@+/, '').toLowerCase();
  const item: SmartContextMention = {
    ...SYMBOL_REFERENCE_SPEC,
    kind: 'context',
    active: true,
    status: '工作区索引'
  };
  if (!needle) return includeOnEmpty ? [item] : [];
  return matchSmartContextScore(item, needle) !== null ? [item] : [];
}

/** 从工作区文件索引提取目录候选（以 `/` 结尾），便于 `@folder/` 直接引用整个目录。 */
export function extractWorkspaceFolders(paths: readonly string[] | null | undefined): string[] {
  const folders = new Set<string>();
  for (const raw of Array.isArray(paths) ? paths : []) {
    if (!raw || !raw.includes('/')) continue;
    const parts = raw.split('/');
    let acc = '';
    for (let i = 0; i < parts.length - 1; i += 1) {
      acc = acc ? `${acc}/${parts[i]}` : parts[i];
      folders.add(`${acc}/`);
    }
  }
  return Array.from(folders);
}

/** 提取消息正文中独立出现的智能上下文令牌，排除邮箱（如 a@diff.com）与路径（如 src/@diff/a.ts）。 */
export function extractSmartContextIds(rawText: string): SmartContextId[] {
  if (!rawText || !rawText.includes('@')) return [];
  const found: SmartContextId[] = [];
  const seen = new Set<SmartContextId>();
  SMART_TOKEN_PATTERN.lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = SMART_TOKEN_PATTERN.exec(rawText)) !== null) {
    const prev = match.index > 0 ? rawText[match.index - 1] : '';
    if (prev && INVALID_PREFIX_CHAR.test(prev)) continue;
    const id = match[1].toLowerCase() as SmartContextId;
    if (seen.has(id)) continue;
    seen.add(id);
    found.push(id);
  }
  return found;
}

function formatSmartContextSection(
  id: SmartContextId,
  snapshot: SmartMentionSnapshot | null | undefined
): string {
  if (id === 'diff') {
    const files = resolveChangeFiles(snapshot);
    if (!files.length) return '- @diff（当前改动）：当前工作区暂无未提交改动。';
    const { added, removed, known } = sumChangeLines(files);
    const totalLine = known
      ? `- @diff（当前改动）：共 ${files.length} 个未提交文件（+${added} -${removed}）`
      : `- @diff（当前改动）：共 ${files.length} 个未提交文件`;
    const lines = [totalLine];
    for (const file of files.slice(0, MAX_DIFF_FILES)) {
      const status = String(file.status || 'M').trim() || 'M';
      if (file.countsKnown === false) {
        lines.push(`  - ${status} ${file.path}（行数未知）`);
      } else if (typeof file.added === 'number' || typeof file.removed === 'number') {
        lines.push(`  - ${status} ${file.path} (+${Number(file.added || 0)} -${Number(file.removed || 0)})`);
      } else {
        lines.push(`  - ${status} ${file.path}`);
      }
    }
    if (files.length > MAX_DIFF_FILES) {
      lines.push(`  - …其余 ${files.length - MAX_DIFF_FILES} 个文件已省略`);
    }
    return lines.join('\n');
  }

  if (id === 'errors') {
    const failed = resolveLatestFailedCommand(snapshot);
    if (!failed) return '- @errors（最近报错）：当前会话暂无失败命令记录。';
    const command = String(failed.command || '').trim() || '未知命令';
    const exitPart = failed.exitCode != null ? `exit ${failed.exitCode}` : commandStatusLabel(failed);
    const lines = [`- @errors（最近报错）：${command}（${exitPart}）`];
    const reason = String(failed.reason || '').trim();
    if (reason) lines.push(`  - 失败原因：${reason}`);
    const excerpt = resolveFailedCommandLog(snapshot, failed);
    if (excerpt) {
      lines.push('  - 报错输出节选：');
      for (const line of excerpt.split('\n')) {
        lines.push(`    ${line}`);
      }
    } else {
      const taskId = String(failed.taskId || failed.id || '');
      lines.push(`  - 提示：前端暂未加载完整日志，可检查失败命令${taskId ? `（${taskId}）` : ''}输出或复现排查。`);
    }
    return lines.join('\n');
  }

  if (id === 'browser') {
    const page = resolveBrowserPage(snapshot);
    if (!page.active) return '- @browser（当前网页）：当前未打开浏览器页面。';
    return page.title && page.title !== page.url
      ? `- @browser（当前网页）：${page.title} · ${page.url}`
      : `- @browser（当前网页）：${page.url}`;
  }

  const plan = resolvePlanState(snapshot);
  if (!plan.total) return '- @plan（当前计划）：当前会话暂无任务计划。';
  if (!plan.remaining.length) return `- @plan（当前计划）：共 ${plan.total} 步，当前计划已全部完成。`;
  const lines = [`- @plan（当前计划）：已完成 ${plan.done}/${plan.total} 步，剩余 ${plan.remaining.length} 步`];
  for (const item of plan.remaining.slice(0, MAX_PLAN_STEPS)) {
    const note = item.note ? `（${item.note}）` : '';
    lines.push(`  - [${planStepStatusTag(item.status)}] ${item.step}${note}`);
  }
  if (plan.remaining.length > MAX_PLAN_STEPS) {
    lines.push(`  - …其余 ${plan.remaining.length - MAX_PLAN_STEPS} 步已省略`);
  }
  return lines.join('\n');
}

/**
 * 发送前扩展智能上下文令牌：
 * 保留用户原文不变，仅在正文含独立 `@diff`/`@errors`/`@browser`/`@plan` 时追加 `[已附加实时上下文]` 摘要块。
 */
export function expandSmartContextMentions(
  rawText: string,
  snapshot?: SmartMentionSnapshot | null
): string {
  if (typeof rawText !== 'string' || !rawText) return rawText;
  const ids = extractSmartContextIds(rawText);
  if (!ids.length) return rawText;
  const sections = ids.map((id) => formatSmartContextSection(id, snapshot));
  const separator = rawText.endsWith('\n\n') ? '' : rawText.endsWith('\n') ? '\n' : '\n\n';
  return `${rawText}${separator}[已附加实时上下文]\n${sections.join('\n')}`;
}

/**
 * 输入框 @ 引用文件的候选排序。
 *
 * 排序规则：文件名开头命中 > 文件名包含 > 路径包含 > 子序列命中；
 * 同一档里路径越短越靠前，所以输入 "App" 时根目录的 App.java 不会被深层同名文件挤到后面。
 * 没有输入时按路径长度排序，先给出顶层文件。
 */
export function rankFileMatches(paths: readonly string[] | null | undefined, query: unknown, limit = 40) {
  const needle = String(query || '').trim().toLowerCase();
  const scored = [];
  for (const path of Array.isArray(paths) ? paths : []) {
    if (!path) {
      continue;
    }
    const lower = path.toLowerCase();
    const name = lower.slice(lower.lastIndexOf('/') + 1);
    let score;
    if (!needle) {
      score = 0;
    } else if (name.startsWith(needle)) {
      score = 0;
    } else if (name.includes(needle)) {
      score = 1;
    } else if (lower.includes(needle)) {
      score = 2;
    } else if (isSubsequence(lower, needle)) {
      score = 3;
    } else {
      continue;
    }
    scored.push({ path, score, length: path.length });
  }
  scored.sort((a, b) => a.score - b.score || a.length - b.length || a.path.localeCompare(b.path));
  const max = Math.max(1, Number(limit) || 40);
  return scored.slice(0, max).map((entry) => entry.path);
}

/** needle 的字符是否按顺序出现在 haystack 里（typo 容忍用）。 */
export function isSubsequence(haystack: string, needle: string) {
  if (!needle) {
    return true;
  }
  let index = 0;
  for (let i = 0; i < haystack.length && index < needle.length; i += 1) {
    if (haystack[i] === needle[index]) {
      index += 1;
    }
  }
  return index === needle.length;
}
