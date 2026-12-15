import { unrefTimer } from './context.js';
import { resetAlertDedup } from '../lib/alert-dispatcher.js';

interface StreamLifecycleHandle {
  isCircuitOpen: () => boolean;
  resetCircuit: () => void;
  closeAll: () => void;
}

interface StoreRuntime {
  bindStreams: (streams: StreamLifecycleHandle) => void;
  isStreamCircuitOpen: () => boolean;
  resetStreamCircuit: () => void;
  nextLoadSequence: (key: string) => number;
  isLoadSequenceCurrent: (key: string, seq: number) => boolean;
  scheduleNotice: (callback: (() => unknown) | null, durationMs: number, onExpire: () => void) => void;
  pauseNotice: () => void;
  resumeNotice: () => void;
  clearNotice: () => void;
  takeNoticeCallback: () => (() => unknown) | null;
  updateInteractionTracking: (urgentCount: number) => { prevCount: number; wasInitialized: boolean };
  reset: () => void;
}

const MIN_RESUME_GRACE_MS = 1200;

/**
 * 集中管理 Zustand store 的非状态运行时句柄（SSE 熔断/关闭、提示定时器和回调、请求序号、通知去重初始化态）。
 *
 * <p>避免散落模块级可变变量在会话切换、热重载或测试间泄漏计时器与过期序号，调用 {@link StoreRuntime#reset}
 * 即可一次性安全复位全部运行时状态。
 */
export function createStoreRuntime(): StoreRuntime {
  let streams: StreamLifecycleHandle = {
    isCircuitOpen: () => false,
    resetCircuit: () => {},
    closeAll: () => {}
  };
  let noticeTimer: ReturnType<typeof setTimeout> | undefined;
  let noticeCallback: (() => unknown) | null = null;
  let noticeOnExpire: (() => void) | null = null;
  let noticeExpireAt = 0;
  let noticeRemainingMs = 0;
  let noticePaused = false;
  const loadSequences = new Map<string, number>();
  let interactionsInitialized = false;
  let cachedUrgentCount = 0;

  function stopNoticeTimer() {
    if (noticeTimer !== undefined) {
      clearTimeout(noticeTimer);
      noticeTimer = undefined;
    }
  }

  function armNoticeTimer(delayMs: number) {
    stopNoticeTimer();
    const safeDelay = Math.max(0, Math.round(delayMs));
    noticeExpireAt = Date.now() + safeDelay;
    noticeRemainingMs = safeDelay;
    noticeTimer = setTimeout(() => {
      noticeTimer = undefined;
      const expire = noticeOnExpire;
      noticeOnExpire = null;
      noticeExpireAt = 0;
      noticeRemainingMs = 0;
      noticePaused = false;
      expire?.();
    }, safeDelay);
    unrefTimer(noticeTimer);
  }

  function clearNotice() {
    stopNoticeTimer();
    noticeCallback = null;
    noticeOnExpire = null;
    noticeExpireAt = 0;
    noticeRemainingMs = 0;
    noticePaused = false;
  }

  return {
    bindStreams(next) {
      streams = next;
    },
    isStreamCircuitOpen() {
      return streams.isCircuitOpen();
    },
    resetStreamCircuit() {
      streams.resetCircuit();
    },
    nextLoadSequence(key) {
      const next = (loadSequences.get(key) ?? 0) + 1;
      loadSequences.set(key, next);
      return next;
    },
    isLoadSequenceCurrent(key, seq) {
      return loadSequences.get(key) === seq;
    },
    scheduleNotice(callback, durationMs, onExpire) {
      clearNotice();
      noticeCallback = callback;
      noticeOnExpire = onExpire;
      noticePaused = false;
      armNoticeTimer(durationMs);
    },
    pauseNotice() {
      if (noticePaused || !noticeOnExpire) return;
      noticePaused = true;
      if (noticeTimer !== undefined) {
        noticeRemainingMs = Math.max(0, noticeExpireAt - Date.now());
        stopNoticeTimer();
      }
    },
    resumeNotice() {
      if (!noticePaused || !noticeOnExpire) return;
      noticePaused = false;
      armNoticeTimer(Math.max(MIN_RESUME_GRACE_MS, noticeRemainingMs));
    },
    clearNotice,
    takeNoticeCallback() {
      const cb = noticeCallback;
      clearNotice();
      return cb;
    },
    updateInteractionTracking(urgentCount) {
      const prevCount = cachedUrgentCount;
      cachedUrgentCount = urgentCount;
      const wasInitialized = interactionsInitialized;
      interactionsInitialized = true;
      return { prevCount, wasInitialized };
    },
    reset() {
      clearNotice();
      loadSequences.clear();
      interactionsInitialized = false;
      cachedUrgentCount = 0;
      resetAlertDedup();
      streams.closeAll();
    }
  };
}
