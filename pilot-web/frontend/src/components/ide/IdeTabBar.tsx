import {
  useCallback, useEffect, useMemo, useRef, useState,
  type DragEvent as ReactDragEvent, type MouseEvent as ReactMouseEvent
} from 'react';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore, type IdeTab } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { Modal } from '../Modal.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import {
  disambiguateTabPaths, scrollActiveChildIntoView, useHorizontalWheelScroll
} from './ide-scroll-strip.js';
import { copyTextWithNotice } from './ide-tree-helpers.js';

interface TabMenuState {
  path: string;
  x: number;
  y: number;
}

interface IdeTabBarProps {
  tabs: IdeTab[];
  activePath: string | null;
  sessionId?: string | null;
  workspace?: string;
  closeRequest?: { path: string; nonce: number } | null;
}

/**
 * 极简多文件标签栏：
 * - 支持横向滚轮、拖拽重排、同名父目录消歧与溢出清单；
 * - 关闭脏标签弹出轻确认（保存并关闭 / 放弃修改 / 取消），防数据误丢。
 */
export function IdeTabBar({ tabs, activePath, sessionId = null, workspace = '', closeRequest = null }: IdeTabBarProps) {
  const keymap = useIdeStore((s) => s.keymap);
  const [menu, setMenu] = useState<TabMenuState | null>(null);
  const [overflowOpen, setOverflowOpen] = useState(false);
  const [dragPath, setDragPath] = useState<string | null>(null);
  const [dropTargetPath, setDropTargetPath] = useState<string | null>(null);
  const [dirtyClosePath, setDirtyClosePath] = useState<string | null>(null);
  const [savingBeforeClose, setSavingBeforeClose] = useState(false);

  const trackRef = useRef<HTMLDivElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);
  const overflowRef = useRef<HTMLDivElement | null>(null);
  const lastCloseNonceRef = useRef(0);

  const tabSignature = `${tabs.length}:${tabs.map((t) => t.path).join('|')}`;
  const overflow = useHorizontalWheelScroll(trackRef, tabSignature);
  const dirHints = useMemo(() => disambiguateTabPaths(tabs), [tabs]);

  const requestCloseTab = useCallback((path: string) => {
    if (!path) return;
    const closed = useIdeStore.getState().closeTab(path);
    if (!closed) {
      const target = useIdeStore.getState().tabs.find((t) => t.path === path);
      if (target?.dirty) setDirtyClosePath(path);
    }
  }, []);

  useEffect(() => {
    if (!closeRequest || closeRequest.nonce <= lastCloseNonceRef.current) return;
    lastCloseNonceRef.current = closeRequest.nonce;
    requestCloseTab(closeRequest.path);
  }, [closeRequest, requestCloseTab]);

  useEffect(() => {
    if (!activePath) return;
    scrollActiveChildIntoView(trackRef.current, '.ide-tab-item.is-active');
  }, [activePath, tabSignature, overflow.hasOverflow]);

  useEffect(() => {
    const el = trackRef.current;
    if (!el || !activePath || typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(() => {
      scrollActiveChildIntoView(el, '.ide-tab-item.is-active');
    });
    ro.observe(el);
    return () => ro.disconnect();
  }, [activePath]);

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

  const dirtyCloseTab = dirtyClosePath ? tabs.find((t) => t.path === dirtyClosePath) ?? null : null;

  const handleSaveAndClose = async () => {
    if (!dirtyClosePath || savingBeforeClose) return;
    setSavingBeforeClose(true);
    try {
      const ok = await useIdeStore.getState().saveActiveTab(sessionId, workspace, dirtyClosePath);
      if (ok) {
        useIdeStore.getState().closeTab(dirtyClosePath, { force: true });
        setDirtyClosePath(null);
      } else {
        setDirtyClosePath(null);
      }
    } finally {
      setSavingBeforeClose(false);
    }
  };

  const handleDiscardAndClose = () => {
    if (!dirtyClosePath) return;
    useIdeStore.getState().closeTab(dirtyClosePath, { force: true });
    setDirtyClosePath(null);
  };

  const renderTabLabel = (tab: IdeTab, dirHint?: string) => (
    <>
      <IdeFileIcon name={tab.title} />
      <span className="ide-tab-title">{tab.title}</span>
      {dirHint && <span className="ide-tab-dir">{dirHint}</span>}
      {tab.dirty && <span className="ide-tab-dirty" aria-label="未保存修改" />}
    </>
  );

  const closeHint = formatIdeShortcut('close-tab', keymap);
  const menuIndex = menu ? tabs.findIndex((t) => t.path === menu.path) : -1;
  const menuTab = menuIndex >= 0 ? tabs[menuIndex] : null;
  const dirtyCount = useMemo(() => tabs.filter((t) => t.dirty).length, [tabs]);
  const hasUnmodified = tabs.length > dirtyCount;
  const hasOthers = tabs.length > 1;
  const hasRight = menuIndex >= 0 && menuIndex < tabs.length - 1;
  const overflowTitle = dirtyCount > 0
    ? `查看全部 ${tabs.length} 个已打开标签（${dirtyCount} 个未保存）`
    : `查看全部 ${tabs.length} 个已打开标签`;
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
              onDoubleClick={() => useIdeStore.getState().toggleEditorMaximized()}
              onAuxClick={(event) => {
                if (event.button === 1) {
                  event.preventDefault();
                  requestCloseTab(tab.path);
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
                onClick={(event) => {
                  event.stopPropagation();
                  requestCloseTab(tab.path);
                }}
              />
            </div>
          );
        })}
      </div>

      {tabs.length > 0 && overflow.hasOverflow && (
        <div ref={overflowRef} className="ide-tabbar-overflow">
          <ActionButton
            id="ide-tabbar-overflow-btn"
            size="xs"
            variant="ghost"
            className="ide-tabbar-overflow-btn"
            aria-expanded={overflowOpen}
            aria-haspopup="menu"
            title={overflowTitle}
            onClick={() => { setMenu(null); setOverflowOpen((prev) => !prev); }}
          >
            {dirtyCount > 0 && <span className="ide-tab-dirty ide-tabbar-overflow-dirty" aria-label={`${dirtyCount} 个未保存标签`} />}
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
                        onClick={() => requestCloseTab(tab.path)}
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
            onClick={() => { requestCloseTab(menu.path); setMenu(null); }}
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
            disabled={!hasUnmodified}
            onClick={() => { useIdeStore.getState().closeUnmodifiedTabs(); setMenu(null); }}
          >
            <span>关闭未修改标签</span>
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
            role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
            onClick={() => {
              const name = menuTab?.title || menu.path.split('/').pop() || menu.path;
              void copyTextWithNotice(name, '文件名');
              setMenu(null);
            }}
          >
            <span className="ide-ctx-label"><Icon name="copy" /><span>复制文件名</span></span>
          </ActionButton>
          <ActionButton
            role="menuitem" size="xs" variant="ghost" className="ide-ctx-item"
            onClick={() => { void copyTextWithNotice(menu.path, '路径'); setMenu(null); }}
          >
            <span className="ide-ctx-label"><Icon name="copy" /><span>复制相对路径</span></span>
          </ActionButton>
        </div>
      )}

      {dirtyCloseTab && (
        <Modal
          id="ide-dirty-close-dialog"
          title="文件有未保存的修改"
          width={420}
          dismissible={!savingBeforeClose}
          onClose={() => setDirtyClosePath(null)}
          initialFocus="#ide-dirty-close-save"
          footer={(
            <>
              <ActionButton
                id="ide-dirty-close-cancel"
                size="sm"
                variant="secondary"
                disabled={savingBeforeClose}
                onClick={() => setDirtyClosePath(null)}
              >
                取消
              </ActionButton>
              <ActionButton
                id="ide-dirty-close-discard"
                size="sm"
                variant="danger"
                disabled={savingBeforeClose}
                onClick={handleDiscardAndClose}
              >
                放弃修改
              </ActionButton>
              <ActionButton
                id="ide-dirty-close-save"
                size="sm"
                variant="primary"
                disabled={savingBeforeClose}
                onClick={() => { void handleSaveAndClose(); }}
              >
                {savingBeforeClose ? '保存中…' : '保存并关闭'}
              </ActionButton>
            </>
          )}
        >
          <p>
            关闭 <code>{dirtyCloseTab.path}</code> 前是否保存本地更改？放弃后未保存的内容将无法恢复。
          </p>
        </Modal>
      )}
    </div>
  );
}
