import { useEffect, type RefObject } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { closeStreams, useStore } from '../../store.js';
import { isCommandActive } from '../../lib/command-tasks.js';
import { isAltReviewShortcut, isShortcutModifier, isModalBlockingShortcuts, isSideChatShortcut, hasVisibleOverlay } from '../../lib/interaction.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import type { IdeKeyEventLike, IdeKeymapScheme } from '../../lib/ide/ide-keymap.js';
import { toggleOrFocusIdeAgentPane, triggerIdeAgentNewSession } from '../ide/ide-agent-actions.js';
import { extractSingleLineSelection } from '../ide/ide-tree-helpers.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { navigateToIdeOrInspector, setWorkbenchIdeMode, toggleReviewSurface } from '../../lib/navigation.js';
import { installSoundUnlock, isDndActive } from '../../lib/sound.js';
import { watchSessionsChanged } from '../../lib/submission-ux.js';
import { watchWorkbench } from '../../lib/workbench-sync.js';

export { setWorkbenchIdeMode };

/** 工作台生命周期与桌面壳桥接：初始化、桌面 IPC、窗口焦点、命令轮询、三平台标题栏安全区。 */
export function useWorkbenchBridge(ready: boolean) {
  useEffect(() => window.pilotDesktop?.onMobileConnection?.(() => {
    useStore.getState().setUi({ mobileConnectionOpen: true });
  }), []);

  useEffect(() => {
    const bridge = window.pilotDesktop;
    return bridge?.onBrowserOpen?.(async (url) => {
      const state = useStore.getState();
      try {
        if (bridge.ensureTab && bridge.navigate) {
          await bridge.ensureTab(state.sessionId || null);
          const result = await bridge.navigate(url);
          if (!result?.ok) throw new Error(result?.error || '链接暂时无法打开');
          navigateToIdeOrInspector('browser');
          state.showNotice('已在内置浏览器打开链接');
        } else if (bridge.openExternalUrl) {
          const result = await bridge.openExternalUrl(url);
          if (!result?.ok) throw new Error(result?.error || '链接暂时无法打开');
          state.showNotice('已在系统默认浏览器打开链接');
        }
      } catch (error) {
        state.showNotice(errorInfo(error).message || '链接暂时无法打开');
      }
    });
  }, []);

  useEffect(() => window.pilotDesktop?.onNavigationNotice?.((message) => {
    useStore.getState().showNotice(message);
  }), []);

  useEffect(() => window.pilotDesktop?.onWorkbenchCommand?.((command) => {
    const state = useStore.getState();
    if (command === 'refresh') state.refreshWorkbench();
    if (command === 'reload') state.reloadWorkbench();
    if (command === 'focus-composer') state.composerApi?.focus();
    if (command === 'new-session') {
      if (state.ui.ideMode) {
        triggerIdeAgentNewSession();
      } else {
        state.startNewSession();
        requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      }
    }
    if (command === 'focus-pending') {
      const target = state.globalPendingApprovals[0]?.sessionId || state.globalPendingQuestions[0]?.sessionId;
      if (target && target !== state.sessionId) {
        void state.activate(target);
      } else {
        document.getElementById('approval-dock')?.scrollIntoView({ block: 'nearest' });
        document.getElementById('question-dock')?.scrollIntoView({ block: 'nearest' });
      }
    }
  }), []);

  useEffect(() => (
    ready ? watchWorkbench({ refresh: (options) => useStore.getState().refreshWorkbench(options) }) : undefined
  ), [ready]);

  useEffect(() => (
    ready ? watchSessionsChanged(() => { void useStore.getState().loadSessions(); }) : undefined
  ), [ready]);

  useEffect(() => {
    const chrome = window.pilotDesktop?.windowChrome;
    if (chrome?.integratedTitleBar && (chrome.platform === 'darwin' || chrome.platform === 'win32')) {
      document.documentElement.dataset.desktopChrome = chrome.platform;
      return () => { delete document.documentElement.dataset.desktopChrome; };
    }
    return undefined;
  }, []);

  useEffect(() => { useStore.getState().init(); }, []);
  useEffect(() => installSoundUnlock(), []);

  useEffect(() => {
    window.addEventListener('pagehide', closeStreams);
    window.addEventListener('beforeunload', closeStreams);
    const refreshCommandPolling = () => useStore.getState().refreshCommandPolling();
    const unsubscribe = useStore.subscribe((state, previous) => {
      const activeChanged = state.commandTasks !== previous.commandTasks
        && state.commandTasks.some(isCommandActive) !== previous.commandTasks.some(isCommandActive);
      if (activeChanged || state.running !== previous.running || state.ui.inspectorOpen !== previous.ui.inspectorOpen
        || state.ui.inspectorTab !== previous.ui.inspectorTab) {
        refreshCommandPolling();
      }
    });
    document.addEventListener('visibilitychange', refreshCommandPolling);
    return () => {
      window.removeEventListener('pagehide', closeStreams);
      window.removeEventListener('beforeunload', closeStreams);
      document.removeEventListener('visibilitychange', refreshCommandPolling);
      unsubscribe();
    };
  }, []);

  useEffect(() => {
    const syncFocus = () => {
      const focused = !document.hidden && (typeof document.hasFocus !== 'function' || document.hasFocus());
      useStore.getState().setDesktopFocused(focused);
    };
    const onBlur = () => useStore.getState().setDesktopFocused(false);
    const onVisibility = () => {
      if (document.hidden) useStore.getState().setDesktopFocused(false);
      else {
        syncFocus();
        const state = useStore.getState();
        if (state.sessionId && state.ui.connection.status !== 'ok') {
          void state.refreshWorkbench({ silent: true, full: true, reconnect: true });
        }
      }
    };
    window.addEventListener('focus', syncFocus);
    window.addEventListener('blur', onBlur);
    document.addEventListener('visibilitychange', onVisibility);
    const offFocus = window.pilotDesktop?.onWindowFocusChange?.(({ focused }) => {
      useStore.getState().setDesktopFocused(Boolean(focused));
    });
    const offAlert = window.pilotDesktop?.onAlertAction?.((action) => {
      const state = useStore.getState();
      if (action.action === 'approve' && action.callId) {
        void state.resolveApproval(action.callId, true, action.sessionId);
      } else if (action.action === 'reject' && action.callId) {
        void state.resolveApproval(action.callId, false, action.sessionId, action.reason);
      } else if (action.action === 'answer' && action.callId && action.choice) {
        void state.answerQuestion(action.callId, action.choice, action.sessionId);
      } else if (action.action === 'focus-session') {
        void window.pilotDesktop?.focusMainWindow?.()?.catch?.(() => {});
        if (action.sessionId && action.sessionId !== state.sessionId) { void state.activate(action.sessionId); }
      }
    });
    const offDesktopPref = window.pilotDesktop?.onDesktopPreferenceAction?.((action) => {
      const state = useStore.getState();
      if (action === 'toggle-dnd') {
        const nextDnd = isDndActive(state.alertPrefs) ? null : -1;
        state.updateAlertPrefs({ dndUntil: nextDnd });
        state.showNotice(nextDnd === -1 ? '已开启勿扰模式（声音与浮窗已暂停）' : '已关闭勿扰模式');
      } else if (action === 'toggle-keep-awake') {
        const next = !state.alertPrefs.keepAwake;
        state.updateAlertPrefs({ keepAwake: next });
        state.showNotice(next ? '已开启任务运行防休眠' : '已关闭防休眠');
      } else if (action === 'toggle-minimize-to-tray') {
        const next = !state.alertPrefs.minimizeToTray;
        state.updateAlertPrefs({ minimizeToTray: next });
        state.showNotice(next ? '已开启关闭时最小化到托盘' : '已关闭最小化到托盘');
      }
    });
    return () => {
      window.removeEventListener('focus', syncFocus);
      window.removeEventListener('blur', onBlur);
      document.removeEventListener('visibilitychange', onVisibility);
      offFocus?.();
      offAlert?.();
      offDesktopPref?.();
    };
  }, []);
}

