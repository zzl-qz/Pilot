/** 工具图标 / 文案 / 状态说明：给用户看的短中文，不把协议字段原样甩出去。 */
import { isImeComposing } from './ime-guard.js';
import { GENERATED_TOOL_MAP, type GeneratedToolMetadata } from '../types/generated/tools.generated';

export function parseTimestamp(value: string | number | null | undefined): number | undefined {
  const parsed = typeof value === 'number' ? value : value ? Date.parse(value) : NaN;
  return Number.isFinite(parsed) ? parsed : undefined;
}

function eventTimestamp(event: { timestamp?: string | number } | null | undefined) {
  return parseTimestamp(event?.timestamp) ?? Date.now();
}

const TOOL_LABELS: Record<string, string> = {
  read_file: '读取',
  list_dir: '列目录',
  search_text: '搜索',
  rg_search: '搜索',
  grep: '搜索',
  ripgrep: '搜索',
  edit_file: '编辑',
  write_file: '写入',
  create_file: '新建',
  delete_file: '删除',
  move_file: '移动',
  glob_files: '找文件',
  find_files: '找文件',
  apply_patch: '补丁',
  run_command: '命令',
  bash: '命令',
  shell: '命令',
  command_status: '查命令',
  command_logs: '读日志',
  command_input: '写输入',
  stop_command: '停命令',
  browser: '浏览器',
  browser_agent: '浏览器子代理',
  web_search: '联网搜索',
  web_fetch: '拉取网页',
  mcp_tools: 'MCP 工具',
  mcp_call: 'MCP 调用',
  update_plan: '计划',
  classify_request: '请求分类',
  request_plan_approval: '计划审批',
  use_skill: '技能',
  read_tool_output: '读输出',
  spawn_agent: '子代理',
  send_agent_message: '子代理消息',
  wait_agents: '等待子代理',
  close_agent: '中止子代理',
  merge_agent_worktree: '合入子代理分支',
  coordinate_session: '跨会话协作',
  dispatch_agents: '派发',
  promote_goal: '提升目标',
  record_research: '记录调研',
  wait_until: '等待',
  ask_user: '提问',
  code_diagnostics: '诊断',
  code_symbol: '符号',
  git_status: 'Git 状态',
  git_diff: 'Git 差异',
  git_log: 'Git 历史',
  command_tasks: '命令列表',
  enable_tools: '启用工具',
  install_skill: '安装技能',
  local_resources: '本机资源',
  lsp: '语言服务',
  office: '办公文档',
  prepare_runtime: '运行环境',
  process_list: '进程列表',
  propose_skill: '提炼技能',
  publish_artifact: '发布成果',
  read_attachment: '读附件',
  read_memory: '读记忆',
  read_task_history: '读历史',
  remember: '记记忆',
  workspace_overview: '工作区概览'
};

export function toolMetadata(name: string): GeneratedToolMetadata | undefined {
  return GENERATED_TOOL_MAP[name];
}

export function parseAsk(args: string) {
  const text = String(args || '');
  if (!text.startsWith('ASK\n')) return null;
  const body = text.slice(4);
  const split = body.indexOf('\n');
  const question = split < 0 ? body : body.slice(0, split);
  const options = (split < 0 ? '' : body.slice(split + 1)).split('\u001f').filter(Boolean);
  return options.length >= 2 ? { question, options } : null;
}

export function questionChoice(option: string, custom: string) {
  const typed = String(custom || '').trim();
  return typed || String(option || '').trim();
}

export interface ParsedQuestionOption {
  raw: string;
  label: string;
  recommended: boolean;
}

const RECOMMENDED_TRAIL_RE = /\s*(?:[（(【\[]\s*(?:recommended|推荐)\s*[）)】\]]|(?:—|--|-)\s*(?:recommended|推荐))\s*$/i;
const RECOMMENDED_LEAD_RE = /^\s*[（(【\[]\s*(?:recommended|推荐)\s*[）)】\]]\s*/i;

