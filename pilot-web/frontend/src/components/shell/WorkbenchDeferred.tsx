import { lazy, Suspense, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { Dialog } from '@astryxdesign/core/Dialog';
import { useStore } from '../../store.js';
import { useResultUnread } from '../../lib/result-unread.js';
import { lazyPreloadable, scheduleIdlePreload } from '../../lib/lazy-preload.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { SkeletonLines } from '../ui/Skeleton.js';

const Schedules = lazyPreloadable(() => import('../automation/Schedules.jsx'));
const RecurringPlans = lazyPreloadable(() => import('../automation/RecurringPlans.jsx'));
const MessageSearch = lazyPreloadable(() => import('../MessageSearch.jsx'));
const ResultInbox = lazyPreloadable(() => import('../ResultInbox.jsx'));
const IdeaLibrary = lazyPreloadable(() => import('../IdeaLibrary.jsx'));
const Notifications = lazyPreloadable(() => import('../Notifications.jsx'));
const WorkspaceDialog = lazyPreloadable(() => import('../WorkspaceDialog.jsx'));
const AgentManagerModal = lazyPreloadable(() => import('../AgentManagerModal.js').then((m) => ({ default: m.AgentManagerModal })));
const ScratchSessionModal = lazyPreloadable(() => import('../ScratchSessionModal.js').then((m) => ({ default: m.ScratchSessionModal })));
const Modals = lazyPreloadable(() => import('../Modals.jsx').then(async (module) => {
  await module.preloadModalContents();
  return { default: module.Modals };
}));
const TaskContract = lazy(() => import('../Modals.jsx').then((module) => ({ default: module.TaskContract })));
export const Inspector = lazyPreloadable(() => import('../Inspector.jsx').then((module) => ({ default: module.Inspector })));

/** 常用弹窗的代码块：浏览器空闲时先拉一遍，用户点开时直接出正式弹窗，不用先弹一个占位再替换（会闪两次）。 */
const PRELOAD_CHUNKS = [Modals, Inspector, MessageSearch, WorkspaceDialog, ResultInbox, Schedules, RecurringPlans, IdeaLibrary, Notifications];

export function preloadWorkbenchDialogs() {
  PRELOAD_CHUNKS.forEach((chunk) => scheduleIdlePreload(chunk.preload));
}

/** 占位弹窗只在加载拖慢到肉眼可见时才出现；快速加载直接出正式弹窗，避免两个弹窗各播一次入场动画。 */
export const PLACEHOLDER_DELAY_MS = 220;

const clearDialogState = () => useStore.getState().setUi({
  settingsOpen: false, schedulesOpen: false, scheduleDraft: null, scheduleTarget: null, scheduleRepeat: false,
  searchOpen: false, resultsOpen: false, resultTarget: null, recurringOpen: false,
  ideasOpen: false, ideaSeed: null, notificationsOpen: false, projectEditor: null, picker: null,
  exportCopy: null, paletteOpen: false, checkpointDialog: null, rewindMenuOpen: false, confirm: null, workspaceConflict: null,
  sandboxModal: null, shortcutsOpen: false, mobileConnectionOpen: false, agentManagerOpen: false, scratchModalOpen: false
});

export function DeferredDialog({ name, close, reset = close, children }: {
  name: string; close: () => void; reset?: () => void; children: ReactNode;
}) {
  return (
    <ErrorBoundary name={name} onReset={reset} fallback={<DialogPlaceholder name={name} close={close} failed />}>
      <Suspense fallback={<DialogPlaceholder name={name} close={close} />}>{children}</Suspense>
    </ErrorBoundary>
  );
}

export function DeferredWorkspaceDialog({ open, onClose }: { open: boolean; onClose: () => void }) {
  if (!open) return null;
  return (
    <DeferredDialog name="工作区" close={onClose}>
      <WorkspaceDialog onClose={onClose} />
    </DeferredDialog>
  );
}

function DialogPlaceholder({ name, close, failed = false }: { name: string; close: () => void; failed?: boolean }) {
  const ref = useRef<HTMLDialogElement>(null);
  const [visible, setVisible] = useState(failed);
  useEffect(() => {
    if (failed) return;
    const timer = window.setTimeout(() => setVisible(true), PLACEHOLDER_DELAY_MS);
    return () => window.clearTimeout(timer);
  }, [failed]);
  useLayoutEffect(() => {
    const dialog = ref.current;
    // 先关闭等待弹窗，让浏览器将焦点还给触发入口，再由正式弹窗捕获。
    return () => { if (dialog?.open) dialog.close(); };
  }, [visible]);
  if (!visible) return null;
  return (
    <Dialog
      ref={ref}
      isOpen
      onOpenChange={(open) => { if (!open) close(); }}
      aria-label={`打开${name}`}
      className="workbench-deferred-dialog"
      onKeyDown={(event) => event.stopPropagation()}
    >
      <p role={failed ? 'alert' : 'status'}>
        {failed ? `${name}加载失败，请重新载入工作台。` : `正在打开${name}…`}
      </p>
      <div className="workbench-worktree-actions">
        <ActionButton size="sm" variant="secondary" label="关闭" onClick={close} />
        {failed && (
          <ActionButton
            size="sm"
            variant="primary"
            label="重新载入工作台"
            onClick={() => {
              close();
              void useStore.getState().reloadWorkbench();
            }}
          />
        )}
      </div>
    </Dialog>
  );
}

export function InspectorPlaceholder({ failed = false }: { failed?: boolean }) {
  // 加载中只占位不出字，用克制骨架保持布局稳定，避免面板展开瞬间闪出一行加载文案再整体重排。
  if (!failed) {
    return (
      <aside className="activity inspector is-open workbench-inspector-placeholder" aria-label="工作区面板" aria-busy="true">
        <SkeletonLines lines={4} label="正在加载工作区面板" />
      </aside>
    );
  }
  return (
    <aside className="activity inspector is-open workbench-inspector-placeholder" aria-label="工作区面板">
      <p role="alert">审阅面板加载失败。</p>
      <div className="workbench-worktree-actions">
        <ActionButton
          size="sm"
          variant="secondary"
          label="关闭工作区面板"
          onClick={() => useStore.getState().setUi({ inspectorOpen: false, reviewExpanded: false })}
        />
        <ActionButton
          size="sm"
          variant="primary"
          label="重新载入工作台"
          onClick={() => { void useStore.getState().reloadWorkbench(); }}
        />
      </div>
    </aside>
  );
}

export function WorkbenchDialogs() {
  const schedules = useStore((state) => state.ui.schedulesOpen);
  const results = useStore((state) => state.ui.resultsOpen);
  const recurring = useStore((state) => state.ui.recurringOpen);
  const search = useStore((state) => state.ui.searchOpen);
  const ideas = useStore((state) => state.ui.ideasOpen);
  const agentManager = useStore((state) => Boolean(state.ui.agentManagerOpen));
  const scratchModal = useStore((state) => Boolean(state.ui.scratchModalOpen));
  const sessionId = useStore((state) => state.sessionId);
  const sessionTitle = useStore((state) => state.sessionTitle);
  const closeIdeas = () => useStore.getState().setUi({ ideasOpen: false, ideaSeed: null });
  const closeAgentManager = () => useStore.getState().setUi({ agentManagerOpen: false });
  const closeScratchModal = () => useStore.getState().setUi({ scratchModalOpen: false });
  useResultUnread(!results);
  useEffect(() => { preloadWorkbenchDialogs(); }, []);
  const setUi = useStore.getState().setUi;
  return (
    <>
      {schedules && (
        <DeferredDialog
          name="定时任务"
          close={() => setUi({ schedulesOpen: false, scheduleDraft: null, scheduleTarget: null, scheduleRepeat: false })}
        >
          <Schedules />
        </DeferredDialog>
      )}
      {results && (
        <DeferredDialog name="任务收件箱" close={() => setUi({ resultsOpen: false, resultTarget: null })}>
          <ResultInbox />
        </DeferredDialog>
      )}
      {recurring && (
        <DeferredDialog name="周期计划" close={() => setUi({ recurringOpen: false })}>
          <RecurringPlans />
        </DeferredDialog>
      )}
      {search && (
        <DeferredDialog name="消息搜索" close={() => setUi({ searchOpen: false })}>
          <MessageSearch />
        </DeferredDialog>
      )}
      {ideas && (
        <DeferredDialog name="想法库" close={closeIdeas}>
          <IdeaLibrary onClose={closeIdeas} />
        </DeferredDialog>
      )}
      {agentManager && (
        <DeferredDialog name="多任务总览" close={closeAgentManager}>
          <AgentManagerModal
            onClose={closeAgentManager}
            onSelectSession={(targetId) => {
              closeAgentManager();
              void useStore.getState().activate(targetId);
            }}
          />
        </DeferredDialog>
      )}
      {scratchModal && sessionId && (
        <DeferredDialog name="整理随手会话" close={closeScratchModal}>
          <ScratchSessionModal
            sessionId={sessionId}
            sessionTitle={sessionTitle || '随手会话'}
            onClose={closeScratchModal}
            onCompleted={(result) => {
              closeScratchModal();
              const store = useStore.getState();
              void store.loadProjects?.();
              void store.loadSessions();
              if (result.action === 'delete') {
                void store.startNewSession();
                store.showNotice('已清空并删除随手会话');
              } else if (result.action === 'project') {
                store.showNotice('已将随手会话转为正式项目');
              } else if (result.targetDir) {
                store.showNotice(`已导出随手会话文件至 ${result.targetDir}`);
              }
            }}
          />
        </DeferredDialog>
      )}
    </>
  );
}

export function DeferredTaskContract() {
  const hasTask = useStore((state) => Boolean(state.task));
  if (!hasTask) return null;
  return (
    <ErrorBoundary name="任务契约" fallback={<p role="alert">任务契约加载失败</p>}>
      <Suspense fallback={null}><TaskContract /></Suspense>
    </ErrorBoundary>
  );
}

export function DeferredNotifications() {
  const active = useStore((state) => Boolean(state.ui.notificationsOpen || state.notifyEnabled));
  const open = useStore((state) => state.ui.notificationsOpen);
  const close = () => useStore.getState().setUi({ notificationsOpen: false });
  if (!active) return null;
  return (
    <ErrorBoundary
      name="通知"
      onReset={close}
      fallback={open ? <DialogPlaceholder name="通知" close={close} failed /> : <p role="alert">通知加载失败</p>}
    >
      <Suspense fallback={null}><Notifications /></Suspense>
    </ErrorBoundary>
  );
}

export function DeferredModals() {
  const active = useStore((state) => Boolean(
    state.ui.picker
    || state.ui.projectEditor
    || state.ui.settingsOpen
    || state.ui.exportCopy != null
    || state.ui.paletteOpen
    || state.ui.checkpointDialog
    || state.ui.rewindMenuOpen
    || state.ui.confirm
    || state.ui.workspaceConflict
    || state.ui.sandboxModal
    || state.ui.shortcutsOpen
    || state.ui.mobileConnectionOpen
  ));
  if (!active) return null;
  return (
    <ErrorBoundary
      name="弹窗"
      onReset={clearDialogState}
      fallback={<DialogPlaceholder name="弹窗" close={clearDialogState} failed />}
    >
      <Suspense fallback={<DialogPlaceholder name="弹窗" close={clearDialogState} />}>
        <Modals />
      </Suspense>
    </ErrorBoundary>
  );
}
