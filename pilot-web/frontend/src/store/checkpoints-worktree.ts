import type { StoreContext, StoreSlice } from './context.js';
import type * as S from '../types/server.js';
import type { ThreadRow, UserRow } from '../types/thread.js';
import { api } from '../api.js';
import { setWorkbenchIdeMode } from '../lib/navigation.js';
import { splitAttachmentMarkers } from '../lib/attachments/attachments.js';
import { errorInfo } from '../lib/errors.js';
import { fetchMessageDraft, type FetchedMessageDraft } from '../lib/queue.js';
import { resetFilePreview } from './sessions.js';
import { requireData } from './shared.js';

function randomOperationId(): string | undefined {
  if (typeof globalThis.crypto?.getRandomValues !== 'function') return undefined;
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, '0')).join('');
}

function restoreNoticeText(mode: string, force: boolean, restoredFiles = 0, failedNames: readonly string[] = []): string {
  if (mode === 'code') {
    return force ? '代码已强制回退（已自动保存撤销点），对话保留' : '代码已回退，对话保留';
  }
  let base = '代码与对话都已回退，原消息已回填到输入框';
  if (mode === 'conversation') base = '对话已回退，原消息已回填到输入框';
  else if (force) base = '代码与对话已回退（已自动保存撤销点），原消息已回填到输入框';
  const extras: string[] = [];
  if (restoredFiles > 0) extras.push(`含 ${restoredFiles} 个附件`);
  if (failedNames.length > 0) extras.push(`另有 ${failedNames.length} 个旧附件未能读取：${failedNames.join('、')}`);
  return extras.length ? `${base}（${extras.join('；')}）` : base;
}

function findCheckpointRow(rows: readonly ThreadRow[] | null | undefined, sequence: number): UserRow | null {
  return (rows || []).find((item): item is UserRow => item.type === 'user' && item.sequence === sequence) || null;
}

function rowHasMedia(row: UserRow | null): boolean {
  if (!row) return false;
  return Boolean(row.attachments?.length || splitAttachmentMarkers(row.text || '').files.length);
}

export function createCheckpointWorktreeActions({ set, get }: StoreContext): StoreSlice<
  | 'compactContext'
  | 'openCheckpoint'
  | 'restoreCheckpoint'
  | 'undoRestoreCheckpoint'
  | 'forkCheckpoint'
  | 'summarizeFromCheckpoint'
  | 'switchWorkspace'
  | 'openWorktree'
  | 'handoffWorktree'
