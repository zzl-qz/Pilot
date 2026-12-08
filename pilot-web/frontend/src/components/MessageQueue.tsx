import { useEffect, useRef, useState } from 'react';
import type { QueueEntry } from '../types/runtime.js';
import type { QueueEditTarget } from '../types/store.js';
import { useStore } from '../store.js';
import { splitAttachmentMarkers, joinAttachmentMarkers } from '../lib/attachments/attachments.js';
import { locateQueueTarget, queueEntryBadges, queueEntryKey, queueHeader } from '../lib/queue.js';
import { shouldReorderQueueOnArrow } from '../lib/interaction.js';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill } from './ui/StatusPill.js';
import './composer/composer.css';

/** 排队消息紧贴输入框，所有操作跟随消息本身。 */
export function MessageQueue() {
  const entries = useStore((state) => state.queueEntries);
  const queueEdit = useStore((state) => state.ui.queueEdit);
  const collapsed = useStore((state) => state.ui.queueCollapsed);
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

  const header = queueHeader({ count: entries.length, held: queueHeld, waitingReason: queueWaitingReason });
  // 队列被取空时编辑区还要留着，否则用户没保存的文字会一起消失
  if (!header && !queueEdit) return null;

  // 当审批卡或提问卡处于激活态且用户未主动展开队列时，默认以紧凑摘要条展示，避免多 Dock 共存被 460px 上限切出残影
  const effectiveCollapsed = queueEdit
    ? false
    : hasBlockingDock
      ? (manualExpanded !== null ? !manualExpanded : true)
      : collapsed;

  const toggleCollapse = () => {
    const nextCollapsed = !effectiveCollapsed;
    if (hasBlockingDock) setManualExpanded(!nextCollapsed);
    useStore.getState().setUi({ queueCollapsed: nextCollapsed });
  };

  return (
    <QueueList
      entries={entries}
      queueEdit={queueEdit}
      collapsed={effectiveCollapsed}
      onToggleCollapse={toggleCollapse}
      header={header}
      held={queueHeld}
    />
  );
}

function QueueList({
  entries,
  queueEdit,
  collapsed,
  onToggleCollapse,
  header,
  held
}: {
  entries: QueueEntry[];
  queueEdit: QueueEditTarget | null;
  collapsed: boolean;
  onToggleCollapse: () => void;
  header: ReturnType<typeof queueHeader>;
  held: boolean;
}) {
  const holding = useStore((state) => state.queueHolding);
  const [dragFrom, setDragFrom] = useState<number | null>(null);
  const [dragOver, setDragOver] = useState<number | null>(null);
  const rootRef = useRef<HTMLDivElement>(null);
  const headRef = useRef<HTMLButtonElement>(null);
  const closeEditor = () => {
    useStore.getState().setUi({ queueEdit: null });
    headRef.current?.focus({ preventScroll: true });
  };
  const editAt = locateQueueTarget(entries, queueEdit);
  const orphan = Boolean(queueEdit) && editAt < 0;
  return (
    <div ref={rootRef} id="message-queue" className={`message-queue${held ? ' is-held' : ''}${collapsed ? ' is-collapsed' : ''}`}>
      {header && (
        <div className="queue-head-row">
          <ActionButton
            ref={headRef}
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
          <span className="queue-hold">
            <ActionButton
              id="queue-hold"
              size="xs"
              variant="subtle"
              label={holding ? (held ? '正在恢复…' : '正在暂停…') : (held ? '恢复队列' : '暂停队列')}
              disabled={holding}
              onClick={() => void useStore.getState().setQueueHeld(!held).then((ok) => {
                if (ok) useStore.getState().showNotice(held ? '队列已恢复，当前任务结束后将按顺序发送。' : '队列已暂停，不会自动发送下一条。');
              })}
            />
          </span>
        </div>
      )}
      {orphan && (
        <div className="queue-orphan">
          <p role="status">原来的排队消息已被发送、删除或修改。未保存的输入已保留，可复制后重新选择目标。</p>
          <QueueEditor target={queueEdit!} text="" orphan onClose={closeEditor} />
        </div>
      )}
      {!collapsed && (
        <QueueGroup
          entries={entries}
          held={held}
          editAt={editAt}
          dragFrom={dragFrom}
          dragOver={dragOver}
          setDragFrom={setDragFrom}
          setDragOver={setDragOver}
          closeEditor={closeEditor}
        />
      )}
    </div>
  );
}

