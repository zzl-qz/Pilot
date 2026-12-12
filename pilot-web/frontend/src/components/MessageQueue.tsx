import { useEffect, useRef, useState } from 'react';
import type { QueueEntry } from '../types/runtime.js';
import { useStore } from '../store.js';
import { splitAttachmentMarkers } from '../lib/attachments/attachments.js';
import { isImeComposing } from '../lib/ime-guard.js';
import { queueEntryBadges, queueEntryKey, queueHeader } from '../lib/queue.js';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill } from './ui/StatusPill.js';
import './composer/composer.css';

/**
 * 极简排队条（对齐 Antigravity 体验）：
 * 紧贴输入框上方，只保留「立即发送 / 收回编辑 / 删除」三个高频直觉动作，点击即响应。
 */
export function MessageQueue() {
  const entries = useStore((state) => state.queueEntries);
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
  if (!header) return null;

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
      header={header}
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
        {held && (
          <span className="queue-hold">
            <ActionButton
              id="queue-hold"
              size="xs"
              variant="subtle"
              label={holding ? '正在恢复…' : '恢复队列'}
              disabled={holding}
              onClick={() => void useStore.getState().setQueueHeld(false).then((ok) => {
                if (ok) useStore.getState().showNotice('队列已恢复，当前任务结束后将按顺序发送。');
              })}
            />
          </span>
        )}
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
  const busy = useStore((state) => state.queueBusy || state.cancelling || state.pausing);
  const takingBack = useStore((state) => state.queueTakingBack);
  const skills = useStore((state) => state.skills);
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState('');
  const text = entry.text ?? entry.content ?? '';
  const spoken = splitAttachmentMarkers(text);
  const images = Array.isArray(entry.attachments) ? entry.attachments : [];
  const files = spoken.files || [];
  let fallbackMediaLabel = '这条没有文字';
  if (images.length || files.length) fallbackMediaLabel = '这条没有文字，只有附件';
  const label = spoken.body || fallbackMediaLabel;
  const long = spoken.body.length > 80 || spoken.body.includes('\n');
  const badges = queueEntryBadges(entry, skills);
  const entryKey = queueEntryKey(entry);

  const commitEdit = async () => {
    const trimmed = draft.trim();
    if (!trimmed || busy) return;
    const requirements = entry.requirements
      ? {
          constraints: entry.requirements.constraints || [],
          acceptance: entry.requirements.acceptance || [],
        }
      : undefined;
    const ok = await useStore.getState().saveQueueItem({ index, key: entryKey }, trimmed, requirements);
    if (ok) setEditing(false);
  };

  return (
    <>
      <span className={`queue-order tabular-nums${index === 0 && !held ? ' is-next' : ''}`} aria-hidden="true">
        {index + 1}
      </span>
      <div className="queue-main">
        {editing ? (
          <div className="queue-edit-form">
            <textarea
              className="queue-edit-input"
              rows={2}
              aria-label={`编辑第 ${index + 1} 条排队消息`}
              value={draft}
              disabled={busy}
              onChange={(event) => setDraft(event.target.value)}
              onKeyDown={(event) => {
                if (isImeComposing(event)) return;
                if (event.key === 'Escape') {
                  event.preventDefault();
                  setEditing(false);
                  return;
                }
                if ((event.metaKey || event.ctrlKey || !event.shiftKey) && event.key === 'Enter') {
                  event.preventDefault();
                  void commitEdit();
                }
              }}
            />
            <div className="queue-edit-actions">
              <ActionButton
                size="xs"
                variant="primary"
                label="保存"
                disabled={busy || !draft.trim()}
                onClick={() => void commitEdit()}
              />
              <ActionButton
                size="xs"
                variant="ghost"
                label="取消"
                disabled={busy}
                onClick={() => setEditing(false)}
              />
            </div>
          </div>
        ) : (
          <ActionButton
            variant="ghost"
            size="sm"
            className={`queue-text${open || !long ? '' : ' is-clamped'}`}
            label={label}
            disabled={busy}
            onClick={() => { if (long) setOpen((value) => !value); }}
          />
        )}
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
          className="queue-edit"
          label="编辑"
          title="原地修改排队消息内容"
          variant="ghost"
          size="xs"
          disabled={busy || takingBack || editing}
          onClick={() => {
            setDraft(text);
            setEditing(true);
          }}
        />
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
