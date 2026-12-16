import { safeLocalStorage } from './safe-storage.js';

export type WorkbenchLayout = 'coding' | 'knowledge';

export const WORKBENCH_LAYOUT_STORAGE_KEY = 'pilot.workbench.layout';
export const WORKBENCH_LAYOUT_EVENT = 'pilot:workbench-layout-change';

export function readWorkbenchLayout(): WorkbenchLayout {
  return safeLocalStorage().getItem(WORKBENCH_LAYOUT_STORAGE_KEY) === 'knowledge' ? 'knowledge' : 'coding';
}

export function writeWorkbenchLayout(layout: WorkbenchLayout): void {
  safeLocalStorage().trySetItem(WORKBENCH_LAYOUT_STORAGE_KEY, layout);
  if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function' && typeof CustomEvent === 'function') {
    window.dispatchEvent(new CustomEvent(WORKBENCH_LAYOUT_EVENT, { detail: { layout } }));
  }
}

export interface SettingsControlItem {
  readonly id: string;
  readonly sectionId: string;
  readonly sectionLabel: string;
  readonly label: string;
  readonly description: string;
  readonly keywords: readonly string[];
  readonly matchText: string;
  readonly selector?: string;
}

type RawControlEntry = readonly [
  id: string,
  sectionId: string,
  sectionLabel: string,
  label: string,
  description: string,
  keywords: readonly string[],
  matchText: string,
  selector?: string
];

