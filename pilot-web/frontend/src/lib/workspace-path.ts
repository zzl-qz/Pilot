/**
 * 工作区路径的展示形式：家目录压成 `~`，Windows 反斜杠统一成 `/`。
 * 前端拿不到桌面端真实 home 时，按各平台常见家目录形态推断（macOS/Linux 的 /Users、/home，Windows 的 X:/Users）。
 */
const HOME_PATTERN = /^(?:\/Users\/[^/]+|\/home\/[^/]+|[A-Za-z]:\/Users\/[^/]+)(?=\/|$)/;

export function displayWorkspacePath(path: string): string {
  const normalized = path.trim().replace(/\\/g, '/');
  if (!normalized) return '';
  const home = HOME_PATTERN.exec(normalized)?.[0] || '';
  return home ? `~${normalized.slice(home.length)}` : normalized;
}
