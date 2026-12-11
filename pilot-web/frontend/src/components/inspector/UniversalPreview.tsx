import { useEffect, useId, useRef, useState } from 'react';
import { api } from '../../api.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import './universal-preview.css';

type ImageBackdrop = 'checker' | 'light' | 'dark';

function computeZoomStep(current: number, direction: -1 | 1): number {
  if (direction > 0) {
    if (current < 0.25) return 0.25;
    if (current < 2) return Math.min(2, Math.ceil((current + 0.001) * 4) / 4);
    return Math.min(8, Math.ceil((current + 0.001) * 2) / 2);
  }
  if (current > 2) return Math.max(2, Math.floor((current - 0.001) * 2) / 2);
  if (current > 0.25) return Math.max(0.25, Math.floor((current - 0.001) * 4) / 4);
  return Math.max(0.1, Math.floor((current - 0.001) * 10) / 10);
}

export interface ImageFileViewerProps {
  url: string;
  name: string;
  extraBadge?: string;
  onMetaChange?: (meta: { width: number; height: number; zoomPercent: number }) => void;
  onOpenNative?: () => void;
  onDownload?: () => void;
}

export function ImageFileViewer({ url, name, extraBadge, onMetaChange, onOpenNative, onDownload }: ImageFileViewerProps) {
  const [zoom, setZoom] = useState<'fit' | number>('fit');
  const [backdrop, setBackdrop] = useState<ImageBackdrop>('checker');
  const [pixelated, setPixelated] = useState(false);
  const [failed, setFailed] = useState(false);
  const [naturalSize, setNaturalSize] = useState<{ w: number; h: number } | null>(null);
  const [stageSize, setStageSize] = useState<{ w: number; h: number } | null>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const patternId = useId();
  const metaCbRef = useRef(onMetaChange);
  metaCbRef.current = onMetaChange;

  useEffect(() => {
    setZoom('fit');
    setFailed(false);
    setNaturalSize(null);
  }, [url]);

  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return;
    const measure = () => {
      const cs = typeof getComputedStyle === 'function' ? getComputedStyle(stage) : null;
      const padX = cs ? (parseFloat(cs.paddingLeft) || 0) + (parseFloat(cs.paddingRight) || 0) : 32;
      const padY = cs ? (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0) : 32;
      const w = Math.max(1, stage.clientWidth - padX);
      const h = Math.max(1, stage.clientHeight - padY);
      setStageSize((prev) => (prev && prev.w === w && prev.h === h ? prev : { w, h }));
    };
    measure();
    if (typeof ResizeObserver !== 'function') return;
    const observer = new ResizeObserver(measure);
    observer.observe(stage);
    return () => observer.disconnect();
  }, [failed]);

  const fitRatio =
    naturalSize && naturalSize.w > 0 && naturalSize.h > 0 && stageSize
      ? Math.min(stageSize.w / naturalSize.w, stageSize.h / naturalSize.h, 1)
      : 1;
  const effectiveZoom = zoom === 'fit' ? fitRatio : zoom;
  const displayPercent = Math.max(1, Math.round(effectiveZoom * 100));

  useEffect(() => {
    if (!naturalSize) return;
    metaCbRef.current?.({ width: naturalSize.w, height: naturalSize.h, zoomPercent: displayPercent });
  }, [naturalSize, displayPercent]);

  if (failed) {
    return (
      <div className="panel-empty">
        <EmptyState
          borderless
          title="图片加载失败"
          description="可尝试使用系统默认应用打开或下载到本地查看。"
          action={(onOpenNative || onDownload) ? (
            <div className="upv-binary-actions">
              {onOpenNative && <ActionButton size="sm" variant="secondary" label="系统打开" onClick={onOpenNative} />}
              {onDownload && <ActionButton size="sm" variant="secondary" label="下载文件" onClick={onDownload} />}
            </div>
          ) : undefined}
        />
      </div>
    );
  }
  return (
    <div className="upv-media-wrap">
      <div className="upv-subbar">
        <div className="upv-zoom-group" role="group" aria-label="缩放比例控制">
          <IconActionButton
            size="xs"
            variant="secondary"
            label="缩小"
            title="缩小 (Ctrl/Cmd + 滚轮)"
            disabled={zoom !== 'fit' && zoom <= 0.1}
            icon={<span aria-hidden="true">−</span>}
            onClick={() => setZoom(computeZoomStep(effectiveZoom, -1))}
          />
          <span className="upv-zoom-label" aria-live="polite">{`${displayPercent}%`}</span>
          <IconActionButton
            size="xs"
            variant="secondary"
            label="放大"
            title="放大 (Ctrl/Cmd + 滚轮)"
            disabled={zoom !== 'fit' && zoom >= 8}
            icon={<span aria-hidden="true">+</span>}
            onClick={() => setZoom(computeZoomStep(effectiveZoom, 1))}
          />
        </div>
        <span className="upv-subbar-sep" aria-hidden="true" />
        <ActionButton
          size="xs"
          variant={zoom === 'fit' ? 'secondary' : 'ghost'}
          active={zoom === 'fit'}
          label="适应窗口"
          title="适应窗口"
          onClick={() => setZoom('fit')}
        />
        <ActionButton
          size="xs"
          variant={zoom === 1 ? 'secondary' : 'ghost'}
          active={zoom === 1}
          label="1:1"
          title="原始大小 (100%)"
          onClick={() => setZoom(1)}
        />
        <span className="upv-subbar-sep" aria-hidden="true" />
        <div className="upv-zoom-group" role="group" aria-label="画布底色">
          <ActionButton
            size="xs"
            variant={backdrop === 'checker' ? 'secondary' : 'ghost'}
            active={backdrop === 'checker'}
            label="棋盘格"
            title="透明棋盘格底"
            onClick={() => setBackdrop('checker')}
          />
          <ActionButton
            size="xs"
            variant={backdrop === 'light' ? 'secondary' : 'ghost'}
            active={backdrop === 'light'}
            label="浅色"
            title="浅色纯底"
            onClick={() => setBackdrop('light')}
          />
          <ActionButton
            size="xs"
            variant={backdrop === 'dark' ? 'secondary' : 'ghost'}
            active={backdrop === 'dark'}
            label="深色"
            title="深色纯底"
            onClick={() => setBackdrop('dark')}
          />
        </div>
        <ActionButton
          size="xs"
          variant={pixelated ? 'secondary' : 'ghost'}
          active={pixelated}
          label="像素"
          title="切换像素锐化采样 (pixelated)"
          onClick={() => setPixelated((v) => !v)}
        />
        {(naturalSize || extraBadge) && (
          <span className="upv-dim-badge">
            {naturalSize ? `${naturalSize.w} × ${naturalSize.h} px` : ''}
            {naturalSize && extraBadge ? ' · ' : ''}
            {extraBadge || ''}
          </span>
        )}
      </div>
      <div
        ref={stageRef}
        className={`upv-image-stage is-backdrop-${backdrop}`}
        onWheel={(event) => {
          if (!event.ctrlKey && !event.metaKey) return;
          event.preventDefault();
          const dir = event.deltaY < 0 ? 1 : -1;
          setZoom(computeZoomStep(effectiveZoom, dir));
        }}
      >
        {backdrop === 'checker' && (
          <svg className="upv-checker-svg" aria-hidden="true">
            <defs>
              <pattern id={patternId} width="16" height="16" patternUnits="userSpaceOnUse">
                <rect width="16" height="16" className="upv-checker-a" />
                <rect width="8" height="8" className="upv-checker-b" />
                <rect x="8" y="8" width="8" height="8" className="upv-checker-b" />
              </pattern>
            </defs>
            <rect width="100%" height="100%" fill={`url(#${patternId})`} />
          </svg>
        )}
        <img
          src={url}
          alt={name}
          className={`upv-image${zoom === 'fit' ? ' is-fit' : ''}${pixelated ? ' is-pixelated' : ''}`}
          style={
            zoom === 'fit'
              ? undefined
              : naturalSize && naturalSize.w > 0
                ? { width: `${Math.max(1, Math.round(naturalSize.w * zoom))}px`, height: 'auto' }
                : { width: `${Math.round(zoom * 100)}%` }
          }
          onLoad={(event) => {
            const img = event.currentTarget;
            if (img.naturalWidth > 0 && img.naturalHeight > 0) {
              setNaturalSize({ w: img.naturalWidth, h: img.naturalHeight });
            }
          }}
          onError={() => setFailed(true)}
        />
      </div>
    </div>
  );
}

