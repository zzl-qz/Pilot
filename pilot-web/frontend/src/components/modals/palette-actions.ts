import { useStore } from '../../store.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { downloadSessionExport, exportFailureMessage, saveSessionMarkdown } from '../../lib/session-export.js';
import { buildThreadTranscript } from '../../lib/transcript.js';

export function runPaletteAction(action: string) {
  const state = useStore.getState();
  switch (action) {
    case 'refresh-workbench':
      state.refreshWorkbench();
      break;
    case 'reload-workbench':
      state.setUi({ paletteOpen: false });
      state.reloadWorkbench();
      break;
    case 'new-session':
      state.startNewSession();
      requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      break;
    case 'pick-workspace':
      state.setUi({ picker: { title: '切换工作区' } });
      break;
    case 'toggle-theme': {
      const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
      state.setTheme(next);
      state.showNotice(next === 'dark' ? '已切换至深色外观' : '已切换至浅色外观');
      break;
    }
    case 'toggle-sidebar':
      state.setUi((ui) => ({ sidebarOpen: !ui.sidebarOpen }));
      break;
    case 'focus-composer':
      requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      break;
    case 'open-context':
      requestAnimationFrame(() => useStore.getState().composerApi?.openContext?.());
      break;
    case 'toggle-activity':
      state.setUi((ui) => ({ inspectorOpen: !ui.inspectorOpen }));
      break;
    case 'open-settings':
      state.setUi({ settingsOpen: true, settingsSection: 'appearance' });
      break;
    case 'refresh-changes':
      state.loadChanges();
      break;
    case 'copy-session-id':
      if (state.sessionId) {
        writeClipboard(state.sessionId).then((ok) =>
          state.showNotice(ok ? '会话 ID 已复制' : '自动复制不可用。请在对话操作中选择「复制会话 ID」，然后手动复制。')
        );
      } else {
        state.showNotice('当前还没有已创建的会话');
      }
      break;
    case 'reset-view':
      state.setUi({ filters: 'all', inspectorTab: 'activity', changeView: null });
      break;
    case 'export-markdown':
      void exportTranscript();
      break;
    case 'toggle-notify':
      state.toggleNotify();
      break;
    case 'open-alerts':
      state.setUi({ settingsOpen: true, settingsSection: 'alerts' });
      break;
    case 'toggle-sound': {
      const next = !state.alertPrefs.soundEnabled;
      state.updateAlertPrefs({ soundEnabled: next });
      state.showNotice(next ? '已开启任务提示音' : '已关闭任务提示音');
      break;
    }
    case 'open-shortcuts':
      state.setUi({ shortcutsOpen: true });
      break;
    case 'reconnect':
      if (state.sessionId) {
        state.connectSse(state.sessionId, state.thread.cursor);
        state.showNotice('已重新连接事件流');
      } else {
        state.showNotice('当前还没有已创建的会话');
      }
      break;
    default:
      break;
  }
}

async function exportTranscript() {
  const state = useStore.getState();
  try {
    const result = state.sessionId
      ? await downloadSessionExport(state.sessionId, state.sessionTitle)
      : await saveSessionMarkdown(state.sessionTitle, () => buildThreadTranscript({
          title: state.sessionTitle,
          workspace: state.workspace,
          exportedAt: new Date().toLocaleString(),
          rows: state.thread.rows
        }));
    if (result.mode === 'manual') state.setUi({ exportCopy: result.text });
    else state.showNotice(result.notice);
  } catch (error) {
    state.showNotice(exportFailureMessage(error));
  }
}
