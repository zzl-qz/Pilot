import { useCallback, useRef, useState } from 'react';
import { formatBytes } from '../../lib/attachments/attachments.js';
import { formatIdeShortcut, formatShortcutSpec } from '../../lib/ide/ide-keymap.js';
import {
  useIdeStore,
  type IdeBottomDockTab,
  type IdeDiffMode,
  type IdeNotice,
  type IdeTab,
  type PausedLocation
} from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { ActionButton, StatusPill } from '../ui/index.js';
import { IdeStatusTopSpecControls, useDismissMenu, type LspServerStatusInfo } from './IdeEditorTopSpecOverlays.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import type { IdeFileDescriptor, IdeFileViewMode } from './ide-file-types.js';
import { splitBreadcrumbPath } from './ide-scroll-strip.js';

interface IdeEditorToolbarProps {
  sessionId: string | null;
  workspace: string;
  activeTab: IdeTab;
  descriptor: IdeFileDescriptor;
  activeViewMode: IdeFileViewMode;
  activeDiffMode: IdeDiffMode;
  isTextEditor: boolean;
  isLargeTextStub: boolean;
  hasDiff: boolean;
  reviewActive: boolean;
  errorCount: number;
  warnCount: number;
  onChunkStep: (direction: 'prev' | 'next') => void;
  onToggleReview: () => void;
  onOpenDock: (tab: IdeBottomDockTab) => void;
  onOpenNative: (mode: 'open' | 'reveal') => void;
  onDownload: () => void;
}

