// 只读多 Agent Trace 发现与归一化适配器：支持 Pilot、Codex(.jsonl/.zst)、Antigravity、Cursor/Grok(UUID 去重)、OpenCode、VS Code Chat。
import { spawn, spawnSync } from 'node:child_process';
import { createReadStream, existsSync, realpathSync } from 'node:fs';
import { readdir, readFile, stat } from 'node:fs/promises';
import { homedir } from 'node:os';
import { basename, dirname, extname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { redactPath, redactText } from './redact.mjs';

const UUID_PATTERN = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i;
const SYNTHETIC_MARKER = /(?:pilot-live-e2e-|pilot-test-|junit\d+|real-chromium-e2e)/i;
const MAX_PREVIEW_CHARS = 280;
const DEFAULT_CONCURRENCY = 8;

const EDIT_TOOL_NAMES = new Set([
  'edit_file', 'apply_patch', 'anchored_edit', 'replace_file_content',
  'multi_replace_file_content', 'strreplace', 'str_replace', 'edit',
  'patch', 'apply_diff', 'replace_string_in_file', 'multi_replace_string_in_file',
]);
const WRITE_TOOL_NAMES = new Set([
  'write_file', 'write_to_file', 'write', 'create_file', 'save_file',
  'move_file', 'delete_file', 'notebook_edit',
]);
const READ_TOOL_NAMES = new Set([
  'read_file', 'view_file', 'read', 'read_tool_output', 'read_file_outline',
  'view_file_outline', 'view_code_item', 'read_resource',
]);
const SEARCH_TOOL_NAMES = new Set([
  'search_text', 'glob_files', 'grep_search', 'find_by_name', 'grep', 'glob',
  'ripgrep', 'codebase_search', 'find_files', 'list_dir', 'file_search',
]);
const COMMAND_TOOL_NAMES = new Set([
  'run_command', 'shell', 'exec_command', 'bash', 'run_in_terminal',
  'command_status', 'terminal', 'execute_command', 'shell_command',
]);

export const ALL_SOURCES = ['pilot', 'codex', 'antigravity', 'cursor', 'grok', 'opencode', 'vscode'];

/**
 * 规范化路径并解析已存在祖先目录的符号链接（修复 macOS /var -> /private/var 路径漂移）。
 *
 * @example
 * canonicalizePath('./.pilot-eval');
 */
export function canonicalizePath(targetPath) {
  const abs = resolve(targetPath);
  const tail = [];
  let cursor = abs;
  while (!existsSync(cursor)) {
    const parent = dirname(cursor);
    if (parent === cursor) return abs;
    tail.unshift(cursor.slice(parent.length).replace(/^[\\/]+/, ''));
    cursor = parent;
  }
  try {
    const real = realpathSync(cursor);
    return tail.length ? join(real, ...tail) : real;
  } catch {
    return abs;
  }
}

function clipPreview(text, redactOptions) {
  if (!text) return '';
  const cleaned = redactText(String(text).replace(/\s+/g, ' ').trim(), redactOptions);
  return cleaned.length > MAX_PREVIEW_CHARS ? `${cleaned.slice(0, MAX_PREVIEW_CHARS)}…` : cleaned;
}

export function extractUuid(value) {
  if (!value) return null;
  const match = String(value).match(UUID_PATTERN);
  return match ? match[0].toLowerCase() : null;
}

export function extractMcpServer(toolName) {
  if (!toolName) return null;
  const name = String(toolName);
  const doubleUnder = name.match(/^mcp__([^_]+(?:-[^_]+)*)__/i);
  if (doubleUnder) return doubleUnder[1].toLowerCase();
  const colonMatch = name.match(/^mcp[:.]([^:.]+)[:.]/i);
  if (colonMatch) return colonMatch[1].toLowerCase();
  const singleUnder = name.match(/^mcp_([^_]+)_/i);
  if (singleUnder) return singleUnder[1].toLowerCase();
  return null;
}

export function extractFilePathFromArgs(args) {
  if (!args) return null;
  let parsed = args;
  if (typeof args === 'string') {
    const trimmed = args.trim();
    if (trimmed.startsWith('{')) {
      try {
        parsed = JSON.parse(trimmed);
      } catch {
        const pathMatch = trimmed.match(/"(?:path|file_path|filePath|TargetFile|AbsolutePath|file)"\s*:\s*"([^"]+)"/);
        return pathMatch ? pathMatch[1] : null;
      }
    } else {
      return null;
    }
  }
  if (!parsed || typeof parsed !== 'object') return null;
  const keys = ['path', 'file_path', 'filePath', 'TargetFile', 'AbsolutePath', 'target_file', 'file', 'filename', 'destination'];
  for (const key of keys) {
    if (typeof parsed[key] === 'string' && parsed[key].trim()) return parsed[key].trim();
  }
  return null;
}