function QueueGroup({
  entries,
  held,
  editAt,
  dragFrom,
  dragOver,
  setDragFrom,
  setDragOver,
  closeEditor
}: {
  entries: QueueEntry[];
  held: boolean;
  editAt: number;
  dragFrom: number | null;
  dragOver: number | null;
  setDragFrom: (index: number | null) => void;
  setDragOver: (index: number | null) => void;
  closeEditor: () => void;
}) {
  if (!entries.length) return null;
  return (
    <section className="queue-lane is-send">
      <ol className="queue-list">
        {entries.map((entry, index) => {
          const text = entry.text ?? entry.content ?? '';
          const isEditing = editAt === index;
          return (
            <li
              key={`${index}-${queueEntryKey(entry)}`}
              className={`queue-item${isEditing ? ' is-editing' : ''}${dragFrom === index ? ' is-dragging' : ''}${dragOver === index && dragFrom !== null && dragFrom !== index ? ' is-drop-target' : ''}`}
              onDragOver={(event) => {
                if (dragFrom == null) return;
                event.preventDefault();
                event.dataTransfer.dropEffect = 'move';
                if (dragOver !== index) setDragOver(index);
              }}
              onDragLeave={() => {
                if (dragOver === index) setDragOver(null);
              }}
              onDrop={(event) => {
                if (dragFrom == null) return;
                event.preventDefault();
                setDragFrom(null);
                setDragOver(null);
                if (dragFrom !== index && !useStore.getState().queueBusy) {
                  void useStore.getState().moveQueueItem(dragFrom, index);
                }
              }}
              onKeyDown={(event) => {
                if (event.nativeEvent.isComposing || event.keyCode === 229) return;
                if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return;
                const target = event.target;
                if (!shouldReorderQueueOnArrow({ key: event.key, targetTagName: target instanceof HTMLElement ? target.tagName : '', altKey: event.altKey })) return;
                event.preventDefault();
                const next = event.key === 'ArrowUp' ? index - 1 : index + 1;
                if (next < 0 || next >= entries.length || useStore.getState().queueBusy) return;
                void useStore.getState().moveQueueItem(index, next);
              }}
            >
              {isEditing ? (
                <QueueEditor
                  target={{ index, key: queueEntryKey(entry) }}
                  text={text}
                  requirements={entry.requirements}
                  onClose={closeEditor}
                />
              ) : (
                <QueueRow
                  entry={entry}
                  index={index}
                  count={entries.length}
                  held={held}
                  onDragStart={() => setDragFrom(index)}
                  onDragEnd={() => {
                    setDragFrom(null);
                    setDragOver(null);
                  }}
                />
              )}
            </li>
          );
        })}
      </ol>
    </section>
  );
}

