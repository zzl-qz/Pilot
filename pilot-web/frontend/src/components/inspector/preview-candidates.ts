import { statusKind } from '../../lib/changes.js';
import { rankFileMatches } from '../../lib/mention.js';
import { extractFileMeta } from '../../lib/tool-meta.js';
import type { ChangeFile } from '../../types/core.js';
import type * as S from '../../types/generated/server.generated.js';
import type { ResultRow, ThreadRow, TurnRow } from '../../types/thread.js';
import {
  collectTurnArtifacts,
  formatArtifactBytes,
  normalizeArtifactPath,
  resolveArtifactKindLabel
} from '../thread/InlineArtifactCard.js';

export type PreviewCandidateGroup = 'product' | 'deliverable' | 'changed' | 'recent';

export interface PreviewCandidate {
  path: string;
  name: string;
  dir: string;
  locationLabel: string;
  subtitle: string;
  badge: string;
  bytes?: number;
  group: PreviewCandidateGroup;
  groupLabel: string;
}

const READ_TOOL_NAMES = new Set(['read_file', 'view_file', 'read_attachment', 'edit_file', 'write_file', 'create_file', 'apply_patch']);
const NOISE_DIR_RE = /(?:^|\/)(?:\.git|\.mvn|\.pilot|\.pilot-eval|\.pilot-maintenance|\.pilot-tmp|node_modules|target|dist|build|__pycache__|\.venv|venv|\.cache)(?:\/|$)/i;
const NOISE_FILE_RE = /(?:^|\/)(?:\.[^/]+|[^/]+\.(?:lock|archive|class|jar|war|zip|tar|gz|tgz|exe|dll|so|dylib|bin|tmp|bak|log|ds_store))$/i;

/** 过滤工作区内部运行时/缓存/锁文件，避免污染「候选与近期文件」列表。 */
export function isWorkspacePreviewNoise(rawPath: string): boolean {
  const clean = normalizeArtifactPath(rawPath);
  if (!clean) return true;
  if (NOISE_DIR_RE.test(clean) || NOISE_FILE_RE.test(clean)) return true;
  const base = clean.split('/').pop() || '';
  if (!base.includes('.') && /^(?:lock|node|npm|npx|python|java)$/i.test(base)) return true;
  return false;
}

function previewFallbackScore(path: string): number {
  const lower = path.toLowerCase();
  const depth = lower.split('/').length;
  if (/^(?:readme|agents)\.md$/.test(lower)) return 0;
  if (/^(?:package\.json|pom\.xml|cargo\.toml|pyproject\.toml|go\.mod)$/.test(lower)) return 1;
  if (depth === 1 && /\.(?:md|mdx|txt|json|ya?ml|toml|html?)$/i.test(lower)) return 2;
  return 10 + depth;
}

