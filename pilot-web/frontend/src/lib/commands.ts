import type { BuiltinCommand, QuickCommand } from '../types/input.js';
import type { SessionSummary } from '../types/core.js';
import { PERMISSION_MODES, normalizePermission, type PermissionMode } from './permission.js';
import { shortcut } from './interaction.js';
export const QUICK_COMMANDS: BuiltinCommand[] = [
  {
    name: '/goal',
    kind: 'mode',
    keepPrefix: true,
    label: '持续目标模式',
    hint: '长任务自治推进：拆解步骤、多轮验证直到达成',
    argumentHint: '[长期目标或完整交付要求]',
    aliases: ['goal', '目标', 'mubiao'],
    prompt: (args) => '/goal' + (args ? ' ' + args : '')
  },
  {
    name: '/plan',
    kind: 'mode',
    keepPrefix: true,
    label: '只读规划',
    hint: '先梳理现状并拟定可执行计划，批准后再改代码',
    argumentHint: '[要分析规划的需求]',
    aliases: ['plan', '规划'],
    prompt: (args) => '/plan' + (args ? ' ' + args : '')
  },
  {
    name: '/review',
    kind: 'mode',
    keepPrefix: true,
    label: '独立审查',
    hint: '固定审查协议+只读工具，按风险审阅改动（可指定范围）',
    argumentHint: '[可选审查范围]',
    aliases: ['review'],
    // 直发命令原文：服务端识别 /review 后进入独立审查模式（只读工具表 + 固定协议），
    // 不在前端展开成自然语言——那会退回普通对话，协议与只读裁剪都不生效。
    prompt: (args) => `/review${args ? ` ${args}` : ''}`
  },
  {
    name: '/browser',
    kind: 'mode',
    keepPrefix: true,
    label: '浏览器任务',
    hint: '启用浏览器与独立子代理完成网页验收或操作（可附 URL）',
    argumentHint: '[URL 或网页验收任务]',
    aliases: ['browser'],
    prompt: (args) => `/browser${args ? ` ${args}` : ''}`
  },
  {
    name: '/teamwork',
    kind: 'mode',
    keepPrefix: true,
    label: '团队分工',
    hint: '多子代理分工协作：定契约、隔离 Worktree 并行编码并独立审查',
    argumentHint: '[要并行拆分协作的复杂任务]',
    aliases: ['teamwork', 'team', '团队', '协作'],
    prompt: (args) => `/teamwork${args ? ` ${args}` : ''}`
  },
  {
    name: '/swarm',
    kind: 'mode',
    keepPrefix: true,
    advanced: true,
    label: '蜂群协同',
    hint: '共享消息板协同：多子代理 @mention 沟通并自主认领推进子任务',
    argumentHint: '[多模块长周期协同目标]',
    aliases: ['swarm', '蜂群', '协同'],
    prompt: (args) => `/swarm${args ? ` ${args}` : ''}`
  },
  {
    name: '/pipeline',
    kind: 'mode',
    keepPrefix: true,
    advanced: true,
    label: '流水线编排',
    hint: '运行可复用多 Agent 审查或先测后修流水线（可指定名称与范围）',
    argumentHint: '[流水线名称 可选参数]',
    aliases: ['pipeline', 'pipe', '流水线'],
    prompt: (args) => `/pipeline${args ? ` ${args}` : ''}`
  },
  {
    name: '/compact',
    kind: 'mode',
    keepPrefix: true,
    label: '压缩上下文',
    hint: '立即整理当前会话上下文，释放窗口额度',
    argumentHint: '[可选保留重点]',
    aliases: ['compact', '压缩'],
    prompt: (args) => '/compact' + (args ? ' ' + args : '')
  },
  {
    name: '/schedule',
    kind: 'mode',
    keepPrefix: true,
    label: '定时任务',
    hint: '打开定时计划管理，或直接创建周期/延时任务',
    argumentHint: '[定时要求；留空打开管理]',
    aliases: ['schedule', 'cron', '定时'],
    prompt: (args) => '/schedule' + (args ? ' ' + args : '')
  },
  {
    name: '/test',
    kind: 'command',
    label: '运行测试',
    hint: '运行项目测试并汇总失败',
    aliases: ['test', 'tests'],
    prompt: (args) => `运行项目测试${args ? `（${args}）` : ''}，汇总失败用例与原因，不要改动代码。`
  },
  {
    name: '/fix',
    kind: 'command',
    label: '修复问题',
    hint: '定位问题、修改代码并验证',
    aliases: ['fix'],
    prompt: (args) => `读取最近一次失败的测试或编译错误，${args ? `重点处理：${args}；` : ''}定位根因并直接修改代码，改完重新运行验证。`
  },
  {
    name: '/run',
    kind: 'command',
    label: '运行指定验证',
    hint: '描述要运行的模块或验证目标',
    aliases: ['run'],
    prompt: (args) => args
      ? `在当前项目中运行以下验证并整理结果：${args}`
      : '运行当前项目测试，并把失败点整理出来。'
  },
  {
    name: '/explain',
    kind: 'command',
    label: '解释代码',
    hint: '解释文件、模块或调用链',
    aliases: ['explain'],
    prompt: (args) => `解释当前工作区中的代码${args ? `，重点说明：${args}` : ''}，涵盖核心逻辑、调用链和潜在风险。`
  },
  {
    name: '/btw',
    kind: 'mode',
    keepPrefix: true,
    label: '旁路追问',
    hint: '不打断主任务、不改文件，后台只读快答支线问题',
    argumentHint: '<支线问题>',
    aliases: ['btw', '旁路', '支线'],
    prompt: (args) => `/btw${args ? ` ${args}` : ''}`
  },
  {
    name: '/effort',
    kind: 'mode',
    keepPrefix: true,
    label: '推理力度',
    hint: '指定推理力度，后接任务仅作用于本条。auto 恢复跟随模型设置',
    argumentHint: 'auto|off|minimal|low|medium|high|xhigh|max [任务]',
    aliases: ['effort', '力度', '深度'],
    prompt: (args) => `/effort${args ? ` ${args}` : ''}`
  },
  {
    name: '/grill-me',
    kind: 'mode',
    keepPrefix: true,
    label: '开工前逐题追问',
    hint: '强锁只读，每次只问一题并给出推荐项，收敛后再实施',
    argumentHint: '[待梳理需求或设计方案]',
    aliases: ['grill', 'grill-me', '逐题', '面试'],
    prompt: (args) => `/grill-me${args ? ` ${args}` : ''}`
  },
  {
    name: '/boost',
    kind: 'mode',
    keepPrefix: true,
    label: '深度多假设推理',
    hint: '拉起对照假设验证、多轮对抗审查并记录假设证据账本',
    argumentHint: '[复杂疑难问题或架构抉择]',
    aliases: ['boost', '深推理', '假设'],
    prompt: (args) => `/boost${args ? ` ${args}` : ''}`
  },
  {
    name: '/ego-browser',
    kind: 'mode',
    keepPrefix: true,
    label: 'Ego Lite 浏览器',
    hint: '本轮显式路由至本机 Ego Lite 浏览器，复用登录态并保留安全护栏',
    argumentHint: '[URL 或网页操作任务]',
    aliases: ['ego', 'ego-browser', 'egolite'],
    prompt: (args) => `/ego-browser${args ? ` ${args}` : ''}`
  }
];