const RAW_CONTROLS: readonly RawControlEntry[] = [
  // 模型 (model)
  ['model-name', 'model', '模型', '模型名称', '配置当前主聊天模型，支持快捷云端模板与本机探测填入', ['model', '主模型', '聊天模型', 'GPT', 'Claude', 'DeepSeek', 'Gemini', 'Qwen'], '模型名称', '#settings-model-name'],
  ['model-endpoint', 'model', '模型', 'API 端点', '设置 OpenAI / Anthropic / Gemini 兼容服务地址或本机 Ollama 端点', ['endpoint', 'base url', '地址', '网关', '中转', 'Ollama', 'LM Studio', 'vLLM', 'llama.cpp'], 'API 端点', '#settings-model-endpoint'],
  ['model-api-key', 'model', '模型', 'API Key 与清除密钥', '安全保存或清除模型服务端点鉴权密钥（本机免密钥可留空）', ['key', '密钥', 'token', '鉴权', '免密钥', '清除 Key'], 'API Key', '#settings-model-key'],
  ['model-dual', 'model', '模型', '规划模型与执行模型（双模拆分）', '分别指定强推理规划模型、轻快执行模型与浏览器子代理模型', ['双模型', '拆模', 'planning', 'execution', '强推理', '轻快执行', '子代理模型', '浏览器子代理模型'], '规划模型', '#settings-model-planning'],
  ['model-capacity', 'model', '模型', '上下文窗口与最大输出', '调整模型上下文 Token 上限与单次最大输出 Token 数', ['context', 'maxOutputTokens', '上下文', '窗口', '输出上限'], '上下文窗口', '#settings-model-context'],
  ['model-profiles', 'model', '模型', '模型预设与故障转移备用', '将常用云端/本机配置存为预设，一键切换或设为自动故障转移备用', ['profile', '预设', '切换', '备用', 'fallback', '故障转移', '扫描本机模型'], '模型预设', '#settings-model-profiles'],
  ['model-voice', 'model', '模型', '语音输入（Whisper / 浏览器识别）', '切换浏览器免密钥识别、本机 whisper.cpp / faster-whisper 或云端转写接口', ['voice', 'whisper', 'faster-whisper', '语音', '转写', '麦克风', 'Web Speech'], '语音输入', '.voice-settings'],
  ['model-reasoning', 'model', '模型', '思考模式与推理强度', '调整原生思考模式与推理强度（low / medium / high / max / xhigh）', ['reasoning', 'effort', 'thinking', '思考', '推理强度', 'adaptive', 'xhigh', 'max'], '推理强度'],
  ['model-pricing', 'model', '模型', '请求时限、计价与缓存策略', '配置请求总时限、无数据超时、百万 Token 单价、显式缓存与压缩选项', ['timeout', 'pricing', 'cache', '计价', '单价', '币种', '缓存策略', '超时', '压缩'], '请求时限、计价与缓存', '.request-runtime-settings'],

  // 外观 (appearance)
  ['appearance-theme', 'appearance', '外观', '主题模式（浅色 / 深色 / 跟随系统）', '切换工作区浅色、深色主题或跟随系统自动切换', ['theme', 'dark', 'light', '浅色', '深色', '暗黑', '跟随系统'], '主题', '#theme-options'],
  ['appearance-accent', 'appearance', '外观', '强调色', '调整工作区内高亮按钮与焦点提示色（天蓝 / 靛蓝 / 紫罗兰等）', ['accent', '强调色', '颜色', '天蓝', '靛蓝', '紫罗兰', '松绿', '暖橙', '玫红'], '强调色', '#accent-options'],
  ['appearance-background', 'appearance', '外观', '工作区背景图（内置壁纸 / 本地上传）', '选择内置精选壁纸或上传自定义图片，调节显示范围、可见度、模糊度并推荐强调色', ['background', 'wallpaper', '背景', '壁纸', '背景图', '上传图片', '模糊', '透明度', '推荐强调色'], '工作区背景图', '#settings-background'],
  ['appearance-layout', 'appearance', '外观', '工作台布局（编码 / 知识工作布局）', '在完整编码工作台与知识工作布局（隐藏 Git/IDE/命令，专注对话文档与产物）间切换', ['layout', 'workbench', '知识工作布局', '编码工作台', '隐藏 Git', '隐藏 IDE', '专注文档', '布局'], '工作台布局', '#settings-workbench-layout'],
  ['appearance-turn-stats', 'appearance', '外观', '每轮用量显示', '控制每轮对话下方耗时与缓存命中条的简洁/始终高亮模式', ['耗时', '缓存条', '简洁', '始终高亮', 'stats'], '每轮用量显示', '#turn-stats-options'],
  ['appearance-checks', 'appearance', '外观', '检查记录卡', '控制结果下方的检查记录折叠条显示或隐藏', ['checks', '退出码', '折叠条', '核对命令'], '检查记录卡', '#checks-summary-options'],
  ['appearance-pet', 'appearance', '外观', '桌面伙伴（Doro）', '开启或关闭右下角随任务状态变化的交互桌宠，配置尺寸、主动冒泡与归位', ['pet', 'doro', '桌宠', '伙伴', '冒泡', '尺寸', '归位'], '桌面伙伴（Doro）', '#pet-companion-options'],
  ['appearance-hypotheses', 'appearance', '外观', '假设账本条', '开启或关闭输入区上方的假设状态跟踪条（默认关闭）', ['hypothesis', '假设', '账本', '调试'], '假设账本条', '#hypotheses-options'],
  ['appearance-next-step', 'appearance', '外观', '空输入框下一步建议', '回复结束后在空输入框提供按 Tab 采纳的灰色提示；通用与本机模型自动关闭', ['suggestion', '下一步', '灰字', 'tab', '补全'], '空输入框下一步建议', '#next-step-suggestion-options'],

  // 搜索 (search)
  ['search-providers', 'search', '搜索', '联网搜索提供商', '选择自动路由、博查、Tavily、Brave、Serper、Exa 或公开只读知识源', ['provider', '博查', 'Bocha', 'Tavily', 'Brave', 'Serper', 'Exa', '联网搜索'], '搜索提供商', '#web-search-providers'],
  ['search-searxng', 'search', '搜索', '本机 SearXNG 地址与运行状态', '配置自建/本机 SearXNG 地址，查看运行状态并一键同步重启', ['searxng', '本机搜索', '免密钥', '重启', '端口'], 'SearXNG 地址', '#web-search-searxng-endpoint'],
  ['search-fallback', 'search', '搜索', '出网代理与自动回退兜底', '配置 HTTP/SOCKS5 代理、自动回退链路及优先使用 Pilot 自配置搜索', ['proxy', '代理', 'fallback', '回退', 'SOCKS5', '强制自配'], '自动回退兜底', '#web-search-fallback'],
  ['search-test', 'search', '搜索', '实时搜索测试', '使用当前表单配置发起只读测试查询，验证密钥与代理连通性', ['测试搜索', '验证密钥', '连通性'], '实时搜索测试', '#web-search-test-query'],

  // 提醒 (alerts)
  ['alerts-send-key', 'alerts', '提醒', '消息发送快捷键', '切换 Enter 直接发送或 Ctrl/Cmd+Enter 发送', ['Enter', '发送键', '换行', 'Ctrl+Enter', 'Cmd+Enter'], '消息发送快捷键', '#alert-send-key'],
  ['alerts-dnd', 'alerts', '提醒', '勿扰模式', '开会或录屏期间一键静音 30 分钟、2 小时或一直勿扰', ['dnd', '静音', '免打扰', '暂停提示', '开会'], '勿扰模式'],
  ['alerts-sound', 'alerts', '提醒', '任务提示音与音量', '开关完成/授权/提问/失败提示音，调节轻柔/标准/清脆音量并试听', ['sound', 'audio', '提示音', '响铃', '音量', '试听', '后台播放'], '提示音量', '#alert-sound-volume'],
  ['alerts-floating', 'alerts', '提醒', '独立悬浮提醒、托盘与防休眠', '管理桌面端独立悬浮窗、任务栏徽标、最小化到托盘、防休眠与全局热键', ['floating', '悬浮窗', '托盘', '任务栏', 'Dock', '休眠', '全局呼出快捷键'], '独立悬浮提醒'],
  ['alerts-webhook', 'alerts', '提醒', '系统通知与收件箱 Webhook 投递', '开启后台原生通知、测试推送，或配置飞书/钉钉/自定义 Webhook', ['notification', '通知', 'webhook', '飞书', '钉钉', '收件箱'], '收件箱与 Webhook 投递'],

  // 权限与模式 (permission)
  ['permission-presets', 'permission', '权限与模式', '一键工作模式组合', '快速切换内置权限与门禁组合预设（平衡 / 全自动 / 严格审阅）', ['preset', '组合', '工作模式', '全自动', '安全审阅'], '一键工作模式组合', '#permission-workflow-presets'],
  ['permission-mode', 'permission', '权限与模式', '权限模式（只读 / 询问 / 自动编辑 / 完全放行）', '按需微调单步审批与写入权限档位', ['READ_ONLY', 'ASK', 'AUTO_EDIT', 'AUTO', '放行', '审批', '权限档位'], '权限模式', '#permission-options'],
  ['permission-rules', 'permission', '权限与模式', '命令与路径规则（拒绝 / 询问 / 放行）', '逐行配置细粒度拒绝、每次询问与放行规则', ['allow', 'deny', 'ask', '白名单', '黑名单', 'settings.json', '规则'], '命令与路径规则', '.permission-rules'],
  ['permission-plan-approval', 'permission', '权限与模式', '编码前计划审批', '控制编码前是否强制弹窗审批方案（默认关闭智能直行，/plan 与显式要求先给方案时仍先审批）', ['plan', 'approval', '方案', '计划审批', '先给方案', '智能直行', '审批'], '编码前计划审批', '#plan-approval-options'],
  ['permission-completion', 'permission', '权限与模式', '严格收尾门禁', '控制代码改动完成后是否强制要求测试与检查通过再交付', ['completion', '门禁', '校验', '收尾', '测试通过'], '严格收尾门禁', '#completion-gate-options'],
  ['permission-sandbox', 'permission', '权限与模式', 'OS 级命令沙箱隔离', '开启 macOS Seatbelt / Linux bubblewrap / Windows 受限令牌沙箱', ['sandbox', 'Seatbelt', 'bubblewrap', '受限令牌', '隔离'], '命令沙箱', '#sandbox-options'],

  // 自治与看门狗 (autonomy)
  ['autonomy-auto-resume', 'autonomy', '自治与看门狗', '重启后自动续跑 Goal 任务', '控制进程重启后是否自动恢复中断的 Goal 任务（受 3 次/快速崩溃熔断保护）', ['autoResumeGoals', 'Goal', '续跑', '熔断', '无人值守', '重启'], '重启后自动续跑 Goal 任务', '#autonomy-auto-resume-goals'],
  ['autonomy-watchdog', 'autonomy', '自治与看门狗', '看门狗定时巡检与主会话唤醒', '启停看门狗后台定时巡检及子会话完成/异常时自动唤醒主会话', ['watchdog', '看门狗', 'watchdogEnabled', 'autoWakeMaster', '自动唤醒', '巡检'], '看门狗定时巡检', '#autonomy-watchdog-enabled'],
  ['autonomy-thresholds', 'autonomy', '自治与看门狗', '巡检周期与停滞超时参数', '配置看门狗巡检周期（5–300 秒）与委派任务停滞超时（30–3600 秒）', ['watchdogIntervalMs', 'stallTimeoutSeconds', '巡检周期', '停滞超时'], '巡检与停滞超时参数', '#autonomy-watchdog-interval'],

  // 技能 (skills)
  ['skills-manage', 'skills', '技能', '常驻技能与内置技能库', '搜索、预览 SKILL.md，设置内置技能常驻/按需或启停个人技能', ['skill', '斜杠命令', '常驻', '按需', '启用', '禁用', 'SKILL.md'], '技能管理', '#skills-search'],
  ['skills-install', 'skills', '技能', '安装与卸载外部技能', '从 Git 仓库或本机目录安装外部技能到项目级或用户级目录', ['install', 'git', '本地路径', '卸载技能'], '安装技能', '#skills-install-open'],

  // MCP (mcp)
  ['mcp-servers', 'mcp', 'MCP', 'MCP 服务器列表与添加', '添加、编辑、导入 stdio / HTTP MCP 服务器，支持 Playwright / SQLite 免 Key 模板', ['mcp', 'stdio', 'HTTP', 'JSON', 'Playwright', 'SQLite', '外部工具', '.mcp.json'], 'MCP 服务器', '#mcp-heading'],
  ['mcp-trust', 'mcp', 'MCP', 'MCP 连接测试与信任管理', '测试连接探测工具清单，按工作区记住或撤销服务器信任状态', ['trust', '信任', '撤销信任', '测试连接', '探测工具'], 'MCP 服务器', '#settings-mcp-list'],

  // 浏览器 (browser)
  ['browser-engine', 'browser', '浏览器', '浏览器引擎模式（内置 Stealth / CDP / Ego）', '免重启在内置 Chromium、本机 Chrome (CDP) 与 Ego Lite 桥接间热切换', ['browser', 'Chromium', 'Stealth', 'Ego Lite', '内置浏览器', '热切换'], '当前浏览器运行状态', '#browser-engine-mode'],
  ['browser-profile', 'browser', '浏览器', '持久化浏览器档案（跨会话保留登录态）', '控制内置 Chromium 是否跨会话保留 Cookie 与站点登录态', ['cookie', '登录态', 'profile', '跨会话'], '持久化浏览器档案', '#browser-persistent-profile'],
  ['browser-cdp', 'browser', '浏览器', '本机 Chrome (CDP) 端点与端口扫描', '扫描本机调试端口、一键启动带调试端口 Chrome 并配置回环 CDP 端点', ['Chrome', 'CDP', '9222', '调试端口', '接管', '一键启动', '放行域名'], '本机 Chrome (CDP) 端点配置', '#browser-cdp-endpoint'],

  // 记忆 (memory)
  ['memory-overview', 'memory', '记忆', '外置记忆概览与新增记忆', '查看项目与全局记忆存储位置并手动新增协作偏好或项目规范', ['memory', '新增记忆', '协作偏好', '项目规范', '个人习惯'], '外置记忆概览'],
  ['memory-drafts', 'memory', '记忆', '待审候选记忆区', '审阅对话中自动沉淀的候选条目，决定采纳到项目/全局或丢弃', ['draft', '候选', '审阅', '采纳', '丢弃'], '待审候选区'],
  ['memory-lists', 'memory', '记忆', '当前项目记忆与个人全局记忆', '编辑或删除已生效的项目级与用户级长期记忆', ['project memory', 'global memory', '全局记忆', '项目记忆', 'worktree'], '当前项目记忆'],

  // 子代理 (agents)
  ['agents-profiles', 'agents', '子代理', '可用子代理角色与覆写', '查看内置、项目级与用户级子代理工具边界，创建用户级覆写', ['subagent', '子代理', '角色', '覆写', '内置角色', '工具边界'], '可用子代理角色', '#settings-agent-profiles-list'],
  ['agents-create', 'agents', '子代理', '新建用户级子代理角色', '自定义专属子代理角色卡（名称、说明信息与提示词）', ['新建角色', '自定义子代理', 'Markdown', '提示词'], '新建用户级角色', '#agent-profile-create'],

  // 用量 (usage)
  ['usage-range', 'usage', '用量', 'Token 与费用统计范围（7 / 14 / 30 天）', '汇总模型请求次数、输入输出 Token、缓存命中率与多币种费用估算', ['token', 'cost', '费用', '成本', '缓存命中', '7 天', '14 天', '30 天'], '用量范围', '#usage-range'],
  ['usage-budget', 'usage', '用量', '费用预算上限（单轮与每日封顶）', '设置单轮运行与单日累计美元上限，填 0 表示不限制', ['budget', 'cap', '预算', '上限', '额度', '限额', 'runCostCapUsd', 'dailyCostCapUsd'], '费用预算上限', '#usage-budget-section'],
  ['usage-daily', 'usage', '用量', '每日 Token 趋势与高消耗对话', '查看按天分布的 Token 柱状图、明细表及用量最多的会话排行', ['趋势', '明细', '用量最多的对话'], '每日 Token', '#usage-daily'],

  // 诊断 (diagnostics)
  ['diagnostics-export', 'diagnostics', '诊断', '导出脱敏诊断包', '自动剔除密钥与令牌后打包版本环境、恢复状态与脱敏事件供排障', ['脱敏', '排障', '日志', '导出', '反馈'], '脱敏诊断包', '#export-diagnostics-btn'],
  ['diagnostics-backup', 'diagnostics', '诊断', '存储、数据库备份与校验', '查看数据目录、SQLite 体积与快照配额，立即备份或校验最近备份', ['backup', '备份', '校验备份', '数据目录', '数据库', '快照配额'], '存储与备份'],
  ['diagnostics-retention', 'diagnostics', '诊断', '保留策略与清理过期数据', '按保留策略清理过期事件、快照、调用记录与旧备份', ['retention', '清理', '过期数据', '回收'], '数据清理'],
  ['diagnostics-recovery', 'diagnostics', '诊断', '运行指标与启动恢复快照', '核对运行轮数、平均耗时与进程重启后的自动恢复记录', ['recovery', '恢复', '指标', '健康检查', '重启'], '恢复快照'],

  // 关于 (about)
  ['about-env', 'about', '关于', '本地工作区、连接与开源仓库', '查看当前工作区路径、服务连接状态、生效权限档位及 GitHub 开源仓库入口', ['about', '环境', '工作区', '连接状态', 'github', '开源', '仓库'], 'Pilot 本地编码工作区', '#settings-about'],
  ['about-shortcuts', 'about', '关于', '常用快捷键速查', '查看新任务、命令面板、侧栏、审阅面板与分析/执行切换热键', ['shortcut', '快捷键', '命令面板', 'Shift+Tab', '热键'], '常用快捷键', '.shortcut-list']
];

