import type { SkillsControllerOutcomePayload as OutcomePayload } from '../types/server.js';
import type { SkillPayloadWithState } from '../types/api.js';
import type { QuickCommand, SkillCommand } from '../types/input.js';
// 技能命令的纯逻辑：把 /api/skills 的清单映射成快捷指令、与内置指令合并、发送时解析技能调用。
// 纯函数模块，不碰 DOM 与网络；界面层负责拉取与渲染。

export const DEFAULT_SKILL_CONTENT = '（用户未提供额外要求，按技能指引执行）';

export type SkillLike = Partial<Omit<SkillPayloadWithState, 'enabled' | 'eager'>> & {
  enabled?: boolean;
  eager?: boolean;
  id?: string;
};

/** 技能是否启用：缺省（兼容旧后端）视为启用，仅显式 false 为禁用。 */
export function isSkillEnabled(skill: SkillLike | null | undefined): boolean {
  return skill?.enabled !== false;
}

/** 技能是否常驻系统提示词与默认 `/` 菜单：项目/用户技能默认常驻，内置技能默认按需。 */
export function isSkillEager(skill: SkillLike | null | undefined): boolean {
  return isSkillEnabled(skill) && (typeof skill?.eager === 'boolean' ? skill.eager : skill?.source !== 'builtin');
}

const FALLBACK_SKILL_NAME = /^[a-z][a-z0-9_-]{0,63}$/;
const IMPLICIT_FALLBACK_RESERVED = new Set([
  '/goal', '/plan', '/review', '/browser', '/compact', '/schedule',
  '/effort', '/btw', '/test', '/fix', '/run', '/explain'
]);

/** 解析技能可用于 `/` 显式唤起的斜杠命令：显式 command 优先，缺失时回落为 `/<name>`。 */
export function resolveSkillSlashName(skill: SkillLike | null | undefined): { name: string; explicit: boolean } | null {
  if (!skill) return null;
  const rawCommand = String(skill.command || '').trim();
  if (rawCommand) {
    const normalized = rawCommand.startsWith('/') ? rawCommand : `/${rawCommand}`;
    return { name: normalized, explicit: true };
  }
  const skillName = String(skill.name || '').trim();
  if (FALLBACK_SKILL_NAME.test(skillName)) {
    const derived = `/${skillName}`;
    if (IMPLICIT_FALLBACK_RESERVED.has(derived)) return null;
    return { name: derived, explicit: false };
  }
  return null;
}

/**
 * 把技能清单（/api/skills 的 available 项）映射成快捷指令形状。
 *
 * <p>仅保留已启用的技能，并携带 eager / source 供渐进式 `/` 菜单区分常驻与按需内置技能。
 * 未显式声明 {@code command} 的外部生态技能（如 {@code ~/.agents/skills/ego-browser}）回落为 {@code /<name>}，
 * 同名时显式声明优先于回落名称。
 */
export function toSkillCommands(available: readonly SkillLike[] | null | undefined): SkillCommand[] {
  const enabled = (available || []).filter((skill): skill is SkillLike => Boolean(skill && isSkillEnabled(skill)));
  const explicitCommands = new Set<string>();
  for (const skill of enabled) {
    const resolved = resolveSkillSlashName(skill);
    if (resolved?.explicit) explicitCommands.add(resolved.name.toLowerCase());
  }
  const seen = new Set<string>();
  const result: SkillCommand[] = [];
  for (const skill of enabled) {
    const resolved = resolveSkillSlashName(skill);
    if (!resolved) continue;
    const key = resolved.name.toLowerCase();
    if (!resolved.explicit && explicitCommands.has(key)) continue;
    if (seen.has(key)) continue;
    seen.add(key);
    const skillName = String(skill.name || '').trim();
    const aliases = skillName ? [skillName] : [];
    if (skillName === 'ego-browser') aliases.push('ego', 'egolite');
    result.push({
      name: resolved.name,
      label: skillName,
      hint: String(skill.description || '')
        + (skill.argumentHint ? ` · 参数 ${skill.argumentHint}` : '')
        + '（技能）',
      aliases,
      kind: 'skill',
      skill: skillName,
      prompt: null,
      eager: isSkillEager(skill),
      source: skill.source
    });
  }
  return result;
}

function matchesSkillQuery(skill: SkillLike, needle: string): boolean {
  if (!needle) return true;
  const rawCommand = String(skill.command || '').trim();
  const normalizedCommand = rawCommand ? `/${rawCommand.replace(/^\/+/, '')}` : '';
  const fields = [skill.name, rawCommand, normalizedCommand, skill.description];
  return fields.some((field) => typeof field === 'string' && field.toLowerCase().includes(needle));
}

/**
 * 拆分设置页技能视图并按关键词过滤：
 * - active：项目/用户技能（含已禁用项以便重新启用）+ 已设为常驻的内置技能；
 * - builtinLibrary：全部内置技能。
 */
export function partitionSkills<T extends SkillLike>(
  skills: readonly T[] | null | undefined,
  query = ''
): { active: T[]; builtinLibrary: T[] } {
  const needle = String(query || '').trim().toLowerCase();
  const personal: T[] = [];
  const pinnedBuiltins: T[] = [];
  const builtinLibrary: T[] = [];
  for (const skill of skills || []) {
    if (!skill || !matchesSkillQuery(skill, needle)) continue;
    if (skill.source === 'builtin') {
      builtinLibrary.push(skill);
      if (isSkillEager(skill)) pinnedBuiltins.push(skill);
    } else {
      personal.push(skill);
    }
  }
  return {
    active: [...personal, ...pinnedBuiltins],
    builtinLibrary
  };
}

