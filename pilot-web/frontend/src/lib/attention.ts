/**
 * 标签页上的「注意力信号」：运行中、需要你处理、完成、失败。
 * 切到别的窗口干活时，只看标签页标题和图标就知道该不该回来。
 */
const PREFIX: Record<string, string> = { idle: '', running: '● ', attention: '! ', done: '✓ ', error: '✕ ' };
const BADGE: Record<string, string> = { running: '#4fa3ea', attention: '#f2b544', done: '#3ecf8e', error: '#ff6f6f' };

export function tabTitle(base: unknown, kind: string) {
  const name = String(base || 'Pilot').trim() || 'Pilot';
  return (PREFIX[kind] ?? '') + name;
}

export function tabTitleWithCount(base: unknown, kind: string, urgentCount = 0) {
  const name = String(base || 'Pilot').trim() || 'Pilot';
  if (urgentCount > 0) {
    return `! ${urgentCount > 1 ? `(${urgentCount}) ` : ''}${name}`;
  }
  return tabTitle(name, kind);
}

/** Pilot 的 P 字标图标；有状态时右下角加一枚状态色圆点。 */
export function faviconHref(kind: string) {
  const badge = BADGE[kind]
    ? `%3Ccircle cx='25' cy='25' r='6.5' fill='${encodeURIComponent(BADGE[kind])}' stroke='%230B1220' stroke-width='2'/%3E`
    : '';
  return "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'%3E"
    + "%3Cdefs%3E%3ClinearGradient id='g' x1='4' y1='2' x2='28' y2='30' gradientUnits='userSpaceOnUse'%3E"
    + "%3Cstop offset='0' stop-color='%234F8CFF'/%3E%3Cstop offset='.55' stop-color='%233B5BFF'/%3E%3Cstop offset='1' stop-color='%236E3BFF'/%3E"
    + "%3C/linearGradient%3E%3C/defs%3E"
    + "%3Crect width='32' height='32' rx='8.5' fill='url(%23g)'/%3E"
    + "%3Cg transform='translate(-2.108 -2.808) scale(0.034)'%3E%3Cpath d='M370 232H457A235 180 0 0 1 482 591Q457 594 457 616V738A54 54 0 0 1 403 792H386A54 54 0 0 1 332 738V270A38 38 0 0 1 370 232ZM457 322A155 90 0 0 1 457 502Z' fill='%23FFFFFF' fill-rule='evenodd'/%3E%3C/g%3E"
    + badge
    + '%3C/svg%3E';
}

/** 只有页面在后台、用户开了通知、浏览器也授权了、且事件值得打扰时才弹系统通知。 */
export function shouldNotify({ kind, hidden, enabled, permission }: { kind: string; hidden: boolean; enabled: boolean; permission: string }) {
  return Boolean(hidden && enabled && permission === 'granted'
    && (kind === 'attention' || kind === 'done' || kind === 'error'));
}

export function isWindowBackgrounded(
  doc: { hidden?: boolean; hasFocus?: () => boolean } | undefined = globalThis.document,
  desktopFocused: boolean | null = null
): boolean {
  if (doc?.hidden) return true;
  if (desktopFocused === false) return true;
  if (typeof doc?.hasFocus === 'function') {
    try { return !doc.hasFocus(); } catch { return false; }
  }
  return false;
}

export type PermissionSafetyTier =
  | 'IN_SANDBOX'
  | 'OUT_OF_SANDBOX_REVERSIBLE'
  | 'OUT_OF_SANDBOX_IRREVERSIBLE';

interface SafetyTierMeta {
  tier: PermissionSafetyTier;
  label: string;
  tone: 'ok' | 'warn' | 'danger';
  reversibilityNote: string;
  allowsBatchOrAutoAllow: boolean;
}

