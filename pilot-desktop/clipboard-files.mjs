// 已遵守 Clean Code 规范版本：v1.0
import { lstat, readFile } from 'node:fs/promises';
import { basename } from 'node:path';
import { fileURLToPath } from 'node:url';
import { isRegularFileStat, isWindowsUncPath, parseClipboardFilePaths } from './protocol.mjs';

const CLIPBOARD_IMAGE_MIME = new Map([
  ['.png', 'image/png'], ['.jpg', 'image/jpeg'], ['.jpeg', 'image/jpeg'],
  ['.webp', 'image/webp'], ['.gif', 'image/gif']
]);

const BINARY_CLIPBOARD_FORMAT = /FileNameW|CF_HDROP|text\/uri-list|gnome-copied-files/i;

function logDefaultDiagnostic(kind, detail) {
  process.stderr.write(`[pilot-desktop][${kind}] ${detail}\n`);
}

function resolveSafeLimit(rawItem, fallback, maximum) {
  const numericValue = Number(rawItem);
  return Number.isSafeInteger(numericValue) && numericValue > 0 ? Math.min(numericValue, maximum) : fallback;
}

function normalizeClipboardLimits(rawLimits) {
  const source = rawLimits && typeof rawLimits === 'object' ? rawLimits : {};
  return {
    maxFiles: resolveSafeLimit(source.maxFiles, 64, 64),
    maxFileBytes: resolveSafeLimit(source.maxFileBytes, 2 * 1024 * 1024, 64 * 1024 * 1024),
    maxTotalBytes: resolveSafeLimit(source.maxTotalBytes, 25 * 1024 * 1024, 128 * 1024 * 1024)
  };
}

function formatByteSize(bytes) {
  return bytes >= 1024 * 1024 ? `${(bytes / 1024 / 1024).toFixed(1)} MB` : `${Math.round(bytes / 1024)} KB`;
}

function parseClipboardFileUrl(rawText, platform, onDiagnostic) {
  try {
    return fileURLToPath(new URL(rawText), { windows: platform === 'win32' });
  } catch (urlError) {
    onDiagnostic('clipboard-url-invalid', `${rawText}: ${urlError.message}`);
    return '';
  }
}

function normalizeClipboardPath(rawValue, platform, onDiagnostic) {
  let text = String(rawValue || '').replace(/^\uFEFF/, '').trim();
  if (!text || text === 'copy' || text.startsWith('#')) return '';
  if ((text.startsWith('"') && text.endsWith('"')) || (text.startsWith("'") && text.endsWith("'"))) {
    text = text.slice(1, -1);
  }
  if (/^file:/i.test(text)) return parseClipboardFileUrl(text, platform, onDiagnostic);
  if (platform === 'win32') return isWindowsUncPath(text) || !/^[A-Za-z]:[\\/]/.test(text) ? '' : text;
  return text.startsWith('/') ? text : '';
}

function readClipboardFormatPayload(clipboard, format, platform) {
  // Linux 下 text/uri-list 与 gnome-copied-files 含二进制/NUL 分隔，需优先走 readBuffer 避免截断。
  if (BINARY_CLIPBOARD_FORMAT.test(format) && typeof clipboard.readBuffer === 'function') {
    const buffer = clipboard.readBuffer(format);
    if (platform !== 'win32' && /uri-list|gnome-copied-files/i.test(format)) return buffer.toString('utf8');
    return buffer;
  }
  return clipboard.read(format);
}

function collectClipboardFormats(clipboard, onDiagnostic) {
  try {
    return clipboard.availableFormats() || [];
  } catch (formatError) {
    onDiagnostic('clipboard-formats-unavailable', formatError.message);
    return [];
  }
}

function appendUniquePaths(foundMap, candidates, context) {
  for (const candidate of candidates) {
    if (foundMap.size >= context.limit) return;
    const resolvedPath = normalizeClipboardPath(candidate, context.platform, context.onDiagnostic);
    if (!resolvedPath) continue;
    const dedupKey = context.platform === 'win32' ? resolvedPath.toLowerCase() : resolvedPath;
    if (!foundMap.has(dedupKey)) foundMap.set(dedupKey, resolvedPath);
  }
}