/** 26px 极简面包屑与上下文操作条：无重复搜索/大纲按钮，脏改时浮现保存，低频动作收入 ··· 菜单。 */
export function IdeEditorToolbar({
  sessionId,
  workspace,
  activeTab,
  descriptor,
  activeViewMode,
  activeDiffMode,
  isTextEditor,
  isLargeTextStub,
  hasDiff,
  reviewActive,
  errorCount,
  warnCount,
  onChunkStep,
  onToggleReview,
  onOpenDock,
  onOpenNative,
  onDownload
}: IdeEditorToolbarProps) {
  const keymap = useIdeStore((s) => s.keymap);
  const [moreOpen, setMoreOpen] = useState(false);
  const moreRef = useRef<HTMLDivElement | null>(null);
  const closeMore = useCallback(() => setMoreOpen(false), []);
  useDismissMenu(moreOpen, moreRef, closeMore);

  const breadcrumb = splitBreadcrumbPath(activeTab.path);
  const outlineHint = formatIdeShortcut('file-structure', keymap);
  const saveHint = formatShortcutSpec('Mod+S');
  const showDiffControls = isTextEditor && descriptor.supportsDiff && (hasDiff || activeDiffMode !== 'code');
  const canSave = isTextEditor && !activeTab.readOnly;
  const moreTitle = canSave
    ? `更多操作（保存 ${saveHint}、大纲 ${outlineHint}、重新加载）`
    : '更多操作（系统打开、下载、重新加载）';

  return (
    <header className="ide-editor-toolbar">
      <div className="ide-toolbar-crumb" title={activeTab.path}>
        <IdeFileIcon name={activeTab.title} />
        <span className="ide-crumb-path">
          {breadcrumb.dir && <span className="ide-crumb-dir">{breadcrumb.dir}/</span>}
          <span className="ide-crumb-name">{breadcrumb.name}</span>
        </span>
        {activeTab.readOnly && <StatusPill tone="warn" size="sm">只读</StatusPill>}
        {isLargeTextStub && <StatusPill tone="warn" size="sm">超过 512 KB</StatusPill>}
        {isTextEditor && (errorCount > 0 || warnCount > 0) && (
          <ActionButton
            size="xs"
            variant="subtle"
            className="ide-diag-trigger"
            title="在问题面板查看当前文件诊断"
            onClick={() => onOpenDock('problems')}
          >
            {errorCount > 0 ? `${errorCount} 错误` : ''}{errorCount > 0 && warnCount > 0 ? ' · ' : ''}{warnCount > 0 ? `${warnCount} 警告` : ''}
          </ActionButton>
        )}
      </div>

      <div className="ide-toolbar-actions">
        {isTextEditor && descriptor.hasPreview && (
          <div className="ide-mode-group" role="group" aria-label="文档预览视图">
            <ActionButton
              size="xs"
              variant="ghost"
              active={activeDiffMode === 'code' && activeViewMode === 'code'}
              onClick={() => useIdeStore.getState().setTabViewMode(activeTab.path, 'code')}
            >
              源码
            </ActionButton>
            {descriptor.supportsSplit && (
              <ActionButton
                size="xs"
                variant="ghost"
                active={activeDiffMode === 'code' && activeViewMode === 'split'}
                onClick={() => useIdeStore.getState().setTabViewMode(activeTab.path, 'split')}
              >
                分屏
              </ActionButton>
            )}
            <ActionButton
              size="xs"
              variant="ghost"
              active={activeDiffMode === 'code' && activeViewMode === 'preview'}
              onClick={() => useIdeStore.getState().setTabViewMode(activeTab.path, 'preview')}
            >
              {descriptor.previewLabel}
            </ActionButton>
          </div>
        )}

        {showDiffControls && (
          activeDiffMode === 'code' ? (
            <ActionButton
              id="ide-btn-diff-toggle"
              size="xs"
              variant="subtle"
              title="切换并排 Diff 对比当前文件改动"
              onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'split')}
            >
              Diff
            </ActionButton>
          ) : (
            <div className="ide-mode-group" role="group" aria-label="差异对比视图">
              <ActionButton
                size="xs"
                variant="ghost"
                onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'code')}
              >
                代码
              </ActionButton>
              <ActionButton
                size="xs"
                variant="ghost"
                active={activeDiffMode === 'split'}
                onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'split')}
              >
                并排 Diff
              </ActionButton>
              <ActionButton
                size="xs"
                variant="ghost"
                active={activeDiffMode === 'inline'}
                onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'inline')}
              >
                行内 Diff
              </ActionButton>
            </div>
          )
        )}

        {isTextEditor && activeDiffMode !== 'code' && (
          <div className="ide-chunk-nav">
            <ActionButton size="xs" variant="ghost" title="跳到上一处差异" onClick={() => onChunkStep('prev')}>↑</ActionButton>
            <ActionButton size="xs" variant="ghost" title="跳到下一处差异" onClick={() => onChunkStep('next')}>↓</ActionButton>
          </div>
        )}

        {canSave && activeTab.dirty && (
          <ActionButton
            id="ide-btn-save"
            size="xs"
            variant="primary"
            disabled={activeTab.saving}
            title={`保存文件 (${saveHint})`}
            onClick={() => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path); }}
          >
            {activeTab.saving ? '保存中…' : '保存'}
          </ActionButton>
        )}

        <div ref={moreRef} className="ide-toolbar-more">
          <ActionButton
            id="ide-toolbar-more-btn"
            size="xs"
            variant="ghost"
            aria-haspopup="menu"
            aria-expanded={moreOpen}
            title={moreTitle}
            onClick={() => setMoreOpen((prev) => !prev)}
          >
            ···
          </ActionButton>
          {moreOpen && (
            <div className="ide-toolbar-more-menu" role="menu" aria-label="文件更多操作">
              {canSave && (
                <ActionButton
                  role="menuitem"
                  size="xs"
                  variant="ghost"
                  className="ide-ctx-item"
                  disabled={!activeTab.dirty || activeTab.saving}
                  onClick={() => {
                    setMoreOpen(false);
                    void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path);
                  }}
                >
                  <span>保存文件</span>
                  <kbd className="ide-kbd">{saveHint}</kbd>
                </ActionButton>
              )}
              {isTextEditor && (
                <ActionButton
                  role="menuitem"
                  size="xs"
                  variant="ghost"
                  className="ide-ctx-item"
                  onClick={() => {
                    setMoreOpen(false);
                    useIdeStore.getState().setSearchModal('outline');
                  }}
                >
                  <span>符号大纲</span>
                  <kbd className="ide-kbd">{outlineHint}</kbd>
                </ActionButton>
              )}
              {isTextEditor && hasDiff && (
                <ActionButton
                  role="menuitem"
                  size="xs"
                  variant="ghost"
                  className="ide-ctx-item"
                  onClick={() => {
                    setMoreOpen(false);
                    onToggleReview();
                  }}
                >
                  <span>{reviewActive ? '退出原地审阅' : '逐块审阅改动'}</span>
                </ActionButton>
              )}
              <ActionButton
                role="menuitem"
                size="xs"
                variant="ghost"
                className="ide-ctx-item"
                onClick={() => {
                  setMoreOpen(false);
                  void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true });
                }}
              >
                <span>从磁盘重新加载</span>
              </ActionButton>
              <div className="ide-ctx-sep" role="separator" />
              <ActionButton
                role="menuitem"
                size="xs"
                variant="ghost"
                className="ide-ctx-item"
                onClick={() => { setMoreOpen(false); onOpenNative('open'); }}
              >
                <span>使用系统应用打开</span>
              </ActionButton>
              <ActionButton
                role="menuitem"
                size="xs"
                variant="ghost"
                className="ide-ctx-item"
                onClick={() => { setMoreOpen(false); onOpenNative('reveal'); }}
              >
                <span>在文件管理器中显示</span>
              </ActionButton>
              <ActionButton
                role="menuitem"
                size="xs"
                variant="ghost"
                className="ide-ctx-item"
                onClick={() => { setMoreOpen(false); onDownload(); }}
              >
                <span>下载文件</span>
              </ActionButton>
            </div>
          )}
        </div>
      </div>
    </header>
  );
}

