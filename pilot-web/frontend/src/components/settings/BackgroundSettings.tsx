// 已遵守 Clean Code 规范版本：v1.0
import { useEffect, useRef, useState } from 'react';
import { SegmentedControl, SegmentedControlItem } from '@astryxdesign/core/SegmentedControl';
import {
  BUILT_IN_WALLPAPERS,
  isBackgroundActive,
  resolveRecommendedAccent,
  type BackgroundConfig,
  type BackgroundScope
} from '../../lib/background.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { AccentRecommendationBar, CustomUploadZone } from './BackgroundUploadZone.js';
import './BackgroundSettings.css';

interface PresetCardProps {
  readonly label: string;
  readonly isSelected: boolean;
  readonly isBusy: boolean;
  readonly thumbUrl?: string;
  readonly title?: string;
  readonly onSelect: () => void;
}

interface PresetGalleryProps {
  readonly background: BackgroundConfig;
  readonly isBusy: boolean;
  readonly onSelectNone: () => void;
  readonly onSelectPreset: (presetId: string) => void;
}

interface BackgroundSliderRowProps {
  readonly id: string;
  readonly label: string;
  readonly value: number;
  readonly min: number;
  readonly max: number;
  readonly unit: string;
  readonly title?: string;
  readonly onChange: (value: number) => void;
}

interface BackgroundControlsProps {
  readonly background: BackgroundConfig;
  readonly onScopeChange: (scope: BackgroundScope) => void;
  readonly onSliderChange: (field: 'opacity' | 'blur', value: number) => void;
}

function PresetCard({ label, isSelected, isBusy, thumbUrl, title, onSelect }: PresetCardProps) {
  const thumbClass = thumbUrl ? 'bg-preset-thumb' : 'bg-preset-thumb is-none';
  const thumbStyle = thumbUrl ? { backgroundImage: `url("${thumbUrl}")` } : undefined;
  return (
    <ActionButton variant="ghost" size="sm" className="bg-preset-card" label={label}
      active={isSelected} disabled={isBusy} title={title} onClick={onSelect}>
      <span className={thumbClass} style={thumbStyle}>
        {isSelected && <span className="bg-preset-check"><Icon name="check" /></span>}
      </span>
      <span className="bg-preset-name">{label}</span>
    </ActionButton>
  );
}

function PresetGallery({ background, isBusy, onSelectNone, onSelectPreset }: PresetGalleryProps) {
  return (
    <div className="bg-preset-grid" role="group" aria-label="背景壁纸选择">
      <PresetCard label="默认纯色" isSelected={background.mode === 'none'} isBusy={isBusy}
        onSelect={onSelectNone} />
      {BUILT_IN_WALLPAPERS.map((wallpaper) => (
        <PresetCard key={wallpaper.id} label={wallpaper.label} title={wallpaper.description}
          thumbUrl={wallpaper.url} isBusy={isBusy}
          isSelected={background.mode === 'preset' && background.presetId === wallpaper.id}
          onSelect={() => onSelectPreset(wallpaper.id)} />
      ))}
    </div>
  );
}

function BackgroundSliderRow(props: BackgroundSliderRowProps) {
  return (
    <label className="bg-slider-row" htmlFor={props.id} title={props.title}>
      <span className="bg-slider-label">{props.label}</span>
      <input id={props.id} className="bg-slider-input" type="range" min={props.min} max={props.max}
        step={1} value={props.value} onChange={(event) => props.onChange(Number(event.target.value))} />
      <span className="bg-slider-value">{props.value}{props.unit}</span>
    </label>
  );
}

function BackgroundScopeRow({ scope, onScopeChange }: {
  readonly scope: BackgroundScope;
  readonly onScopeChange: (scope: BackgroundScope) => void;
}) {
  return (
    <div className="settings-row">
      <div>
        <h4>显示范围</h4>
        <p>选择“整个工作台”可让 IDE 和对话区共用背景图。选择“仅对话区”时，文件树和代码区保持纯色。</p>
      </div>
      <SegmentedControl id="bg-scope-options" label="背景显示范围" value={scope}
        onChange={(nextValue) => onScopeChange(nextValue === 'workbench' ? 'workbench' : 'thread')}>
        <SegmentedControlItem value="thread" label="仅对话区" />
        <SegmentedControlItem value="workbench" label="整个工作台" />
      </SegmentedControl>
    </div>
  );
}

function BackgroundControls({ background, onScopeChange, onSliderChange }: BackgroundControlsProps) {
  return (
    <div className="bg-controls-grid">
      <BackgroundScopeRow scope={background.scope} onScopeChange={onScopeChange} />
      <BackgroundSliderRow id="bg-opacity-slider" label="背景可见度" value={background.opacity}
        min={10} max={100} unit="%"
        title="100% 为原图零遮罩；调低将叠加轻柔遮罩增强文字对比度"
        onChange={(value) => onSliderChange('opacity', value)} />
      <BackgroundSliderRow id="bg-blur-slider" label="背景模糊" value={background.blur}
        min={0} max={24} unit="px"
        title="0px 为原图锐利无模糊；调高可柔化背景细节"
        onChange={(value) => onSliderChange('blur', value)} />
    </div>
  );
}