export const SETTINGS_CONTROL_INDEX: readonly SettingsControlItem[] = RAW_CONTROLS.map(
  ([id, sectionId, sectionLabel, label, description, keywords, matchText, selector]) => ({
    id,
    sectionId,
    sectionLabel,
    label,
    description,
    keywords,
    matchText,
    ...(selector ? { selector } : null)
  })
);

function scoreControl(item: SettingsControlItem, tokens: readonly string[]): number {
  const label = item.label.toLowerCase();
  const desc = item.description.toLowerCase();
  const section = `${item.sectionLabel} ${item.sectionId}`.toLowerCase();
  const match = item.matchText.toLowerCase();
  const keywords = item.keywords.map(k => k.toLowerCase());
  let score = 0;
  for (const token of tokens) {
    let tokenScore = 0;
    if (label === token) tokenScore = 100;
    else if (label.startsWith(token)) tokenScore = 80;
    else if (label.includes(token)) tokenScore = 60;
    else if (keywords.some(k => k === token)) tokenScore = 55;
    else if (keywords.some(k => k.includes(token))) tokenScore = 40;
    else if (match.includes(token)) tokenScore = 35;
    else if (desc.includes(token)) tokenScore = 20;
    else if (section.includes(token)) tokenScore = 15;
    if (tokenScore === 0) return 0;
    score += tokenScore;
  }
  return score;
}