const COMMAND_PALETTE_ACTIONS = [
  { label: '新任务（当前工作区）', hint: shortcut('N'), keywords: ['任务', '工作区', 'workspace', 'new'], action: 'new-session' },
  { label: '切换工作区目录', hint: '', keywords: ['工作区', '目录', '切换', '文件夹', 'workspace', 'folder', 'project'], action: 'pick-workspace' },
  { label: '在外部终端打开工作区', hint: '', keywords: ['终端', '命令行', 'terminal', 'shell', 'iterm', 'powershell', 'wt'], action: 'open-terminal' },
  { label: '在 IDE 中打开工作区', hint: '', keywords: ['ide', 'vscode', 'code', 'cursor', 'idea', 'zed', '编辑器', '打开'], action: 'open-ide' },
  { label: '切换浅色 / 深色主题', hint: '', keywords: ['主题', '外观', '浅色', '深色', '明暗', 'dark', 'light', 'theme'], action: 'toggle-theme' },
  { label: '收起 / 展开侧栏', hint: shortcut('B'), keywords: ['侧栏', '导航', 'sidebar', 'rail'], action: 'toggle-sidebar' },
  { label: '切换活动/变更面板', hint: shortcut('J'), keywords: ['活动', '变更', '审阅', '面板', 'activity', 'changes', 'inspector'], action: 'toggle-activity' },
  { label: '打开设置', hint: shortcut(','), keywords: ['设置', '主题', '外观', '强调色', '模型', 'settings', 'theme'], action: 'open-settings' },
  { label: '查看全部快捷键速查表', hint: shortcut('/'), keywords: ['快捷键', '热键', 'shortcut', 'keymap', 'help'], action: 'open-shortcuts' },
  { label: '聚焦输入框', hint: '', keywords: ['输入', '聚焦', 'composer', 'focus'], action: 'focus-composer' },
  { label: '查看上下文与压缩', hint: '', keywords: ['上下文', '压缩', 'context', 'compact', 'token'], action: 'open-context' },
  { label: '刷新工作台数据（保留草稿）', hint: 'F5', keywords: ['刷新', '同步', 'refresh', 'sync'], action: 'refresh-workbench' },
  { label: '重新载入工作台界面', hint: shortcut('R'), keywords: ['刷新', '重新载入', '界面', 'reload'], action: 'reload-workbench' },
  { label: '刷新变更', hint: '', keywords: ['变更', '刷新', 'diff'], action: 'refresh-changes' },
  { label: '复制会话 ID', hint: '', keywords: ['会话', '复制', 'id', 'session'], action: 'copy-session-id' },
  { label: '清空当前视图', hint: '', keywords: ['清空', '重置', '视图', 'reset'], action: 'reset-view' },
  { label: '导出对话为 Markdown', hint: '', keywords: ['导出', '下载', '保存', '对话', 'export', 'markdown', 'md'], action: 'export-markdown' },
  { label: '开启 / 关闭桌面通知', hint: '', keywords: ['通知', '提醒', '后台', 'notification', 'notify'], action: 'toggle-notify' },
  { label: '打开提醒与提示音设置', hint: '', keywords: ['提醒', '声音', '提示音', '悬浮窗', 'sound', 'alert'], action: 'open-alerts' },
  { label: '开启 / 关闭提示音', hint: '', keywords: ['提示音', '声音', '静音', 'sound', 'audio', 'mute'], action: 'toggle-sound' },
  { label: '重新连接事件流', hint: '', keywords: ['重连', '事件', '连接', 'reconnect'], action: 'reconnect' }
];

