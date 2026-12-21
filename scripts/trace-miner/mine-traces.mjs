#!/usr/bin/env node
// 全机多 Agent Trace 离线飞轮、回归样本生成器与提交存活率分析 CLI（跨平台只读）。
import { spawnSync } from 'node:child_process';
import { existsSync, statSync } from 'node:fs';
import { mkdir, writeFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import { dirname, isAbsolute, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { ALL_SOURCES, canonicalizePath, discoverAndNormalizeTraces } from './adapters.mjs';
import { analyzeCommitSurvival } from './commit-survival.mjs';
import { buildRegressionArtifacts, computeUnifiedMetrics } from './metrics.mjs';
import { containsSensitiveData, redactObject, redactPath } from './redact.mjs';

const DEFAULT_REGRESSION_DIR = join('.pilot-eval', 'trace-flywheel');

function printHelp() {
  console.log([
    'Pilot 多 Agent Trace 离线飞轮 CLI（严格只读、跨平台零外部依赖）',
    '',
    '用法：',
    '  node scripts/trace-miner/mine-traces.mjs [选项]',
    '',
    '常用选项：',
    '  --output <file>              将脱敏后的统一口径报告写入指定 JSON 文件',
    '  --export-regression [dir]    导出脱敏工具失败样本与多仓评测模板（默认 .pilot-eval/trace-flywheel/）',
    '  --commit-survival            关联 .pilot/traces/*.jsonl 与 git log，计算修改文件存活率/返工率',
    '  --repo <dir>                 --commit-survival 目标 Git 仓库路径（默认当前工作目录）',
    '  --window <N>                 --commit-survival 观察的后续提交窗口数（默认 10）',
    '  --since <commit>             --commit-survival 指定基线 commit（统计其后 N 笔提交）',
    '  --pilot-traces <dir>         --commit-survival 自定义 Pilot traces 目录',
    '  --sources <csv>              限定来源（pilot,codex,antigravity,cursor,grok,opencode,vscode）',
    '  --pilot-dir <dir>            自定义 Pilot 数据目录（含 pilot.db / traces/）',
    '  --codex-dir <dir>            自定义 Codex sessions 目录',
    '  --antigravity-dir <dir>      自定义 Antigravity brain 目录',
    '  --cursor-dir <dir>           自定义 Cursor projects 目录',
    '  --grok-dir <dir>             自定义 Grok Build projects 目录',
    '  --opencode-dir <dir>         自定义 OpenCode 数据目录',
    '  --vscode-dir <dir>           自定义 VS Code User 目录',
    '  --home <dir>                 覆盖用户主目录路径（主要用于脱敏与测试）',
    '  --max-files <N>              限制每个来源最多扫描的文件/会话数',
    '  --include-synthetic          包含含测试/E2E 标记的 Pilot Trace',
    '  --json                       向标准输出打印完整 JSON',
    '  -h, --help                   显示帮助信息',
  ].join('\n'));
}

/**
 * 解析命令行参数为结构化配置对象。
 *
 * @example
 * const opts = parseCliArgs(['--sources', 'pilot,codex', '--json']);
 */
export function parseCliArgs(argv) {
  const opts = {
    help: false,
    json: false,
    output: null,
    exportRegression: false,
    exportDir: null,
    commitSurvival: false,
    repoPath: null,
    windowCommits: 10,
    sinceCommit: null,
    pilotTracesDir: null,
    sources: null,
    pilotDir: null,
    codexDir: null,
    antigravityDir: null,
    cursorDir: null,
    grokDir: null,
    opencodeDir: null,
    vscodeDir: null,
    homeDir: null,
    maxFiles: 0,
    includeSynthetic: false,
    explicitMineFlags: false,
  };

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '-h' || arg === '--help') {
      opts.help = true;
    } else if (arg === '--json') {
      opts.json = true;
    } else if (arg === '--output' && argv[i + 1]) {
      opts.output = resolve(argv[++i]);
    } else if (arg === '--export-regression') {
      opts.exportRegression = true;
      opts.explicitMineFlags = true;
      if (argv[i + 1] && !argv[i + 1].startsWith('-')) {
        opts.exportDir = resolve(argv[++i]);
      }
    } else if (arg === '--commit-survival') {
      opts.commitSurvival = true;
    } else if (arg === '--repo' && argv[i + 1]) {
      opts.repoPath = resolve(argv[++i]);
    } else if (arg === '--window' && argv[i + 1]) {
      opts.windowCommits = Math.max(1, Number.parseInt(argv[++i], 10) || 10);
    } else if (arg === '--since' && argv[i + 1]) {
      opts.sinceCommit = argv[++i];
    } else if (arg === '--pilot-traces' && argv[i + 1]) {
      opts.pilotTracesDir = resolve(argv[++i]);
    } else if (arg === '--sources' && argv[i + 1]) {
      opts.sources = argv[++i]
        .split(',')
        .map((item) => item.trim().toLowerCase())
        .filter((item) => ALL_SOURCES.includes(item));
      opts.explicitMineFlags = true;
    } else if (arg === '--pilot-dir' && argv[i + 1]) {
      opts.pilotDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--codex-dir' && argv[i + 1]) {
      opts.codexDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--antigravity-dir' && argv[i + 1]) {
      opts.antigravityDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--cursor-dir' && argv[i + 1]) {
      opts.cursorDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--grok-dir' && argv[i + 1]) {
      opts.grokDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--opencode-dir' && argv[i + 1]) {
      opts.opencodeDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--vscode-dir' && argv[i + 1]) {
      opts.vscodeDir = resolve(argv[++i]);
      opts.explicitMineFlags = true;
    } else if (arg === '--home' && argv[i + 1]) {
      opts.homeDir = resolve(argv[++i]);
    } else if (arg === '--max-files' && argv[i + 1]) {
      opts.maxFiles = Math.max(0, Number.parseInt(argv[++i], 10) || 0);
    } else if (arg === '--include-synthetic') {
      opts.includeSynthetic = true;
    }
  }
  return opts;
}

