import { useEffect, useRef, useState } from 'react';
import type { BrowserEvidenceItem, BrowserEvidenceSummary } from '../../../types/api.js';
import { useStore } from '../../../store.js';
import { api } from '../../../api.js';
import { humanizeError } from '../../../lib/errors.js';
import { browserStatusTone, formatBrowserStatusLabel } from '../../../lib/browser-mirror.js';
import { formatBytes } from '../../../lib/attachments/attachments.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { ACTION_TEXT, DragRect, EvidenceCanvas, submitCanvasFeedback, useBrowserOverlayDialog } from './shared.js';
import { RecordingReplayModal } from './RecordingReplayModal.js';

export function BrowserEvidenceThumbnail({ sessionId, item, onAnnotate }: {
  sessionId: string;
  item: BrowserEvidenceItem;
  onAnnotate: () => void;
}) {
  const [failed, setFailed] = useState(false);
  const label = item.title || ACTION_TEXT[item.action] || item.action;
  return (
    <>
      <div className="browser-evidence-meta">
        {failed ? '截图无法读取，文件可能已清理' : '截图待核验'} · <span className="mono">{item.id}</span>
      </div>
      {failed ? (
        <ActionButton variant="secondary" size="xs" onClick={() => setFailed(false)}>重新加载截图</ActionButton>
      ) : (
        <ActionButton
          variant="ghost"
          size="sm"
          className="browser-evidence-thumb"
          label={`查看 ${label} 截图并标注坐标`}
          onClick={onAnnotate}
        >
          <img src={api.browserEvidenceImageUrl(sessionId, item.id)} alt={label} loading="lazy" onError={() => setFailed(true)} />
          <span className="browser-evidence-thumb-hint">点击标注并反馈坐标</span>
        </ActionButton>
      )}
    </>
  );
}

