import { useEffect, useRef, useState } from 'react';
import type {
  BrowserEvidenceItem,
  BrowserRecordingAction,
  BrowserRecordingReplay
} from '../../../types/api.js';
import { humanizeError } from '../../../lib/errors.js';
import { formatBrowserStatusLabel } from '../../../lib/browser-mirror.js';
import { api } from '../../../api.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import {
  ACTION_TEXT,
  AgentTargetOverlay,
  DragRect,
  EvidenceCanvas,
  submitCanvasFeedback,
  useBrowserOverlayDialog
} from './shared.js';

export function RecordingReplayModal({
  sessionId,
  item,
  onClose
}: {
  sessionId: string;
  item: BrowserEvidenceItem;
  onClose: () => void;
}) {
  const [replay, setReplay] = useState<BrowserRecordingReplay | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState('');
  const [frameIdx, setFrameIdx] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [speed, setSpeed] = useState<0.5 | 1 | 2>(1);
  const [dragBox, setDragBox] = useState<DragRect | null>(null);
  const [feedbackNote, setFeedbackNote] = useState('');
  const pointerStartedInsideRef = useRef(false);
  const dialogRef = useBrowserOverlayDialog(true, onClose);

  useEffect(() => {
    let alive = true;
    setLoading(true);
    setLoadError('');
    setReplay(null);
    setFrameIdx(0);
    setPlaying(false);
    setDragBox(null);
    api.browserEvidenceRecording(sessionId, item.id)
      .then((res) => {
        if (!alive) return;
        setReplay(res);
      })
      .catch((error) => {
        if (!alive) return;
        setLoadError(humanizeError(error, { fallback: '读取操作过程录像失败' }).message);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => { alive = false; };
  }, [sessionId, item.id]);

  const frames = replay?.frames || [];
  const actions = replay?.actions || [];
  const safeIdx = frames.length ? Math.min(frameIdx, frames.length - 1) : 0;
  const curFrame = frames[safeIdx] || null;

  useEffect(() => {
    if (!playing || frames.length <= 1) return;
    if (safeIdx >= frames.length - 1) {
      setPlaying(false);
      return;
    }
    const cur = frames[safeIdx];
    const next = frames[safeIdx + 1];
    const delta = cur && next ? Math.max(0, next.offsetMs - cur.offsetMs) : 450;
    const waitMs = Math.max(120, Math.min(2000, Math.round((delta || 450) / speed)));
    const timer = window.setTimeout(() => {
      setFrameIdx((prev) => Math.min(frames.length - 1, prev + 1));
    }, waitMs);
    return () => { window.clearTimeout(timer); };
  }, [playing, safeIdx, speed, frames]);

  let activeAction: BrowserRecordingAction | null = null;
  if (curFrame && actions.length) {
    for (const action of actions) {
      if (action.offsetMs <= curFrame.offsetMs + 120) activeAction = action;
    }
    if (!activeAction) activeAction = actions[0] || null;
  }

  const stageW = curFrame?.w || replay?.viewport?.width || 1280;
  const stageH = curFrame?.h || replay?.viewport?.height || 800;

  function jumpToAction(action: BrowserRecordingAction) {
    setPlaying(false);
    setDragBox(null);
    if (!frames.length) return;
    let bestIdx = 0;
    let bestDiff = Infinity;
    for (let i = 0; i < frames.length; i++) {
      const diff = Math.abs(frames[i].offsetMs - action.offsetMs);
      if (diff < bestDiff) {
        bestDiff = diff;
        bestIdx = i;
      }
    }
    setFrameIdx(bestIdx);
  }

  function insertFrameFeedback() {
    if (!curFrame || !dragBox) return;
    submitCanvasFeedback(
      {
        url: curFrame.url || item.url,
        title: item.title,
        action: activeAction?.kind || item.action,
        box: dragBox,
        note: feedbackNote
      },
      '已把录像帧定位反馈插入输入框',
      () => {
        setFeedbackNote('');
        setDragBox(null);
        onClose();
      }
    );
  }

  return (
    <div
      className="browser-evidence-scrim"
      onMouseDown={(event) => {
        pointerStartedInsideRef.current = event.target !== event.currentTarget;
      }}
      onClick={(event) => {
        const startedInside = pointerStartedInsideRef.current;
        pointerStartedInsideRef.current = false;
        if (!startedInside && event.target === event.currentTarget) onClose();
      }}
    >
      <div
        ref={dialogRef}
        tabIndex={-1}
        className="browser-evidence-modal browser-replay-modal"
        role="dialog"
        aria-modal="true"
        aria-label="浏览器操作过程回放"
        onKeyDown={(event) => {
          if (event.key !== 'Escape') return;
          event.stopPropagation();
          if (event.nativeEvent.isComposing || event.keyCode === 229) return;
          event.preventDefault();
          onClose();
        }}
      >
        <div className="browser-evidence-modal-head">
          <span className="browser-evidence-modal-title">
            操作过程录像回放
            {replay && curFrame && (
              <span className="mono tabular-nums">
                {` · ${(curFrame.offsetMs / 1000).toFixed(1)}s / ${(replay.durationMs / 1000).toFixed(1)}s`}
              </span>
            )}
            {dragBox && (
              <span className="browser-coord-badge mono tabular-nums">
                {dragBox.w > 4 && dragBox.h > 4
                  ? `(${Math.round(dragBox.x)}, ${Math.round(dragBox.y)}) · ${Math.round(dragBox.w)}×${Math.round(dragBox.h)}`
                  : `(${Math.round(dragBox.x)}, ${Math.round(dragBox.y)})`}
              </span>
            )}
          </span>
          <ActionButton variant="ghost" size="xs" className="browser-ctrl-btn" onClick={onClose}>
            关闭
          </ActionButton>
        </div>
        {loading && <EmptyState compact className="browser-evidence-empty" title="正在加载操作过程录像…" />}
        {!loading && loadError && <EmptyState compact className="browser-evidence-empty" title={loadError} />}
        {!loading && !loadError && replay && !frames.length && (
          <EmptyState
            compact
            className="browser-evidence-empty"
            title="暂无可展示的页面画面"
            description="该录像可能全程处于敏感页面或未产生画面帧。"
          />
        )}
        {!loading && !loadError && replay && frames.length > 0 && curFrame && (
          <>
            <div className="browser-replay-toolbar">
              <ActionButton
                variant="primary"
                size="xs"
                className="browser-ctrl-btn is-primary"
                onClick={() => {
                  if (safeIdx >= frames.length - 1) setFrameIdx(0);
                  setPlaying((prev) => !prev);
                }}
              >
                {playing ? '暂停' : '播放'}
              </ActionButton>
              <div className="browser-replay-speed" role="group" aria-label="回放倍速">
                {([0.5, 1, 2] as const).map((factor) => (
                  <ActionButton
                    key={factor}
                    variant="ghost"
                    size="xs"
                    active={speed === factor}
                    className={`browser-ctrl-btn${speed === factor ? ' is-active' : ''}`}
                    onClick={() => setSpeed(factor)}
                  >
                    {`${factor}x`}
                  </ActionButton>
                ))}
              </div>
              <input
                type="range"
                aria-label="录像时间轴"
                min={0}
                max={Math.max(0, frames.length - 1)}
                value={safeIdx}
                onChange={(event) => {
                  setPlaying(false);
                  setDragBox(null);
                  setFrameIdx(Number(event.target.value));
                }}
              />
              <span className="mono tabular-nums">{safeIdx + 1}/{frames.length}</span>
            </div>
            <div className="browser-replay-body">
              <div className="browser-replay-stage">
                <EvidenceCanvas
                  src={`data:image/jpeg;base64,${curFrame.data}`}
                  alt={`录像第 ${safeIdx + 1} 帧`}
                  dragBox={dragBox}
                  fallbackWidth={stageW}
                  fallbackHeight={stageH}
                  onDragStart={() => setPlaying(false)}
                  onDragBoxChange={setDragBox}
                >
                  <AgentTargetOverlay
                    box={activeAction?.box}
                    x={activeAction?.x}
                    y={activeAction?.y}
                    stageWidth={stageW}
                    stageHeight={stageH}
                    minBoxPct={0.8}
                  />
                </EvidenceCanvas>
              </div>
              <aside className="browser-replay-timeline" aria-label="操作步骤时间轴">
                {actions.length === 0 && <EmptyState compact className="browser-evidence-empty" title="无动作标记" />}
                {actions.map((action, idx) => {
                  const actionLabel = ACTION_TEXT[action.kind] || action.kind;
                  const statusLabel = formatBrowserStatusLabel(action.status);
                  const timeText = `${(action.offsetMs / 1000).toFixed(1)}s`;
                  return (
                    <ActionButton
                      key={`${action.ts}-${idx}`}
                      variant="ghost"
                      size="xs"
                      active={action === activeAction}
                      className={`browser-replay-action-item${action === activeAction ? ' is-active' : ''}`}
                      label={`${timeText} ${actionLabel}${statusLabel ? ` ${statusLabel}` : ''}`}
                      onClick={() => jumpToAction(action)}
                    >
                      <span className="browser-replay-action-head">
                        <span className="mono tabular-nums">{timeText}</span>
                        <span>{actionLabel}</span>
                      </span>
                      {statusLabel && <span className="browser-replay-action-status">{statusLabel}</span>}
                    </ActionButton>
                  );
                })}
              </aside>
            </div>
            <form
              className="browser-evidence-modal-foot"
              onSubmit={(event) => {
                event.preventDefault();
                insertFrameFeedback();
              }}
            >
              <input
                type="text"
                aria-label="录像帧修改说明"
                placeholder="在任意帧暂停后框选画面位置并补充说明…"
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
                插入该帧坐标反馈到对话
              </ActionButton>
            </form>
          </>
        )}
      </div>
    </div>
  );
}
