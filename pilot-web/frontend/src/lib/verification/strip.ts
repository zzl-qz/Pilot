import type * as S from '../../types/server.js';
import type { ThreadRow } from '../../types/thread.js';
import { extractLegacyHaltChecks, parseCheckEntry, type ParsedCheckEntry } from '../assistant-blocks.js';

/**
 * 输入框上方那条验证结论的展示数据。
 *
 * <p>这条带子是产品主张唯一常驻可见的地方：以前「完成是否可信」只藏在折叠的任务契约里，
 * 用户在主界面看不到，也就感受不到这个产品在做什么。
 */
export type StripTone = 'ok' | 'stale' | 'muted' | 'error';

export interface StripView {
  /** 是否有必要显示；没有会话或还没跑过任何一轮时不显示。 */
  visible: boolean;
  label: string;
  tone: StripTone;
  /** 一句话说明：为什么是这个结论。 */
  detail: string;
  /** 是否需要提供「重新验证」。 */
  needsRerun: boolean;
  /** 可展开的具体依据；为空表示没有可看的细节。 */
  facts: string[];
  /** 未通过的检查命令原文：有它就提供「重跑失败的检查」，不靠模型自己猜跑什么。 */
  failedCommands?: string[];
}

const HIDDEN: StripView = { visible: false, label: '', tone: 'muted', detail: '', needsRerun: false, facts: [] };

/**
 * 把接口返回的验证视图压成一条带子。
 *
 * @param view    `/api/sessions/{id}/validation` 的返回；未加载时为 null
 * @param hasRun  当前会话是否已经跑过至少一轮（没跑过就别摆一条「未验证」吓人）
 * @param running 这一轮还在跑。跑完之前没有验证结论，不能把「还没验」说成「未验证」。
 */
export function stripView(
  view: S.DiagnosticsControllerValidationView | null | undefined,
  hasRun: boolean,
  running = false,
  latestChecks?: readonly ParsedCheckEntry[]
): StripView {
  if (running || !hasRun) return HIDDEN;
  if (!view?.report) {
    // 还没拿到结论时不要显示「未验证」：那会把「正在加载」说成「没有证据」。
    return HIDDEN;
  }
  const report = view.report;
  const latest = report.latest ?? null;
  const code = report.code ?? '';
  const reason = cleanReason(report.reason ?? '');

  if (report.current) {
    return {
      visible: true,
      label: '已验证',
      tone: 'ok',
      detail: '最近的校验证据仍覆盖当前文件内容。',
      needsRerun: false,
      facts: factsOf(latest)
    };
  }

  if (code === 'stale_candidate') {
    return {
      visible: true,
      label: '证据已过期',
      tone: 'stale',
      detail: reason || '文件在这次校验之后又被改动过，旧证据不能再支撑完成声明。',
      needsRerun: true,
      facts: factsOf(latest)
    };
  }

  if (code === 'skipped') {
    const current = latest?.checks?.map(parseCheckEntry) ?? [];
    const stale = current.some(item => item.status === 'stale');
    const skipped = current.find(item => item.status === 'skipped');
    let detail = reason || '这一轮没有跑完校验，不能当成通过。';
    if (skipped?.label) detail = skipped.label + '，请核对实际覆盖的用例后重新验证。';
    if (stale) detail = '验证期间源码发生变化，请按当前文件重新验证。';
    return {
      visible: true,
      label: stale ? '证据已过期' : '还没校验完',
      tone: stale ? 'stale' : 'muted',
      detail,
      needsRerun: true,
      facts: factsOf(latest)
    };
  }

  if (code === 'failed') {
    return {
      visible: true,
      label: '校验未通过',
      tone: 'error',
      detail: reason || '最近一次校验没有通过，不能声称已完成。',
      needsRerun: true,
      facts: factsOf(latest),
      failedCommands: failedCommandsOf(latest)
    };
  }

  if (code === 'storage_degraded') {
    return {
      visible: true,
      label: '证据不可核对',
      tone: 'error',
      detail: reason || '校验账本读写异常，当前结论不可信。',
      needsRerun: false,
      facts: []
    };
  }

  if (usesThreadChecks(view) && latestChecks?.length) {
    const { primary } = partitionChecks(latestChecks);
    const failed = primary.filter((entry) => entry.status === 'failed');
    if (failed.length > 0) {
      const previewList = primary.slice(0, 6).map((entry) => entry.raw).join('；');
      return {
        visible: true,
        label: '校验未通过',
        tone: 'error',
        detail: `最近一轮 ${failed.length}/${primary.length} 项检查未通过，这份结果不能视为已验证。`,
        needsRerun: true,
        facts: [`执行的检查（共 ${primary.length} 项）：${previewList}${primary.length > 6 ? '…' : ''}`],
        failedCommands: failedCommandsFromChecks(failed.map((entry) => entry.raw))
      };
    }
    const pending = primary.filter(entry => entry.status !== 'passed');
    if (pending.length) {
      const stale = pending.some(entry => entry.status === 'stale');
      const reason = pending[0].label || '检查结果不完整';
      return {
        visible: true,
        label: stale ? '证据已过期' : '还没校验完',
        tone: stale ? 'stale' : 'muted',
        detail: stale ? '验证期间源码发生变化，请按当前文件重新验证。' : reason + '，请核对实际覆盖的用例后重新验证。',
        needsRerun: true,
        facts: pending.map(entry => entry.raw)
      };
    }
    // 历史会话已有通过的检查记录但缺验证账本哈希：隐藏「还没有任何校验证据」误报条，避免与 ChecksSummaryCard 自相矛盾。
    return HIDDEN;
  }

  if (code === 'no_changes') return HIDDEN;

  // no_evidence / not_covered / 其它：改过文件但没有可支撑完成的证据
  return {
    visible: true,
    label: '未验证',
    tone: 'muted',
    detail: reason || '还没有可用的校验证据，这份结果不能视为已验证。',
    needsRerun: true,
    facts: factsOf(latest)
  };
}

