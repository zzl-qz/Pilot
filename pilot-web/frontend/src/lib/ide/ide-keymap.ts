import { isImeComposing } from '../ime-guard.js';
import { safeLocalStorage, type StorageLike } from '../safe-storage.js';

export type IdeKeymapScheme = 'jetbrains' | 'vscode';

export type IdeShortcutAction =
  | 'search-everywhere'
  | 'find-in-files'
  | 'recent-files'
  | 'file-structure'
  | 'goto-line'
  | 'navigate-back'
  | 'navigate-forward'
  | 'go-to-definition'
  | 'find-references'
  | 'quick-fix'
  | 'close-tab'
  | 'reopen-closed-tab'
  | 'run-current'
  | 'debug-current'
  | 'stop-current'
  | 'toggle-breakpoint'
  | 'debug-resume'
  | 'debug-step-over'
  | 'debug-step-into'
  | 'debug-step-out'
  | 'debug-evaluate'
  | 'toggle-doc-render'
  | 'toggle-ide-mode';

export interface IdeKeyEventLike {
  readonly key: string;
  readonly code?: string;
  readonly ctrlKey?: boolean;
  readonly metaKey?: boolean;
  readonly altKey?: boolean;
  readonly shiftKey?: boolean;
  readonly repeat?: boolean;
  readonly isComposing?: boolean;
  readonly keyCode?: number;
  readonly nativeEvent?: {
    readonly isComposing?: boolean;
    readonly keyCode?: number;
  };
  readonly getModifierState?: (key: string) => boolean;
}

export interface DoubleShiftTracker {
  onKeyDown: (event: IdeKeyEventLike, now?: number) => boolean;
  onKeyUp: (event: IdeKeyEventLike, now?: number) => boolean;
  reset: () => void;
}

export interface IdeShortcutBinding {
  action: IdeShortcutAction;
  label: string;
  spec: string;
  shortcut: string;
}

export const IDE_KEYMAP_STORAGE_KEY = 'pilot.ide.keymap';

const MAC_PLATFORM_RE = /Mac|iPhone|iPad|iPod/i;

function resolvePlatform(platform?: string): string {
  if (typeof platform === 'string') return platform;
  const nav = globalThis.navigator as (Navigator & { userAgentData?: { platform?: string } }) | undefined;
  return nav?.userAgentData?.platform || nav?.platform || '';
}

export function isMacPlatform(platform?: string): boolean {
  return MAC_PLATFORM_RE.test(resolvePlatform(platform));
}

export function readIdeKeymap(storage: StorageLike = safeLocalStorage()): IdeKeymapScheme {
  try {
    const raw = storage.getItem(IDE_KEYMAP_STORAGE_KEY);
    return raw === 'vscode' ? 'vscode' : 'jetbrains';
  } catch {
    return 'jetbrains';
  }
}

export function writeIdeKeymap(
  scheme: IdeKeymapScheme,
  storage: StorageLike = safeLocalStorage()
): IdeKeymapScheme {
  const normalized: IdeKeymapScheme = scheme === 'vscode' ? 'vscode' : 'jetbrains';
  try {
    storage.setItem(IDE_KEYMAP_STORAGE_KEY, normalized);
  } catch (error) {
    void error;
  }
  return normalized;
}

/**
 * 跨平台 Double Shift 状态机：
 * 要求两次独立的 Shift 按下并松开（间隔 <= windowMs），期间无其他键按下、无长按 repeat、无 IME 组合。
 */
export function createDoubleShiftTracker(windowMs = 380): DoubleShiftTracker {
  const limit = Math.max(120, Math.trunc(windowMs));
  const maxSingleTapHoldMs = Math.max(limit, 450);
  let shiftActive = false;
  let tainted = false;
  let downAt = 0;
  let lastTapAt = 0;

  const reset = () => {
    shiftActive = false;
    tainted = false;
    downAt = 0;
    lastTapAt = 0;
  };

  const onKeyDown = (event: IdeKeyEventLike, now = Date.now()): boolean => {
    if (isImeComposing(event) || event.getModifierState?.('AltGraph')) {
      reset();
      return false;
    }
    if (event.key !== 'Shift') {
      tainted = true;
      lastTapAt = 0;
      return false;
    }
    if (event.repeat || event.ctrlKey || event.metaKey || event.altKey) {
      tainted = true;
      lastTapAt = 0;
      return false;
    }
    if (shiftActive) {
      tainted = true;
      lastTapAt = 0;
      return false;
    }
    shiftActive = true;
    tainted = false;
    downAt = now;
    return false;
  };

  const onKeyUp = (event: IdeKeyEventLike, now = Date.now()): boolean => {
    if (event.key !== 'Shift') return false;
    const holdDuration = now - downAt;
    const cleanTap = shiftActive && !tainted && holdDuration >= 0 && holdDuration <= maxSingleTapHoldMs;
    shiftActive = false;
    tainted = false;
    if (!cleanTap || isImeComposing(event) || event.ctrlKey || event.metaKey || event.altKey) {
      lastTapAt = 0;
      return false;
    }
    if (lastTapAt > 0 && now - lastTapAt <= limit && now >= lastTapAt) {
      lastTapAt = 0;
      return true;
    }
    lastTapAt = now;
    return false;
  };

  return { onKeyDown, onKeyUp, reset };
}

