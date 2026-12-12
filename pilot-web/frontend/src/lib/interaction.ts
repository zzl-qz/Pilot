import type { RunPhaseInput, PhaseRow } from '../types/input.js';
import type { DiffLine } from '../types/core.js';
import { resolveRunOutcome } from './events.js';
import { isImeComposing } from './ime-guard.js';

/** 平台快捷键文案与界面派生状态，保持事件数据本身不变。 */
export function platformModifier(nav: { platform?: string; userAgentData?: { platform?: string } } | undefined = globalThis.navigator) {
  return /Mac|iPhone|iPad/i.test(nav?.userAgentData?.platform || nav?.platform || '') ? '⌘' : 'Ctrl';
}
export function platformAltKey(nav: { platform?: string; userAgentData?: { platform?: string } } | undefined = globalThis.navigator) {
  return /Mac|iPhone|iPad/i.test(nav?.userAgentData?.platform || nav?.platform || '') ? '⌥' : 'Alt';
}
export const modifierKey = platformModifier();
export const altKeyLabel = platformAltKey();
export function shortcut(key: string) { return `${modifierKey} ${key}`; }
export function altShortcut(key: string, nav?: { platform?: string; userAgentData?: { platform?: string } }) {
  const prefix = nav ? platformAltKey(nav) : altKeyLabel;
  return prefix === '⌥' ? `${prefix}${key}` : `${prefix}+${key}`;
}

/** 弹窗期间窗口可能变窄，使原入口折进导航抽屉；此时返回可见的侧栏开关。 */
export function restoreFocus(previous: Element | null | undefined) {
  const visible = (element: Element | null | undefined) => element?.isConnected && element.getClientRects().length
    && getComputedStyle(element).visibility !== 'hidden' && !element.closest('[inert]');
  const target = visible(previous) ? previous : document.getElementById('sidebar-toggle') || document.getElementById('input-flow');
  (target as HTMLElement | null)?.focus();
}

// Windows 的 AltGr 可能同时报告 Ctrl+Alt；输入法候选键也不能触发全局动作。
export function isShortcutModifier(event: Partial<Pick<KeyboardEvent, 'isComposing' | 'key' | 'keyCode' | 'ctrlKey' | 'metaKey' | 'getModifierState'>> | null | undefined, platform?: string) {
  if (!event || isImeComposing(event) || event.getModifierState?.('AltGraph')) return false;
  const targetPlatform = platform ?? (globalThis.navigator as (Navigator & { userAgentData?: { platform?: string } }) | undefined)?.userAgentData?.platform ?? globalThis.navigator?.platform ?? '';
  return /Mac|iPhone|iPad/i.test(targetPlatform)
    ? Boolean(event.metaKey && !event.ctrlKey)
    : Boolean(event.ctrlKey && !event.metaKey);
}

export function isSideChatShortcut(event: Pick<KeyboardEvent, 'code' | 'altKey' | 'metaKey' | 'ctrlKey'>) {
  return event.code === 'KeyS' && event.altKey && (event.metaKey || event.ctrlKey);
}

/** Alt+R（Win/Linux）或 ⌥R（macOS）切换审阅面板。 */
export function isAltReviewShortcut(
  event: Partial<Pick<KeyboardEvent, 'isComposing' | 'key' | 'code' | 'keyCode' | 'altKey' | 'metaKey' | 'ctrlKey' | 'shiftKey' | 'repeat' | 'getModifierState'>> | null | undefined,
): boolean {
  if (!event || isImeComposing(event) || event.repeat || event.getModifierState?.('AltGraph')) return false;
  if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return false;
  return event.code === 'KeyR' || (typeof event.key === 'string' && event.key.toLowerCase() === 'r');
}

export function shouldReorderQueueOnArrow(event: { key: string; targetTagName: string; altKey: boolean }) {
  if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return false;
  return event.targetTagName === 'BUTTON' || event.altKey;
}

function isNodeVisible(node: Element | null): boolean {
  if (!node) return false;
  return typeof (node as HTMLElement).getClientRects !== 'function'
    || (node as HTMLElement).getClientRects().length > 0;
}

/** 是否有真正阻止交互的模态弹窗。 */
export function isModalBlockingShortcuts(root: ParentNode = document): boolean {
  if (typeof root.querySelectorAll !== 'function') {
    return isNodeVisible(root.querySelector('dialog[open], [role="dialog"][aria-modal="true"]'));
  }
  let hasModalDialog = false;
  try {
    hasModalDialog = Boolean(root.querySelector('dialog[open]:modal'));
  } catch {
    hasModalDialog = isNodeVisible(root.querySelector('dialog[open]'));
  }
  if (hasModalDialog) return true;
  return Array.from(root.querySelectorAll('[aria-modal="true"]')).some(isNodeVisible);
}