/** 识别 AskUser 选项里的推荐标记用于高亮层次，同时保留原始文本回传服务端。 */
export function parseQuestionOption(raw: string): ParsedQuestionOption {
  const value = String(raw || '');
  const trimmed = value.trim();
  if (RECOMMENDED_TRAIL_RE.test(trimmed)) {
    const stripped = trimmed.replace(RECOMMENDED_TRAIL_RE, '').trim();
    return { raw: value, label: stripped || trimmed, recommended: true };
  }
  if (RECOMMENDED_LEAD_RE.test(trimmed)) {
    const stripped = trimmed.replace(RECOMMENDED_LEAD_RE, '').trim();
    return { raw: value, label: stripped || trimmed, recommended: true };
  }
  return { raw: value, label: trimmed, recommended: false };
}

export function defaultQuestionOptionIndex(options: readonly string[]): number {
  if (!options.length) return -1;
  const recommendedIndex = options.findIndex((option) => parseQuestionOption(option).recommended);
  return recommendedIndex >= 0 ? recommendedIndex : 0;
}

export type QuestionKeyAction =
  | { type: 'submit-index'; index: number }
  | { type: 'select-index'; index: number }
  | { type: 'move-index'; index: number }
  | { type: 'confirm-selected'; index: number }
  | { type: 'blur-card' }
  | null;

export function digitKeyFromEvent(event: Pick<KeyboardEvent, 'key' | 'code'>): number {
  if (/^[1-9]$/.test(event.key)) return Number(event.key);
  if (/^Digit([1-9])$/.test(event.code)) return Number(event.code.slice(5));
  return 0;
}

/**
 * AskUser 决策卡纯键盘分发器（跨平台兼容 + IME/AltGr/模态/输入框防误触）：
 * - Alt/Option+1..9：沿用原有一键直选提交；
 * - 裸数字 1..9（非输入区、无修饰键）：快速勾选并聚焦对应选项；
 * - ↑/↓/Home/End：在选项间切换勾选；
 * - Enter（非输入区且焦点不在其他无关控件）：确认提交当前已勾选选项；
 * - Escape（焦点在卡片内）：安全退出焦点，阻止冒泡误杀运行中任务。
 */
export function resolveQuestionKeyAction(
  event: Partial<Pick<KeyboardEvent, 'key' | 'code' | 'altKey' | 'ctrlKey' | 'metaKey' | 'shiftKey' | 'isComposing' | 'keyCode' | 'getModifierState'>>,
  context: {
    optionCount: number;
    selectedIndex: number;
    inTypingTarget: boolean;
    inQuestionCard: boolean;
    onInteractiveControl: boolean;
    modalBlocked: boolean;
    busy: boolean;
  }
): QuestionKeyAction {
  if (context.busy || context.modalBlocked) return null;
  if (isImeComposing(event) || event.getModifierState?.('AltGraph')) return null;

  if (event.key === 'Escape' && context.inQuestionCard) {
    return { type: 'blur-card' };
  }

  const count = context.optionCount;
  if (count <= 0) return null;

  const digit = digitKeyFromEvent({ key: event.key || '', code: event.code || '' });

  // 既有契约：Alt+1..9 / macOS Option+1..9 直接提交对应选项
  if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey && !context.inTypingTarget) {
    if (digit >= 1 && digit <= count) {
      return { type: 'submit-index', index: digit - 1 };
    }
    return null;
  }

  // 以下仅在无任何修饰键且焦点不在输入框/文本域时触发
  if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || context.inTypingTarget) {
    return null;
  }

  if (digit >= 1 && digit <= count) {
    return { type: 'select-index', index: digit - 1 };
  }

  const current = context.selectedIndex >= 0 && context.selectedIndex < count ? context.selectedIndex : 0;
  if (event.key === 'ArrowDown' || event.key === 'ArrowUp' || event.key === 'Home' || event.key === 'End') {
    if (!context.inQuestionCard && context.onInteractiveControl) return null;
    const next = event.key === 'Home'
      ? 0
      : event.key === 'End'
        ? count - 1
        : (current + (event.key === 'ArrowDown' ? 1 : -1) + count) % count;
    return { type: 'move-index', index: next };
  }

  if (event.key === 'Enter' && !context.onInteractiveControl && current >= 0 && current < count) {
    return { type: 'confirm-selected', index: current };
  }

  return null;
}

