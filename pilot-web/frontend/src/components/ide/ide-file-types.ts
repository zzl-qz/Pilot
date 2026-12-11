import type { UniversalPreviewKind } from '../../types/api.js';

export type IdeFileViewMode = 'code' | 'split' | 'preview';

export type IdeEditorCategory =
  | 'code'
  | 'markdown'
  | 'svg'
  | 'html'
  | 'tabular'
  | 'notebook'
  | 'json'
  | 'mermaid'
  | 'image'
  | 'pdf'
  | 'audio'
  | 'video'
  | 'office'
  | 'archive'
  | 'sqlite'
  | 'font'
  | 'binary';

export interface IdeFileDescriptor {
  category: IdeEditorCategory;
  kind: UniversalPreviewKind;
  ext: string;
  typeLabel: string;
  editable: boolean;
  hasPreview: boolean;
  supportsSplit: boolean;
  supportsDiff: boolean;
  defaultViewMode: IdeFileViewMode;
  previewLabel: string;
}

export interface HexDumpLine {
  offset: string;
  hexLeft: string;
  hexRight: string;
  ascii: string;
}

export interface BinaryMagicInfo {
  format: string;
  detail: string;
}

export interface SvgMetaInfo {
  width?: string;
  height?: string;
  viewBox?: string;
}

const IMAGE_EXTS = new Set(['png', 'apng', 'jpg', 'jpeg', 'jfif', 'gif', 'webp', 'bmp', 'ico', 'cur', 'avif', 'tif', 'tiff']);
const AUDIO_EXTS = new Set(['mp3', 'wav', 'ogg', 'opus', 'weba', 'm4a', 'flac', 'aac', 'wma', 'aiff', 'aif']);
const VIDEO_EXTS = new Set(['mp4', 'm4v', 'webm', 'mov', 'ogv', 'mkv', 'avi']);
const FONT_EXTS = new Set(['woff2', 'woff', 'ttf', 'otf']);
const OFFICE_EXTS = new Set(['docx', 'xlsx', 'xls', 'pptx']);
const ARCHIVE_EXTS = new Set(['zip', 'jar', 'war', 'ear', 'epub', 'apk', 'aar', 'whl', 'vsix', 'crx', 'nupkg', 'xpi']);
const SQLITE_EXTS = new Set(['sqlite', 'sqlite3', 'db']);
const MARKDOWN_EXTS = new Set(['md', 'markdown', 'mdx']);
const HTML_EXTS = new Set(['html', 'htm', 'xhtml']);
const TABULAR_EXTS = new Set(['csv', 'tsv']);
const JSON_EXTS = new Set(['json', 'jsonc', 'jsonl', 'ndjson', 'geojson']);
const MERMAID_EXTS = new Set(['mmd', 'mermaid']);

const TEXT_TYPE_LABELS: Record<string, string> = {
  md: 'Markdown',
  markdown: 'Markdown',
  mdx: 'MDX',
  svg: 'SVG 矢量图',
  html: 'HTML',
  htm: 'HTML',
  xhtml: 'XHTML',
  csv: 'CSV 表格',
  tsv: 'TSV 表格',
  ipynb: 'Jupyter Notebook',
  json: 'JSON',
  jsonc: 'JSONC',
  jsonl: 'JSON Lines',
  ndjson: 'NDJSON',
  geojson: 'GeoJSON',
  mmd: 'Mermaid 图表',
  mermaid: 'Mermaid 图表',
  ts: 'TypeScript',
  tsx: 'TSX',
  mts: 'TypeScript',
  cts: 'TypeScript',
  js: 'JavaScript',
  jsx: 'JSX',
  mjs: 'ES Module',
  cjs: 'CommonJS',
  java: 'Java',
  kt: 'Kotlin',
  kts: 'Kotlin Script',
  py: 'Python',
  pyi: 'Python Stub',
  go: 'Go',
  rs: 'Rust',
  cpp: 'C++',
  c: 'C',
  h: 'C/C++ Header',
  hpp: 'C++ Header',
  cs: 'C#',
  swift: 'Swift',
  dart: 'Dart',
  rb: 'Ruby',
  php: 'PHP',
  scala: 'Scala',
  groovy: 'Groovy',
  gradle: 'Gradle',
  sql: 'SQL',
  yml: 'YAML',
  yaml: 'YAML',
  toml: 'TOML',
  xml: 'XML',
  css: 'CSS',
  scss: 'SCSS',
  less: 'Less',
  sh: 'Shell',
  bash: 'Bash',
  zsh: 'Zsh',
  ps1: 'PowerShell',
  bat: 'Batch',
  cmd: 'Batch',
  proto: 'Protobuf',
  graphql: 'GraphQL',
  gql: 'GraphQL',
  prisma: 'Prisma',
  tf: 'Terraform',
  hcl: 'HCL',
  diff: 'Diff / Patch',
  patch: 'Patch',
  log: '日志文件',
  txt: '纯文本',
  properties: 'Properties',
  ini: 'INI 配置',
  env: '环境变量'
};