const VISIBLE_OVERLAY_SELECTOR = 'dialog[open], [aria-modal="true"], [data-workbench-menu-open]';

/** 是否有可见的对话框、模态弹层或工作台菜单处于打开态（过滤关闭时仍驻留 DOM 的原生 popover）。 */
export function hasVisibleOverlay(root: ParentNode = document): boolean {
  if (typeof root.querySelectorAll !== 'function') {
    return isNodeVisible(root.querySelector(VISIBLE_OVERLAY_SELECTOR));
  }
  return Array.from(root.querySelectorAll(VISIBLE_OVERLAY_SELECTOR)).some(isNodeVisible);
}

export function runPhase({running, cancelling, pausing, queueHeld, pendingApprovals = {}, pendingQuestions = {}, thread, lastOutcome}: RunPhaseInput) {
  if (cancelling) return '正在停止';
  if (Object.keys(pendingApprovals).length) return '等待批准';
  const activeAsk = Boolean(running && (thread?.rows || []).some((row) =>
    row.type === 'turn' && (row.tools || []).some((tool) => tool.status === 'run' && tool.name === 'ask_user')
  ));
  if (Object.keys(pendingQuestions).length || activeAsk) return '等待选择';
  if (pausing) return '正在暂停';
  if (!running) {
    if (lastOutcome === 'NEED_INPUT') return '等待补充';
    if (queueHeld) return '已暂停';
    if (!lastOutcome || lastOutcome === 'completed' || lastOutcome === 'COMPLETED') return '就绪';
    return resolveRunOutcome(lastOutcome, 'run.failed', lastOutcome).phase;
  }
  const rows = thread?.rows || [];
  let turn: PhaseRow | undefined;
  for (let i = rows.length - 1; i >= 0; i -= 1) {
    if (rows[i].type === 'turn') { turn = rows[i]; break; }
  }
  const tools = turn?.tools || [];
  let tool: NonNullable<PhaseRow['tools']>[number] | undefined;
  for (let i = tools.length - 1; i >= 0; i -= 1) {
    if (tools[i].status === 'run') { tool = tools[i]; break; }
  }
  if (tool) {
    const name = tool.name || '';
    if (/read|list|search|glob|web_fetch|web_search|command_logs/.test(name)) return '正在读取';
    if (/edit|create|patch|write/.test(name)) return '正在修改';
    if (name === 'run_command') return /test|pytest|vitest|jest|mvn.*verify/.test(tool.args || '') ? '正在测试' : '正在执行命令';
    if (name === 'command_status') return '正在等待命令';
    if (name === 'browser') return '正在浏览';
    if (name === 'stop_command') return '正在停止命令';
    return '正在执行';
  }
  return turn?.reply?.live ? '正在回复' : '正在思考';
}

/** 颜色与文字共同表达状态；暂停和需要人工处理不能伪装成「正在运行」。 */
export function runTone(phase: string, stalled = false) {
  if (phase === '就绪') return 'ready';
  if (phase === '运行失败') return 'error';
  if (['已暂停', '已取消', '正在停止', '正在暂停'].includes(phase)) return 'paused';
  if (phase.startsWith('正在')) return stalled ? 'attention' : 'running';
  return 'attention';
}

export function duplicateResult(rows: readonly PhaseRow[], index: number) {
  const detail = String(rows[index]?.detail || '').trim();
  if (!detail) return false;
  for (let i = index - 1; i >= 0; i--) {
    if (rows[i].type === 'user' || rows[i].type === 'result') break;
    if (rows[i].type === 'turn' && String(rows[i].reply?.text || '').trim() === detail) return true;
  }
  return false;
}

export function reviewQuote(path: unknown, lines: readonly DiffLine[], comment = '') {
  const selected = lines.filter(line => line.kind !== 'hunk' && line.kind !== 'meta');
  if (!selected.length) return '';
  const first = selected[0], last = selected.at(-1)!;
  const location = (line: DiffLine) => `${line.kind === 'del' ? '原文件' : '现文件'}:${line.kind === 'del' ? line.old : line.next}`;
  const code = selected.map(line => `${line.kind === 'del' ? '-' : line.kind === 'add' ? '+' : ' '}${line.text}`).join('\n');
  // 行内容可能含 Markdown 围栏，用长于内容的围栏避免引用提前结束。
  const fence = '`'.repeat(Math.max(3, ...Array.from(code.matchAll(/`+/g), match => match[0].length + 1)));
  return `\n审阅 ${path}（${location(first)}${selected.length > 1 ? ' → ' + location(last) : ''}）\n${fence}diff\n${code}\n${fence}\n${comment.trim() || '请检查这段改动。'}\n`;
}