function isLetterKey(event: IdeKeyEventLike, letter: string): boolean {
  const upper = letter.toUpperCase();
  return event.code === `Key${upper}` || event.key.toLowerCase() === letter.toLowerCase();
}

function isFunctionKey(event: IdeKeyEventLike, fn: string): boolean {
  return event.code === fn || event.key.toUpperCase() === fn;
}

export interface IdeGlobalShortcutContext {
  keymap: IdeKeymapScheme;
  searchModal?: unknown;
  activeDebugId?: string | null;
  hasActiveTextTab?: boolean;
  modalBlocking?: boolean;
  platform?: string;
}

/**
 * 全局 IDE 快捷键解析：跟随用户当前键位方案（JetBrains / VS Code），
 * 并跳过只在编辑器焦点内或调试会话中才成立的动作（有打开文本标签时允许 toggle-breakpoint 全局直达）。
 */
export function matchIdeGlobalShortcut(
  event: IdeKeyEventLike,
  { keymap, searchModal, activeDebugId, hasActiveTextTab, modalBlocking, platform }: IdeGlobalShortcutContext,
): IdeShortcutAction | null {
  if (searchModal || modalBlocking) return null;
  const action = matchIdeShortcut(event, keymap, platform);
  if (!action || ['go-to-definition', 'find-references', 'quick-fix'].includes(action)) return null;
  if (action === 'toggle-breakpoint' && !hasActiveTextTab) return null;
  if (action.startsWith('debug-') && action !== 'debug-current' && !activeDebugId) return null;
  return action;
}

