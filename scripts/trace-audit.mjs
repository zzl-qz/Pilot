#!/usr/bin/env node
/**
 * Cross-platform, strictly read-only quantitative trace auditor for Pilot sessions.
 *
 * Filters out synthetic / E2E / temp-dir / tiny test traces and reports real harness KPIs:
 * - Edit failure rate (edit_file / apply_patch / anchored_edit) & top root causes
 * - Move-file failure rate
 * - Command failure rate & metadata boilerplate ratio
 * - Repeated file reads (>=3x same file in one session)
 * - Optional SQLite pilot.db audit (Prompt Cache hit rate, mid-run KV cache drops, compactions)
 *
 * Usage:
 *   node scripts/trace-audit.mjs --data-dir E:\PilotData\data
 *   node scripts/trace-audit.mjs --traces-dir ~/.pilot/data/traces --db ~/.pilot/data/pilot.db --json
 */

import { readdir, readFile, stat } from 'node:fs/promises';
import { homedir } from 'node:os';
import { basename, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const SYNTHETIC_MARKER =
  /(?:AppData[\\/]Local[\\/]Temp[\\/]|\/tmp\/pilot-|\/var\/folders\/.*pilot-|pilot-live-e2e-|pilot-test-|junit\d+|real-chromium-e2e)/i;
const EDIT_TOOLS = new Set(['edit_file', 'apply_patch', 'anchored_edit']);
const CMD_HEADER_RE =
  /^(?:隔离：|任务ID:|状态:|命令:|工作目录:|后台运行:|超时秒数:|PID:|退出码:|日志:)/;
const DEFAULT_MIN_TOOLS = 5;
const DEFAULT_MIN_BYTES = 1_500;

export function parseCliArgs(argv) {
  const opts = {
    dataDir: null,
    tracesDir: null,
    dbPath: null,
    minTools: DEFAULT_MIN_TOOLS,
    minBytes: DEFAULT_MIN_BYTES,
    json: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--json') {
      opts.json = true;
    } else if (arg === '--data-dir' && argv[i + 1]) {
      opts.dataDir = resolve(argv[++i]);
    } else if (arg === '--traces-dir' && argv[i + 1]) {
      opts.tracesDir = resolve(argv[++i]);
    } else if (arg === '--db' && argv[i + 1]) {
      opts.dbPath = resolve(argv[++i]);
    } else if (arg === '--min-tools' && argv[i + 1]) {
      opts.minTools = Math.max(1, Number.parseInt(argv[++i], 10) || DEFAULT_MIN_TOOLS);
    } else if (arg === '--min-bytes' && argv[i + 1]) {
      opts.minBytes = Math.max(0, Number.parseInt(argv[++i], 10) || DEFAULT_MIN_BYTES);
    }
  }
  const baseDataDir = opts.dataDir || resolve(process.env.PILOT_DATA_DIR || join(homedir(), '.pilot', 'data'));
  opts.tracesDir = opts.tracesDir || join(baseDataDir, 'traces');
  opts.dbPath = opts.dbPath || join(baseDataDir, 'pilot.db');
  return opts;
}

export function classifyTraceContent(raw, sizeBytes, minTools, minBytes) {
  if (sizeBytes < minBytes) {
    return { kept: false, reason: 'tiny_file', records: [] };
  }
  if (SYNTHETIC_MARKER.test(raw.slice(0, 6_000))) {
    return { kept: false, reason: 'synthetic_or_temp', records: [] };
  }
  const records = [];
  for (const line of raw.split(/\r?\n/)) {
    if (!line.trim()) continue;
    try {
      const parsed = JSON.parse(line);
      if (parsed && (parsed.tool || parsed.name)) {
        records.push(parsed);
      }
    } catch {
      // Ignore malformed trailing lines from interrupted runs.
    }
  }
  if (records.length < minTools) {
    return { kept: false, reason: 'too_few_tools', records: [] };
  }
  return { kept: true, reason: null, records };
}

function isToolError(tool, rec, resText) {
  if (rec.error === true || rec.success === false) return true;
  if (/^ERROR[:：]|^错误[:：]|失败[:：]/i.test(resText.trim())) return true;
  return tool === 'run_command' && /退出码:\s*(?!0\b)-?\d+/.test(resText);
}

function classifyEditError(resText) {
  if (resText.includes('完全相同（空操作')) return 'no_op_identical';
  if (resText.includes('匹配到多处')) return 'ambiguous_multi_match';
  if (resText.includes('未找到 old_string') || resText.includes('没有找到对应原文')) return 'not_found_drift';
  if (resText.includes('Anchor mismatch')) return 'anchor_mismatch';
  if (resText.includes('尚未读取') || resText.includes('已被外部修改')) return 'read_guard_or_stale';
  return 'other';
}

