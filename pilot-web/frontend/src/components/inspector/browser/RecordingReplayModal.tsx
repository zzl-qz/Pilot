import { useEffect, useMemo, useRef, useState } from 'react';
import type {
  BrowserEvidenceItem,
  BrowserRecordingAction,
  BrowserRecordingReplay
} from '../../../types/api.js';
import { humanizeError } from '../../../lib/errors.js';
import { formatBrowserStatusLabel } from '../../../lib/browser-mirror.js';
import { api, apiJson } from '../../../api.js';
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
  const [exportingFormat, setExportingFormat] = useState<'mp4' | 'webm' | null>(null);
  const [exportStatus, setExportStatus] = useState<{ ok: boolean; text: string; url?: string } | null>(null);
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

  // 跳过开场约 0s 的 about:blank 空白过渡帧，确保录像打开首屏即为真实页面画面。
  const frames = useMemo(() => {
    const raw = replay?.frames || [];
    const firstReal = raw.findIndex((frame) => frame && frame.url && frame.url !== 'about:blank');
    return firstReal > 0 ? raw.slice(firstReal) : raw;
  }, [replay?.frames]);
  const actions = replay?.actions || [];
  const safeIdx = frames.length ? Math.min(frameIdx, frames.length - 1) : 0;
  const curFrame = frames[safeIdx] || null;
  const startOffsetMs = frames[0]?.offsetMs ?? 0;
  const totalDurationMs = Math.max(
    replay?.durationMs ?? 0,
    frames.length ? frames[frames.length - 1].offsetMs : 0
  );

  // 基于 requestAnimationFrame 的真实时间轴推进：按真实帧时间戳对齐，避免老式 120ms 阶梯卡顿。
  useEffect(() => {
    if (!playing || frames.length <= 1) return undefined;
    if (safeIdx >= frames.length - 1) {
      setPlaying(false);
      return undefined;
    }
    let rafId = 0;
    let lastNow = performance.now();
    let virtualMs = frames[safeIdx]?.offsetMs ?? 0;
    let cursorIdx = safeIdx;
    const endMs = frames[frames.length - 1]?.offsetMs ?? virtualMs;

    const tick = (now: number) => {
      const elapsed = Math.min(120, Math.max(0, now - lastNow));
      lastNow = now;
      virtualMs += elapsed * speed;

      // 若两帧之间空闲超过 1.6s，压缩等待上限使回放紧凑流畅。
      const nextFrame = frames[cursorIdx + 1];
      if (nextFrame) {
        const curOffset = frames[cursorIdx]?.offsetMs ?? 0;
        const maxGap = 1600;
        if (nextFrame.offsetMs - curOffset > maxGap && virtualMs > curOffset + maxGap) {
          virtualMs = nextFrame.offsetMs;
        }
      }

      let nextIdx = cursorIdx;
      while (nextIdx + 1 < frames.length && frames[nextIdx + 1].offsetMs <= virtualMs) {
        nextIdx += 1;
      }
      if (nextIdx !== cursorIdx) {
        cursorIdx = nextIdx;
        setFrameIdx(nextIdx);
      }
      if (cursorIdx >= frames.length - 1 || virtualMs >= endMs) {
        setFrameIdx(frames.length - 1);
        setPlaying(false);
        return;
      }
      rafId = requestAnimationFrame(tick);
    };

    rafId = requestAnimationFrame(tick);
    return () => { cancelAnimationFrame(rafId); };
  }, [playing, speed, frames]);

  let activeAction: BrowserRecordingAction | null = null;
  if (curFrame && actions.length) {
    for (const action of actions) {
      if (action.offsetMs <= curFrame.offsetMs + 140) activeAction = action;
    }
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
          if (event.nativeEvent.isComposing || event.keyCode === 229) return;
          if (event.key === 'Escape') {
            event.stopPropagation();
            event.preventDefault();
            onClose();
            return;
          }
          const target = event.target as HTMLElement | null;
          if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA')) return;
          if (event.key === ' ' && frames.length > 1) {
            event.preventDefault();
            if (safeIdx >= frames.length - 1) setFrameIdx(0);
            setPlaying((prev) => !prev);
          } else if (event.key === 'ArrowLeft' && frames.length > 1) {
            event.preventDefault();
            setPlaying(false);
            setFrameIdx((prev) => Math.max(0, prev - 1));
          } else if (event.key === 'ArrowRight' && frames.length > 1) {
            event.preventDefault();
            setPlaying(false);
            setFrameIdx((prev) => Math.min(frames.length - 1, prev + 1));
          }
        }}
      >
        <div className="browser-evidence-modal-head">
          <span className="browser-evidence-modal-title">
            操作过程录像回放
            {replay && curFrame && (
              <span className="mono tabular-nums">
                {` · ${(Math.max(0, curFrame.offsetMs - startOffsetMs) / 1000).toFixed(1)}s / ${(Math.max(0, totalDurationMs - startOffsetMs) / 1000).toFixed(1)}s`}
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
                  {activeAction && (
                    <AgentTargetOverlay
                      box={activeAction.box}
                      x={activeAction.x}
                      y={activeAction.y}
                      stageWidth={stageW}
                      stageHeight={stageH}
                      minBoxPct={0.8}
                      actionKind={activeAction.kind}
                      actionLabel={activeAction.status}
                      actionTs={activeAction.ts}
                    />
                  )}
                </EvidenceCanvas>
              </div>
              <aside className="browser-replay-timeline" aria-label="操作步骤时间轴">
                {actions.length === 0 && <EmptyState compact className="browser-evidence-empty" title="无动作标记" />}
                {actions.map((action, idx) => {
                  const actionLabel = ACTION_TEXT[action.kind] || action.kind;
                  const statusLabel = formatBrowserStatusLabel(action.status);
                  const timeText = `${(Math.max(0, action.offsetMs - startOffsetMs) / 1000).toFixed(1)}s`;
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
              <ActionButton
                type="button"
                variant="secondary"
                size="sm"
                disabled={Boolean(exportingFormat)}
                onClick={() => {
                  void (async () => {
                    setExportingFormat('mp4');
                    setExportStatus(null);
                    try {
                      const res = await apiJson<{ ok: boolean; downloadUrl?: string; filename?: string; fallbackReason?: string }>(
                        `/api/sessions/${encodeURIComponent(sessionId)}/browser/recordings/${encodeURIComponent(item.id)}/export`,
                        { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ format: 'mp4' }) }
                      );
                      if (res?.ok && res.downloadUrl) {
                        setExportStatus({ ok: true, text: `已导出 ${res.filename || 'recording.mp4'}`, url: res.downloadUrl });
                      } else {
                        setExportStatus({ ok: false, text: res?.fallbackReason || '当前环境未检测到 ffmpeg，已保留逐帧录像' });
                      }
                    } catch (err) {
                      setExportStatus({ ok: false, text: humanizeError(err, { fallback: '导出 MP4 失败' }).message });
                    } finally {
                      setExportingFormat(null);
                    }
                  })();
                }}
              >
                {exportingFormat === 'mp4' ? '导出中…' : '导出 MP4'}
              </ActionButton>
              {exportStatus && (
                <span className="browser-replay-action-status" role="status">
                  {exportStatus.url ? (
                    <a href={exportStatus.url} download>{exportStatus.text}</a>
                  ) : exportStatus.text}
                </span>
              )}
            </form>
          </>
        )}
      </div>
    </div>
  );
}