/**
 * 校验导出目录未被 Git 追踪（仅允许仓外目录或被 .gitignore 忽略的目录如 .pilot-eval/）。
 *
 * @example
 * assertSafeExportDirectory('/repo/.pilot-eval/trace-flywheel', '/repo');
 */
function findNearestExistingDir(targetPath) {
  let cursor = targetPath;
  while (true) {
    if (existsSync(cursor)) {
      try {
        return statSync(cursor).isDirectory() ? cursor : dirname(cursor);
      } catch {
        return dirname(cursor);
      }
    }
    const parent = dirname(cursor);
    if (parent === cursor) return cursor;
    cursor = parent;
  }
}

export function assertSafeExportDirectory(targetDir, cwd = process.cwd()) {
  const absTarget = canonicalizePath(resolve(cwd, targetDir));
  const probeDir = findNearestExistingDir(absTarget);
  const probe = spawnSync('git', ['rev-parse', '--show-toplevel'], {
    cwd: probeDir,
    encoding: 'utf8',
  });
  if (probe.error || probe.status !== 0) return absTarget;

  const repoRoot = canonicalizePath(probe.stdout.trim());
  const rel = relative(repoRoot, absTarget).replace(/\\/g, '/');
  if (rel.startsWith('..') || isAbsolute(rel)) return absTarget;

  if (rel === '.pilot-eval' || rel.startsWith('.pilot-eval/')) return absTarget;

  if (rel) {
    const checkIgnore = spawnSync('git', ['check-ignore', '-q', absTarget], {
      cwd: repoRoot,
      stdio: 'ignore',
    });
    if (!checkIgnore.error && checkIgnore.status === 0) return absTarget;
  }

  throw new Error(
    `安全门禁拒绝写入受 Git 追踪的目录 "${rel || '.'}"；请改用被 .gitignore 忽略的 .pilot-eval/trace-flywheel/ 或仓外目录`,
  );
}