export function filterQuickCommands(query: unknown, commands: readonly QuickCommand[] = QUICK_COMMANDS) {
  const needle = String(query || '').trim().toLowerCase();
  return (commands || []).filter((command) => {
    const fields = [command.name, command.label, command.hint, command.argumentHint || '', ...command.aliases];
    return !needle || fields.some((field) => field.toLowerCase().includes(needle));
  });
}

export interface ParsedSlashCommand {
  command: string;
  args: string;
}

/**
 * 按词边界解析输入开头的斜杠命令（忽略大小写），不误命中前缀拼接词或路径。
 */
export function parseSlashCommand(text: unknown): ParsedSlashCommand | null {
  const trimmed = String(text || '').trim();
  const match = /^\/([a-zA-Z0-9_-]+)(?:[:：]\s*([\s\S]*)|\s+([\s\S]*))?$/.exec(trimmed);
  if (!match) return null;
  return {
    command: `/${match[1].toLowerCase()}`,
    args: (match[2] ?? match[3] ?? '').trim()
  };
}

export type SlashModeCommand =
  | '/goal'
  | '/boost'
  | '/plan'
  | '/review'
  | '/browser'
  | '/ego-browser'
  | '/teamwork'
  | '/swarm'
  | '/pipeline'
  | '/compact'
  | '/schedule';

export interface ActiveSlashMode {
  command: SlashModeCommand;
  badge: string;
  summary: string;
  tone: 'accent' | 'warn' | 'neutral';
}

