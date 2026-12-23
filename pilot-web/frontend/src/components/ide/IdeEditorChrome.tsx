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
import { formatIndentLabel, type IndentSpec } from './ide-indentation.js';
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

function ToolbarMenuItem({
  id,
  label,
  shortcut,
  disabled,
  onSelect
}: {
  id?: string;
  label: string;
  shortcut?: string;
  disabled?: boolean;
  onSelect: () => void;
}) {
  return (
    <ActionButton id={id} role="menuitem" size="xs" variant="ghost" className="ide-ctx-item" disabled={disabled} onClick={onSelect}>
      <span>{label}</span>
      {shortcut && <kbd className="ide-kbd">{shortcut}</kbd>}
    </ActionButton>
  );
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
  const autoSave = useIdeStore((s) => s.autoSave);
  const renderDocComments = useIdeStore((s) => s.renderDocComments);
  const [moreOpen, setMoreOpen] = useState(false);
  const moreRef = useRef<HTMLDivElement | null>(null);
  const closeMore = useCallback(() => setMoreOpen(false), []);
  useDismissMenu(moreOpen, moreRef, closeMore);

  const breadcrumb = splitBreadcrumbPath(activeTab.path);
  const outlineHint = formatIdeShortcut('file-structure', keymap);
  const bpHint = formatIdeShortcut('toggle-breakpoint', keymap);
  const docRenderHint = formatIdeShortcut('toggle-doc-render', keymap);
  const saveHint = formatShortcutSpec('Mod+S');
  const showDiffControls = isTextEditor && descriptor.supportsDiff && (hasDiff || activeDiffMode !== 'code');
  const canSave = isTextEditor && !activeTab.readOnly;
  const showPrimarySaveBtn = canSave && activeTab.dirty && (!autoSave || activeTab.conflict || Boolean(activeTab.error));
  const moreTitle = canSave
    ? `更多操作（保存 ${saveHint}、自动保存、大纲 ${outlineHint}、重新加载）`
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

        {showPrimarySaveBtn && (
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
                <>
                  <ToolbarMenuItem
                    label="保存文件"
                    shortcut={saveHint}
                    disabled={!activeTab.dirty || activeTab.saving}
                    onSelect={() => { setMoreOpen(false); void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path); }}
                  />
                  <ActionButton
                    id="ide-menu-autosave-toggle"
                    role="menuitemcheckbox"
                    aria-checked={autoSave}
                    size="xs"
                    variant="ghost"
                    className="ide-ctx-item"
                    onClick={() => {
                      const next = !autoSave;
                      useIdeStore.getState().setAutoSave(next);
                      if (next && activeTab.dirty && !activeTab.conflict) {
                        void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path, { silent: true });
                      }
                      setMoreOpen(false);
                    }}
                  >
                    <span>自动保存</span>
                    <span className="ide-ctx-check" aria-hidden="true">{autoSave ? '✓' : ''}</span>
                  </ActionButton>
                </>
              )}
              {isTextEditor && (
                <>
                  <ActionButton
                    id="ide-menu-doc-render-toggle"
                    role="menuitemcheckbox"
                    aria-checked={renderDocComments}
                    size="xs"
                    variant="ghost"
                    className="ide-ctx-item"
                    title={`切换文档注释只读渲染视图 (${docRenderHint})`}
                    onClick={() => { useIdeStore.getState().setRenderDocComments(!renderDocComments); setMoreOpen(false); }}
                  >
                    <span>渲染文档注释</span>
                    <span className="ide-ctx-check" aria-hidden="true">{renderDocComments ? '✓' : ''}</span>
                  </ActionButton>
                  <ToolbarMenuItem
                    id="ide-menu-toggle-bp"
                    label="切换当前行断点"
                    shortcut={bpHint}
                    onSelect={() => { setMoreOpen(false); useIdeStore.getState().toggleCurrentLineBreakpoint(sessionId); }}
                  />
                  <ToolbarMenuItem
                    label="符号大纲"
                    shortcut={outlineHint}
                    onSelect={() => { setMoreOpen(false); useIdeStore.getState().setSearchModal('outline'); }}
                  />
                </>
              )}
              {isTextEditor && hasDiff && (
                <ToolbarMenuItem
                  label={reviewActive ? '退出原地审阅' : '逐块审阅改动'}
                  onSelect={() => { setMoreOpen(false); onToggleReview(); }}
                />
              )}
              <ToolbarMenuItem
                label="从磁盘重新加载"
                onSelect={() => { setMoreOpen(false); void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true }); }}
              />
              <div className="ide-ctx-sep" role="separator" />
              <ToolbarMenuItem label="使用系统应用打开" onSelect={() => { setMoreOpen(false); onOpenNative('open'); }} />
              <ToolbarMenuItem label="在文件管理器中显示" onSelect={() => { setMoreOpen(false); onOpenNative('reveal'); }} />
              <ToolbarMenuItem label="下载文件" onSelect={() => { setMoreOpen(false); onDownload(); }} />
            </div>
          )}
        </div>
      </div>
    </header>
  );
}

