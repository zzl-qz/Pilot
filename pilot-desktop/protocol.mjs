import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';

async function loadBrowserPolicy() {
  try {
    return await import(new URL('./browser-policy.mjs', import.meta.url));
  } catch (error) {
    if (error?.code !== 'ERR_MODULE_NOT_FOUND' && error?.code !== 'ENOENT') throw error;
    return await import(new URL('../pilot-core/src/main/resources/browser/browser-policy.mjs', import.meta.url));
  }
}

const browserPolicy = await loadBrowserPolicy();

export const {
  DANGEROUS_DOWNLOAD_EXTENSIONS,
  isDangerousDownloadExtension,
  isLoopbackHost: isLoopback,
  sanitizeDiagnosticText: scrubLogText,
  sanitizeDiagnosticUrl,
  sanitizeDownloadFilename
} = browserPolicy;

/** 人在地址栏输入的地址。本机没写协议时用 http，其它主机用 https。 */
export function userPageUrl(input) {
  const text = String(input || '').trim();
  if (!text) return null;
  const hasScheme = /^[a-z][a-z0-9+.-]*:\/\//i.test(text);
  let url;
  try {
    url = new URL(hasScheme ? text : `http://${text}`);
  } catch {
    return null;
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
  if (!hasScheme && !isLoopback(url.hostname)) url.protocol = 'https:';
  return url.href;
}

/** 工作区与命名档案持久分区：默认档案保持原有分区名零迁移成本，命名档案按 profileId 隔离登录态。 */
export function partitionName(workspace, profileId = 'default') {
  const digest = createHash('sha256').update(String(workspace || 'default')).digest('hex').slice(0, 16);
  const cleanProfile = String(profileId || 'default').trim().toLowerCase();
  if (!cleanProfile || cleanProfile === 'default' || !/^[a-z0-9_-]{1,32}$/.test(cleanProfile)) {
    return `persist:pilot-${digest}`;
  }
  return `persist:pilot-${digest}-${cleanProfile}`;
}

/** 清理 Electron / Pilot 品牌 UA 特征，防止站点将内嵌 WebContentsView 误判为非常规浏览器。 */
export function normalizeDesktopUserAgent(rawUa) {
  return String(rawUa || '')
    .replace(/\s+Electron\/[0-9.]+/g, '')
    .replace(/\s+Pilot\/[0-9.]+/g, '')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/** 占位矩形换成物理像素对齐的视口。太小或标成不可见时把原生页面藏起来。 */
export function snapBounds(bounds) {
  const x = Math.max(0, Math.round(Number(bounds?.x) || 0));
  const y = Math.max(0, Math.round(Number(bounds?.y) || 0));
  const width = Math.max(0, Math.round(Number(bounds?.width) || 0));
  const height = Math.max(0, Math.round(Number(bounds?.height) || 0));
  const visible = Boolean(bounds?.visible) && width >= 40 && height >= 40;
  return { x, y, width, height, visible };
}

/** 将视口矩形钳制在窗口内容区尺寸之内，越界或过小时强制标为不可见。 */
export function clampStageBounds(bounds, contentWidth, contentHeight) {
  const maxW = Math.max(0, Math.round(Number(contentWidth) || 0));
  const maxH = Math.max(0, Math.round(Number(contentHeight) || 0));
  const snapped = snapBounds(bounds);
  const x = Math.min(snapped.x, maxW);
  const y = Math.min(snapped.y, maxH);
  const width = Math.max(0, Math.min(snapped.width, maxW - x));
  const height = Math.max(0, Math.min(snapped.height, maxH - y));
  const visible = snapped.visible && width >= 40 && height >= 40;
  return { x, y, width, height, visible };
}

const LOOPBACK_MARKER_HOSTS = new Set(['127.0.0.1', 'localhost', '[::1]', '::1']);
const MARKER_PATH_PATTERN = /^\/marker\/[a-z0-9_-]+$/i;

export function isMarkerUrl(url) {
  if (!url) return false;
  let parsed;
  try {
    parsed = new URL(String(url).trim());
  } catch {
    return false;
  }
  if (parsed.protocol !== 'http:') return false;
  if (!LOOPBACK_MARKER_HOSTS.has(parsed.hostname.toLowerCase())) return false;
  return MARKER_PATH_PATTERN.test(parsed.pathname);
}

export function markerPath(tabId) {
  return `/marker/${encodeURIComponent(tabId)}`;
}

export function isWindowsUncPath(value) {
  return /^(?:\\\\|\/\/)[^\\/]+[\\/][^\\/]+/.test(String(value || ''));
}

function decodeXmlEntities(text) {
  return String(text || '')
    .replace(/&#x([0-9a-f]+);/gi, (_, hex) => String.fromCodePoint(parseInt(hex, 16)))
    .replace(/&#([0-9]+);/g, (_, dec) => String.fromCodePoint(parseInt(dec, 10)))
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

function decodeWin32DropFiles(buffer) {
  let payload = buffer;
  let wide = true;
  if (buffer.length >= 20) {
    const pFiles = buffer.readUInt32LE(0);
    const fWide = buffer.readUInt32LE(16);
    if (pFiles >= 20 && pFiles < buffer.length && (fWide === 0 || fWide === 1)) {
      payload = buffer.subarray(pFiles);
      wide = fWide === 1;
    }
  }
  const text = (wide ? payload.toString('utf16le') : payload.toString('latin1')).replace(/^\uFEFF/, '');
  const end = text.indexOf('\0\0');
  const slice = end >= 0 ? text.slice(0, end) : text;
  return slice.split('\0');
}

export function parseClipboardFilePaths(format, input, platform) {
  const buffer = Buffer.isBuffer(input) ? input : Buffer.from(String(input || ''));
  let paths = [];
  if (platform === 'darwin' && /NSFilenamesPboardType/i.test(format)) {
    paths = [...buffer.toString('utf8').matchAll(/<string>([\s\S]*?)<\/string>/gi)]
      .map(match => decodeXmlEntities(match[1]));
  } else if (platform === 'win32' && /CF_HDROP/i.test(format)) {
    paths = decodeWin32DropFiles(buffer);
  } else if (platform === 'win32' && /FileNameW/i.test(format)) {
    paths = buffer.toString('utf16le').replace(/^\uFEFF/, '').split('\0');
  } else if (platform === 'win32' && /FileName/i.test(format)) {
    paths = buffer.toString('latin1').split('\0');
  } else if (/uri-list|file-url|gnome-copied-files/i.test(format)) {
    paths = buffer.toString('utf8').split(/\r?\n/).filter(line => !line.trim().startsWith('#')).map(value => {
      if (!/^file:/i.test(value)) return value;
      try {
        return fileURLToPath(new URL(value), { windows: platform === 'win32' });
      } catch (urlError) {
        process.stderr.write(`[pilot-desktop][clipboard-url-invalid] ${value}: ${urlError.message}\n`);
        return '';
      }
    });
  }
  return [...new Set(paths.map(value => String(value).trim()).filter(Boolean))];
}

export function isRegularFileStat(info) {
  return Boolean(info?.isFile?.() && !info.isSymbolicLink?.());
}

/** 桌面页自己的控制台 / 网络记录。空列表给一句固定说明，和旧面板同一句。 */
export function formatPageLogs(entries, kind) {
  const list = Array.isArray(entries) ? entries : [];
  if (kind === 'network') {
    if (!list.length) return '没有网络记录';
    return list.map((item) => {
      const status = item.statusCode || scrubLogText(item.error || '');
      return `${item.method || 'GET'} ${status} ${sanitizeDiagnosticUrl(item.url || '')}`.trim();
    }).join('\n');
  }
  if (!list.length) return '没有控制台记录';
  return list.map((item) => {
    const source = item.sourceId
      ? (/^https?:\/\//i.test(item.sourceId) ? sanitizeDiagnosticUrl(item.sourceId) : scrubLogText(item.sourceId))
      : '';
    const where = source ? ` @ ${source}${item.lineNumber ? ':' + item.lineNumber : ''}` : '';
    return `[${item.level || 'info'}] ${scrubLogText(item.message || '')}${where}`;
  }).join('\n');
}