const ACTIVE_SLASH_MODES: Readonly<Record<SlashModeCommand, ActiveSlashMode>> = {
  '/goal': { command: '/goal', badge: '目标模式', summary: '将自动拆解步骤并持续推进直至验证完成', tone: 'accent' },
  '/boost': { command: '/boost', badge: '深度推理', summary: '多假设对照取证、高推理力度与对抗复核验证', tone: 'accent' },
  '/plan': { command: '/plan', badge: '只读规划', summary: '先梳理现状并拟定可执行计划，批准后再改代码', tone: 'warn' },
  '/review': { command: '/review', badge: '独立审查', summary: '固定审查协议与只读工具，按风险审阅改动', tone: 'neutral' },
  '/browser': { command: '/browser', badge: '浏览器任务', summary: '启用浏览器与独立子代理完成网页操作或验收', tone: 'accent' },
  '/ego-browser': { command: '/ego-browser', badge: 'Ego Lite 浏览器', summary: '本轮定向路由至本机 Ego Lite 浏览器，保留 Pilot 审批与证据链', tone: 'accent' },
  '/teamwork': { command: '/teamwork', badge: '团队分工', summary: '多子代理在隔离 Worktree 中分工编码、串行合入并独立审查', tone: 'accent' },
  '/swarm': { command: '/swarm', badge: '蜂群协同', summary: '主协调者与子代理通过共享消息板协同推进多模块任务', tone: 'accent' },
  '/pipeline': { command: '/pipeline', badge: '流水线编排', summary: '按预设或自定义 YAML 流水线执行多 Agent 审查与验证', tone: 'accent' },
  '/compact': { command: '/compact', badge: '压缩上下文', summary: '立即整理当前会话上下文，释放窗口额度', tone: 'neutral' },
  '/schedule': { command: '/schedule', badge: '定时任务', summary: '留空打开定时管理，附带要求则直接规划定时任务', tone: 'neutral' }
};

const COMPOSABLE_SLASH_MODES = new Set(['/goal', '/boost', '/swarm', '/teamwork', '/browser', '/ego-browser']);

/** 仅检查消息最前端连续出现的可组合模式前缀（如 `/goal /boost 任务`），不误命中正文中的斜杠词。 */
export function hasLeadingComposableMode(text: unknown, targetMode: string): boolean {
  const needle = targetMode.toLowerCase();
  let rest = String(text || '').trim();
  while (rest.startsWith('/')) {
    const parsed = parseSlashCommand(rest);
    if (!parsed || !COMPOSABLE_SLASH_MODES.has(parsed.command)) break;
    if (parsed.command === needle) return true;
    rest = parsed.args;
  }
  return false;
}

/** 是否以任意可组合执行模式前缀开头（如 `/goal`、`/boost`、`/swarm`、`/teamwork`、`/browser`、`/ego-browser`）。 */
export function hasAnyLeadingComposableMode(text: unknown): boolean {
  const parsed = parseSlashCommand(text);
  return Boolean(parsed && COMPOSABLE_SLASH_MODES.has(parsed.command));
}

/** 识别草稿首词是否命中显式斜杠模式（词边界、忽略大小写）。 */
export function resolveActiveSlashMode(text: unknown): ActiveSlashMode | null {
  const parsed = parseSlashCommand(text);
  if (!parsed) return null;
  return ACTIVE_SLASH_MODES[parsed.command as SlashModeCommand] || null;
}

/** 去掉草稿开头的斜杠命令前缀与紧随冒号或空白，保留后续正文。 */
export function stripSlashCommandPrefix(text: unknown): string {
  return String(text || '').replace(/^\s*\/[a-zA-Z0-9_-]+(?:[:：][ \t]*|[ \t]+|\r?\n)?/, '');
}

export function filterPaletteActions(query: unknown) {
  const needle = String(query || '').trim().toLowerCase();
  return COMMAND_PALETTE_ACTIONS.filter((command) => {
    const fields = [command.label, command.hint, ...command.keywords];
    return !needle || fields.some((field) => field.toLowerCase().includes(needle));
  });
}

export function expandQuickCommand(command: BuiltinCommand, args = '') {
  return command.prompt(String(args).trim());
}

export type PaletteGroup = '快捷操作' | '审阅面板' | '切换会话' | '更多命令';