export function MediaFileViewer({
  kind,
  url,
  mimeType,
  onMetaChange
}: {
  kind: 'audio' | 'video';
  url: string;
  mimeType?: string;
  onMetaChange?: (meta: { duration?: number; width?: number; height?: number }) => void;
}) {
  return (
    <div className="upv-media-stage">
      {kind === 'video' ? (
        <video
          key={url}
          className="upv-video"
          controls
          playsInline
          preload="metadata"
          onLoadedMetadata={(e) => {
            const el = e.currentTarget;
            onMetaChange?.({
              duration: Number.isFinite(el.duration) ? el.duration : undefined,
              width: el.videoWidth || undefined,
              height: el.videoHeight || undefined
            });
          }}
        >
          <source src={url} type={mimeType || undefined} />
          当前浏览器不支持此视频编码，请点击「系统打开」查看。
        </video>
      ) : (
        <audio
          key={url}
          className="upv-audio"
          controls
          preload="metadata"
          onLoadedMetadata={(e) => {
            const el = e.currentTarget;
            onMetaChange?.({ duration: Number.isFinite(el.duration) ? el.duration : undefined });
          }}
        >
          <source src={url} type={mimeType || undefined} />
          当前浏览器不支持此音频格式，请点击「系统打开」播放。
        </audio>
      )}
    </div>
  );
}

export function previewRawUrl(sessionId: string | null, workspace: string, path: string, download = false) {
  return api.fileRawUrl(sessionId, workspace, path, download);
}
