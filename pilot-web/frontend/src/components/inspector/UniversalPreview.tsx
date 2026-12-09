import { useEffect, useRef, useState } from 'react';
import { api } from '../../api.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import './universal-preview.css';

function computeZoomStep(current: number, direction: -1 | 1): number {
  if (direction > 0) {
    if (current < 0.25) return 0.25;
    return Math.min(4, Math.ceil((current + 0.001) * 4) / 4);
  }
  if (current > 0.25) return Math.max(0.25, Math.floor((current - 0.001) * 4) / 4);
  return Math.max(0.1, Math.floor((current - 0.001) * 10) / 10);
}

export function ImageFileViewer({ url, name }: { url: string; name: string }) {
  const [zoom, setZoom] = useState<'fit' | number>('fit');
  const [failed, setFailed] = useState(false);
  const [naturalSize, setNaturalSize] = useState<{ w: number; h: number } | null>(null);
  const [stageSize, setStageSize] = useState<{ w: number; h: number } | null>(null);
  const stageRef = useRef<HTMLDivElement>(null);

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

  if (failed) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="图片加载失败" description="可点击上方「系统打开」或「下载」查看。" />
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
            title="缩小"
            disabled={zoom !== 'fit' && zoom <= 0.1}
            icon={<span aria-hidden="true">−</span>}
            onClick={() => setZoom(computeZoomStep(effectiveZoom, -1))}
          />
          <span className="upv-zoom-label" aria-live="polite">{`${displayPercent}%`}</span>
          <IconActionButton
            size="xs"
            variant="secondary"
            label="放大"
            title="放大"
            disabled={zoom !== 'fit' && zoom >= 4}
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
      </div>
      <div ref={stageRef} className="upv-image-stage">
        <img
          src={url}
          alt={name}
          className={`upv-image${zoom === 'fit' ? ' is-fit' : ''}`}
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

export function MediaFileViewer({ kind, url, mimeType }: { kind: 'audio' | 'video'; url: string; mimeType?: string }) {
  return (
    <div className="upv-media-stage">
      {kind === 'video' ? (
        <video key={url} className="upv-video" controls playsInline preload="metadata">
          <source src={url} type={mimeType || undefined} />
          当前浏览器不支持此视频编码，请点击「系统打开」查看。
        </video>
      ) : (
        <audio key={url} className="upv-audio" controls preload="metadata">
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