function useBackgroundUpload(setUploadError: (message: string) => void) {
  const [isUploading, setIsUploading] = useState(false);
  const uploadFile = async (file: File) => {
    setUploadError('');
    setIsUploading(true);
    try {
      const outcome = await useStore.getState().uploadBackground(file);
      if (!outcome.ok) setUploadError(outcome.error || '上传背景图片失败');
    } finally {
      setIsUploading(false);
    }
  };
  return { isUploading, uploadFile };
}

function clearTimer(timerRef: { current: ReturnType<typeof setTimeout> | null }): void {
  if (!timerRef.current) return;
  clearTimeout(timerRef.current);
  timerRef.current = null;
}

function flushSliderPersist(timerRef: { current: ReturnType<typeof setTimeout> | null }): void {
  if (!timerRef.current) return;
  clearTimer(timerRef);
  const latest = useStore.getState().ui.background;
  void useStore.getState().updateBackground({ opacity: latest.opacity, blur: latest.blur }, { persist: true });
}

function useBackgroundSliderPersist() {
  const persistTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  useEffect(() => {
    void useStore.getState().loadBackground();
    return () => flushSliderPersist(persistTimerRef);
  }, []);
  const changeSlider = (field: 'opacity' | 'blur', nextValue: number) => {
    void useStore.getState().updateBackground({ [field]: nextValue }, { persist: false });
    clearTimer(persistTimerRef);
    persistTimerRef.current = setTimeout(() => {
      persistTimerRef.current = null;
      const latest = useStore.getState().ui.background;
      void useStore.getState().updateBackground({ opacity: latest.opacity, blur: latest.blur }, { persist: true });
    }, 200);
  };
  return { changeSlider, cancelSliderPersist: () => clearTimer(persistTimerRef) };
}

function BackgroundSectionHeading({ isActive, isBusy, onReset }: {
  readonly isActive: boolean;
  readonly isBusy: boolean;
  readonly onReset: () => void;
}) {
  return (
    <div className="bg-settings-head">
      <div>
        <h3>工作区背景图</h3>
        <p>选择内置精选壁纸或上传自定义图片（支持 100% 原图直出与局部毛玻璃护眼，持久化到本机 .pilot）。</p>
      </div>
      {isActive && (
        <ActionButton id="bg-reset-default" size="sm" variant="subtle" label="恢复默认"
          disabled={isBusy} onClick={onReset} />
      )}
    </div>
  );
}

function BackgroundActiveExtras({ background, accent, onSliderChange }: {
  readonly background: BackgroundConfig;
  readonly accent: string;
  readonly onSliderChange: (field: 'opacity' | 'blur', value: number) => void;
}) {
  const recommendedAccent = resolveRecommendedAccent(background);
  return (
    <>
      {recommendedAccent && (
        <AccentRecommendationBar recommendedAccent={recommendedAccent} currentAccent={accent}
          onApply={(nextAccent) => useStore.getState().setAccent(nextAccent)} />
      )}
      <BackgroundControls background={background}
        onScopeChange={(scope) => void useStore.getState().updateBackground({ scope })}
        onSliderChange={onSliderChange} />
    </>
  );
}

function useBackgroundPanelState() {
  const [uploadError, setUploadError] = useState('');
  const { isUploading, uploadFile } = useBackgroundUpload(setUploadError);
  const { changeSlider, cancelSliderPersist } = useBackgroundSliderPersist();
  const updateMode = (patch: { mode: 'none' | 'preset' | 'custom'; presetId?: string }) => {
    cancelSliderPersist();
    setUploadError('');
    void useStore.getState().updateBackground(patch);
  };
  const resetAll = () => {
    cancelSliderPersist();
    setUploadError('');
    void useStore.getState().resetBackground();
  };
  return { isUploading, uploadError, uploadFile, changeSlider, updateMode, resetAll };
}

/**
 * 外观设置中的自定义背景图模块：支持内置精选壁纸、本地上传与模糊/可见度实时预览。
 *
 * @example
 * <BackgroundSettings />
 */
export function BackgroundSettings() {
  const background = useStore((state) => state.ui.background);
  const accent = useStore((state) => state.ui.accent);
  const { isUploading, uploadError, uploadFile, changeSlider, updateMode, resetAll } = useBackgroundPanelState();
  const isActive = isBackgroundActive(background);
  return (
    <section className="settings-group" id="settings-background">
      <BackgroundSectionHeading isActive={isActive} isBusy={isUploading} onReset={resetAll} />
      <PresetGallery background={background} isBusy={isUploading}
        onSelectNone={() => updateMode({ mode: 'none' })}
        onSelectPreset={(presetId) => updateMode({ mode: 'preset', presetId })} />
      <CustomUploadZone background={background} isUploading={isUploading} onUploadFile={uploadFile}
        onActivateCustom={() => updateMode({ mode: 'custom' })} onRemoveCustom={resetAll} />
      {uploadError && <p className="bg-error-text" role="alert">{uploadError}</p>}
      {isActive && <BackgroundActiveExtras background={background} accent={accent} onSliderChange={changeSlider} />}
    </section>
  );
}