export function matchIdeShortcut(
  event: IdeKeyEventLike | null | undefined,
  keymap: IdeKeymapScheme = 'jetbrains',
  platform?: string
): IdeShortcutAction | null {
  if (!event || isImeComposing(event) || event.getModifierState?.('AltGraph')) return null;

  const mac = isMacPlatform(platform);
  const ctrl = Boolean(event.ctrlKey);
  const meta = Boolean(event.metaKey);
  const mod = mac ? (meta && !ctrl) : (ctrl && !meta);
  const otherPrimary = mac ? ctrl : meta;
  const alt = Boolean(event.altKey);
  const shift = Boolean(event.shiftKey);

  // 三平台统一 IDEA 文档注释渲染切换：Ctrl+Alt+Q（macOS 为 ⌃⌥Q，已在上文排除 AltGraph 与 IME）
  if (ctrl && alt && !meta && !shift && isLetterKey(event, 'q')) return 'toggle-doc-render';

  // macOS 上显式使用 Ctrl 的跨方案快捷键：IDEA ⌃R/⌃D 与 VS Code ⌃G 跳行
  if (mac && ctrl && !meta && !alt && !shift) {
    if (keymap === 'jetbrains') {
      if (isLetterKey(event, 'r')) return 'run-current';
      if (isLetterKey(event, 'd')) return 'debug-current';
    } else if (isLetterKey(event, 'g')) {
      return 'goto-line';
    }
  }

  if (otherPrimary) return null;

  // 任一键位方案下通用高可用快捷键（三平台一致）
  if (mod && shift && !alt && isLetterKey(event, 'e')) return 'toggle-ide-mode';
  if (mod && shift && !alt && isLetterKey(event, 'f')) return 'find-in-files';
  if (mod && !shift && !alt && isLetterKey(event, 'p')) return 'search-everywhere';
  if (mod && shift && !alt && isLetterKey(event, 'o')) return 'file-structure';
  if (mod && shift && !alt && isLetterKey(event, 't')) return 'reopen-closed-tab';
  if (mod && !shift && !alt && (event.code === 'Period' || event.key === '.')) return 'quick-fix';
  if (!mod && !shift && alt && (event.key === 'Enter' || event.code === 'Enter')) return 'quick-fix';

  if (keymap === 'vscode') {
    if (mod && !shift && !alt && (event.key === 'Tab' || event.code === 'Tab')) return 'recent-files';
    if (!mac && mod && !shift && !alt && isLetterKey(event, 'g')) return 'goto-line';
    if (!mod && !shift && alt && event.key === 'ArrowLeft') return 'navigate-back';
    if (!mod && !shift && alt && event.key === 'ArrowRight') return 'navigate-forward';
    if (!mod && !shift && alt && isLetterKey(event, 'w')) return 'close-tab';
    if (!mod && shift && !alt && isFunctionKey(event, 'F10')) return 'run-current';
    if (!mod && shift && !alt && isFunctionKey(event, 'F9')) return 'debug-current';
    if (mod && !shift && !alt && isFunctionKey(event, 'F2')) return 'stop-current';
    if (!mod && !shift && !alt && isFunctionKey(event, 'F12')) return 'go-to-definition';
    if (!mod && shift && !alt && isFunctionKey(event, 'F12')) return 'find-references';
    if (!mod && !shift && !alt && isFunctionKey(event, 'F9')) return 'toggle-breakpoint';
    if (!mod && !shift && !alt && isFunctionKey(event, 'F5')) return 'debug-resume';
    if (!mod && !shift && !alt && isFunctionKey(event, 'F10')) return 'debug-step-over';
    if (!mod && !shift && !alt && isFunctionKey(event, 'F11')) return 'debug-step-into';
    if (!mod && shift && !alt && isFunctionKey(event, 'F11')) return 'debug-step-out';
    if (mod && alt && !shift && isLetterKey(event, 'e')) return 'debug-evaluate';
    return null;
  }

  // JetBrains IDEA 键位映射（macOS / Windows / Linux 完整对照）
  if (mod && !shift && !alt && isLetterKey(event, 'e')) return 'recent-files';
  if (mod && !shift && !alt && isFunctionKey(event, 'F12')) return 'file-structure';
  if (mod && !shift && !alt && isLetterKey(event, 'b')) return 'go-to-definition';
  if (!mod && !shift && alt && isFunctionKey(event, 'F7')) return 'find-references';
  if (mod && !shift && !alt && isLetterKey(event, mac ? 'l' : 'g')) return 'goto-line';
  if (mac && mod && !shift && !alt && (event.code === 'BracketLeft' || event.key === '[')) return 'navigate-back';
  if (mac && mod && !shift && !alt && (event.code === 'BracketRight' || event.key === ']')) return 'navigate-forward';
  if (!mac && mod && alt && !shift && event.key === 'ArrowLeft') return 'navigate-back';
  if (!mac && mod && alt && !shift && event.key === 'ArrowRight') return 'navigate-forward';
  if (!mod && !shift && alt && isLetterKey(event, 'w')) return 'close-tab';
  if (!mac && !mod && shift && !alt && isFunctionKey(event, 'F10')) return 'run-current';
  if (!mac && !mod && shift && !alt && isFunctionKey(event, 'F9')) return 'debug-current';
  if (mod && !shift && !alt && isFunctionKey(event, 'F2')) return 'stop-current';
  if (mod && !shift && !alt && isFunctionKey(event, 'F8')) return 'toggle-breakpoint';
  if (!mod && !shift && !alt && isFunctionKey(event, 'F9')) return 'debug-resume';
  if (!mod && !shift && !alt && isFunctionKey(event, 'F8')) return 'debug-step-over';
  if (!mod && !shift && !alt && isFunctionKey(event, 'F7')) return 'debug-step-into';
  if (!mod && shift && !alt && isFunctionKey(event, 'F8')) return 'debug-step-out';
  if (!mod && !shift && alt && isFunctionKey(event, 'F8')) return 'debug-evaluate';
  return null;
}

const JETBRAINS_MAC_SPECS: Record<IdeShortcutAction, string> = {
  'search-everywhere': 'Double Shift',
  'find-in-files': 'Mod+Shift+F',
  'recent-files': 'Mod+E',
  'file-structure': 'Mod+F12',
  'goto-line': 'Mod+L',
  'navigate-back': 'Mod+[',
  'navigate-forward': 'Mod+]',
  'go-to-definition': 'Mod+B',
  'find-references': 'Alt+F7',
  'quick-fix': 'Alt+Enter',
  'close-tab': 'Alt+W',
  'reopen-closed-tab': 'Mod+Shift+T',
  'run-current': 'Ctrl+R',
  'debug-current': 'Ctrl+D',
  'stop-current': 'Mod+F2',
  'toggle-breakpoint': 'Mod+F8',
  'debug-resume': 'F9',
  'debug-step-over': 'F8',
  'debug-step-into': 'F7',
  'debug-step-out': 'Shift+F8',
  'debug-evaluate': 'Alt+F8',
  'toggle-doc-render': 'Ctrl+Alt+Q',
  'toggle-ide-mode': 'Mod+Shift+E'
};