/** 仅运行检查也可能没有源码变化，结果卡和验证条应对同一批历史检查给出一致的重试入口。 */
export function usesThreadChecks(view: S.DiagnosticsControllerValidationView | null | undefined) {
  const report = view?.report;
  return Boolean(report && !report.latest && ['no_evidence', 'not_covered', 'no_changes', ''].includes(report.code || ''));
}

/** 从最近一轮已完成的消息流/结果卡抽取结构化检查记录（不跨过上一条 user 消息边界）。 */
export function latestThreadChecks(rows: readonly ThreadRow[] | null | undefined): ParsedCheckEntry[] {
  if (!Array.isArray(rows) || rows.length === 0) return [];
  for (let i = rows.length - 1; i >= 0; i -= 1) {
    const row = rows[i];
    if (!row) continue;
    if (row.type === 'user') break;
    if (row.type === 'result' && !row.continued) {
      if (row.checks?.length) return row.checks.map(parseCheckEntry);
      if (row.detail) {
        const legacy = extractLegacyHaltChecks(row.detail);
        if (legacy.checks.length > 0) return legacy.checks;
      }
    }
    if (row.type === 'turn') {
      const blocks = row.blocks || [];
      for (let j = blocks.length - 1; j >= 0; j -= 1) {
        const text = blocks[j]?.text;
        if (!text) continue;
        const legacy = extractLegacyHaltChecks(text);
        if (legacy.checks.length > 0) return legacy.checks;
      }
      if (row.reply?.text) {
        const legacy = extractLegacyHaltChecks(row.reply.text);
        if (legacy.checks.length > 0) return legacy.checks;
      }
    }
  }
  return [];
}

