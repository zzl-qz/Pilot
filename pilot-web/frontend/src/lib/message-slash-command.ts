import type { QuickCommand } from '../types/input.js';
import { QUICK_COMMANDS, resolveActiveSlashMode } from './commands.js';

interface MessageSlashCommand {
  command: string;
  label: string;
  summary: string;
  kind: 'skill' | 'mode' | 'command';
  rest: string;
}

/**
 * 已发送消息开头的斜杠技能/指令：返回可渲染成行内芯片的元信息，后续正文保留在 rest。
 * 只认命令词边界，避免把 `/usr/bin` 这类路径当成指令。
 */
export function resolveMessageSlashCommand(
  text: unknown,
  commands: readonly QuickCommand[] = QUICK_COMMANDS
): MessageSlashCommand | null {
  const raw = String(text || '');
  const match = /^\/([a-zA-Z0-9_-]+)(?=[ \t\r\n]|$)/.exec(raw);
  if (!match) return null;
  const token = `/${match[1]}`;
  const needle = token.toLowerCase();
  const matched = (commands || []).find((item) => {
    const name = item.name.startsWith('/') ? item.name : `/${item.name}`;
    return name.toLowerCase() === needle;
  });
  const activeMode = resolveActiveSlashMode(raw);
  if (!matched && !activeMode) return null;
  let kind: MessageSlashCommand['kind'] = 'mode';
  if (matched && (matched.kind === 'skill' || ('skill' in matched && Boolean(matched.skill)))) {
    kind = 'skill';
  } else if (matched && matched.kind !== 'mode') {
    kind = 'command';
  }
  const rawSummary = String(matched?.hint || activeMode?.summary || '').trim();
  const summary = kind === 'skill' ? rawSummary.replace(/（技能）$/, '').trim() : rawSummary;
  const rawName = matched?.name || token;
  const commandName = rawName.startsWith('/') ? rawName : `/${rawName}`;
  return {
    command: commandName,
    label: matched?.label || activeMode?.badge || '',
    summary,
    kind,
    rest: raw.slice(match[0].length).replace(/^[ \t\r\n]+/, '')
  };
}