interface IdeEditorStatusBarProps {
  activeTab: IdeTab;
  descriptor: IdeFileDescriptor;
  isTextEditor: boolean;
  langId: string | null;
  selectionChars: number | null;
  breakpointCount: number;
  activeDebugId: string | null;
  pausedLineInTab: number | null;
  pausedLocation: PausedLocation | null;
  runningCount: number;
  dockErrorCount: number;
  bottomDockOpen: boolean;
  bottomDockTab: IdeBottomDockTab;
  notice: IdeNotice | null;
  previewMetaText: string;
  topSpec: {
    lspStatus: readonly LspServerStatusInfo[];
    refreshLiveDiagnostics: () => void;
  };
  onToggleDock: (tab: IdeBottomDockTab) => void;
  onOpenDock: (tab: IdeBottomDockTab) => void;
}

/** 24px 极简单行状态栏：左合入底部抽屉快捷入口（取代双底栏）+ 自动淡出提示；右仅保留核心只读信息。 */
export function IdeEditorStatusBar({
  activeTab,
  descriptor,
  isTextEditor,
  langId,
  selectionChars,
  breakpointCount,
  activeDebugId,
  pausedLineInTab,
  pausedLocation,
  runningCount,
  dockErrorCount,
  bottomDockOpen,
  bottomDockTab,
  notice,
  previewMetaText,
  topSpec,
  onToggleDock,
  onOpenDock
}: IdeEditorStatusBarProps) {
  const keymap = useIdeStore((s) => s.keymap);
  const gotoHint = formatIdeShortcut('goto-line', keymap);
  const shortcutsHint = formatShortcutSpec('Mod+Shift+/');
  const isCrlf = isTextEditor && activeTab.content.includes('\r\n');
  const showBreakpoints = isTextEditor && (breakpointCount > 0 || Boolean(activeDebugId));

  return (
    <footer className="ide-editor-status">
      <div className="ide-status-left">
        <div className="ide-status-dock-triggers" role="group" aria-label="底部面板快捷开关">
          <ActionButton
            id="ide-status-dock-terminal"
            size="xs"
            variant="ghost"
            active={bottomDockOpen && bottomDockTab === 'terminal'}
            className="ide-status-btn"
            title="切换底部终端 (Ctrl+`)"
            onClick={() => onToggleDock('terminal')}
          >
            <IdeIcon name="terminal" />
            <span>终端</span>
          </ActionButton>
          <ActionButton
            id="ide-status-dock-problems"
            size="xs"
            variant="ghost"
            active={bottomDockOpen && bottomDockTab === 'problems'}
            className="ide-status-btn"
            title="切换问题诊断面板"
            onClick={() => onToggleDock('problems')}
          >
            <span>问题</span>
            {dockErrorCount > 0 && <span className="ide-status-count is-danger">{dockErrorCount}</span>}
          </ActionButton>
          <ActionButton
            id="ide-status-dock-run"
            size="xs"
            variant="ghost"
            active={bottomDockOpen && bottomDockTab === 'run'}
            className="ide-status-btn"
            title="切换运行输出面板"
            onClick={() => onToggleDock('run')}
          >
            {runningCount > 0 && <span className="ide-run-dot is-running" aria-hidden="true" />}
            <span>运行</span>
          </ActionButton>
          {(pausedLineInTab != null || pausedLocation || activeDebugId) && (
            <ActionButton
              id="ide-status-dock-debug"
              size="xs"
              variant="ghost"
              active={bottomDockOpen && bottomDockTab === 'debug'}
              className="ide-status-btn"
              title="切换调试面板"
              onClick={() => onOpenDock('debug')}
            >
              {pausedLineInTab != null
                ? <StatusPill tone="warn" size="sm">已暂停于 L{pausedLineInTab}</StatusPill>
                : <span>调试</span>}
            </ActionButton>
          )}
        </div>

        {notice && <span className={`ide-status-notice is-${notice.tone}`}>{notice.text}</span>}
      </div>

      <div className="ide-status-right">
        {isTextEditor ? (
          <>
            <ActionButton
              size="xs"
              variant="ghost"
              className="ide-status-btn"
              title={`跳转到行:列 (${gotoHint})`}
              onClick={() => useIdeStore.getState().setSearchModal('goto-line')}
            >
              Ln {activeTab.cursorLine}, Col {activeTab.cursorCol}
              {selectionChars != null ? ` (${selectionChars})` : ''}
            </ActionButton>
            <IdeStatusTopSpecControls
              langId={langId}
              typeLabel={descriptor.typeLabel}
              lspStatus={topSpec.lspStatus}
              onRefreshLiveDiagnostics={topSpec.refreshLiveDiagnostics}
            />
            {showBreakpoints && (
              <ActionButton
                size="xs"
                variant="ghost"
                className="ide-status-btn"
                title="查看并管理当前文件断点"
                onClick={() => onOpenDock('debug')}
              >
                断点 {breakpointCount}
              </ActionButton>
            )}
            {isCrlf && <span className="ide-status-meta" title="当前文件使用 Windows CRLF 换行符">CRLF</span>}
          </>
        ) : (
          <>
            <span className="ide-status-meta">{descriptor.typeLabel}</span>
            {activeTab.size != null && <span className="ide-status-meta">{formatBytes(activeTab.size, '0 B')}</span>}
            {previewMetaText && <span className="ide-status-meta">{previewMetaText}</span>}
            <span className="ide-status-meta">只读预览</span>
          </>
        )}

        <ActionButton
          id="ide-status-shortcuts"
          size="xs"
          variant="ghost"
          className="ide-status-btn ide-status-help"
          aria-label="快捷键速查表"
          title={`快捷键速查表与键位切换 (${shortcutsHint})`}
          onClick={() => useStore.getState().setUi({ shortcutsOpen: true })}
        >
          ?
        </ActionButton>
      </div>
    </footer>
  );
}