export function extractSkillName(toolName, args, filePath) {
  const candidates = [filePath, typeof args === 'string' ? args : JSON.stringify(args || {})];
  for (const candidate of candidates) {
    if (!candidate) continue;
    const match = String(candidate).match(/skills[\\/]([^\\/\\"'`\s]+)[\\/]SKILL\.md/i);
    if (match) return match[1];
  }
  const lower = String(toolName || '').toLowerCase();
  if (lower.includes('skill') && args && typeof args === 'object') {
    const direct = args.name || args.skill || args.skillName;
    if (typeof direct === 'string' && direct.trim()) return direct.trim();
  }
  return null;
}

export function classifyToolType(toolName, skillName) {
  const lower = String(toolName || '').toLowerCase();
  if (extractMcpServer(lower)) return 'mcp';
  if (skillName || lower === 'read_skill' || lower === 'use_skill') return 'skill';
  if (EDIT_TOOL_NAMES.has(lower)) return 'edit';
  if (WRITE_TOOL_NAMES.has(lower)) return 'write';
  if (READ_TOOL_NAMES.has(lower)) return 'read';
  if (SEARCH_TOOL_NAMES.has(lower)) return 'search';
  if (COMMAND_TOOL_NAMES.has(lower)) return 'command';
  return 'other';
}

export function isToolErrorText(toolName, canonicalType, resultText, explicitFailed, decision) {
  if (explicitFailed === true) return true;
  if (decision === 'FAILED' || decision === 'DENIED') return true;
  const trimmed = String(resultText || '').trim();
  if (!trimmed) return false;
  if (/^(?:ERROR[:：]|错误[:：]|失败[:：]|Error:\s|Tool failed|apply_patch verification failed)/i.test(trimmed)) return true;
  if (/"exit_code"\s*:\s*(?!0\b)-?\d+/.test(trimmed)) return true;
  if (canonicalType === 'edit' && /Failed to find expected lines|verification failed/i.test(trimmed)) return true;
  if (canonicalType === 'command' || toolName === 'run_command') {
    if (/退出码:\s*(?!0\b)-?\d+/.test(trimmed)) return true;
    if (/exit(?:ed with)?\s+code[:\s]+(?!0\b)-?\d+/i.test(trimmed)) return true;
  }
  return false;
}

export function classifyToolError(canonicalType, resultText, decision) {
  const text = String(resultText || '');
  if (decision === 'DENIED' || /guard_or_sandbox_blocked|permission denied|rejected by user/i.test(text)) {
    return 'permission_denied';
  }
  if (canonicalType === 'edit') {
    if (/完全相同|no-op|identical|no change/i.test(text)) return 'no_op_identical';
    if (/匹配到多处|multiple matches|not unique|ambiguous/i.test(text)) return 'ambiguous_multi_match';
    if (/未找到|没有找到|not found|could not find|does not match/i.test(text)) return 'not_found_drift';
    if (/anchor mismatch|hash mismatch/i.test(text)) return 'anchor_mismatch';
    if (/尚未读取|已被外部修改|must read|stale/i.test(text)) return 'read_guard_or_stale';
    return 'edit_other';
  }
  if (canonicalType === 'command') {
    if (/sandbox|operation not permitted|seatbelt|bubblewrap/i.test(text)) return 'sandbox_denied';
    if (/timeout|timed out|超时/i.test(text)) return 'timeout';
    if (/退出码:\s*(?!0\b)-?\d+|exit(?:ed with)?\s+code[:\s]+(?!0\b)-?\d+/i.test(text)) return 'non_zero_exit';
    return 'command_other';
  }
  if (canonicalType === 'search') {
    if (/illegal repetition|invalid regex|unclosed group|regex/i.test(text)) return 'invalid_regex';
    return 'search_other';
  }
  return 'tool_error';
}

function createEmptySession(source, sessionId, filePath, cacheAccounting = 'inclusive') {
  return {
    source,
    sessionId,
    uuid: extractUuid(sessionId) || extractUuid(filePath),
    filePath,
    workspace: null,
    model: null,
    startedAt: null,
    endedAt: null,
    abnormalEnd: false,
    abnormalReason: null,
    cacheAccounting,
    usage: { requests: 0, inputTokens: 0, cachedTokens: 0, cacheWriteTokens: 0, outputTokens: 0 },
    turns: [],
    toolCalls: [],
    mcpServers: [],
    skills: [],
    modifiedFiles: [],
  };
}

function recordToolCall(session, rawCall, redactOptions) {
  const name = String(rawCall.name || 'unknown');
  const rawFilePath = rawCall.filePath || extractFilePathFromArgs(rawCall.args);
  const skillName = extractSkillName(name, rawCall.args, rawFilePath);
  const mcpServer = extractMcpServer(name);
  const canonicalType = classifyToolType(name, skillName);
  const resultStr = rawCall.resultText ? String(rawCall.resultText) : '';
  const failed = isToolErrorText(name, canonicalType, resultStr, rawCall.failed, rawCall.decision);
  const errorCategory = failed ? classifyToolError(canonicalType, resultStr, rawCall.decision) : null;
  const latencyMs =
    Number.isFinite(rawCall.latencyMs) && rawCall.latencyMs >= 0 ? Math.round(rawCall.latencyMs) : null;

  const redactedFile = rawFilePath ? redactPath(rawFilePath, redactOptions) : null;
  if (mcpServer && !session.mcpServers.includes(mcpServer)) session.mcpServers.push(mcpServer);
  if (skillName && !session.skills.includes(skillName)) session.skills.push(skillName);
  if ((canonicalType === 'edit' || canonicalType === 'write') && rawFilePath && !failed) {
    if (!session.modifiedFiles.includes(rawFilePath)) session.modifiedFiles.push(rawFilePath);
  }

  session.toolCalls.push({
    id: rawCall.id ? String(rawCall.id) : null,
    name,
    canonicalType,
    failed,
    errorCategory,
    latencyMs,
    argsPreview: clipPreview(
      typeof rawCall.args === 'string' ? rawCall.args : JSON.stringify(rawCall.args || {}),
      redactOptions,
    ),
    resultPreview: clipPreview(resultStr, redactOptions),
    filePath: redactedFile,
    mcpServer,
    skillName,
  });
}

function finalizeSession(session, redactOptions) {
  session.filePath = redactPath(session.filePath, redactOptions);
  session.workspace = session.workspace ? redactPath(session.workspace, redactOptions) : null;
  session.modifiedFiles = session.modifiedFiles.map((file) => redactPath(file, redactOptions));
  return session;
}

async function runPool(items, worker, concurrency = DEFAULT_CONCURRENCY) {
  const results = new Array(items.length);
  let cursor = 0;
  async function consume() {
    while (cursor < items.length) {
      const index = cursor;
      cursor += 1;
      results[index] = await worker(items[index], index);
    }
  }
  const workers = Array.from({ length: Math.min(concurrency, items.length) }, () => consume());
  await Promise.all(workers);
  return results;
}

async function safeReaddir(dirPath) {
  try {
    return await readdir(dirPath, { withFileTypes: true });
  } catch {
    return [];
  }
}

async function walkFiles(rootDir, predicate, maxDepth = 6) {
  const found = [];
  async function visit(current, depth) {
    if (depth < 0) return;
    const entries = await safeReaddir(current);
    for (const entry of entries) {
      const fullPath = join(current, entry.name);
      if (entry.isFile() && predicate(entry.name, fullPath)) {
        found.push(fullPath);
      } else if (entry.isDirectory()) {
        await visit(fullPath, depth - 1);
      }
    }
  }
  await visit(rootDir, maxDepth);
  return found.sort();
}

async function forEachJsonlLine(filePath, onObject) {
  const stream = createReadStream(filePath, { encoding: 'utf8' });
  const reader = createInterface({ input: stream, crlfDelay: Infinity });
  for await (const line of reader) {
    if (!line.trim()) continue;
    try {
      onObject(JSON.parse(line));
    } catch {
      // 忽略中断写入产生的残缺尾行。
    }
  }
}

function checkZstdAvailable(zstdCommand = 'zstd') {
  try {
    const probe = spawnSync(zstdCommand, ['--version'], { stdio: 'ignore' });
    return !probe.error && probe.status === 0;
  } catch {
    return false;
  }
}

async function forEachZstJsonlLine(filePath, zstdCommand, onObject) {
  await new Promise((resolveDone, rejectDone) => {
    const child = spawn(zstdCommand, ['-dc', filePath], { stdio: ['ignore', 'pipe', 'pipe'] });
    const reader = createInterface({ input: child.stdout, crlfDelay: Infinity });
    let stderrText = '';
    child.stderr.on('data', (chunk) => {
      if (stderrText.length < 400) stderrText += String(chunk);
    });
    child.on('error', rejectDone);
    reader.on('line', (line) => {
      if (!line.trim()) return;
      try {
        onObject(JSON.parse(line));
      } catch {
        // 忽略压缩流中的畸形 JSON 行。
      }
    });
    reader.on('close', () => {
      if (child.exitCode !== null) {
        if (child.exitCode === 0) resolveDone();
        else rejectDone(new Error(`zstd exit ${child.exitCode}: ${stderrText.trim()}`));
        return;
      }
      child.once('close', (code) => {
        if (code === 0 || code === null) resolveDone();
        else rejectDone(new Error(`zstd exit ${code}: ${stderrText.trim()}`));
      });
    });
  });
}

async function loadNodeSqlite() {
  try {
    const mod = await import('node:sqlite');
    return mod.DatabaseSync || null;
  } catch {
    return null;
  }
}

/**
 * 解析跨平台（Windows/macOS/Linux）默认 6 大 Trace 数据源路径。
 *
 * @example
 * const paths = resolveDefaultSourcePaths({ homeDir: '/Users/demo', platform: 'darwin' });
 */
export function resolveDefaultSourcePaths(options = {}) {
  const home = options.homeDir || homedir();
  const platform = options.platform || process.platform;
  const env = options.env || process.env;
  const cwd = options.cwd || process.cwd();

  const platformConfigBase =
    platform === 'darwin'
      ? join(home, 'Library', 'Application Support')
      : platform === 'win32'
        ? env.APPDATA || join(home, 'AppData', 'Roaming')
        : env.XDG_CONFIG_HOME || join(home, '.config');

  const pilotDirs = options.pilotDir
    ? [resolve(options.pilotDir)]
    : [...new Set([
      join(cwd, '.pilot'),
      env.PILOT_DATA_DIR ? resolve(env.PILOT_DATA_DIR) : null,
      join(home, '.pilot', 'data'),
      join(home, '.pilot'),
    ].filter(Boolean))];

  const opencodeDirs = options.opencodeDir
    ? [resolve(options.opencodeDir)]
    : [...new Set([
      env.XDG_DATA_HOME ? join(env.XDG_DATA_HOME, 'opencode') : null,
      join(home, '.local', 'share', 'opencode'),
      env.LOCALAPPDATA ? join(env.LOCALAPPDATA, 'opencode') : null,
      env.APPDATA ? join(env.APPDATA, 'opencode') : null,
    ].filter(Boolean))];

  const grokDirs = options.grokDir
    ? [resolve(options.grokDir)]
    : [
      join(home, '.grok', 'agent-host-daemon', 'projects'),
      join(home, '.grok', 'projects'),
      join(platformConfigBase, 'Grok Build'),
    ];

  return {
    pilotDirs,
    codexDir: options.codexDir ? resolve(options.codexDir) : join(home, '.codex', 'sessions'),
    antigravityDir: options.antigravityDir
      ? resolve(options.antigravityDir)
      : join(home, '.gemini', 'antigravity', 'brain'),
    cursorDir: options.cursorDir ? resolve(options.cursorDir) : join(home, '.cursor', 'projects'),
    grokDirs,
    opencodeDirs,
    vscodeDir: options.vscodeDir ? resolve(options.vscodeDir) : join(platformConfigBase, 'Code', 'User'),
  };
}

// ---------------- 1. Pilot Adapter ----------------

async function parsePilotJsonlTrace(filePath, redactOptions, filterSynthetic) {
  const sessionId = basename(filePath, '.jsonl');
  const session = createEmptySession('pilot', sessionId, filePath, 'inclusive');
  let rawSample = '';
  const stepTools = new Map();

  await forEachJsonlLine(filePath, (rec) => {
    if (rawSample.length < 2000) rawSample += JSON.stringify(rec);
    if (rec.sessionId && session.sessionId === sessionId) session.sessionId = String(rec.sessionId);
    if (rec.timestamp) {
      if (!session.startedAt) session.startedAt = rec.timestamp;
      session.endedAt = rec.timestamp;
    }
    const name = rec.name || rec.tool;
    if (!name) return;
    const stepKey = rec.runId ? `${rec.runId}:${rec.turn ?? rec.step ?? 0}` : `step:${rec.step ?? session.toolCalls.length}`;
    if (!stepTools.has(stepKey)) stepTools.set(stepKey, []);
    stepTools.get(stepKey).push(name);
    recordToolCall(session, {
      id: rec.callId,
      name,
      args: rec.argsSummary ?? rec.args,
      resultText: rec.resultSummary ?? rec.result,
      latencyMs: Number(rec.latencyMs),
      decision: rec.decision,
      failed: rec.error === true || rec.success === false,
    }, redactOptions);
  });

  if (filterSynthetic && SYNTHETIC_MARKER.test(rawSample)) return null;
  let turnIndex = 0;
  for (const names of stepTools.values()) {
    session.turns.push({ turnIndex, toolCallCount: names.length, toolNames: names });
    turnIndex += 1;
  }
  return session;
}

async function readPilotSqliteDb(dbPath, sessionsById, redactOptions, filterSynthetic, warnings) {
  if (!existsSync(dbPath)) return 0;
  const DatabaseSync = await loadNodeSqlite();
  if (!DatabaseSync) {
    warnings.push('node:sqlite 不可用，已跳过 Pilot SQLite 读取');
    return 0;
  }
  let db;
  let loaded = 0;
  try {
    db = new DatabaseSync(dbPath, { readOnly: true });
    const sessionRows = db.prepare('SELECT id, workspace, status FROM sessions').all();
    const skippedIds = new Set();
    for (const row of sessionRows) {
      if (filterSynthetic && row.workspace && SYNTHETIC_MARKER.test(row.workspace)) {
        skippedIds.add(row.id);
        continue;
      }
      let session = sessionsById.get(row.id);
      if (!session) {
        session = createEmptySession('pilot', row.id, dbPath, 'inclusive');
        sessionsById.set(row.id, session);
        loaded += 1;
      }
      if (row.workspace) session.workspace = row.workspace;
      const status = String(row.status || '').toUpperCase();
      if (['FAILED', 'ERROR', 'ABORTED', 'CANCELLED', 'INTERRUPTED'].includes(status)) {
        session.abnormalEnd = true;
        session.abnormalReason = status.toLowerCase();
      }
    }

    const eventRows = db
      .prepare("SELECT session_id, type, payload FROM events WHERE type IN ('model.request', 'run.failed', 'run.cancelled', 'run.aborted') ORDER BY session_id, sequence")
      .all();
    for (const row of eventRows) {
      if (skippedIds.has(row.session_id)) continue;
      let session = sessionsById.get(row.session_id);
      if (!session) {
        session = createEmptySession('pilot', row.session_id, dbPath, 'inclusive');
        sessionsById.set(row.session_id, session);
        loaded += 1;
      }
      if (row.type !== 'model.request') {
        session.abnormalEnd = true;
        session.abnormalReason = row.type;
        continue;
      }
      try {
        const payload = JSON.parse(row.payload || '{}');
        const rep = payload.report || payload;
        const usage = rep.usage || {};
        const inputTokens = Number(usage.inputTokens || 0);
        const cachedTokens = Number(usage.cachedInputTokens || 0);
        const outputTokens = Number(usage.outputTokens || 0);
        if (rep.model && !session.model) session.model = String(rep.model);
        if (inputTokens > 0) {
          session.usage.requests += 1;
          session.usage.inputTokens += inputTokens;
          session.usage.cachedTokens += cachedTokens;
          session.usage.outputTokens += outputTokens;
        }
      } catch {
        // 忽略无法解析的 event payload。
      }
    }

    try {
      const msgRows = db
        .prepare("SELECT session_id, role, tool_calls FROM conversation_messages WHERE role = 'assistant' AND tool_calls IS NOT NULL AND tool_calls != '[]' ORDER BY session_id, seq")
        .all();
      const turnsBySession = new Map();
      for (const row of msgRows) {
        if (skippedIds.has(row.session_id)) continue;
        try {
          const calls = JSON.parse(row.tool_calls);
          if (Array.isArray(calls) && calls.length > 0) {
            if (!turnsBySession.has(row.session_id)) turnsBySession.set(row.session_id, []);
            turnsBySession.get(row.session_id).push(calls.map((tc) => tc.name || 'unknown'));
          }
        } catch {
          // 忽略格式异常的 tool_calls。
        }
      }
      for (const [sid, turns] of turnsBySession.entries()) {
        const session = sessionsById.get(sid);
        if (session) {
          session.turns = turns.map((toolNames, turnIndex) => ({
            turnIndex,
            toolCallCount: toolNames.length,
            toolNames,
          }));
        }
      }
    } catch {
      // 旧版数据库可能不含 conversation_messages 表，按降级处理。
    }
  } catch (error) {
    warnings.push(`Pilot SQLite 读取失败 (${redactPath(dbPath, redactOptions)}): ${error.message}`);
  } finally {
    if (db) {
      try {
        db.close();
      } catch {
        // 忽略关闭句柄异常。
      }
    }
  }
  return loaded;
}

async function discoverPilotSessions(pilotDirs, options, warnings) {
  const sessionsById = new Map();
  let filesScanned = 0;
  for (const dir of pilotDirs) {
    if (!existsSync(dir)) continue;
    const tracesDir = join(dir, 'traces');
    const jsonlFiles = existsSync(tracesDir)
      ? (await safeReaddir(tracesDir))
          .filter((entry) => entry.isFile() && entry.name.endsWith('.jsonl'))
          .map((entry) => join(tracesDir, entry.name))
          .sort()
      : [];
    const limited = options.maxFiles ? jsonlFiles.slice(0, options.maxFiles) : jsonlFiles;
    filesScanned += limited.length;
    const parsed = await runPool(limited, (file) =>
      parsePilotJsonlTrace(file, options.redactOptions, options.filterSynthetic),
    );
    for (const session of parsed) {
      if (session && !sessionsById.has(session.sessionId)) sessionsById.set(session.sessionId, session);
    }
    const dbPath = join(dir, 'pilot.db');
    if (existsSync(dbPath)) {
      filesScanned += 1;
      await readPilotSqliteDb(dbPath, sessionsById, options.redactOptions, options.filterSynthetic, warnings);
    }
  }
  const sessions = [...sessionsById.values()]
    .filter((s) => s.toolCalls.length > 0 || s.usage.requests > 0)
    .map((s) => finalizeSession(s, options.redactOptions));
  return { sessions, filesScanned, skippedFiles: 0 };
}

// ---------------- 2. Codex Adapter ----------------

async function parseCodexSession(filePath, isZst, zstdCommand, redactOptions) {
  const session = createEmptySession('codex', basename(filePath).replace(/\.(?:jsonl|zst)$/i, ''), filePath, 'inclusive');
  const pendingCalls = new Map();
  const turnCalls = [];
  let currentTurnTools = [];

  const flushTurn = () => {
    if (currentTurnTools.length > 0) {
      turnCalls.push(currentTurnTools);
      currentTurnTools = [];
    }
  };

  const handleRecord = (rec) => {
    if (rec.timestamp) {
      if (!session.startedAt) session.startedAt = rec.timestamp;
      session.endedAt = rec.timestamp;
    }
    const payload = rec.payload || {};
    if (rec.type === 'session_meta') {
      if (payload.id) {
        session.sessionId = String(payload.id);
        session.uuid = extractUuid(payload.id) || session.uuid;
      }
      if (payload.cwd) session.workspace = payload.cwd;
    } else if (rec.type === 'turn_context') {
      if (payload.cwd && !session.workspace) session.workspace = payload.cwd;
      if (payload.model && !session.model) session.model = String(payload.model);
    } else if (rec.type === 'token_usage_record' && payload.usage) {
      const usage = payload.usage;
      const inputTokens = Number(usage.input_tokens || 0);
      if (inputTokens > 0) {
        session.usage.requests += 1;
        session.usage.inputTokens += inputTokens;
        session.usage.cachedTokens += Number(usage.cached_input_tokens || 0);
        session.usage.outputTokens += Number(usage.output_tokens || 0);
      }
    } else if (rec.type === 'event_msg') {
      if (payload.type === 'token_count' && payload.info?.last_token_usage) {
        const usage = payload.info.last_token_usage;
        const inputTokens = Number(usage.input_tokens || 0);
        if (inputTokens > 0) {
          session.usage.requests += 1;
          session.usage.inputTokens += inputTokens;
          session.usage.cachedTokens += Number(usage.cached_input_tokens || 0);
          session.usage.outputTokens += Number(usage.output_tokens || 0);
        }
      } else if (['turn_aborted', 'task_aborted', 'error'].includes(payload.type)) {
        session.abnormalEnd = true;
        session.abnormalReason = String(payload.reason || payload.type);
      }
    } else if (rec.type === 'response_item') {
      if (payload.type === 'function_call' || payload.type === 'custom_tool_call') {
        const callId = payload.call_id || `call-${pendingCalls.size}`;
        const name = payload.name || 'unknown';
        currentTurnTools.push(name);
        pendingCalls.set(callId, {
          id: callId,
          name,
          args: payload.arguments ?? payload.input ?? '',
          startedMs: rec.timestamp ? Date.parse(rec.timestamp) : NaN,
        });
      } else if (payload.type === 'function_call_output' || payload.type === 'custom_tool_call_output') {
        flushTurn();
        const pending = pendingCalls.get(payload.call_id);
        const endMs = rec.timestamp ? Date.parse(rec.timestamp) : NaN;
        const latencyMs =
          pending && Number.isFinite(pending.startedMs) && Number.isFinite(endMs)
            ? Math.max(0, endMs - pending.startedMs)
            : null;
        if (pending) pendingCalls.delete(payload.call_id);
        recordToolCall(session, {
          id: payload.call_id,
          name: pending ? pending.name : 'unknown',
          args: pending ? pending.args : '',
          resultText: payload.output,
          latencyMs,
        }, redactOptions);
      } else if (payload.type === 'message') {
        flushTurn();
      }
    }
  };

  if (isZst) await forEachZstJsonlLine(filePath, zstdCommand, handleRecord);
  else await forEachJsonlLine(filePath, handleRecord);

  flushTurn();
  for (const leftover of pendingCalls.values()) {
    recordToolCall(session, { id: leftover.id, name: leftover.name, args: leftover.args, resultText: '' }, redactOptions);
  }
  session.turns = turnCalls.map((toolNames, turnIndex) => ({
    turnIndex,
    toolCallCount: toolNames.length,
    toolNames,
  }));
  return finalizeSession(session, redactOptions);
}

async function discoverCodexSessions(codexDir, options, warnings) {
  if (!existsSync(codexDir)) return { sessions: [], filesScanned: 0, skippedFiles: 0 };
  const allFiles = await walkFiles(codexDir, (name) => name.endsWith('.jsonl') || name.endsWith('.zst'), 6);
  const zstdCommand = options.zstdCommand || 'zstd';
  const hasZstd = allFiles.some((f) => f.endsWith('.zst')) ? checkZstdAvailable(zstdCommand) : false;

  const usableFiles = [];
  let skippedZst = 0;
  for (const file of allFiles) {
    if (file.endsWith('.zst') && !hasZstd) {
      skippedZst += 1;
      continue;
    }
    usableFiles.push(file);
  }
  if (skippedZst > 0) {
    warnings.push(`跳过 ${skippedZst} 个 Codex .zst 压缩会话（未检测到可执行 zstd 命令）`);
  }
  const limited = options.maxFiles ? usableFiles.slice(0, options.maxFiles) : usableFiles;
  const sessions = [];
  const results = await runPool(limited, async (file) => {
    try {
      return await parseCodexSession(file, file.endsWith('.zst'), zstdCommand, options.redactOptions);
    } catch (error) {
      warnings.push(`Codex 会话解析失败 (${redactPath(file, options.redactOptions)}): ${error.message}`);
      return null;
    }
  });
  for (const session of results) {
    if (session && (session.toolCalls.length > 0 || session.usage.requests > 0)) sessions.push(session);
  }
  return { sessions, filesScanned: limited.length, skippedFiles: skippedZst };
}

// ---------------- 3. Antigravity Adapter ----------------

async function parseAntigravityTranscript(filePath, redactOptions) {
  const parentName = basename(dirname(dirname(dirname(filePath))));
  const sessionId = extractUuid(filePath) || parentName || basename(filePath, '.jsonl');
  const session = createEmptySession('antigravity', sessionId, filePath, 'additive');
  let prevPlannerTs = NaN;
  let lastStatus = null;
  let turnIndex = 0;

  await forEachJsonlLine(filePath, (rec) => {
    const ts = rec.created_at ? Date.parse(rec.created_at) : NaN;
    if (rec.created_at) {
      if (!session.startedAt) session.startedAt = rec.created_at;
      session.endedAt = rec.created_at;
    }
    if (rec.model && !session.model) session.model = String(rec.model);
    if (rec.workspace && !session.workspace) session.workspace = String(rec.workspace);
    if (rec.status) lastStatus = String(rec.status).toUpperCase();

    const inputTokens = Number(rec.input_tokens ?? rec.usage?.input_tokens ?? 0);
    const cacheReadTokens = Number(rec.cache_read_tokens ?? rec.usage?.cache_read_tokens ?? 0);
    const outputTokens = Number(rec.output_tokens ?? rec.usage?.output_tokens ?? 0);
    if (inputTokens > 0 || cacheReadTokens > 0) {
      session.usage.requests += 1;
      session.usage.inputTokens += inputTokens;
      session.usage.cachedTokens += cacheReadTokens;
      session.usage.outputTokens += outputTokens;
    }

    if (Array.isArray(rec.tool_calls) && rec.tool_calls.length > 0) {
      const toolNames = [];
      for (const call of rec.tool_calls) {
        const name = call.name || call.tool || 'unknown';
        toolNames.push(name);
        const rawPath = extractFilePathFromArgs(call.args);
        if (rawPath && !session.workspace) {
          const wsMatch = String(rawPath).match(/^((?:\/Users|\/home)\/[^/]+\/[^/]+\/[^/]+|[A-Za-z]:[\\/][^\\/]+[\\/][^\\/]+)/);
          if (wsMatch) session.workspace = wsMatch[1];
        }
        const latencyMs = Number.isFinite(call.latency_ms)
          ? Number(call.latency_ms)
          : Number.isFinite(rec.latency_ms)
            ? Number(rec.latency_ms)
            : Number.isFinite(ts) && Number.isFinite(prevPlannerTs) && ts >= prevPlannerTs
              ? ts - prevPlannerTs
              : null;
        recordToolCall(session, {
          id: call.id || `${rec.step_index ?? turnIndex}-${toolNames.length}`,
          name,
          args: call.args ?? call.arguments,
          resultText: call.result ?? call.error ?? '',
          failed: call.error ? true : call.status === 'ERROR',
          latencyMs,
        }, redactOptions);
      }
      session.turns.push({ turnIndex, toolCallCount: toolNames.length, toolNames });
      turnIndex += 1;
      prevPlannerTs = ts;
    } else if (rec.type === 'TOOL_RESULT' || rec.type === 'tool_result') {
      const target = session.toolCalls[session.toolCalls.length - 1];
      if (target && (rec.status === 'ERROR' || rec.error || /^ERROR[:：]/i.test(String(rec.content || '')))) {
        target.failed = true;
        target.errorCategory = classifyToolError(target.canonicalType, rec.content || rec.error || '', null);
        target.resultPreview = clipPreview(rec.content || rec.error, redactOptions);
      }
    }
  });

  if (lastStatus && ['ERROR', 'FAILED', 'CANCELLED', 'ABORTED', 'INTERRUPTED'].includes(lastStatus)) {
    session.abnormalEnd = true;
    session.abnormalReason = lastStatus.toLowerCase();
  }
  return finalizeSession(session, redactOptions);
}

async function discoverAntigravitySessions(brainDir, options) {
  if (!existsSync(brainDir)) return { sessions: [], filesScanned: 0, skippedFiles: 0 };
  const files = [];
  const entries = await safeReaddir(brainDir);
  for (const entry of entries) {
    if (entry.isDirectory()) {
      const candidate = join(brainDir, entry.name, '.system_generated', 'logs', 'transcript.jsonl');
      if (existsSync(candidate)) files.push(candidate);
    } else if (entry.isFile() && entry.name.endsWith('.jsonl')) {
      files.push(join(brainDir, entry.name));
    }
  }
  files.sort();
  const limited = options.maxFiles ? files.slice(0, options.maxFiles) : files;
  const parsed = await runPool(limited, (file) => parseAntigravityTranscript(file, options.redactOptions));
  const sessions = parsed.filter((s) => s && (s.toolCalls.length > 0 || s.usage.requests > 0));
  return { sessions, filesScanned: limited.length, skippedFiles: 0 };
}

// ---------------- 4. Cursor & Grok Build Adapters (with UUID Deduplication) ----------------

async function findAgentTranscriptFiles(baseDir) {
  if (!existsSync(baseDir)) return [];
  const found = [];
  const topEntries = await safeReaddir(baseDir);
  for (const entry of topEntries) {
    const full = join(baseDir, entry.name);
    if (entry.isFile() && entry.name.endsWith('.jsonl')) {
      found.push(full);
    } else if (entry.isDirectory()) {
      const transcriptsDir = join(full, 'agent-transcripts');
      if (existsSync(transcriptsDir)) {
        const subFiles = await walkFiles(transcriptsDir, (name) => name.endsWith('.jsonl'), 3);
        found.push(...subFiles);
      } else if (entry.name === 'agent-transcripts') {
        const subFiles = await walkFiles(full, (name) => name.endsWith('.jsonl'), 3);
        found.push(...subFiles);
      }
    }
  }
  return found.sort();
}

async function parseCursorOrGrokTranscript(source, filePath, redactOptions) {
  const uuid = extractUuid(basename(filePath)) || extractUuid(dirname(filePath));
  const sessionId = uuid || basename(filePath, '.jsonl');
  const session = createEmptySession(source, sessionId, filePath, 'additive');
  session.uuid = uuid;

  const projectSlugMatch = filePath.match(/projects[\\/]([^\\/]+)[\\/]agent-transcripts/i);
  if (projectSlugMatch) session.workspace = projectSlugMatch[1];

  const callById = new Map();
  let turnIndex = 0;

  await forEachJsonlLine(filePath, (rec) => {
    if (rec.sessionId && !session.uuid) session.uuid = extractUuid(rec.sessionId);
    if (rec.model && !session.model) session.model = String(rec.model);
    if (rec.status && ['error', 'failed', 'aborted', 'cancelled'].includes(String(rec.status).toLowerCase())) {
      session.abnormalEnd = true;
      session.abnormalReason = String(rec.status).toLowerCase();
    }
    const usage = rec.usage || rec.message?.usage;
    if (usage) {
      const inputTokens = Number(usage.input_tokens || usage.inputTokens || 0);
      const cachedTokens = Number(usage.cache_read_input_tokens || usage.cache_read_tokens || usage.cached_input_tokens || 0);
      const cacheWriteTokens = Number(usage.cache_creation_input_tokens || 0);
      const outputTokens = Number(usage.output_tokens || usage.outputTokens || 0);
      if (inputTokens > 0 || cachedTokens > 0) {
        session.usage.requests += 1;
        session.usage.inputTokens += inputTokens;
        session.usage.cachedTokens += cachedTokens;
        session.usage.cacheWriteTokens += cacheWriteTokens;
        session.usage.outputTokens += outputTokens;
      }
    }
    const content = rec.message?.content;
    if (!Array.isArray(content)) return;

    const toolNames = [];
    for (const block of content) {
      if (block.type === 'tool_use') {
        const name = block.name || 'unknown';
        toolNames.push(name);
        const callId = block.id || `tu-${session.toolCalls.length}`;
        recordToolCall(session, {
          id: callId,
          name,
          args: block.input,
          resultText: '',
          latencyMs: Number.isFinite(block.latency_ms) ? Number(block.latency_ms) : null,
        }, redactOptions);
        callById.set(callId, session.toolCalls[session.toolCalls.length - 1]);
      } else if (block.type === 'tool_result') {
        const target = callById.get(block.tool_use_id);
        const text = typeof block.content === 'string' ? block.content : JSON.stringify(block.content || '');
        if (target) {
          const failed = block.is_error === true || isToolErrorText(target.name, target.canonicalType, text, false, null);
          if (failed) {
            target.failed = true;
            target.errorCategory = classifyToolError(target.canonicalType, text, null);
          }
          target.resultPreview = clipPreview(text, redactOptions);
        }
      }
    }
    if (toolNames.length > 0) {
      session.turns.push({ turnIndex, toolCallCount: toolNames.length, toolNames });
      turnIndex += 1;
    }
  });

  return finalizeSession(session, redactOptions);
}

/**
 * 对 Cursor 与 Grok Build 会话按 UUID 去重，保留信息更完整的一份。
 *
 * @example
 * const { sessions, deduplication } = deduplicateCursorGrokSessions(rawSessions);
 */
export function deduplicateCursorGrokSessions(sessions) {
  const byUuid = new Map();
  const keptNoUuid = [];
  let duplicateCount = 0;
  const droppedBySource = { cursor: 0, grok: 0 };

  for (const session of sessions) {
    const key = session.uuid || extractUuid(session.sessionId);
    if (!key) {
      keptNoUuid.push(session);
      continue;
    }
    const existing = byUuid.get(key);
    if (!existing) {
      byUuid.set(key, session);
      continue;
    }
    duplicateCount += 1;
    const score = (item) => item.toolCalls.length * 10 + item.turns.length + (item.source === 'cursor' ? 0.5 : 0);
    if (score(session) > score(existing)) {
      droppedBySource[existing.source] = (droppedBySource[existing.source] || 0) + 1;
      byUuid.set(key, session);
    } else {
      droppedBySource[session.source] = (droppedBySource[session.source] || 0) + 1;
    }
  }

  return {
    sessions: [...byUuid.values(), ...keptNoUuid],
    deduplication: { duplicateCount, droppedBySource },
  };
}

async function discoverCursorAndGrokSessions(cursorDir, grokDirs, enabledSources, options) {
  const rawSessions = [];
  let cursorFilesScanned = 0;
  let grokFilesScanned = 0;

  if (enabledSources.has('cursor')) {
    const files = await findAgentTranscriptFiles(cursorDir);
    const limited = options.maxFiles ? files.slice(0, options.maxFiles) : files;
    cursorFilesScanned = limited.length;
    const parsed = await runPool(limited, (file) =>
      parseCursorOrGrokTranscript('cursor', file, options.redactOptions),
    );
    for (const s of parsed) {
      if (s && (s.toolCalls.length > 0 || s.usage.requests > 0)) rawSessions.push(s);
    }
  }

  if (enabledSources.has('grok')) {
    const allGrokFiles = [];
    for (const dir of grokDirs) {
      allGrokFiles.push(...(await findAgentTranscriptFiles(dir)));
    }
    const uniqueFiles = [...new Set(allGrokFiles)].sort();
    const limited = options.maxFiles ? uniqueFiles.slice(0, options.maxFiles) : uniqueFiles;
    grokFilesScanned = limited.length;
    const parsed = await runPool(limited, (file) =>
      parseCursorOrGrokTranscript('grok', file, options.redactOptions),
    );
    for (const s of parsed) {
      if (s && (s.toolCalls.length > 0 || s.usage.requests > 0)) rawSessions.push(s);
    }
  }

  const { sessions, deduplication } = deduplicateCursorGrokSessions(rawSessions);
  return { sessions, cursorFilesScanned, grokFilesScanned, deduplication };
}

// ---------------- 5. OpenCode Adapter ----------------

async function discoverOpenCodeSessions(opencodeDirs, options, warnings) {
  const sessions = [];
  let filesScanned = 0;
  const DatabaseSync = await loadNodeSqlite();

  for (const dir of opencodeDirs) {
    if (!existsSync(dir)) continue;
    const dbPath = join(dir, 'opencode.db');
    if (existsSync(dbPath)) {
      filesScanned += 1;
      if (!DatabaseSync) {
        warnings.push('node:sqlite 不可用，已跳过 OpenCode SQLite 读取');
        continue;
      }
      let db;
      try {
        db = new DatabaseSync(dbPath, { readOnly: true });
        const limitClause = options.maxFiles ? ` LIMIT ${Number(options.maxFiles)}` : '';
        const sessionRows = db.prepare(`SELECT id, directory, time_created, time_updated FROM session ORDER BY time_updated DESC${limitClause}`).all();
        const sessionMap = new Map();
        for (const row of sessionRows) {
          const session = createEmptySession('opencode', row.id, dbPath, 'additive');
          session.workspace = row.directory || null;
          session.startedAt = row.time_created ? new Date(row.time_created).toISOString() : null;
          session.endedAt = row.time_updated ? new Date(row.time_updated).toISOString() : null;
          sessionMap.set(row.id, session);
        }

        const msgRows = db.prepare('SELECT id, session_id, data FROM message ORDER BY session_id, time_created').all();
        for (const row of msgRows) {
          const session = sessionMap.get(row.session_id);
          if (!session) continue;
          try {
            const data = JSON.parse(row.data || '{}');
            if (data.modelID && !session.model) session.model = String(data.modelID);
            if (data.error) {
              session.abnormalEnd = true;
              session.abnormalReason = String(data.error.name || data.error.message || 'error').slice(0, 80);
            }
            if (data.tokens) {
              const inputTokens = Number(data.tokens.input || 0);
              const cachedTokens = Number(data.tokens.cache?.read || 0);
              const cacheWriteTokens = Number(data.tokens.cache?.write || 0);
              const outputTokens = Number(data.tokens.output || 0);
              if (inputTokens > 0 || cachedTokens > 0) {
                session.usage.requests += 1;
                session.usage.inputTokens += inputTokens;
                session.usage.cachedTokens += cachedTokens;
                session.usage.cacheWriteTokens += cacheWriteTokens;
                session.usage.outputTokens += outputTokens;
              }
            }
          } catch {
            // 忽略异常 message JSON。
          }
        }

        const partRows = db.prepare("SELECT session_id, message_id, data FROM part WHERE data LIKE '%\"type\":\"tool\"%' ORDER BY session_id, time_created").all();
        const turnsBySessionMsg = new Map();
        for (const row of partRows) {
          const session = sessionMap.get(row.session_id);
          if (!session) continue;
          try {
            const data = JSON.parse(row.data || '{}');
            if (data.type !== 'tool') continue;
            const state = data.state || {};
            const startMs = Number(state.time?.start);
            const endMs = Number(state.time?.end);
            const latencyMs = Number.isFinite(startMs) && Number.isFinite(endMs) && endMs >= startMs ? endMs - startMs : null;
            const failed = state.status === 'error' || Boolean(state.error);
            const key = `${row.session_id}::${row.message_id}`;
            if (!turnsBySessionMsg.has(key)) turnsBySessionMsg.set(key, { sessionId: row.session_id, tools: [] });
            turnsBySessionMsg.get(key).tools.push(data.tool || 'unknown');
            recordToolCall(session, {
              id: data.callID,
              name: data.tool || 'unknown',
              args: state.input,
              resultText: state.error || state.output || '',
              failed,
              latencyMs,
            }, options.redactOptions);
          } catch {
            // 忽略异常 part JSON。
          }
        }

        const turnCounters = new Map();
        for (const entry of turnsBySessionMsg.values()) {
          const session = sessionMap.get(entry.sessionId);
          if (!session) continue;
          const turnIndex = turnCounters.get(entry.sessionId) || 0;
          turnCounters.set(entry.sessionId, turnIndex + 1);
          session.turns.push({ turnIndex, toolCallCount: entry.tools.length, toolNames: entry.tools });
        }

        for (const session of sessionMap.values()) {
          if (session.toolCalls.length > 0 || session.usage.requests > 0) {
            sessions.push(finalizeSession(session, options.redactOptions));
          }
        }
      } catch (error) {
        warnings.push(`OpenCode SQLite 读取失败 (${redactPath(dbPath, options.redactOptions)}): ${error.message}`);
      } finally {
        if (db) {
          try {
            db.close();
          } catch {
            // 忽略关闭异常。
          }
        }
      }
      break;
    }
  }
  return { sessions, filesScanned, skippedFiles: 0 };
}

// ---------------- 6. VS Code Chat Adapter ----------------

const UNSAFE_PATCH_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

function applyJsonlPatch(target, keyPath, value, kind) {
  if (!Array.isArray(keyPath) || keyPath.length === 0) return;
  if (keyPath.some((segment) => UNSAFE_PATCH_KEYS.has(String(segment)))) return;
  let cursor = target;
  for (let i = 0; i < keyPath.length - 1; i += 1) {
    const key = keyPath[i];
    if (cursor[key] === undefined || cursor[key] === null) {
      cursor[key] = typeof keyPath[i + 1] === 'number' ? [] : {};
    }
    cursor = cursor[key];
  }
  const leaf = keyPath[keyPath.length - 1];
  if (kind === 2 && Array.isArray(cursor[leaf]) && Array.isArray(value)) {
    cursor[leaf].push(...value);
  } else {
    cursor[leaf] = value;
  }
}

async function readVsCodeWorkspaceUri(chatFilePath) {
  const candidate = join(dirname(dirname(chatFilePath)), 'workspace.json');
  if (!existsSync(candidate)) return null;
  try {
    const parsed = JSON.parse(await readFile(candidate, 'utf8'));
    const raw = parsed.folder || parsed.workspace || null;
    if (!raw) return null;
    const decoded = decodeURIComponent(String(raw).replace(/^file:\/\//i, ''));
    return decoded.replace(/^\/(?=[A-Za-z]:\/)/, '');
  } catch {
    return null;
  }
}

async function parseVsCodeChatFile(filePath, redactOptions) {
  let snapshot = null;
  if (extname(filePath) === '.json') {
    snapshot = JSON.parse(await readFile(filePath, 'utf8'));
  } else {
    await forEachJsonlLine(filePath, (rec) => {
      if (rec.kind === 0 && rec.v && typeof rec.v === 'object') {
        snapshot = rec.v;
      } else if (snapshot && (rec.kind === 1 || rec.kind === 2) && Array.isArray(rec.k)) {
        applyJsonlPatch(snapshot, rec.k, rec.v, rec.kind);
      }
    });
  }
  if (!snapshot || typeof snapshot !== 'object') return null;

  const sessionId = String(snapshot.sessionId || basename(filePath, extname(filePath)));
  const session = createEmptySession('vscode', sessionId, filePath, 'inclusive');
  session.workspace = (await readVsCodeWorkspaceUri(filePath)) || snapshot.workspace || null;
  if (snapshot.creationDate) session.startedAt = new Date(snapshot.creationDate).toISOString();

  const requests = Array.isArray(snapshot.requests) ? snapshot.requests : [];
  let turnIndex = 0;
  for (const request of requests) {
    if (!request || typeof request !== 'object') continue;
    if (request.modelId && !session.model) session.model = String(request.modelId);
    if (request.result?.errorDetails) {
      session.abnormalEnd = true;
      session.abnormalReason = String(request.result.errorDetails.message || 'error').slice(0, 80);
    }
    const usage = request.result?.metadata?.usage || request.result?.usage;
    if (usage) {
      const inputTokens = Number(usage.promptTokens || usage.inputTokens || 0);
      const cachedTokens = Number(usage.cachedPromptTokens || usage.cachedInputTokens || 0);
      const outputTokens = Number(usage.completionTokens || usage.outputTokens || 0);
      if (inputTokens > 0) {
        session.usage.requests += 1;
        session.usage.inputTokens += inputTokens;
        session.usage.cachedTokens += cachedTokens;
        session.usage.outputTokens += outputTokens;
      }
    }

    const responseItems = Array.isArray(request.response) ? request.response : [];
    const toolNames = [];
    const elapsedMs = Number(request.result?.timings?.totalElapsed);
    for (const item of responseItems) {
      if (!item || typeof item !== 'object') continue;
      if (item.kind === 'toolInvocationSerialized' || item.kind === 'toolInvocation' || item.toolId) {
        const name = item.toolId || item.name || 'vscode_tool';
        toolNames.push(name);
        const isDenied = item.isConfirmed === false;
        const resultText =
          typeof item.resultDetails === 'string'
            ? item.resultDetails
            : JSON.stringify(item.resultDetails || item.pastTenseMessage || '');
        const failed = isDenied || Boolean(item.resultDetails?.isError) || item.isComplete === false;
        recordToolCall(session, {
          id: item.toolCallId || `vs-${session.toolCalls.length}`,
          name,
          args: item.toolSpecificData || item.invocationMessage || {},
          resultText,
          failed,
          decision: isDenied ? 'DENIED' : null,
          latencyMs: Number.isFinite(item.durationMs) ? Number(item.durationMs) : null,
        }, redactOptions);
      }
    }
    if (toolNames.length > 0) {
      session.turns.push({ turnIndex, toolCallCount: toolNames.length, toolNames });
      turnIndex += 1;
    } else if (Number.isFinite(elapsedMs) && elapsedMs > 0 && session.usage.requests === 0) {
      session.usage.requests += 1;
    }
  }
  return finalizeSession(session, redactOptions);
}

async function discoverVsCodeSessions(vscodeDir, options, warnings) {
  if (!existsSync(vscodeDir)) return { sessions: [], filesScanned: 0, skippedFiles: 0 };
  const files = [];
  const wsStorage = join(vscodeDir, 'workspaceStorage');
  if (existsSync(wsStorage)) {
    const wsEntries = await safeReaddir(wsStorage);
    for (const entry of wsEntries) {
      if (!entry.isDirectory()) continue;
      const chatDir = join(wsStorage, entry.name, 'chatSessions');
      if (!existsSync(chatDir)) continue;
      const chatEntries = await safeReaddir(chatDir);
      for (const chat of chatEntries) {
        if (chat.isFile() && (chat.name.endsWith('.json') || chat.name.endsWith('.jsonl'))) {
          files.push(join(chatDir, chat.name));
        }
      }
    }
  }
  const emptyWinDir = join(vscodeDir, 'globalStorage', 'emptyWindowChatSessions');
  if (existsSync(emptyWinDir)) {
    for (const entry of await safeReaddir(emptyWinDir)) {
      if (entry.isFile() && (entry.name.endsWith('.json') || entry.name.endsWith('.jsonl'))) {
        files.push(join(emptyWinDir, entry.name));
      }
    }
  }
  if (files.length === 0) {
    for (const entry of await safeReaddir(vscodeDir)) {
      if (entry.isFile() && (entry.name.endsWith('.json') || entry.name.endsWith('.jsonl'))) {
        files.push(join(vscodeDir, entry.name));
      }
    }
  }

  files.sort();
  const limited = options.maxFiles ? files.slice(0, options.maxFiles) : files;
  const sessions = [];
  const results = await runPool(limited, async (file) => {
    try {
      const info = await stat(file);
      if (info.size === 0) return null;
      return await parseVsCodeChatFile(file, options.redactOptions);
    } catch (error) {
      warnings.push(`VS Code Chat 解析失败 (${redactPath(file, options.redactOptions)}): ${error.message}`);
      return null;
    }
  });
  for (const session of results) {
    if (session && (session.toolCalls.length > 0 || session.usage.requests > 0)) sessions.push(session);
  }
  return { sessions, filesScanned: limited.length, skippedFiles: 0 };
}

/**
 * 只读发现并归一化 6 大 Agent 来源（Pilot、Codex、Antigravity、Cursor/Grok、OpenCode、VS Code Chat）。
 *
 * @example
 * const result = await discoverAndNormalizeTraces({ sources: ['pilot', 'codex'] });
 */
export async function discoverAndNormalizeTraces(options = {}) {
  const paths = resolveDefaultSourcePaths(options);
  const enabledSources = new Set(
    Array.isArray(options.sources) && options.sources.length > 0 ? options.sources : ALL_SOURCES,
  );
  const redactOptions = { homeDir: options.homeDir || homedir() };
  const filterSynthetic = options.filterSynthetic ?? !options.pilotDir;
  const sharedOpts = {
    maxFiles: options.maxFiles || 0,
    zstdCommand: options.zstdCommand || 'zstd',
    redactOptions,
    filterSynthetic,
  };
  const warnings = [];
  const sourceStats = {};
  const sessions = [];

  if (enabledSources.has('pilot')) {
    const res = await discoverPilotSessions(paths.pilotDirs, sharedOpts, warnings);
    sessions.push(...res.sessions);
    sourceStats.pilot = { sessions: res.sessions.length, filesScanned: res.filesScanned, skippedFiles: res.skippedFiles };
  }
  if (enabledSources.has('codex')) {
    const res = await discoverCodexSessions(paths.codexDir, sharedOpts, warnings);
    sessions.push(...res.sessions);
    sourceStats.codex = { sessions: res.sessions.length, filesScanned: res.filesScanned, skippedFiles: res.skippedFiles };
  }
  if (enabledSources.has('antigravity')) {
    const res = await discoverAntigravitySessions(paths.antigravityDir, sharedOpts);
    sessions.push(...res.sessions);
    sourceStats.antigravity = { sessions: res.sessions.length, filesScanned: res.filesScanned, skippedFiles: 0 };
  }
  let deduplication = { duplicateCount: 0, droppedBySource: { cursor: 0, grok: 0 } };
  if (enabledSources.has('cursor') || enabledSources.has('grok')) {
    const res = await discoverCursorAndGrokSessions(paths.cursorDir, paths.grokDirs, enabledSources, sharedOpts);
    sessions.push(...res.sessions);
    deduplication = res.deduplication;
    const cursorKept = res.sessions.filter((s) => s.source === 'cursor').length;
    const grokKept = res.sessions.filter((s) => s.source === 'grok').length;
    if (enabledSources.has('cursor')) {
      sourceStats.cursor = { sessions: cursorKept, filesScanned: res.cursorFilesScanned, skippedFiles: 0 };
    }
    if (enabledSources.has('grok')) {
      sourceStats.grok = { sessions: grokKept, filesScanned: res.grokFilesScanned, skippedFiles: 0 };
    }
  }
  if (enabledSources.has('opencode')) {
    const res = await discoverOpenCodeSessions(paths.opencodeDirs, sharedOpts, warnings);
    sessions.push(...res.sessions);
    sourceStats.opencode = { sessions: res.sessions.length, filesScanned: res.filesScanned, skippedFiles: 0 };
  }
  if (enabledSources.has('vscode')) {
    const res = await discoverVsCodeSessions(paths.vscodeDir, sharedOpts, warnings);
    sessions.push(...res.sessions);
    sourceStats.vscode = { sessions: res.sessions.length, filesScanned: res.filesScanned, skippedFiles: 0 };
  }

  return { sessions, sourceStats, deduplication, warnings };
}
