import { configuredWorkbenchUrl, workbenchAddress } from './workbench-security.mjs';

const escapeHtml = value => String(value).replace(/[&<>"']/g, char => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[char]));

export const RECOVERY_EXPORT_PREFIX = 'pilot-recovery://export-diagnostics?nonce=';
const SAFE_RECOVERY_EXPORT_URL = /^pilot-recovery:\/\/export-diagnostics\?nonce=[a-f0-9]{16,64}$/;

export function buildRecoveryExportUrl(nonce) {
  const token = String(nonce || '');
  return /^[a-f0-9]{16,64}$/.test(token) ? `${RECOVERY_EXPORT_PREFIX}${token}` : '';
}

export function isValidRecoveryExportUrl(url, expectedNonce) {
  const expected = buildRecoveryExportUrl(expectedNonce);
  return Boolean(expected && typeof url === 'string' && url === expected);
}

const RECOVERY_COPY = {
  offline: {
    title: 'Pilot · 连接服务',
    heading: '暂时无法连接服务',
    body: '启动或重启 Pilot 服务后，系统会自动探测并恢复工作台，也可以手动点击重试。',
    primaryLabel: '重新连接'
  },
  crashed: {
    title: 'Pilot · 渲染进程恢复',
    heading: '工作台页面意外中断',
    body: '渲染进程发生异常退出，为避免反复崩溃已暂停自动重载。你可以手动重新加载，或先导出脱敏诊断快照排查原因。',
    primaryLabel: '重新加载工作台'
  },
  unresponsive: {
    title: 'Pilot · 页面无响应恢复',
    heading: '工作台暂时失去响应',
    body: '当前页面长时间未响应用户操作。你可以重新加载工作台恢复使用，或导出脱敏诊断快照保留现场信息。',
    primaryLabel: '重新加载工作台'
  },
  'load-failed': {
    title: 'Pilot · 页面加载失败',
    heading: '工作台页面加载失败',
    body: '与本地工作台的通信中断或返回异常。确认 Pilot 服务运行后可点击重新加载，也可导出脱敏诊断快照。',
    primaryLabel: '重新加载工作台'
  }
};

export function offlinePage(address, options = {}) {
  let target;
  try { target = workbenchAddress(address); } catch { target = workbenchAddress(configuredWorkbenchUrl({})); }
  const kind = Object.prototype.hasOwnProperty.call(RECOVERY_COPY, options?.kind) ? options.kind : 'offline';
  const copy = RECOVERY_COPY[kind];
  const detail = typeof options?.detail === 'string' ? options.detail.trim().slice(0, 280) : '';
  const exportUrl = typeof options?.exportActionUrl === 'string' && SAFE_RECOVERY_EXPORT_URL.test(options.exportActionUrl)
    ? options.exportActionUrl
    : '';
  const detailBlock = detail ? `<div class="detail">${escapeHtml(detail)}</div>` : '';
  const exportButton = exportUrl ? `<a class="secondary" href="${escapeHtml(exportUrl)}">导出诊断快照</a>` : '';
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${escapeHtml(copy.title)}</title>
<style>
:root {
  color-scheme: light dark;
  --page: #fafafa;
  --ink: #202020;
  --muted: #5c5c5c;
  --border: #d8d8d8;
  --surface: #f0f0f0;
  font: 14px/1.7 system-ui, sans-serif;
  color: var(--ink);
  background: var(--page);
}
@media (prefers-color-scheme: dark) {
  :root { --page: #171717; --ink: #ededed; --muted: #b5b5b5; --border: #333333; --surface: #232323; }
}
* { box-sizing: border-box; }
body { margin: 0; min-height: 100vh; min-height: 100dvh; display: grid; place-items: center; padding: 24px; }
main { width: 100%; max-width: 440px; }
.brand { color: var(--muted); margin-bottom: 24px; }
h1 { font-size: 26px; font-weight: 600; line-height: 1.4; margin: 0 0 12px; }
p { color: var(--muted); margin: 0 0 18px; }
code { display: block; font-size: 13px; overflow-wrap: anywhere; margin-top: 8px; }
.detail { font-size: 12px; color: var(--muted); background: var(--surface); border: 1px solid var(--border); border-radius: 8px; padding: 10px 12px; margin: 0 0 20px; overflow-wrap: anywhere; }
.actions { display: flex; flex-wrap: wrap; gap: 10px; }
a {
  display: inline-flex; min-height: 44px; align-items: center; justify-content: center;
  background: var(--ink); color: var(--page); border-radius: 8px; padding: 8px 18px;
  text-decoration: none; font-weight: 600;
}
a.secondary {
  background: transparent; color: var(--ink); border: 1px solid var(--border); font-weight: 500;
}
a:hover { opacity: .87; }
a:focus-visible { outline: 2px solid var(--ink); outline-offset: 3px; }
</style></head><body><main><div class="brand">Pilot · 桌面工作台</div><h1>${escapeHtml(copy.heading)}</h1><p>${escapeHtml(copy.body)}<code>${escapeHtml(target.origin)}</code></p>${detailBlock}<div class="actions"><a href="${escapeHtml(target.href)}">${escapeHtml(copy.primaryLabel)}</a>${exportButton}</div></main></body></html>`;
}