/** 独立零 DOM 同步组件：隔离运行态/待处理计数/偏好订阅，避免 App 壳体随后台状态重渲染。 */
export function DesktopRuntimeSync() {
  const running = useStore((state) => state.running);
  const localApprovalsCount = useStore((state) => Object.keys(state.pendingApprovals || {}).length);
  const localQuestionsCount = useStore((state) => Object.keys(state.pendingQuestions || {}).length);
  const globalApprovalsCount = useStore((state) => (state.globalPendingApprovals || []).length);
  const globalQuestionsCount = useStore((state) => (state.globalPendingQuestions || []).length);
  const dndUntil = useStore((state) => state.alertPrefs.dndUntil);
  const keepAwake = useStore((state) => state.alertPrefs.keepAwake);
  const minimizeToTray = useStore((state) => state.alertPrefs.minimizeToTray);

  useEffect(() => {
    const bridge = window.pilotDesktop;
    if (!bridge?.syncDesktopRuntime) return;
    const pendingCount = Math.max(globalApprovalsCount + globalQuestionsCount, localApprovalsCount + localQuestionsCount);
    const dndActive = dndUntil === -1 || (typeof dndUntil === 'number' && dndUntil > Date.now());
    void bridge.syncDesktopRuntime({
      runningCount: running ? 1 : 0,
      pendingCount,
      dndActive,
      keepAwake,
      minimizeToTray
    })?.catch?.(() => {});
  }, [running, localApprovalsCount, localQuestionsCount, globalApprovalsCount, globalQuestionsCount, dndUntil, keepAwake, minimizeToTray]);

  return null;
}

