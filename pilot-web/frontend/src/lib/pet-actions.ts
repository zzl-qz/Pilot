import type { QuickCommand } from '../types/input.js';

export interface PetQuickAction {
  id: string;
  label: string;
  hint: string;
  prompt: string;
}

interface PetQuickActionContext {
  connected: boolean;
  changedFiles: number;
  outcome: string;
  planDone: number;
  planTotal: number;
}

/** 根据当前会话状态生成最多三条可执行快捷任务，点击后直接交给现有任务管线。 */
export function buildPetQuickActions(context: PetQuickActionContext): PetQuickAction[] {
  if (!context.connected) return [];
  const actions: PetQuickAction[] = [];
  if (context.changedFiles > 0) {
    actions.push({
      id: 'review',
      label: '审查改动',
      hint: '只读审查当前未提交改动',
      prompt: '/review 审查当前未提交改动，优先找出正确性、安全和回归风险，并给出可操作的修复建议。'
    });
  }
  if (/error|fail/i.test(context.outcome)) {
    actions.push({
      id: 'fix',
      label: '修复失败',
      hint: '定位最近一次失败原因并修复',
      prompt: '/fix 检查最近一次失败的测试或运行日志，定位根因后修复并重新验证。'
    });
  }
  if (context.planTotal > context.planDone) {
    actions.push({
      id: 'plan',
      label: '继续计划',
      hint: '推进剩余计划步骤',
      prompt: '继续完成当前计划中尚未完成的步骤，每完成一步先验证再继续。'
    });
  }
  if (actions.length === 0) {
    actions.push({
      id: 'test',
      label: '跑测试',
      hint: '运行项目测试并汇总失败',
      prompt: '/test'
    });
  }
  return actions.slice(0, 3);
}

/** 输入以 / 开头且还没敲参数时，返回匹配的快捷指令候选。 */
export function petCommandSuggestions(value: string, commands: readonly QuickCommand[]): QuickCommand[] {
  const trimmed = value.trimStart();
  if (!trimmed.startsWith('/')) return [];
  const query = trimmed.slice(1);
  if (/\s/.test(query)) return [];
  const needle = query.toLowerCase();
  return commands.filter((command) => {
    const fields = [command.name.slice(1), command.label, command.hint, ...command.aliases];
    return fields.some((field) => field.toLowerCase().includes(needle));
  }).slice(0, 5);
}