const BROWSER_ACTIONS: Record<string, string> = {
  navigate: '打开',
  new_tab: '新建标签',
  tabs: '查看标签',
  switch_tab: '切换标签',
  close_tab: '关闭标签',
  handoff: '请求接管',
  click: '点击',
  dblclick: '双击',
  right_click: '右键',
  type: '输入',
  fill: '填写',
  press: '按键',
  hover: '悬停',
  select: '选择',
  check: '勾选',
  uncheck: '取消勾选',
  scroll: '滚动',
  drag: '拖拽',
  dialog: '弹窗处理',
  batch: '批量操作',
  screenshot: '截图',
  record: '操作录像',
  inspect: '检查布局',
  resize: '调整视口',
  observe: '视觉观察',
  snapshot: '快照',
  wait: '等待',
  upload: '上传',
  download: '下载',
  evaluate: '脚本',
  console: '控制台',
  network: '网络请求',
  text: '读正文',
  links: '读链接',
  back: '后退',
  forward: '前进',
  reload: '刷新',
  close: '关闭',
  content: '读内容'
};

function toolLabel(name: string) {
  return TOOL_LABELS[name] || name || '操作';
}

function shortId(value: string) {
  const text = String(value || '').trim();
  if (!text) return '';
  return text.length <= 12 ? text : `${text.slice(0, 8)}…`;
}

