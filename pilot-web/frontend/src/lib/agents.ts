import type { AgentSummary, ManifestFacts } from '../types/runtime.js';
import type { ConfirmDialog } from '../types/store.js';
import { errorInfo } from './errors.js';
import { parseToolDisplay, toolLabel } from './tool-meta.js';
/**
 * 多智能体的纯逻辑：谁发起了这条工具调用、一组子智能体怎么概括、耗时怎么显示。
 * 界面渲染留在组件层，这里只放不碰 DOM 的部分，方便单测。
 */

/** `agent_ab12cd34` → `ab12cd`：界面上只需要能区分，不必看完整 ID。 */
export function shortAgentId(id: unknown) {
  return String(id || '').replace(/^agent_/, '').slice(0, 6);
}

/** 确认冲突期间详情可能被轮询刷新。两次请求都要锁定开始合入时看到的版本。 */
export async function mergeReviewedWorktree<T>(
  expectedRevision: string | undefined,
  merge: (options: { expectedRevision: string; allowConflicts: boolean; deleteBranch: boolean }) => Promise<T>,
  confirm: (dialog: ConfirmDialog) => Promise<boolean>
): Promise<T | null> {
  if (!expectedRevision) throw new Error('未获取到合入预览，请刷新子代理详情后重试。');
  try {
    return await merge({ expectedRevision, allowConflicts: false, deleteBranch: true });
  } catch (error) {
    const { status, message } = errorInfo(error);
    if (status !== 409 || !message?.includes('三方合并存在冲突')) throw error;
    const accepted = await confirm({
      title: '合并存在文本冲突',
      message: message + '\n\n是否将冲突标记写入主工作区？临时分支会保留，供你或 AI 解决冲突。',
      confirmText: '写入冲突标记',
      danger: true
    });
    if (!accepted) return null;
    return merge({ expectedRevision, allowConflicts: true, deleteBranch: false });
  }
}

/** 一组子智能体的概括：「3 个子智能体 · 2 运行中 · 1 阶段交付 · 1 失败」。 */
export function summarizeAgents(agents: Iterable<AgentSummary> | null | undefined) {
  const list = [...(agents || [])];
  const count = (status: string) => list.filter((agent) => agent.status === status).length;
  const running = count('running');
  const partial = count('partial');
  const failed = count('failed');
  const stopped = count('stopped') + count('interrupted');
  const done = count('done');
  const bits = [`${list.length} 个子智能体`];
  if (running) bits.push(`${running} 运行中`);
  if (partial) bits.push(`${partial} 阶段交付`);
  if (failed) bits.push(`${failed} 失败`);
  if (stopped) bits.push(`${stopped} 已中止`);
  if (list.length && done === list.length) bits.push('全部完成');
  return { total: list.length, running, partial, failed, stopped, done, text: bits.join(' · ') };
}

export function agentStatusLabel(status: string) {
  return ({
    running: '运行中',
    done: '已完成',
    partial: '阶段交付',
    failed: '失败',
    stopped: '已中止',
    interrupted: '已中止'
  } as Record<string, string>)[status] || '状态未知';
}

export function agentStatusDotVariant(status: string): 'error' | 'warning' | 'accent' | 'neutral' {
  if (status === 'failed') return 'error';
  if (status === 'partial') return 'warning';
  if (status === 'running') return 'accent';
  return 'neutral';
}

/** 毫秒 → 「850ms」「12s」「2m 05s」。 */
export function spanText(ms: unknown) {
  const value = Number(ms);
  if (!Number.isFinite(value) || value < 0) return '';
  if (value < 1000) return `${Math.round(value)}ms`;
  const seconds = Math.round(value / 1000);
  if (seconds < 60) return `${seconds}s`;
  return `${Math.floor(seconds / 60)}m ${String(seconds % 60).padStart(2, '0')}s`;
}

/** 卡片右侧的小字：操作数 + 耗时（还在运行就只显示已有的部分）。 */
export function agentMeta({ tools = 0, ms = null, status = 'running' }: { tools?: number; ms?: number | null; status?: string }) {
  const bits = [];
  if (tools > 0) bits.push(`${tools} 项操作`);
  const span = ms == null ? '' : spanText(ms);
  if (span) bits.push(span);
  if (!bits.length) bits.push(status === 'running' ? '启动中' : '无操作');
  return bits.join(' · ');
}

/**
 * 子智能体的回传文本末尾带一段 `<subagent_result>` 清单（改了哪些文件、跑了哪些检查、还剩哪些步骤），
 * 给父模型合并用。界面上把它从正文里摘出来，单独画成一行事实。
 */