export function BrowserEvidenceView({ sessionId }: { sessionId: string | null }) {
  const evidenceVersion = useStore((state) => state.ui.mirror.evidenceVersion);
  const [items, setItems] = useState<BrowserEvidenceItem[]>([]);
  const [summary, setSummary] = useState<BrowserEvidenceSummary | null>(null);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [reloadNonce, setReloadNonce] = useState(0);
  const [selected, setSelected] = useState<BrowserEvidenceItem | null>(null);
  const [replaying, setReplaying] = useState<BrowserEvidenceItem | null>(null);
  const [feedbackNote, setFeedbackNote] = useState('');
  const [dragBox, setDragBox] = useState<DragRect | null>(null);
  const pointerStartedInsideRef = useRef(false);
  const prevSessionRef = useRef<string | null>(sessionId);
  const annotateDialogRef = useBrowserOverlayDialog(Boolean(selected), () => setSelected(null));

  useEffect(() => {
    if (prevSessionRef.current !== sessionId) {
      prevSessionRef.current = sessionId;
      setItems([]);
      setSummary(null);
      setSelected(null);
      setReplaying(null);
    }
    if (!sessionId) {
      setLoadError('');
      setLoading(false);
      return;
    }
    let alive = true;
    setLoading(true);
    setLoadError('');
    api.browserEvidence(sessionId, '', 80)
      .then((res) => {
        if (!alive) return;
        setItems(Array.isArray(res?.items) ? res.items : []);
        setSummary(res?.summary || null);
        setLoadError('');
      })
      .catch((failure) => {
        if (!alive) return;
        setLoadError(humanizeError(failure, { fallback: '加载操作留证失败，请重试' }).message);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => { alive = false; };
  }, [sessionId, evidenceVersion, reloadNonce]);

  function insertFeedback() {
    if (!selected || !dragBox) return;
    submitCanvasFeedback(
      { url: selected.url, title: selected.title, action: selected.action, box: dragBox, note: feedbackNote },
      '已把截图定位反馈插入输入框',
      () => {
        setFeedbackNote('');
        setSelected(null);
        setDragBox(null);
      }
    );
  }

  if (!sessionId) {
    return (
      <EmptyState
        compact
        className="browser-evidence-empty"
        title="未选择会话"
        description="请先新建或选择一个会话以查看操作留证。"
      />
    );
  }

  return (
    <div className="browser-evidence-pane">
      {summary && (
        <div className="browser-evidence-summary">
          <span>记录 {summary.total ?? items.length}</span>
          <span>可用截图 {summary.screenshots ?? 0}</span>
          {(summary.recordings ?? 0) > 0 && <span>录像 {summary.recordings}</span>}
          <span>下载 {summary.downloads ?? 0}</span>
          {(summary.errors ?? 0) > 0 && <span className="is-warn">异常记录 {summary.errors}</span>}
          {(summary.handoffs ?? 0) > 0 && <span>接管 {summary.handoffs}</span>}
        </div>
      )}
      {loadError && (
        <div className="browser-evidence-error" role="alert">
          <span>{loadError}</span>
          <ActionButton
            variant="secondary"
            size="xs"
            className="browser-ctrl-btn"
            onClick={() => setReloadNonce((count) => count + 1)}
          >
            重试
          </ActionButton>
        </div>
      )}
      {loading && !items.length && (
        <EmptyState compact className="browser-evidence-empty" title="正在加载操作留证…" />
      )}
      {!loading && !loadError && !items.length && (
        <EmptyState
          compact
          className="browser-evidence-empty"
          title="暂无操作记录"
          description="运行浏览器或 `/browser` 任务后，真实操作、截图与下载会自动记入此处。"
        />
      )}
      <div className="browser-evidence-list">
        {items.map((item) => {
          const statusTone = item.status === 'ok' ? 'info' : browserStatusTone(item.status);
          const statusLabel = item.status === 'ok' ? '已执行' : formatBrowserStatusLabel(item.status) || '记录';
          const time = Date.parse(item.timestamp);
          return (
            <article key={item.id} className={`browser-evidence-card status-${item.status}`}>
              <div className="browser-evidence-head">
                <span className="browser-evidence-action">{ACTION_TEXT[item.action] || item.action}</span>
                <StatusPill tone={statusTone} size="sm" className={`browser-evidence-status is-${item.status}`}>
                  {statusLabel}
                </StatusPill>
                {item.agentId && <span className="browser-evidence-agent mono">{item.agentId}</span>}
                {item.tabId && <span className="browser-evidence-agent mono">{item.tabId}</span>}
                {Number.isFinite(time) && (
                  <time className="browser-evidence-agent" dateTime={item.timestamp}
                    title={[new Date(time).toLocaleString(), item.runId].filter(Boolean).join(' · ')}>
                    {new Date(time).toLocaleTimeString()}
                  </time>
                )}
              </div>
              {item.url && <div className="browser-evidence-url mono" title={item.url}>{item.url}</div>}
              {item.summary && <p className="browser-evidence-text">{item.summary}</p>}
              {((item.consoleErrors ?? 0) > 0 || (item.failedRequests ?? 0) > 0) && (
                <div className="browser-evidence-agent">
                  当前页记录 · 控制台错误 {item.consoleErrors ?? 0} · 失败请求 {item.failedRequests ?? 0}
                </div>
              )}
              {item.downloadName && (
                <div className="browser-evidence-meta">
                  下载：{item.downloadName}{item.downloadBytes ? ` (${formatBytes(item.downloadBytes)})` : ''}
                </div>
              )}
              {item.recordingPath && (
                <ActionButton
                  variant="secondary"
                  size="xs"
                  className="browser-evidence-replay-btn"
                  onClick={() => {
                    setSelected(null);
                    setReplaying(item);
                  }}
                >
                  <svg className="browser-replay-icon" viewBox="0 0 16 16" aria-hidden="true">
                    <path d="M5 3.5v9l7-4.5Z" fill="currentColor" />
                  </svg>
                  <span>回放操作录像</span>
                </ActionButton>
              )}
              {item.screenshotPath && (
                <BrowserEvidenceThumbnail
                  sessionId={sessionId}
                  item={item}
                  onAnnotate={() => {
                    setReplaying(null);
                    setSelected(item);
                    setDragBox(null);
                    setFeedbackNote('');
                  }}
                />
              )}
            </article>
          );
        })}
      </div>
      {replaying && (
        <RecordingReplayModal sessionId={sessionId} item={replaying} onClose={() => setReplaying(null)} />
      )}
      {selected && (
        <div
          className="browser-evidence-scrim"
          onMouseDown={(event) => {
            pointerStartedInsideRef.current = event.target !== event.currentTarget;
          }}
          onClick={(event) => {
            const startedInside = pointerStartedInsideRef.current;
            pointerStartedInsideRef.current = false;
            if (!startedInside && event.target === event.currentTarget) setSelected(null);
          }}
        >
          <div
            ref={annotateDialogRef}
            tabIndex={-1}
            className="browser-evidence-modal"
            role="dialog"
            aria-modal="true"
            aria-label="截图标注与坐标反馈"
            onKeyDown={(event) => {
              if (event.key !== 'Escape') return;
              event.stopPropagation();
              if (event.nativeEvent.isComposing || event.keyCode === 229) return;
              event.preventDefault();
              setSelected(null);
            }}
          >
            <div className="browser-evidence-modal-head">
              <span className="browser-evidence-modal-title">
                在截图上点击或拖拽框选问题位置
                {dragBox && (
                  <span className="browser-coord-badge mono tabular-nums">
                    {dragBox.w > 4 && dragBox.h > 4
                      ? `(${Math.round(dragBox.x)}, ${Math.round(dragBox.y)}) · ${Math.round(dragBox.w)}×${Math.round(dragBox.h)}`
                      : `(${Math.round(dragBox.x)}, ${Math.round(dragBox.y)})`}
                  </span>
                )}
              </span>
              <ActionButton variant="ghost" size="xs" className="browser-ctrl-btn" onClick={() => setSelected(null)}>
                关闭
              </ActionButton>
            </div>
            <EvidenceCanvas
              src={api.browserEvidenceImageUrl(sessionId, selected.id)}
              alt={selected.title || '操作留证截图'}
              dragBox={dragBox}
              onDragBoxChange={setDragBox}
            />
            <form
              className="browser-evidence-modal-foot"
              onSubmit={(event) => {
                event.preventDefault();
                insertFeedback();
              }}
            >
              <input
                type="text"
                aria-label="补充修改说明"
                placeholder="补充修改说明（可选）…"
                value={feedbackNote}
                onChange={(event) => setFeedbackNote(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) {
                    event.preventDefault();
                  }
                }}
              />
              <ActionButton
                type="submit"
                variant="primary"
                size="sm"
                className="browser-ctrl-btn is-primary"
                disabled={!dragBox}
              >
                插入坐标反馈到对话
              </ActionButton>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}