> {
  return {
    async compactContext(focus?: string) {
      const { sessionId, sessionEpoch } = get();
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      if (!sessionId || get().compactingContext) return false;
      set((draft) => { draft.compactingContext = true; });
      try {
        await api.compactContext(sessionId, focus);
        if (current()) {
          await get().refreshContext();
          return true;
        }
        return false;
      } catch (error) {
        if (current()) get().showNotice('压缩失败：' + errorInfo(error).message);
        return false;
      } finally {
        if (current()) set((draft) => { draft.compactingContext = false; });
      }
    },

    /* ---------- 检查点 ---------- */
    async openCheckpoint(sequence) {
      const { sessionId } = get();
      if (!sessionId) return;
      set((draft) => { draft.ui.checkpointDialog = { sequence, loading: true }; });
      const pending = get().ui.checkpointDialog;
      try {
        const info = await api.checkpoints(sessionId, sequence);
        if (get().ui.checkpointDialog !== pending || get().sessionId !== sessionId) return;
        set((draft) => { draft.ui.checkpointDialog = { sequence, loading: false, info }; });
      } catch (error) {
        if (get().ui.checkpointDialog !== pending || get().sessionId !== sessionId) return;
        set((draft) => { draft.ui.checkpointDialog = null; });
        get().showNotice('读取检查点失败：' + errorInfo(error).message);
      }
    },

    async restoreCheckpoint(sequence, mode, revision, force = false) {
      const { sessionId, sessionEpoch } = get();
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      if (!sessionId) return;
      if (!['code', 'conversation', 'both'].includes(mode)) {
        get().showNotice('请选择回退范围');
        return;
      }
      set((draft) => {
        draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), sequence, applying: true, error: '' };
      });
      const pending = get().ui.checkpointDialog;
      const ownsDialog = () => current() && get().ui.checkpointDialog === pending;
      try {
        // 仅当目标消息确实包含图片/文件时才先于回退预取附件；纯文本保持同步发起请求无额外微任务。
        const targetRow = mode !== 'code' ? findCheckpointRow(get().thread.rows, sequence) : null;
        const prefetched: FetchedMessageDraft | null = rowHasMedia(targetRow) && targetRow
          ? await fetchMessageDraft(
            sessionId,
            { text: targetRow.text, attachments: targetRow.attachments },
            { allowPartial: true, idPrefix: 'rewind' }
          )
          : null;
        if (!ownsDialog()) return;
        const result = await api.restoreCheckpoint(sessionId, {
          sequence,
          mode,
          revision,
          operationId: randomOperationId(),
          force,
        });
        if (!ownsDialog()) return;
        if (!result?.applied) {
          const code: Partial<S.RunSnapshotServiceRollbackReport> & { unavailable?: string[] } = result?.code || {};
          const reason = [
            code.conflicts?.length ? `检测到后续修改：${code.conflicts.join('、')}` : '',
            code.failed?.length ? `写入失败：${code.failed.join('、')}` : '',
            code.unavailable?.length ? code.unavailable.join('；') : '',
          ].filter(Boolean).join('；') || '回退未完成，请刷新后重试';
          set((draft) => {
            draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: reason };
          });
          return;
        }
        set((draft) => { draft.ui.checkpointDialog = null; });
        const restoredFiles = prefetched?.files || [];
        const failedNames = prefetched?.failedNames || [];
        const noticeText = restoreNoticeText(mode, force, restoredFiles.length, failedNames);
        const undoToken = result.undoToken || undefined;
        get().showNotice(noticeText, undoToken ? {
          label: '撤销本次回退',
          durationMs: 12000,
          onAction: () => void get().undoRestoreCheckpoint(undoToken),
        } : undefined);
        if (!await get().activate(sessionId)) return;
        // 回退后把原消息（含斜杠指令胶囊、图片与文件附件）放回输入框，用户改一改就能重发（只撤代码时不动草稿）
        if (mode !== 'code') {
          const restoredText = prefetched ? prefetched.text : splitAttachmentMarkers(result.input || '').body;
          const composer = get().composerApi;
          if (composer && (restoredText || restoredFiles.length)) {
            if (composer.hydrateMessageDraft) {
              composer.hydrateMessageDraft({ text: restoredText, attachments: restoredFiles, merge: true });
            } else {
              if (restoredText) {
                if (composer.getText().trim()) composer.appendText(`\n\n${restoredText}`);
                else composer.setText(restoredText);
              }
              if (restoredFiles.length) composer.insertAttachments?.(restoredFiles);
              composer.focus();
            }
          }
        }
      } catch (error) {
        if (!ownsDialog()) return;
        set((draft) => {
          draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: errorInfo(error).message };
        });
      }
    },

    async undoRestoreCheckpoint(token) {
      const { sessionId } = get();
      if (!sessionId) return;
      try {
        const result = await api.undoRestoreCheckpoint(sessionId, { token, operationId: randomOperationId() });
        get().showNotice(result?.message || '已撤销上次代码回退');
        void get().loadChanges();
      } catch (error) {
        get().showNotice('撤销回退失败：' + errorInfo(error).message);
      }
    },

    async forkCheckpoint(sequence, revision) {
      const { sessionId, sessionEpoch } = get();
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      if (!sessionId) return;
      set((draft) => {
        draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), sequence, applying: true, error: '' };
      });
      const pending = get().ui.checkpointDialog;
      const ownsDialog = () => current() && get().ui.checkpointDialog === pending;
      try {
        const targetRow = findCheckpointRow(get().thread.rows, sequence);
        const prefetched: FetchedMessageDraft | null = rowHasMedia(targetRow) && targetRow
          ? await fetchMessageDraft(
            sessionId,
            { text: targetRow.text, attachments: targetRow.attachments },
            { allowPartial: true, idPrefix: 'rewind' }
          )
          : null;
        if (!ownsDialog()) return;
        const session = requireData(await api.forkCheckpoint(sessionId, { sequence, revision }));
        await get().loadSessions();
        if (!ownsDialog()) return;
        set((draft) => { draft.ui.checkpointDialog = null; });
        if (!await get().activate(session.sessionId)) return;
        const restoredText = prefetched ? prefetched.text : splitAttachmentMarkers(session.input || '').body;
        const restoredFiles = prefetched?.files || [];
        const composer = get().composerApi;
        if (composer && (restoredText || restoredFiles.length)) {
          if (composer.hydrateMessageDraft) {
            composer.hydrateMessageDraft({ text: restoredText, attachments: restoredFiles, merge: false });
          } else {
            if (restoredText) composer.setText?.(restoredText);
            if (restoredFiles.length) composer.insertAttachments?.(restoredFiles);
            composer.focus?.();
          }
        }
        get().showNotice(
          session.worktreeBranch
            ? `已创建独立分支 ${session.worktreeBranch}，原聊天与原目录均不受影响${restoredFiles.length ? `（已回填 ${restoredFiles.length} 个附件）` : ''}`
            : `已创建对话分支，原聊天保留${restoredFiles.length ? `（已回填 ${restoredFiles.length} 个附件）` : ''}`,
          {
            label: '并排对照原对话',
            onAction: () => {
              if (get().ui.ideMode) setWorkbenchIdeMode(false);
              get().setUi({ splitCompareSessionId: sessionId });
            },
          },
        );
      } catch (error) {
        if (!ownsDialog()) return;
        set((draft) => {
          draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: errorInfo(error).message };
        });
      }
    },

    async summarizeFromCheckpoint(sequence, revision, focus) {
      const { sessionId, sessionEpoch } = get();
      if (!sessionId) return false;
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      set((draft) => {
        if (draft.ui.checkpointDialog) {
          draft.ui.checkpointDialog = { ...draft.ui.checkpointDialog, applying: true, error: '' };
        }
      });
      const pendingDialog = get().ui.checkpointDialog;
      try {
        const result = requireData(await api.summarizeCheckpoint(sessionId, {
          sequence,
          revision,
          ...(focus?.trim() ? { focus: focus.trim() } : {}),
        }));
        if (!current()) return false;
        set((draft) => {
          draft.ui.checkpointDialog = null;
          draft.ui.rewindMenuOpen = false;
        });
        await get().loadHistory();
        void get().refreshContext();
        if (!current()) return false;
        const summaryMsg = result?.message?.trim()
          || (result?.compacted
            ? `已从该消息起生成摘要，覆盖 ${result.coveredMessages} 条消息（${result.tokensBefore} -> ${result.tokensAfter} tokens）`
            : '该位置之后暂无可摘要的对话内容');
        get().showNotice(summaryMsg);
        return Boolean(result?.compacted);
      } catch (error) {
        if (current() && pendingDialog && get().ui.checkpointDialog === pendingDialog) {
          set((draft) => {
            draft.ui.checkpointDialog = { ...(draft.ui.checkpointDialog || {}), applying: false, error: errorInfo(error).message };
          });
        } else {
          get().showNotice('生成摘要失败：' + errorInfo(error).message);
        }
        return false;
      }
    },

    /* ---------- 工作区 / worktree ---------- */
    async switchWorkspace(workspace, { throwOnError = false } = {}) {
      const { sessionId, sessionEpoch } = get();
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      if (!sessionId) {
        set((draft) => {
          draft.workspace = workspace;
          draft.draftSession = { projectId: draft.draftSession?.projectId || null, ...draft.draftSession, workspace };
          draft.fileIndex = { items: [], sessionId: null, loading: false };
          resetFilePreview(draft);
        });
        void get().refreshMemoryDraftCount(workspace);
        return;
      }
      try {
        await api.switchWorkspace(sessionId, workspace);
        if (current()) await get().activate(sessionId);
      } catch (error) {
        if (current()) get().showNotice('切换文件夹失败：' + errorInfo(error).message);
        if (throwOnError) throw error;
      }
    },

    /**
     * 在独立 worktree 里开新对话（旧版 openWorktree）。
     *
     * @param branch 从哪条分支检出；留空用当前分支。分支名由菜单里的输入框给出，
     *               不再用 window.prompt——内嵌 webview 里它会被直接吞掉
     */
    async openWorktree(branch = '', includeUncommitted = true) {
      const state = get();
      if (!state.workspace) {
        state.showNotice('先选定一个 git 仓库目录');
        return;
      }
      const current = () => get().sessionId === state.sessionId && get().sessionEpoch === state.sessionEpoch && get().workspace === state.workspace;
      try {
        const opened = await api.worktrees({ workspace: state.workspace, branch, projectId: state.currentProjectId, includeUncommitted });
        await get().loadSessions();
        if (!current()) return;
        if (opened?.sessionId) {
          if (!await get().activate(opened.sessionId)) return;
        }
        const label = opened?.worktreeBranch || opened?.branch || branch || '当前分支';
        get().showNotice(`已建立独立分支 ${label}${opened?.carriedUncommitted ? '（已带入当前未提交改动）' : ''}`);
      } catch (error) {
        if (current()) get().showNotice('建立 worktree 失败：' + errorInfo(error).message);
      }
    },

    /** 把 worktree 里的改动交回本地：默认三方合并，遇到同行冲突时让用户确认是否写入冲突标记以便解决。 */
    async handoffWorktree(options) {
      const { sessionId, sessionEpoch } = get();
      const current = () => get().sessionId === sessionId && get().sessionEpoch === sessionEpoch;
      if (!sessionId) { return; }
      const opts = { threeWay: true, allowConflicts: false, cleanup: true, deleteBranch: true, verifyAfterHandoff: false, ...options };
      const applyResult = async (handed: Awaited<ReturnType<typeof api.worktreeHandoff>>) => {
        if (!current()) { await get().loadSessions(); return; }
        set((draft) => {
          draft.workspace = handed?.workspace || draft.workspace;
          const listed = draft.sessions.find((item) => item.id === sessionId);
          if (listed) { listed.workspace = draft.workspace; }
        });
        await get().loadSessions();
        if (current()) {
          get().showNotice(handed?.note || 'worktree 改动已交回本地');
          void get().loadChanges();
        }
      };
      try {
        const handed = await api.worktreeHandoff(sessionId, opts);
        await applyResult(handed);
        if (current() && opts.verifyAfterHandoff && handed && !(handed.conflictedFiles?.length)) {
          void get().submitInput('请核对刚刚从独立 Worktree 三方合入主工作区的全部改动，运行对应的编译与联调测试确认无回归。');
        }
      } catch (error) {
        const message = errorInfo(error).message || '未知错误';
        if (current() && opts.threeWay && !opts.allowConflicts && message.includes('三方合并存在冲突')) {
          const allow = await get().askConfirm({
            title: '存在合并冲突',
            message: `${message}\n\n是否改用三方合并并保留冲突标记（<<<<<<<），随后在对话中直接让 AI 帮你解决冲突并重跑测试？`,
            confirmText: '写入冲突标记并交回',
          });
          if (!allow || !current()) return;
          try {
            const merged = await api.worktreeHandoff(sessionId, { ...opts, allowConflicts: true, cleanup: false, deleteBranch: false });
            await applyResult(merged);
            const conflicted = merged?.conflictedFiles || [];
            // 上一步用户已经同意“写入冲突标记并交回 AI”，这里直接交给 AI，不再重复确认
            if (current() && conflicted.length > 0) {
              void get().submitInput(`请逐一读取包含 Git 三方冲突标记的文件（${conflicted.join('、')}），结合双边意图正确消解全部冲突标记并运行相关测试验证。`);
            }
          } catch (retryError) {
            if (current()) get().showNotice('交回失败：' + errorInfo(retryError).message);
          }
          return;
        }
        if (current()) get().showNotice('交回失败：' + message);
      }
    },
  };
}
