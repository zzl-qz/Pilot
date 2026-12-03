import type { BuiltinCommand, QuickCommand } from '../types/input.js';
import { shortcut } from './interaction.js';
export const QUICK_COMMANDS: BuiltinCommand[] = [
  {
    name: '/test',
    label: '运行测试',
    hint: '运行项目测试并汇总失败',
    aliases: ['test', 'tests'],
    prompt: (args) => `运行项目测试${args ? `（${args}）` : ''}，汇总失败用例与原因，不要改动代码。`
  },
  {
    name: '/fix',
    label: '修复问题',
    hint: '定位问题、修改代码并验证',
    aliases: ['fix'],
    prompt: (args) => `读取最近一次失败的测试或编译错误，${args ? `重点处理：${args}；` : ''}定位根因并直接修改代码，改完重新运行验证。`
  },
  {
    name: '/run',
    label: '运行指定验证',
    hint: '描述要运行的模块或验证目标',
    aliases: ['run'],
    prompt: (args) => args
      ? `在当前项目中运行以下验证并整理结果：${args}`
      : '运行当前项目测试，并把失败点整理出来。'
  },
  {
    name: '/review',
    label: '独立审查',
    hint: '固定审查协议+只读工具，按风险审阅改动（可指定范围）',
    aliases: ['review'],
    // 直发命令原文：服务端识别 /review 后进入独立审查模式（只读工具表 + 固定协议），
    // 不在前端展开成自然语言——那会退回普通对话，协议与只读裁剪都不生效。
    prompt: (args) => `/review${args ? ` ${args}` : ''}`
  },
  {
    name: '/browser',
    label: '浏览器任务',
    hint: '启用浏览器与独立浏览器子代理完成网页验收或操作（可附目标 URL/要求）',
    aliases: ['browser'],
    prompt: (args) => `/browser${args ? ` ${args}` : ''}`
  },
  {
    name: '/explain',
    label: '解释代码',
    hint: '解释文件、模块或调用链',
    aliases: ['explain'],
    prompt: (args) => `解释当前工作区中的代码${args ? `，重点说明：${args}` : ''}，涵盖核心逻辑、调用链和潜在风险。`
  }
];

const COMMAND_PALETTE_ACTIONS = [
  { label: '新任务（当前工作区）', hint: shortcut('N'), keywords: ['任务', '工作区', 'workspace', 'new'], action: 'new-session' },
  { label: '切换工作区目录', hint: '', keywords: ['工作区', '目录', '切换', '文件夹', 'workspace', 'folder', 'project'], action: 'pick-workspace' },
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
    const fields = [command.name, command.label, command.hint, ...command.aliases];
    return !needle || fields.some((field) => field.toLowerCase().includes(needle));
  });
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
