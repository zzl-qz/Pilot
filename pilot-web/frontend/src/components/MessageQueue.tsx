import { useEffect, useRef, useState } from 'react';
import type { QueueEntry } from '../types/runtime.js';
import { useStore } from '../store.js';
import { joinAttachmentMarkers, splitAttachmentMarkers } from '../lib/attachments/attachments.js';
import { isImeComposing } from '../lib/ime-guard.js';
import { locateQueueTarget, queueEntryBadges, queueEntryKey, queueHeader } from '../lib/queue.js';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill } from './ui/StatusPill.js';
import './composer/composer.css';

// 队列原位编辑与下方新消息草稿互不覆盖。
export function MessageQueue() {
  const entries = useStore((state) => state.queueEntries);
  const target = useStore((state) => state.ui.queueEdit);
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
  if (target) {
    const index = locateQueueTarget(entries, target);
    const entry = entries[index];
    return (
      <div id="message-queue" className="message-queue">
        <QueueEditor index={index} entry={entry} />
      </div>
    );
  }
  if (!header && !queueHeld) return null;

  const effectiveCollapsed = hasBlockingDock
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
      collapsed={effectiveCollapsed}
      onToggleCollapse={toggleCollapse}
      header={header ?? { title: '队列已暂停', meta: queueWaitingReason || '恢复后继续发送' }}
      held={queueHeld}
    />
  );
}

function QueueList({
  entries,
  collapsed,
  onToggleCollapse,
  header,
  held
}: {
  entries: QueueEntry[];
  collapsed: boolean;
  onToggleCollapse: () => void;
  header: NonNullable<ReturnType<typeof queueHeader>>;
  held: boolean;
}) {
  const holding = useStore((state) => state.queueHolding);
  const busy = useStore((state) => state.queueBusy || state.queueTakingBack);
  const rootRef = useRef<HTMLDivElement>(null);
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
        <span className="queue-hold">
          <ActionButton
            id="queue-hold"
            size="xs"
            variant="subtle"
            label={held ? '恢复队列' : '暂停队列'}
            title={held ? '继续按顺序发送排队消息' : '暂停后续消息，当前任务继续运行'}
            isLoading={holding}
            disabled={holding || busy}
            onClick={() => void useStore.getState().setQueueHeld(!held)}
          />
        </span>
      </div>
      {!collapsed && entries.length > 0 && (
        <section className="queue-lane is-send">
          <ol className="queue-list">
            {entries.map((entry, index) => (
              <li key={`${index}-${queueEntryKey(entry)}`} className="queue-item">
                <QueueRow entry={entry} index={index} held={held} />
              </li>
            ))}
          </ol>
        </section>
      )}
    </div>
  );
}

