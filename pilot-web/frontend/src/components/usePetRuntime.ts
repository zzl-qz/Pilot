// 已遵守 Clean Code 规范版本：v1.0
import { useStore } from '../store.js';
import { runPhase } from '../lib/interaction.js';
import type { PetSnapshot } from '../lib/pet-companion.js';

export const PET_NORMAL_SIZE = { width: 96, height: 112 };
export const PET_COMPACT_SIZE = { width: 68, height: 82 };

/**
 * 获取当前浏览器窗口宽高。
 *
 * @example
 * const size = viewportSize();
 */
export function viewportSize() {
  return { width: window.innerWidth, height: window.innerHeight };
}

/**
 * 判断当前是否存在打开的审阅前遮罩类弹窗，供桌宠避让。
 *
 * @example
 * const modalOpen = useStore(selectHasModalOpen);
 */
export function selectHasModalOpen(state: ReturnType<typeof useStore.getState>): boolean {
  const ui = state.ui;
  return Boolean(
    ui.settingsOpen || ui.paletteOpen || ui.searchOpen || ui.shortcutsOpen
    || ui.resultsOpen || ui.ideasOpen || ui.schedulesOpen || ui.mobileConnectionOpen
    || ui.notificationsOpen || ui.picker || ui.projectEditor || ui.skillsInstall
    || ui.confirm || ui.checkpointDialog || ui.sandboxModal || ui.workspaceConflict
  );
}

function selectPendingSnapshot() {
  const sessionId = useStore((state) => state.sessionId);
  const approvals = useStore((state) => Object.keys(state.pendingApprovals || {}).length);
  const questions = useStore((state) => Object.keys(state.pendingQuestions || {}).length);
  const otherSessionApprovals = useStore((s) =>
    (s.globalPendingApprovals || []).filter((item) => item.sessionId && item.sessionId !== sessionId).length
  );
  const otherSessionQuestions = useStore((s) =>
    (s.globalPendingQuestions || []).filter((item) => item.sessionId && item.sessionId !== sessionId).length
  );
  return { approvals, questions, otherSessionApprovals, otherSessionQuestions };
}

function selectPhaseText(): string {
  return useStore((state) => (state.running ? runPhase({
    running: state.running, cancelling: state.cancelling, pausing: state.pausing,
    queueHeld: state.queueHeld, pendingApprovals: state.pendingApprovals,
    pendingQuestions: state.pendingQuestions, thread: state.thread, lastOutcome: state.lastOutcome
  }) : ''));
}

/**
 * 订阅 Doro 运行态所需 Store 切片，合并跨会话待审批计数与当前阶段文案。
 *
 * @example
 * const snapshot = usePetRuntimeSnapshot();
 */
export function usePetRuntimeSnapshot(): PetSnapshot {
  const pending = selectPendingSnapshot();
  const running = useStore((state) => state.running);
  const cancelling = useStore((state) => state.cancelling);
  const queuedCount = useStore((state) => state.queue?.length ?? 0);
  const runStartedAt = useStore((state) => state.runStartedAt || 0);
  const outcome = useStore((state) => state.lastOutcome);
  const changedFiles = useStore((state) => state.changedFiles?.length ?? 0);
  const planTotal = useStore((state) => state.planItems?.length ?? 0);
  const planDone = useStore((state) => (state.planItems || []).filter((item) => item.status === 'completed').length);
  const connected = useStore((state) => state.ui.connection.status === 'ok');
  const phase = selectPhaseText();
  return {
    connected, running, cancelling, ...pending, queuedCount,
    runStartedAt, phase, changedFiles, outcome, planDone, planTotal
  };
}
