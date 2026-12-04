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
const EPHEMERAL_EVENTS = new Set(['assistant.preview', 'assistant.reasoning', 'assistant.block.preview']);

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
 *   <li>{@code assistant.preview} 和 {@code assistant.reasoning} 沿用上一条已落库事件的序号，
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