interface IdeEditorStatusBarProps {
  sessionId?: string | null;
  workspace?: string;
  activeTab: IdeTab | null;
  descriptor: IdeFileDescriptor | null;
  isTextEditor: boolean;
  langId: string | null;
  indentSpec?: IndentSpec | null;
  onCycleIndent?: () => void;
  selectionChars: number | null;
  breakpointCount: number;
  activeDebugId: string | null;
  pausedLineInTab: number | null;
  pausedLocation: PausedLocation | null;
  runningCount: number;
  dockErrorCount: number;
  fileMarkerCount?: number;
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

/** 24px 极简单行状态栏：左合入底部抽屉快捷入口（取代双底栏）+ 自动淡出提示；右保留核心只读/开关信息（无打开标签时常驻）。 */
export function IdeEditorStatusBar({
  sessionId = null,
  workspace = '',
  activeTab,
  descriptor,
  isTextEditor,
  langId,
  indentSpec,
  onCycleIndent,
  selectionChars,
  breakpointCount,
  activeDebugId,
  pausedLineInTab,
  pausedLocation,
  runningCount,
  dockErrorCount,
  fileMarkerCount = 0,
  bottomDockOpen,
  bottomDockTab,
  notice,
  previewMetaText,
  topSpec,
  onToggleDock,
  onOpenDock
}: IdeEditorStatusBarProps) {
  const keymap = useIdeStore((s) => s.keymap);
  const autoSave = useIdeStore((s) => s.autoSave);
  const wordWrap = useIdeStore((s) => s.wordWrap);
  const gotoHint = formatIdeShortcut('goto-line', keymap);
  const shortcutsHint = formatShortcutSpec('Mod+Shift+/');
  const isCrlf = Boolean(activeTab && isTextEditor && activeTab.content.includes('\r\n'));
  const showBreakpoints = Boolean(activeTab && isTextEditor && (breakpointCount > 0 || Boolean(activeDebugId)));

  let autoSaveLabel = '手动保存';
  if (activeTab?.saving) autoSaveLabel = '保存中…';
  else if (autoSave) autoSaveLabel = '自动保存';
  else if (activeTab?.dirty) autoSaveLabel = '手动保存*';

  const autoSaveTitle = autoSave
    ? '自动保存已开启（停顿 / 失焦 / 切标签 / 运行前自动落盘），点击切换为手动保存'
    : '自动保存已关闭，点击开启自动保存并立即落盘当前修改';

  const handleToggleAutoSave = () => {
    const next = !autoSave;
    const ide = useIdeStore.getState();
    ide.setAutoSave(next);
    if (next && activeTab && activeTab.dirty && !activeTab.readOnly && !activeTab.conflict) {
      void ide.saveActiveTab(sessionId, workspace, activeTab.path, { silent: true });
    }
  };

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
            <span className="ide-status-trigger-label">终端</span>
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
          <ActionButton
            id="ide-status-dock-markers"
            size="xs"
            variant="ghost"
            active={bottomDockOpen && bottomDockTab === 'markers'}
            className="ide-status-btn"
            title="切换注释标记与待办面板（@todo / @focus / 自定义标识）"
            onClick={() => onToggleDock('markers')}
          >
            <span className="ide-status-trigger-label">标记</span>
            {fileMarkerCount > 0 && <span className="ide-status-count">{fileMarkerCount}</span>}
          </ActionButton>
          <ActionButton
            id="ide-status-dock-debug"
            size="xs"
            variant="ghost"
            active={bottomDockOpen && bottomDockTab === 'debug'}
            className="ide-status-btn"
            aria-label={pausedLineInTab != null ? `调试：已暂停于 L${pausedLineInTab}` : '调试'}
            title="切换调试面板"
            onClick={() => onToggleDock('debug')}
          >
            <IdeIcon name="bug" />
            {pausedLineInTab != null ? (
              <StatusPill tone="warn" size="sm">已暂停于 L{pausedLineInTab}</StatusPill>
            ) : (
              <>
                <span className="ide-status-debug-label">调试</span>
                {pausedLocation && <StatusPill tone="warn" size="sm">暂停</StatusPill>}
                {!pausedLocation && activeDebugId && <span className="ide-run-dot is-running" aria-label="调试连接中" />}
              </>
            )}
          </ActionButton>
        </div>

        {notice && <span className={`ide-status-notice is-${notice.tone}`}>{notice.text}</span>}
      </div>

      <div className="ide-status-right">
        {activeTab && isTextEditor && descriptor && (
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
                className="ide-status-btn ide-status-bp-btn"
                title="查看并管理当前文件断点"
                onClick={() => onOpenDock('debug')}
              >
                断点 {breakpointCount}
              </ActionButton>
            )}
            <span className="ide-status-meta ide-status-secondary" title="文件编码">UTF-8</span>
            <span className="ide-status-meta ide-status-secondary" title={isCrlf ? '当前文件使用 Windows CRLF 换行符' : '当前文件使用 Unix LF 换行符'}>
              {isCrlf ? 'CRLF' : 'LF'}
            </span>
            {indentSpec && (
              <ActionButton
                id="ide-status-indent"
                size="xs"
                variant="ghost"
                className="ide-status-btn ide-status-meta ide-status-secondary"
                title="点击切换缩进（2 空格 / 4 空格 / Tab）"
                onClick={onCycleIndent}
              >
                {formatIndentLabel(indentSpec)}
              </ActionButton>
            )}
            <ActionButton
              id="ide-status-word-wrap"
              size="xs"
              variant="ghost"
              active={wordWrap}
              className="ide-status-btn ide-status-secondary"
              title={wordWrap ? '关闭自动换行' : '开启自动换行'}
              onClick={() => useIdeStore.getState().setWordWrap(!wordWrap)}
            >
              换行
            </ActionButton>
          </>
        )}

        {activeTab && !isTextEditor && descriptor && (
          <>
            <span className="ide-status-meta">{descriptor.typeLabel}</span>
            {activeTab.size != null && <span className="ide-status-meta">{formatBytes(activeTab.size, '0 B')}</span>}
            {previewMetaText && <span className="ide-status-meta">{previewMetaText}</span>}
            <span className="ide-status-meta">只读预览</span>
          </>
        )}

        {(!activeTab || isTextEditor) && (
          <ActionButton
            id="ide-status-autosave"
            size="xs"
            variant="ghost"
            active={autoSave}
            className="ide-status-btn"
            title={autoSaveTitle}
            onClick={handleToggleAutoSave}
          >
            {autoSaveLabel}
          </ActionButton>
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