export function searchSettingsControls(query: string, limit = 12): SettingsControlItem[] {
  const tokens = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
  if (!tokens.length) return [];
  const scored: Array<{ item: SettingsControlItem; score: number }> = [];
  for (const item of SETTINGS_CONTROL_INDEX) {
    const score = scoreControl(item, tokens);
    if (score > 0) scored.push({ item, score });
  }
  scored.sort((a, b) => b.score - a.score);
  return scored.slice(0, Math.max(1, limit)).map(entry => entry.item);
}

let activeHighlightTimer: ReturnType<typeof setTimeout> | null = null;
let activeHighlightElement: HTMLElement | null = null;

function clearActiveHighlight(): void {
  if (activeHighlightTimer !== null) {
    clearTimeout(activeHighlightTimer);
    activeHighlightTimer = null;
  }
  activeHighlightElement?.classList.remove('settings-search-hit');
  activeHighlightElement = null;
}

function locateControlElement(body: HTMLElement, item: SettingsControlItem): HTMLElement | null {
  if (item.selector) {
    const bySelector = body.querySelector<HTMLElement>(item.selector);
    if (bySelector) return bySelector;
  }
  const needle = item.matchText.trim().toLowerCase();
  if (!needle) return null;
  const candidates = body.querySelectorAll<HTMLElement>('h3, h4, summary, label, strong, dt, [aria-label]');
  for (const node of candidates) {
    const text = (node.textContent || node.getAttribute('aria-label') || '').trim().toLowerCase();
    if (text.includes(needle)) return node;
  }
  return null;
}