export function extractFileExtension(path: string): string {
  const base = String(path || '').trim().split(/[\\/]/).pop() || '';
  const dot = base.lastIndexOf('.');
  return dot > 0 && dot < base.length - 1 ? base.slice(dot + 1).toLowerCase() : '';
}

function makeNonTextDescriptor(
  category: IdeEditorCategory,
  kind: UniversalPreviewKind,
  ext: string,
  typeLabel: string,
  previewLabel = '预览'
): IdeFileDescriptor {
  return {
    category,
    kind,
    ext,
    typeLabel,
    editable: false,
    hasPreview: true,
    supportsSplit: false,
    supportsDiff: false,
    defaultViewMode: 'preview',
    previewLabel
  };
}

/** 统一文件类型注册表：根据路径与服务端元数据确定编辑器视图能力、默认视角与状态栏标签。 */
export function describeIdeFile(
  path: string,
  meta?: { kind?: UniversalPreviewKind; mimeType?: string; binary?: boolean; truncated?: boolean }
): IdeFileDescriptor {
  const ext = extractFileExtension(path);
  const kindHint = meta?.kind;
  const mime = String(meta?.mimeType || '').toLowerCase();

  if (kindHint === 'image' || IMAGE_EXTS.has(ext) || (mime.startsWith('image/') && mime !== 'image/svg+xml')) {
    return makeNonTextDescriptor('image', 'image', ext, `${ext ? ext.toUpperCase() : '图片'} 图像`);
  }
  if (kindHint === 'pdf' || ext === 'pdf' || mime === 'application/pdf') {
    return makeNonTextDescriptor('pdf', 'pdf', ext || 'pdf', 'PDF 文档');
  }
  if (kindHint === 'audio' || AUDIO_EXTS.has(ext) || mime.startsWith('audio/')) {
    return makeNonTextDescriptor('audio', 'audio', ext, `${ext ? ext.toUpperCase() : '音频'} 音频`);
  }
  if (kindHint === 'video' || VIDEO_EXTS.has(ext) || mime.startsWith('video/')) {
    return makeNonTextDescriptor('video', 'video', ext, `${ext ? ext.toUpperCase() : '视频'} 视频`);
  }
  if (kindHint === 'font' || FONT_EXTS.has(ext) || mime.startsWith('font/')) {
    return makeNonTextDescriptor('font', 'font', ext, `${ext ? ext.toUpperCase() : '字体'} 字体`);
  }
  if (kindHint === 'sqlite') {
    return makeNonTextDescriptor('sqlite', 'sqlite', ext || 'sqlite', 'SQLite 数据库', '数据表');
  }
  if (kindHint === 'docx' || kindHint === 'xlsx' || kindHint === 'pptx' || OFFICE_EXTS.has(ext)) {
    const label = ext === 'docx' || kindHint === 'docx' ? 'Word 文档' : ext === 'pptx' || kindHint === 'pptx' ? '演示文稿' : 'Excel 表格';
    const resolvedKind: UniversalPreviewKind = kindHint === 'docx' || kindHint === 'xlsx' || kindHint === 'pptx' ? kindHint : (ext === 'docx' ? 'docx' : ext === 'pptx' ? 'pptx' : 'xlsx');
    return makeNonTextDescriptor('office', resolvedKind, ext, label);
  }
  if (kindHint === 'archive' || ARCHIVE_EXTS.has(ext)) {
    return makeNonTextDescriptor('archive', 'archive', ext || 'zip', `${ext ? ext.toUpperCase() : 'ZIP'} 压缩包`, '内容清单');
  }
  if (kindHint === 'binary' || meta?.binary) {
    return makeNonTextDescriptor('binary', 'binary', ext, ext ? `${ext.toUpperCase()} 二进制` : '二进制文件', '十六进制');
  }
  if (SQLITE_EXTS.has(ext) && kindHint !== 'text') {
    return makeNonTextDescriptor('binary', 'binary', ext, `${ext.toUpperCase()} 二进制`, '十六进制');
  }

  if (ext === 'svg' || mime === 'image/svg+xml') {
    return {
      category: 'svg', kind: 'text', ext: 'svg', typeLabel: 'SVG 矢量图',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'split', previewLabel: '预览'
    };
  }
  if (MARKDOWN_EXTS.has(ext) || mime === 'text/markdown') {
    return {
      category: 'markdown', kind: 'text', ext: ext || 'md', typeLabel: TEXT_TYPE_LABELS[ext] || 'Markdown',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'split', previewLabel: '预览'
    };
  }
  if (HTML_EXTS.has(ext) || mime === 'text/html') {
    return {
      category: 'html', kind: 'text', ext: ext || 'html', typeLabel: TEXT_TYPE_LABELS[ext] || 'HTML',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'code', previewLabel: '预览'
    };
  }
  if (TABULAR_EXTS.has(ext)) {
    return {
      category: 'tabular', kind: 'text', ext, typeLabel: TEXT_TYPE_LABELS[ext] || '表格数据',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'preview', previewLabel: '表格'
    };
  }
  if (ext === 'ipynb') {
    return {
      category: 'notebook', kind: 'text', ext, typeLabel: 'Jupyter Notebook',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'preview', previewLabel: 'Notebook'
    };
  }
  if (MERMAID_EXTS.has(ext)) {
    return {
      category: 'mermaid', kind: 'text', ext, typeLabel: 'Mermaid 图表',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'split', previewLabel: '图表'
    };
  }
  if (JSON_EXTS.has(ext)) {
    return {
      category: 'json', kind: 'text', ext, typeLabel: TEXT_TYPE_LABELS[ext] || 'JSON',
      editable: !meta?.truncated, hasPreview: true, supportsSplit: !meta?.truncated, supportsDiff: !meta?.truncated,
      defaultViewMode: 'code', previewLabel: '结构树'
    };
  }

  const base = String(path || '').trim().split(/[\\/]/).pop()?.toLowerCase() || '';
  const fallbackLabel = base.startsWith('dockerfile') ? 'Dockerfile'
    : base === 'makefile' ? 'Makefile'
    : base.startsWith('.env') ? '环境变量'
    : TEXT_TYPE_LABELS[ext] || (ext ? ext.toUpperCase() : '纯文本');

  return {
    category: 'code', kind: 'text', ext, typeLabel: fallbackLabel,
    editable: !meta?.truncated, hasPreview: false, supportsSplit: false, supportsDiff: !meta?.truncated,
    defaultViewMode: 'code', previewLabel: '预览'
  };
}