const SAFETY_TIER_DEFAULTS: Record<PermissionSafetyTier, Omit<SafetyTierMeta, 'tier'>> = {
  IN_SANDBOX: {
    label: '沙箱内',
    tone: 'ok',
    reversibilityNote: '仅影响当前工作区或受控沙箱，可通过快照/Git 回滚',
    allowsBatchOrAutoAllow: true
  },
  OUT_OF_SANDBOX_REVERSIBLE: {
    label: '沙箱外 · 可逆',
    tone: 'warn',
    reversibilityNote: '已超出当前沙箱边界，但操作影响仍可人工撤回或清理',
    allowsBatchOrAutoAllow: true
  },
  OUT_OF_SANDBOX_IRREVERSIBLE: {
    label: '沙箱外 · 不可逆',
    tone: 'danger',
    reversibilityNote: '超出沙箱且不可自动回滚，必须逐次人工确认（禁止批量或永久放行）',
    allowsBatchOrAutoAllow: false
  }
};

const IRREVERSIBLE_TOOL_NAMES = new Set(['git_push', 'publish_release', 'send_webhook']);
const REMOTE_OR_NETWORK_TOOL_NAMES = new Set(['web_fetch', 'browser', 'mcp_call', 'mcp_tools']);

const HIGH_RISK_PATTERNS = [
  /\brm\s+-[^\s]*r/i,
  /\bdel\s+\/[sq]/i,
  /\brmdir\s+\/s/i,
  /\bremove-item\b[^\n]*-recurse/i,
  /\b(mkfs|format|fdisk)\b/i,
  /\bdd\b\s+if=/i,
  /git\s+reset\s+--hard/i,
  /git\s+push\b[^\n]*(--force|-f\b)/i,
  /git\s+clean\b[^\n]*-[^\s]*f/i,
  /\bsudo\b/i,
  /chmod\s+777\b/i,
  /\b(npm|yarn|pnpm|bun)\s+publish\b/i,
  /\bmvn\s+deploy\b/i,
  /\b(npm|pnpm|bun)\s+(install|add|i|uninstall|remove|update)\b[^\n]*(\s-g\b|--global\b)/i,
  /\byarn\s+global\b/i,
  /\b(brew|port|winget|choco|scoop|apt|apt-get|dnf|yum|zypper|apk|pipx)\s+(install|reinstall|upgrade|uninstall|remove|purge|update|tap|add|del)\b/i,
  /\bpip3?\s+install\b/i,
  /\b(drop\s+(table|database)|truncate\s+table)\b/i,
  /\bcurl\b[^\n]*\|\s*(sh|bash|zsh|pwsh|powershell)\b/i
];

export function parseSafetyTier(raw: unknown): PermissionSafetyTier | null {
  if (typeof raw !== 'string') return null;
  const normalized = raw.trim().toUpperCase();
  if (
    normalized === 'IN_SANDBOX'
    || normalized === 'OUT_OF_SANDBOX_REVERSIBLE'
    || normalized === 'OUT_OF_SANDBOX_IRREVERSIBLE'
  ) {
    return normalized;
  }
  return null;
}

