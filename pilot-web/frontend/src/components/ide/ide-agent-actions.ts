import {
  DRAFT_AGENT_TAB_ID,
  findReusableBlankTabId,
  isAlreadyBlankAgentSession,
  readAgentTabs
} from '../../lib/ide/ide-agent-tabs.js';
import { useStore } from '../../store.js';

function isFocusInsideComposer(): boolean {
  if (typeof document === 'undefined') return false;
  const active = document.activeElement as HTMLElement | null;
  if (!active) return false;
  return active.id === 'input-flow' || Boolean(active.closest?.('#input-flow, .composer'));
}

/** IDE 模式右侧 Agent 面板与快捷键共用新建会话逻辑：当前已是空白或已有打开的空白标签时直接复用聚焦，避免产生多个垃圾空会话。 */
export function triggerIdeAgentNewSession(): void {
  const store = useStore.getState();
  if (store.ui.ideMode) {
    store.setUi({ ideAgentOpen: true, ideAgentHistoryOpen: false, sidebarOpen: false });
  }
  const alreadyBlank = isAlreadyBlankAgentSession({
    sessionId: store.sessionId,
    draftSession: store.draftSession,
    sessions: store.sessions,
    threadRowsCount: store.thread?.rows?.length ?? 0,
    hasRun: store.hasRun,
    running: store.running
  });
  if (alreadyBlank) {
    store.showNotice('当前已是空白新会话');
    requestAnimationFrame(() => useStore.getState().composerApi?.focus());
    return;
  }
  const ws = store.workspace || store.draftSession?.workspace || null;
  if (store.ui.ideMode) {
    const openTabIds = readAgentTabs(ws);
    const reusableId = findReusableBlankTabId(openTabIds, store.sessions);
    if (reusableId && reusableId !== DRAFT_AGENT_TAB_ID && reusableId !== store.sessionId) {
      void store.activate(reusableId);
      requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      return;
    }
  }
  const projectId = store.currentProjectId ?? store.draftSession?.projectId ?? null;
  store.startNewSession(ws || projectId ? { projectId, workspace: ws } : undefined);
  requestAnimationFrame(() => useStore.getState().composerApi?.focus());
}

/** Cursor 同款 Mod+Shift+L 逻辑：收起则展开并聚焦，已展开未聚焦则聚焦，已在输入框则收起。 */
export function toggleOrFocusIdeAgentPane(isComposerFocused?: boolean): void {
  const store = useStore.getState();
  if (!store.ui.ideMode) return;
  const open = store.ui.ideAgentOpen !== false;
  if (!open) {
    store.setUi({ ideAgentOpen: true });
    requestAnimationFrame(() => useStore.getState().composerApi?.focus());
    return;
  }
  const focused = isComposerFocused ?? isFocusInsideComposer();
  if (!focused) {
    store.composerApi?.focus();
    return;
  }
  store.setUi({ ideAgentOpen: false, ideAgentHistoryOpen: false });
}
