import type { ChangeFile, ChangeReport } from '../types/core.js';
/**
 * 变更面板的纯逻辑：多轮运行报告的合并、文件排序、git 状态归类。
 *
 * <p>这些函数原来内联在 app.js 里，和 DOM 混在一起没法单测；
 * 抽出来之后可以直接用 node:test 覆盖「自动继续换了 run」「同一文件被两轮都改」这类边界。
 */

import { normalizePath } from './diff.js';

export interface ChangeFileCounts {
  tracked: number;
  untracked: number;
  total: number;
  /** 主徽标统一口径：有已跟踪改动时取 tracked，仅剩未跟踪文件时取 untracked。 */
  display: number;
}

/**
 * 统一统计变更文件数量：顶栏「审阅 N」、检查器「变更 N」、面板标题、底栏摘要与 store 共用同一口径。
 */
export function countChangeFiles(
  report: Pick<ChangeReport, 'files'> | readonly (ChangeFile | null | undefined)[] | null | undefined
): ChangeFileCounts {
  const raw = Array.isArray(report)
    ? report
    : (report && 'files' in report ? report.files : null);
  if (!Array.isArray(raw) || raw.length === 0) {
    return { tracked: 0, untracked: 0, total: 0, display: 0 };
  }
  let tracked = 0;
  let untracked = 0;
  for (const file of raw) {
    if (!file) continue;
    if (file.status === '??') untracked += 1;
    else tracked += 1;
  }
  return {
    tracked,
    untracked,
    total: tracked + untracked,
    display: tracked > 0 ? tracked : untracked
  };
}

/**
 * 合计增删行。
 *
 * <p>后端算不出逐行差异时（文件太大、二进制、副本对不上）会给 {@code countsKnown: false}，
 * 那一条的 0 不代表「没改」；只要有一条算不出来，合计就是未知，界面据此显示「—」而不是 +0 -0。
 * 旧记录没有这个字段，仍按可信处理。
 *
 * @param {Array<{path: string, added?: number, removed?: number, countsKnown?: boolean}>} files
 */
export function sumChangeLines(files: readonly (ChangeFile | null | undefined)[] | null | undefined) {
  let added = 0;
  let removed = 0;
  let known = true;
  let note: string | null = null;
  for (const file of files || []) {
    if (!file) continue;
    if (file.countsKnown === false) {
      known = false;
      note ??= file.note || null;
      continue;
    }
    added += Number(file.added || 0);
    removed += Number(file.removed || 0);
  }
  return { added, removed, known, note };
}

/**
 * 把同一轮里多个 run 的改动报告合并成一份。
 *
 * <p>自动继续会换 runId，用户在界面上看到的应该是「这一轮总共改了什么」，
 * 同一个文件以后出现的报告为准（后面的 run 基于前一次的结果）。
 *
 * @param {Array<{gitRepository?: boolean, truncated?: boolean, files?: Array<{path: string, added?: number, removed?: number}>}>} reports
 */
export function mergeRunReports(reports: readonly ChangeReport[] | null | undefined) {
  const files = new Map<string, ChangeFile>();
  let gitRepository = false;
  let truncated = false;
  for (const report of reports || []) {
    gitRepository = gitRepository || report.gitRepository === true;
    truncated = truncated || report.truncated === true;
    for (const file of report.files || []) {
      files.set(normalizePath(file.path), file);
    }
  }
  const list = [...files.values()];
  const { added, removed, known } = sumChangeLines(list);
  return {
    gitRepository,
    truncated,
    files: list,
    added,
    removed,
    known
  };
}

/**
 * 本次运行改过的文件排前面，其余按路径排序。
 *
 * @param {Array<{path: string}>} files
 * @param {string[]} runOrderPaths 本轮改过的路径，按出现顺序
 */
export function sortChangeFiles<T extends { path: string }>(files: readonly T[] | null | undefined, runOrderPaths: readonly string[] = []): T[] {
  const runOrder = new Map((runOrderPaths || []).map((path, index) => [normalizePath(path), index]));
  return (files || []).slice().sort((a, b) => {
    const left = runOrder.has(normalizePath(a.path)) ? runOrder.get(normalizePath(a.path))! : Number.MAX_SAFE_INTEGER;
    const right = runOrder.has(normalizePath(b.path)) ? runOrder.get(normalizePath(b.path))! : Number.MAX_SAFE_INTEGER;
    if (left !== right) {
      return left - right;
    }
    return String(a.path).localeCompare(String(b.path));
  });
}

/**
 * 回合结束卡片的编辑摘要：总数、增删行、默认露出的文件与需要折叠的其余文件。
 *
 * <p>界面照着 Codex 的做法：默认只露三条，其余收在「展开其余 N 个文件」里。
 * 摘要行必须同时给「几个文件」和「+x −y」，否则用户只能点开才知道改了多少。
 *
 * @param {Array<{path: string, added?: number, removed?: number}>} files
 * @param {number} limit 默认展示的文件数
 */
export function editSummary(files: readonly (ChangeFile | null | undefined)[] | ChangeFile | null | undefined, limit = 3) {
  // 容错：调用方偶尔会把单个文件记录传进来（曾导致整页 TypeError 白屏），
  // 这里统一成数组，宁可摘要不准也不要炸掉整个界面
  const input = Array.isArray(files) ? files : (files ? [files] : []);
  const list = input.filter((file): file is ChangeFile => Boolean(file)).map((file) => ({ ...file, path: normalizePath(file.path) }));
  const size = Number.isFinite(limit) && limit >= 0 ? Math.floor(limit) : 3;
  const { added, removed, known } = sumChangeLines(list);
  return {
    total: list.length,
    added,
    removed,
    known,
    visible: list.slice(0, size),
    hidden: list.slice(size),
    label: list.length ? `已编辑 ${list.length} 个文件` : '本轮没有改动文件'
  };
}

/** 单个文件的悬停说明：状态 + 增删行（别把摘要对象塞进 title，那会渲染成 [object Object]）。 */
export function changeFileTitle(file: ChangeFile | null | undefined) {
  const status = file?.status || 'M';
  if (file?.countsKnown === false) {
    return `${status} · ${file.note || '行数未知'}`;
  }
  return `${status} · +${Number(file?.added || 0)} -${Number(file?.removed || 0)}`;
}

/** 路径拆成「目录 + 文件名」，界面上目录用弱化色，长路径省略时仍能看到文件名。 */
export function splitPath(path: unknown) {
  const normalized = normalizePath(path);
  const index = normalized.lastIndexOf('/');
  return index < 0
    ? { dir: '', name: normalized }
    : { dir: normalized.slice(0, index + 1), name: normalized.slice(index + 1) };
}

/** git 的两字母状态码归类：未跟踪/新增算 added，删除算 deleted，其余都算 modified。 */
export function statusKind(status: unknown) {
  if (status === '??' || status === 'A') {
    return 'added';
  }
  if (status === 'D') {
    return 'deleted';
  }
  return 'modified';
}
