import {
  useEffect, useMemo, useRef, useState,
  type DragEvent as ReactDragEvent, type MouseEvent as ReactMouseEvent
} from 'react';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore, type IdeTab } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import {
  disambiguateTabPaths, scrollActiveChildIntoView, useHorizontalWheelScroll
} from './ide-scroll-strip.js';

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

/**
 * JetBrains IDEA 风格多文件标签栏：
 * - 支持传统鼠标上下滚轮横向滚动 + 触控板原生横滑；
 * - 激活标签自动滚入视野 + 同名文件父目录消歧 + 拖拽排序；
 * - 溢出边缘阴影提示 + 右侧固定「全部打开标签」下拉清单；
 * - 中键关闭、右键完整上下文菜单与无割裂整块激活态。
 */
export function IdeTabBar({ tabs, activePath }: IdeTabBarProps) {
  const [menu, setMenu] = useState<TabMenuState | null>(null);
  const [overflowOpen, setOverflowOpen] = useState(false);
  const [dragPath, setDragPath] = useState<string | null>(null);
  const [dropTargetPath, setDropTargetPath] = useState<string | null>(null);

  const trackRef = useRef<HTMLDivElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);
  const overflowRef = useRef<HTMLDivElement | null>(null);

  const tabSignature = `${tabs.length}:${tabs.map((t) => t.path).join('|')}`;
  const overflow = useHorizontalWheelScroll(trackRef, tabSignature);
  const dirHints = useMemo(() => disambiguateTabPaths(tabs), [tabs]);

  useEffect(() => {
    if (!activePath) return;
    scrollActiveChildIntoView(trackRef.current, '.ide-tab-item.is-active');
  }, [activePath, tabs.length]);

  useEffect(() => {
    if (!overflow.hasOverflow && overflowOpen) setOverflowOpen(false);
  }, [overflow.hasOverflow, overflowOpen]);

  useEffect(() => {
    if ((!menu && !overflowOpen) || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      const target = event.target as Node;
      if (menu && menuRef.current && !menuRef.current.contains(target)) setMenu(null);
      if (overflowOpen && overflowRef.current && !overflowRef.current.contains(target)) setOverflowOpen(false);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setMenu(null);
        setOverflowOpen(false);
      }
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [menu, overflowOpen]);

  const openContextMenu = (event: ReactMouseEvent, path: string) => {
    event.preventDefault();
    setOverflowOpen(false);
    const maxX = typeof window !== 'undefined' ? Math.max(12, window.innerWidth - 210) : event.clientX;
    const maxY = typeof window !== 'undefined' ? Math.max(12, window.innerHeight - 240) : event.clientY;
    setMenu({
      path,
      x: Math.max(8, Math.min(event.clientX, maxX)),
      y: Math.max(8, Math.min(event.clientY, maxY))
    });
  };

  const handleDragStart = (event: ReactDragEvent, path: string) => {
    setDragPath(path);
    event.dataTransfer.effectAllowed = 'move';
    event.dataTransfer.setData('text/plain', path);
  };

  const handleDragOver = (event: ReactDragEvent, path: string) => {
    if (!dragPath || dragPath === path) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = 'move';
    if (dropTargetPath !== path) setDropTargetPath(path);
  };

  const handleDrop = (event: ReactDragEvent, targetPath: string) => {
    event.preventDefault();
    const source = dragPath || event.dataTransfer.getData('text/plain');
    if (source && source !== targetPath) {
      useIdeStore.getState().reorderTab(source, targetPath);
    }
    setDragPath(null);
    setDropTargetPath(null);
  };

  const renderTabLabel = (tab: IdeTab, dirHint?: string) => (
    <>
      <IdeFileIcon name={tab.title} />
      <span className="ide-tab-title">{tab.title}</span>
      {dirHint && <span className="ide-tab-dir">{dirHint}</span>}
      {tab.dirty && <span className="ide-tab-dirty" aria-label="未保存修改" />}
    </>
  );

  const closeHint = formatIdeShortcut('close-tab', 'jetbrains');
  const menuIndex = menu ? tabs.findIndex((t) => t.path === menu.path) : -1;
  const hasOthers = tabs.length > 1;
  const hasRight = menuIndex >= 0 && menuIndex < tabs.length - 1;
  const tabbarClasses = [
    'ide-tabbar',
    overflow.overflowLeft ? 'is-overflow-left' : '',
    overflow.overflowRight ? 'is-overflow-right' : ''
  ].filter(Boolean).join(' ');

  return (
    <div className={tabbarClasses}>
      <div
        ref={trackRef}
        className="ide-tabbar-track"
        role="tablist"
        aria-label="已打开文件标签"
        title={overflow.hasOverflow ? '支持鼠标上下滚轮左右滑动标签，或拖拽调整顺序' : undefined}
      >
        {tabs.map((tab) => {
          const isActive = tab.path === activePath;
          const dirHint = dirHints[tab.path];
          const isDropTarget = dropTargetPath === tab.path && dragPath !== tab.path;
          const itemClass = [
            'ide-tab-item',
            isActive ? 'is-active' : '',
            dragPath === tab.path ? 'is-dragging' : '',
            isDropTarget ? 'is-drop-before' : ''
          ].filter(Boolean).join(' ');

          return (
            <div
              key={tab.path}
              className={itemClass}
              draggable
              onDragStart={(e) => handleDragStart(e, tab.path)}
              onDragOver={(e) => handleDragOver(e, tab.path)}
              onDragLeave={() => { if (dropTargetPath === tab.path) setDropTargetPath(null); }}
              onDrop={(e) => handleDrop(e, tab.path)}
              onDragEnd={() => { setDragPath(null); setDropTargetPath(null); }}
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
                {renderTabLabel(tab, dirHint)}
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
      </div>

      {overflow.hasOverflow && (
        <div ref={overflowRef} className="ide-tabbar-overflow">
          <ActionButton
            id="ide-tabbar-overflow-btn"
            size="xs"
            variant="ghost"
            className="ide-tabbar-overflow-btn"
            aria-expanded={overflowOpen}
            aria-haspopup="menu"
            title={`查看全部 ${tabs.length} 个已打开标签（亦可在标签栏直接上下滚动鼠标滑轮左右移动）`}
            onClick={() => { setMenu(null); setOverflowOpen((prev) => !prev); }}
          >
            <span className="ide-tabbar-overflow-count">{tabs.length}</span>
            <span className="ide-tabbar-overflow-chevron" aria-hidden="true"><Icon name="chevron" /></span>
          </ActionButton>

          {overflowOpen && (
            <div className="ide-tabbar-overflow-menu" role="menu" aria-label="全部已打开文件标签">
              <div className="ide-tabbar-overflow-head">已打开文件（{tabs.length}）</div>
              <div className="ide-tabbar-overflow-list">
                {tabs.map((tab) => {
                  const isActive = tab.path === activePath;
                  const dirHint = dirHints[tab.path];
                  return (
                    <div key={tab.path} className={`ide-tabbar-overflow-row${isActive ? ' is-active' : ''}`}>
                      <ActionButton
                        role="menuitem"
                        size="xs"
                        variant="ghost"
                        className="ide-tabbar-overflow-item"
                        title={tab.path}
                        onClick={() => { useIdeStore.getState().setActiveTab(tab.path); setOverflowOpen(false); }}
                      >
                        {renderTabLabel(tab, dirHint)}
                      </ActionButton>
                      <IconActionButton
                        size="xs"
                        variant="ghost"
                        label={`关闭 ${tab.title}`}
                        icon={<Icon name="close" />}
                        onClick={() => useIdeStore.getState().closeTab(tab.path)}
                      />
                    </div>
                  );
                })}
              </div>
            </div>
          )}
        </div>
      )}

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