const JETBRAINS_WIN_SPECS: Record<IdeShortcutAction, string> = {
  ...JETBRAINS_MAC_SPECS,
  'goto-line': 'Mod+G',
  'navigate-back': 'Mod+Alt+←',
  'navigate-forward': 'Mod+Alt+→',
  'run-current': 'Shift+F10',
  'debug-current': 'Shift+F9'
};

const VSCODE_SPECS: Record<IdeShortcutAction, string> = {
  'search-everywhere': 'Mod+P',
  'find-in-files': 'Mod+Shift+F',
  'recent-files': 'Mod+Tab',
  'file-structure': 'Mod+Shift+O',
  'goto-line': 'Ctrl+G',
  'navigate-back': 'Alt+←',
  'navigate-forward': 'Alt+→',
  'go-to-definition': 'F12',
  'find-references': 'Shift+F12',
  'quick-fix': 'Mod+.',
  'close-tab': 'Alt+W',
  'reopen-closed-tab': 'Mod+Shift+T',
  'run-current': 'Shift+F10',
  'debug-current': 'Shift+F9',
  'stop-current': 'Mod+F2',
  'toggle-breakpoint': 'F9',
  'debug-resume': 'F5',
  'debug-step-over': 'F10',
  'debug-step-into': 'F11',
  'debug-step-out': 'Shift+F11',
  'debug-evaluate': 'Mod+Alt+E',
  'toggle-doc-render': 'Ctrl+Alt+Q',
  'toggle-ide-mode': 'Mod+Shift+E'
};

function resolveSpecs(keymap: IdeKeymapScheme, platform?: string): Record<IdeShortcutAction, string> {
  if (keymap === 'vscode') return VSCODE_SPECS;
  return isMacPlatform(platform) ? JETBRAINS_MAC_SPECS : JETBRAINS_WIN_SPECS;
}

const ACTION_LABELS: Record<IdeShortcutAction, string> = {
  'search-everywhere': '万能搜索 (Search Everywhere)',
  'find-in-files': '全局代码搜索 (Find in Files)',
  'recent-files': '最近打开的文件',
  'file-structure': '当前文件结构大纲',
  'goto-line': '跳转到指定行:列',
  'navigate-back': '光标后退 (Back)',
  'navigate-forward': '光标前进 (Forward)',
  'go-to-definition': '跳转到定义',
  'find-references': '查找所有引用',
  'quick-fix': '快速修复 / 代码操作 (Quick Fix)',
  'close-tab': '关闭当前标签页',
  'reopen-closed-tab': '重新打开刚关闭的标签页',
  'run-current': '运行当前配置',
  'debug-current': '调试当前配置',
  'stop-current': '停止当前运行/调试',
  'toggle-breakpoint': '切换当前行断点',
  'debug-resume': '继续执行 (Resume)',
  'debug-step-over': '单步跳过 (Step Over)',
  'debug-step-into': '步入函数 (Step Into)',
  'debug-step-out': '跳出函数 (Step Out)',
  'debug-evaluate': '求值表达式',
  'toggle-doc-render': '切换文档注释渲染视图',
  'toggle-ide-mode': '切换对话 / IDE 工作台'
};

export function formatShortcutSpec(spec: string, platform?: string): string {
  const mac = isMacPlatform(platform);
  if (spec === 'Double Shift') return mac ? '⇧⇧' : 'Shift×2';
  const tokens = spec.split('+').map((part) => part.trim()).filter(Boolean);
  if (mac) {
    return tokens
      .map((token) => {
        if (token === 'Mod') return '⌘';
        if (token === 'Alt') return '⌥';
        if (token === 'Shift') return '⇧';
        if (token === 'Ctrl') return '⌃';
        if (token === 'Backspace') return '⌫';
        return token;
      })
      .join('');
  }
  return tokens
    .map((token) => (token === 'Mod' ? 'Ctrl' : token))
    .join('+');
}

export function formatIdeShortcut(
  action: IdeShortcutAction,
  keymap: IdeKeymapScheme = 'jetbrains',
  platform?: string
): string {
  return formatShortcutSpec(resolveSpecs(keymap, platform)[action], platform);
}

export function getIdeShortcutBindings(
  keymap: IdeKeymapScheme = 'jetbrains',
  platform?: string
): IdeShortcutBinding[] {
  const specs = resolveSpecs(keymap, platform);
  return (Object.keys(ACTION_LABELS) as IdeShortcutAction[]).map((action) => ({
    action,
    label: ACTION_LABELS[action],
    spec: specs[action],
    shortcut: formatShortcutSpec(specs[action], platform)
  }));
}
