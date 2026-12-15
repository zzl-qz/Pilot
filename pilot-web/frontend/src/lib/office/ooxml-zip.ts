import JSZip from 'jszip';
import { sanitizeEmbeddedSvg } from './ooxml-sanitize.js';
import { attr, children, parseXml, type XmlNode } from './ooxml-xml.js';

export const MAX_OFFICE_FILE_BYTES = 30 * 1024 * 1024;
export const MAX_ZIP_ENTRIES = 2000;
export const MAX_ENTRY_UNCOMPRESSED_BYTES = 20 * 1024 * 1024;
export const MAX_TOTAL_UNCOMPRESSED_BYTES = 64 * 1024 * 1024;

const IMAGE_MIME_BY_EXT: Record<string, string> = {
  png: 'image/png',
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  gif: 'image/gif',
  webp: 'image/webp',
  bmp: 'image/bmp',
  svg: 'image/svg+xml',
};

export interface OoxmlRelationship {
  id: string;
  type: string;
  target: string;
  external: boolean;
}

export interface OoxmlArchive {
  zip: JSZip;
  totalBytesRead: number;
}

interface ZipStreamHelper {
  on(event: 'data', cb: (chunk: Uint8Array) => void): this;
  on(event: 'error', cb: (err: unknown) => void): this;
  on(event: 'end', cb: () => void): this;
  pause(): this;
  resume(): this;
}

interface ZipEntryWithMeta extends JSZip.JSZipObject {
  _data?: { uncompressedSize?: number };
  internalStream?: (type: 'uint8array') => ZipStreamHelper;
}

export async function openOoxmlArchive(data: ArrayBuffer | Uint8Array): Promise<OoxmlArchive> {
  if (data.byteLength > MAX_OFFICE_FILE_BYTES) {
    throw new Error('文件超过 30 MB 预览上限，请使用「系统打开」或「下载」查看。');
  }
  const zip = await JSZip.loadAsync(data);
  const entryNames = Object.keys(zip.files);
  if (entryNames.length > MAX_ZIP_ENTRIES) {
    throw new Error(`压缩包条目数超过安全上限（${MAX_ZIP_ENTRIES}），已拒绝解析。`);
  }
  return { zip, totalBytesRead: 0 };
}

/**
 * 流式解压单个 Zip 条目并实时计字节：
 * - 先根据头部 uncompressedSize 快速预拒；
 * - 解压流中每块累计校验，超出单条目或总解压上限时立即 pause() 中止，防 Zip 炸弹 OOM。
 */
async function readBoundedStream(
  entry: ZipEntryWithMeta,
  partPath: string,
  archive: OoxmlArchive,
  collect: boolean,
): Promise<Uint8Array> {
  const declared = entry._data?.uncompressedSize;
  if (typeof declared === 'number' && declared > MAX_ENTRY_UNCOMPRESSED_BYTES) {
    throw new Error(`内部条目 ${partPath} 声明体积超出安全上限，已中止预览。`);
  }
  if (typeof declared === 'number' && archive.totalBytesRead + declared > MAX_TOTAL_UNCOMPRESSED_BYTES) {
    throw new Error('文档解压总体积超过安全上限，已中止预览。');
  }

  if (typeof entry.internalStream !== 'function') {
    const bytes = await entry.async('uint8array');
    archive.totalBytesRead += bytes.byteLength;
    if (bytes.byteLength > MAX_ENTRY_UNCOMPRESSED_BYTES || archive.totalBytesRead > MAX_TOTAL_UNCOMPRESSED_BYTES) {
      throw new Error(`内部条目 ${partPath} 解压体积超出安全上限，已中止预览。`);
    }
    return collect ? bytes : new Uint8Array(0);
  }

  return new Promise<Uint8Array>((resolve, reject) => {
    const stream = entry.internalStream!('uint8array');
    const chunks: Uint8Array[] = [];
    let entryBytes = 0;
    let settled = false;

    const fail = (err: Error) => {
      if (settled) return;
      settled = true;
      stream.pause();
      reject(err);
    };

    stream
      .on('data', (chunk: Uint8Array) => {
        if (settled) return;
        entryBytes += chunk.byteLength;
        archive.totalBytesRead += chunk.byteLength;
        if (entryBytes > MAX_ENTRY_UNCOMPRESSED_BYTES) {
          fail(new Error(`内部条目 ${partPath} 解压体积超出安全上限，已中止预览。`));
          return;
        }
        if (archive.totalBytesRead > MAX_TOTAL_UNCOMPRESSED_BYTES) {
          fail(new Error('文档解压总体积超过安全上限，已中止预览。'));
          return;
        }
        if (collect) chunks.push(chunk);
      })
      .on('error', (err: unknown) => {
        fail(err instanceof Error ? err : new Error(String(err)));
      })
      .on('end', () => {
        if (settled) return;
        settled = true;
        if (!collect) {
          resolve(new Uint8Array(0));
          return;
        }
        const merged = new Uint8Array(entryBytes);
        let offset = 0;
        for (const c of chunks) {
          merged.set(c, offset);
          offset += c.byteLength;
        }
        resolve(merged);
      })
      .resume();
  });
}