async function writeSafeJson(filePath, data, redactOptions) {
  const sanitized = redactObject(data, redactOptions);
  const serialized = `${JSON.stringify(sanitized, null, 2)}\n`;
  if (containsSensitiveData(serialized, redactOptions)) {
    throw new Error('输出脱敏自检失败：检测到疑似残留密钥或主目录 PII，已拒绝落盘');
  }
  await mkdir(dirname(filePath), { recursive: true });
  await writeFile(filePath, serialized, 'utf8');
}

function formatTextSummary(report) {
  const lines = ['=== Pilot 多 Agent Trace 离线飞轮报告（只读脱敏） ==='];
  if (report.metrics) {
    const overall = report.metrics.overall;
    lines.push(
      `总会话: ${overall.sessions} | 总工具调用: ${overall.totalToolCalls} | 去重(Cursor/Grok UUID): ${report.deduplication?.duplicateCount ?? 0}`,
    );
    lines.push(
      `编辑命中: 一次命中率 ${overall.edits.firstTryEditHitRatePct}% (${overall.edits.firstTryHits}/${overall.edits.firstTryAttempts}) | 总成功率 ${overall.edits.editSuccessRatePct}% (${overall.edits.succeeded}/${overall.edits.total})`,
    );
    lines.push(
      `并行批处理: avg_tools_per_turn=${overall.parallelism.avg_tools_per_turn}, parallel_turn_pct=${overall.parallelism.parallel_turn_pct}% (${overall.parallelism.parallelTurns}/${overall.parallelism.totalToolTurns})`,
    );
    lines.push(
      `KV Cache(统一口径): ${overall.kvCache.cacheHitRatePct}% (${overall.kvCache.cachedTokens}/${overall.kvCache.effectiveInputTokens} tokens across ${overall.kvCache.requests} reqs)`,
    );
    lines.push(
      `非正常结束率: ${overall.abnormalEnd.abnormalEndRatePct}% (${overall.abnormalEnd.abnormalSessions}/${overall.abnormalEnd.totalSessions}) | 工具延迟 P50/P95: ${overall.latencyMs.p50}ms / ${overall.latencyMs.p95}ms`,
    );

    const sourceRows = Object.entries(report.metrics.bySource || {});
    if (sourceRows.length > 0) {
      lines.push('--- 按来源明细 ---');
      for (const [source, metric] of sourceRows) {
        lines.push(
          `  [${source}] sessions=${metric.sessions}, tools=${metric.totalToolCalls}, edit1st=${metric.edits.firstTryEditHitRatePct}%, parallel=${metric.parallelism.avg_tools_per_turn}/turn (${metric.parallelism.parallel_turn_pct}%), cache=${metric.kvCache.cacheHitRatePct}%, abnormal=${metric.abnormalEnd.abnormalEndRatePct}%`,
        );
      }
    }
    if (overall.toolFailures.byTool.length > 0) {
      const topFailed = overall.toolFailures.byTool
        .filter((item) => item.failed > 0)
        .slice(0, 5)
        .map((item) => `${item.tool}:${item.failed}/${item.total}(${item.topErrorCategory || 'err'})`);
      if (topFailed.length > 0) lines.push(`高频失败工具: ${topFailed.join(', ')}`);
    }
  }

  if (report.commitSurvival) {
    const cs = report.commitSurvival;
    if (!cs.available) {
      lines.push(`提交存活率: 不可用 (${cs.reason}: ${cs.error})`);
    } else {
      lines.push(
        `提交存活率(后续 ${cs.windowCommits} 笔提交): 存活 ${cs.survivalRatePct}% (${cs.survivedFiles}/${cs.trackedFiles}), 返工 ${cs.reworkRatePct}% (${cs.reworkedFiles}), 删除/回退 ${cs.deletedOrRevertedFiles}`,
      );
    }
  }

  if (report.regressionExport) {
    lines.push(
      `回归导出: ${report.regressionExport.samplesCount} 条脱敏失败样本, ${report.regressionExport.templatesCount} 份多仓评测模板 -> ${report.regressionExport.exportDir}`,
    );
  }
  if (report.warnings?.length) {
    lines.push(`提示(${report.warnings.length}): ${report.warnings.slice(0, 5).join(' | ')}`);
  }
  return lines.join('\n');
}