/**
 * 内置指令与技能指令合并；同名时技能遮蔽内置——用户显式安装的技能是更强的意图。
 * 两个技能的 command 重名由后端判无效，不会同时出现在这里。
 */
export function mergeCommands(builtin: readonly QuickCommand[] | null | undefined, skillCommands: readonly QuickCommand[] | null | undefined): QuickCommand[] {
  const merged = new Map<string, QuickCommand>();
  for (const command of builtin || []) {
    merged.set(command.name, command);
  }
  for (const command of skillCommands || []) {
    merged.set(command.name, command);
  }
  return [...merged.values()];
}

/**
 * 解析输入框里的技能调用：`/命令 参数…` 命中某个技能命令时返回 { skill, args }。
 * 仅精确命中（不做前缀匹配），不带该前缀或命中的是内置指令时返回 null。
 */
export function resolveSkillCommand(text: unknown, skillCommands: readonly SkillCommand[] | null | undefined) {
  const match = /^\/([\w-]+)(?:\s+([\s\S]*))?$/.exec(String(text || '').trim());
  if (!match) {
    return null;
  }
  const needle = '/' + match[1].toLowerCase();
  const command = (skillCommands || []).find((item) => item.name.toLowerCase() === needle);
  if (!command) {
    return null;
  }
  return { skill: command.skill, args: (match[2] || '').trim() };
}

/** 将服务端保存的技能名（如 code-review）映射回输入框可再次触发的斜杠命令（如 /review-code）。 */
export function formatSkillPrefix(skill: string | null | undefined, available?: readonly SkillLike[] | null): string {
  const raw = String(skill || '').trim();
  if (!raw) return '';
  const bare = raw.startsWith('/') ? raw.slice(1) : raw;
  const matched = (available || []).find(item => item && (item.name === bare || item.command === '/' + bare || item.command === raw));
  if (matched?.command) {
    return matched.command.startsWith('/') ? matched.command : '/' + matched.command;
  }
  return raw.startsWith('/') ? raw : '/' + raw;
}

/** 设置页单条技能的展示：{ name, meta, description }，meta 含来源与快捷命令。 */
export function skillEntry(skill: SkillLike | null | undefined) {
  const source = skill?.source === 'project' ? '项目级' : skill?.source === 'builtin' ? '内置' : skill?.source === 'user' ? '用户级' : '';
  const command = skill?.command ? `快捷命令 ${skill.command}` : '';
  const meta = [source, command].filter(Boolean).join(' · ');
  return {
    name: skill?.name || '',
    meta,
    description: skill?.description || ''
  };
}

/** 设置页空态引导：告诉用户往哪个目录放什么文件。 */
export function emptySkillsHint(projectRoot: string | null | undefined) {
  const where = projectRoot && projectRoot !== '-'
    ? `在 ${projectRoot} 下`
    : '在技能目录下';
  return `还没有可用技能：${where}建一个目录，里面放 SKILL.md（frontmatter 至少要有一句 description），保存后即可加载。也可以在会话中贴技能链接，让 Agent 安装并检查配置。`;
}

/**
 * 安装来源分类：http(s) → git；盘符/UNC/POSIX 绝对路径 → 本机目录；其余判非法。
 *
 * <p>严格优先：裸域名不自动补 https（提示文案教用户带协议），相对路径与 ~ 不接受——
 * 服务端对两者同样拒绝，两边口径一致比宽容更重要。
 */
export function parseInstallSource(text: unknown): { type: 'git' | 'local'; value: string } | null {
  const value = String(text || '').trim();
  if (!value) {
    return null;
  }
  if (/^https?:\/\//i.test(value)) {
    return { type: 'git', value };
  }
  if (/^[A-Za-z]:[\\/]/.test(value) || /^(\\\\|\/)/.test(value)) {
    return { type: 'local', value };
  }
  return null;
}

/** 支持的技能网页链接交由后端解析；其他站点仍需仓库地址。 */
export function gitUrlProblem(url: unknown) {
  const value = String(url || '').trim();
  if (!/^https?:\/\//i.test(value)) {
    return null;
  }
  const lower = value.toLowerCase();
  try {
    const parsed = new URL(value);
    if (['github.com', 'gitee.com', 'raw.githubusercontent.com'].includes(parsed.hostname.toLowerCase())) return null;
  } catch { return '技能链接不合法，请检查地址。'; }
  for (const marker of ['/blob/', '/tree/', '/raw/']) {
    if (lower.includes(marker)) {
      return `这是浏览器里看文件的网页地址（含 ${marker}…），不是 git 仓库地址。请改用仓库根地址，例如 https://github.com/anthropics/skills`;
    }
  }
  const trimmed = lower.endsWith('/') ? lower.slice(0, -1) : lower;
  const last = trimmed.split('/').pop() || '';
  if (last.endsWith('.md') || last.endsWith('.markdown')) {
    return `地址末段看起来是文件（${last}）而不是仓库。git 地址应指向仓库根，例如 https://github.com/用户名/仓库名`;
  }
  return null;
}

/** 安装结果三组化：成功的 / 冲突的 / 失败的，供弹窗结果行渲染。 */
export function summarizeInstallResults(results: readonly Partial<OutcomePayload>[] | null | undefined) {
  const installed = [];
  const conflicts = [];
  const errors = [];
  for (const item of results || []) {
    if (!item || !item.name) {
      continue;
    }
    if (item.status === 'installed') {
      installed.push(item.name);
    } else if (item.status === 'conflict') {
      conflicts.push(item.name);
    } else {
      errors.push({ name: item.name, reason: item.reason || '未知原因' });
    }
  }
  return { installed, conflicts, errors };
}
