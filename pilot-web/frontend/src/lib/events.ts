import type { ResultRow, ThreadRow } from '../types/thread.js';

/**
 * 事件流的纯逻辑：游标去重与失败码归类。
 *
 * <p>这两件事原来嵌在 app.js 的 handleEvent 里，是重连、回放、翻页三条路径共用的判定，
 * 出错的表现又都很隐蔽（重复渲染、丢掉一段历史、把「暂停」显示成「失败」），
 * 所以抽出来单测。
 */

/**
 * 只用于界面、不进游标的瞬时事件。
 *
 * <p>它们没有落库序号，推进游标会让之后的正式事件因「序号更小」被当成重复丢掉；
 * 但它们又必须参与渲染（流式输出就靠它们），所以「应用」与「推进游标」要分开判断。
 */
const EPHEMERAL_EVENTS = new Set(['assistant.block.preview']);

export function isEphemeral(type: string) {
  return EPHEMERAL_EVENTS.has(type);
}

export const RUN_END_EVENTS = ['run.completed', 'run.failed', 'run.ended', 'run.cancelled'] as const;

export function isRunEnd(type: string | undefined): type is typeof RUN_END_EVENTS[number] {
  return RUN_END_EVENTS.some(event => event === type);
}

/** 终态提示只由最近一轮决定，避免旧的可恢复结果覆盖新结果。 */
export function latestRunResult(rows: readonly ThreadRow[] | null | undefined): ResultRow | null {
  for (let index = (rows?.length || 0) - 1; index >= 0; index -= 1) {
    const row = rows![index];
    if (row.type === 'result') return row;
  }
  return null;
}

/**
 * 判断一条事件是否应该被应用，以及应用后游标停在哪里。
 *
 * <p>三条规则：
 * <ul>
 *   <li>{@code assistant.block.preview} 沿用上一条已落库事件的序号，
 *       不能推进游标，否则后面的正式事件会因为「序号更小」被当成重复丢掉；</li>
 *   <li>序号不大于当前游标的是旧连接重复推送的，跳过；</li>
 *   <li>没有序号的事件（本地回显）照常应用，但不动游标。</li>
 * </ul>
 *
 * @returns {{apply: boolean, cursor: number}}
 */
export function applyRule(event: { type: string; sequence?: number } | null | undefined, cursor: number | undefined) {
  const current = Number.isFinite(cursor) ? cursor! : 0;
  if (!event || isEphemeral(event.type)) {
    return { apply: false, cursor: current };
  }
  if (typeof event.sequence !== 'number') {
    return { apply: true, cursor: current };
  }
  if (event.sequence <= current) {
    return { apply: false, cursor: current };
  }
  return { apply: true, cursor: event.sequence };
}

/**
 * run.failed 的语义分档：取消、暂停/中断、目标阻塞、预算用尽和真失败。
 *
 * <p>「步数触顶」和「中断」都不是任务失败——历史还在，继续跑就行，
 * 界面上要显示成暂停而不是红色错误。
 */
export function classifyRunFailure(code: unknown) {
  const value = String(code || '').toUpperCase();
  const cancelled = value === 'CANCELLED';
  const paused = value === 'MAX_STEPS' || value === 'PAUSED';
  const interrupted = value === 'INTERRUPTED';
  const blocked = value === 'BLOCKED';
  const budgetLimited = value === 'BUDGET_LIMITED' || value === 'BUDGET_EXHAUSTED';
  // 计划没做完/验证没跑完不是崩溃：进度还在，用户接着说一句就能继续。
  const incomplete = value === 'TASK_INCOMPLETE' || value === 'PARTIAL';
  const outcome = ['WAITING', 'NEED_INPUT', 'UNVERIFIED', 'NO_PROGRESS', 'REVIEW_UNAVAILABLE',
    'VERIFICATION_FAILED'].includes(value) ? value : '';
  return {
    cancelled,
    paused,
    interrupted,
    blocked,
    budgetLimited,
    incomplete,
    outcome,
    resumable: paused || interrupted || blocked || budgetLimited || incomplete || Boolean(outcome)
  };
}

/** 计划进度文案：没有计划时返回空串，避免界面上出现「· 计划 0/0」。 */
export function planProgressLabel(done: unknown, total: unknown) {
  const totalCount = Number(total || 0);
  if (!totalCount) {
    return '';
  }
  return ` · 计划 ${Number(done || 0)}/${totalCount}`;
}

export type RunOutcomeCategory = 'completed' | 'partial' | 'blocked' | 'cancelled' | 'failed';

export interface ResolvedRunOutcome {
  category: RunOutcomeCategory;
  outcome: string;
  tone: 'text' | 'warn' | 'error';
  title: string;
  status: string;
  phase: string;
  resumable: boolean;
  attention: 'done' | 'idle' | 'attention' | 'error';
}