function measureCommandBoilerplate(resText) {
  let headerChars = 0;
  for (const line of resText.split(/\r?\n/)) {
    if (CMD_HEADER_RE.test(line.trim())) {
      headerChars += line.length + 1;
    }
  }
  return { totalChars: resText.length, headerChars };
}

export async function auditTracesDirectory(tracesDir, { minTools = DEFAULT_MIN_TOOLS, minBytes = DEFAULT_MIN_BYTES } = {}) {
  let entries;
  try {
    entries = await readdir(tracesDir);
  } catch (err) {
    return {
      tracesDir,
      available: false,
      error: err.message,
      sessions: { kept: 0, filtered: 0, filterReasons: {} },
    };
  }

  const jsonlFiles = entries.filter((name) => name.endsWith('.jsonl')).sort();
  const filterReasons = {};
  const toolCounts = {};
  const toolErrors = {};
  const editErrorBuckets = {};
  const repeatedReads = [];
  let keptSessions = 0;
  let filteredSessions = 0;
  let totalToolCalls = 0;
  let cmdCharsTotal = 0;
  let cmdHeaderCharsTotal = 0;

  for (const fileName of jsonlFiles) {
    const fullPath = join(tracesDir, fileName);
    const st = await stat(fullPath);
    const raw = await readFile(fullPath, 'utf8');
    const verdict = classifyTraceContent(raw, st.size, minTools, minBytes);
    if (!verdict.kept) {
      filteredSessions += 1;
      filterReasons[verdict.reason] = (filterReasons[verdict.reason] || 0) + 1;
      continue;
    }
    keptSessions += 1;
    const perSessionReads = new Map();

    for (const rec of verdict.records) {
      const tool = rec.tool || rec.name;
      const resText = String(rec.resultSummary ?? rec.result ?? '');
      const argsText = String(rec.argsSummary ?? '');
      totalToolCalls += 1;
      toolCounts[tool] = (toolCounts[tool] || 0) + 1;

      const failed = isToolError(tool, rec, resText);
      if (failed) {
        toolErrors[tool] = (toolErrors[tool] || 0) + 1;
        if (EDIT_TOOLS.has(tool)) {
          const bucket = classifyEditError(resText);
          editErrorBuckets[bucket] = (editErrorBuckets[bucket] || 0) + 1;
        }
      }
      if (tool === 'run_command') {
        const stats = measureCommandBoilerplate(resText);
        cmdCharsTotal += stats.totalChars;
        cmdHeaderCharsTotal += stats.headerChars;
      }
      if (tool === 'read_file' && argsText.startsWith('{')) {
        try {
          const parsedArgs = JSON.parse(argsText);
          if (parsedArgs && typeof parsedArgs.path === 'string' && parsedArgs.path.trim()) {
            const p = parsedArgs.path.trim();
            perSessionReads.set(p, (perSessionReads.get(p) || 0) + 1);
          }
        } catch {
          // Ignore non-JSON argument previews.
        }
      }
    }

    for (const [filePath, count] of perSessionReads) {
      if (count >= 3) {
        repeatedReads.push({ session: fileName, file: basename(filePath), count });
      }
    }
  }

  repeatedReads.sort((a, b) => b.count - a.count || a.session.localeCompare(b.session));

  const editTotal = [...EDIT_TOOLS].reduce((sum, name) => sum + (toolCounts[name] || 0), 0);
  const editFailed = [...EDIT_TOOLS].reduce((sum, name) => sum + (toolErrors[name] || 0), 0);
  const moveTotal = toolCounts.move_file || 0;
  const moveFailed = toolErrors.move_file || 0;
  const cmdTotal = toolCounts.run_command || 0;
  const cmdFailed = toolErrors.run_command || 0;
  const statusTotal = toolCounts.command_status || 0;
  const statusFailed = toolErrors.command_status || 0;

  return {
    tracesDir,
    available: true,
    sessions: {
      totalFiles: jsonlFiles.length,
      kept: keptSessions,
      filtered: filteredSessions,
      filterReasons,
    },
    totalToolCalls,
    edits: {
      total: editTotal,
      failed: editFailed,
      failureRatePct: pct(editFailed, editTotal),
      byTool: Object.fromEntries(
        [...EDIT_TOOLS].map((t) => [t, { total: toolCounts[t] || 0, failed: toolErrors[t] || 0 }]),
      ),
      errorBuckets: editErrorBuckets,
    },
    moveFile: {
      total: moveTotal,
      failed: moveFailed,
      failureRatePct: pct(moveFailed, moveTotal),
    },
    commands: {
      runCommand: { total: cmdTotal, failed: cmdFailed, failureRatePct: pct(cmdFailed, cmdTotal) },
      commandStatus: { total: statusTotal, failed: statusFailed, failureRatePct: pct(statusFailed, statusTotal) },
      boilerplatePct: pct(cmdHeaderCharsTotal, cmdCharsTotal),
      totalChars: cmdCharsTotal,
      headerChars: cmdHeaderCharsTotal,
    },
    repeatedReads: {
      countGe3: repeatedReads.length,
      top: repeatedReads.slice(0, 10),
    },
  };
}

