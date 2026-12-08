export type PlanAnnotationAction = 'revise' | 'skip';

export interface PlanStepAnnotation {
  stepIndex: number;
  stepText: string;
  action: PlanAnnotationAction;
  comment: string;
}

export const PLAN_APPROVE_EXECUTE_PROMPT = '方案已确认，请切换到执行模式并按上述方案逐步实施与验证。';

const FENCE_RE = /^\s{0,3}(`{3,}|~{3,})/;
const ORDERED_STEP_RE = /^\s{0,3}(\d+)[.)]\s+(.+)$/;
const TASK_STEP_RE = /^\s{0,3}[-*+]\s+\[[ xX]\]\s+(.+)$/;
const MAX_EXTRACTED_STEPS = 24;

function stripInlineMarkdown(text: string): string {
  return text
    .replace(/!\[([^\]]*)\]\([^)]+\)/g, '$1')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/~~([^~]+)~~/g, '$1')
    .replace(/\*([^*]+)\*/g, '$1')
    .replace(/\s+/g, ' ')
    .trim();
}

/**
 * 从 Plan 模式的 Markdown 回复中提取可逐项批注的步骤列表（有序列表或任务清单）。
 * 跳过代码围栏内部内容，至少 2 步才视为可批注方案清单，避免把普通单句误判为计划。
 */
export function extractMarkdownPlanSteps(markdown: unknown): string[] {
  const lines = String(markdown || '').replace(/\r\n/g, '\n').split('\n');
  const steps: string[] = [];
  let fenceChar = '';
  let fenceLen = 0;

  for (const line of lines) {
    const fence = line.match(FENCE_RE);
    if (fence) {
      const marker = fence[1][0];
      const len = fence[1].length;
      if (!fenceChar) {
        fenceChar = marker;
        fenceLen = len;
      } else if (marker === fenceChar && len >= fenceLen && /^\s{0,3}(?:`{3,}|~{3,})\s*$/.test(line)) {
        fenceChar = '';
        fenceLen = 0;
      }
      continue;
    }
    if (fenceChar) continue;

    const ordered = line.match(ORDERED_STEP_RE);
    const task = ordered ? null : line.match(TASK_STEP_RE);
    const raw = ordered ? ordered[2] : task ? task[1] : '';
    if (!raw) continue;
    const clean = stripInlineMarkdown(raw).slice(0, 140);
    if (!clean) continue;
    steps.push(clean);
    if (steps.length >= MAX_EXTRACTED_STEPS) break;
  }

  return steps.length >= 2 ? steps : [];
}

export function planStepKey(stepIndex: number, stepText: string): string {
  return `${stepIndex}:${stepText.trim()}`;
}

export function normalizePlanAnnotation(input: {
  stepIndex: number;
  stepText: string;
  action?: PlanAnnotationAction;
  comment?: string;
}): PlanStepAnnotation | null {
  if (!Number.isInteger(input.stepIndex) || input.stepIndex < 0) return null;
  const stepText = String(input.stepText || '').replace(/\s+/g, ' ').trim().slice(0, 160);
  if (!stepText) return null;
  const action: PlanAnnotationAction = input.action === 'skip' ? 'skip' : 'revise';
  const comment = String(input.comment || '').replace(/\r?\n+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 500);
  if (action === 'revise' && !comment) return null;
  return { stepIndex: input.stepIndex, stepText, action, comment };
}

/**
 * 将收集到的多条步骤批注格式化为清晰、无歧义的修订或执行指令。
 */
export function formatPlanReviewFeedback(
  annotations: readonly PlanStepAnnotation[],
  options: { execute?: boolean } = {}
): string {
  const valid = annotations
    .map((item) => normalizePlanAnnotation(item))
    .filter((item): item is PlanStepAnnotation => item !== null)
    .sort((a, b) => a.stepIndex - b.stepIndex);

  if (!valid.length) return '';

  const header = options.execute
    ? '请结合以下针对具体步骤的修订意见调整方案后，直接开始实施并验证：'
    : '请先不要修改文件，按以下针对具体步骤的批注修订方案后再给我确认：';

  const lines = valid.map((item) => {
    const tag = item.action === 'skip' ? '跳过此步' : '需调整';
    const detail = item.comment ? `：${item.comment}` : '';
    return `- 第 ${item.stepIndex + 1} 步（${item.stepText}）[${tag}]${detail}`;
  });

  return `${header}\n${lines.join('\n')}`;
}
