import { formatBytes } from '../../lib/attachments/attachments.js';
import { formatIdeShortcut, formatShortcutSpec } from '../../lib/ide/ide-keymap.js';
import {
  useIdeStore,
  type IdeBottomDockTab,
  type IdeDiffMode,
  type IdeNotice,
  type IdeTab
} from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeStatusTopSpecControls } from './IdeEditorTopSpecOverlays.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import type { IdeFileDescriptor, IdeFileViewMode } from './ide-file-types.js';
import { splitBreadcrumbPath } from './ide-scroll-strip.js';

interface IdeEditorToolbarProps {
  sessionId: string | null;
  workspace: string;
  activeTab: IdeTab;
  descriptor: IdeFileDescriptor;
  langId: string | null;
  activeViewMode: IdeFileViewMode;
  activeDiffMode: IdeDiffMode;
  isTextEditor: boolean;
  isLargeTextStub: boolean;
  errorCount: number;
  warnCount: number;
  onChunkStep: (direction: 'prev' | 'next') => void;
  onOpenDock: (tab: IdeBottomDockTab) => void;
  onOpenNative: (mode: 'open' | 'reveal') => void;
  onDownload: () => void;
}

export function IdeEditorToolbar({
  sessionId,
  workspace,
  activeTab,
  descriptor,
  langId,
  activeViewMode,
  activeDiffMode,
  isTextEditor,
  isLargeTextStub,
  errorCount,
  warnCount,
  onChunkStep,
  onOpenDock,
  onOpenNative,
  onDownload
}: IdeEditorToolbarProps) {
  const breadcrumb = splitBreadcrumbPath(activeTab.path);
  const searchHint = formatIdeShortcut('search-everywhere', 'jetbrains');
  const outlineHint = formatIdeShortcut('file-structure', 'jetbrains');
  const saveHint = formatShortcutSpec('Mod+S');
  const showDiffControls = isTextEditor && descriptor.supportsDiff;

  return (
    <header className="ide-editor-toolbar">
      <div className="ide-toolbar-crumb" title={activeTab.path}>
        <IdeFileIcon name={activeTab.title} />
        <span className="ide-crumb-path">
          {breadcrumb.dir && <span className="ide-crumb-dir">{breadcrumb.dir}/</span>}
          <span className="ide-crumb-name">{breadcrumb.name}</span>
        </span>
        <StatusPill tone="neutral" mono size="sm">
          {langId && descriptor.category === 'code' ? langId : descriptor.typeLabel}
        </StatusPill>
        {activeTab.size != null && !isTextEditor && (
          <StatusPill tone="neutral" mono size="sm">{formatBytes(activeTab.size, '0 B')}</StatusPill>
        )}
        {activeTab.readOnly && <StatusPill tone="warn" size="sm">只读</StatusPill>}
        {isTextEditor && (errorCount > 0 || warnCount > 0) && (
          <ActionButton size="xs" variant="subtle" className="ide-diag-trigger" onClick={() => onOpenDock('problems')}>
            {errorCount > 0 ? `${errorCount} 错误` : ''}{errorCount > 0 && warnCount > 0 ? ' · ' : ''}{warnCount > 0 ? `${warnCount} 警告` : ''}
          </ActionButton>
        )}
      </div>
      <div className="ide-toolbar-actions">
        {isTextEditor ? (
          <>
            <div className="ide-mode-group" role="group" aria-label="编辑与对比视图">
              {descriptor.hasPreview ? (
                <>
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
                </>
              ) : (
                <ActionButton
                  size="xs"
                  variant="ghost"
                  active={activeDiffMode === 'code'}
                  onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'code')}
                >
                  代码
                </ActionButton>
              )}
              {showDiffControls && (
                <>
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
                </>
              )}
            </div>
            {activeDiffMode !== 'code' && (
              <div className="ide-chunk-nav">
                <ActionButton size="xs" variant="subtle" onClick={() => onChunkStep('prev')}>上一处</ActionButton>
                <ActionButton size="xs" variant="subtle" onClick={() => onChunkStep('next')}>下一处</ActionButton>
              </div>
            )}
            <ActionButton size="xs" variant="subtle" title={`万能搜索 (${searchHint})`} onClick={() => useIdeStore.getState().setSearchModal('everywhere')}>
              搜索 {searchHint}
            </ActionButton>
            <ActionButton size="xs" variant="subtle" title={`文件结构大纲 (${outlineHint})`} onClick={() => useIdeStore.getState().setSearchModal('outline')}>
              大纲
            </ActionButton>
            <ActionButton
              size="xs"
              variant="primary"
              disabled={!activeTab.dirty || activeTab.readOnly || activeTab.saving}
              title={`保存文件 (${saveHint})`}
              onClick={() => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path); }}
            >
              {activeTab.saving ? '保存中…' : '保存'}
            </ActionButton>
          </>
        ) : (
          <>
            <ActionButton size="xs" variant="subtle" onClick={() => onOpenNative('open')}>系统打开</ActionButton>
            <ActionButton size="xs" variant="ghost" onClick={() => onOpenNative('reveal')}>显示位置</ActionButton>
            <ActionButton size="xs" variant="ghost" onClick={onDownload}>下载</ActionButton>
            {isLargeTextStub && <StatusPill tone="warn" size="sm">超过 512 KB</StatusPill>}
            <ActionButton size="xs" variant="subtle" title={`万能搜索 (${searchHint})`} onClick={() => useIdeStore.getState().setSearchModal('everywhere')}>
              搜索 {searchHint}
            </ActionButton>
          </>
        )}
        <IconActionButton
          size="xs"
          variant="ghost"
          label="重新加载文件"
          title="从磁盘重新加载"
          icon={<Icon name="refresh" />}
          onClick={() => { void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true }); }}
        />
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
  pausedLineInTab: number | null;
  notice: IdeNotice | null;
  previewMetaText: string;
  topSpec: {
    lspStatus: ReadonlyArray<{ language: string; status: string; installHint: string }>;
    completionPrefs: { enabled: boolean; model: string };
    completionMeta: { model: string; latencyMs: number; cached: boolean; status: string } | null;
    updateCompletionPrefs: (next: { enabled: boolean; model: string }) => void;
    refreshLiveDiagnostics: () => void;
  };
  onOpenDock: (tab: IdeBottomDockTab) => void;
}