export function resolveApprovalSafetyTier(
  toolName: string,
  argsSummary: unknown,
  structuredArgs?: Record<string, unknown> | null,
  explicitTier?: string | null,
  explicitNote?: string | null
): SafetyTierMeta {
  const parsedExplicit = parseSafetyTier(explicitTier ?? structuredArgs?.safetyTier);
  let rawNote = '';
  if (typeof explicitNote === 'string' && explicitNote.trim()) {
    rawNote = explicitNote.trim();
  } else if (typeof structuredArgs?.reversibilityNote === 'string' && structuredArgs.reversibilityNote.trim()) {
    rawNote = structuredArgs.reversibilityNote.trim();
  }
  if (parsedExplicit) {
    const defaults = SAFETY_TIER_DEFAULTS[parsedExplicit];
    return {
      tier: parsedExplicit,
      ...defaults,
      reversibilityNote: rawNote || defaults.reversibilityNote
    };
  }

  const name = String(toolName || '').trim().toLowerCase();
  if (name === 'request_plan_approval') {
    return { tier: 'IN_SANDBOX', ...SAFETY_TIER_DEFAULTS.IN_SANDBOX };
  }
  const command = typeof structuredArgs?.command === 'string' ? structuredArgs.command : '';
  const textToInspect = `${command}\n${String(argsSummary || '')}`;
  const browserAction = typeof structuredArgs?.browserAction === 'string' ? structuredArgs.browserAction.toLowerCase() : '';
  const browserSensitiveReason = typeof structuredArgs?.browserSensitiveReason === 'string'
    ? structuredArgs.browserSensitiveReason.toLowerCase()
    : '';
  const browserIrreversible = name === 'browser'
    && (['upload', 'download'].includes(browserAction)
      || ['upload', 'download', 'auth', 'payment'].includes(browserSensitiveReason));
  const irreversible = IRREVERSIBLE_TOOL_NAMES.has(name)
    || browserIrreversible
    || HIGH_RISK_PATTERNS.some((pattern) => pattern.test(textToInspect));
  if (irreversible) {
    return {
      tier: 'OUT_OF_SANDBOX_IRREVERSIBLE',
      ...SAFETY_TIER_DEFAULTS.OUT_OF_SANDBOX_IRREVERSIBLE,
      reversibilityNote: rawNote || SAFETY_TIER_DEFAULTS.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote
    };
  }
  const unsandboxedOnce = Boolean(structuredArgs?.unsandboxed) || structuredArgs?.sandboxMode === 'unsandboxed_once';
  const outsideWorkspace = Boolean(structuredArgs?.outsideWorkspace || structuredArgs?.outside_workspace || structuredArgs?.external);
  if (unsandboxedOnce || outsideWorkspace || REMOTE_OR_NETWORK_TOOL_NAMES.has(name)) {
    return {
      tier: 'OUT_OF_SANDBOX_REVERSIBLE',
      ...SAFETY_TIER_DEFAULTS.OUT_OF_SANDBOX_REVERSIBLE,
      reversibilityNote: rawNote || SAFETY_TIER_DEFAULTS.OUT_OF_SANDBOX_REVERSIBLE.reversibilityNote
    };
  }
  return {
    tier: 'IN_SANDBOX',
    ...SAFETY_TIER_DEFAULTS.IN_SANDBOX,
    reversibilityNote: rawNote || SAFETY_TIER_DEFAULTS.IN_SANDBOX.reversibilityNote
  };
}

export function classifyApprovalRisk(
  toolName: string,
  argsSummary: unknown,
  structuredArgs?: Record<string, unknown> | null
): { category: string; highRisk: boolean; summary: string } {
  const name = String(toolName || '').trim();
  const command = typeof structuredArgs?.command === 'string' ? structuredArgs.command : '';
  const summary = command || (typeof argsSummary === 'string' ? argsSummary.trim() : '');
  if (name === 'request_plan_approval') {
    // 实施计划审批仅审查方案，不触发 Shell 高风险命令正则误判。
    return { category: '实施计划', highRisk: false, summary };
  }
  const unsandboxedOnce = Boolean(structuredArgs?.unsandboxed) || structuredArgs?.sandboxMode === 'unsandboxed_once';
  let category = '工具操作';
  if (unsandboxedOnce) category = '脱离沙箱（仅本次）';
  else if (name === 'run_command' || name === 'command_input' || name === 'stop_command') category = '执行命令';
  else if (name === 'edit_file' || name === 'write_file' || name === 'create_file' || name === 'apply_patch'
    || name === 'office') category = '修改文件';
  else if (name === 'mcp_tools' || name === 'mcp_call') category = '外部工具';
  else if (name === 'browser' || name === 'browser_agent') category = '浏览器操作';
  else if (name === 'hook_command') category = '工作区钩子';
  const browserAction = typeof structuredArgs?.browserAction === 'string' ? structuredArgs.browserAction.toLowerCase() : '';
  const browserSensitiveReason = typeof structuredArgs?.browserSensitiveReason === 'string'
    ? structuredArgs.browserSensitiveReason.toLowerCase()
    : '';
  if (name === 'browser') {
    if (browserSensitiveReason === 'upload') category = '文件上传确认';
    else if (browserSensitiveReason === 'download') category = '文件下载确认';
    else if (browserSensitiveReason === 'payment') category = '支付页确认';
    else if (browserSensitiveReason === 'auth') category = '登录页确认';
    else if (browserSensitiveReason === 'unlisted_domain' || structuredArgs?.browserDomainApproval) category = '外网站点白名单';
  }
  const browserHighRisk = name === 'browser'
    && (['evaluate', 'upload', 'download'].includes(browserAction)
      || ['upload', 'download', 'auth', 'payment'].includes(browserSensitiveReason));
  const explicitTier = parseSafetyTier(structuredArgs?.safetyTier);
  const textToInspect = `${command}\n${String(argsSummary || '')}`;
  const highRisk = explicitTier === 'OUT_OF_SANDBOX_IRREVERSIBLE'
    || unsandboxedOnce || Boolean(structuredArgs?.highRisk) || browserHighRisk
    || HIGH_RISK_PATTERNS.some((pattern) => pattern.test(textToInspect));
  return { category, highRisk, summary };
}

