import { Suspense, lazy } from 'react';
import { lazyPreloadable } from '../lib/lazy-preload.js';
import { Modal } from './Modal.jsx';
import { useStore } from '../store.js';
import { SessionActionDialog } from './SessionActionDialog.jsx';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { TaskContract } from './modals/TaskContract.jsx';
import { WorkspacePicker } from './modals/WorkspacePickerModal.jsx';
import { CheckpointDialog } from './modals/CheckpointDialog.jsx';
import { RewindMenuModal } from './modals/RewindMenuModal.js';
import { ConfirmDialog, ModalLoadError, ShortcutsModal, WorkspaceConflictModal } from './modals/CommonDialogs.jsx';
import { runPaletteAction } from './modals/palette-actions.js';

const ProjectEditor = lazyPreloadable(() => import('./ProjectEditor.jsx').then((m) => ({ default: m.ProjectEditor })));
const SettingsModal = lazyPreloadable(() => import('./Settings.jsx').then((m) => ({ default: m.SettingsModal })));
const MobileConnectionContent = lazyPreloadable(() => import('./MobileConnection.jsx').then((m) => ({ default: m.MobileConnectionContent })));
const CommandPaletteModal = lazyPreloadable(() => import('./CommandPaletteModal.jsx').then((m) => ({ default: m.CommandPaletteModal })));
const SandboxFrame = lazy(() => import('./SandboxFrame.jsx').then((m) => ({ default: m.SandboxFrame })));

export { Modal, TaskContract };

/** 常用弹层的内容块：Modals 加载后顺带拉齐，之后打开设置/命令面板不再挂起。 */
export function preloadModalContents() {
  return Promise.all([ProjectEditor.preload(), SettingsModal.preload(), CommandPaletteModal.preload(), MobileConnectionContent.preload()]).then(() => undefined);
}

/** 全部弹层：工作区选择 / 项目编辑 / 设置 / 命令面板 / 检查点 / 冲突 / 快捷键 / 沙箱预览。 */
export function Modals() {
  const picker = useStore((state) => state.ui.picker);
  const projectEditor = useStore((state) => state.ui.projectEditor);
  const settingsOpen = useStore((state) => state.ui.settingsOpen);
  const exportCopy = useStore((state) => state.ui.exportCopy);
  const paletteOpen = useStore((state) => state.ui.paletteOpen);
  const checkpoint = useStore((state) => state.ui.checkpointDialog);
  const rewindMenuOpen = useStore((state) => Boolean(state.ui.rewindMenuOpen));
  const confirm = useStore((state) => state.ui.confirm);
  const workspaceConflict = useStore((state) => state.ui.workspaceConflict);
  const mobileConnectionOpen = useStore((state) => state.ui.mobileConnectionOpen);
  const shortcutsOpen = useStore((state) => state.ui.shortcutsOpen);
  const sandboxModal = useStore((state) => state.ui.sandboxModal);

  const closePicker = () => useStore.getState().setUi({ picker: null });
  const closeProject = () => useStore.getState().setUi({ projectEditor: null });
  const closeSettings = () => useStore.getState().setUi({ settingsOpen: false });
  const closeSandbox = () => useStore.getState().setUi({ sandboxModal: null });
  const closePalette = () => useStore.getState().setUi({ paletteOpen: false });
  const closeMobile = () => useStore.getState().setUi({ mobileConnectionOpen: false });

  return (
    <>
      {picker && (
        <ErrorBoundary name="工作区选择" onReset={closePicker} fallback={<ModalLoadError name="工作区选择" close={closePicker} />}>
          <WorkspacePicker />
        </ErrorBoundary>
      )}
      {projectEditor && (
        <ErrorBoundary name="项目设置" onReset={closeProject} fallback={<ModalLoadError name="项目设置" close={closeProject} />}>
          <Suspense fallback={null}><ProjectEditor /></Suspense>
        </ErrorBoundary>
      )}
      {settingsOpen && (
        <ErrorBoundary name="设置" onReset={closeSettings} fallback={<ModalLoadError name="设置" close={closeSettings} />}>
          <Suspense fallback={null}><SettingsModal /></Suspense>
        </ErrorBoundary>
      )}
      {exportCopy != null && (
        <SessionActionDialog
          action={{ kind: 'copy', value: exportCopy, title: '', trigger: null }}
          onClose={() => useStore.getState().setUi({ exportCopy: null })}
        />
      )}
      {paletteOpen && (
        <ErrorBoundary name="命令面板" onReset={closePalette} fallback={<ModalLoadError name="命令面板" close={closePalette} />}>
          <Suspense fallback={null}><CommandPaletteModal onRunCommand={runPaletteAction} /></Suspense>
        </ErrorBoundary>
      )}
      {checkpoint && <CheckpointDialog key={checkpoint.sequence} />}
      {rewindMenuOpen && <RewindMenuModal />}
      {confirm && <ConfirmDialog />}
      {workspaceConflict && <WorkspaceConflictModal />}
      {shortcutsOpen && <ShortcutsModal />}
      {sandboxModal && (
        <Modal id="sandbox-preview-modal" title={sandboxModal.title || '交互组件全屏预览'} wide width={1160} onClose={closeSandbox}>
          <div className="pilot-sandbox-modal-body">
            <ErrorBoundary name="交互预览" onReset={closeSandbox} fallback={<ModalLoadError name="交互预览" close={closeSandbox} />}>
              <Suspense fallback={<p className="panel-empty" role="status">正在加载交互视图…</p>}>
                <SandboxFrame
                  source={sandboxModal.source}
                  title={sandboxModal.title}
                  fileName={sandboxModal.fileName}
                  centerSvg={sandboxModal.centerSvg}
                  mode="fill"
                  hideTitle
                />
              </Suspense>
            </ErrorBoundary>
          </div>
        </Modal>
      )}
      {mobileConnectionOpen && (
        <Modal id="mobile-connection" title="连接手机" width={760} onClose={closeMobile}>
          <ErrorBoundary name="手机连接" onReset={closeMobile}>
            <Suspense fallback={null}>
              <MobileConnectionContent onDone={closeMobile} />
            </Suspense>
          </ErrorBoundary>
        </Modal>
      )}
    </>
  );
}
