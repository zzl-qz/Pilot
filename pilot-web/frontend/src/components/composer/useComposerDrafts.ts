import { useEffect, useRef, type RefObject } from 'react';
import type { DraftAttachment } from '../../types/input.js';
import { useStore } from '../../store.js';
import { safeSessionStorage } from '../../lib/safe-storage.js';
import { saveWorkbenchView } from '../../lib/workbench-sync.js';
import { createComposerInput } from '../../lib/composer-input.js';
import {
  DRAFT_STORAGE as localStore,
  dropDraft,
  dropDraftSnapshot,
  readDraft,
  readDraftSnapshot,
  writeDraft,
  writeDraftSnapshot
} from '../../lib/drafts.js';
import type { ComposerDraftRollback, HydrateMessageDraftOptions } from '../../types/store.js';
import { resolveMessageSlashCommand } from '../../lib/message-slash-command.js';
import { draftMatchesSubmission } from '../../lib/submission-ux.js';
import type { ComposerInputHandle } from './useComposerAttachments.js';

const MAX_SESSION_DRAFTS = 20;
const DRAFT_SAVE_DELAY_MS = 250;

export interface SessionDraftEntry {
  html: string;
  files: Map<string, DraftAttachment>;
  attachmentIds: string[];
}

function releaseDraftPreview(file: DraftAttachment) {
  if (file.dataBase64?.startsWith('blob:')) URL.revokeObjectURL(file.dataBase64);
}

export interface UseComposerDraftsOptions {
  sessionId: string | null;
  flowRef: RefObject<HTMLDivElement | null>;
  railRef: RefObject<HTMLDivElement | null>;
  inputRef: RefObject<ComposerInputHandle | null>;
  draftFilesRef: RefObject<Map<string, DraftAttachment>>;
  submittingRef: RefObject<boolean>;
  submittingEpochRef: RefObject<number | null>;
  pendingFilesRef: RefObject<number>;
  voiceBusyRef: RefObject<boolean>;
  submitRef: RefObject<(() => Promise<void>) | null>;
  openContextRef: RefObject<(() => void) | null>;
  currentDraftFiles: (input?: ComposerInputHandle | null) => DraftAttachment[];
  onPreview: (preview: { name: string; src: string } | null) => void;
  onDraftChange: () => void;
}

/**
 * 管理输入区 contenteditable 实例、会话切换草稿 LRU、附件快照节流持久化与 composerApi 暴露。
 */