export async function auditPilotSqliteDb(dbPath) {
  try {
    await stat(dbPath);
  } catch {
    return { dbPath, available: false, reason: 'not_found' };
  }
  let DatabaseSync;
  try {
    ({ DatabaseSync } = await import('node:sqlite'));
  } catch {
    return { dbPath, available: false, reason: 'node_sqlite_unavailable' };
  }

  let db;
  try {
    db = new DatabaseSync(dbPath, { readOnly: true });
    const rows = db
      .prepare(
        `SELECT e.session_id, e.type, e.payload, s.workspace
         FROM events e
         LEFT JOIN sessions s ON s.id = e.session_id
         WHERE e.type IN ('model.request', 'context.compacted')
         ORDER BY e.session_id, e.sequence`,
      )
      .all();

    let totalRequests = 0;
    let totalInputTokens = 0;
    let totalCachedTokens = 0;
    let totalCompactions = 0;
    let midRunCacheDrops = 0;
    let filteredEvents = 0;
    const prevCachedBySession = new Map();

    for (const row of rows) {
      if (row.workspace && SYNTHETIC_MARKER.test(row.workspace)) {
        filteredEvents += 1;
        continue;
      }
      const sid = row.session_id;
      if (row.type === 'context.compacted') {
        totalCompactions += 1;
        prevCachedBySession.set(sid, 0);
        continue;
      }
      let payload;
      try {
        payload = JSON.parse(row.payload || '{}');
      } catch {
        continue;
      }
      const rep = payload.report || payload;
      const usage = rep.usage || {};
      const inputTokens = Number(usage.inputTokens || 0);
      const cachedTokens = Number(usage.cachedInputTokens || 0);
      if (inputTokens <= 0) continue;

      totalRequests += 1;
      totalInputTokens += inputTokens;
      totalCachedTokens += cachedTokens;
      const prevCached = prevCachedBySession.get(sid) || 0;
      if (rep.purpose === 'main') {
        if (prevCached >= 8_000 && cachedTokens < prevCached * 0.5) {
          midRunCacheDrops += 1;
        }
        prevCachedBySession.set(sid, cachedTokens);
      }
    }

    const toolBehavior = auditPilotMessageMetrics(db);

    return {
      dbPath,
      available: true,
      filteredEvents,
      modelRequests: totalRequests,
      inputTokens: totalInputTokens,
      cachedInputTokens: totalCachedTokens,
      cacheHitRatePct: pct(totalCachedTokens, totalInputTokens),
      compactions: totalCompactions,
      midRunCacheDrops,
      ...toolBehavior,
    };
  } catch (err) {
    return { dbPath, available: false, reason: err.message };
  } finally {
    if (db) {
      try {
        db.close();
      } catch {
        // Ignore close errors.
      }
    }
  }
}

function auditPilotMessageMetrics(db) {
  const realSessions = new Set();
  for (const row of db.prepare('SELECT id, workspace FROM sessions').all()) {
    if (row.workspace && SYNTHETIC_MARKER.test(row.workspace)) continue;
    realSessions.add(row.id);
  }
  const subagentCount = db.prepare('SELECT count(*) AS cnt FROM subagents').get()?.cnt || 0;
  const callToTool = new Map();
  const parallelCounts = [];
  const sizesByTool = { search_text: [], read_file: [], run_command: [], glob_files: [] };

  const msgRows = db
    .prepare(
      `SELECT session_id, role, content, tool_calls, tool_call_id
       FROM conversation_messages
       ORDER BY session_id, seq`,
    )
    .all();

  for (const row of msgRows) {
    if (!realSessions.has(row.session_id)) continue;
    if (row.role === 'assistant' && row.tool_calls && row.tool_calls !== '[]') {
      try {
        const calls = JSON.parse(row.tool_calls);
        if (Array.isArray(calls) && calls.length > 0) {
          parallelCounts.push(calls.length);
          for (const tc of calls) {
            const cid = tc.callId || tc.id;
            if (cid && tc.name) callToTool.set(cid, tc.name);
          }
        }
      } catch {
        // Ignore malformed tool_calls JSON.
      }
    } else if (row.role === 'tool' && row.tool_call_id) {
      const toolName = callToTool.get(row.tool_call_id);
      if (toolName && sizesByTool[toolName]) {
        sizesByTool[toolName].push(String(row.content || '').length);
      }
    }
  }

  const multiToolTurns = parallelCounts.filter((n) => n >= 2).length;
  const payloadStats = {};
  for (const [name, list] of Object.entries(sizesByTool)) {
    list.sort((a, b) => a - b);
    payloadStats[name] = {
      calls: list.length,
      p50: list.length ? list[Math.floor(list.length / 2)] : 0,
      p90: list.length ? list[Math.floor(list.length * 0.9)] : 0,
    };
  }
  return {
    subagents: Number(subagentCount),
    parallelToolsPerTurn: parallelCounts.length
      ? Number((parallelCounts.reduce((a, b) => a + b, 0) / parallelCounts.length).toFixed(2))
      : 0,
    multiToolTurnPct: pct(multiToolTurns, parallelCounts.length),
    payloadChars: payloadStats,
  };
}