function toolArgsText(name: string, args: unknown) {
  const obj = args && typeof args === 'object' && !Array.isArray(args) ? (args as Record<string, unknown>) : null;
  const raw = obj
    ? (() => {
        for (const key of ['command', 'path', 'source', 'file', 'pattern', 'query', 'url', 'question', 'task']) {
          if (obj[key] != null && String(obj[key]).trim()) return String(obj[key]).trim();
        }
        try { return JSON.stringify(obj); } catch { return ''; }
      })()
    : String(args || '').trim();
  if (!raw) return '';
  const field = (key: string) => {
    if (obj && obj[key] != null) return String(obj[key]).trim();
    const match = raw.match(new RegExp(`(?:^|[{,\\s])${key}=([^,}\\s]+)`));
    return match ? match[1].trim().replace(/^["']|["']$/g, '') : '';
  };
  const valueField = (key: string) => (obj && obj[key] != null ? String(obj[key]).trim() : extractSimpleArg(raw, key));
  if (name === 'run_command' || name === 'bash' || name === 'shell') return valueField('command') || raw;
  if (name === 'command_status') {
    const id = shortId(field('taskId'));
    const wait = field('waitSeconds');
    if (id && wait) return `${id} · 最多等 ${wait} 秒`;
    if (id) return id;
    return '查询后台命令';
  }
  if (name === 'command_logs') {
    const id = shortId(field('taskId'));
    return id ? `${id} · 增量日志` : '读取增量日志';
  }
  if (name === 'command_input') {
    const id = shortId(field('taskId'));
    return id ? `${id} · 写输入` : '写入标准输入';
  }
  if (name === 'stop_command') {
    const id = shortId(field('taskId'));
    return id ? `停止 ${id}` : '停止后台命令';
  }
  if (name === 'browser_agent') {
    const label = field('label');
    const targetUrl = field('url');
    const task = field('task') || raw;
    if (label && targetUrl) return `${label} · ${targetUrl.replace(/^https?:\/\//, '')}`;
    return label || task.replace(/^\{|\}$/g, '');
  }
  if (name === 'browser') {
    const action = field('action') || raw.split(/[\s,]/)[0] || '';
    const label = BROWSER_ACTIONS[action] || action;
    const url = field('url');
    if ((action === 'navigate' || label === '打开') && url) {
      return `${label} ${url.replace(/^https?:\/\//, '')}`;
    }
    const target = field('ref') || field('selector') || field('text') || '';
    if (label && target) return `${label} ${target.length > 28 ? `${target.slice(0, 28)}…` : target}`;
    // summary 常常就是 action 名（click / inspect），直接译成中文
    if (BROWSER_ACTIONS[raw]) return BROWSER_ACTIONS[raw];
    return label || raw.replace(/^\{|\}$/g, '');
  }
  if (name === 'web_search') {
    const query = valueField('query') || raw;
    const site = field('site');
    const category = field('category');
    const timeRange = field('time_range');
    const categoryLabel: Record<string, string> = { news: '新闻', it: '技术', science: '学术' };
    const rangeLabel: Record<string, string> = { day: '近 1 天', week: '近 1 周', month: '近 1 月', year: '近 1 年' };
    const tags = [
      site ? `site:${site}` : '',
      categoryLabel[category] || '',
      rangeLabel[timeRange] || ''
    ].filter(Boolean);
    return tags.length ? `${query} · ${tags.join(' · ')}` : query;
  }
  if (name === 'web_fetch') return (valueField('url') || raw).replace(/^https?:\/\//, '');
  if (name === 'read_file' || name === 'edit_file' || name === 'write_file' || name === 'create_file' || name === 'list_dir'
    || name === 'search_text' || name === 'rg_search' || name === 'grep' || name === 'ripgrep' || name === 'glob_files' || name === 'find_files') {
    return valueField('path') || valueField('pattern') || valueField('query') || raw;
  }
  return raw.replace(/^\{|\}$/g, '');
}

/** 1 毫秒这种完成时间不占一行；再长的收成 61ms 或 1.2s。 */
function formatLatency(meta: string) {
  const match = String(meta || '').trim().match(/^(\d+(?:\.\d+)?)\s*ms$/i);
  if (!match) return meta;
  const ms = Number(match[1]);
  if (!Number.isFinite(ms) || ms < 10) return '';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  const seconds = ms / 1000;
  return `${seconds.toFixed(seconds < 10 ? 1 : 0)}s`;
}

/**
 * 运行条：这一轮每一步操作画成一格，按发生顺序排开。
 * 灰=完成，红=失败，琥珀=等待审批，天蓝（脉动）=正在执行，一眼看出跑到哪、哪步出过错。
 */
const TOOL_STATUS_TITLES: Record<string, string> = {
  run: '运行中', ok: '已完成', error: '失败', wait: '等待批准',
  interrupted: '已中断：这一轮结束时没有收到结果'
};


/** 工具类型 → 单字符图标，让一屏内能快速扫出「读 / 写 / 命令」。 */
const TOOL_ICONS: Record<string, string> = {
  read_file: 'R',
  list_dir: 'D',
  search_text: 'S',
  rg_search: 'S',
  grep: 'S',
  ripgrep: 'S',
  edit_file: 'E',
  write_file: 'E',
  create_file: '+',
  glob_files: 'G',
  find_files: 'G',
  apply_patch: 'P',
  run_command: '$',
  bash: '$',
  shell: '$',
  command_status: '?',
  command_logs: 'L',
  command_input: 'I',
  stop_command: 'X',
  browser: 'B',
  mcp_tools: 'M',
  mcp_call: 'M'
};

export type ToolIconKind =
  | 'java' | 'markdown' | 'typescript' | 'javascript' | 'style' | 'json'
  | 'markup' | 'python' | 'shell' | 'code' | 'file'
  | 'terminal' | 'search' | 'folder' | 'browser' | 'plan' | 'agent' | 'tool';

export interface ToolDiff {
  added: number;
  removed: number;
}

export interface ToolDisplay {
  kind: ToolIconKind;
  primary: string;
  fullTarget: string;
  lineRange: string;
  startLine?: number;
  diff: ToolDiff | null;
  exitCode: number | null;
  filePath: string;
}

const FILE_TOOLS = new Set([
  'read_file', 'edit_file', 'write_file', 'create_file', 'code_symbol', 'code_diagnostics'
]);

const EXT_KINDS: Record<string, ToolIconKind> = {
  java: 'java', kt: 'java', kts: 'java', gradle: 'java',
  md: 'markdown', mdx: 'markdown', markdown: 'markdown',
  ts: 'typescript', tsx: 'typescript', mts: 'typescript', cts: 'typescript',
  js: 'javascript', jsx: 'javascript', mjs: 'javascript', cjs: 'javascript',
  css: 'style', scss: 'style', sass: 'style', less: 'style',
  json: 'json', jsonc: 'json', yaml: 'json', yml: 'json', toml: 'json', xml: 'json', properties: 'json',
  html: 'markup', htm: 'markup', svg: 'markup', vue: 'markup', svelte: 'markup',
  py: 'python', pyi: 'python',
  sh: 'shell', bash: 'shell', zsh: 'shell', ps1: 'shell', bat: 'shell', cmd: 'shell',
  go: 'code', rs: 'code', c: 'code', cc: 'code', cpp: 'code', h: 'code', hpp: 'code',
  cs: 'code', rb: 'code', php: 'code', swift: 'code', sql: 'code', graphql: 'code'
};

/** 把秒数收成易扫读的时长：「45s」「2m 15s」「1h 05m」。 */
export function formatProcessDuration(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) return '0s';
  const whole = Math.floor(seconds);
  if (whole < 60) return `${whole}s`;
  const hours = Math.floor(whole / 3600);
  const minutes = Math.floor((whole % 3600) / 60);
  const secs = whole % 60;
  if (hours > 0) return `${hours}h ${String(minutes).padStart(2, '0')}m`;
  return `${minutes}m ${String(secs).padStart(2, '0')}s`;
}

/** 计算一组工具从最早开始到最晚结束（或当前时刻）的总秒数。 */
export function computeToolSpanSeconds(
  tools: readonly { startedAt?: number; finishedAt?: number }[],
  live: boolean,
  now = Date.now()
): number | null {
  let start = Infinity;
  let end = -Infinity;
  for (const tool of tools) {
    if (tool.startedAt != null && Number.isFinite(tool.startedAt)) start = Math.min(start, tool.startedAt);
    if (tool.finishedAt != null && Number.isFinite(tool.finishedAt)) end = Math.max(end, tool.finishedAt);
  }
  if (!Number.isFinite(start)) return null;
  const finish = live ? now : end;
  if (!Number.isFinite(finish)) return null;
  return Math.max(0, Math.floor((finish - start) / 1000));
}

/** 跨平台拆分文件路径（同时支持 POSIX `/` 与 Windows `\`），识别文件名与图标类别。 */
export function extractFileMeta(rawPath: string) {
  const cleaned = String(rawPath || '').trim().replace(/^["']|["']$/g, '').replace(/[\\/]+$/, '');
  const parts = cleaned.split(/[\\/]+/).filter(Boolean);
  const fileName = parts[parts.length - 1] || cleaned;
  const dirName = parts.length > 1 ? parts.slice(0, -1).join('/') : '';
  const dot = fileName.lastIndexOf('.');
  const ext = dot > 0 && dot < fileName.length - 1 ? fileName.slice(dot + 1).toLowerCase() : '';
  const kind: ToolIconKind = EXT_KINDS[ext] || 'file';
  return { cleaned, fileName, dirName, ext, kind };
}

function parseArgsField(raw: string, key: string): string {
  const match = raw.match(new RegExp(`(?:^|[{,\\s])${key}=([^,}\\s]+)`));
  return match ? match[1].trim().replace(/^["']|["']$/g, '') : '';
}

function parseLineRange(args: string, body: string): { lineRange: string; startLine?: number } {
  const startRaw = Number(parseArgsField(args, 'start_line'));
  const countRaw = Number(parseArgsField(args, 'line_count'));
  if (Number.isInteger(startRaw) && startRaw > 0) {
    if (Number.isInteger(countRaw) && countRaw > 0) {
      const end = startRaw + countRaw - 1;
      return { lineRange: end > startRaw ? `#L${startRaw}-${end}` : `#L${startRaw}`, startLine: startRaw };
    }
    return { lineRange: `#L${startRaw}`, startLine: startRaw };
  }
  const zhRange = body.match(/显示第\s*(\d+)\s*到第\s*(\d+)\s*行/)
    || body.match(/第\s*(\d+)\s*[–-]\s*(\d+)\s*行/)
    || body.match(/#?L(\d+)\s*[–-]\s*(\d+)/);
  if (zhRange) {
    const start = Number(zhRange[1]);
    const end = Number(zhRange[2]);
    if (Number.isFinite(start) && Number.isFinite(end) && start > 0) {
      return { lineRange: end > start ? `#L${start}-${end}` : `#L${start}`, startLine: start };
    }
  }
  const singleZh = body.match(/请求第\s*(\d+)\s*行/);
  if (singleZh) {
    const line = Number(singleZh[1]);
    if (Number.isFinite(line) && line > 0) return { lineRange: `#L${line}`, startLine: line };
  }
  return { lineRange: '' };
}

function parseToolDiff(name: string, body: string): ToolDiff | null {
  if (!body) return null;
  const editMatch = body.match(/[（(](\d+)\s*行\s*(?:→|->)\s*(\d+)\s*行[）)]/);
  if (editMatch) {
    return { removed: Number(editMatch[1]), added: Number(editMatch[2]) };
  }
  if (name === 'create_file') {
    const createMatch = body.match(/[（(](?:[^）)]*[，,])?\s*(\d+)\s*行[）)]/);
    if (createMatch) return { added: Number(createMatch[1]), removed: 0 };
  }
  const plusMinus = body.match(/\+(\d+)\s+-(\d+)/);
  if (plusMinus && (name === 'edit_file' || name === 'apply_patch' || name === 'create_file')) {
    return { added: Number(plusMinus[1]), removed: Number(plusMinus[2]) };
  }
  return null;
}

function parseExitCode(body: string): number | null {
  if (!body) return null;
  const match = body.match(/退出码[:：]\s*(-?\d+)/)
    || body.match(/exit(?:ed with)?\s+code\s+(-?\d+)/i)
    || body.match(/→\s*exit\s+(-?\d+)/i);
  if (!match) return null;
  const code = Number(match[1]);
  return Number.isFinite(code) && code !== 0 ? code : null;
}

function iconKindForTool(name: string): ToolIconKind {
  if (name === 'run_command' || name === 'bash' || name === 'shell'
    || name === 'command_status' || name === 'command_logs' || name === 'command_input' || name === 'stop_command') return 'terminal';
  if (name === 'search_text' || name === 'rg_search' || name === 'grep' || name === 'ripgrep'
    || name === 'glob_files' || name === 'find_files') return 'search';
  if (name === 'list_dir') return 'folder';
  if (name === 'browser' || name === 'browser_agent' || name === 'web_search' || name === 'web_fetch') return 'browser';
  if (name === 'update_plan' || name === 'promote_goal' || name === 'request_plan_approval') return 'plan';
  if (name === 'spawn_agent' || name === 'send_agent_message' || name === 'wait_agents' || name === 'close_agent' || name === 'dispatch_agents') return 'agent';
  return 'tool';
}

function extractSimpleArg(raw: string, key: string): string {
  const direct = new RegExp(`^${key}=(.+)$`).exec(raw);
  if (direct) return direct[1].trim().replace(/^["']|["']$/g, '');
  const braced = new RegExp(`(?:^|[{,]\\s*)${key}=([^,}]+)`).exec(raw);
  return braced ? braced[1].trim().replace(/^["']|["']$/g, '') : '';
}

/** 把工具原始参数与返回摘要整理成紧凑、易扫读的单行展示信息。 */
export function parseToolDisplay(tool: { name: string; args: string; body?: string; status?: string }): ToolDisplay {
  const rawArgs = String(tool.args || '').trim();
  const body = String(tool.body || '').trim();
  const fullTarget = toolArgsText(tool.name, rawArgs);

  // 提问的问题正文交给卡片展示，行头只留一句状态，否则同一句话会出现两遍还被截断。
  if (tool.name === 'ask_user') {
    const ask = parseAsk(rawArgs);
    return {
      kind: 'tool',
      primary: ask ? `等待你选择 ${ask.options.length} 项` : '等待回答',
      fullTarget: '',
      lineRange: '',
      diff: null,
      exitCode: null,
      filePath: ''
    };
  }

  if (FILE_TOOLS.has(tool.name)) {
    const simplePath = extractSimpleArg(rawArgs, 'path');
    const pathFromBody = !simplePath && !fullTarget
      ? (body.match(/(?:已修改|已创建|已提交到沙箱)\s+([^：:（(\s]+)/)?.[1] || '')
      : '';
    const rawPath = simplePath || fullTarget || pathFromBody;
    const meta = extractFileMeta(rawPath);
    const range = tool.name === 'read_file' || tool.name === 'code_symbol'
      ? parseLineRange(rawArgs, body)
      : { lineRange: '' };
    return {
      kind: rawPath ? meta.kind : 'file',
      primary: meta.fileName || fullTarget,
      fullTarget: meta.cleaned || fullTarget,
      lineRange: range.lineRange,
      startLine: range.startLine,
      diff: parseToolDiff(tool.name, body),
      exitCode: null,
      filePath: meta.cleaned
    };
  }

  let primary = fullTarget;
  if (tool.name === 'run_command' || tool.name === 'bash' || tool.name === 'shell') {
    primary = extractSimpleArg(rawArgs, 'command') || fullTarget;
  } else if (tool.name === 'search_text' || tool.name === 'rg_search' || tool.name === 'grep' || tool.name === 'ripgrep'
    || tool.name === 'glob_files' || tool.name === 'find_files') {
    primary = extractSimpleArg(rawArgs, 'pattern') || extractSimpleArg(rawArgs, 'query') || fullTarget;
  } else if (tool.name === 'list_dir') {
    primary = extractSimpleArg(rawArgs, 'path') || fullTarget || '.';
  }

  const kind = tool.name === 'apply_patch' ? 'code' : iconKindForTool(tool.name);
  const exitCode = kind === 'terminal' ? parseExitCode(body) : null;
  return {
    kind,
    primary,
    fullTarget: primary || fullTarget,
    lineRange: '',
    diff: tool.name === 'apply_patch' ? parseToolDiff(tool.name, body) : null,
    exitCode,
    filePath: ''
  };
}

/** 收起态运行中摘要：提取最近一条执行中工具的短文案。 */
export function summarizeActiveTool(tools: readonly { name: string; args: string; status: string; body?: string }[]): string {
  for (let i = tools.length - 1; i >= 0; i -= 1) {
    const item = tools[i];
    if (item.status !== 'run') continue;
    const display = parseToolDisplay(item);
    const parts = [toolLabel(item.name), display.primary].filter(Boolean);
    return parts.join(' ');
  }
  return '';
}


export { eventTimestamp, toolLabel, toolArgsText, formatLatency, TOOL_STATUS_TITLES, TOOL_ICONS };