/** 去掉括号里的 passed/failed/skipped 英文状态码，界面只留人话。 */
function cleanReason(value: string) {
  return String(value || '')
    .replace(/[（(]\s*(passed|failed|skipped|missing|unknown|ok)\s*[）)]/gi, '')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/** 依据里放什么：跑过哪些检查、覆盖了哪些文件、什么时候记的。只给可核对的东西。 */
function factsOf(evidence: S.ValidationEvidence | null): string[] {
  if (!evidence) return [];
  const facts: string[] = [];
  if (evidence.checks?.length) {
    facts.push(`执行的检查：${evidence.checks.join('；')}`);
  } else {
    facts.push('这一轮没有记录任何检查命令');
  }
  if (evidence.files?.length) {
    facts.push(`覆盖文件 ${evidence.files.length} 个：${evidence.files.slice(0, 5).join('、')}${evidence.files.length > 5 ? '…' : ''}`);
  }
  if (evidence.recordedAt) {
    const at = new Date(evidence.recordedAt);
    if (!Number.isNaN(at.getTime())) facts.push(`记录时间：${at.toLocaleString()}`);
  }
  return facts;
}

/** 「重新验证」发出的话：要求真跑一次，而不是复述上一次的结论。 */
export const REVERIFY_TEXT = '重新运行验证：针对当前文件内容执行相关测试或构建，说明实际执行的命令、退出码与覆盖范围；不要把之前的结论当作这次的结果。';

/** 只为可辨认的单条验证命令提供原样重跑。组合命令和其他操作走通用的重新验证入口。 */
function failedCommandsFromChecks(checks: readonly string[]): string[] {
  const commands = new Set<string>();
  for (const check of checks) {
    const { command, status, exitCode } = parseCheckEntry(check);
    if (status !== 'failed' || exitCode == null || /[;&|<>$`\r\n]/.test(command)) continue;
    const name = command.replace(/^\.[\\/]/, '').replace(/\.(?:cmd|bat|exe)\s/i, ' ');
    if (/\b(?:deploy|release|publish|upload|push|commit|migrate|delete|clean|install)\b/i.test(name)) continue;
    if (/^(?:(?:npm|pnpm|yarn)\s+(?:test|run\b)|node\s+--test|pytest|python3?\s+-m\s+pytest|(?:cargo|go)\s+test|(?:mvnw?|gradlew?)\s+.*(?:test|verify|check))\b/i.test(name)) {
      commands.add(command);
    }
  }
  return [...commands];
}

function failedCommandsOf(evidence: S.ValidationEvidence | null): string[] {
  return failedCommandsFromChecks(evidence?.checks ?? []);
}

/** 历史命令只供核对，当前工作区可能已经换过脚本或环境。 */
export function rerunFailedText(commands: string[]): string {
  return '请先核对当前工作区的脚本和参数，仅原样重跑安全的本地验证，跳过提交、推送、发布等有外部影响的操作。'
    + '说明实际退出码、有效用例和覆盖范围。以下为上次未通过的命令记录。\n' + commands.join('\n');
}

export interface PartitionedChecks {
  /** 默认计入统计与主列表展示的检查（没有实质检查时回退原列表，避免信息归零）。 */
  primary: ParsedCheckEntry[];
  /** 被归类为辅助探查的只读命令（仅当存在实质检查时折叠保留）。 */
  auxiliary: ParsedCheckEntry[];
  /** 是否发生了实质检查与辅助命令的分离。 */
  filtered: boolean;
}

const READONLY_PROBE_COMMANDS = new Set([
  'ls', 'll', 'la', 'dir', 'tree', 'pwd',
  'cat', 'head', 'tail', 'less', 'more', 'nl', 'tac', 'bat',
  'awk', 'gawk', 'cut', 'sort', 'uniq', 'tr', 'wc',
  'find', 'fd', 'locate',
  'grep', 'egrep', 'fgrep', 'rg', 'ag',
  'which', 'where', 'whereis', 'type',
  'stat', 'file', 'readlink', 'realpath', 'basename', 'dirname',
  'echo', 'printf', 'printenv', 'uname', 'hostname', 'whoami', 'id', 'date', 'true',
  'du', 'df',
  'get-childitem', 'get-content', 'select-string', 'get-location', 'measure-object', 'get-item', 'get-command'
]);

const READONLY_GIT_SUBCOMMANDS = new Set([
  'status', 'diff', 'log', 'show', 'branch', 'rev-parse', 'ls-files', 'ls-tree',
  'grep', 'describe', 'blame', 'shortlog', 'reflog'
]);

const GIT_GLOBAL_VALUE_FLAGS = new Set([
  '-C', '-c', '--git-dir', '--work-tree', '--namespace', '--super-prefix', '--config-env'
]);

const GIT_BRANCH_MUTATION_FLAGS = new Set([
  '-d', '-D', '-m', '-M', '-c', '-C', '--delete', '--move', '--copy'
]);

const SHELL_PREAMBLE_COMMANDS = new Set(['cd', 'pushd', 'popd', 'export', 'unset', 'set', 'shopt']);

const ENV_ASSIGNMENT = /^[A-Za-z_][A-Za-z0-9_]*=/;

/** 按顶层壳分隔符（&&、||、;、|）切分命令，跳过引号内部避免误拆参数。 */
function splitShellSegments(command: string): string[] {
  const segments: string[] = [];
  let current = '';
  let quote: '' | '"' | "'" = '';
  for (let i = 0; i < command.length; i += 1) {
    const ch = command[i];
    if (quote) {
      if (ch === '\\' && quote === '"' && i + 1 < command.length) {
        current += ch + command[i + 1];
        i += 1;
        continue;
      }
      if (ch === quote) quote = '';
      current += ch;
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
      current += ch;
      continue;
    }
    if (ch === ';' || ch === '|' || (ch === '&' && command[i + 1] === '&')) {
      if (current.trim()) segments.push(current.trim());
      current = '';
      if ((ch === '|' && command[i + 1] === '|') || (ch === '&' && command[i + 1] === '&')) {
        i += 1;
      }
      continue;
    }
    current += ch;
  }
  if (current.trim()) segments.push(current.trim());
  return segments;
}

/** 轻量引号感知分词：只用于识别命令名与前置选项，不执行任何求值。 */
function tokenizeSegment(segment: string): string[] {
  const tokens: string[] = [];
  let current = '';
  let quote: '' | '"' | "'" = '';
  let hasToken = false;
  for (let i = 0; i < segment.length; i += 1) {
    const ch = segment[i];
    if (quote) {
      if (ch === '\\' && quote === '"' && i + 1 < segment.length) {
        current += segment[i + 1];
        i += 1;
        continue;
      }
      if (ch === quote) {
        quote = '';
        continue;
      }
      current += ch;
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
      hasToken = true;
      continue;
    }
    if (/\s/.test(ch)) {
      if (hasToken) {
        tokens.push(current);
        current = '';
        hasToken = false;
      }
      continue;
    }
    if (ch === '\\' && i + 1 < segment.length) {
      current += segment[i + 1];
      hasToken = true;
      i += 1;
      continue;
    }
    current += ch;
    hasToken = true;
  }
  if (hasToken) tokens.push(current);
  return tokens;
}

function normalizeBinary(token: string): string {
  const stripped = token.replace(/^[(!]+/, '').replace(/[)]+$/, '');
  const parts = stripped.split(/[\\/]+/);
  return (parts[parts.length - 1] || stripped).toLowerCase().replace(/\.exe$/, '');
}

function isReadOnlyGit(args: readonly string[]): boolean {
  let index = 0;
  while (index < args.length) {
    const arg = args[index];
    if (GIT_GLOBAL_VALUE_FLAGS.has(arg)) {
      index += 2;
      continue;
    }
    if (arg.startsWith('-')) {
      index += 1;
      continue;
    }
    const subcommand = arg.toLowerCase();
    if (!READONLY_GIT_SUBCOMMANDS.has(subcommand)) return false;
    if (subcommand === 'branch') {
      return !args.slice(index + 1).some((flag) => GIT_BRANCH_MUTATION_FLAGS.has(flag));
    }
    return true;
  }
  return true;
}

function isSubstantiveSegment(segment: string, depth: number): boolean {
  const cleaned = segment.trim().replace(/^\(\s*/, '').replace(/\s*\)$/, '');
  if (!cleaned) return false;
  const tokens = tokenizeSegment(cleaned);
  let index = 0;
  while (index < tokens.length && (tokens[index] === '!' || tokens[index] === 'time' || ENV_ASSIGNMENT.test(tokens[index]))) {
    index += 1;
  }
  if (index >= tokens.length) return false;

  let bin = normalizeBinary(tokens[index]);
  let args = tokens.slice(index + 1);

  if (bin === 'env') {
    let next = 0;
    while (next < args.length) {
      const arg = args[next];
      if (arg === '-u' || arg === '--unset' || arg === '-C' || arg === '--chdir') {
        next += 2;
        continue;
      }
      if (arg.startsWith('-') || ENV_ASSIGNMENT.test(arg)) {
        next += 1;
        continue;
      }
      break;
    }
    if (next >= args.length) return false;
    bin = normalizeBinary(args[next]);
    args = args.slice(next + 1);
  }

  if (!bin || SHELL_PREAMBLE_COMMANDS.has(bin)) return false;
  if (bin === 'git') return !isReadOnlyGit(args);
  if (bin === 'sed') {
    const hasPrintOnly = args.some((arg) => /^-[a-z]*n[a-z]*$/i.test(arg) || arg === '--quiet' || arg === '--silent');
    const hasInPlace = args.some((arg) => /^-i\b|^--in-place/.test(arg));
    return !(hasPrintOnly && !hasInPlace);
  }
  if (bin === 'command') {
    if (args.some((arg) => arg === '-v' || arg === '-V')) return false;
    const target = depth < 2 ? args.find((arg) => !arg.startsWith('-')) : undefined;
    return target ? isSubstantiveSegment(args.slice(args.indexOf(target)).join(' '), depth + 1) : false;
  }
  if (depth < 2 && (bin === 'sh' || bin === 'bash' || bin === 'zsh')) {
    const cIndex = args.findIndex((arg) => /^-[a-z]*c[a-z]*$/.test(arg));
    if (cIndex >= 0 && args[cIndex + 1]) {
      return isSubstantiveCommand(args[cIndex + 1], depth + 1);
    }
  }
  if (depth < 2 && bin === 'cmd') {
    const cIndex = args.findIndex((arg) => arg.toLowerCase() === '/c');
    if (cIndex >= 0 && args.length > cIndex + 1) {
      return isSubstantiveCommand(args.slice(cIndex + 1).join(' '), depth + 1);
    }
  }
  return !READONLY_PROBE_COMMANDS.has(bin);
}

function isSubstantiveCommand(command: string, depth: number): boolean {
  const segments = splitShellSegments(command);
  if (!segments.length) return false;
  // 只要组合命令包含任意实质验证命令（如 `cd frontend && npm test | tail -n 20`），即视为实质检查。
  return segments.some((segment) => isSubstantiveSegment(segment, depth));
}

/**
 * 判断一条检查记录是否属于实质验证检查（而非 `git status`/`ls`/`rg` 等纯只读探查命令）。
 * 所有失败检查（`status === 'failed'` 或非零退出码）永远保留，绝不隐藏任何失败。
 */
export function isSubstantiveCheck(entry: ParsedCheckEntry | string | null | undefined): boolean {
  if (!entry) return false;
  const parsed = typeof entry === 'string' ? parseCheckEntry(entry) : entry;
  if (parsed.status !== 'passed' || (parsed.exitCode != null && parsed.exitCode !== 0)) {
    return true;
  }
  const command = String(parsed.command || '').trim();
  if (!command) return false;
  return isSubstantiveCommand(command, 0);
}

/** 将检查列表分为实质验证与辅助探查；若全为辅助命令则原样展示，避免完成卡片信息归零。 */
export function partitionChecks(checks: readonly ParsedCheckEntry[]): PartitionedChecks {
  if (!checks.length) return { primary: [], auxiliary: [], filtered: false };
  const substantive: ParsedCheckEntry[] = [];
  const auxiliary: ParsedCheckEntry[] = [];
  for (const entry of checks) {
    if (isSubstantiveCheck(entry)) substantive.push(entry);
    else auxiliary.push(entry);
  }
  if (!substantive.length) {
    return { primary: [...checks], auxiliary: [], filtered: false };
  }
  return { primary: substantive, auxiliary, filtered: auxiliary.length > 0 };
}