function matchBytes(bytes: Uint8Array, sig: number[], offset = 0): boolean {
  if (bytes.length < offset + sig.length) return false;
  for (let i = 0; i < sig.length; i += 1) if (bytes[offset + i] !== sig[i]) return false;
  return true;
}

function matchAscii(bytes: Uint8Array, text: string, offset = 0): boolean {
  if (bytes.length < offset + text.length) return false;
  for (let i = 0; i < text.length; i += 1) if (bytes[offset + i] !== text.charCodeAt(i)) return false;
  return true;
}

/** 识别常见二进制文件魔数头。 */
export function detectBinaryMagic(bytes: Uint8Array): BinaryMagicInfo {
  if (!bytes || bytes.length === 0) return { format: '空文件', detail: '0 字节' };
  if (matchAscii(bytes, 'SQLite format 3\0')) return { format: 'SQLite 3 数据库', detail: '魔数 SQLite format 3' };
  if (matchBytes(bytes, [0x7f, 0x45, 0x4c, 0x46])) return { format: 'ELF 可执行/共享库', detail: 'Linux / Unix ELF 二进制' };
  if (matchBytes(bytes, [0x4d, 0x5a])) return { format: 'PE / MZ 可执行文件', detail: 'Windows EXE / DLL' };
  if (matchBytes(bytes, [0xcf, 0xfa, 0xed, 0xfe]) || matchBytes(bytes, [0xfe, 0xed, 0xfa, 0xcf]) || matchBytes(bytes, [0xca, 0xfe, 0xba, 0xbe])) {
    const isMachO = bytes[0] !== 0xca || bytes[2] !== 0xba;
    if (isMachO) return { format: 'Mach-O 二进制', detail: 'macOS 可执行/动态库' };
    return { format: 'Java Class / Mach-O Fat', detail: '魔数 0xCAFEBABE' };
  }
  if (matchBytes(bytes, [0x00, 0x61, 0x73, 0x6d])) return { format: 'WebAssembly (.wasm)', detail: 'WASM 二进制模块' };
  if (matchBytes(bytes, [0x89, 0x50, 0x4e, 0x47])) return { format: 'PNG 图像', detail: 'Portable Network Graphics' };
  if (matchBytes(bytes, [0xff, 0xd8, 0xff])) return { format: 'JPEG 图像', detail: 'JFIF / EXIF' };
  if (matchAscii(bytes, 'GIF87a') || matchAscii(bytes, 'GIF89a')) return { format: 'GIF 图像', detail: 'Graphics Interchange Format' };
  if (matchAscii(bytes, 'RIFF') && matchAscii(bytes, 'WEBP', 8)) return { format: 'WebP 图像', detail: 'RIFF WEBP' };
  if (matchAscii(bytes, '%PDF-')) return { format: 'PDF 文档', detail: 'Portable Document Format' };
  if (matchBytes(bytes, [0x50, 0x4b, 0x03, 0x04])) return { format: 'ZIP / OOXML / JAR 归档', detail: 'PKZIP 容器 (0x504B0304)' };
  if (matchBytes(bytes, [0x1f, 0x8b])) return { format: 'GZIP 压缩文件', detail: 'RFC 1952 (.gz)' };
  if (matchBytes(bytes, [0x28, 0xb5, 0x2f, 0xfd])) return { format: 'Zstandard 压缩文件', detail: 'Zstd (.zst)' };
  if (matchAscii(bytes, 'BZh')) return { format: 'BZIP2 压缩文件', detail: 'BZip2 (.bz2)' };
  if (matchBytes(bytes, [0xfd, 0x37, 0x7a, 0x58, 0x5a, 0x00])) return { format: 'XZ 压缩文件', detail: 'LZMA2 (.xz)' };
  if (matchBytes(bytes, [0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c])) return { format: '7-Zip 压缩包', detail: '7z 归档' };
  if (matchAscii(bytes, 'Rar!')) return { format: 'RAR 压缩包', detail: 'RAR 归档' };
  if (matchAscii(bytes, 'wOF2')) return { format: 'WOFF2 字体', detail: 'Web Open Font Format 2' };
  if (matchAscii(bytes, 'wOFF')) return { format: 'WOFF 字体', detail: 'Web Open Font Format' };
  if (matchAscii(bytes, 'OTTO')) return { format: 'OpenType 字体', detail: 'CFF OpenType (.otf)' };
  if (matchBytes(bytes, [0x00, 0x01, 0x00, 0x00])) return { format: 'TrueType 字体', detail: 'TTF (.ttf)' };
  if (matchAscii(bytes, 'OggS')) return { format: 'Ogg / Opus 容器', detail: 'Ogg 媒体流' };
  if (matchAscii(bytes, 'fLaC')) return { format: 'FLAC 音频', detail: 'Free Lossless Audio Codec' };
  if (matchAscii(bytes, 'ID3') || (bytes.length >= 2 && bytes[0] === 0xff && (bytes[1] & 0xe0) === 0xe0)) {
    return { format: 'MP3 音频', detail: 'MPEG Audio' };
  }
  if (matchAscii(bytes, 'ftyp', 4)) return { format: 'ISO Base Media (MP4/AVIF/M4A)', detail: 'ISOBMFF 容器' };
  return { format: '通用二进制文件', detail: '未匹配已知文件魔数，可用十六进制视图检视字节内容' };
}

