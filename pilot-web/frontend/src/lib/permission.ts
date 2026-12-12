/**
 * 权限档位：以后端 PermissionMode 枚举为准（READ_ONLY / ASK / AUTO_EDIT / AUTO）。
 *
 * <p>早先界面自己造了 default / auto-edit / auto 三个值：保存时后端按枚举解析直接 400，
 * 顶栏 chip 还只能原样显示 AUTO_EDIT。这里统一成一份表，菜单、设置页、chip 都读它。
 */
export type PermissionMode = 'AUTO' | 'AUTO_EDIT' | 'ASK' | 'READ_ONLY';
export interface PermissionOption { mode: PermissionMode; label: string; code: PermissionMode; hint: string }
export const PERMISSION_MODES: PermissionOption[] = [
  {
    mode: 'AUTO',
    label: '完全放行',
    code: 'AUTO',
    hint: '工作区内的写入、命令与内置浏览器操作直接执行，无需逐次确认；发布包、全局安装仍需确认'
  },
  {
    mode: 'AUTO_EDIT',
    label: '自动改文件',
    code: 'AUTO_EDIT',
    hint: '改文件直接生效（可看 diff 回滚），命令仍需批准'
  },
  {
    mode: 'ASK',
    label: '逐次批准',
    code: 'ASK',
    hint: '每次写入和命令都要确认'
  },
  {
    mode: 'READ_ONLY',
    label: '只读',
    code: 'READ_ONLY',
    hint: '执行模式下也禁止改文件与跑写命令'
  }
];

export const DEFAULT_PERMISSION = 'AUTO';

/** 后端返回的可能是任意大小写；认不出来的档位按默认档处理，别让界面显示空值。 */
export function normalizePermission(mode: unknown): PermissionMode {
  const value = String(mode || '').trim().toUpperCase();
  return PERMISSION_MODES.some((item) => item.mode === value) ? value as PermissionMode : DEFAULT_PERMISSION;
}

export function permissionOf(mode: unknown) {
  const value = normalizePermission(mode);
  return PERMISSION_MODES.find((item) => item.mode === value) || PERMISSION_MODES[0];
}

export function permissionLabel(mode: unknown) {
  return permissionOf(mode).label;
}

const SHORT_PERMISSION_LABELS: Record<PermissionMode, string> = {
  ASK: '询问',
  AUTO_EDIT: '接受编辑',
  AUTO: '自动',
  READ_ONLY: '只读'
};

export function permissionShortLabel(mode: unknown): string {
  return SHORT_PERMISSION_LABELS[normalizePermission(mode)];
}

export function permissionHint(mode: unknown) {
  return permissionOf(mode).hint;
}

/** Antigravity 式工作模式组合拳：把执行模式、权限档位与收尾检查打包成开箱即用的 4 套组合，同时保留底部细粒度自定义微调。 */
type WorkflowPresetId = 'fast' | 'safe_edit' | 'review' | 'planning';
export type WorkspacePresetId = 'fast' | 'safe_edit' | 'review' | 'readonly';

export interface WorkflowPreset {
  id: WorkflowPresetId;
  label: string;
  badge?: string;
  hint: string;
  executionMode: 'act' | 'plan';
  permissionMode?: PermissionMode;
  completionChecks?: boolean;
}

export interface WorkspaceWorkflowPreset {
  id: WorkspacePresetId;
  label: string;
  badge?: string;
  hint: string;
  permissionMode: PermissionMode;
  completionChecks: boolean;
}

export const WORKFLOW_PRESETS: readonly WorkflowPreset[] = [
  {
    id: 'fast',
    label: '全自动推进',
    badge: '推荐',
    hint: '写入、命令与内置浏览器自动放行，零打扰直达结果',
    executionMode: 'act',
    permissionMode: 'AUTO',
    completionChecks: false
  },
  {
    id: 'safe_edit',
    label: '自动改代码 · 命令确认',
    hint: '文件修改直接落盘看 Diff 回滚，仅执行命令前询问确认',
    executionMode: 'act',
    permissionMode: 'AUTO_EDIT',
    completionChecks: false
  },
  {
    id: 'review',
    label: '审慎核验',
    hint: '写入与命令先审后改，交付前强制跑通测试与检查',
    executionMode: 'act',
    permissionMode: 'ASK',
    completionChecks: true
  },
  {
    id: 'planning',
    label: '先规划再动手',
    hint: '只读分析并给出完整方案，确认后再切回执行模式改代码',
    executionMode: 'plan'
  }
];

export const WORKSPACE_WORKFLOW_PRESETS: readonly WorkspaceWorkflowPreset[] = [
  {
    id: 'fast',
    label: '全自动推进',
    badge: '推荐',
    hint: '工作区写入、命令与内置浏览器自动放行，完成后直接交付',
    permissionMode: 'AUTO',
    completionChecks: false
  },
  {
    id: 'safe_edit',
    label: '自动改代码 · 命令确认',
    hint: '代码修改自动落盘（随时可按块回滚），执行命令前征求确认',
    permissionMode: 'AUTO_EDIT',
    completionChecks: false
  },
  {
    id: 'review',
    label: '审慎核验',
    hint: '每次写入与命令前先批准，并启用严格收尾验证检查',
    permissionMode: 'ASK',
    completionChecks: true
  },
  {
    id: 'readonly',
    label: '只读保护',
    hint: '禁止改文件与跑写命令，适合只读调研与代码审计',
    permissionMode: 'READ_ONLY',
    completionChecks: false
  }
];

export function resolveActiveWorkflowPreset(state: {
  executionMode: 'act' | 'plan';
  permissionMode: unknown;
  completionChecks?: boolean;
}): WorkflowPresetId | null {
  if (state.executionMode === 'plan') return 'planning';
  const mode = normalizePermission(state.permissionMode);
  const strict = Boolean(state.completionChecks);
  if (mode === 'AUTO' && !strict) return 'fast';
  if (mode === 'AUTO_EDIT' && !strict) return 'safe_edit';
  if (mode === 'ASK' && strict) return 'review';
  return null;
}

export function resolveWorkspaceWorkflowPreset(state: {
  permissionMode: unknown;
  completionChecks?: boolean;
}): WorkspacePresetId | null {
  const mode = normalizePermission(state.permissionMode);
  const strict = Boolean(state.completionChecks);
  if (mode === 'AUTO' && !strict) return 'fast';
  if (mode === 'AUTO_EDIT' && !strict) return 'safe_edit';
  if (mode === 'ASK' && strict) return 'review';
  if (mode === 'READ_ONLY' && !strict) return 'readonly';
  return null;
}