function pct(part, whole) {
  if (!whole) return 0;
  return Number(((part * 100) / whole).toFixed(2));
}

function formatTextReport(traceReport, dbReport) {
  const lines = [];
  lines.push('=== Pilot Real-Trace Audit (Read-Only) ===');
  if (!traceReport.available) {
    lines.push(`Traces directory unavailable: ${traceReport.tracesDir} (${traceReport.error})`);
  } else {
    const s = traceReport.sessions;
    lines.push(
      `Sessions: ${s.kept} real kept / ${s.filtered} filtered (total=${s.totalFiles}, reasons=${JSON.stringify(s.filterReasons)})`,
    );
    lines.push(`Tool calls (real sessions): ${traceReport.totalToolCalls}`);
    lines.push(
      `Edits: ${traceReport.edits.failed}/${traceReport.edits.total} failed (${traceReport.edits.failureRatePct}%) buckets=${JSON.stringify(traceReport.edits.errorBuckets)}`,
    );
    lines.push(
      `MoveFile: ${traceReport.moveFile.failed}/${traceReport.moveFile.total} failed (${traceReport.moveFile.failureRatePct}%)`,
    );
    lines.push(
      `RunCommand: ${traceReport.commands.runCommand.failed}/${traceReport.commands.runCommand.total} failed (${traceReport.commands.runCommand.failureRatePct}%), header boilerplate=${traceReport.commands.boilerplatePct}%`,
    );
    lines.push(
      `CommandStatus: ${traceReport.commands.commandStatus.failed}/${traceReport.commands.commandStatus.total} failed (${traceReport.commands.commandStatus.failureRatePct}%)`,
    );
    lines.push(`Repeated reads (>=3x same file/session): ${traceReport.repeatedReads.countGe3}`);
  }
  if (dbReport.available) {
    lines.push(
      `SQLite Cache: ${dbReport.cacheHitRatePct}% hit (${dbReport.cachedInputTokens}/${dbReport.inputTokens} tokens across ${dbReport.modelRequests} reqs), compactions=${dbReport.compactions}, mid-run cache drops=${dbReport.midRunCacheDrops}`,
    );
    if (dbReport.payloadChars) {
      const p = dbReport.payloadChars;
      lines.push(
        `SQLite Harness: subagents=${dbReport.subagents}, parallel=${dbReport.parallelToolsPerTurn} tools/turn (${dbReport.multiToolTurnPct}% multi-tool), payload p50/p90 chars: search_text=${p.search_text.p50}/${p.search_text.p90}, read_file=${p.read_file.p50}/${p.read_file.p90}, run_command=${p.run_command.p50}/${p.run_command.p90}, glob_files=${p.glob_files.p50}/${p.glob_files.p90}`,
      );
    }
  } else {
    lines.push(`SQLite Cache: skipped (${dbReport.reason})`);
  }
  return lines.join('\n');
}

const isMain = process.argv[1] && resolve(fileURLToPath(import.meta.url)) === resolve(process.argv[1]);
if (isMain) {
  const opts = parseCliArgs(process.argv.slice(2));
  const [traceReport, dbReport] = await Promise.all([
    auditTracesDirectory(opts.tracesDir, { minTools: opts.minTools, minBytes: opts.minBytes }),
    auditPilotSqliteDb(opts.dbPath),
  ]);
  if (opts.json) {
    console.log(JSON.stringify({ traces: traceReport, sqlite: dbReport }, null, 2));
  } else {
    console.log(formatTextReport(traceReport, dbReport));
  }
}
