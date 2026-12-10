import { lazy, Suspense, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { Dialog } from '@astryxdesign/core/Dialog';
import { useStore } from '../../store.js';
import { useResultUnread } from '../../lib/result-unread.js';
import { lazyPreloadable } from '../../lib/lazy-preload.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { ActionButton } from '../ui/ActionButton.js';

const Schedules = lazy(() => import('../automation/Schedules.jsx'));
const RecurringPlans = lazy(() => import('../automation/RecurringPlans.jsx'));
const MessageSearch = lazyPreloadable(() => import('../MessageSearch.jsx'));
const ResultInbox = lazyPreloadable(() => import('../ResultInbox.jsx'));
const IdeaLibrary = lazy(() => import('../IdeaLibrary.jsx'));
const Notifications = lazy(() => import('../Notifications.jsx'));
const WorkspaceDialog = lazyPreloadable(() => import('../WorkspaceDialog.jsx'));
const Modals = lazyPreloadable(() => import('../Modals.jsx').then(async (module) => {
  await module.preloadModalContents();
  return { default: module.Modals };
}));
const TaskContract = lazy(() => import('../Modals.jsx').then((module) => ({ default: module.TaskContract })));
export const Inspector = lazy(() => import('../Inspector.jsx').then((module) => ({ default: module.Inspector })));

/** 常用弹窗的代码块：浏览器空闲时先拉一遍，用户点开时直接出正式弹窗，不用先弹一个占位再替换（会闪两次）。 */
const PRELOAD_CHUNKS = [Modals, MessageSearch, WorkspaceDialog, ResultInbox];

export function preloadWorkbenchDialogs(schedule: (task: () => void) => void = scheduleIdle) {
  PRELOAD_CHUNKS.forEach((chunk) => schedule(() => { void chunk.preload().catch(() => {}); }));
}

function scheduleIdle(task: () => void) {
  if (typeof window.requestIdleCallback === 'function') window.requestIdleCallback(task, { timeout: 4000 });
  else window.setTimeout(task, 1500);
}

/** 占位弹窗只在加载拖慢到肉眼可见时才出现；快速加载直接出正式弹窗，避免两个弹窗各播一次入场动画。 */
export const PLACEHOLDER_DELAY_MS = 220;

const clearDialogState = () => useStore.getState().setUi({
  settingsOpen: false, schedulesOpen: false, scheduleDraft: null, scheduleTarget: null, scheduleRepeat: false,
  searchOpen: false, resultsOpen: false, resultTarget: null, recurringOpen: false,
  ideasOpen: false, ideaSeed: null, notificationsOpen: false, projectEditor: null, picker: null,
  exportCopy: null, paletteOpen: false, checkpointDialog: null, confirm: null, workspaceConflict: null,
  sandboxModal: null, shortcutsOpen: false, mobileConnectionOpen: false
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
  // 加载中只占位不出字，避免面板展开瞬间闪出一行加载文案再整体重排。
  if (!failed) {
    return <aside className="activity inspector is-open workbench-inspector-placeholder" aria-label="工作区面板" aria-busy="true" />;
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
  const closeIdeas = () => useStore.getState().setUi({ ideasOpen: false, ideaSeed: null });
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