function QueueRow({
  entry,
  index,
  held
}: {
  entry: QueueEntry;
  index: number;
  held: boolean;
}) {
  const running = useStore((state) => state.running);
  const busy = useStore((state) => state.queueBusy || state.queueHolding || state.cancelling || state.pausing);
  const takingBack = useStore((state) => state.queueTakingBack);
  const skills = useStore((state) => state.skills);
  const [open, setOpen] = useState(false);
  const text = entry.text ?? entry.content ?? '';
  const spoken = splitAttachmentMarkers(text);
  const images = Array.isArray(entry.attachments) ? entry.attachments : [];
  const files = spoken.files || [];
  let fallbackMediaLabel = '这条没有文字';
  if (images.length || files.length) fallbackMediaLabel = '这条没有文字，只有附件';
  const label = spoken.body || fallbackMediaLabel;
  const long = spoken.body.length > 80 || spoken.body.includes('\n');
  const badges = queueEntryBadges(entry, skills);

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
        {entry.requirements && (entry.requirements.constraints?.length || entry.requirements.acceptance?.length) ? (
          <span className="queue-requirements">约束 {entry.requirements.constraints?.length || 0} · 验收 {entry.requirements.acceptance?.length || 0}</span>
        ) : null}
        {badges.length > 0 && (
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
            label="立即发送"
            title="插到当前这轮里立即处理"
            icon={<Icon name="steer" />}
            variant="ghost"
            size="xs"
            disabled={busy}
            onClick={() => void useStore.getState().steerQueueItem(index)}
          />
        )}
        <ActionButton
          className="queue-takeback"
          label="收回"
          title="放回输入框编辑"
          variant="ghost"
          size="xs"
          disabled={busy || takingBack}
          onClick={() => void useStore.getState().takeBackQueueItem(index)}
        />
        <IconActionButton
          className="queue-edit"
          label="改这条"
          title="在队列里修改，保留排队顺序"
          icon={<Icon name="edit" />}
          variant="ghost"
          size="xs"
          disabled={busy || takingBack}
          onClick={() => useStore.getState().setUi({
            queueEdit: {
              index, key: queueEntryKey(entry), body: spoken.body,
              constraints: (entry.requirements?.constraints || []).join('\n'),
              acceptance: (entry.requirements?.acceptance || []).join('\n')
            }
          })}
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

function QueueEditor({ index, entry }: { index: number; entry?: QueueEntry }) {
  const edit = useStore(state => state.ui.queueEdit);
  const busy = useStore(state => state.queueBusy || state.queueHolding);
  if (!edit) return null;
  const files = splitAttachmentMarkers(entry?.text ?? entry?.content ?? '').files;
  const canSave = !!entry && !busy && Boolean(edit.body.trim() || files.length);
  const close = () => {
    if (useStore.getState().ui.queueEdit !== edit) return;
    useStore.getState().setUi({ queueEdit: null });
    requestAnimationFrame(() => document.getElementById('input-flow')?.focus());
  };
  const save = async () => {
    if (!canSave) return;
    const ok = await useStore.getState().saveQueueItem(edit, joinAttachmentMarkers(edit.body, files), {
      constraints: edit.constraints.split('\n').map(line => line.trim()).filter(Boolean),
      acceptance: edit.acceptance.split('\n').map(line => line.trim()).filter(Boolean)
    });
    if (ok) close();
  };
  return (
    <div
      id="queue-edit"
      className={entry ? 'queue-edit queue-edit-form' : 'queue-edit queue-edit-form queue-orphan'}
      onKeyDown={(event) => {
        if (isImeComposing(event)) return;
        if (event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          if (!busy) close();
        } else if (event.key === 'Enter' && (
          event.metaKey || event.ctrlKey || (!event.shiftKey && event.target instanceof HTMLTextAreaElement && event.target.classList.contains('queue-edit-input'))
        )) {
          event.preventDefault();
          event.stopPropagation();
          if (!event.repeat) void save();
        }
      }}
    >
      {entry ? <span>编辑第 {index + 1} 条 · 保存后保留排队位置和附件</span>
        : <p role="alert">原消息已被发送、删除或修改，未保存的输入已保留，可复制到输入框。</p>}
      <textarea
        autoFocus
        className="queue-edit-input"
        aria-label="编辑排队消息"
        title="Enter 保存，Shift+Enter 换行"
        rows={2}
        disabled={busy}
        value={edit.body}
        onChange={event => useStore.getState().setUi({ queueEdit: { ...edit, body: event.target.value } })}
      />
      <div className="queue-edit-meta-grid">
        {(['constraints', 'acceptance'] as const).map(field => {
          const label = field === 'constraints' ? '约束' : '验收条件';
          return (
            <label key={field} className="queue-edit-field">
              <span>{label} · 每行一条</span>
              <textarea
                aria-label={'这条排队消息的' + label}
                rows={2}
                disabled={busy}
                value={edit[field]}
                onChange={event => useStore.getState().setUi({ queueEdit: { ...edit, [field]: event.target.value } })}
              />
            </label>
          );
        })}
      </div>
      <div className="queue-edit-actions">
        <ActionButton label="取消" size="sm" variant="ghost" disabled={busy} onClick={close} />
        <ActionButton label="保存" size="sm" variant="primary" disabled={!canSave} onClick={() => void save()} />
      </div>
    </div>
  );
}