export function splitSubagentResult(raw: unknown) {
  let text = String(raw || '');
  text = text.replace(/\n*<worktree>[\s\S]*?<\/worktree>\s*/g, '\n');
  text = text.replace(/\n(?:agent_id|child_session_id):\s*\S+\s*$/gm, '').trimEnd();
  const match = /\n*<subagent_result>\n([\s\S]*?)\n?<\/subagent_result>\s*$/.exec(text);
  if (!match) {
    return { text: text.trim(), changed: [], checks: [], openSteps: [], hasManifest: false };
  }
  const list = (key: string) => {
    const line = new RegExp(`^${key}:\\s*\\[(.*)\\]\\s*$`, 'm').exec(match[1]);
    return line && line[1].trim() ? line[1].split(/,\s*(?![^()]*\))/).map((item) => item.trim()).filter(Boolean) : [];
  };
  return {
    text: text.slice(0, match.index).trim(),
    changed: list('changed_files'),
    checks: list('checks'),
    openSteps: list('open_steps'),
    hasManifest: true
  };
}

/** 清单 → 一行小字：「未改动文件 · 校验 1 项 · 未完成步骤 0」。 */
export function manifestFacts({ changed = [], checks = [], openSteps = [], hasManifest = false }: ManifestFacts) {
  if (!hasManifest) return [];
  const facts = [changed.length ? `改动 ${changed.length} 个文件` : '未改动文件'];
  if (checks.length) facts.push(`校验 ${checks.length} 项`);
  if (openSteps.length) facts.push(`未完成步骤 ${openSteps.length}`);
  return facts;
}

