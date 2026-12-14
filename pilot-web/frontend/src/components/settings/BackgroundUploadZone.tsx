// 已遵守 Clean Code 规范版本：v1.0
import { useRef, useState, type ClipboardEvent, type DragEvent, type RefObject } from 'react';
import type { BackgroundConfig } from '../../lib/background.js';
import type { AccentName } from '../../lib/background-accent.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';

export const ACCENT_LABELS: Record<AccentName, string> = {
  sky: '天蓝',
  blue: '靛蓝',
  violet: '紫罗兰',
  green: '松绿',
  amber: '暖橙',
  rose: '玫红'
};

interface CustomUploadZoneProps {
  readonly background: BackgroundConfig;
  readonly isUploading: boolean;
  readonly onUploadFile: (file: File) => void;
  readonly onActivateCustom: () => void;
  readonly onRemoveCustom: () => void;
}

interface CustomUploadActionsProps {
  readonly background: BackgroundConfig;
  readonly isUploading: boolean;
  readonly onPick: () => void;
  readonly onActivateCustom: () => void;
  readonly onRemoveCustom: () => void;
}

interface AccentRecommendationBarProps {
  readonly recommendedAccent: AccentName;
  readonly currentAccent: string;
  readonly onApply: (accent: AccentName) => void;
}

function resolvePreviewUrl(background: BackgroundConfig): string {
  if (!background.hasCustomImage) return '';
  const version = encodeURIComponent(background.customImageVersion || '1');
  return `/api/settings/appearance/background?v=${version}`;
}

function CustomUploadInfo({ background }: { readonly background: BackgroundConfig }) {
  const previewUrl = resolvePreviewUrl(background);
  const titleText = background.hasCustomImage
    ? background.customImageName || '已上传自定义背景'
    : '自定义本地图片';
  return (
    <div className="bg-dropzone-info">
      {previewUrl
        ? <img className="bg-custom-thumb" src={previewUrl} alt="自定义背景预览" />
        : <span className="bg-dropzone-icon"><Icon name="image" /></span>}
      <div className="bg-dropzone-copy">
        <div className="bg-dropzone-title">{titleText}</div>
        <div className="bg-dropzone-meta">
          支持点击选图、拖拽或粘贴（PNG / JPG / WebP / GIF，最大 10 MB，保存于 .pilot）
        </div>
      </div>
    </div>
  );
}

function CustomUploadActions(props: CustomUploadActionsProps) {
  const { background, isUploading, onPick, onActivateCustom, onRemoveCustom } = props;
  const pickLabel = background.hasCustomImage ? '更换图片' : '选择图片';
  return (
    <div className="bg-dropzone-actions">
      {background.hasCustomImage && background.mode !== 'custom' && (
        <ActionButton id="bg-use-custom" size="sm" variant="secondary" label="使用此图"
          disabled={isUploading} onClick={onActivateCustom} />
      )}
      <ActionButton id="bg-pick-file" size="sm" variant="secondary" label={pickLabel}
        disabled={isUploading} aria-busy={isUploading} onClick={onPick} />
      {background.hasCustomImage && (
        <ActionButton id="bg-remove-custom" size="sm" variant="danger" label="移除"
          disabled={isUploading} onClick={onRemoveCustom} />
      )}
    </div>
  );
}

function HiddenImageInput({ inputRef, onPickFile }: {
  readonly inputRef: RefObject<HTMLInputElement | null>;
  readonly onPickFile: (file: File) => void;
}) {
  return (
    <input ref={inputRef} id="bg-file-input" type="file"
      accept="image/png,image/jpeg,image/webp,image/gif" hidden
      onChange={(event) => {
        const pickedFile = event.target.files?.[0];
        event.target.value = '';
        if (pickedFile) onPickFile(pickedFile);
      }} />
  );
}

function useImageDropHandlers(isUploading: boolean, onUploadFile: (file: File) => void) {
  const [isDragging, setIsDragging] = useState(false);
  const handleDrop = (event: DragEvent<HTMLDivElement>) => {
    event.preventDefault();
    setIsDragging(false);
    const droppedFile = event.dataTransfer?.files?.[0];
    if (droppedFile && !isUploading) onUploadFile(droppedFile);
  };
  const handlePaste = (event: ClipboardEvent<HTMLDivElement>) => {
    const pastedFile = event.clipboardData?.files?.[0];
    if (!pastedFile || isUploading) return;
    event.preventDefault();
    onUploadFile(pastedFile);
  };
  return { isDragging, setIsDragging, handleDrop, handlePaste };
}

/**
 * 自定义背景图上传卡片：支持点击选择、拖拽投放与剪贴板粘贴。
 *
 * @example
 * <CustomUploadZone background={bg} isUploading={false} onUploadFile={upload} />
 */
export function CustomUploadZone(props: CustomUploadZoneProps) {
  const { background, isUploading, onUploadFile, onActivateCustom, onRemoveCustom } = props;
  const fileInputRef = useRef<HTMLInputElement>(null);
  const { isDragging, setIsDragging, handleDrop, handlePaste } = useImageDropHandlers(isUploading, onUploadFile);
  const dropzoneClass = isDragging ? 'bg-dropzone is-dragging' : 'bg-dropzone';
  return (
    <div className={dropzoneClass} tabIndex={0} aria-label="自定义背景图片上传区，支持拖拽或粘贴图片"
      onDragOver={(event) => { event.preventDefault(); setIsDragging(true); }}
      onDragLeave={() => setIsDragging(false)} onDrop={handleDrop} onPaste={handlePaste}>
      <HiddenImageInput inputRef={fileInputRef} onPickFile={onUploadFile} />
      <CustomUploadInfo background={background} />
      <CustomUploadActions background={background} isUploading={isUploading}
        onPick={() => fileInputRef.current?.click()}
        onActivateCustom={onActivateCustom} onRemoveCustom={onRemoveCustom} />
    </div>
  );
}

/**
 * 壁纸强调色智能推荐条：展示采样颜色并支持一键同步应用。
 *
 * @example
 * <AccentRecommendationBar recommendedAccent="sky" currentAccent="rose" onApply={setAccent} />
 */
export function AccentRecommendationBar({
  recommendedAccent,
  currentAccent,
  onApply
}: AccentRecommendationBarProps) {
  const isMatched = currentAccent === recommendedAccent;
  const accentLabel = ACCENT_LABELS[recommendedAccent];
  return (
    <div className="bg-accent-bar" id="bg-accent-recommendation">
      <span className="bg-accent-info">
        <span className={`settings-color is-${recommendedAccent} bg-accent-dot`} aria-hidden="true" />
        <span>壁纸推荐强调色：<strong>{accentLabel}</strong></span>
      </span>
      {isMatched
        ? <span className="bg-accent-matched">已匹配当前壁纸</span>
        : <ActionButton id="bg-apply-accent" size="xs" variant="secondary"
            label={`应用${accentLabel}`} onClick={() => onApply(recommendedAccent)} />}
    </div>
  );
}
