import { isImeComposing } from '../ime-guard.js';
import { safeLocalStorage, type StorageLike } from '../safe-storage.js';

export type IdeKeymapScheme = 'jetbrains' | 'vscode';

export type IdeShortcutAction =
  | 'search-everywhere'
  | 'recent-files'
  | 'file-structure'
  | 'go-to-definition'
  | 'find-references'
  | 'toggle-breakpoint'
  | 'debug-resume'
  | 'debug-step-over'
  | 'debug-step-into'
  | 'debug-step-out'
  | 'debug-evaluate'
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
 * 在第二次干净松开 Shift 时触发，避免 "轻点 Shift 后立即输入 Shift+A" 产生误触。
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
      // 同时按下左右两个 Shift 时不计为一次干净单击。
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

export function matchIdeShortcut(
  event: IdeKeyEventLike | null | undefined,
  keymap: IdeKeymapScheme = 'jetbrains',
  platform?: string
): IdeShortcutAction | null {
  if (!event || isImeComposing(event) || event.getModifierState?.('AltGraph')) return null;

  const mac = isMacPlatform(platform);
  const mod = mac ? Boolean(event.metaKey && !event.ctrlKey) : Boolean(event.ctrlKey && !event.metaKey);
  const otherPrimary = mac ? Boolean(event.ctrlKey) : Boolean(event.metaKey);
  const alt = Boolean(event.altKey);
  const shift = Boolean(event.shiftKey);

  if (otherPrimary) return null;

  if (mod && shift && !alt && isLetterKey(event, 'e')) return 'toggle-ide-mode';

  if (keymap === 'vscode') {
    if (mod && !shift && !alt && isLetterKey(event, 'p')) return 'search-everywhere';
    if (mod && !shift && !alt && (event.key === 'Tab' || event.code === 'Tab')) return 'recent-files';
    if (mod && shift && !alt && isLetterKey(event, 'o')) return 'file-structure';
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

  // JetBrains 默认键位映射
  if (mod && !shift && !alt && isLetterKey(event, 'e')) return 'recent-files';
  if (mod && !shift && !alt && isFunctionKey(event, 'F12')) return 'file-structure';
  if (mod && !shift && !alt && isLetterKey(event, 'b')) return 'go-to-definition';
  if (!mod && !shift && alt && isFunctionKey(event, 'F7')) return 'find-references';
  if (mod && !shift && !alt && isFunctionKey(event, 'F8')) return 'toggle-breakpoint';
  if (!mod && !shift && !alt && isFunctionKey(event, 'F9')) return 'debug-resume';
  if (!mod && !shift && !alt && isFunctionKey(event, 'F8')) return 'debug-step-over';
  if (!mod && !shift && !alt && isFunctionKey(event, 'F7')) return 'debug-step-into';
  if (!mod && shift && !alt && isFunctionKey(event, 'F8')) return 'debug-step-out';
  if (!mod && !shift && alt && isFunctionKey(event, 'F8')) return 'debug-evaluate';
  return null;
}

const SHORTCUT_SPECS: Record<IdeKeymapScheme, Record<IdeShortcutAction, string>> = {
  jetbrains: {
    'search-everywhere': 'Double Shift',
    'recent-files': 'Mod+E',
    'file-structure': 'Mod+F12',
    'go-to-definition': 'Mod+B',
    'find-references': 'Alt+F7',
    'toggle-breakpoint': 'Mod+F8',
    'debug-resume': 'F9',
    'debug-step-over': 'F8',
    'debug-step-into': 'F7',
    'debug-step-out': 'Shift+F8',
    'debug-evaluate': 'Alt+F8',
    'toggle-ide-mode': 'Mod+Shift+E'
  },
  vscode: {
    'search-everywhere': 'Mod+P',
    'recent-files': 'Mod+Tab',
    'file-structure': 'Mod+Shift+O',
    'go-to-definition': 'F12',
    'find-references': 'Shift+F12',
    'toggle-breakpoint': 'F9',
    'debug-resume': 'F5',
    'debug-step-over': 'F10',
    'debug-step-into': 'F11',
    'debug-step-out': 'Shift+F11',
    'debug-evaluate': 'Mod+Alt+E',
    'toggle-ide-mode': 'Mod+Shift+E'
  }
};

const ACTION_LABELS: Record<IdeShortcutAction, string> = {
  'search-everywhere': '万能搜索 (Search Everywhere)',
  'recent-files': '最近打开的文件',
  'file-structure': '当前文件大纲',
  'go-to-definition': '跳转到定义',
  'find-references': '查找所有引用',
  'toggle-breakpoint': '切换当前行断点',
  'debug-resume': '继续执行 (Resume)',
  'debug-step-over': '单步跳过 (Step Over)',
  'debug-step-into': '步入函数 (Step Into)',
  'debug-step-out': '跳出函数 (Step Out)',
  'debug-evaluate': '求值表达式',
  'toggle-ide-mode': '切换 IDE 工作台模式'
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
  return formatShortcutSpec(SHORTCUT_SPECS[keymap][action], platform);
}

export function getIdeShortcutBindings(
  keymap: IdeKeymapScheme = 'jetbrains',
  platform?: string
): IdeShortcutBinding[] {
  const specs = SHORTCUT_SPECS[keymap];
  return (Object.keys(ACTION_LABELS) as IdeShortcutAction[]).map((action) => ({
    action,
    label: ACTION_LABELS[action],
    spec: specs[action],
    shortcut: formatShortcutSpec(specs[action], platform)
  }));
}
