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
  clearNotice: () => void;
  takeNoticeCallback: () => (() => unknown) | null;
  updateInteractionTracking: (urgentCount: number) => { prevCount: number; wasInitialized: boolean };
  reset: () => void;
}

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
  const loadSequences = new Map<string, number>();
  let interactionsInitialized = false;
  let cachedUrgentCount = 0;

  function clearNotice() {
    noticeCallback = null;
    if (noticeTimer !== undefined) {
      clearTimeout(noticeTimer);
      noticeTimer = undefined;
    }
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
      noticeTimer = setTimeout(() => {
        noticeTimer = undefined;
        onExpire();
      }, durationMs);
      unrefTimer(noticeTimer);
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