const ENDED_OUTCOME_SPEC: Record<string, Omit<ResolvedRunOutcome, 'outcome'>> = {
  COMPLETED: { category: 'completed', tone: 'text', title: '执行结束', status: '结束', phase: '就绪', resumable: false, attention: 'done' },
  PARTIAL: { category: 'partial', tone: 'warn', title: '本轮部分交付', status: '可继续', phase: '可继续', resumable: true, attention: 'attention' },
  TASK_INCOMPLETE: { category: 'partial', tone: 'warn', title: '还有步骤没做完', status: '可继续', phase: '可继续', resumable: true, attention: 'attention' },
  BLOCKED: { category: 'blocked', tone: 'warn', title: '任务遇到阻塞', status: '遇到阻塞', phase: '遇到阻塞', resumable: true, attention: 'attention' },
  NEED_INPUT: { category: 'blocked', tone: 'warn', title: '等待补充信息', status: '需要输入', phase: '等待补充', resumable: false, attention: 'attention' },
  WAITING: { category: 'blocked', tone: 'warn', title: '等待外部事件', status: '等待外部事件', phase: '等待外部事件', resumable: true, attention: 'attention' },
  BUDGET_LIMITED: { category: 'partial', tone: 'warn', title: '本轮已达预算', status: '已达预算', phase: '已达预算', resumable: true, attention: 'attention' },
  BUDGET_EXHAUSTED: { category: 'partial', tone: 'warn', title: '本轮已达预算', status: '已达预算', phase: '已达预算', resumable: true, attention: 'attention' },
  MAX_STEPS: { category: 'partial', tone: 'warn', title: '本轮已暂停', status: '可继续', phase: '已暂停', resumable: true, attention: 'idle' },
  PAUSED: { category: 'partial', tone: 'warn', title: '本轮已暂停', status: '可继续', phase: '已暂停', resumable: true, attention: 'idle' },
  INTERRUPTED: { category: 'partial', tone: 'warn', title: '运行已中断', status: '已中断', phase: '已中断', resumable: true, attention: 'attention' },
  NO_PROGRESS: { category: 'partial', tone: 'warn', title: '暂无有效进展', status: '暂无有效进展', phase: '暂无有效进展', resumable: true, attention: 'attention' },
  UNVERIFIED: { category: 'partial', tone: 'warn', title: '结果未验证', status: '结果未验证', phase: '结果待核验', resumable: true, attention: 'attention' },
  REVIEW_UNAVAILABLE: { category: 'partial', tone: 'warn', title: '核验暂不可用', status: '核验暂不可用', phase: '核验暂不可用', resumable: true, attention: 'attention' },
  VERIFICATION_FAILED: { category: 'partial', tone: 'warn', title: '验证未通过', status: '验证未通过', phase: '验证未通过', resumable: true, attention: 'attention' },
  CANCELLED: { category: 'cancelled', tone: 'warn', title: '运行已取消', status: '取消', phase: '已取消', resumable: true, attention: 'idle' },
  FAILED: { category: 'failed', tone: 'error', title: '运行失败', status: '失败', phase: '运行失败', resumable: false, attention: 'error' }
};

/**
 * 统一的运行结束态映射（单一事实源）：供 reducer、顶栏状态、结果卡共享，避免多处字典漂移。
 */
export function resolveRunOutcome(
  rawOutcome: unknown,
  eventType: typeof RUN_END_EVENTS[number] = 'run.ended',
  code?: unknown
): ResolvedRunOutcome {
  if (eventType === 'run.completed') {
    return { outcome: 'COMPLETED', ...ENDED_OUTCOME_SPEC.COMPLETED };
  }
  if (eventType === 'run.cancelled') {
    return { outcome: 'CANCELLED', ...ENDED_OUTCOME_SPEC.CANCELLED };
  }
  const normalized = String(rawOutcome || '').trim().toUpperCase();
  const normalizedCode = String(code || '').trim().toUpperCase();
  if (eventType === 'run.ended') {
    const key = normalized || 'PARTIAL';
    const matched = ENDED_OUTCOME_SPEC[key];
    if (matched) return { outcome: key, ...matched };
    // 后端新增未知非失败结束态统一归为 PARTIAL，确保 reducer、结果卡与顶栏 runPhase 口径一致不漂移。
    return {
      outcome: 'PARTIAL',
      category: 'partial',
      tone: 'warn',
      title: '本轮结束',
      status: '可继续',
      phase: '可继续',
      resumable: true,
      attention: 'attention'
    };
  }
  // run.failed：保留既有 classifyRunFailure 归类与标题契约（如 NEED_INPUT / MAX_STEPS）。
  const failureCode = normalizedCode || normalized;
  const failure = classifyRunFailure(failureCode);
  const outcome = failure.outcome || failureCode || 'FAILED';
  if (failure.outcome) {
    const spec = ENDED_OUTCOME_SPEC[failure.outcome];
    const label = spec?.status || failure.outcome;
    return {
      outcome: failure.outcome,
      category: spec?.category ?? 'partial',
      tone: 'warn',
      title: `本轮结束 · ${label}`,
      status: label,
      phase: spec?.phase ?? label,
      resumable: failure.outcome !== 'NEED_INPUT',
      attention: 'attention'
    };
  }
  if (failure.incomplete) return { outcome, ...ENDED_OUTCOME_SPEC.TASK_INCOMPLETE };
  if (failure.blocked) return { outcome, ...ENDED_OUTCOME_SPEC.BLOCKED };
  if (failure.budgetLimited) return { outcome, ...ENDED_OUTCOME_SPEC.BUDGET_LIMITED };
  if (failure.paused) return { outcome, ...ENDED_OUTCOME_SPEC.PAUSED };
  if (failure.interrupted) return { outcome, ...ENDED_OUTCOME_SPEC.INTERRUPTED };
  if (failure.cancelled) {
    return { outcome, category: 'cancelled', tone: 'warn', title: '本轮已取消', status: '已取消', phase: '已取消', resumable: false, attention: 'idle' };
  }
  return {
    outcome,
    category: 'failed',
    tone: 'error',
    title: `运行失败 · ${failureCode || 'ERROR'}`,
    status: '失败',
    phase: '运行失败',
    resumable: false,
    attention: 'error'
  };
}
