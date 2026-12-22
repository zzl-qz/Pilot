import { useState } from 'react';
import { Modal } from '../Modal.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { useStore } from '../../store.js';
import { submissions } from '../../lib/submissions.js';
import { altShortcut, shortcut } from '../../lib/interaction.js';
import { formatIdeShortcut, formatShortcutSpec, isMacPlatform } from '../../lib/ide/ide-keymap.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';

export function ModalLoadError({ name, close }: { name: string; close: () => void }) {
  return (
    <Modal
      id="modal-load-error"
      title={`${name}加载失败`}
      width={420}
      onClose={close}
      footer={
        <>
          <ActionButton variant="secondary" label="关闭" onClick={close} />
          <ActionButton
            variant="primary"
            label="重新载入工作台"
            onClick={() => {
              close();
              void useStore.getState().reloadWorkbench();
            }}
          />
        </>
      }
    >
      <p role="alert">{name}加载或渲染失败，请关闭后重试或重新载入工作台。</p>
    </Modal>
  );
}

/** 同一物理工作区已有其他写会话在跑时，让用户明确选择隔离并行、排队或只读，不静默撞车。 */
export function WorkspaceConflictModal() {
  const dialog = useStore((state) => state.ui.workspaceConflict);
  const [busy, setBusy] = useState(false);
  const closeOnly = () => useStore.getState().setUi({ workspaceConflict: null });
  if (!dialog) return null;
  const { conflict, text, attachments, imagePositions, rollback } = dialog;
  const fallbackRollback = rollback ?? { text, attachments };
  const cancel = () => {
    closeOnly();
    useStore.getState().composerApi?.restoreDraftSnapshot?.(fallbackRollback);
  };
  const resolve = async (options: { conflictPolicy: 'worktree' | 'queue' | 'plan' | 'coordinate'; mode?: 'act' | 'plan' }) => {
    setBusy(true);
    const currentSession = useStore.getState().sessionId;
    const beforePendingIds = new Set(
      currentSession ? submissions.pending(currentSession).map((item) => item.requestId) : []
    );
    try {
      closeOnly();
      const sent = await useStore.getState().submitInput(text, attachments, imagePositions, { ...options, rollback });
      const latest = useStore.getState();
      if (sent === true) {
        latest.composerApi?.clearIfMatching?.(rollback?.text ?? text);
      } else {
        const newlyPending = Boolean(
          latest.sessionId && submissions.pending(latest.sessionId).some((item) => !beforePendingIds.has(item.requestId))
        );
        if (!latest.ui.workspaceConflict && !newlyPending) {
          latest.composerApi?.restoreDraftSnapshot?.(fallbackRollback);
        }
      }
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      id="workspace-conflict-dialog"
      title="工作区正被其他会话写入"
      width={560}
      onClose={cancel}
      dismissible={!busy}
      footer={
        <>
          <ActionButton variant="secondary" label="取消" disabled={busy} onClick={cancel} />
          <ActionButton variant="secondary" label="只读 Plan" disabled={busy} onClick={() => void resolve({ conflictPolicy: 'plan', mode: 'plan' })} />
          <ActionButton variant="secondary" label="排队等待" disabled={busy} onClick={() => void resolve({ conflictPolicy: 'queue' })} />
          {!conflict.operation && (
            <ActionButton
              variant={conflict.gitRepository ? 'secondary' : 'primary'}
              label="协同并行"
              disabled={busy}
              onClick={() => void resolve({ conflictPolicy: 'coordinate' })}
            />
          )}
          {conflict.gitRepository && (
            <ActionButton
              variant="primary"
              label="新建 Worktree 并行运行"
              disabled={busy}
              onClick={() => void resolve({ conflictPolicy: 'worktree' })}
            />
          )}
        </>
      }
    >
      <p>{conflict.message}</p>
      {conflict.workspace && <p className="checkpoint-hint">目标目录：<code>{conflict.workspace}</code></p>}
      <p className="checkpoint-hint">
        {conflict.gitRepository
          ? '推荐使用独立 Worktree：自动新建命名分支并带入未提交改动，完成后三方合并回本地并自动清理多余分支；也可选择「协同并行」在同一目录按文件原子认领与协商。'
          : '当前目录不是 Git 仓库，无法创建 Worktree：可选择「协同并行」（自动启用文件级原子认领与跨会话提醒协商，防互相覆盖与死锁），或排队等待/只读 Plan 分析。'}
      </p>
    </Modal>
  );
}

/** 通用二次确认：删除会话、清 Key、删 worktree 这类不可逆操作统一走这里。 */
export function ConfirmDialog() {
  const dialog = useStore((state) => state.ui.confirm);
  const close = () => useStore.getState().setUi({ confirm: null });
  if (!dialog) return null;
  const cancel = () => {
    close();
    dialog.onCancel?.();
  };
  return (
    <Modal
      id="confirm-dialog"
      title={dialog.title || '确认操作'}
      onClose={cancel}
      initialFocus="#confirm-cancel"
      footer={
        <>
          <ActionButton id="confirm-cancel" variant="secondary" label="取消" onClick={cancel} />
          <ActionButton
            id="confirm-ok"
            variant={dialog.danger ? 'danger' : 'primary'}
            label={dialog.confirmText || '确定'}
            onClick={async () => {
              const pending = dialog.onConfirm?.();
              close();
              await pending;
            }}
          />
        </>
      }
    >
      <p className="confirm-message">{dialog.message}</p>
    </Modal>
  );
}

export function ShortcutsModal() {
  const sendKey = useStore((state) => state.alertPrefs.sendKey);
  const ideMode = useStore((state) => Boolean(state.ui.ideMode));
  const keymap = useIdeStore((state) => state.keymap);
  const setKeymap = useIdeStore((state) => state.setKeymap);
  const close = () => useStore.getState().setUi({ shortcutsOpen: false });
  const keymapTitle = keymap === 'vscode' ? 'AI-Native IDE（通用 / VS Code 键位）' : 'AI-Native IDE（JetBrains 键位）';
  const quickOpenHint = keymap === 'vscode'
    ? `${formatIdeShortcut('search-everywhere', keymap)} / ${formatShortcutSpec('Double Shift')}`
    : `${formatShortcutSpec('Mod+P')} / ${formatIdeShortcut('search-everywhere', keymap)}`;
  const quickFixHint = `${formatShortcutSpec('Mod+.')} / ${formatShortcutSpec('Alt+Enter')}`;
  const mac = isMacPlatform();
  let deleteLineSpec = 'Mod+Shift+K';
  if (keymap === 'jetbrains') deleteLineSpec = mac ? 'Mod+Backspace' : 'Ctrl+Y';
  let multiCursorSpec = 'Mod+D';
  if (keymap === 'jetbrains') multiCursorSpec = mac ? 'Ctrl+G' : 'Alt+J';
  const replaceHint = keymap === 'jetbrains' ? formatShortcutSpec('Mod+R') : formatShortcutSpec('Mod+H');
  const lineEditHint = keymap === 'jetbrains'
    ? `${formatShortcutSpec('Mod+D')} / ${formatShortcutSpec(deleteLineSpec)} / ${formatShortcutSpec('Shift+Alt+↑↓')}`
    : `${formatShortcutSpec(deleteLineSpec)} / ${formatShortcutSpec('Shift+Alt+↑↓')}`;
  const selectEditHint = `${formatShortcutSpec(multiCursorSpec)} / ${formatShortcutSpec('Alt+↑↓')}`;
  const commentCloseHint = `${formatShortcutSpec('Mod+/')} · ${formatShortcutSpec('Mod+Shift+/')} · ${formatIdeShortcut('close-tab', keymap)}`;
  const debugStepHint = [
    formatIdeShortcut('toggle-breakpoint', keymap),
    formatIdeShortcut('debug-resume', keymap),
    formatIdeShortcut('debug-step-over', keymap),
    formatIdeShortcut('debug-step-into', keymap),
    formatIdeShortcut('debug-step-out', keymap)
  ].join(' · ');
  const ideGroup = {
    title: keymapTitle,
    isIde: true,
    items: [
      ['切换对话 / IDE 视角', formatIdeShortcut('toggle-ide-mode', keymap)],
      ['切换 / 聚焦右侧 Agent 面板', formatShortcutSpec('Mod+Shift+L')],
      ['打开 / 关闭 Agent 历史会话', formatShortcutSpec('Mod+Alt+L')],
      ['保存当前文件（全局有效）', formatShortcutSpec('Mod+S')],
      ['快速打开（@ 符号 / : 行号 / > 命令）', quickOpenHint],
      ['文件内查找 / 替换', `${formatShortcutSpec('Mod+F')} / ${replaceHint}`],
      ['全局代码搜索（Find in Files）', formatIdeShortcut('find-in-files', keymap)],
      ['最近打开的文件 / 文件结构大纲', `${formatIdeShortcut('recent-files', keymap)} / ${formatIdeShortcut('file-structure', keymap)}`],
      ['跳转到定义 / 查找所有引用', `${formatIdeShortcut('go-to-definition', keymap)} / ${formatIdeShortcut('find-references', keymap)}`],
      ['快速修复 / 自动导包（Quick Fix）', quickFixHint],
      ['光标后退 / 前进', `${formatIdeShortcut('navigate-back', keymap)} / ${formatIdeShortcut('navigate-forward', keymap)}`],
      ['跳转到指定行:列 / 恢复刚关闭标签', `${formatIdeShortcut('goto-line', keymap)} / ${formatIdeShortcut('reopen-closed-tab', keymap)}`],
      ['IDE 终端 / 底部面板 / 左侧栏', `${formatShortcutSpec('Ctrl+`')} / ${formatShortcutSpec('Mod+J')} / ${formatShortcutSpec('Mod+B')}`],
      [keymap === 'jetbrains' ? '复制选区或行 / 删除行 / 移动行' : '删除行 / 上下移动行', lineEditHint],
      ['多光标选下一项 / 扩展或收缩选区', selectEditHint],
      ['自动缩进当前行 / 选区', formatShortcutSpec('Mod+Alt+I')],
      ['行注释 / 块注释 / 关闭标签页', commentCloseHint],
      ['运行 / 调试 / 停止', `${formatIdeShortcut('run-current', keymap)} / ${formatIdeShortcut('debug-current', keymap)} / ${formatIdeShortcut('stop-current', keymap)}`],
      ['断点 / 继续 / 步过 / 步入 / 步出', debugStepHint]
    ]
  };
  const baseGroups = [
    {
      title: '输入与对话控制',
      isIde: false,
      items: [
        ['发送消息', sendKey === 'mod-enter' ? `${shortcut('Enter')}` : 'Enter'],
        ['换行', sendKey === 'mod-enter' ? 'Enter' : 'Shift+Enter'],
        ['切换分析 / 执行模式', 'Shift+Tab'],
        ['引用文件 / 快捷指令', '@ /'],
        ['翻阅本会话历史输入', '↑ / ↓'],
        ['中断运行中的任务', 'Esc']
      ]
    },
    {
      title: '等待审批与用户选择',
      isIde: false,
      items: [
        ['批准第一条待审批操作', altShortcut('Y')],
        ['拒绝第一条待审批操作', altShortcut('N')],
        ['快速勾选第 1-9 个提问选项', '1 .. 9'],
        ['确认提交当前已勾选选项', 'Enter'],
        ['一键直选第 1-9 个提问选项', altShortcut('1 .. 9')],
        ['在选项卡片内切换焦点', '↑ / ↓']
      ]
    },
    {
      title: '工作台导航',
      isIde: false,
      items: [
        ['新建任务', `${shortcut('N')} / ${formatShortcutSpec('Alt+Shift+N')}`],
        ['命令面板 / 会话跳转', shortcut('K')],
        ['搜索历史消息与书签', shortcut('Shift+F')],
        ['展开 / 收起左侧栏', shortcut('B')],
        ['展开 / 收起右侧审阅 / 底部面板', shortcut('J')],
        ['打开设置', shortcut(',')],
        ['打开 / 关闭快捷键速查表', `${formatShortcutSpec('Mod+Shift+/')} / ${shortcut('/')}`]
      ]
    }
  ];
  const groups = ideMode ? [ideGroup, ...baseGroups] : [...baseGroups, ideGroup];
  return (
    <Modal
      id="shortcuts-modal"
      title="键盘快捷键速查"
      width={ideMode ? 680 : undefined}
      onClose={close}
      footer={<ActionButton label="关闭" variant="primary" onClick={close} />}
    >
      <div className="shortcuts-grid">
        {groups.map((group) => (
          <section key={group.title} className="shortcuts-section">
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '8px', marginBottom: '6px' }}>
              <h3 style={{ margin: 0 }}>{group.title}</h3>
              {group.isIde && (
                <div role="group" aria-label="切换 IDE 键位方案" style={{ display: 'inline-flex', alignItems: 'center', gap: '4px' }}>
                  <ActionButton
                    id="shortcuts-keymap-vscode"
                    size="xs"
                    variant={keymap === 'vscode' ? 'primary' : 'ghost'}
                    aria-pressed={keymap === 'vscode'}
                    onClick={() => setKeymap('vscode')}
                  >
                    通用
                  </ActionButton>
                  <ActionButton
                    id="shortcuts-keymap-jetbrains"
                    size="xs"
                    variant={keymap === 'jetbrains' ? 'primary' : 'ghost'}
                    aria-pressed={keymap === 'jetbrains'}
                    onClick={() => setKeymap('jetbrains')}
                  >
                    JetBrains
                  </ActionButton>
                </div>
              )}
            </div>
            <dl className="shortcut-list">
              {group.items.map(([label, keys]) => (
                <div key={label}><dt>{label}</dt><dd><kbd>{keys}</kbd></dd></div>
              ))}
            </dl>
          </section>
        ))}
      </div>
    </Modal>
  );
}