function resolveHighlightContainer(node: HTMLElement): HTMLElement {
  const row = node.closest<HTMLElement>('.settings-row, .settings-danger-zone, .browser-settings-profile-card');
  if (row) return row;
  if (node.matches('section.settings-group, details')) return node;
  const field = node.closest<HTMLElement>('.settings-field-wide, .settings-native-field, .astryx-text-input');
  if (field) return field;
  return node.closest<HTMLElement>('.settings-group') ?? node;
}

function revealClosedDetails(node: HTMLElement): void {
  let cursor: HTMLElement | null = node;
  while (cursor) {
    if (cursor.tagName === 'DETAILS' && !(cursor as HTMLDetailsElement).open) {
      (cursor as HTMLDetailsElement).open = true;
    }
    cursor = cursor.parentElement;
  }
}

export function highlightSettingControl(item: SettingsControlItem): () => void {
  if (typeof document === 'undefined') return () => {};
  let cancelled = false;
  let retryTimer: ReturnType<typeof setTimeout> | null = null;

  const tryHighlight = (): boolean => {
    if (cancelled) return true;
    const body = document.querySelector<HTMLElement>('.settings-body');
    if (!body) return false;
    const found = locateControlElement(body, item);
    if (!found) return false;
    revealClosedDetails(found);
    const target = resolveHighlightContainer(found);
    clearActiveHighlight();
    target.scrollIntoView?.({ behavior: 'smooth', block: 'center' });
    target.classList.add('settings-search-hit');
    activeHighlightElement = target;
    activeHighlightTimer = setTimeout(() => {
      target.classList.remove('settings-search-hit');
      if (activeHighlightElement === target) activeHighlightElement = null;
      activeHighlightTimer = null;
    }, 1800);
    return true;
  };

  const frame = requestAnimationFrame(() => {
    if (!tryHighlight() && !cancelled) {
      retryTimer = setTimeout(() => { void tryHighlight(); }, 60);
    }
  });

  return () => {
    cancelled = true;
    cancelAnimationFrame(frame);
    if (retryTimer !== null) clearTimeout(retryTimer);
  };
}
