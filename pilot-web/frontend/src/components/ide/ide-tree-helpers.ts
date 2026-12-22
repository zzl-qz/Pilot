import { api } from '../../api.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { ideApi } from '../../lib/ide/ide-api.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import type { CommandFileLink } from '../../lib/command-tasks.js';

/** 跨平台复制到剪贴板并给出明确 IDE 状态栏反馈（剪贴板不可用时退化展示原文）。 */
export async function copyTextWithNotice(text: string, label: string): Promise<boolean> {
  let ok = false;
  try {
    if (navigator?.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      ok = true;
    }
  } catch (error) {
    void error;
  }
  useIdeStore.getState().setNotice({
    tone: ok ? 'ok' : 'warn',
    text: ok ? `已复制${label}：${text}` : `${label}：${text}`
  });
  return ok;
}

/** 调用后端本机打开或文件管理器定位，失败时向 IDE 状态栏提示替代操作。 */
export function triggerNativeFileOpen(
  sessionId: string | null,
  workspace: string,
  path: string,
  mode: 'open' | 'reveal'
): void {
  if (!path || (!sessionId && !workspace)) return;
  void api.openFileNative(sessionId, workspace, path, mode).then((res) => {
    if (!res) return;
    useIdeStore.getState().setNotice({
      tone: res.ok ? 'ok' : 'warn',
      text: res.ok ? res.message : ([res.message, res.alternative].filter(Boolean).join(' ') || '当前环境无法直接打开本机应用')
    });
  }).catch((err) => {
    useIdeStore.getState().setNotice({ tone: 'danger', text: errorInfo(err).message || '系统打开失败' });
  });
}

/** 触发浏览器下载当前工作区文件。 */
export function downloadWorkspaceFile(sessionId: string | null, workspace: string, path: string): void {
  if (!path || (!sessionId && !workspace) || typeof document === 'undefined') return;
  const link = document.createElement('a');
  link.href = api.fileRawUrl(sessionId, workspace, path, true);
  link.download = path.split(/[\\/]/).pop() || '';
  link.style.display = 'none';
  document.body.append(link);
  link.click();
  link.remove();
}

/** 将编辑器选区 Prompt 发送给右侧/主对话 Pilot Agent（运行中自动填入输入框）。 */
export async function dispatchPromptToPilot(
  prompt: string,
  onSendToChat?: (prompt: string) => void | Promise<void>
): Promise<void> {
  if (onSendToChat) {
    await onSendToChat(prompt);
    return;
  }
  const mainStore = useStore.getState();
  if (mainStore.running || mainStore.cancelling || mainStore.pausing) {
    const composer = mainStore.composerApi;
    if (composer) {
      const existing = typeof composer.getText === 'function' ? composer.getText() : '';
      composer.appendText(existing.trim() ? `\n\n${prompt}` : prompt);
      composer.focus();
      mainStore.showNotice('当前任务运行中，已将代码指令填入主对话输入框');
    }
    return;
  }
  await mainStore.submitInput(prompt);
}

/** 计算新建同级文件/文件夹时的父目录：目录返回自身，文件返回其父目录（根目录文件返回空串）。 */
export function resolveParentDir(targetPath: string, isDirectory: boolean): string {
  const clean = normalizePath(targetPath);
  if (!clean) return '';
  if (isDirectory) return clean;
  const slash = clean.lastIndexOf('/');
  return slash >= 0 ? clean.slice(0, slash) : '';
}

/**
 * 计算重命名输入框的默认选中区间（IDEA 风格）：
 * 仅选中文件名主干，不含目录前缀与扩展名（如 `src/ContextCompactor.java` -> 仅选 `ContextCompactor`）。
 * 隐藏点文件（如 `.gitignore`）或目录选中完整末段名。
 */
export function computeRenameSelectionRange(
  fullPath: string,
  isDirectory = false
): { start: number; end: number } {
  const raw = String(fullPath || '');
  if (!raw) return { start: 0, end: 0 };
  const slash = raw.lastIndexOf('/');
  const start = slash >= 0 ? slash + 1 : 0;
  const base = raw.slice(start);
  if (isDirectory || !base) return { start, end: raw.length };
  const dot = base.lastIndexOf('.');
  // dot > 0 排除 `.gitignore` 这类首字符为点的隐藏文件
  const end = dot > 0 ? start + dot : raw.length;
  return { start, end };
}

/** 生成目录右键「在此目录中查找…」对应的路径掩码 glob。 */
export function buildDirectoryGlob(dirPath: string): string {
  const clean = normalizePath(dirPath);
  return clean ? `${clean}/**` : '';
}

/** 提取单行非空选区文本（供 Mod+Shift+F 自动带入全局搜索框），多行或超长返回 null。 */
export function extractSingleLineSelection(text: string | null | undefined, maxLen = 120): string | null {
  if (!text) return null;
  if (/[\r\n]/.test(text)) return null;
  const trimmed = text.trim();
  if (!trimmed || trimmed.length > maxLen) return null;
  return trimmed;
}

/** 解析运行日志/交互终端中的 `file:line` 链接（纯文件名回查已打开标签或搜索接口），返回可直接打开的工作区相对路径。 */
export async function resolveWorkspaceFileLinkPath(
  sessionId: string | null,
  link: Pick<CommandFileLink, 'path'>
): Promise<string> {
  let targetPath = link.path;
  if (!targetPath.includes('/') && sessionId) {
    const ide = useIdeStore.getState();
    const openMatch = ide.tabs.find((t) => t.path.endsWith(`/${targetPath}`) || t.path === targetPath);
    if (openMatch) {
      targetPath = openMatch.path;
    } else {
      try {
        const found = await ideApi.searchEverywhere(sessionId, targetPath, 'files', 10);
        const suffix = `/${targetPath.toLowerCase()}`;
        const best = found.items.find(
          (item) => item.path.toLowerCase() === targetPath.toLowerCase() || item.path.toLowerCase().endsWith(suffix)
        );
        if (best?.path) targetPath = best.path;
      } catch (err) {
        console.debug('[ide-file-link-resolve]', err);
      }
    }
  }
  return targetPath;
}
