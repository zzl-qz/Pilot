/** Pilot 与组件库共用已解析的颜色模式，避免 system 模式移除旧页面的 data-theme。 */
export function systemPrefersDark(): boolean {
  return typeof window !== 'undefined' && !!window.matchMedia?.('(prefers-color-scheme: dark)').matches;
}

export function resolveTheme(mode: string, dark = systemPrefersDark()): 'dark' | 'light' {
  return mode === 'system' ? (dark ? 'dark' : 'light') : mode === 'dark' ? 'dark' : 'light';
}

let themeSwitchRaf = 0;

/**
 * 切换明暗主题时短暂关闭全页 CSS 过渡，确保组件库与工作台样式在同一帧原子翻转，
 * 避免半明半暗或滑块白闪。
 */
export function applyDocumentTheme(mode: string, accent?: string) {
  if (typeof document === 'undefined') return;
  const root = document.documentElement;
  const nextTheme = resolveTheme(mode);
  const prevTheme = root.dataset.theme;
  const switching = Boolean(prevTheme && prevTheme !== nextTheme);
  if (switching) {
    root.classList.add('is-theme-switching');
  }
  root.dataset.theme = nextTheme;
  root.dataset.themeMode = mode;
  if (accent !== undefined) {
    if (accent) root.dataset.accent = accent;
    else delete root.dataset.accent;
  }
  if (switching) {
    // 强制同步应用无过渡样式，再在下一帧恢复正常微交互过渡。
    void root.offsetHeight;
    if (typeof requestAnimationFrame === 'function') {
      if (themeSwitchRaf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(themeSwitchRaf);
      themeSwitchRaf = requestAnimationFrame(() => {
        themeSwitchRaf = requestAnimationFrame(() => {
          themeSwitchRaf = 0;
          root.classList.remove('is-theme-switching');
        });
      });
    } else {
      root.classList.remove('is-theme-switching');
    }
  }
}

export function subscribeSystemTheme(change: () => void): () => void {
  const media = window.matchMedia?.('(prefers-color-scheme: dark)');
  media?.addEventListener?.('change', change);
  return () => media?.removeEventListener?.('change', change);
}

/** 缺少弹层定位能力时，页面提供相同功能的直接操作按钮。 */
export function supportsAnchoredLayers(): boolean {
  return typeof CSS !== 'undefined' && typeof CSS.supports === 'function'
    && CSS.supports('anchor-name', '--pilot-menu')
    && typeof HTMLElement !== 'undefined' && typeof HTMLElement.prototype.showPopover === 'function';
}