/** 窄屏抽屉焦点陷阱：抽屉打开时对 .main 挂 inert 并约束 Tab 循环；折叠后焦点回落触发按钮。 */
export function useDrawerFocusTrap(
  appRef: RefObject<HTMLDivElement | null>,
  sidebarOpen: boolean,
  narrowViewport: boolean
) {
  useEffect(() => {
    const sidebar = document.getElementById('sidebar');
    const toggle = document.getElementById('sidebar-toggle');
    const main = appRef.current?.querySelector('.main');
    if (!sidebarOpen) {
      if (sidebar?.contains(document.activeElement)) { toggle?.focus(); }
      return;
    }
    if (!narrowViewport) return;
    main?.setAttribute('inert', '');
    const frame = requestAnimationFrame(() => document.getElementById('new-session')?.focus());
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Tab' || event.defaultPrevented || document.querySelector('dialog[open], [data-workbench-menu-open]')) return;
      const items = [toggle, ...document.querySelectorAll<HTMLElement>('#sidebar :is(button, input, summary, [role="menuitem"], [tabindex="0"])')]
        .filter((el): el is HTMLElement => Boolean(el && el.tabIndex >= 0 && !el.matches(':disabled,[aria-disabled="true"]')
          && el.getClientRects().length && getComputedStyle(el).visibility !== 'hidden'));
      const index = items.findIndex((item) => item === document.activeElement);
      event.preventDefault();
      const next = index < 0 ? 0 : (index + (event.shiftKey ? -1 : 1) + items.length) % items.length;
      items[next]?.focus();
    };
    document.addEventListener('keydown', onKey);
    return () => {
      cancelAnimationFrame(frame);
      main?.removeAttribute('inert');
      document.removeEventListener('keydown', onKey);
    };
  }, [appRef, sidebarOpen, narrowViewport]);
}

export type WorkbenchIdeShortcutAction =
  | 'ide-toggle-terminal'
  | 'shell-toggle-terminal'
  | 'ide-toggle-bottom-dock'
  | 'shell-toggle-inspector'
  | 'ide-toggle-left-sidebar'
  | 'shell-toggle-sidebar'
  | 'shell-toggle-shortcuts'
  | 'ide-toggle-agent-pane'
  | 'ide-toggle-agent-history'
  | 'ide-replace-in-file'
  | 'new-session'
  | 'pass-to-editor'
  | null;

