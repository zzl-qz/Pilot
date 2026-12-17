/** 对照 pilot-desktop-tauri 的原生桌面桥（Tauri v2）。 */
export interface DesktopAction { ok: boolean; error?: string; text?: string; url?: string }
/** 本机目录多选结果：取消时 canceled=true、paths 为空；远程服务或弹框失败时返回 code/message。 */
export interface SelectDirectoriesResult { ok: boolean; canceled?: boolean; paths?: string[]; code?: string; message?: string }
export interface BrowserRecent { url: string; title?: string; favicon?: string }
export interface BrowserEmulation { width: number; height: number }
export interface DesktopBrowserTab extends BrowserRecent {
  id: string;
  loading?: boolean;
  sessionId?: string | null;
  ownerSessionId?: string | null;
  agentId?: string;
  label?: string;
  detached?: boolean;
  emulated?: BrowserEmulation | null;
  agentControlled?: boolean;
  controlStatus?: string;
  openedBy?: 'agent' | 'user' | 'unknown';
  profileId?: string;
}
export interface DesktopBrowserState {
  tabs: DesktopBrowserTab[]; activeId: string | null; url: string; canGoBack: boolean; canGoForward: boolean;
  loading: boolean; cover: string | null; emulated: BrowserEmulation | null; error: string; recents: BrowserRecent[];
  activeProfileId?: string;
  profiles?: string[];
}
/** 桌面桥从系统剪贴板读出的文件；内容已经是 data URL，不需要再经过 FileReader。 */
export interface DesktopClipboardFile { name: string; mimeType: string; size: number; dataBase64: string }
export interface DesktopClipboardFilesResult { ok: boolean; files?: DesktopClipboardFile[]; error?: string }
export interface DesktopFileLimits { maxFiles: number; maxFileBytes: number; maxTotalBytes: number }
export type DesktopAlertKind = 'approval' | 'question' | 'done' | 'error';
export interface DesktopFloatingAlert {
  id: string;
  kind: DesktopAlertKind;
  sessionId?: string;
  sessionTitle?: string;
  callId?: string;
  title: string;
  body?: string;
  categoryLabel?: string;
  highRisk?: boolean;
  options?: string[];
  expiresAt?: string | number | null;
  theme?: 'light' | 'dark';
  autoCloseMs?: number;
}
export interface DesktopAlertAction {
  action: 'approve' | 'reject' | 'answer' | 'focus-session' | 'dismiss' | 'clear-all';
  id?: string;
  sessionId?: string;
  callId?: string;
  choice?: string;
  reason?: string;
}
/** 可选的嵌入式浏览器视图桥接能力（传统分屏视图使用；Tauri 默认走内置 WebBrowserPanel 统一浏览器）。 */
interface DesktopEmbeddedBrowserBridge {
  ensureTab(sessionId: string | null): Promise<DesktopBrowserState>;
  navigate(url: string): Promise<DesktopAction>;
  back(): Promise<DesktopAction>; forward(): Promise<DesktopAction>; reload(): Promise<DesktopAction>; stop(): Promise<DesktopAction>;
  newTab(): Promise<DesktopBrowserState>; closeTab(id: string): Promise<DesktopBrowserState>; selectTab(id: string): Promise<DesktopBrowserState>;
  detach(): Promise<DesktopBrowserState>; devtools(): Promise<DesktopAction>; logs(network: boolean): Promise<DesktopAction>;
  openMenu(): Promise<string>; find(text: string): Promise<DesktopAction>;
  onLog(callback: (entry: { network: boolean; line: string }) => void): () => void;
  onQuote(callback: (text: string) => void): () => void;
  onDownload(callback: (info: { state: string; name: string; path?: string }) => void): () => void;
  pick(): Promise<DesktopAction>; resetEmulation(): Promise<DesktopBrowserState>;
  removeRecent?: (url: string) => Promise<void> | void;
  clearRecents?: () => Promise<void> | void;
  setBounds(bounds: { x: number; y: number; width: number; height: number; visible: boolean }): void;
  setWorkspace(workspace: string): void;
  selectProfile?(profileId: string): Promise<DesktopAction & { activeProfileId?: string; profiles?: string[] }>;
  onState(callback: (state: DesktopBrowserState) => void): () => void;
  focusAddress(callback: () => void): () => void;
}

export interface DesktopBridge extends Partial<DesktopEmbeddedBrowserBridge> {
  runtime?: string;
  saveSessionMarkdown(name: string, text: string): Promise<{ ok: boolean; canceled?: boolean; path?: string; error?: string }>;
  onBrowserOpen?(callback: (url: string) => void): () => void;
  onNavigationNotice?(callback: (message: string) => void): () => void;
  openExternalUrl?(url: string): Promise<DesktopAction>;
  reloadWorkbench(): Promise<DesktopAction>;
  /** 告知主进程 IDE 是否处于 VS Code 键位调试态，避免 F5 被工作台刷新抢占。 */
  setIdeDebugActive?(active: boolean): Promise<DesktopAction>;
  onWorkbenchCommand(callback: (command: string) => void): () => void;
  copyPairingCode(code: string): Promise<DesktopAction>;
  /** 远程服务下返回 code=REMOTE_WORKBENCH。 */
  selectDirectories(): Promise<SelectDirectoriesResult>;
  /** 系统文件管理器 Ctrl+V 只给文件路径时，由主进程读取剪贴板中的文件。 */
  readClipboardFiles(limits: DesktopFileLimits): Promise<DesktopClipboardFilesResult>;
  showFloatingAlert(payload: DesktopFloatingAlert): Promise<{ ok: boolean; id?: string; count?: number; error?: string }>;
  dismissFloatingAlert(id: string): Promise<{ ok: boolean; count?: number }>;
  showNativeNotification(payload: { title: string; body?: string; sessionId?: string; id?: string }): Promise<{ ok: boolean; unsupported?: boolean; error?: string }>;
  setWindowAttention(payload: { urgentCount: number; kind?: string; bounce?: boolean }): Promise<{ ok: boolean; count?: number }>;
  focusMainWindow(): Promise<{ ok: boolean }>;
  onAlertAction(callback: (action: DesktopAlertAction) => void): () => void;
  onWindowFocusChange(callback: (state: { focused: boolean }) => void): () => void;
  syncDesktopRuntime(payload: {
    runningCount: number;
    pendingCount: number;
    dndActive: boolean;
    keepAwake: boolean;
    minimizeToTray: boolean;
  }): Promise<{ ok: boolean }>;
  setGlobalShortcut(accelerator: string): Promise<{ ok: boolean; accelerator?: string; error?: string }>;
  onDesktopPreferenceAction(callback: (action: string) => void): () => void;
  onMobileConnection(callback: () => void): () => void;
  openMobileConnection(): Promise<DesktopAction>;
  windowChrome?: { platform: string; integratedTitleBar: boolean };
  syncTheme?(themeMode: string): Promise<{ ok: boolean; themeMode?: string; dark?: boolean }>;
}

export type FullDesktopBrowserBridge = DesktopBridge & DesktopEmbeddedBrowserBridge;

export function hasEmbeddedDesktopBrowser(
  bridge: DesktopBridge | undefined,
): bridge is FullDesktopBrowserBridge {
  return Boolean(bridge && typeof bridge.ensureTab === 'function' && typeof bridge.onState === 'function');
}