/** 判断审批项是否允许纳入「批量批准低风险」：实施计划与沙箱外不可逆操作必须显式单独审阅确认。 */
export function isBatchApprovableApproval(
  toolName: string,
  argsSummary: unknown,
  structuredArgs?: Record<string, unknown> | null,
  explicitSafetyTier?: string | null
): boolean {
  const name = String(toolName || '').trim();
  if (name === 'request_plan_approval') return false;
  const tier = parseSafetyTier(explicitSafetyTier ?? structuredArgs?.safetyTier);
  if (tier === 'OUT_OF_SANDBOX_IRREVERSIBLE') return false;
  return !classifyApprovalRisk(name, argsSummary, structuredArgs).highRisk;
}

export function formatCountdown(
  expiresAt: string | number | null | undefined,
  now = Date.now()
): { label: string; remainingSeconds: number; urgent: boolean; expired: boolean } | null {
  if (expiresAt == null || expiresAt === '') return null;
  const target = typeof expiresAt === 'number' ? expiresAt : Date.parse(String(expiresAt));
  if (!Number.isFinite(target) || target <= 0) return null;
  const remainingSeconds = Math.max(0, Math.floor((target - now) / 1000));
  const minutes = Math.floor(remainingSeconds / 60);
  const seconds = remainingSeconds % 60;
  return {
    remainingSeconds,
    urgent: remainingSeconds <= 30,
    expired: remainingSeconds === 0,
    label: remainingSeconds > 0 ? `剩余 ${minutes}:${String(seconds).padStart(2, '0')}` : '即将超时'
  };
}

