// 已遵守 Clean Code 规范版本：v1.0
import { useEffect } from 'react';
import {
  applyDocumentBackground,
  isBackgroundActive,
  type BackgroundScope
} from '../../lib/background.js';
import { useStore } from '../../store.js';
import './wallpaper-backdrop.css';

interface WallpaperBackdropProps {
  readonly scope: BackgroundScope;
}

/**
 * 工作台与对话区的底层背景渲染宿主，仅在当前作用域激活背景图时挂载 DOM。
 *
 * @example
 * <WallpaperBackdrop scope="thread" />
 */
export function WallpaperBackdrop({ scope }: WallpaperBackdropProps) {
  const background = useStore((state) => state.ui.background);
  const isActive = isBackgroundActive(background);

  useEffect(() => {
    if (scope === 'workbench') {
      applyDocumentBackground(background);
    }
  }, [background, scope]);

  if (!isActive || background.scope !== scope) {
    return null;
  }

  return (
    <div className="pilot-bg-backdrop" aria-hidden="true">
      <div className="pilot-bg-image" />
      <div className="pilot-bg-scrim" />
    </div>
  );
}
