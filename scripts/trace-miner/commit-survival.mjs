// Pilot Trace 修改文件与后续 Git 提交存活率 / 返工率分析器（跨平台纯 git 命令）。
import { spawnSync } from 'node:child_process';
import { createReadStream, existsSync } from 'node:fs';
import { readdir } from 'node:fs/promises';
import { isAbsolute, join, relative, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { canonicalizePath, extractFilePathFromArgs } from './adapters.mjs';
import { redactPath } from './redact.mjs';

const MODIFY_TOOLS = new Set([
  'edit_file',
  'apply_patch',
  'anchored_edit',
  'write_file',
  'move_file',
  'delete_file',
  'create_file',
  'replace_file_content',
  'multi_replace_file_content',
]);
const LANDING_GRACE_MS = 60_000;
const DEFAULT_WINDOW_COMMITS = 10;

function pct(part, whole) {
  if (!whole) return 0;
  return Number(((part * 100) / whole).toFixed(2));
}

function toRepoRelativePosix(rawPath, repoRoot) {
  if (!rawPath) return null;
  const cleaned = String(rawPath).trim().replace(/^["']|["']$/g, '');
  if (!cleaned) return null;
  const normalizedSlashes = cleaned.replace(/\\/g, '/');

  let rel;
  if (isAbsolute(cleaned) || /^[A-Za-z]:\//.test(normalizedSlashes)) {
    const canonicalInput = isAbsolute(cleaned) ? canonicalizePath(cleaned).replace(/\\/g, '/') : normalizedSlashes;
    const absRepo = canonicalizePath(repoRoot).replace(/\\/g, '/').replace(/\/+$/, '');
    if (canonicalInput.toLowerCase().startsWith(`${absRepo.toLowerCase()}/`)) {
      rel = canonicalInput.slice(absRepo.length + 1);
    } else {
      rel = relative(absRepo, canonicalInput).replace(/\\/g, '/');
    }
  } else {
    rel = normalizedSlashes.replace(/^\.\//, '');
  }
  if (!rel || rel.startsWith('..') || rel.startsWith('/')) return null;
  return rel;
}

function runGit(repoPath, args) {
  const result = spawnSync('git', args, {
    cwd: repoPath,
    encoding: 'utf8',
    maxBuffer: 32 * 1024 * 1024,
  });
  if (result.error) {
    return { ok: false, stdout: '', stderr: result.error.message };
  }
  return {
    ok: result.status === 0,
    stdout: result.stdout || '',
    stderr: (result.stderr || '').trim(),
  };
}

function parseGitCommitLog(rawStdout) {
  const commits = [];
  let current = null;
  for (const rawLine of rawStdout.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line) continue;
    if (line.startsWith('COMMIT:')) {
      const parts = line.slice('COMMIT:'.length).split('\t');
      current = {
        sha: parts[0],
        committedAt: parts[1] || '',
        committedMs: parts[1] ? Date.parse(parts[1]) : NaN,
        changes: new Map(),
      };
      commits.push(current);
      continue;
    }
    if (!current) continue;
    const cols = line.split('\t');
    if (cols.length < 2) continue;
    const status = cols[0].charAt(0).toUpperCase();
    if (status === 'R' && cols.length >= 3) {
      current.changes.set(cols[1].replace(/\\/g, '/'), 'R_OLD');
      current.changes.set(cols[2].replace(/\\/g, '/'), 'R_NEW');
    } else {
      current.changes.set(cols[1].replace(/\\/g, '/'), status);
    }
  }
  return commits;
}

async function collectPilotModifiedFiles(tracesDir, repoRoot) {
  const modifiedMap = new Map();
  if (!existsSync(tracesDir)) return { modifiedMap, traceFilesScanned: 0 };

  const entries = (await readdir(tracesDir, { withFileTypes: true }))
    .filter((entry) => entry.isFile() && entry.name.endsWith('.jsonl'))
    .map((entry) => join(tracesDir, entry.name))
    .sort();

  for (const file of entries) {
    const stream = createReadStream(file, { encoding: 'utf8' });
    const reader = createInterface({ input: stream, crlfDelay: Infinity });
    for await (const line of reader) {
      if (!line.trim()) continue;
      let rec;
      try {
        rec = JSON.parse(line);
      } catch {
        continue;
      }
      const toolName = String(rec.name || rec.tool || '').toLowerCase();
      if (!MODIFY_TOOLS.has(toolName)) continue;
      if (rec.decision === 'FAILED' || rec.decision === 'DENIED' || rec.error === true || rec.success === false) {
        continue;
      }
      const rawPath = extractFilePathFromArgs(rec.argsSummary ?? rec.args);
      const relPath = toRepoRelativePosix(rawPath, repoRoot);
      if (!relPath) continue;

      const tsMs = rec.timestamp ? Date.parse(rec.timestamp) : NaN;
      const entry = modifiedMap.get(relPath) || {
        path: relPath,
        pilotEdits: 0,
        firstTraceMs: NaN,
        lastTraceMs: NaN,
        firstTraceAt: null,
        lastTraceAt: null,
      };
      entry.pilotEdits += 1;
      if (Number.isFinite(tsMs)) {
        if (!Number.isFinite(entry.firstTraceMs) || tsMs < entry.firstTraceMs) {
          entry.firstTraceMs = tsMs;
          entry.firstTraceAt = rec.timestamp;
        }
        if (!Number.isFinite(entry.lastTraceMs) || tsMs > entry.lastTraceMs) {
          entry.lastTraceMs = tsMs;
          entry.lastTraceAt = rec.timestamp;
        }
      }
      modifiedMap.set(relPath, entry);
    }
  }
  return { modifiedMap, traceFilesScanned: entries.length };
}

function findLandingCommitIndex(commits, fileEntry) {
  if (Number.isFinite(fileEntry.firstTraceMs)) {
    const floorMs = fileEntry.firstTraceMs - LANDING_GRACE_MS;
    for (let i = 0; i < commits.length; i += 1) {
      if (commits[i].changes.has(fileEntry.path) && commits[i].committedMs >= floorMs) {
        return i;
      }
    }
  }
  for (let i = commits.length - 1; i >= 0; i -= 1) {
    if (commits[i].changes.has(fileEntry.path)) return i;
  }
  return -1;
}

/**
 * 关联本地 `.pilot/traces/*.jsonl` 修改过的文件与后续 N 笔 `git log` 提交，统计存活率与返工率。
 *
 * @example
 * const report = await analyzeCommitSurvival({ repoPath: '.', windowCommits: 10 });
 */
export async function analyzeCommitSurvival(options = {}) {
  const repoPath = resolve(options.repoPath || process.cwd());
  const windowCommits = Math.max(1, Number(options.windowCommits || DEFAULT_WINDOW_COMMITS));
  const redactOptions = { homeDir: options.homeDir };

  const topLevel = runGit(repoPath, ['rev-parse', '--show-toplevel']);
  if (!topLevel.ok) {
    return {
      available: false,
      reason: 'not_a_git_repository',
      error: topLevel.stderr || '目标目录不是 Git 仓库',
      repoPath: redactPath(repoPath, redactOptions),
    };
  }
  const repoRoot = resolve(topLevel.stdout.trim());
  const tracesDir = options.tracesDir
    ? resolve(options.tracesDir)
    : join(repoRoot, '.pilot', 'traces');

  const { modifiedMap, traceFilesScanned } = await collectPilotModifiedFiles(tracesDir, repoRoot);
  if (modifiedMap.size === 0) {
    return {
      available: true,
      repoPath: redactPath(repoRoot, redactOptions),
      tracesDir: redactPath(tracesDir, redactOptions),
      traceFilesScanned,
      windowCommits,
      trackedFiles: 0,
      survivedFiles: 0,
      reworkedFiles: 0,
      deletedOrRevertedFiles: 0,
      survivalRatePct: 0,
      reworkRatePct: 0,
      files: [],
    };
  }

  const gitArgs = ['log', '--reverse', '--format=COMMIT:%H%x09%cI', '--name-status'];
  if (options.sinceCommit) {
    gitArgs.push(`${options.sinceCommit}..HEAD`);
  } else {
    gitArgs.push('-n', String(Math.max(200, windowCommits * 20)));
  }

  const logResult = runGit(repoRoot, gitArgs);
  if (!logResult.ok) {
    return {
      available: false,
      reason: 'git_log_failed',
      error: logResult.stderr,
      repoPath: redactPath(repoRoot, redactOptions),
    };
  }
  const commits = parseGitCommitLog(logResult.stdout);

  const fileReports = [];
  let trackedFiles = 0;
  let survivedFiles = 0;
  let reworkedFiles = 0;
  let deletedOrRevertedFiles = 0;

  for (const fileEntry of [...modifiedMap.values()].sort((a, b) => a.path.localeCompare(b.path))) {
    let subsequentCommits;
    let landingSha = null;

    if (options.sinceCommit) {
      subsequentCommits = commits.slice(0, windowCommits);
      landingSha = String(options.sinceCommit);
    } else {
      const landingIdx = findLandingCommitIndex(commits, fileEntry);
      if (landingIdx < 0) {
        continue;
      }
      landingSha = commits[landingIdx].sha.slice(0, 12);
      subsequentCommits = commits.slice(landingIdx + 1, landingIdx + 1 + windowCommits);
    }

    trackedFiles += 1;
    let reworkCount = 0;
    let deleted = false;
    const reworkCommitShas = [];

    for (const commit of subsequentCommits) {
      const status = commit.changes.get(fileEntry.path);
      if (!status) continue;
      reworkCount += 1;
      reworkCommitShas.push(commit.sha.slice(0, 12));
      if (status === 'D' || status === 'R_OLD') deleted = true;
    }

    const survived = reworkCount === 0;
    if (survived) survivedFiles += 1;
    else reworkedFiles += 1;
    if (deleted) deletedOrRevertedFiles += 1;

    fileReports.push({
      path: fileEntry.path,
      pilotEdits: fileEntry.pilotEdits,
      lastTraceAt: fileEntry.lastTraceAt,
      landingCommit: landingSha,
      windowObserved: subsequentCommits.length,
      survived,
      reworkCommits: reworkCount,
      deleted,
      reworkCommitShas,
    });
  }

  return {
    available: true,
    repoPath: redactPath(repoRoot, redactOptions),
    tracesDir: redactPath(tracesDir, redactOptions),
    traceFilesScanned,
    windowCommits,
    totalGitCommitsScanned: commits.length,
    pilotModifiedFiles: modifiedMap.size,
    trackedFiles,
    survivedFiles,
    reworkedFiles,
    deletedOrRevertedFiles,
    survivalRatePct: pct(survivedFiles, trackedFiles),
    reworkRatePct: pct(reworkedFiles, trackedFiles),
    files: fileReports,
  };
}