/** 生成经典 16 字节对齐的 Offset / Hex / ASCII 十六进制视图行。 */
export function formatHexDumpLines(bytes: Uint8Array, maxBytes = 4096): HexDumpLine[] {
  const limit = Math.min(bytes.length, maxBytes);
  const lines: HexDumpLine[] = [];
  for (let i = 0; i < limit; i += 16) {
    const left: string[] = [];
    const right: string[] = [];
    let ascii = '';
    for (let j = 0; j < 16; j += 1) {
      if (i + j < limit) {
        const b = bytes[i + j];
        const hex = b.toString(16).padStart(2, '0');
        if (j < 8) left.push(hex);
        else right.push(hex);
        ascii += b >= 0x20 && b <= 0x7e ? String.fromCharCode(b) : '.';
      } else {
        if (j < 8) left.push('  ');
        else right.push('  ');
        ascii += ' ';
      }
    }
    lines.push({
      offset: i.toString(16).padStart(8, '0'),
      hexLeft: left.join(' '),
      hexRight: right.join(' '),
      ascii
    });
  }
  return lines;
}

function stripJsonc(raw: string): string {
  let out = '';
  let inStr = false;
  let escaped = false;
  for (let i = 0; i < raw.length; i += 1) {
    const ch = raw[i];
    const next = raw[i + 1];
    if (inStr) {
      out += ch;
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === '"') inStr = false;
      continue;
    }
    if (ch === '"') { inStr = true; out += ch; continue; }
    if (ch === '/' && next === '/') {
      while (i < raw.length && raw[i] !== '\n') i += 1;
      out += '\n';
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < raw.length && !(raw[i] === '*' && raw[i + 1] === '/')) i += 1;
      i += 1;
      continue;
    }
    out += ch;
  }
  return out.replace(/,\s*([}\]])/g, '$1');
}