export function useComposerDrafts({
  sessionId,
  flowRef,
  railRef,
  inputRef,
  draftFilesRef,
  submittingRef,
  submittingEpochRef,
  pendingFilesRef,
  voiceBusyRef,
  submitRef,
  openContextRef,
  currentDraftFiles,
  onPreview,
  onDraftChange
}: UseComposerDraftsOptions) {
  const sessionDraftsRef = useRef(new Map<string | null, SessionDraftEntry>());
  const previousSessionRef = useRef(sessionId);
  const draftTimer = useRef<number | null>(null);
  const pendingDraftSessionRef = useRef<string | null>(null);
  const snapshotTimer = useRef<number | null>(null);
  const snapshotWarnedRef = useRef(false);
  const hadAttachmentsRef = useRef(false);

  const currentDraftFilesRef = useRef(currentDraftFiles);
  currentDraftFilesRef.current = currentDraftFiles;
  const onPreviewRef = useRef(onPreview);
  onPreviewRef.current = onPreview;
  const onDraftChangeRef = useRef(onDraftChange);
  onDraftChangeRef.current = onDraftChange;

  /** 把当前正文、附件与图片位置写成草稿副本；附件为空时清掉旧副本。 */
  function persistSnapshot(sessionKey: string | null = useStore.getState().sessionId) {
    const input = inputRef.current;
    if (!input) return;
    const files = currentDraftFilesRef.current(input);
    if (!files.length) {
      dropDraftSnapshot(localStore, sessionKey);
      return;
    }
    const result = writeDraftSnapshot(localStore, sessionKey, {
      text: input.getText(),
      files,
      imagePositions: input.getDraft().imagePositions
    });
    if (!result.ok && !snapshotWarnedRef.current) {
      snapshotWarnedRef.current = true;
      useStore.getState().showNotice(result.reason || '未发送附件无法保存为草稿，刷新后可能丢失。');
    }
  }

  /** 立即刷盘防抖中的草稿文本（切换会话、发送、卸载前调用，避免每个按键同步读写 localStorage）。 */
  function flushDraftText(sessionKey?: string | null) {
    if (draftTimer.current) {
      window.clearTimeout(draftTimer.current);
      draftTimer.current = null;
      const input = inputRef.current;
      if (input) {
        writeDraft(localStore, sessionKey !== undefined ? sessionKey : pendingDraftSessionRef.current, input.getText());
      }
    }
  }

  function scheduleDraftWrite(sessionKey: string | null) {
    pendingDraftSessionRef.current = sessionKey;
    if (draftTimer.current) window.clearTimeout(draftTimer.current);
    draftTimer.current = window.setTimeout(() => {
      draftTimer.current = null;
      const input = inputRef.current;
      if (input) writeDraft(localStore, sessionKey, input.getText());
    }, DRAFT_SAVE_DELAY_MS);
  }

  /** 同时取消正文与附件快照防抖定时器，防止发送清空后旧快照延迟回写 localStorage。 */
  function cancelDraftTimers() {
    if (draftTimer.current) {
      window.clearTimeout(draftTimer.current);
      draftTimer.current = null;
    }
    if (snapshotTimer.current) {
      window.clearTimeout(snapshotTimer.current);
      snapshotTimer.current = null;
    }
  }

  /** 附件副本体积可能不小，输入时合并写入，避免每个按键都序列化图片。 */
  function scheduleSnapshot() {
    if (snapshotTimer.current) window.clearTimeout(snapshotTimer.current);
    snapshotTimer.current = window.setTimeout(() => {
      snapshotTimer.current = null;
      persistSnapshot();
    }, 400);
  }

  /*
   * contenteditable 桥接：只在挂载时创建一次。
   * 会话 ID 会在「草稿态 → 发第一条消息后创建」时中途变化，以前按 sessionId 重建编辑器，
   * 那一下正在输入的内容和刚附上的文件都会被冲掉；现在草稿改成按当前会话动态取键。
   */
  useEffect(() => {
    if (!flowRef.current) return undefined;
    const input = createComposerInput(flowRef.current, {
      rail: railRef.current,
      onRemove: (id) => draftFilesRef.current.delete(id),
      onPreview: (next) => onPreviewRef.current(next),
      onChange: () => {
        const currentSession = useStore.getState().sessionId;
        scheduleDraftWrite(currentSession);
        const hasAttachments = input.attachmentIds().length > 0;
        if (!hasAttachments) {
          if (snapshotTimer.current) {
            window.clearTimeout(snapshotTimer.current);
            snapshotTimer.current = null;
          }
          if (hadAttachmentsRef.current) {
            hadAttachmentsRef.current = false;
            dropDraftSnapshot(localStore, currentSession);
          }
        } else {
          hadAttachmentsRef.current = true;
          scheduleSnapshot();
        }
        onDraftChangeRef.current();
      }
    });
    const flushSnapshotOnUnload = (event: PageTransitionEvent) => {
      const state = useStore.getState();
      // 浏览器原生刷新不会经过工作台的重新载入入口，沿用同一份单次恢复记录。
      if (!event.persisted && state.ready && (state.sessionId || state.draftSession)) {
        saveWorkbenchView(safeSessionStorage(), state);
      }
      flushDraftText(state.sessionId);
      if (snapshotTimer.current) {
        window.clearTimeout(snapshotTimer.current);
        snapshotTimer.current = null;
        persistSnapshot();
      }
    };
    window.addEventListener('pagehide', flushSnapshotOnUnload);
    inputRef.current = input;
    let composing = false;
    const startComposition = () => { composing = true; };
    const endComposition = () => { composing = false; };
    input.root.addEventListener('compositionstart', startComposition);
    input.root.addEventListener('compositionend', endComposition);
    // state 被 immer 冻结，必须走 setState，不能直接赋值
    useStore.setState({
      composerApi: {
        prepareReload: () => {
          if (composing) return { ok: false, reason: '请先完成输入法中的文字，再重新载入。' };
          if (voiceBusyRef.current) return { ok: false, reason: '请先结束语音输入，再重新载入。' };
          if (submittingRef.current || pendingFilesRef.current) return { ok: false, reason: '正在发送或读取附件，请完成后重新载入。' };
          if (input.attachmentIds().length) return { ok: false, reason: '有未发送的附件，请先发送或移除，再重新载入。' };
          flushDraftText(useStore.getState().sessionId);
          const text = input.getText();
          writeDraft(localStore, useStore.getState().sessionId, text);
          if (text.trim() && readDraft(localStore, useStore.getState().sessionId) !== text) {
            return { ok: false, reason: '当前草稿未能完整保存，已保留页面，请先复制或发送草稿。' };
          }
          return { ok: true };
        },
        getText: () => input.getText(),
        getDraft: () => input.getDraft(),
        attachmentIds: () => input.attachmentIds(),
        setText: (text) => input.setText(text),
        replaceText: (text) => input.replaceText(text),
        appendText: (text) => input.appendText(text),
        insertAttachments: (items) => {
          for (const item of items || []) {
            if (item?.id) draftFilesRef.current.set(item.id, item);
          }
          input.insertAttachments(items);
        },
        insertMention: (path) => input.insertMention(path),
        openContext: () => openContextRef.current?.(),
        submit: () => submitRef.current?.(),
        focus: () => input.focus(),
        clearIfMatching: (expectedText?: string) => {
          if (!draftMatchesSubmission(input.getText(), input.attachmentIds().length, expectedText)) {
            return false;
          }
          const currentSession = useStore.getState().sessionId;
          draftFilesRef.current.clear();
          hadAttachmentsRef.current = false;
          input.setText('');
          cancelDraftTimers();
          sessionDraftsRef.current.delete(currentSession);
          dropDraft(localStore, currentSession);
          dropDraftSnapshot(localStore, currentSession);
          if (!currentSession) {
            sessionDraftsRef.current.delete(null);
            dropDraft(localStore, null);
            dropDraftSnapshot(localStore, null);
          }
          onDraftChangeRef.current();
          return true;
        },
        restoreDraftSnapshot: (snapshot: ComposerDraftRollback) => {
          if (!snapshot) return;
          // 如果用户已经开始输入下一条消息或挂了新附件，不覆盖新内容。
          if (input.getText().trim() || input.attachmentIds().length) return;
          const files = snapshot.attachments ? [...snapshot.attachments] : [];
          if (snapshot.html) {
            input.root.innerHTML = snapshot.html;
            if (files.length) {
              draftFilesRef.current = new Map(files.map((item) => [item.id, item]));
              hadAttachmentsRef.current = true;
              input.restoreAttachments(files);
            } else {
              draftFilesRef.current.clear();
              hadAttachmentsRef.current = false;
              input.notifyChange();
            }
          } else if (files.length) {
            draftFilesRef.current = new Map(files.map((item) => [item.id, item]));
            hadAttachmentsRef.current = true;
            input.restoreDraft(snapshot.text, files, []);
          } else {
            draftFilesRef.current.clear();
            hadAttachmentsRef.current = false;
            input.setText(snapshot.text);
          }
          onDraftChangeRef.current();
        },
        hydrateMessageDraft: ({ text, attachments, merge = false, preserveAttachments = false, executionMode }: HydrateMessageDraftOptions) => {
          const state = useStore.getState();
          const currentSession = state.sessionId;
          const incomingFiles = attachments ? [...attachments] : [];
          const existingText = input.getText();
          const hasExistingText = Boolean(existingText.trim());
          let finalText = text;
          if (merge && hasExistingText) {
            finalText = text.trim() ? `${existingText.replace(/\s+$/, '')}\n\n${text}` : existingText;
          }
          const lead = resolveMessageSlashCommand(finalText, state.quickCommands);
          const slashChip = lead && (lead.kind === 'mode' || lead.kind === 'skill')
            ? { command: lead.command, label: lead.label, summary: lead.summary, kind: lead.kind }
            : null;
          const keepExistingFiles = merge || preserveAttachments;
          if (keepExistingFiles) {
            if (finalText !== existingText) {
              input.setRichText(finalText, slashChip, false);
            }
            if (incomingFiles.length) {
              const existingFiles = currentDraftFilesRef.current(input);
              const unique = incomingFiles.filter((item) => !existingFiles.some((cur) =>
                cur.name === item.name && cur.size === item.size && cur.dataBase64 === item.dataBase64
              ));
              for (const item of unique) {
                draftFilesRef.current.set(item.id, item);
              }
              if (unique.length) {
                hadAttachmentsRef.current = true;
                input.insertAttachments(unique);
              }
            }
          } else {
            draftFilesRef.current = new Map(incomingFiles.map((item) => [item.id, item]));
            hadAttachmentsRef.current = incomingFiles.length > 0;
            input.setRichText(finalText, slashChip, true);
            if (incomingFiles.length) {
              input.restoreAttachments(incomingFiles);
            }
          }
          if (executionMode === 'plan' || executionMode === 'act') {
            state.setUi({ executionMode });
          }
          cancelDraftTimers();
          writeDraft(localStore, currentSession, input.getText());
          persistSnapshot(currentSession);
          onDraftChangeRef.current();
          input.focusEnd();
        }
      }
    });
    return () => {
      window.removeEventListener('pagehide', flushSnapshotOnUnload);
      flushDraftText(useStore.getState().sessionId);
      if (snapshotTimer.current) {
        window.clearTimeout(snapshotTimer.current);
        snapshotTimer.current = null;
      }
      persistSnapshot();
      input.root.removeEventListener('compositionstart', startComposition);
      input.root.removeEventListener('compositionend', endComposition);
      input.destroy();
      inputRef.current = null;
      useStore.setState({ composerApi: null });
    };
  }, []);

  /* 切换会话 / 草稿落库成真实会话后，把对应草稿回填（没有草稿就是清空）。 */
  useEffect(() => {
    const input = inputRef.current;
    const previous = previousSessionRef.current;
    // 首条消息落库时保留编辑器；真正切换会话才换草稿。
    if (previous == null && sessionId && submittingRef.current && submittingEpochRef.current === useStore.getState().sessionEpoch) {
      // 首发创建会话时，仍在防抖期的文字要改写到已分配的 ID。
      // 否则请求较慢时，旧定时器会把已发送内容写回下一次新任务。
      flushDraftText(sessionId);
      previousSessionRef.current = sessionId;
      return;
    }
    if (previous !== sessionId && input) {
      // 先把上一个会话的草稿文本与附件副本落盘，再切换编辑区
      flushDraftText(previous);
      if (snapshotTimer.current) {
        window.clearTimeout(snapshotTimer.current);
        snapshotTimer.current = null;
        persistSnapshot(previous);
      }
      // 附件在 rail 里、不在 root 的 innerHTML 内，必须连同文件副本一起存
      sessionDraftsRef.current.delete(previous);
      sessionDraftsRef.current.set(previous, {
        html: input.root.innerHTML,
        files: new Map(draftFilesRef.current),
        attachmentIds: input.attachmentIds()
      });
      while (sessionDraftsRef.current.size > MAX_SESSION_DRAFTS) {
        const oldest = sessionDraftsRef.current.keys().next().value;
        if (oldest === undefined) break;
        const draft = sessionDraftsRef.current.get(oldest);
        draft?.files.forEach(releaseDraftPreview);
        sessionDraftsRef.current.delete(oldest);
      }
    }
    const saved = sessionDraftsRef.current.get(sessionId);
    const stored = readDraftSnapshot(localStore, sessionId);
    if (stored.error === 'corrupt') {
      useStore.getState().showNotice('未发送的附件草稿已损坏并清除，请重新添加需要保留的附件。');
    }
    if (saved && input) {
      input.root.innerHTML = saved.html;
      draftFilesRef.current = new Map(saved.files);
      input.restoreAttachments(
        (saved.attachmentIds || [])
          .map((id) => saved.files.get(id))
          .filter((item): item is DraftAttachment => Boolean(item))
      );
    } else if (stored.snapshot && input) {
      // 刷新/重开工作台：正文、文件、图片和图片位置一起恢复
      draftFilesRef.current = new Map(stored.snapshot.files.map((item) => [item.id, item]));
      input.restoreDraft(
        stored.snapshot.text || readDraft(localStore, sessionId),
        stored.snapshot.files,
        stored.snapshot.imagePositions
      );
    } else {
      draftFilesRef.current.clear();
      input?.setText(readDraft(localStore, sessionId));
    }
    previousSessionRef.current = sessionId;
    onDraftChangeRef.current();
  }, [sessionId]);

  function clearSessionDraft(ownerSession: string | null) {
    sessionDraftsRef.current.delete(ownerSession);
    dropDraft(localStore, ownerSession);
    dropDraftSnapshot(localStore, ownerSession);
  }

  function clearPersistedDraft(ownerSession: string | null, currentSession: string | null) {
    cancelDraftTimers();
    sessionDraftsRef.current.delete(ownerSession);
    if (ownerSession !== currentSession) {
      dropDraft(localStore, ownerSession);
      dropDraftSnapshot(localStore, ownerSession);
    }
    const input = inputRef.current;
    const hasCurrentAttachments = Boolean(input?.attachmentIds().length);
    if (!hasCurrentAttachments) {
      hadAttachmentsRef.current = false;
      draftFilesRef.current.clear();
      dropDraftSnapshot(localStore, currentSession);
    } else {
      hadAttachmentsRef.current = true;
      persistSnapshot(currentSession);
    }
    // 回包时编辑框可能已有下一条消息，保留新输入。
    writeDraft(localStore, currentSession, input?.getText() || '');
    if (!ownerSession) {
      sessionDraftsRef.current.delete(null);
      dropDraft(localStore, null);
      dropDraftSnapshot(localStore, null);
    }
  }

  return { clearSessionDraft, clearPersistedDraft, cancelDraftTimers };
}
