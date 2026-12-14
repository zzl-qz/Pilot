import { useEffect, useRef, useState } from 'react';
import type { MessageAttachment, QueueEntry } from '../types/runtime.js';
import type { QueueEditTarget } from '../types/store.js';
import { useStore } from '../store.js';
import {
  attachmentUrl,
  isImageAttachment,
  joinAttachmentMarkers,
  splitAttachmentMarkers
} from '../lib/attachments/attachments.js';
import { isImeComposing } from '../lib/ime-guard.js';
import { locateQueueTarget, queueEntryBadges, queueEntryKey, queueHeader } from '../lib/queue.js';
import { Icon } from './Icon.jsx';
import { ActionButton, IconActionButton } from './ui/index.js';
import { StatusPill } from './ui/StatusPill.js';
import './composer/composer.css';

function splitRequirementLines(text: string): string[] {
  return String(text || '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);
}

function requirementSummary(requirements?: QueueEntry['requirements'] | null): string {
  const constraints = requirements?.constraints?.length || 0;
  const acceptance = requirements?.acceptance?.length || 0;
  const parts: string[] = [];
  if (constraints > 0) parts.push(`约束 ${constraints}`);
  if (acceptance > 0) parts.push(`验收 ${acceptance}`);
  return parts.join(' · ');
}

/**
 * 极简排队条（对齐 Antigravity 体验）：
 * 紧贴输入框上方，支持暂停/恢复、原地编辑（含约束/验收与防串改定位）、排序（上移/拖拽）、
 * 收回重编、立即插队与 0ms 删除，以及图片缩略图预览。
 */
export function MessageQueue() {
  const entries = useStore((state) => state.queueEntries);
  const collapsed = useStore((state) => state.ui.queueCollapsed);
  const queueEdit = useStore((state) => state.ui.queueEdit);
  const queueHeld = useStore((state) => state.queueHeld);
  const queueWaitingReason = useStore((state) => state.queueWaitingReason);
  const hasBlockingDock = useStore((state) => (
    Object.keys(state.pendingApprovals || {}).length > 0
    || Object.keys(state.pendingQuestions || {}).length > 0
  ));
  const [manualExpanded, setManualExpanded] = useState<boolean | null>(null);
  useEffect(() => {
    if (!hasBlockingDock) setManualExpanded(null);
  }, [hasBlockingDock]);

  let header = queueHeader({ count: entries.length, held: queueHeld, waitingReason: queueWaitingReason });
  if (!header && queueEdit) header = { title: '排队编辑', meta: '原排队消息已变更，未保存的输入已保留' };
  if (!header && queueHeld) header = { title: '队列已暂停', meta: queueWaitingReason || '恢复后继续发送' };
  if (!header) return null;

  let effectiveCollapsed = collapsed;
  if (queueEdit) effectiveCollapsed = false;
  else if (hasBlockingDock) effectiveCollapsed = manualExpanded !== null ? !manualExpanded : true;

  const toggleCollapse = () => {
    const nextCollapsed = !effectiveCollapsed;
    if (hasBlockingDock) setManualExpanded(!nextCollapsed);
    useStore.getState().setUi({ queueCollapsed: nextCollapsed });
  };

  return (
    <QueueList
      entries={entries}
      collapsed={effectiveCollapsed}
      onToggleCollapse={toggleCollapse}
      header={header}
      held={queueHeld}
      queueEdit={queueEdit}
    />
  );
}

function QueueList({
  entries,
  collapsed,
  onToggleCollapse,
  header,
  held,
  queueEdit
}: {
  entries: QueueEntry[];
  collapsed: boolean;
  onToggleCollapse: () => void;
  header: NonNullable<ReturnType<typeof queueHeader>>;
  held: boolean;
  queueEdit: QueueEditTarget | null;
}) {
  const holding = useStore((state) => state.queueHolding);
  const busy = useStore((state) => state.queueBusy || state.queueTakingBack || state.cancelling || state.pausing);
  const rootRef = useRef<HTMLDivElement>(null);
  const [draftText, setDraftText] = useState('');
  const [draftConstraints, setDraftConstraints] = useState('');
  const [draftAcceptance, setDraftAcceptance] = useState('');
  const [dragIndex, setDragIndex] = useState<number | null>(null);
  const [dropIndex, setDropIndex] = useState<number | null>(null);

  const resolvedEditIndex = queueEdit ? locateQueueTarget(entries, queueEdit) : -1;
  const editedEntry = resolvedEditIndex >= 0 ? entries[resolvedEditIndex] : null;
  const editOrphan = Boolean(queueEdit && !editedEntry);

  const prevEditKeyRef = useRef<string | null>(null);
  useEffect(() => {
    const nextKey = queueEdit ? `${queueEdit.index}:${queueEdit.key}` : null;
    if (nextKey && nextKey !== prevEditKeyRef.current && editedEntry) {
      const spoken = splitAttachmentMarkers(editedEntry.text ?? editedEntry.content ?? '');
      setDraftText(spoken.body);
      setDraftConstraints((editedEntry.requirements?.constraints || []).join('\n'));
      setDraftAcceptance((editedEntry.requirements?.acceptance || []).join('\n'));
    }
    prevEditKeyRef.current = nextKey;
  }, [queueEdit, editedEntry]);

  useEffect(() => {
    if (queueEdit || busy || entries.length <= 1) {
      setDragIndex(null);
      setDropIndex(null);
    }
  }, [queueEdit, busy, entries.length]);

  const beginEdit = (entry: QueueEntry, index: number) => {
    const spoken = splitAttachmentMarkers(entry.text ?? entry.content ?? '');
    const key = queueEntryKey(entry);
    prevEditKeyRef.current = `${index}:${key}`;
    setDraftText(spoken.body);
    setDraftConstraints((entry.requirements?.constraints || []).join('\n'));
    setDraftAcceptance((entry.requirements?.acceptance || []).join('\n'));
    useStore.getState().setUi({ queueEdit: { index, key } });
  };

  const editedFiles = editedEntry ? splitAttachmentMarkers(editedEntry.text ?? editedEntry.content ?? '').files : [];
  const editedHasMedia = Boolean(editedEntry && (editedFiles.length > 0 || (editedEntry.attachments?.length ?? 0) > 0));

  const focusComposer = () => requestAnimationFrame(() => document.getElementById('input-flow')?.focus());

  const cancelEdit = () => {
    useStore.getState().setUi({ queueEdit: null });
    focusComposer();
  };

  const commitEdit = async () => {
    if (!queueEdit || editOrphan || busy || !editedEntry) return;
    const trimmed = draftText.trim();
    if (!trimmed && !editedHasMedia) return;
    const content = joinAttachmentMarkers(trimmed, editedFiles);
    const constraints = splitRequirementLines(draftConstraints);
    const acceptance = splitRequirementLines(draftAcceptance);
    const hadRequirements = Boolean(
      editedEntry.requirements?.constraints?.length || editedEntry.requirements?.acceptance?.length
    );
    const requirements = (constraints.length > 0 || acceptance.length > 0 || hadRequirements)
      ? { constraints, acceptance }
      : undefined;
    const ok = await useStore.getState().saveQueueItem(queueEdit, content, requirements);
    if (ok) {
      useStore.getState().setUi({ queueEdit: null });
      focusComposer();
    }
  };

  const moveOrphanToComposer = () => {
    const bridge = useStore.getState().composerApi;
    const trimmed = draftText.trim();
    if (bridge && trimmed) {
      const existing = bridge.getText();
      const next = existing.trim() ? `${existing.replace(/\s+$/, '')}\n${trimmed}` : trimmed;
      if (bridge.replaceText) bridge.replaceText(next);
      else bridge.setText(next);
      bridge.focus?.();
    }
    useStore.getState().setUi({ queueEdit: null });
  };

  const canReorder = entries.length > 1 && !queueEdit && !busy;
  let holdLabel = held ? '恢复队列' : '暂停队列';
  if (holding) holdLabel = held ? '正在恢复…' : '正在暂停…';

  return (
    <div ref={rootRef} id="message-queue" className={`message-queue${held ? ' is-held' : ''}${collapsed ? ' is-collapsed' : ''}`}>
      <div className="queue-head-row">
        <ActionButton
          variant="ghost"
          size="sm"
          width="100%"
          className="queue-head"
          label={`${header.title} · ${header.meta} · ${collapsed ? '展开' : '收起'}`}
          aria-expanded={!collapsed}
          onClick={() => {
            const expanding = collapsed;
            onToggleCollapse();
            if (expanding) {
              requestAnimationFrame(() => rootRef.current?.scrollIntoView({ block: 'nearest' }));
            }
          }}
        >
          <span className={`queue-status-dot${held ? ' is-held' : ''}`} aria-hidden="true" />
          <span className="queue-title">{header.title}</span>
          <span className="queue-head-meta">{header.meta}</span>
          <span className="queue-toggle">{collapsed ? '展开' : '收起'}</span>
        </ActionButton>
        {(entries.length > 0 || held) && (
          <span className="queue-hold">
            <ActionButton
              id="queue-hold"
              size="xs"
              variant={held ? 'subtle' : 'ghost'}
              label={holdLabel}
              title={held ? '恢复队列，任务结束后按顺序自动发送' : '暂停队列，只停后续排队，不中断当前任务'}
              isLoading={holding}
              disabled={holding || busy}
              onClick={() => void useStore.getState().setQueueHeld(!held).then((ok) => {
                if (ok) {
                  useStore.getState().showNotice(
                    held
                      ? '队列已恢复，当前任务结束后将按顺序发送。'
                      : '队列已暂停，当前任务结束后不会自动发送下一条。'
                  );
                }
              })}
            />
          </span>
        )}
      </div>
      {editOrphan && (
        <div className="queue-orphan" role="status">
          <p>原排队消息已被发送、删除或修改，未保存的输入已保留，请确认后再放回输入框或关闭。</p>
          <QueueEditForm
            orphan
            busy={busy}
            allowEmptyText={editedHasMedia}
            draftText={draftText}
            draftConstraints={draftConstraints}
            draftAcceptance={draftAcceptance}
            onChangeText={setDraftText}
            onChangeConstraints={setDraftConstraints}
            onChangeAcceptance={setDraftAcceptance}
            onSave={() => void commitEdit()}
            onCancel={cancelEdit}
            onMoveToComposer={moveOrphanToComposer}
          />
        </div>
      )}
      {!collapsed && entries.length > 0 && (
        <section className="queue-lane is-send">
          <ol className="queue-list">
            {entries.map((entry, index) => {
              const isEditing = !editOrphan && resolvedEditIndex === index;
              const isDragging = dragIndex === index;
              const isDropTarget = dropIndex === index && dragIndex !== null && dragIndex !== index;
              const itemClasses = [
                'queue-item',
                isEditing ? 'is-editing' : '',
                isDragging ? 'is-dragging' : '',
                isDropTarget ? 'is-drop-target' : ''
              ].filter(Boolean).join(' ');
              return (
                <li
                  key={`${index}-${queueEntryKey(entry)}`}
                  className={itemClasses}
                  draggable={canReorder}
                  onDragStart={(event) => {
                    if (!canReorder) return;
                    if ((event.target as HTMLElement | null)?.closest('button, textarea, input, a')) {
                      event.preventDefault();
                      return;
                    }
                    setDragIndex(index);
                    event.dataTransfer.effectAllowed = 'move';
                    try { event.dataTransfer.setData('text/plain', String(index)); } catch {}
                  }}
                  onDragOver={(event) => {
                    if (!canReorder || dragIndex === null) return;
                    event.preventDefault();
                    if (dropIndex !== index) setDropIndex(index);
                  }}
                  onDrop={(event) => {
                    if (!canReorder || dragIndex === null) return;
                    event.preventDefault();
                    const from = dragIndex;
                    setDragIndex(null);
                    setDropIndex(null);
                    if (from !== index) void useStore.getState().moveQueueItem(from, index);
                  }}
                  onDragEnd={() => {
                    setDragIndex(null);
                    setDropIndex(null);
                  }}
                >
                  {isEditing ? (
                    <>
                      <span className={`queue-order tabular-nums${index === 0 && !held ? ' is-next' : ''}`} aria-hidden="true">
                        {index + 1}
                      </span>
                      <QueueEditForm
                        orphan={false}
                        busy={busy}
                        allowEmptyText={editedHasMedia}
                        draftText={draftText}
                        draftConstraints={draftConstraints}
                        draftAcceptance={draftAcceptance}
                        onChangeText={setDraftText}
                        onChangeConstraints={setDraftConstraints}
                        onChangeAcceptance={setDraftAcceptance}
                        onSave={() => void commitEdit()}
                        onCancel={cancelEdit}
                      />
                    </>
                  ) : (
                    <QueueRow
                      entry={entry}
                      index={index}
                      entriesCount={entries.length}
                      held={held}
                      editingAny={Boolean(queueEdit)}
                      onBeginEdit={() => beginEdit(entry, index)}
                    />
                  )}
                </li>
              );
            })}
          </ol>
        </section>
      )}
    </div>
  );
}

function QueueEditForm({
  orphan,
  busy,
  allowEmptyText = false,
  draftText,
  draftConstraints,
  draftAcceptance,
  onChangeText,
  onChangeConstraints,
  onChangeAcceptance,
  onSave,
  onCancel,
  onMoveToComposer
}: {
  orphan: boolean;
  busy: boolean;
  allowEmptyText?: boolean;
  draftText: string;
  draftConstraints: string;
  draftAcceptance: string;
  onChangeText: (value: string) => void;
  onChangeConstraints: (value: string) => void;
  onChangeAcceptance: (value: string) => void;
  onSave: () => void;
  onCancel: () => void;
  onMoveToComposer?: () => void;
}) {
  const canSave = !busy && !orphan && Boolean(draftText.trim() || allowEmptyText);
  return (
    <div
      id="queue-edit"
      className="queue-edit"
      onKeyDown={(event) => {
        if (isImeComposing(event)) return;
        if (event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          if (!busy) onCancel();
        }
      }}
    >
      <textarea
        autoFocus
        className="queue-edit-input"
        rows={2}
        aria-label="编辑排队消息"
        value={draftText}
        disabled={busy}
        onChange={(event) => onChangeText(event.target.value)}
        onKeyDown={(event) => {
          if (isImeComposing(event)) return;
          if ((event.metaKey || event.ctrlKey || !event.shiftKey) && event.key === 'Enter') {
            event.preventDefault();
            event.stopPropagation();
            if (!event.repeat && canSave) onSave();
          }
        }}
      />
      <div className="queue-edit-meta-grid">
        <label className="queue-edit-field">
          <span>约束（每行一条）</span>
          <textarea
            rows={2}
            aria-label="这条排队消息的约束"
            value={draftConstraints}
            disabled={busy}
            onChange={(event) => onChangeConstraints(event.target.value)}
          />
        </label>
        <label className="queue-edit-field">
          <span>验收（每行一条）</span>
          <textarea
            rows={2}
            aria-label="这条排队消息的验收条件"
            value={draftAcceptance}
            disabled={busy}
            onChange={(event) => onChangeAcceptance(event.target.value)}
          />
        </label>
      </div>
      <div className="queue-edit-actions">
        {orphan && onMoveToComposer && (
          <ActionButton
            size="xs"
            variant="subtle"
            label="放回输入框"
            disabled={busy || !draftText.trim()}
            onClick={onMoveToComposer}
          />
        )}
        <ActionButton
          size="xs"
          variant="primary"
          label="保存"
          disabled={!canSave}
          onClick={onSave}
        />
        <ActionButton
          size="xs"
          variant="ghost"
          label={orphan ? '关闭' : '取消'}
          disabled={busy}
          onClick={onCancel}
        />
      </div>
    </div>
  );
}

function QueueThumb({ image, sessionId }: { image: MessageAttachment; sessionId: string | null }) {
  const [broken, setBroken] = useState(false);
  const src = attachmentUrl(sessionId, image);
  const name = image.name || '图片';
  if (!src || broken) {
    return <span className="queue-file" title={name}>{name}</span>;
  }
  return <img className="queue-thumb" src={src} alt={name} title={name} onError={() => setBroken(true)} />;
}

function QueueRow({
  entry,
  index,
  entriesCount,
  held,
  editingAny,
  onBeginEdit
}: {
  entry: QueueEntry;
  index: number;
  entriesCount: number;
  held: boolean;
  editingAny: boolean;
  onBeginEdit: () => void;
}) {
  const sessionId = useStore((state) => state.sessionId);
  const running = useStore((state) => state.running);
  const busy = useStore((state) => state.queueBusy || state.queueHolding || state.cancelling || state.pausing);
  const takingBack = useStore((state) => state.queueTakingBack);
  const skills = useStore((state) => state.skills);
  const [open, setOpen] = useState(false);
  const text = entry.text ?? entry.content ?? '';
  const spoken = splitAttachmentMarkers(text);
  const rawAttachments = Array.isArray(entry.attachments) ? entry.attachments : [];
  const images = rawAttachments.filter(isImageAttachment);
  const extraFiles = rawAttachments.filter((item) => !isImageAttachment(item));
  const files = spoken.files || [];
  let fallbackMediaLabel = '这条没有文字';
  if (images.length || files.length || extraFiles.length) fallbackMediaLabel = '这条没有文字，只有附件';
  const label = spoken.body || fallbackMediaLabel;
  const long = spoken.body.length > 80 || spoken.body.includes('\n');
  const badges = queueEntryBadges(entry, skills);
  const reqText = requirementSummary(entry.requirements);

  return (
    <>
      <span className={`queue-order tabular-nums${index === 0 && !held ? ' is-next' : ''}`} aria-hidden="true">
        {index + 1}
      </span>
      <div className="queue-main">
        <ActionButton
          variant="ghost"
          size="sm"
          className={`queue-text${open || !long ? '' : ' is-clamped'}`}
          label={label}
          disabled={busy}
          onClick={() => { if (long) setOpen((value) => !value); }}
        />
        {(badges.length > 0 || reqText) && (
          <div className="queue-meta-badges">
            {badges.map((badge) => (
              <StatusPill
                key={`${badge.kind}:${badge.label}`}
                tone={badge.kind === 'skill' ? 'info' : 'neutral'}
                size="sm"
                mono={badge.kind === 'skill'}
                className={`queue-badge is-${badge.kind}`}
              >
                {badge.label}
              </StatusPill>
            ))}
            {reqText && <span className="queue-requirements">{reqText}</span>}
          </div>
        )}
        {(images.length > 0 || files.length > 0 || extraFiles.length > 0) && (
          <span className="attach-strip">
            {images.map((image, imageIndex) => (
              <QueueThumb key={`${imageIndex}-${image.url || image.path || image.name || 'img'}`} image={image} sessionId={sessionId} />
            ))}
            {extraFiles.map((file, fileIndex) => (
              <span key={`extra-${fileIndex}-${file.name || file.path}`} className="queue-file" title={file.name || '附件'}>
                {file.name || '附件'}
              </span>
            ))}
            {files.map((file) => (
              <span key={file.raw || file.name} className="queue-file" title={file.name}>{file.name}</span>
            ))}
          </span>
        )}
      </div>
      <div className="queue-actions">
        {running && (
          <ActionButton
            className="queue-steer-action"
            label="立即发送"
            title="插到当前这轮里立即处理"
            icon={<Icon name="steer" />}
            variant="ghost"
            size="xs"
            disabled={busy}
            onClick={() => void useStore.getState().steerQueueItem(index)}
          />
        )}
        {entriesCount > 1 && index > 0 && (
          <IconActionButton
            className="queue-move-up"
            label="上移"
            title="上移一位（或拖拽调整顺序）"
            icon={<Icon name="arrowUp" />}
            variant="ghost"
            size="xs"
            disabled={busy || takingBack || editingAny}
            onClick={() => void useStore.getState().moveQueueItem(index, index - 1)}
          />
        )}
        <IconActionButton
          className="queue-edit"
          label="改这条"
          title="原地编辑排队消息"
          icon={<Icon name="edit" />}
          variant="ghost"
          size="xs"
          disabled={busy || takingBack || editingAny}
          onClick={onBeginEdit}
        />
        <IconActionButton
          className="queue-takeback"
          label="收回"
          title="放回输入框编辑"
          icon={<Icon name="takeback" />}
          variant="ghost"
          size="xs"
          disabled={busy || takingBack}
          onClick={() => void useStore.getState().takeBackQueueItem(index)}
        />
        <IconActionButton
          className="queue-delete"
          label="删除"
          title="删除这条排队消息"
          icon={<Icon name="close" />}
          variant="ghost"
          size="xs"
          disabled={busy}
          onClick={() => void useStore.getState().removeQueueItem(index)}
        />
      </div>
    </>
  );
}