const ROLE_PREAMBLE_RE = /^\s*(?:【角色设定】|\[角色设定\])[\s\S]*?(?:【任务目标】|\[任务目标\]|【任务】|【当前任务】)\s*\n?/;
const GENERIC_HEADING_RE = /^(?:#{1,6}\s*|\d+\s*[.)、]\s*)(?:审查结论|结论|总结|摘要|概述|结果|核心结论|发现|要点|分析|回答|输出|Summary|Conclusion|Overview|Result)\s*[:：]?\s*$/i;

/** 去掉子代理系统自动拼接的【角色设定】前缀，只保留给用户看的真实任务目标。 */
export function cleanAgentTask(raw: unknown): string {
  const text = String(raw || '').trim();
  if (!text) return '';
  const stripped = text.replace(ROLE_PREAMBLE_RE, '').trim();
  return stripped || text;
}

/** 给子智能体起个像样的名字：取任务描述的第一个分句，太长就截断（路径里的点不当句号）。 */
export function agentTitle(task: unknown) {
  const text = cleanAgentTask(task).replace(/\s+/g, ' ').trim();
  if (!text) return '子智能体';
  const body = text.replace(/^请(只读|务必|帮我)?/, '').trim() || text;
  const head = body.split(/[：:。！!？?，,；;]/)[0].trim() || body;
  return head.length > 24 ? `${head.slice(0, 22)}…` : head;
}

/** 面板里每个子智能体下面那行小字：运行中显示正在做什么，结束后显示结论的第一行。 */
export function agentLine({ status, latest = '', conclusion = '' }: Pick<AgentSummary, 'status' | 'latest' | 'conclusion'>) {
  if (status === 'running') return latest ? `正在 ${latest}` : '正在思考…';
  if (status === 'stopped') return '运行结束时仍未完成';
  const first = String(conclusion || '').split('\n').map((line) => line.trim()).find(Boolean) || '';
  const text = first.length > 80 ? `${first.slice(0, 78)}…` : first;
  return text || (status === 'failed' ? '失败，没有返回原因' : '完成，没有返回文字结论');
}

export interface AgentToolBrief {
  name: string;
  args?: string;
  status?: string;
  body?: string;
}

export interface AgentActivitySource {
  status?: string;
  task?: string;
  latest?: string;
  conclusion?: string;
  result?: string;
  stopReason?: string;
  tools?: readonly AgentToolBrief[];
}

export interface AgentTimingSource {
  status?: string;
  startedAt?: number | null;
  finishedAt?: number | null;
}

export interface AgentBadgeSource {
  role?: string;
  isolation?: string;
  worktreeBranch?: string;
  background?: boolean;
}

const STOP_REASON_LABELS: Record<string, string> = {
  MAX_STEPS: '达到步数上限，已阶段交付',
  BUDGET_LIMITED: '达到预算上限，已阶段交付',
  TIMEOUT: '执行超时',
  CANCELLED: '已中止'
};

function compactFirstLine(raw: unknown, maxLen = 88): string {
  const lines = String(raw || '')
    .split('\n')
    .map((line) => line.replace(/\s+/g, ' ').trim())
    .filter(Boolean);
  let chosen = lines.find((line) => !/^[-*_]{3,}$/.test(line) && !GENERIC_HEADING_RE.test(line)) || lines[0] || '';
  chosen = chosen.replace(/^#{1,6}\s+/, '').replace(/^[-*•]\s+/, '').trim();
  if (!chosen) return '';
  return chosen.length > maxLen ? `${chosen.slice(0, maxLen - 1)}…` : chosen;
}

/** 将单条工具调用压成紧凑动作摘要（兼容 JSON 与 key=value 两种参数格式）。 */
export function agentToolSummary(tool: AgentToolBrief | null | undefined, maxTargetLen = 52): string {
  if (!tool) return '';
  const name = String(tool.name || '').trim();
  const label = toolLabel(name);
  const rawArgs = String(tool.args || '').trim();
  let target = '';
  if (rawArgs.startsWith('{') && rawArgs.endsWith('}')) {
    try {
      const parsed = JSON.parse(rawArgs) as unknown;
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const record = parsed as Record<string, unknown>;
        for (const key of ['command', 'path', 'source', 'file', 'pattern', 'query', 'url', 'task']) {
          if (record[key] != null && String(record[key]).trim()) {
            target = String(record[key]).trim();
            break;
          }
        }
      }
    } catch {
      target = '';
    }
  }
  if (!target) {
    target = parseToolDisplay({ name, args: rawArgs, body: tool.body, status: tool.status }).primary;
  }
  const cleanTarget = target.replace(/\s+/g, ' ').trim();
  const shortTarget = cleanTarget.length > maxTargetLen ? `${cleanTarget.slice(0, maxTargetLen - 1)}…` : cleanTarget;
  return shortTarget ? `${label} ${shortTarget}` : label;
}

/** 并发控制条的实时动作/结论摘要：运行中优先展示最新工具动作或 latest，结束后展示结果首行/结论/停机原因。 */
export function agentActivityLine(agent: AgentActivitySource | null | undefined): string {
  if (!agent) return '';
  const status = String(agent.status || '');
  const tools = Array.isArray(agent.tools) ? agent.tools : [];

  if (status === 'running') {
    for (let i = tools.length - 1; i >= 0; i -= 1) {
      const tool = tools[i];
      if (!tool || (tool.status !== 'run' && tool.status !== 'wait')) continue;
      const prefix = tool.status === 'wait' ? '等待批准' : '正在';
      return compactFirstLine(`${prefix} ${agentToolSummary(tool)}`, 96);
    }
    const latest = compactFirstLine(agent.latest, 88);
    if (latest) return latest.startsWith('正在') || latest.startsWith('等待批准') ? latest : compactFirstLine(`正在 ${latest}`, 96);
    const task = compactFirstLine(cleanAgentTask(agent.task), 88);
    if (task) return task;
    return '正在思考…';
  }

  const splitText = compactFirstLine(splitSubagentResult(agent.result).text, 88);
  if (splitText) return splitText;
  const conclusion = compactFirstLine(agent.conclusion, 88);
  if (conclusion) return conclusion;
  const rawReason = String(agent.stopReason || '').trim();
  if (rawReason) {
    return STOP_REASON_LABELS[rawReason.toUpperCase()] || compactFirstLine(rawReason, 88);
  }
  const task = compactFirstLine(cleanAgentTask(agent.task), 88);
  if (status === 'stopped' || status === 'interrupted') return task ? compactFirstLine(`已中止 · ${task}`, 88) : '运行结束时仍未完成';
  if (status === 'failed') return '执行失败，未返回原因';
  return task || '已完成';
}

/** 计算子代理耗时（ms）：优先 finishedAt - startedAt，运行中取 Math.max(0, now - startedAt)，无效返回 null。 */
export function agentElapsedMs(agent: AgentTimingSource | null | undefined, now = Date.now()): number | null {
  if (!agent) return null;
  const started = agent.startedAt;
  if (typeof started !== 'number' || !Number.isFinite(started) || started <= 0) return null;
  const finished = agent.finishedAt;
  if (typeof finished === 'number' && Number.isFinite(finished) && finished >= started) {
    return finished - started;
  }
  if (agent.status === 'running') {
    if (typeof now !== 'number' || !Number.isFinite(now)) return null;
    return Math.max(0, now - started);
  }
  return null;
}

/** 返回精炼的子代理徽标（角色 / 工作树或分支 / 后台），去重且最多 3 个。 */
export function agentBadges(agent: AgentBadgeSource | null | undefined): string[] {
  if (!agent) return [];
  const badges: string[] = [];
  const pushUnique = (raw: string) => {
    const value = raw.trim();
    if (!value || badges.includes(value) || badges.length >= 3) return;
    badges.push(value);
  };
  if (agent.role) pushUnique(String(agent.role));
  const branch = String(agent.worktreeBranch || '').trim().replace(/^refs\/heads\//, '');
  if (branch) pushUnique(branch);
  else if (agent.isolation === 'worktree') pushUnique('工作树');
  if (agent.background) pushUnique('后台');
  return badges;
}
