import { useStore } from '../../store.js';
import { ReviewActions } from '../ReviewActions.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { ChangeFilesSection } from './changes/ChangeRow.jsx';
import { ChangesStatusBanners, ChangesTotalsMeta } from './changes/ChangesStatusParts.jsx';
import { DiffView } from './changes/DiffView.jsx';
import { MultiFileDiffView } from './changes/MultiFileDiffView.jsx';
import { ReviewBottomBar } from './changes/ReviewBottomBar.js';
import { GitCommitBar, GitHistoryDrawer, GitToolsDrawer } from './changes/GitPanels.jsx';
import { GitActionsBar } from './changes/GitActionsBar.jsx';
import { useChangesPanelState } from './changes/shared.jsx';
import './inspector.css';
import './universal-preview.css';

/* ---------- 变更面板（Antigravity 极简审阅） ---------- */
export function ChangesPanel() {
  const {
    expanded,
    lastRunId,
    runId,
    scope,
    isGit,
    isBranchScope,
    scoped,
    runActive,
    report,
    runReport,
    runError,
    loading,
    setRefresh,
    state,
    running,
    sessionId,
    view,
    sessionEpoch,
    workspace,
    showUntracked,
    confirm,
    selectedPaths,
    committing,
    setCommitting,
    queuedComments,
    submittingComments,
    activeGitDrawer,
    setActiveGitDrawer,
    toggleGitDrawer,
    dockFeedback,
    setDockFeedback,
    filesCollapsed,
    toggleFilesCollapsed,
    diffMode,
    toggleDiffMode,
    branches,
    stashes,
    gitBusy,
    gitError,
    gitFeedback,
    historyRevision,
    loadGitTools,
    runGitAction,
    reviewedPaths,
    toggleReviewed,
    handleAddQueuedComment,
    handleClearQueuedComments,
    handleSubmitQueuedComments,
    files,
    counts,
    tracked,
    untracked,
    totals,
    empty,
    restoring,
    canUndo,
    emptyMessage,
    totalSummary,
    allPaths,
    navPaths,
    selectedSet,
    viewIndex,
    canCommit,
    handleCloseView,
    handleCancelUndo,
    handleUndoFile,
    toggleSelected,
    handleSelectAll,
    handleClearSelection,
    handleCommitted,
    handleAskUndo,
    toggleUntracked,
    handleScopeChange,
    handleGitMutated,
    branchSummary,
    reviewedCount,
    activeChange,
    preParsed,
    preParsedTruncated,
  } = useChangesPanelState();

  if (!sessionId) {
    return (
      <div className="panel-empty">
        <EmptyState
          borderless
          title="尚无改动记录"
          description="开始一个任务后，这里会显示工作区的改动与差异。"
        />
      </div>
    );
  }

  const showGitDock = !scoped && isGit;
  const showCheckboxes = Boolean(canCommit && activeGitDrawer === 'commit');

  return (
    <div id="panel-changes" className={`panel${expanded ? ' is-expanded' : ''}`}>
      <div className="changes-bar">
        <ChangesTotalsMeta
          scope={scope}
          isGit={isGit}
          isBranchScope={isBranchScope}
          branchSummary={branchSummary}
          lastRunId={lastRunId}
          empty={empty}
          loading={loading}
          totalSummary={totalSummary}
          counts={counts}
          reviewedCount={reviewedCount}
          trackedCount={tracked.length}
          totals={totals}
          onScopeChange={handleScopeChange}
        />
        <div className="changes-bar-right">
          <ActionButton
            size="xs"
            variant={expanded ? 'secondary' : 'ghost'}
            className="changes-expand-btn"
            aria-pressed={expanded}
            label={expanded ? '退出全屏审阅' : '全屏审阅'}
            title={expanded ? '退出全屏审阅' : '全屏审阅'}
            onClick={() => useStore.getState().setUi({ reviewExpanded: !expanded })}
          >
            {expanded ? '退出' : '全屏'}
          </ActionButton>
          <ReviewActions
            key={`${sessionId}:${sessionEpoch}:${workspace}:${scope}`}
            files={files}
            scoped={scoped}
            selectedPaths={selectedPaths}
            isGit={isGit}
            canUndo={canUndo}
            loading={loading}
            restoring={restoring}
            onRefresh={() => {
              useStore.getState().loadChanges();
              setRefresh((value) => value + 1);
              void loadGitTools();
            }}
          />
        </div>
      </div>

      <ChangesStatusBanners
        scoped={scoped}
        scope={scope}
        runReport={runReport}
        runError={runError}
        fileCount={files.length}
        gitError={gitError}
        gitFeedback={gitFeedback}
        restoring={restoring}
        changesState={state}
        empty={empty}
      />

      {diffMode === 'all' ? (
        <MultiFileDiffView
          report={report}
          files={files}
          scoped={scoped}
          canUndo={canUndo}
          reviewedPaths={reviewedPaths}
          comments={queuedComments}
          onChangeDiffMode={toggleDiffMode}
          onAddComment={handleAddQueuedComment}
          onClearComments={handleClearQueuedComments}
          onToggleReviewed={toggleReviewed}
          onSelectSingleFile={(targetPath) => {
            toggleDiffMode('unified');
            useStore.getState().setUi({ changeView: targetPath });
          }}
        />
      ) : (
        <ChangeFilesSection
          sessionId={sessionId}
          tracked={tracked}
          untracked={untracked}
          empty={empty}
          loading={loading}
          hasError={Boolean(scoped ? runError : state === 'error')}
          scoped={scoped}
          runActive={runActive}
          changesState={state}
          emptyMessage={emptyMessage}
          view={view}
          reviewedPaths={reviewedPaths}
          showCheckboxes={showCheckboxes}
          selectedSet={selectedSet}
          onToggleSelect={toggleSelected}
          filesCollapsed={filesCollapsed}
          onToggleFilesCollapsed={toggleFilesCollapsed}
          diffMode={diffMode}
          onChangeDiffMode={toggleDiffMode}
          confirmPath={confirm?.type === 'one' ? confirm.path : null}
          canUndo={canUndo}
          busy={restoring || committing || gitBusy}
          showUntracked={showUntracked}
          onToggleUntracked={toggleUntracked}
          onAskUndo={handleAskUndo}
          onCancelUndo={handleCancelUndo}
          onUndo={handleUndoFile}
        >
          {view ? (
            <DiffView
              key={`${sessionId}:${scope}:${runId}:${view}`}
              report={report}
              scoped={scoped}
              path={view}
              change={activeChange}
              preParsedFile={preParsed}
              preParsedTruncated={preParsedTruncated}
              prevPath={viewIndex > 0 ? navPaths[viewIndex - 1] : null}
              nextPath={
                viewIndex >= 0 && viewIndex < navPaths.length - 1 ? navPaths[viewIndex + 1] : null
              }
              index={viewIndex >= 0 ? viewIndex + 1 : 0}
              total={navPaths.length}
              diffMode={diffMode}
              reviewed={reviewedPaths.has(view)}
              onToggleReviewed={toggleReviewed}
              canUndo={canUndo}
              busy={restoring || gitBusy}
              onUndo={handleUndoFile}
              onClose={handleCloseView}
              onQueueComment={handleAddQueuedComment}
              queuedComments={queuedComments}
              onSubmitQueuedComments={handleSubmitQueuedComments}
            />
          ) : null}
        </ChangeFilesSection>
      )}

      {(queuedComments.length > 0 || showGitDock || Boolean(dockFeedback)) && (
        <div className="review-bottom-dock">
          {showGitDock && activeGitDrawer && (
            <div className="review-drawer-sheet">
              {activeGitDrawer === 'commit' && canCommit && (
                <GitCommitBar
                  sessionId={sessionId}
                  fileCount={files.length}
                  selectedPaths={selectedPaths}
                  allPaths={allPaths}
                  onSelectAll={handleSelectAll}
                  onClearSelection={handleClearSelection}
                  onCommitted={handleCommitted}
                  onFeedback={setDockFeedback}
                  onClose={() => setActiveGitDrawer(null)}
                  onBusyChange={setCommitting}
                />
              )}
              {(activeGitDrawer === 'amend' || activeGitDrawer === 'push' || activeGitDrawer === 'pr') && (
                <GitActionsBar
                  sessionId={sessionId}
                  panel={activeGitDrawer}
                  running={running}
                  onFeedback={setDockFeedback}
                  onClose={() => setActiveGitDrawer(null)}
                  onGitMutated={handleGitMutated}
                />
              )}
              {activeGitDrawer === 'tools' && (
                <GitToolsDrawer
                  sessionId={sessionId}
                  workspace={workspace}
                  branches={branches}
                  stashes={stashes}
                  gitBusy={gitBusy}
                  running={running}
                  onLoadTools={loadGitTools}
                  onOpenAmend={() => setActiveGitDrawer('amend')}
                  onClose={() => setActiveGitDrawer(null)}
                  onRunGitAction={runGitAction}
                />
              )}
              {activeGitDrawer === 'history' && (
                <GitHistoryDrawer
                  sessionId={sessionId}
                  isGit={isGit}
                  refreshRevision={historyRevision}
                  onClose={() => setActiveGitDrawer(null)}
                />
              )}
            </div>
          )}
          <ReviewBottomBar
            queuedCount={diffMode === 'all' ? 0 : queuedComments.length}
            submittingComments={submittingComments}
            onSubmitComments={() => {
              void handleSubmitQueuedComments();
            }}
            onClearComments={handleClearQueuedComments}
            dockFeedback={dockFeedback}
            onDismissFeedback={() => setDockFeedback(null)}
            showGitActions={showGitDock}
            canCommit={canCommit}
            fileCount={files.length}
            selectedCount={selectedPaths.length}
            running={running}
            activeDrawer={activeGitDrawer}
            currentBranch={branches?.current || ''}
            onToggleDrawer={(drawer) => {
              setDockFeedback(null);
              toggleGitDrawer(drawer);
            }}
          />
        </div>
      )}
    </div>
  );
}