/** 统一解析 JSON / JSONC（含注释与尾逗号）及 JSONL / NDJSON 供结构树视图使用。 */
export function parseJsonForTree(
  text: string,
  path: string
): { ok: true; value: unknown } | { ok: false; error: string } {
  const ext = extractFileExtension(path);
  const trimmed = String(text || '').trim();
  if (!trimmed) return { ok: false, error: 'JSON 内容为空' };
  if (ext === 'jsonl' || ext === 'ndjson') {
    const lines = trimmed.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
    const records: unknown[] = [];
    for (let i = 0; i < Math.min(lines.length, 500); i += 1) {
      try {
        records.push(JSON.parse(lines[i]));
      } catch (err) {
        return { ok: false, error: `第 ${i + 1} 行 JSON 解析失败：${err instanceof Error ? err.message : String(err)}` };
      }
    }
    return { ok: true, value: records };
  }
  try {
    return { ok: true, value: JSON.parse(trimmed) };
  } catch (strictErr) {
    if (ext === 'jsonc' || trimmed.includes('//') || trimmed.includes('/*') || /,\s*[}\]]/.test(trimmed)) {
      try {
        return { ok: true, value: JSON.parse(stripJsonc(trimmed)) };
      } catch (relaxedErr) {
        return { ok: false, error: relaxedErr instanceof Error ? relaxedErr.message : String(relaxedErr) };
      }
    }
    return { ok: false, error: strictErr instanceof Error ? strictErr.message : String(strictErr) };
  }
}

/** 确保独立 SVG 源码带有 xmlns="http://www.w3.org/2000/svg"，避免 Blob URL 在 <img> 中拒绝渲染。 */
export function ensureSvgXmlns(source: string): string {
  const raw = String(source || '');
  return raw.replace(/<svg\b([^>]*)>/i, (full, attrs: string) => {
    if (/\bxmlns\s*=/i.test(attrs)) return full;
    return `<svg xmlns="http://www.w3.org/2000/svg"${attrs}>`;
  });
}

export function extractSvgMeta(source: string): SvgMetaInfo {
  const tag = /<svg\b([^>]*)>/i.exec(String(source || ''))?.[1] || '';
  const attr = (name: string) => new RegExp(`\\b${name}\\s*=\\s*["']([^"']+)["']`, 'i').exec(tag)?.[1];
  return {
    width: attr('width'),
    height: attr('height'),
    viewBox: attr('viewBox')
  };
}
