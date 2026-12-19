import type { StoreContext, StoreSlice } from './context.js';
import type { ApiResults } from '../types/api.js';
import type { QueueEntry } from '../types/runtime.js';
import { activeAttentionKind } from '../thread-reducer.js';
import { api, ApiError } from '../api.js';
import { splitAttachmentMarkers } from '../lib/attachments/attachments.js';
import { writeDraft, DRAFT_STORAGE } from '../lib/drafts.js';
import { errorInfo } from '../lib/errors.js';
import { buildTakeBackDraftText, fetchQueuedDraft, locateQueueTarget } from '../lib/queue.js';
import { formatSkillPrefix } from '../lib/skills.js';
import { dismissDesktopAlert } from './shared.js';
import { applyPlanSnapshot, applyQueueSnapshot } from './session-snapshot.js';

type PendingKind = 'approval' | 'question';

function hasQueueSnapshot(data: unknown): data is ApiResults['queue'] {
  return Boolean(data && typeof data === 'object' && Array.isArray((data as { entries?: unknown }).entries));
}

/** 运行面板的数据同步：计划、队列、任务契约和上下文各自保留现有响应归属检查。 */
export function createRunStateActions({ set, get }: StoreContext): StoreSlice<'resolveApproval' | 'resolveApprovalWithTrust' | 'resolveApprovalWithRule' | 'answerQuestion' | 'loadPlan' | 'loadQueue' | 'mutateQueue' | 'setQueueHeld' | 'takeBackQueueItem' | 'steerQueueItem' | 'saveQueueItem' | 'removeQueueItem' | 'moveQueueItem' | 'loadTask' | 'saveTask' | 'refreshContext' | 'refreshActiveRun'> {
  let queueLoadSequence = 0;
  let queueHoldSequence = 0;
  let activeRunSequence = 0;

  function clearPendingEntry(
    kind: PendingKind,
    callId: string,
    sessionId: string | null,
    sessionEpoch: number,
    clearLocal: boolean
  ) {
    dismissDesktopAlert(`${kind}:${callId}`);
    set((draft) => {
      if (kind === 'approval') {
        draft.globalPendingApprovals = draft.globalPendingApprovals.filter((item) => item.callId !== callId);
      } else {
        draft.globalPendingQuestions = draft.globalPendingQuestions.filter((item) => item.callId !== callId);
      }
      if (!clearLocal || draft.sessionId !== sessionId || draft.sessionEpoch !== sessionEpoch) return;
      const map = kind === 'approval' ? draft.pendingApprovals : draft.pendingQuestions;
      if (map?.[callId]) {
        delete map[callId];
        draft.ui.attentionKind = activeAttentionKind(draft);
      }
    });
  }

  function handlePendingError(
    kind: PendingKind,
    callId: string,
    error: unknown,
    ctx: { sessionId: string | null; sessionEpoch: number; isBackground: boolean; hasEntry: boolean; staleNotice: string; failPrefix: string }
  ): false {
    const message = errorInfo(error).message;
    const stale = error instanceof ApiError && (error.status === 404 || error.status === 409);
    if (stale) {
      clearPendingEntry(kind, callId, ctx.sessionId, ctx.sessionEpoch, !ctx.isBackground);
      get().showNotice(ctx.staleNotice);
      return false;
    }
    const current = get().sessionId === ctx.sessionId && get().sessionEpoch === ctx.sessionEpoch;
    if (!ctx.isBackground && !current) return false;
    get().showNotice(ctx.failPrefix + message);
    if (ctx.hasEntry && current) {
      set((draft) => {
        const entry = (kind === 'approval' ? draft.pendingApprovals : draft.pendingQuestions)?.[callId];
        if (entry) {
          entry.busy = false;
          entry.error = message;
        }
      });
    }
    return false;
  }

  async function syncQueueResult(data: unknown, current: () => boolean): Promise<boolean> {
    if (!current()) return false;
    if (hasQueueSnapshot(data)) {
      queueLoadSequence++;
      set((draft) => { applyQueueSnapshot(draft, data); });
    } else {
      await get().loadQueue();
    }
    return current();
  }

  async function runOptimisticQueueMutation(
    applyOptimistic: (queue: string[], entries: QueueEntry[]) => void,
    request: (sessionId: string, revision: string | null) => Promise<unknown>,
    options: { failurePrefix: string; successNotice?: string; reloadSync?: boolean }
  ): Promise<boolean> {
    const { sessionId, sessionEpoch, queueRevision, queueBusy, queue, queueEntries } = get();
    if (!sessionId || queueBusy) return false;
    const prevQueue = [...queue];
    const prevEntries = [...queueEntries];
    const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
    set((draft) => {
      draft.queueBusy = true;
      applyOptimistic(draft.queue, draft.queueEntries);
    });
    try {
      const data = await request(sessionId, queueRevision);
      const ok = await syncQueueResult(data, current);
      if (ok && options.successNotice && current()) get().showNotice(options.successNotice);
      return ok;
    } catch (error) {
      if (current()) {
        set((draft) => {
          draft.queue = prevQueue;
          draft.queueEntries = prevEntries;
          draft.queueRevision = queueRevision;
        });
        get().showNotice(options.failurePrefix + errorInfo(error).message + '。');
        if (options.reloadSync) await get().loadQueue();
        else void get().loadQueue();
      }
      return false;
    } finally {
      if (current()) set((draft) => { draft.queueBusy = false; });
    }
  }

  return {
    /* ---------- 审批 / 仲裁 / 提问 ---------- */
    async resolveApproval(callId, approved, targetSessionId, reason, trustScope) {
      const { sessionId, sessionEpoch, pendingApprovals, globalPendingApprovals } = get();
      const entry = pendingApprovals[callId];
      if (entry?.busy) return false;
      const isBackground = Boolean(targetSessionId && targetSessionId !== sessionId);
      const hasGlobal = globalPendingApprovals.some((item) => item.callId === callId);
      if (!isBackground && !entry && !hasGlobal) return false;
      const domain = typeof entry?.structuredArgs?.browserDomain === 'string' ? entry.structuredArgs.browserDomain : '';
      if (entry) {
        set((draft) => {
          if (draft.pendingApprovals[callId]) {
            draft.pendingApprovals[callId].busy = true;
            draft.pendingApprovals[callId].error = '';
          }
        });
      }
      try {
        await api.approval(callId, approved, reason && reason.trim() ? reason.trim() : undefined, trustScope);
        clearPendingEntry('approval', callId, sessionId, sessionEpoch, !isBackground);
        if (approved && trustScope === 'session_domain' && domain) {
          get().showNotice(`已在本对话内允许访问 ${domain}`);
        } else if (approved && trustScope === 'always_domain' && domain) {
          get().showNotice(`已将 ${domain} 加入浏览器永久白名单`);
        } else if (approved && trustScope === 'always_hook') {
          get().showNotice('已批准本次执行，并将该工作区钩子加入信任列表');
        } else if (isBackground) {
          get().showNotice(approved ? '已在后台会话批准操作' : '已在后台会话拒绝操作');
        }
        return true;
      } catch (error) {
        return handlePendingError('approval', callId, error, {
          sessionId,
          sessionEpoch,
          isBackground,
          hasEntry: Boolean(entry),
          staleNotice: '该审批已过期或已被处理',
          failPrefix: '提交审批失败：'
        });
      }
    },

    /**
     * 「批准并信任」/「始终允许此工具」：先批准本次调用，再写信任。
     *
     * <p>批准失败就不写信任；批准成功但信任失败时，本次调用照常执行，只提示信任没有保存，
     * 不会出现“提示信任未生效、实际已落库”的误导。
     */
    async resolveApprovalWithTrust(callId, approved, trust) {
      const { sessionId, sessionEpoch, pendingApprovals } = get();
      const entry = pendingApprovals[callId];
      if (!sessionId || !entry || entry.busy) return;
      if (!approved) {
        await get().resolveApproval(callId, false);
        return;
      }
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      if (!(await get().resolveApproval(callId, true)) || !current()) return;
      try {
        await api.mcpTrust(sessionId, trust);
        if (current()) {
          get().showNotice('已批准本次调用，并记住该 MCP 信任');
          void get().loadCapabilities();
        }
      } catch (error) {
        if (!current()) return;
        get().showNotice('已批准本次调用，但信任没有保存：' + errorInfo(error).message);
        void get().loadCapabilities();
      }
    },

    async resolveApprovalWithRule(callId, rule) {
      const cleanRule = String(rule || '').trim();
      const { sessionId, sessionEpoch, pendingApprovals, workspace } = get();
      const entry = pendingApprovals[callId];
      if (!sessionId || !entry || entry.busy) return;
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      let ruleSaved = false;
      let ruleError = '';
      // 先原子写入受信任的工作区放行规则，再释放当前审批，确保当轮下一次工具调用立即命中规则、无并发覆盖竞态。
      if (cleanRule && workspace) {
        try {
          await api.appendAllowPermissionRule({ workspace, rule: cleanRule });
          ruleSaved = true;
        } catch (error) {
          ruleError = errorInfo(error).message || '无法连接服务';
        }
      }
      if (!current()) return;
      if (!(await get().resolveApproval(callId, true)) || !current()) return;
      if (cleanRule && workspace) {
        if (ruleSaved) {
          get().showNotice(`已批准并记住允许规则：${cleanRule}`);
        } else if (ruleError) {
          get().showNotice(`已批准本次操作，但保存规则失败：${ruleError}`);
        }
      }
    },

    async answerQuestion(callId, choice, targetSessionId) {
      const trimmed = String(choice || '').trim();
      if (!trimmed) {
        get().showNotice('请选择一个选项或输入内容');
        return false;
      }
      const { sessionId, sessionEpoch, pendingQuestions, globalPendingQuestions } = get();
      const resolvedSessionId = targetSessionId || sessionId;
      if (!resolvedSessionId) return false;
      const isBackground = resolvedSessionId !== sessionId;
      const entry = !isBackground ? pendingQuestions?.[callId] : null;
      if (entry?.busy) return false;
      const hasGlobal = globalPendingQuestions.some((item) => item.callId === callId);
      if (!isBackground && !entry && !hasGlobal) return false;
      if (entry) {
        set((draft) => {
          if (draft.pendingQuestions?.[callId]) {
            draft.pendingQuestions[callId].busy = true;
            draft.pendingQuestions[callId].error = '';
          }
        });
      }
      try {
        await api.answerQuestion(resolvedSessionId, callId, trimmed);
        clearPendingEntry('question', callId, sessionId, sessionEpoch, !isBackground);
        if (isBackground) get().showNotice('已在后台会话提交选择');
        return true;
      } catch (error) {
        return handlePendingError('question', callId, error, {
          sessionId,
          sessionEpoch,
          isBackground,
          hasEntry: Boolean(entry),
          staleNotice: '该提问已超时或已被回答',
          failPrefix: '提交选择失败：'
        });
      }
    },

    /* ---------- 计划 / 队列 / 契约 / 上下文 ---------- */
    async loadPlan({ strict = false } = {}) {
      const { sessionId, sessionEpoch } = get();
      if (!sessionId) {
        return;
      }
      try {
        const data = await api.plan(sessionId);
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        if (Array.isArray(data?.plan) && data.plan.length) {
          set((draft) => {
            applyPlanSnapshot(draft, data.plan);
          });
        }
      } catch (error) { if (strict) throw error; /* 计划恢复失败不影响对话 */ }
    },

    async loadQueue({ strict = false } = {}) {
      const { sessionId, sessionEpoch } = get();
      if (!sessionId) return;
      const request = ++queueLoadSequence;
      try {
        const data = await api.queue(sessionId);
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch || request !== queueLoadSequence) return;
        set((draft) => { applyQueueSnapshot(draft, data); });
      } catch (error) { if (strict) throw error; /* 队列读取失败不阻塞 */ }
    },

    /** 暂停/恢复队列：服务端持久化，切换会话或重开后仍保持。 */
    async setQueueHeld(held) {
      const { sessionId, sessionEpoch } = get();
      if (!sessionId || get().queueHolding) return false;
      const request = ++queueHoldSequence;
      set((draft) => { draft.queueHolding = true; });
      try {
        const data = await api.holdQueue(sessionId, held);
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch || request !== queueHoldSequence) return false;
        set((draft) => { applyQueueSnapshot(draft, data); });
        return true;
      } catch (error) {
        if (get().sessionId === sessionId && get().sessionEpoch === sessionEpoch) {
          get().showNotice('切换队列状态失败：' + errorInfo(error).message + '。队列状态没有变，可以再试一次。');
        }
        return false;
      } finally {
        if (get().sessionId === sessionId && get().sessionEpoch === sessionEpoch) set((draft) => { draft.queueHolding = false; });
      }
    },

    /**
     * 收回排队消息：纯文本直接 0ms 乐观放回输入框并移出队列、单次 DELETE 对账；
     * 带附件的消息先确保附件读取成功再移出，避免附件失败时丢失排队项。
     */
    async takeBackQueueItem(index) {
      const { sessionId, sessionEpoch, queueEntries, queue, queueRevision } = get();
      if (!sessionId || get().queueTakingBack || get().queueBusy) return false;
      const entry = queueEntries[index];
      if (!entry) return false;
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      const rawText = entry.text ?? entry.content ?? '';
      const spoken = splitAttachmentMarkers(rawText);
      const hasAttachment = (Array.isArray(entry.attachments) && entry.attachments.length > 0) || spoken.files.length > 0;
      set((draft) => { draft.queueTakingBack = true; });
      try {
        let restored;
        if (hasAttachment) {
          try {
            restored = await fetchQueuedDraft(sessionId, entry);
          } catch (error) {
            if (current()) get().showNotice('收回排队消息失败：' + errorInfo(error).message + '；消息仍在队列中。');
            return false;
          }
          if (!current()) return false;
        } else {
          restored = { text: spoken.body, files: [], imagePositions: [] };
        }
        const prevQueue = [...queue];
        const prevEntries = [...queueEntries];
        const bridge = get().composerApi;
        const existingText = bridge ? bridge.getText() : '';
        const prevAttachmentIds = new Set(bridge?.attachmentIds?.() || []);
        const skillCommand = formatSkillPrefix(entry.skill, get().skills);
        const nextText = buildTakeBackDraftText(existingText, restored.text, skillCommand);
        const prevExecutionMode = get().ui.executionMode;

        // 0ms 乐观更新：先放回输入框（含斜杠芯片与附件快照落盘）并移出列表，后端仅发 1 次 DELETE 并直接消费最新队列快照
        set((draft) => {
          draft.queueBusy = true;
          draft.queueEntries.splice(index, 1);
          draft.queue.splice(index, 1);
          if (draft.ui.queueEdit) draft.ui.queueEdit = null;
        });
        const nextMode = entry.mode === 'plan' || entry.mode === 'act' ? entry.mode : undefined;
        if (bridge) {
          if (bridge.hydrateMessageDraft) {
            bridge.hydrateMessageDraft({
              text: nextText,
              attachments: restored.files,
              merge: false,
              preserveAttachments: true,
              executionMode: nextMode
            });
          } else {
            if (nextText !== existingText) {
              if (bridge.replaceText) bridge.replaceText(nextText);
              else bridge.setText(nextText);
            }
            if (restored.files.length) bridge.insertAttachments?.(restored.files);
            if (nextMode) get().setUi({ executionMode: nextMode });
            writeDraft(DRAFT_STORAGE, sessionId, bridge.getText());
            bridge.focus?.();
          }
        }
        try {
          const data = await api.deleteQueueItem(sessionId, index, queueRevision);
          if (!current()) return false;
          if (hasQueueSnapshot(data)) {
            queueLoadSequence++;
            set((draft) => { applyQueueSnapshot(draft, data); });
          }
          const details: string[] = [];
          if (entry.mode === 'plan') details.push('分析模式');
          if (skillCommand) details.push(skillCommand);
          if (restored.files.length) details.push(`含 ${restored.files.length} 个附件`);
          get().showNotice(bridge
            ? '已放回输入框' + (details.length ? `（${details.join('，')}）` : '')
            : '输入框暂不可用，排队消息已移除；请检查草稿或历史。');
          return Boolean(bridge);
        } catch (error) {
          if (!current()) return false;
          const stale = error instanceof ApiError && (error.status === 404 || error.status === 409);
          // 若用户尚未继续改输入框，回滚乐观写入的文本、附件与模式
          const untouchedText = bridge && bridge.getText() === nextText;
          if (bridge && untouchedText) {
            if (!prevAttachmentIds.size && !existingText.trim()) {
              bridge.clearIfMatching?.(nextText);
            } else if (nextText !== existingText) {
              if (bridge.replaceText) bridge.replaceText(existingText);
              else bridge.setText(existingText);
              writeDraft(DRAFT_STORAGE, sessionId, existingText);
            }
          }
          if (nextMode) get().setUi({ executionMode: prevExecutionMode });
          if (stale) {
            get().showNotice('这条排队消息已经开始或已被移除，已同步最新队列。');
            void get().loadQueue();
          } else {
            set((draft) => {
              draft.queue = prevQueue;
              draft.queueEntries = prevEntries;
              draft.queueRevision = queueRevision;
            });
            get().showNotice('收回排队消息失败：' + errorInfo(error).message + '；消息仍在队列中。');
          }
          return false;
        } finally {
          if (current()) set((draft) => { draft.queueBusy = false; });
        }
      } finally {
        if (current()) set((draft) => { draft.queueTakingBack = false; });
      }
    },

    async mutateQueue(operation, failure) {
      const { sessionId, sessionEpoch, queueRevision, queueBusy } = get();
      if (!sessionId || queueBusy) return false;
      set(draft => { draft.queueBusy = true; });
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      try {
        const data = await operation(sessionId, queueRevision);
        return await syncQueueResult(data, current);
      } catch (error) {
        if (current()) {
          get().showNotice(failure + errorInfo(error).message + '。队列没有变，可以再试一次。');
          await get().loadQueue();
        }
        return false;
      } finally {
        if (current()) set(draft => { draft.queueBusy = false; });
      }
    },

    async steerQueueItem(index) {
      const { runId, running, queueEntries } = get();
      if (!running || !runId || index < 0 || index >= queueEntries.length) return false;
      return runOptimisticQueueMutation(
        (queue, entries) => {
          entries.splice(index, 1);
          queue.splice(index, 1);
        },
        (id, revision) => api.steerQueueItem(id, index, { runId, revision }),
        { failurePrefix: '立即发送失败：', successNotice: '已插队到当前任务处理。', reloadSync: true }
      );
    },
    async saveQueueItem(target, text, requirements) {
      if (!text?.trim()) { get().showNotice('排队消息不能为空'); return false; }
      const { sessionId, sessionEpoch } = get();
      if (!sessionId) return false;
      const index = locateQueueTarget(get().queueEntries, target);
      if (index < 0) {
        await get().loadQueue();
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return false;
      }
      const resolvedIndex = locateQueueTarget(get().queueEntries, target);
      if (resolvedIndex < 0) {
        get().showNotice('原来的排队消息已被发送、删除或修改，本次没有保存。输入仍保留，可复制后重新选择目标。');
        return false;
      }
      return get().mutateQueue((id, revision) => api.updateQueueItem(id, resolvedIndex, {
        content: text, revision, constraints: requirements?.constraints, acceptance: requirements?.acceptance
      }), '修改排队消息失败：');
    },
    async removeQueueItem(index) {
      if (index < 0 || index >= get().queueEntries.length) return false;
      return runOptimisticQueueMutation(
        (queue, entries) => {
          entries.splice(index, 1);
          queue.splice(index, 1);
        },
        (id, revision) => api.deleteQueueItem(id, index, revision),
        { failurePrefix: '删除排队消息失败：' }
      );
    },
    async moveQueueItem(from, to) {
      const len = get().queueEntries.length;
      if (from < 0 || from >= len || to < 0 || to >= len || from === to) return false;
      return runOptimisticQueueMutation(
        (queue, entries) => {
          const [entry] = entries.splice(from, 1);
          if (entry) entries.splice(to, 0, entry);
          if (from < queue.length) {
            const [raw] = queue.splice(from, 1);
            queue.splice(to, 0, raw ?? '');
          }
        },
        (id, revision) => api.moveQueueItem(id, from, to, revision),
        { failurePrefix: '调整顺序失败：', reloadSync: true }
      );
    },

    async loadTask({ strict = false } = {}) {
      const { sessionId, sessionEpoch } = get();
      if (!sessionId) {
        return;
      }
      try {
        const task = await api.task(sessionId);
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        if (get().taskDirty || get().taskBusy) return;
        set((draft) => {
          if (JSON.stringify(draft.task) !== JSON.stringify(task)) {
            draft.task = task;
            draft.taskDirty = false;
          }
        });
      } catch (error) { if (strict) throw error; /* 契约读取失败不阻塞 */ }
    },

    async saveTask(constraints, acceptance) {
      const { sessionId, sessionEpoch, taskDraftRevision, taskBusy } = get();
      if (!sessionId || taskBusy) return;
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      set((draft) => { draft.taskBusy = true; });
      try {
        const task = await api.saveTask(sessionId, { constraints, acceptance });
        if (!current()) return;
        set((draft) => {
          // 保存期间用户仍可继续输入，旧请求不能覆盖新草稿或清掉未保存标记。
          if (draft.taskDraftRevision === taskDraftRevision) {
            draft.task = task;
            draft.taskDirty = false;
          }
        });
        get().showNotice(get().taskDirty ? '已保存提交时的任务契约，后续修改尚未保存' : '任务契约已保存');
      } catch (error) {
        if (current()) get().showNotice('保存失败：' + errorInfo(error).message);
      } finally {
        if (current()) set((draft) => { draft.taskBusy = false; });
      }
    },

    async refreshContext({ strict = false } = {}) {
      const { sessionId, sessionEpoch } = get();
      if (!sessionId) {
        return;
      }
      try {
        const contextStatus = await api.context(sessionId);
        if (get().sessionId !== sessionId || get().sessionEpoch !== sessionEpoch) return;
        set((draft) => { draft.contextStatus = contextStatus; });
      } catch (error) { if (strict) throw error; /* 上下文读取失败不阻塞 */ }
    },

    async refreshActiveRun() {
      const { sessionId, sessionEpoch, thread, running, runId } = get();
      if (!sessionId) {
        return;
      }
      const request = ++activeRunSequence;
      const cursor = thread.cursor;
      try {
        const active = await api.activeRun(sessionId);
        const current = get();
        // 查询开始后的正式事件或新操作拥有更新的状态，旧快照不能复活已结束的运行。
        if (request !== activeRunSequence || current.sessionId !== sessionId || current.sessionEpoch !== sessionEpoch
            || current.thread.cursor !== cursor || current.running !== running || current.runId !== runId) return;
        if (active?.runId) {
          set((draft) => {
            draft.running = true;
            draft.runId = active.runId;
          });
        }
      } catch { /* 无活跃 run */ }
    }
  };
}