function cleanDir(rawDir: string): string {
  return rawDir.replace(/\\/g, '/').replace(/^\.\//, '').replace(/\/+$/, '').trim();
}

export function formatCandidateLocation(rawPath: string): { dir: string; name: string; locationLabel: string } {
  const clean = normalizeArtifactPath(rawPath);
  if (!clean) return { dir: '', name: '', locationLabel: '根目录' };
  const slash = clean.lastIndexOf('/');
  const dir = slash >= 0 ? cleanDir(clean.slice(0, slash)) : '';
  const name = slash >= 0 ? clean.slice(slash + 1) : clean;
  const locationLabel = !dir || dir === '.' ? '根目录' : dir;
  return { dir, name, locationLabel };
}

export function formatCandidateSubtitle(options: {
  path: string;
  badge?: string;
  bytes?: number;
  fallbackTag?: string;
}): string {
  const { locationLabel } = formatCandidateLocation(options.path);
  const bytesText = formatArtifactBytes(options.bytes);
  const tag = options.badge || options.fallbackTag || '';
  return [locationLabel, tag, bytesText].filter(Boolean).join(' · ');
}

function extractRecentToolPaths(turnRows: readonly ThreadRow[]): string[] {
  const paths: string[] = [];
  for (let i = turnRows.length - 1; i >= 0; i -= 1) {
    const row = turnRows[i];
    if (row.type !== 'turn') continue;
    const tools = (row as TurnRow).tools || [];
    for (let j = tools.length - 1; j >= 0; j -= 1) {
      const tool = tools[j];
      if (!tool || !READ_TOOL_NAMES.has(String(tool.name || '').toLowerCase())) continue;
      const args = String(tool.args || '').trim();
      let found = '';
      if (args.startsWith('{')) {
        try {
          const parsed = JSON.parse(args) as Record<string, unknown>;
          for (const key of ['path', 'filePath', 'targetPath', 'file']) {
            if (typeof parsed[key] === 'string' && parsed[key].trim()) {
              found = normalizeArtifactPath(parsed[key]);
              break;
            }
          }
        } catch {
          // 忽略非 JSON 参数
        }
      }
      if (!found) {
        const kv = args.match(/(?:^|[\s,{])(?:path|filePath|targetPath|file)\s*[:=]\s*["']?([^"'\s,}]+)/);
        if (kv?.[1]) found = normalizeArtifactPath(kv[1]);
      }
      if (found) paths.push(found);
    }
  }
  return paths;
}

export function collectPreviewCandidates(options: {
  products?: readonly S.WorkProductServiceProduct[] | null;
  turnRows?: readonly ThreadRow[] | null;
  changedFiles?: readonly ChangeFile[] | null;
  workspaceFiles?: readonly string[] | null;
}): PreviewCandidate[] {
  const products = Array.isArray(options.products) ? options.products : [];
  const turnRows = Array.isArray(options.turnRows) ? options.turnRows : [];
  const changedFiles = Array.isArray(options.changedFiles) ? options.changedFiles : [];
  const workspaceFiles = Array.isArray(options.workspaceFiles) ? options.workspaceFiles : [];

  const result: PreviewCandidate[] = [];
  const seen = new Set<string>();
  const add = (
    rawPath: string,
    group: PreviewCandidateGroup,
    groupLabel: string,
    meta?: { badge?: string; bytes?: number; mediaType?: string; fallbackTag?: string }
  ) => {
    const clean = normalizeArtifactPath(rawPath);
    if (!clean) return;
    const key = clean.toLowerCase();
    if (seen.has(key)) return;
    seen.add(key);
    const { dir, name, locationLabel } = formatCandidateLocation(clean);
    const badge = meta?.badge || resolveArtifactKindLabel(clean, name, meta?.mediaType);
    result.push({
      path: clean,
      name,
      dir,
      locationLabel,
      subtitle: formatCandidateSubtitle({
        path: clean,
        badge: meta?.fallbackTag ? undefined : badge,
        bytes: meta?.bytes,
        fallbackTag: meta?.fallbackTag || badge
      }),
      badge,
      bytes: meta?.bytes,
      group,
      groupLabel
    });
  };

  // 1. 本会话最新成果（按创建时间倒序）
  const sortedProducts = [...products].sort((a, b) => Date.parse(b.createdAt || '') - Date.parse(a.createdAt || ''));
  for (const product of sortedProducts) {
    const rawPath = product.sourcePath || product.filename;
    if (!rawPath) continue;
    add(rawPath, 'product', '本轮成果', {
      bytes: product.bytes,
      mediaType: product.mediaType
    });
  }

  // 2. 本轮新建 / 编辑的富交付成果
  const allTurnTools = turnRows
    .filter((r): r is TurnRow => r.type === 'turn')
    .flatMap((r) => r.tools || []);
  const allResultFiles = turnRows
    .filter((r): r is ResultRow => r.type === 'result')
    .flatMap((r) => r.changedFiles || []);
  const turnArtifacts = collectTurnArtifacts({
    tools: allTurnTools,
    changedFiles: [...allResultFiles, ...changedFiles],
    products: sortedProducts
  });
  for (const art of turnArtifacts) {
    if (!art.path) continue;
    add(art.path, 'deliverable', '本轮交付', {
      badge: art.kindLabel,
      bytes: art.bytes,
      mediaType: art.mediaType
    });
  }

  // 3. 工作区当前未删除的改动文件
  for (const file of changedFiles) {
    if (!file?.path || statusKind(file.status) === 'deleted') continue;
    add(file.path, 'changed', '工作区改动');
  }

  // 4. 最近读取或编辑的工作区文件（过滤内部运行时日志与临时目录噪音）
  for (const toolPath of extractRecentToolPaths(turnRows)) {
    if (isWorkspacePreviewNoise(toolPath)) continue;
    const meta = extractFileMeta(toolPath);
    add(toolPath, 'recent', '最近读取', { fallbackTag: meta.fileName ? '最近读取' : undefined });
  }

  // 5. 若依然较少，补入顶层可读工作区文件供空态选读（过滤内部运行时与缓存噪音）
  if (result.length < 8 && workspaceFiles.length > 0) {
    const cleanFiles = workspaceFiles
      .map((file) => normalizeArtifactPath(file))
      .filter((file) => Boolean(file) && !isWorkspacePreviewNoise(file))
      .sort((a, b) => previewFallbackScore(a) - previewFallbackScore(b) || a.localeCompare(b));
    for (const file of cleanFiles) {
      if (result.length >= 12) break;
      add(file, 'recent', '工作区文件', { fallbackTag: '工作区文件' });
    }
  }

  return result;
}

export function pickAutoPreviewTarget(candidates: readonly PreviewCandidate[]): string | null {
  for (const targetGroup of ['product', 'deliverable', 'changed'] as const) {
    const found = candidates.find((c) => c.group === targetGroup);
    if (found) return found.path;
  }
  return null;
}

export function filterPreviewSwitcherItems(options: {
  candidates: readonly PreviewCandidate[];
  workspaceFiles?: readonly string[] | null;
  query: string;
  limit?: number;
}): PreviewCandidate[] {
  const query = options.query.trim();
  const limit = options.limit ?? 30;
  const workspaceFiles = Array.isArray(options.workspaceFiles) ? options.workspaceFiles : [];
  if (!query) return options.candidates.slice(0, limit);

  const byPath = new Map<string, PreviewCandidate>();
  for (const c of options.candidates) {
    byPath.set(c.path.toLowerCase(), c);
  }
  const allPaths = Array.from(new Set([
    ...options.candidates.map((c) => c.path),
    ...workspaceFiles.map((f) => normalizeArtifactPath(f)).filter(Boolean)
  ]));
  const matched = rankFileMatches(allPaths, query, limit);
  return matched.map((path) => {
    const existing = byPath.get(path.toLowerCase());
    if (existing) return existing;
    const { dir, name, locationLabel } = formatCandidateLocation(path);
    const badge = resolveArtifactKindLabel(path, name);
    return {
      path,
      name,
      dir,
      locationLabel,
      subtitle: formatCandidateSubtitle({ path, badge }),
      badge,
      group: 'recent',
      groupLabel: '工作区文件'
    };
  });
}
