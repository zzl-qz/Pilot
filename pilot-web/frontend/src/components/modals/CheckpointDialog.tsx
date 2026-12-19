import type * as S from '../../types/server.js';
import type { UserRow } from '../../types/thread.js';
import { useEffect, useRef, useState } from 'react';
import { isImageAttachment, splitAttachmentMarkers } from '../../lib/attachments/attachments.js';
import { useStore } from '../../store.js';
import { Modal } from '../Modal.jsx';
import { ActionButton } from '../ui/ActionButton.js';

/**
 * 回到某条消息发送前。
 *
 * <p>后端要求明确选择 code / conversation / both：一起撤、只撤代码、只撤对话三者差别很大
 * （对话回退会丢掉之后累积的模型记忆），不能让界面替用户猜。预览里的 revision 同时用于乐观锁。
 */
export function CheckpointDialog() {
  const dialog = useStore((state) => state.ui.checkpointDialog);
  const running = useStore((state) => state.running);
  const cancelling = useStore((state) => state.cancelling);
  const targetRow = useStore((state) => (
    dialog?.sequence != null
      ? state.thread.rows.find((row): row is UserRow => row.type === 'user' && row.sequence === dialog.sequence) || null
      : null
  ));
  const info = dialog?.info;
  const code: Partial<S.RunSnapshotServiceRestorePreview> & { ready?: boolean } = info?.code || {};
  const canForce = Boolean(info) && Boolean(code.canForce) && !code.unavailable?.length && Boolean(code.files?.length);
  const [forceOverride, setForceOverride] = useState(false);
  const canCode = Boolean(info) && Boolean(code.files?.length) && !code.unavailable?.length
    && ((code.ready !== false && !code.conflicts?.length) || (forceOverride && canForce));
  const canConversation = Boolean(info?.conversationAvailable);
  const [mode, setMode] = useState('');
  const errorRef = useRef<HTMLParagraphElement>(null);

  useEffect(() => { errorRef.current?.scrollIntoView({ block: 'nearest' }); }, [dialog?.error]);

  // 预览到达或勾选强制覆盖后选一个可用范围：两者都能撤就默认「一起撤」
  useEffect(() => {
    if (!info) return;
    if (canCode && canConversation) setMode('both');
    else if (canCode) setMode('code');
    else if (canConversation) setMode('conversation');
    else setMode('');
  }, [info, forceOverride, canCode, canConversation]);

  const options = [
    ['both', '一起撤', '还原文件，移除这条消息及之后的对话，并把原消息与附件回填到输入框', canCode && canConversation],
    ['code', '只撤代码', '只还原后续任务改过的文件，保留当前对话', canCode],
    ['conversation', '只撤对话', '移除这条消息及之后的对话并把原消息与附件回填到输入框，文件保持现状', canConversation]
  ] as const;
  const busy = Boolean(dialog?.applying);
  const blockedByRun = running;
  const close = () => useStore.getState().setUi({ checkpointDialog: null });
  const canRestore = options.some(([value, , , enabled]) => mode === value && enabled);
  const diffs = code.diffs || [];
  const diffStatusLabel = (status: string) => status === 'delete' ? '删除新建文件' : status === 'recreate' ? '恢复已删文件' : '还原内容';
  const spoken = splitAttachmentMarkers(targetRow?.text || info?.input || '');
  const rowAttachments = targetRow?.attachments || [];
  const imageCount = rowAttachments.filter(isImageAttachment).length;
  const fileCount = rowAttachments.filter((item) => !isImageAttachment(item)).length + spoken.files.length;
  const mediaSummary = [
    imageCount > 0 ? `${imageCount} 张图片` : '',
    fileCount > 0 ? `${fileCount} 个文件` : ''
  ].filter(Boolean).join('、');
  const cleanExcerpt = spoken.body || (mediaSummary ? `（仅附件：${mediaSummary}）` : '（这条消息没有可回填的文本）');

  return (
    <Modal
      id="checkpoint-dialog"
      title="回到这条消息发送前"
      width={640}
      onClose={close}
      dismissible={!busy}
      footer={
        <>
          <ActionButton variant="secondary" label="取消" disabled={busy} onClick={close} />
          <ActionButton
            id="checkpoint-summarize"
            variant="secondary"
            label="从这里摘要"
            disabled={!info || !canConversation || busy || blockedByRun}
            onClick={() => {
              if (dialog?.sequence != null && info) {
                void useStore.getState().summarizeFromCheckpoint(dialog.sequence, info.revision);
              }
            }}
          />
          <ActionButton
            id="checkpoint-fork"
            variant="secondary"
            label="另开对话"
            disabled={!info || !canConversation || busy || blockedByRun}
            onClick={() => {
              if (dialog?.sequence != null && info) void useStore.getState().forkCheckpoint(dialog.sequence, info.revision);
            }}
          />
          <ActionButton
            id="checkpoint-restore"
            variant="danger"
            label={busy ? '正在处理…' : (forceOverride && mode !== 'conversation' ? '强制回退（自动建撤销点）' : '确认回退')}
            disabled={!info || !canRestore || busy || blockedByRun}
            onClick={() => {
              if (dialog?.sequence != null && info && canRestore) {
                void useStore.getState().restoreCheckpoint(dialog.sequence, mode, info.revision, forceOverride && mode !== 'conversation');
              }
            }}
          />
        </>
      }
    >
      {blockedByRun && (
        <div className="checkpoint-block" role="status">
          <p>当前任务正在运行，请先停止本轮后再执行回退或分支。</p>
          <ActionButton
            size="xs"
            variant="secondary"
            label={cancelling ? '正在停止…' : '停止当前任务'}
            disabled={cancelling}
            onClick={() => void useStore.getState().cancelRun()}
          />
        </div>
      )}
      {dialog?.loading && <p className="pilot-inline-status" role="status">正在检查后续改动…</p>}
      {dialog?.error && <p ref={errorRef} className="pilot-inline-status" role="alert">{dialog.error}</p>}
      {info && (
        <>
          <blockquote className="checkpoint-excerpt">{cleanExcerpt}</blockquote>
          {mediaSummary && (
            <p className="checkpoint-hint">包含 {mediaSummary}：选择回退对话或另开对话时，将连同正文一起回填到输入框。</p>
          )}
          <p className="checkpoint-hint">
            将回退这条消息及之后的 {info.runs ?? 0} 轮任务，涉及 {(code.files || []).length} 个文件。
            {(code.files || []).length > 0 ? '选择还原文件时，这些改动中新建的文件会被删除，且系统会自动保存一份回退前撤销点。' : '没有文件需要还原。'}
          </p>
          {!!(code.conflicts || []).length && (
            <div className="checkpoint-block">
              <p>检测到后续外部修改，默认已阻止覆盖：</p>
              <ul>{(code.conflicts || []).map((path) => <li key={path}>{path}</li>)}</ul>
              {canForce && (
                <label className="checkpoint-force-toggle">
                  <input
                    id="checkpoint-force-checkbox"
                    type="checkbox"
                    checked={forceOverride}
                    disabled={busy}
                    onChange={(event) => setForceOverride(event.currentTarget.checked)}
                  />
                  <span>仍要强制还原这些文件（系统会在覆盖前自动保存撤销点，支持一键「撤销本次回退」）</span>
                </label>
              )}
            </div>
          )}
          {!!(code.unavailable || []).length && (
            <div className="checkpoint-block">
              <p>快照不可用，无法回退代码：</p>
              <ul>{(code.unavailable || []).map((text) => <li key={text}>{text}</li>)}</ul>
            </div>
          )}
          {diffs.length > 0 ? (
            <details className="checkpoint-block checkpoint-diff-panel" open={diffs.length <= 3}>
              <summary>预览回退差异（{diffs.length} 个文件）</summary>
              <div className="checkpoint-diff-list">
                {diffs.map((item) => (
                  <details key={item.path} className="checkpoint-diff-item" open={diffs.length === 1}>
                    <summary>
                      <code>{item.path}</code>
                      <span className="checkpoint-diff-meta">
                        {diffStatusLabel(item.status)}
                        {item.added || item.removed ? ` (+${item.added} -${item.removed})` : ''}
                      </span>
                    </summary>
                    {item.note && <p className="checkpoint-hint">{item.note}</p>}
                    {item.diff && <pre className="checkpoint-diff-patch">{item.diff}</pre>}
                  </details>
                ))}
              </div>
            </details>
          ) : !!(code.files || []).length && (
            <details className="checkpoint-block">
              <summary>涉及 {(code.files || []).length} 个文件</summary>
              <ul>{(code.files || []).map((path) => <li key={path}>{path}</li>)}</ul>
            </details>
          )}
          {!canConversation && (
            <p className="checkpoint-hint">这条历史消息没有可用的对话检查点，无法回退对话或另开分支。</p>
          )}
          <fieldset className="checkpoint-choices" id="checkpoint-choices">
            <legend>选择回退范围</legend>
            {options.map(([value, label, hint, enabled]) => (
              <label key={value} className={enabled ? '' : 'is-disabled'}>
                <input
                  type="radio"
                  name="checkpoint-mode"
                  value={value}
                  checked={mode === value}
                  disabled={!enabled || busy}
                  onChange={() => setMode(value)}
                />
                <span>
                  <strong>{label}</strong>
                  <small>{hint}</small>
                </span>
              </label>
            ))}
          </fieldset>
          <p className="checkpoint-hint">另开对话：保留原聊天，从此处历史开始新对话；若当前目录为 Git 仓库，将自动创建独立 Worktree 分支并带入当前文件状态。</p>
        </>
      )}
    </Modal>
  );
}