function isEventInsideCodeEditor(event: Pick<KeyboardEvent, 'target'>): boolean {
  const target = event.target as HTMLElement | null;
  const active = typeof document !== 'undefined' ? (document.activeElement as HTMLElement | null) : null;
  return Boolean(target?.closest?.('.cm-editor') || active?.closest?.('.cm-editor'));
}

function isEventInsideIdeWorkspace(event: Pick<KeyboardEvent, 'target'>): boolean {
  const target = event.target as HTMLElement | null;
  const active = typeof document !== 'undefined' ? (document.activeElement as HTMLElement | null) : null;
  return Boolean(target?.closest?.('#ide-workspace, .ide-workspace') || active?.closest?.('#ide-workspace, .ide-workspace'));
}

function isTextEditableElement(el: HTMLElement | null): boolean {
  if (!el) return false;
  if (el.closest?.('.cm-editor')) return true;
  const tag = el.tagName?.toUpperCase();
  if (tag === 'INPUT' || tag === 'TEXTAREA') return true;
  if (el.isContentEditable) return true;
  return Boolean(el.closest?.('input, textarea, [contenteditable]:not([contenteditable="false"])'));
}

function isEventInsideTextInput(event: Pick<KeyboardEvent, 'target'>): boolean {
  const target = event.target as HTMLElement | null;
  const active = typeof document !== 'undefined' ? (document.activeElement as HTMLElement | null) : null;
  return isTextEditableElement(target) || isTextEditableElement(active);
}

function hasMountedIdeTextEditor(): boolean {
  if (typeof document === 'undefined') return false;
  const editor = document.querySelector('#ide-workspace .ide-cm-host .cm-editor');
  return Boolean(editor && !editor.closest('.is-hidden'));
}

/** 统一仲裁宿主壳层与 IDE 模式之间的高频快捷键（Ctrl+` / Mod+J / Mod+B / Mod+R / Mod+/ / Mod+Shift+/）。 */
export function resolveWorkbenchIdeShortcut(
  event: IdeKeyEventLike,
  opts: {
    ideMode: boolean;
    keymap: IdeKeymapScheme;
    insideCodeEditor: boolean;
    insideIdeWorkspace?: boolean;
    insideTextInput?: boolean;
    hasActiveTextEditor?: boolean;
    platform?: string;
  }
): WorkbenchIdeShortcutAction {
  if (isImeComposing(event) || event.repeat || event.getModifierState?.('AltGraph')) return null;
  const mod = isShortcutModifier(event, opts.platform);
  const keyLower = typeof event.key === 'string' ? event.key.toLowerCase() : '';

  if (mod && !event.shiftKey && !event.altKey && (event.code === 'KeyR' || keyLower === 'r')) {
    if (opts.ideMode && opts.keymap === 'jetbrains') {
      if (opts.insideCodeEditor) return 'pass-to-editor';
      if (opts.insideIdeWorkspace && opts.hasActiveTextEditor !== false) return 'ide-replace-in-file';
    }
  }

  if (event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey
    && (event.code === 'Backquote' || event.key === '`')) {
    return opts.ideMode ? 'ide-toggle-terminal' : 'shell-toggle-terminal';
  }
  if (mod && !event.shiftKey && !event.altKey && (event.code === 'KeyJ' || keyLower === 'j')) {
    return opts.ideMode ? 'ide-toggle-bottom-dock' : 'shell-toggle-inspector';
  }
  if (mod && !event.shiftKey && !event.altKey && (event.code === 'KeyB' || keyLower === 'b')) {
    if (!opts.ideMode) return 'shell-toggle-sidebar';
    if (opts.keymap === 'jetbrains' && opts.insideCodeEditor) return 'pass-to-editor';
    return 'ide-toggle-left-sidebar';
  }
  if (mod && event.shiftKey && !event.altKey && (event.code === 'KeyL' || keyLower === 'l')) {
    return opts.ideMode ? 'ide-toggle-agent-pane' : null;
  }
  if (mod && event.altKey && !event.shiftKey && event.code === 'KeyL') {
    return opts.ideMode ? 'ide-toggle-agent-history' : null;
  }
  if (mod && !event.shiftKey && !event.altKey && (event.code === 'KeyN' || keyLower === 'n')) {
    return 'new-session';
  }
  if (!event.ctrlKey && !event.metaKey && event.altKey && event.shiftKey && event.code === 'KeyN') {
    if (opts.insideCodeEditor || opts.insideTextInput) return null;
    return 'new-session';
  }
  if (mod && !event.shiftKey && !event.altKey && (event.code === 'Slash' || event.key === '/')) {
    return opts.insideCodeEditor ? 'pass-to-editor' : 'shell-toggle-shortcuts';
  }
  if (mod && event.shiftKey && !event.altKey && (event.code === 'Slash' || event.key === '?' || event.key === '/')) {
    return 'shell-toggle-shortcuts';
  }
  return null;
}