const COMPOUND_SHELL_RE = /(?:&&|\|\||[;|`<>()]|\$\(|\r|\n)/;
const MULTI_TOKEN_CMD_HEADS = new Set(['npm', 'pnpm', 'yarn', 'bun', 'mvn', 'gradle', 'git', 'cargo', 'go', 'dotnet', 'docker', 'kubectl', 'pytest', 'python', 'python3', 'node', 'npx', 'uv']);

/**
 * 为非高风险审批生成安全的一键放行规则建议；复合 Shell 语句和高风险操作一律不提供。
 *
 * <p>唯一的例外是浏览器 {@code evaluate}：它本身高风险，但站点级信任必须能记住，
 * 否则同一站点每一步取数都要人工点一次；生成的规则带动作前缀，只放行这一个动作。
 */
export function suggestAllowRule(
  toolName: string,
  argsSummary: unknown,
  structuredArgs?: Record<string, unknown> | null,
  explicitSafetyTier?: string | null
): { rule: string; label: string } | null {
  const name = String(toolName || '').trim();
  const explicitTier = parseSafetyTier(explicitSafetyTier ?? structuredArgs?.safetyTier);
  if (explicitTier === 'OUT_OF_SANDBOX_IRREVERSIBLE') return null;
  const risk = classifyApprovalRisk(name, argsSummary, structuredArgs);

  if (name === 'browser') {
    const action = typeof structuredArgs?.browserAction === 'string' ? structuredArgs.browserAction.toLowerCase() : '';
    const sensitiveReason = typeof structuredArgs?.browserSensitiveReason === 'string'
      ? structuredArgs.browserSensitiveReason.toLowerCase()
      : '';
    if (structuredArgs?.browserDomainApproval || ['upload', 'download', 'auth', 'payment'].includes(sensitiveReason)) {
      return null;
    }
    const origin = typeof structuredArgs?.browserOrigin === 'string' ? structuredArgs.browserOrigin.trim() : '';
    let parsed: URL | null = null;
    try {
      parsed = origin ? new URL(origin) : null;
    } catch {
      parsed = null;
    }
    // 页面脚本本身是高风险，但站点级信任要能记住：规则带动作前缀，只放行这一个动作
    if (parsed && action === 'evaluate') {
      return { rule: `browser(evaluate:${parsed.origin})`, label: `允许在 ${parsed.host} 执行脚本` };
    }
    if (risk.highRisk) return null;
    if (parsed && !['evaluate', 'upload', 'download'].includes(action)) {
      return { rule: `browser(${parsed.origin})`, label: `允许在 ${parsed.host} 操作` };
    }
    return null;
  }

  if (risk.highRisk) return null;

  if (name === 'run_command') {
    const cmd = typeof structuredArgs?.command === 'string'
      ? structuredArgs.command.trim()
      : typeof argsSummary === 'string' ? argsSummary.trim() : '';
    if (!cmd || COMPOUND_SHELL_RE.test(cmd)) return null;
    const tokens = cmd.split(/\s+/).filter(Boolean);
    if (!tokens.length || tokens[0].startsWith('-')) return null;
    const base = tokens[0].replace(/^.*[\\/]/, '');
    if (!base) return null;
    const second = tokens[1] && !tokens[1].startsWith('-') && !/[\\/:*?"<>|]/.test(tokens[1]) ? tokens[1] : '';
    const prefix = MULTI_TOKEN_CMD_HEADS.has(base.toLowerCase()) && second
      ? `${tokens[0]} ${second}`
      : tokens[0];
    return {
      rule: `run_command(${prefix}:*)`,
      label: `记住 ${prefix} 命令`
    };
  }

  if (name === 'edit_file' || name === 'write_file' || name === 'create_file' || name === 'apply_patch') {
    const rawPath = typeof structuredArgs?.path === 'string' ? structuredArgs.path.trim().replace(/\\/g, '/') : '';
    const firstDir = rawPath && rawPath.includes('/') ? rawPath.replace(/^\.\//, '').split('/')[0] : '';
    if (firstDir && firstDir !== '.' && firstDir !== '..' && !/[:*()[\]]/.test(firstDir)) {
      return {
        rule: `${name}(${firstDir}/**)`,
        label: `允许修改 ${firstDir}/`
      };
    }
    return {
      rule: name,
      label: name === 'create_file' ? '记住新建文件' : '记住文件修改'    };
  }

  return null;
}

/** 将 {@code tool} 或 {@code tool(pattern)} 规则拆解为会话级临时允许接口所需的 {@code tool}/{@code pattern}。 */
export function parseAllowRuleSpec(rule: string): { tool: string; pattern: string } | null {
  const text = String(rule || '').trim();
  if (!text) return null;
  const open = text.indexOf('(');
  if (open < 0 || !text.endsWith(')')) {
    return { tool: text, pattern: '' };
  }
  const tool = text.slice(0, open).trim();
  const pattern = text.slice(open + 1, -1).trim();
  return tool ? { tool, pattern } : null;
}
