import { useEffect, useRef, useState, type MouseEvent as ReactMouseEvent } from 'react';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore, type IdeTab } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';

interface TabMenuState {
  path: string;
  x: number;
  y: number;
}

interface IdeTabBarProps {
  tabs: IdeTab[];
  activePath: string | null;
}

async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator?.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch (error) {
    void error;
  }
  return false;
}

/** JetBrains IDEA 风格多文件标签栏：彩色文件图标、中键关闭与右键上下文菜单。 */
export function IdeTabBar({ tabs, activePath }: IdeTabBarProps) {
  const [menu, setMenu] = useState<TabMenuState | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!menu || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (menuRef.current && !menuRef.current.contains(event.target as Node)) setMenu(null);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setMenu(null);
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [menu]);

  const openContextMenu = (event: ReactMouseEvent, path: string) => {
    event.preventDefault();
    const maxX = typeof window !== 'undefined' ? Math.max(12, window.innerWidth - 210) : event.clientX;
    const maxY = typeof window !== 'undefined' ? Math.max(12, window.innerHeight - 240) : event.clientY;
    setMenu({
      path,
      x: Math.max(8, Math.min(event.clientX, maxX)),
      y: Math.max(8, Math.min(event.clientY, maxY))
    });
  };

  const closeHint = formatIdeShortcut('close-tab', 'jetbrains');
  const menuIndex = menu ? tabs.findIndex((t) => t.path === menu.path) : -1;
  const hasOthers = tabs.length > 1;
  const hasRight = menuIndex >= 0 && menuIndex < tabs.length - 1;

  return (
    <div className="ide-tabbar" role="tablist" aria-label="已打开文件标签">
      {tabs.map((tab) => {
        const isActive = tab.path === activePath;
        return (
          <div
            key={tab.path}
            className={`ide-tab-item ${isActive ? 'is-active' : ''}`}
            onContextMenu={(event) => openContextMenu(event, tab.path)}
            onAuxClick={(event) => {
              if (event.button === 1) {
                event.preventDefault();
                useIdeStore.getState().closeTab(tab.path);
              }
            }}
          >
            <ActionButton
              role="tab"
              variant="ghost"
              size="xs"
              aria-selected={isActive}
              title={tab.path}
              className={`ide-tab-btn ${isActive ? 'is-active' : ''}`}
              onClick={() => useIdeStore.getState().setActiveTab(tab.path)}
            >
              <IdeFileIcon name={tab.title} />
              <span className="ide-tab-title">{tab.title}</span>
              {tab.dirty && <span className="ide-tab-dirty" aria-label="未保存修改" />}
            </ActionButton>
            <IconActionButton
              size="xs"
              variant="ghost"
              label={`关闭 ${tab.title}`}
              title={`关闭 ${tab.title} (${closeHint})`}
              className="ide-tab-close"
              icon={<Icon name="close" />}
              onClick={() => useIdeStore.getState().closeTab(tab.path)}
            />
          </div>
        );
      })}

      {menu && (
        <div
          ref={menuRef}
          className="ide-context-menu"
          role="menu"
          aria-label="标签页操作菜单"
          data-workbench-menu-open="true"
          style={{ top: `${menu.y}px`, left: `${menu.x}px` }}
        >
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
            onClick={() => { useIdeStore.getState().closeTab(menu.path); setMenu(null); }}
          >
            <span>关闭当前标签</span>
            <kbd className="ide-kbd">{closeHint}</kbd>
          </ActionButton>
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
            disabled={!hasOthers}
            onClick={() => { useIdeStore.getState().closeOtherTabs(menu.path); setMenu(null); }}
          >
            <span>关闭其他标签</span>
          </ActionButton>
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
            disabled={!hasRight}
            onClick={() => { useIdeStore.getState().closeTabsToRight(menu.path); setMenu(null); }}
          >
            <span>关闭右侧标签</span>
          </ActionButton>
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
            onClick={() => { useIdeStore.getState().closeAllTabs(); setMenu(null); }}
          >
            <span>关闭全部标签</span>
          </ActionButton>
          <div className="ide-ctx-sep" role="separator" />
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
            onClick={() => { useIdeStore.getState().requestLocateInTree(menu.path); setMenu(null); }}
          >
            <span className="ide-ctx-label">
              <IdeIcon name="locate-file" colored />
              <span>在项目树中定位</span>
            </span>
          </ActionButton>
          <ActionButton
            role="menuitem"
            size="xs"
            variant="ghost"
            className="ide-ctx-item"
            onClick={() => {
              void copyText(menu.path).then((ok) => {
                useIdeStore.getState().setNotice({
                  tone: ok ? 'ok' : 'warn',
                  text: ok ? `已复制路径：${menu.path}` : `路径：${menu.path}`
                });
              });
              setMenu(null);
            }}
          >
            <span className="ide-ctx-label">
              <Icon name="copy" />
              <span>复制相对路径</span>
            </span>
          </ActionButton>
        </div>
      )}
    </div>
  );
}