/**
 * 执行 Trace 挖掘、统一指标汇总、脱敏回归导出与提交存活率分析。
 *
 * @example
 * const result = await runTraceMiner({ sources: ['pilot'], pilotDir: '/tmp/pilot' });
 */
export async function runTraceMiner(options = {}) {
  const cwd = options.cwd || process.cwd();
  const homeDir = options.homeDir || homedir();
  const redactOptions = { homeDir };
  const shouldMine = !options.commitSurvival || options.explicitMineFlags || Boolean(options.exportRegression) || Boolean(options.output);

  const report = {
    schemaVersion: '1.0',
    generatedAt: new Date().toISOString(),
    warnings: [],
  };

  let discovered = null;
  if (shouldMine) {
    discovered = await discoverAndNormalizeTraces({
      sources: options.sources,
      pilotDir: options.pilotDir,
      codexDir: options.codexDir,
      antigravityDir: options.antigravityDir,
      cursorDir: options.cursorDir,
      grokDir: options.grokDir,
      opencodeDir: options.opencodeDir,
      vscodeDir: options.vscodeDir,
      homeDir,
      cwd,
      maxFiles: options.maxFiles,
      zstdCommand: options.zstdCommand,
      filterSynthetic: options.includeSynthetic ? false : undefined,
    });
    report.sourceStats = discovered.sourceStats;
    report.deduplication = discovered.deduplication;
    report.metrics = computeUnifiedMetrics(discovered.sessions);
    report.warnings.push(...discovered.warnings);
  }

  if (options.commitSurvival) {
    report.commitSurvival = await analyzeCommitSurvival({
      repoPath: options.repoPath || cwd,
      tracesDir: options.pilotTracesDir || (options.pilotDir ? join(options.pilotDir, 'traces') : undefined),
      windowCommits: options.windowCommits,
      sinceCommit: options.sinceCommit,
      homeDir,
    });
  }

  if (options.exportRegression && discovered) {
    const rawExportDir = options.exportDir || resolve(cwd, DEFAULT_REGRESSION_DIR);
    const safeExportDir = assertSafeExportDirectory(rawExportDir, cwd);
    const artifacts = buildRegressionArtifacts(discovered.sessions, { homeDir });
    await writeSafeJson(join(safeExportDir, 'regression-samples.json'), {
      schemaVersion: artifacts.schemaVersion,
      generatedAt: artifacts.generatedAt,
      totalSamples: artifacts.totalSamples,
      samples: artifacts.samples,
    }, redactOptions);
    await writeSafeJson(join(safeExportDir, 'eval-templates.json'), {
      schemaVersion: artifacts.schemaVersion,
      generatedAt: artifacts.generatedAt,
      totalTemplates: artifacts.evalTemplates.length,
      evalTemplates: artifacts.evalTemplates,
    }, redactOptions);
    report.regressionExport = {
      exportDir: redactPath(safeExportDir, redactOptions),
      samplesCount: artifacts.samples.length,
      templatesCount: artifacts.evalTemplates.length,
      files: ['summary-report.json', 'regression-samples.json', 'eval-templates.json'],
    };
    await writeSafeJson(join(safeExportDir, 'summary-report.json'), report, redactOptions);
  }

  const sanitizedReport = redactObject(report, redactOptions);
  if (options.output) {
    await writeSafeJson(options.output, sanitizedReport, redactOptions);
  }
  return sanitizedReport;
}

const isMain = process.argv[1] && resolve(fileURLToPath(import.meta.url)) === resolve(process.argv[1]);
if (isMain) {
  const opts = parseCliArgs(process.argv.slice(2));
  if (opts.help) {
    printHelp();
    process.exit(0);
  }
  const report = await runTraceMiner(opts);
  if (opts.json) console.log(JSON.stringify(report, null, 2));
  else console.log(formatTextSummary(report));
}
