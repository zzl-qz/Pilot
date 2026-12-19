import type { StoreContext, StoreSlice } from './context.js';
import { api } from '../api.js';
import { errorInfo, humanizeError } from '../lib/errors.js';
import { broadcastSessionsChanged, buildOutgoingMessagePayload } from '../lib/submission-ux.js';
import { submissions, type SubmissionOperation } from '../lib/submissions.js';

const CONTROL_RECONCILE_MS = 4000;

/** 运行入口统一沿用提交回执；控制请求只更新发起时的会话与运行。 */
export function createRunControlActions({ set, get }: StoreContext): StoreSlice<'steer' | 'pauseRun' | 'cancelRun' | 'continueRun' | 'resendMessage' | 'regenerate'> {
  let continuing = false;
  let regenerating = false;
  const controlTimers: Partial<Record<'pausing' | 'cancelling', ReturnType<typeof setTimeout>>> = {};

  const clearControlTimer = (busy: 'pausing' | 'cancelling') => {
    const timer = controlTimers[busy];
    if (timer !== undefined) {
      clearTimeout(timer);
      delete controlTimers[busy];
    }
  };

  const reconcileAfterStop = async (
    sessionId: string,
    sessionEpoch: number,
    runId: string,
    unlockOnActive: 'pausing' | 'cancelling' | null
  ) => {
    const isSame = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch && get().runId === runId;
    if (!isSame()) return;
    try {
      const active = await api.activeRun(sessionId);
      if (!isSame()) return;
      if (!active?.runId) {
        set((draft) => {
          draft.running = false;
          draft.runId = null;
          draft.cancelling = false;
          draft.pausing = false;
        });
        if (get().ui.connection.status === 'error') {
          get().connectSse(sessionId, get().thread.cursor);
        }
        return;
      }
      if (unlockOnActive === 'cancelling' && active.runId === runId) {
        // 超过预期时间服务端仍在收尾时解锁取消按钮，允许用户再次触发中止。
        set((draft) => { draft.cancelling = false; });
      }
    } catch {
      if (isSame() && unlockOnActive) {
        set((draft) => { draft[unlockOnActive] = false; });
      }
    }
  };

  const scheduleControlReconcile = (
    sessionId: string,
    sessionEpoch: number,
    runId: string,
    busy: 'pausing' | 'cancelling'
  ) => {
    clearControlTimer(busy);
    const timer = setTimeout(() => {
      delete controlTimers[busy];
      if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch || get().runId !== runId || !get()[busy]) {
        return;
      }
      void reconcileAfterStop(sessionId, sessionEpoch, runId, busy);
    }, CONTROL_RECONCILE_MS);
    const timerHandle: unknown = timer;
    if (typeof timerHandle === 'object' && timerHandle !== null && 'unref' in timerHandle) {
      const unref = (timerHandle as { unref?: unknown }).unref;
      if (typeof unref === 'function') unref.call(timerHandle);
    }
    controlTimers[busy] = timer;
  };

  const requestStop = async (
    busy: 'pausing' | 'cancelling',
    label: string,
    request: (runId: string) => Promise<unknown>
  ) => {
    const { runId, sessionId, sessionEpoch } = get();
    if (!runId || get()[busy]) return;
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch && get().runId === runId;
    set((draft) => { draft[busy] = true; });
    try {
      await request(runId);
      if (!current()) return;
      if (!get().running) {
        // 结束事件已在控制响应前到达时立即复位忙碌态，不再空等。
        clearControlTimer(busy);
        set((draft) => { draft[busy] = false; });
        return;
      }
      if (sessionId) scheduleControlReconcile(sessionId, sessionEpoch, runId, busy);
    } catch (error) {
      if (!current()) return;
      clearControlTimer(busy);
      set((draft) => { draft[busy] = false; });
      if (errorInfo(error).status === 404 && sessionId) {
        // 服务端已经结束该运行但尾事件尚未落盘时，主动对账而不是误报失败。
        void reconcileAfterStop(sessionId, sessionEpoch, runId, null);
        return;
      }
      get().showNotice(`${label}失败：` + humanizeError(error).message);
    }
  };

  const markAcceptedRun = (sessionId: string, sessionEpoch: number, acceptedRunId: string | null | undefined) => {
    if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch || !acceptedRunId) return;
    set((draft) => {
      draft.runId = acceptedRunId;
      draft.running = true;
      draft.runStartedAt = Date.now();
      draft.lastOutcome = '';
      draft.cancelling = false;
      draft.pausing = false;
    });
    if (get().ui.connection.status === 'error') {
      get().connectSse(sessionId, get().thread.cursor);
    }
  };

  const action = async (sessionId: string, content: string, operation: SubmissionOperation) => {
    const epoch = get().sessionEpoch;
    const result = await submissions.submit(sessionId, { content }, () => get().sessionId === sessionId && get().sessionEpoch === epoch && get().modelReady(), operation);
    if (result.state !== 'accepted') get().showNotice(result.message || '提交已取消，当前内容已保留。');
    return result.state === 'accepted';
  };
  return {
    async steer(text, attachments) {
      if (attachments?.length) {
        get().showNotice('请将带附件的消息加入队列，再点击该消息的‘引导’。');
        return false;
      }
      const { sessionId, runId, sessionEpoch } = get();
      if (!sessionId) return false;
      set(draft => { draft.steering = true; });
      try {
        return await action(sessionId, text, async requestId => {
          const response = await api.steer(sessionId, { content: text, runId }, requestId);
          return response ? { sessionId, runId: runId || '' } : null;
        });
      } finally {
        if (get().sessionId === sessionId && get().sessionEpoch === sessionEpoch) set(draft => { draft.steering = false; });
      }
    },

    async pauseRun() {
      await requestStop('pausing', '暂停', runId => api.pauseRun(runId));
    },

    async cancelRun() {
      await requestStop('cancelling', '取消', runId => api.cancelRun(runId));
    },

    async continueRun() {
      const { sessionId, running, sessionEpoch } = get();
      if (!sessionId || running || continuing || !get().modelReady()) return false;
      continuing = true;
      try {
        const result = await submissions.submit(
          sessionId,
          { content: '继续运行当前任务' },
          () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch && get().modelReady(),
          requestId => api.continueRun(sessionId, requestId)
        );
        if (result.state !== 'accepted') {
          get().showNotice(result.message || '提交已取消，当前内容已保留。');
          return false;
        }
        markAcceptedRun(sessionId, sessionEpoch, result.response?.runId);
        return true;
      } finally {
        continuing = false;
      }
    },

    async resendMessage(sequence, text, attachments, imagePositions) {
      if (!get().modelReady()) return false;
      const { sessionId } = get();
      if (!sessionId) return false;
      const trimmed = String(text || '').trim();
      const hasAttachments = Boolean(attachments?.length);
      if (!trimmed && !hasAttachments) return false;
      let limits = get().settingsData?.attachmentLimits;
      if (hasAttachments && !limits) {
        try {
          const settings = get().settingsData || await api.settings();
          limits = settings?.attachmentLimits;
        } catch (error) {
          get().showNotice('无法发送附件：' + humanizeError(error).message);
          return false;
        }
      }
      const prepared = buildOutgoingMessagePayload({
        text,
        attachments,
        imagePositions,
        skills: get().skills,
        executionMode: get().ui.executionMode === 'plan' ? 'plan' : 'act',
        reasoningEffort: get().ui.reasoningEffort,
        attachmentLimits: limits
      });
      if (!prepared.ok) {
        get().showNotice(prepared.notice);
        return false;
      }
      const { body } = prepared.value;
      const payload = { sequence, ...body };
      const ok = await action(sessionId, body.content || '附件消息', requestId => api.resend(sessionId, payload, requestId));
      if (ok) broadcastSessionsChanged();
      return ok;
    },

    async regenerate() {
      const { sessionId, running, sessionEpoch } = get();
      if (!sessionId || running || regenerating || !get().modelReady()) return;
      regenerating = true;
      try {
        const result = await submissions.submit(sessionId, { content: '重新生成上一轮回复' },
          () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch && get().modelReady(),
          async requestId => {
            const response = await api.regenerate(sessionId, requestId);
            return response?.runId ? { sessionId, runId: response.runId } : null;
          });
        if (result.state !== 'accepted') {
          if (result.message) get().showNotice(result.message);
          return;
        }
        markAcceptedRun(sessionId, sessionEpoch, result.response?.runId);
      } finally { regenerating = false; }
    },

  };
}