/** 对整份 OOXML 包（包括 .docx）执行流式 Zip 炸弹预检，确保不超条目数与解压总字节上限。 */
export async function validateOoxmlZipArchive(data: ArrayBuffer | Uint8Array): Promise<void> {
  const archive = await openOoxmlArchive(data);
  for (const [name, rawEntry] of Object.entries(archive.zip.files)) {
    if (rawEntry.dir) continue;
    await readBoundedStream(rawEntry as ZipEntryWithMeta, name, archive, false);
  }
}

export function normalizeZipPath(rawPath: string): string {
  const cleaned = rawPath.replace(/\\/g, '/').replace(/^\/+/, '');
  const parts: string[] = [];
  for (const seg of cleaned.split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') {
      parts.pop();
    } else {
      parts.push(seg);
    }
  }
  return parts.join('/');
}

export function resolveRelTarget(basePartPath: string, target: string): string {
  if (!target) return '';
  if (target.startsWith('/')) return normalizeZipPath(target.slice(1));
  const normalizedBase = normalizeZipPath(basePartPath);
  const slash = normalizedBase.lastIndexOf('/');
  const dir = slash >= 0 ? normalizedBase.slice(0, slash + 1) : '';
  return normalizeZipPath(dir + target);
}

export function relsPathFor(partPath: string): string {
  const normalized = normalizeZipPath(partPath);
  const slash = normalized.lastIndexOf('/');
  if (slash < 0) return `_rels/${normalized}.rels`;
  return `${normalized.slice(0, slash + 1)}_rels/${normalized.slice(slash + 1)}.rels`;
}

function findEntry(archive: OoxmlArchive, partPath: string): ZipEntryWithMeta | null {
  const normalized = normalizeZipPath(partPath);
  const direct = archive.zip.file(normalized);
  if (direct) return direct as ZipEntryWithMeta;
  const lower = normalized.toLowerCase();
  for (const [name, entry] of Object.entries(archive.zip.files)) {
    if (!entry.dir && name.toLowerCase() === lower) return entry as ZipEntryWithMeta;
  }
  return null;
}

export async function readEntryBytes(archive: OoxmlArchive, partPath: string): Promise<Uint8Array | null> {
  const entry = findEntry(archive, partPath);
  if (!entry) return null;
  return readBoundedStream(entry, partPath, archive, true);
}

export async function readEntryText(archive: OoxmlArchive, partPath: string): Promise<string | null> {
  const bytes = await readEntryBytes(archive, partPath);
  if (!bytes) return null;
  return new TextDecoder('utf-8').decode(bytes);
}

export async function readEntryXml(archive: OoxmlArchive, partPath: string): Promise<XmlNode | null> {
  const text = await readEntryText(archive, partPath);
  return text ? parseXml(text) : null;
}

export async function readRelationships(
  archive: OoxmlArchive,
  partPath: string,
): Promise<Map<string, OoxmlRelationship>> {
  const map = new Map<string, OoxmlRelationship>();
  const root = await readEntryXml(archive, relsPathFor(partPath));
  if (!root) return map;
  for (const rel of children(root, 'Relationship')) {
    const id = attr(rel, 'Id');
    const target = attr(rel, 'Target') ?? '';
    if (!id) continue;
    const mode = (attr(rel, 'TargetMode') ?? '').toLowerCase();
    const external = mode === 'external' || /^https?:\/\//i.test(target);
    map.set(id, {
      id,
      type: attr(rel, 'Type') ?? '',
      target: external ? target : resolveRelTarget(partPath, target),
      external,
    });
  }
  return map;
}

function bytesToBase64(bytes: Uint8Array): string {
  if (typeof Buffer !== 'undefined') {
    return Buffer.from(bytes).toString('base64');
  }
  let binary = '';
  const chunkSize = 0x8000;
  for (let i = 0; i < bytes.length; i += chunkSize) {
    const slice = bytes.subarray(i, Math.min(i + chunkSize, bytes.length));
    binary += String.fromCharCode(...slice);
  }
  return btoa(binary);
}

export async function readMediaDataUrl(archive: OoxmlArchive, mediaPath: string): Promise<string | null> {
  const ext = mediaPath.split('.').pop()?.toLowerCase() ?? '';
  const mime = IMAGE_MIME_BY_EXT[ext];
  if (!mime) return null;
  const bytes = await readEntryBytes(archive, mediaPath);
  if (!bytes || bytes.byteLength === 0) return null;
  if (mime === 'image/svg+xml') {
    const clean = sanitizeEmbeddedSvg(new TextDecoder('utf-8').decode(bytes));
    if (!clean) return null;
    return `data:${mime};base64,${bytesToBase64(new TextEncoder().encode(clean))}`;
  }
  return `data:${mime};base64,${bytesToBase64(bytes)}`;
}