export function IdeEditorStatusBar({
  activeTab,
  descriptor,
  isTextEditor,
  langId,
  selectionChars,
  breakpointCount,
  pausedLineInTab,
  notice,
  previewMetaText,
  topSpec,
  onOpenDock
}: IdeEditorStatusBarProps) {
  const gotoHint = formatIdeShortcut('goto-line', 'jetbrains');
  const shortcutsHint = formatShortcutSpec('Mod+/');
  const lineEnding = activeTab.content.includes('\r\n') ? 'CRLF' : 'LF';

  return (
    <footer className="ide-editor-status">
      <div className="ide-status-left">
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
            </ActionButton>
            {selectionChars != null && <span>已选 {selectionChars} 字符</span>}
            <ActionButton
              size="xs"
              variant="ghost"
              className="ide-status-btn"
              title="查看并管理当前工作区断点"
              onClick={() => onOpenDock('debug')}
            >
              断点 {breakpointCount}
            </ActionButton>
            {pausedLineInTab != null && <StatusPill tone="warn" size="sm">已暂停于 L{pausedLineInTab}</StatusPill>}
          </>
        ) : (
          <>
            <span className="ide-status-meta">{descriptor.typeLabel}</span>
            {activeTab.size != null && <span className="ide-status-meta">{formatBytes(activeTab.size, '0 B')}</span>}
            {previewMetaText && <span className="ide-status-meta">{previewMetaText}</span>}
          </>
        )}
        {notice && <span className={`ide-status-notice is-${notice.tone}`}>{notice.text}</span>}
      </div>
      <div className="ide-status-right">
        {isTextEditor ? (
          <>
            <IdeStatusTopSpecControls
              langId={langId}
              lspStatus={topSpec.lspStatus}
              completionPrefs={topSpec.completionPrefs}
              completionMeta={topSpec.completionMeta}
              onChangeCompletionPrefs={topSpec.updateCompletionPrefs}
              onRefreshLiveDiagnostics={topSpec.refreshLiveDiagnostics}
            />
            {activeTab.size != null && <span className="ide-status-meta">{formatBytes(activeTab.size, '0 B')}</span>}
            <span className="ide-status-meta">UTF-8</span>
            <span className="ide-status-meta">{lineEnding}</span>
          </>
        ) : (
          <>
            {activeTab.mimeType && <span className="ide-status-meta">{activeTab.mimeType}</span>}
            <span className="ide-status-meta">只读预览</span>
          </>
        )}
        <ActionButton
          size="xs"
          variant="ghost"
          className="ide-status-btn"
          icon={<IdeIcon name="keyboard" />}
          title={`查看 JetBrains IDEA 快捷键速查表 (${shortcutsHint})`}
          onClick={() => useStore.getState().setUi({ shortcutsOpen: true })}
        >
          IDEA 快捷键 {shortcutsHint}
        </ActionButton>
      </div>
    </footer>
  );
}