export type PaletteAction =
  | { kind: 'command'; name: string }
  | { kind: 'session'; sessionId: string }
  | { kind: 'execution-mode'; mode: 'act' | 'plan' }
  | { kind: 'permission-mode'; mode: PermissionMode }
  | { kind: 'inspector-tab'; tab: string }
  | { kind: 'settings'; section?: string }
  | { kind: 'open-search' };

export interface PaletteEntry {
  id: string;
  group: PaletteGroup;
  label: string;
  description?: string;
  shortcutKeys?: string;
  badge?: string;
  keywords: readonly string[];
  action: PaletteAction;
}

export interface PaletteSnapshot {
  sessions: readonly SessionSummary[];
  sideChatIds?: ReadonlySet<string>;
  currentSessionId?: string | null;
  executionMode: 'act' | 'plan';
  permissionMode: string;
  inspectorOpen: boolean;
  inspectorTab: string;
}

const INSPECTOR_TAB_ENTRIES: ReadonlyArray<{ tab: string; label: string; description: string; keywords: readonly string[] }> = [
  { tab: 'changes', label: '审阅 · 变更 (Diff)', description: '查看本轮与工作区 Git 改动', keywords: ['检查器', '变更', 'diff', 'git', '改动', '审阅', 'changes', 'inspector'] },
  { tab: 'preview', label: '审阅 · 文件', description: '预览并就地编辑工作区文件', keywords: ['检查器', '预览', '文件', 'file', 'preview', 'inspector', '审阅'] },
  { tab: 'commands', label: '审阅 · 命令与终端', description: '查看后台命令与终端输出', keywords: ['检查器', '终端', '命令', 'terminal', 'commands', 'shell', 'inspector', '审阅'] },
  { tab: 'browser', label: '审阅 · 浏览器', description: '查看受控浏览器画面与日志', keywords: ['检查器', '浏览器', '网页', 'browser', 'inspector', '审阅'] },
  { tab: 'products', label: '审阅 · 成果', description: '查看本会话沉淀的文档与产物', keywords: ['检查器', '成果', '产物', 'products', 'inspector', '审阅'] },
  { tab: 'agents', label: '审阅 · 子代理', description: '查看子代理完整对话、实时状态与就地审批', keywords: ['检查器', '子代理', 'subagent', 'agents', '审批', 'inspector', '审阅'] },
  { tab: 'instructions', label: '审阅 · 项目说明 (AGENTS.md)', description: '编辑工作区根目录 AGENTS.md 并按仓库起草', keywords: ['检查器', '项目说明', 'instructions', 'agents', 'rules', 'inspector', '审阅'] },
  { tab: 'files', label: '审阅 · 交付物工作台', description: '高清预览、批注与回退交付物版本', keywords: ['检查器', '交付物', '工作台', '附件', '批注', 'file', 'files', 'workbench', 'inspector', '审阅'] },
  { tab: 'chat', label: '审阅 · 侧边对话', description: '独立追问而不打断主任务', keywords: ['检查器', '侧边', '对话', 'side', 'chat', 'inspector', '审阅'] },
  { tab: 'activity', label: '审阅 · 活动记录', description: '查看完整事件与工具时间线', keywords: ['检查器', '活动', '事件', '日志', 'activity', 'timeline', 'inspector', '审阅'] }
];

const EXTRA_COMMAND_META: Record<string, { shortcutKeys?: string; featured?: boolean }> = {
  'pick-workspace': { featured: true },
  'open-terminal': { featured: true },
  'open-ide': { featured: true },
  'toggle-theme': { featured: true },
  'toggle-sidebar': { shortcutKeys: 'mod+b', featured: true },
  'open-shortcuts': { shortcutKeys: 'mod+/', featured: true },
  'focus-composer': {},
  'open-context': {},
  'refresh-workbench': { shortcutKeys: 'F5' },
  'reload-workbench': { shortcutKeys: 'mod+r' },
  'refresh-changes': {},
  'copy-session-id': {},
  'reset-view': {},
  'export-markdown': {},
  'toggle-notify': {},
  'open-alerts': {},
  'toggle-sound': {},
  'reconnect': {}
};

function matchesTokens(tokens: readonly string[], fields: ReadonlyArray<string | undefined>): boolean {
  if (!tokens.length) return true;
  const haystack = fields.filter(Boolean).join(' ').toLowerCase();
  return tokens.every((token) => haystack.includes(token));
}