function extractClipboardPaths(clipboard, context) {
  const foundMap = new Map();
  for (const format of collectClipboardFormats(clipboard, context.onDiagnostic)) {
    try {
      const payload = readClipboardFormatPayload(clipboard, format, context.platform);
      appendUniquePaths(foundMap, parseClipboardFilePaths(format, payload, context.platform), context);
    } catch (readError) {
      context.onDiagnostic('clipboard-format-read-failed', `${format}: ${readError.message}`);
    }
  }
  if (foundMap.size === 0) {
    try {
      appendUniquePaths(foundMap, clipboard.readText().split(/\r?\n/), context);
    } catch (textError) {
      context.onDiagnostic('clipboard-text-read-failed', textError.message);
    }
  }
  return [...foundMap.values()];
}

async function inspectClipboardFileStat(filePath, fileName, statFunction) {
  try {
    return { ok: true, stat: await statFunction(filePath) };
  } catch (statError) {
    return {
      ok: false,
      error: `无法读取「${fileName}」（${statError.code || statError.message}），文件可能已移动或没有权限。`
    };
  }
}

function validateFileStat(statInfo, fileName, limits, accumulatedBytes) {
  if (!isRegularFileStat(statInfo)) {
    return `「${fileName}」不是普通文件；文件夹请压缩后再拖入，或拖入其中的文件。`;
  }
  if (statInfo.size <= 0) return `「${fileName}」是空文件，无法添加。`;
  if (statInfo.size > limits.maxFileBytes) {
    return `「${fileName}」超过单文件上限（${formatByteSize(limits.maxFileBytes)}）。`;
  }
  if (accumulatedBytes + statInfo.size > limits.maxTotalBytes) {
    return `附件总量超过单条消息上限（${formatByteSize(limits.maxTotalBytes)}）。`;
  }
  return '';
}

async function loadClipboardAttachment(filePath, limits, accumulatedBytes, ioAdapters) {
  const fileName = basename(filePath) || '附件';
  const statResult = await inspectClipboardFileStat(filePath, fileName, ioAdapters.statFunction);
  if (!statResult.ok) return statResult;
  const validationError = validateFileStat(statResult.stat, fileName, limits, accumulatedBytes);
  if (validationError) return { ok: false, error: validationError };
  try {
    const fileBytes = await ioAdapters.readFileFunction(filePath);
    const extension = fileName.slice(fileName.lastIndexOf('.')).toLowerCase();
    const mimeType = CLIPBOARD_IMAGE_MIME.get(extension) || 'application/octet-stream';
    const dataUrl = `data:${mimeType};base64,${fileBytes.toString('base64')}`;
    return {
      ok: true,
      file: { name: fileName, mimeType, size: fileBytes.length, dataBase64: dataUrl },
      nextTotalBytes: accumulatedBytes + statResult.stat.size
    };
  } catch (readError) {
    return { ok: false, error: `无法读取「${fileName}」的内容（${readError.code || readError.message}）。` };
  }
}

async function collectClipboardAttachments(paths, limits, ioAdapters) {
  const files = [];
  let totalBytes = 0;
  for (const filePath of paths) {
    const loaded = await loadClipboardAttachment(filePath, limits, totalBytes, ioAdapters);
    if (!loaded.ok) return loaded;
    files.push(loaded.file);
    totalBytes = loaded.nextTotalBytes;
  }
  return { ok: true, files };
}

/**
 * 异步读取系统剪贴板中用户复制的文件（兼容 Windows/macOS/Linux），拒绝非普通文件与超限体积。
 *
 * @example
 * const result = await readClipboardFiles({ maxFiles: 10 }, { clipboard });
 */
export async function readClipboardFiles(rawLimits, options = {}) {
  const {
    clipboard,
    platform = process.platform,
    statFn: statFunction = lstat,
    readFileFn: readFileFunction = readFile,
    onDiagnostic = logDefaultDiagnostic
  } = options;
  const limits = normalizeClipboardLimits(rawLimits);
  const paths = extractClipboardPaths(clipboard, { limit: limits.maxFiles, platform, onDiagnostic });
  if (paths.length === 0) {
    const pasteShortcut = platform === 'darwin' ? '⌘V' : 'Ctrl+V';
    return { ok: false, error: `系统剪贴板中没有文件。复制文件后再按 ${pasteShortcut}，或直接拖入文件。` };
  }
  return collectClipboardAttachments(paths, limits, { statFunction, readFileFunction });
}