/** 跨平台全局快捷键：macOS Meta / Win & Linux Ctrl，完整保护 IME 与弹层优先级。 */
export function useWorkbenchShortcuts() {
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.defaultPrevented) return;
      const mod = isShortcutModifier(event);
      // 命令面板处于最顶层打开时，允许再次按 ⌘K / Ctrl+K 直接关闭。
      if (mod && !event.shiftKey && !event.altKey && !event.repeat && event.key.toLowerCase() === 'k') {
        const state = useStore.getState();
        if (state.ui.paletteOpen) {
          const openDialogs = document.querySelectorAll('dialog[open]');
          const topDialog = openDialogs[openDialogs.length - 1];
          if (!topDialog || topDialog.id === 'palette') {
            event.preventDefault();
            state.setUi({ paletteOpen: false });
            return;
          }
        }
      }
      if (isModalBlockingShortcuts()) return;

      const ideReplaceAction = resolveWorkbenchIdeShortcut(event, {
        ideMode: Boolean(useStore.getState().ui.ideMode),
        keymap: useIdeStore.getState().keymap,
        insideCodeEditor: isEventInsideCodeEditor(event),
        insideIdeWorkspace: isEventInsideIdeWorkspace(event),
        hasActiveTextEditor: hasMountedIdeTextEditor()
      });
      if (ideReplaceAction === 'ide-replace-in-file') {
        event.preventDefault();
        useIdeStore.getState().requestEditorReplace();
        return;
      }
      if (ideReplaceAction === 'pass-to-editor' && (event.code === 'KeyR' || event.key.toLowerCase() === 'r')) {
        event.preventDefault();
        useIdeStore.getState().requestEditorReplace();
        return;
      }

      const refreshMod = isShortcutModifier({
        ctrlKey: event.ctrlKey,
        metaKey: event.metaKey,
        getModifierState: event.getModifierState?.bind(event)
      });
      const debugUsesF5 = typeof document !== 'undefined' && document.documentElement?.dataset?.ideDebugActive === 'true';
      const isPlainF5 = event.key === 'F5' && !event.shiftKey && !debugUsesF5;
      const refreshKey = isPlainF5 || (event.key === 'F5' && event.shiftKey) || (refreshMod && event.key.toLowerCase() === 'r');
      if (!event.altKey && !event.getModifierState?.('AltGraph') && refreshKey) {
        event.preventDefault();
        if (event.isComposing || event.keyCode === 229) return;
        if (!event.repeat) {
          if (event.key === 'F5' && !event.shiftKey) useStore.getState().refreshWorkbench();
          else useStore.getState().reloadWorkbench();
        }
        return;
      }
      if (mod && event.shiftKey && !event.altKey && !event.repeat && (event.code === 'KeyE' || event.key.toLowerCase() === 'e')) {
        event.preventDefault();
        event.stopPropagation();
        setWorkbenchIdeMode();
        return;
      }
      if (isSideChatShortcut(event) && mod) {
        event.preventDefault();
        useStore.getState().toggleSideChatPane();
        return;
      }
      if (mod && event.shiftKey && !event.altKey && !event.repeat && event.key.toLowerCase() === 'f') {
        event.preventDefault();
        if (useStore.getState().ui.ideMode) {
          const sel = typeof window !== 'undefined' ? extractSingleLineSelection(window.getSelection()?.toString()) : null;
          useIdeStore.getState().openFindInFiles(sel ? { query: sel } : undefined);
        } else {
          useStore.getState().setUi({ searchOpen: !useStore.getState().ui.searchOpen });
        }
        return;
      }
      if (mod && !event.shiftKey && !event.altKey && !event.repeat && event.key.toLowerCase() === 'k') {
        event.preventDefault();
        useStore.getState().setUi({ paletteOpen: !useStore.getState().ui.paletteOpen });
        return;
      }
      if (isAltReviewShortcut(event)) {
        event.preventDefault();
        toggleReviewSurface();
        return;
      }
      const ideShellAction = resolveWorkbenchIdeShortcut(event, {
        ideMode: Boolean(useStore.getState().ui.ideMode),
        keymap: useIdeStore.getState().keymap,
        insideCodeEditor: isEventInsideCodeEditor(event),
        insideTextInput: isEventInsideTextInput(event)
      });
      if (ideShellAction === 'pass-to-editor') return;
      if (ideShellAction === 'ide-toggle-bottom-dock') {
        event.preventDefault();
        const ide = useIdeStore.getState();
        ide.setBottomDock(!ide.bottomDockOpen);
        return;
      }
      if (ideShellAction === 'shell-toggle-inspector') {
        event.preventDefault();
        useStore.getState().setUi((ui) => (
          ui.inspectorOpen
            ? { inspectorOpen: false, reviewExpanded: false }
            : { inspectorOpen: true, inspectorTab: ui.inspectorTab || 'changes' }
        ));
        return;
      }
      if (ideShellAction === 'ide-toggle-left-sidebar') {
        event.preventDefault();
        const ide = useIdeStore.getState();
        ide.setLeftSidebarCollapsed(!ide.leftSidebarCollapsed);
        return;
      }
      if (ideShellAction === 'shell-toggle-sidebar') {
        event.preventDefault();
        useStore.getState().setUi({ sidebarOpen: !useStore.getState().ui.sidebarOpen });
        return;
      }
      if (ideShellAction === 'ide-toggle-agent-pane') {
        event.preventDefault();
        toggleOrFocusIdeAgentPane();
        return;
      }
      if (ideShellAction === 'ide-toggle-agent-history') {
        event.preventDefault();
        const state = useStore.getState();
        if (state.ui.ideAgentOpen === false) {
          state.setUi({ ideAgentOpen: true, ideAgentHistoryOpen: true });
        } else {
          state.setUi((ui) => ({ ideAgentHistoryOpen: !ui.ideAgentHistoryOpen }));
        }
        return;
      }
      if (ideShellAction === 'new-session') {
        event.preventDefault();
        if (useStore.getState().ui.ideMode) {
          triggerIdeAgentNewSession();
        } else {
          useStore.getState().startNewSession();
          requestAnimationFrame(() => useStore.getState().composerApi?.focus());
        }
        return;
      }
      if (ideShellAction === 'shell-toggle-shortcuts') {
        event.preventDefault();
        useStore.getState().setUi({ shortcutsOpen: !useStore.getState().ui.shortcutsOpen });
        return;
      }
      if (ideShellAction === 'ide-toggle-terminal') {
        event.preventDefault();
        const ide = useIdeStore.getState();
        const terminalOpen = ide.bottomDockOpen && ide.bottomDockTab === 'terminal';
        ide.setBottomDock(!terminalOpen, 'terminal');
        return;
      }
      if (ideShellAction === 'shell-toggle-terminal') {
        event.preventDefault();
        const state = useStore.getState();
        if (state.ui.workbenchLayout === 'knowledge') {
          state.showNotice('知识工作布局下已隐藏终端');
          return;
        }
        const alreadyOpen = Boolean(state.ui.inspectorOpen && !state.ui.ideMode && state.ui.inspectorTab === 'terminal');
        if (alreadyOpen) {
          state.setUi({ inspectorOpen: false, reviewExpanded: false });
        } else {
          state.setUi({ inspectorOpen: true, inspectorTab: 'terminal', ideMode: false });
        }
        return;
      }
      if (mod && !event.shiftKey && !event.altKey && !event.repeat && event.key === ',') {
        event.preventDefault();
        useStore.getState().setUi({ settingsOpen: !useStore.getState().ui.settingsOpen });
        return;
      }
      // Ctrl+O：在普通 / 思考 / 详细三档过程疏密间切换
      if (event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey && !event.repeat
        && !event.getModifierState?.('AltGraph') && event.key.toLowerCase() === 'o') {
        if (event.isComposing || event.keyCode === 229) return;
        event.preventDefault();
        const state = useStore.getState();
        const next = state.cycleThreadDensity();
        const labels = {
          normal: '对话疏密：普通（收起细节）',
          thinking: '对话疏密：思考（展开思考块）',
          verbose: '对话疏密：详细（展开思考与每一步工具）'
        } as const;
        state.showNotice(labels[next]);
        return;
      }
      /*
       * Esc 优先级：弹层 > 窄屏抽屉 > 展开审阅 > 取消运行。
       * 弹层各自监听 Esc，这里只在无弹层时向下处理，避免关闭弹层的同时误中止 Agent。
       */
      if (event.key !== 'Escape' || event.repeat || event.isComposing || event.keyCode === 229) return;
      const state = useStore.getState();
      const overlayOpen = Boolean(
        state.ui.picker || state.ui.projectEditor || state.ui.settingsOpen
        || state.ui.searchOpen || state.ui.resultsOpen || state.ui.schedulesOpen || state.ui.recurringOpen || state.ui.ideasOpen
        || state.ui.paletteOpen || state.ui.checkpointDialog || state.ui.rewindMenuOpen || state.ui.skillsInstall || state.ui.confirm || state.ui.sandboxModal
        || state.ui.mobileConnectionOpen || state.ui.notificationsOpen || state.ui.shortcutsOpen
        || state.ui.ideAgentHistoryOpen
        || hasVisibleOverlay()
      );
      if (overlayOpen || isModalBlockingShortcuts()) return;
      if (state.ui.sidebarOpen && (state.ui.ideMode || window.matchMedia('(max-width: 960px)').matches)) {
        event.preventDefault();
        state.setUi({ sidebarOpen: false });
        document.getElementById('sidebar-toggle')?.focus();
        return;
      }
      if (state.ui.reviewExpanded && state.ui.inspectorOpen) {
        event.preventDefault();
        state.setUi({ reviewExpanded: false });
        return;
      }
      if (state.ui.inspectorOpen && !state.ui.ideMode && window.matchMedia('(max-width: 960px)').matches) {
        event.preventDefault();
        state.setUi({ inspectorOpen: false, reviewExpanded: false });
        document.getElementById('toggle-activity')?.focus();
        return;
      }
      if (state.ui.splitCompareSessionId && (document.querySelector('.workbench-split-pane-host[data-solo]')
        || document.activeElement?.closest('.workbench-split-pane-host'))) {
        event.preventDefault();
        state.setUi({ splitCompareSessionId: null });
        document.getElementById('topbar-split-toggle')?.focus();
        return;
      }
      if (state.running && !state.cancelling) {
        event.preventDefault();
        state.cancelRun();
      }
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, []);
}