function shortWorkspace(path: string | null | undefined): string {
  const parts = String(path || '').split(/[\\/]/).filter(Boolean);
  return parts.length ? parts[parts.length - 1] : '';
}

/**
 * 构建全局命令面板的分桶条目：
 * - 命令优先且独立限流，绝不被长会话列表挤掉；
 * - 支持多关键词空格分词匹配（中英文、路径名、模式名）。
 */
export function buildPaletteEntries(query: unknown, snapshot: PaletteSnapshot): PaletteEntry[] {
  const raw = String(query || '').trim().toLowerCase();
  const tokens = raw ? raw.split(/\s+/).filter(Boolean) : [];
  const hasQuery = tokens.length > 0;
  const items: PaletteEntry[] = [];

  const pushIfMatch = (entry: PaletteEntry) => {
    if (matchesTokens(tokens, [entry.label, entry.description, entry.group, entry.badge, ...entry.keywords])) {
      items.push(entry);
    }
  };

  // 1. 快捷操作
  const nextMode: 'act' | 'plan' = snapshot.executionMode === 'plan' ? 'act' : 'plan';
  pushIfMatch({
    id: 'cmd:new-session',
    group: '快捷操作',
    label: '新任务（新建会话）',
    description: '在当前工作区开始新对话',
    shortcutKeys: 'mod+n',
    keywords: ['新任务', '新建', '会话', '对话', 'new', 'session', 'workspace'],
    action: { kind: 'command', name: 'new-session' }
  });
  pushIfMatch({
    id: `mode:${nextMode}`,
    group: '快捷操作',
    label: nextMode === 'plan' ? '切换到规划模式 (Plan)' : '切换到执行模式 (Act)',
    description: nextMode === 'plan' ? '只读分析与出方案，不改动文件' : '允许改代码与运行命令',
    shortcutKeys: 'shift+tab',
    badge: snapshot.executionMode === 'plan' ? '当前 Plan' : '当前 Act',
    keywords: ['切换', '模式', 'plan', 'act', '规划', '分析', '执行', '只读', 'mode'],
    action: { kind: 'execution-mode', mode: nextMode }
  });
  if (hasQuery) {
    // 有搜索词时也允许直接搜当前所处的另一个执行模式
    pushIfMatch({
      id: `mode:${snapshot.executionMode}`,
      group: '快捷操作',
      label: snapshot.executionMode === 'plan' ? '规划模式 (Plan)' : '执行模式 (Act)',
      description: snapshot.executionMode === 'plan' ? '当前处于只读规划模式' : '当前处于执行模式',
      badge: '当前',
      keywords: ['模式', 'plan', 'act', '规划', '分析', '执行', 'mode'],
      action: { kind: 'execution-mode', mode: snapshot.executionMode }
    });
  }
  pushIfMatch({
    id: 'cmd:open-settings',
    group: '快捷操作',
    label: '打开设置',
    description: '外观、通知、技能与诊断配置',
    shortcutKeys: 'mod+,',
    keywords: ['设置', '偏好', '外观', '主题', 'settings', 'preferences'],
    action: { kind: 'settings' }
  });
  pushIfMatch({
    id: 'cmd:open-model-settings',
    group: '快捷操作',
    label: '打开模型设置',
    description: '配置对话模型、端点与 API Key',
    keywords: ['模型', '设置', 'api', 'key', '密钥', '端点', 'ollama', 'model', 'settings'],
    action: { kind: 'settings', section: 'model' }
  });
  pushIfMatch({
    id: 'cmd:open-search',
    group: '快捷操作',
    label: '搜索消息与书签',
    description: '跨会话检索历史问答与收藏',
    shortcutKeys: 'mod+shift+f',
    keywords: ['搜索', '消息', '书签', '历史', 'search', 'bookmark', 'find'],
    action: { kind: 'open-search' }
  });
  const currentPermission = normalizePermission(snapshot.permissionMode);
  for (const option of PERMISSION_MODES) {
    const active = currentPermission === option.mode;
    const entry: PaletteEntry = {
      id: `perm:${option.mode}`,
      group: '快捷操作',
      label: `权限模式 · ${option.label}`,
      description: option.hint,
      badge: active ? '当前' : undefined,
      keywords: ['权限', '安全', '审批', 'permission', 'mode', option.mode.toLowerCase(), option.label],
      action: { kind: 'permission-mode', mode: option.mode }
    };
    // 空查询仅展示切换权限入口（非当前高频档位），有查询词时全量匹配全部 4 档。
    if (hasQuery) pushIfMatch(entry);
  }
  if (!hasQuery) {
    items.push({
      id: 'cmd:open-permission-settings',
      group: '快捷操作',
      label: `切换权限模式（当前：${PERMISSION_MODES.find(item => item.mode === currentPermission)?.label || currentPermission}）`,
      description: '输入「权限」可直接切换完全放行 / 自动改文件 / 逐次批准 / 只读',
      keywords: ['权限', 'permission'],
      action: { kind: 'settings', section: 'permission' }
    });
  }

  // 2. 审阅面板
  pushIfMatch({
    id: 'cmd:toggle-activity',
    group: '审阅面板',
    label: snapshot.inspectorOpen ? '收起审阅面板' : '展开审阅面板',
    description: '切换右侧审阅抽屉的展开与收起',
    shortcutKeys: 'mod+j',
    badge: snapshot.inspectorOpen ? '已展开' : '已收起',
    keywords: ['检查器', '审阅', '面板', '开关', 'inspector', 'toggle', 'review'],
    action: { kind: 'command', name: 'toggle-activity' }
  });
  const inspectorLimit = hasQuery ? INSPECTOR_TAB_ENTRIES.length : 4;
  let inspectorCount = 0;
  for (const tabEntry of INSPECTOR_TAB_ENTRIES) {
    if (inspectorCount >= inspectorLimit) break;
    const active = snapshot.inspectorOpen && snapshot.inspectorTab === tabEntry.tab;
    const entry: PaletteEntry = {
      id: `inspector:${tabEntry.tab}`,
      group: '审阅面板',
      label: tabEntry.label,
      description: tabEntry.description,
      badge: active ? '当前' : undefined,
      keywords: tabEntry.keywords,
      action: { kind: 'inspector-tab', tab: tabEntry.tab }
    };
    if (matchesTokens(tokens, [entry.label, entry.description, entry.group, ...entry.keywords])) {
      items.push(entry);
      inspectorCount += 1;
    }
  }

  // 3. 切换会话（排除空白会话与侧边对话；空查询不挤占命令）
  const sessionLimit = hasQuery ? 12 : 6;
  let sessionCount = 0;
  for (const session of snapshot.sessions || []) {
    if (sessionCount >= sessionLimit) break;
    if (session.isBlank || snapshot.sideChatIds?.has(session.id)) continue;
    if (session.archived && !hasQuery) continue;
    const title = session.title || '新对话';
    const dir = shortWorkspace(session.workspace);
    const badge = session.id === snapshot.currentSessionId
      ? '当前'
      : session.status === 'RUNNING'
        ? '运行中'
        : session.archived
          ? '已归档'
          : undefined;
    if (matchesTokens(tokens, [title, session.workspace || '', dir, '会话', 'session', badge])) {
      items.push({
        id: `session:${session.id}`,
        group: '切换会话',
        label: title,
        description: dir || undefined,
        badge,
        keywords: [title, session.workspace || '', dir, '会话'],
        action: { kind: 'session', sessionId: session.id }
      });
      sessionCount += 1;
    }
  }

  // 4. 更多命令（复用 COMMAND_PALETTE_ACTIONS 其余条目，去重已在快捷操作中的条目）
  const handledActions = new Set(['new-session', 'open-settings', 'toggle-activity']);
  for (const command of COMMAND_PALETTE_ACTIONS) {
    if (handledActions.has(command.action)) continue;
    const meta = EXTRA_COMMAND_META[command.action];
    if (!hasQuery && !meta?.featured) continue;
    pushIfMatch({
      id: `cmd:${command.action}`,
      group: '更多命令',
      label: command.label,
      shortcutKeys: meta?.shortcutKeys,
      keywords: [...command.keywords, command.hint],
      action: { kind: 'command', name: command.action }
    });
  }

  return items;
}