function QueueRow({
  entry,
  index,
  count,
  held,
  onDragStart,
  onDragEnd
}: {
  entry: QueueEntry;
  index: number;
  count: number;
  held: boolean;
  onDragStart: () => void;
  onDragEnd: () => void;
}) {
  const running = useStore((state) => state.running);
  const busy = useStore((state) => state.queueBusy || state.cancelling || state.pausing);
  const takingBack = useStore((state) => state.queueTakingBack);
  const skills = useStore((state) => state.skills);
  const [open, setOpen] = useState(false);
  const text = entry.text ?? entry.content ?? '';
  const spoken = splitAttachmentMarkers(text);
  const images = Array.isArray(entry.attachments) ? entry.attachments : [];
  const files = spoken.files || [];
  const label = spoken.body || (images.length || files.length ? '这条没有文字，只有附件' : '这条没有文字');
  const long = spoken.body.length > 80 || spoken.body.includes('\n');
  const constraints = entry.requirements?.constraints || [];
  const acceptance = entry.requirements?.acceptance || [];
  const requirementSummary = constraints.length || acceptance.length
    ? [constraints.length ? `约束 ${constraints.length}` : '', acceptance.length ? `验收 ${acceptance.length}` : '']
      .filter(Boolean)
      .join(' · ')
    : '';
  const badges = queueEntryBadges(entry, skills);
  const edit = () => useStore.getState().setUi({ queueEdit: { index, key: queueEntryKey(entry) } });
  return (
    <>
      <IconActionButton
        variant="ghost"
        size="xs"
        className="queue-grip"
        draggable={!busy}
        disabled={busy}
        onDragEnd={onDragEnd}
        label="拖动排序"
        title="拖动排序"
        tabIndex={-1}
        onDragStart={(event) => {
          event.dataTransfer.setData('application/x-pilot-queue', String(index));
          event.dataTransfer.effectAllowed = 'move';
          onDragStart();
        }}
        icon={
          <svg viewBox="0 0 16 16" aria-hidden="true">
            <circle cx="6" cy="4" r="1.1" fill="currentColor" />
            <circle cx="10" cy="4" r="1.1" fill="currentColor" />
            <circle cx="6" cy="8" r="1.1" fill="currentColor" />
            <circle cx="10" cy="8" r="1.1" fill="currentColor" />
            <circle cx="6" cy="12" r="1.1" fill="currentColor" />
            <circle cx="10" cy="12" r="1.1" fill="currentColor" />
          </svg>
        }
      />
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
        {long && (
          <ActionButton
            variant="ghost"
            size="xs"
            className="queue-expand"
            label={open ? '收起全文' : '展开全文'}
            disabled={busy}
            onClick={() => setOpen((value) => !value)}
          />
        )}
        {(badges.length > 0 || requirementSummary) && (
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
            {requirementSummary && (
              <StatusPill
                tone="neutral"
                size="sm"
                className="queue-requirements"
                title={[...constraints, ...acceptance].join('\n')}
              >
                {requirementSummary}
              </StatusPill>
            )}
          </div>
        )}
        {(images.length > 0 || files.length > 0) && (
          <span className="attach-strip">
            {images.map((image) => (
              <img key={image.url || image.name} className="queue-thumb" src={image.url} alt={image.name || '图片'} />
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
            label="插到当前这轮里做"
            icon={<Icon name="steer" />}
            variant="ghost"
            size="xs"
            disabled={busy}
            onClick={() => useStore.getState().steerQueueItem(index)}
          />
        )}
        <ActionButton label="改这条" variant="ghost" size="xs" disabled={busy} onClick={edit} />
        <ActionButton
          className="queue-takeback"
          label={takingBack ? '正在放回…' : '放回输入框'}
          variant="ghost"
          size="xs"
          disabled={busy || takingBack}
          onClick={() => void useStore.getState().takeBackQueueItem(index)}
        />
        <ActionButton
          className="queue-delete"
          label="删除"
          variant="ghost"
          size="xs"
          disabled={busy}
          onClick={() => void useStore.getState().removeQueueItem(index).then((ok) => {
            if (ok) useStore.getState().showNotice('已删除这一条，它不会再被发送。');
          })}
        />
        {count > 1 && (
          <ActionButton
            label="上移"
            variant="ghost"
            size="xs"
            disabled={index === 0 || busy}
            onClick={() => useStore.getState().moveQueueItem(index, index - 1)}
          />
        )}
        {count > 1 && (
          <ActionButton
            label="下移"
            variant="ghost"
            size="xs"
            disabled={index === count - 1 || busy}
            onClick={() => useStore.getState().moveQueueItem(index, index + 1)}
          />
        )}
      </div>
    </>
  );
}

/** 未保存的编辑内容按目标指纹暂存：队列刷新、消息被取走时编辑区重建也不会丢。 */
const drafts = new Map<string, string>();

/** 编辑区按内容指纹定位目标；队列刷新不会重建输入，也不会把内容写到别的消息上。 */
function QueueEditor({
  target,
  text,
  requirements,
  orphan = false,
  onClose
}: {
  target: QueueEditTarget;
  text: string;
  requirements?: QueueEntry['requirements'];
  orphan?: boolean;
  onClose: () => void;
}) {
  const spoken = splitAttachmentMarkers(text);
  const [value, setValue] = useState(() => drafts.get(target.key) ?? spoken.body);
  const [constraintText, setConstraintText] = useState(() => (requirements?.constraints || []).join('\n'));
  const [acceptanceText, setAcceptanceText] = useState(() => (requirements?.acceptance || []).join('\n'));
  const [saving, setSaving] = useState(false);
  const finish = () => {
    drafts.delete(target.key);
    onClose();
  };
  const canSave = !orphan && !saving && Boolean(value.trim() || spoken.files.length);
  const save = async () => {
    if (!canSave) return;
    setSaving(true);
    try {
      const nextRequirements = {
        constraints: constraintText.split('\n').map((item) => item.trim()).filter(Boolean),
        acceptance: acceptanceText.split('\n').map((item) => item.trim()).filter(Boolean)
      };
      if (await useStore.getState().saveQueueItem(target, joinAttachmentMarkers(value, spoken.files), nextRequirements)) finish();
    } finally {
      setSaving(false);
    }
  };
  return (
    <div
      id="queue-edit"
      className="queue-edit"
      onKeyDown={(event) => {
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        if (event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          finish();
        } else if (event.key === 'Enter' && (event.metaKey || event.ctrlKey)) {
          event.preventDefault();
          event.stopPropagation();
          void save();
        }
      }}
    >
      <textarea
        autoFocus
        aria-label="编辑排队消息"
        disabled={saving}
        value={value}
        rows={2}
        onChange={(event) => {
          setValue(event.target.value);
          drafts.set(target.key, event.target.value);
        }}
      />
      <div className="queue-edit-meta-grid">
        <label className="queue-edit-field">
          <span>约束（每行一条，可留空）</span>
          <textarea
            aria-label="这条排队消息的约束"
            disabled={saving}
            value={constraintText}
            rows={2}
            onChange={(event) => setConstraintText(event.target.value)}
          />
        </label>
        <label className="queue-edit-field">
          <span>验收条件（每行一条，可留空）</span>
          <textarea
            aria-label="这条排队消息的验收条件"
            disabled={saving}
            value={acceptanceText}
            rows={2}
            onChange={(event) => setAcceptanceText(event.target.value)}
          />
        </label>
      </div>
      <div className="queue-edit-actions">
        <ActionButton label={saving ? '正在保存…' : '保存'} variant="primary" size="sm" isLoading={saving} disabled={!canSave} onClick={() => void save()} />
        <ActionButton label="取消" size="sm" variant="ghost" onClick={finish} />
      </div>
    </div>
  );
}
