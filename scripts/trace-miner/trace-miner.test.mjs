// 全合成夹具单测：覆盖 6 大 Adapter 归一化、Cursor/Grok UUID 去重、统一 Cache 口径、严格脱敏、回归导出与提交存活率。
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { describe, it } from 'node:test';
import {
  deduplicateCursorGrokSessions,
  discoverAndNormalizeTraces,
  resolveDefaultSourcePaths,
} from './adapters.mjs';
import { analyzeCommitSurvival } from './commit-survival.mjs';
import { computeUnifiedMetrics } from './metrics.mjs';
import { assertSafeExportDirectory, parseCliArgs, runTraceMiner } from './mine-traces.mjs';
import { containsSensitiveData, redactObject, redactPath, redactText } from './redact.mjs';

async function withTempDir(prefix, fn) {
  const dir = await mkdtemp(join(tmpdir(), prefix));
  try {
    return await fn(dir);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

function runGitChecked(cwd, args, envExtra = {}) {
  const res = spawnSync('git', args, {
    cwd,
    encoding: 'utf8',
    env: {
      ...process.env,
      GIT_AUTHOR_NAME: 'Pilot Test',
      GIT_AUTHOR_EMAIL: 'pilot-test@example.invalid',
      GIT_COMMITTER_NAME: 'Pilot Test',
      GIT_COMMITTER_EMAIL: 'pilot-test@example.invalid',
      ...envExtra,
    },
  });
  assert.equal(res.status, 0, `git ${args.join(' ')} failed: ${res.stderr}`);
  return res.stdout.trim();
}

describe('redact.mjs 严格安全脱敏', () => {
  it('彻底脱敏主流厂商密钥、Bearer/JWT/Cookie、私钥、内网口令、邮箱与三平台主目录路径', () => {
    const sample = [
      'openai=sk-proj-AbCdEf1234567890XyZ',
      'anthropic=sk-ant-api03-SecretToken9876543210',
      'google=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz1234',
      'github=ghp_1234567890abcdef1234567890abcdef1234',
      'githubPat=github_pat_11ABCDE1234567890_xyz',
      'Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3OCJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c',
      'Cookie: session_id=supersecretcookievalue999',
      '-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAtoken\n-----END RSA PRIVATE KEY-----',
      'postgres://admin:ProdPass123!@10.0.1.5:5432/orders',
      'jdbc:mysql://10.0.0.8:3306/srm?user=root&password=DbSecret99&useSSL=false',
      'contact=alice.wang@corp.example.com',
      'mac=/Users/alice/workspace/pilot-repo/src/Main.java',
      'linux=/home/bob/projects/service/index.ts',
      'win=C:\\Users\\charlie\\code\\app.mjs',
      'webhook=https://hooks.slack.com/services/T00000000/B00000000/XXXXXXXXXXXXXXXXXXXXXXXX',
    ].join('\n');

    const cleaned = redactText(sample, { homeDir: '/Users/alice' });
    assert.ok(!cleaned.includes('sk-proj-AbCdEf'));
    assert.ok(!cleaned.includes('sk-ant-api03'));
    assert.ok(!cleaned.includes('AIzaSyAbCdEf'));
    assert.ok(!cleaned.includes('ghp_1234567890'));
    assert.ok(!cleaned.includes('github_pat_11ABCDE'));
    assert.ok(!cleaned.includes('eyJhbGciOiJIUzI1NiJ9'));
    assert.ok(!cleaned.includes('supersecretcookievalue999'));
    assert.ok(cleaned.includes('[REDACTED_PRIVATE_KEY]'));
    assert.ok(!cleaned.includes('ProdPass123!'));
    assert.ok(!cleaned.includes('DbSecret99'));
    assert.ok(!cleaned.includes('alice.wang@corp.example.com'));
    assert.ok(cleaned.includes('[REDACTED_EMAIL]'));
    assert.ok(!cleaned.includes('/Users/alice'));
    assert.ok(!cleaned.includes('/home/bob'));
    assert.ok(!cleaned.includes('C:\\Users\\charlie'));
    assert.equal(containsSensitiveData(cleaned, { homeDir: '/Users/alice' }), false);

    assert.equal(redactPath('C:\\Users\\charlie\\repo\\a.ts'), '<HOME>/repo/a.ts');
    const obj = redactObject({ nested: { key: 'sk-1234567890abcdef', email: 'dev@test.io' } });
    assert.equal(obj.nested.email, '[REDACTED_EMAIL]');
    assert.ok(!obj.nested.key.includes('sk-123456'));
  });
});

describe('adapters.mjs + metrics.mjs 六大来源归一化、UUID 去重与统一指标口径', () => {
  it('跨平台默认路径解析兼容 darwin / win32 / linux', () => {
    const mac = resolveDefaultSourcePaths({ homeDir: '/Users/dev', platform: 'darwin', env: {}, cwd: '/repo' });
    assert.ok(mac.vscodeDir.includes('Library/Application Support/Code/User'));
    const win = resolveDefaultSourcePaths({
      homeDir: 'C:\\Users\\dev',
      platform: 'win32',
      env: { APPDATA: 'C:\\Users\\dev\\AppData\\Roaming', LOCALAPPDATA: 'C:\\Users\\dev\\AppData\\Local' },
      cwd: 'C:\\repo',
    });
    assert.ok(win.vscodeDir.includes('Code'));
    assert.ok(win.opencodeDirs.some((dir) => dir.includes('opencode')));
    const linux = resolveDefaultSourcePaths({
      homeDir: '/home/dev',
      platform: 'linux',
      env: { XDG_CONFIG_HOME: '/home/dev/.config', XDG_DATA_HOME: '/home/dev/.local/share' },
      cwd: '/repo',
    });
    assert.ok(linux.vscodeDir.includes('.config/Code/User'));
    assert.ok(linux.opencodeDirs.some((dir) => dir.includes('.local/share/opencode')));
  });

  it('端到端归一化 6 大来源、正确执行 Cursor/Grok UUID 去重与统一 KV Cache 口径计算', async () => {
    await withTempDir('pilot-trace-miner-all-', async (root) => {
      const fakeHome = join(root, 'fake-home');
      const pilotDir = join(root, 'pilot');
      const codexDir = join(root, 'codex');
      const agDir = join(root, 'antigravity');
      const cursorDir = join(root, 'cursor');
      const grokDir = join(root, 'grok');
      const opencodeDir = join(root, 'opencode');
      const vscodeDir = join(root, 'vscode');

      // 1. Pilot: pilot.db + traces/*.jsonl (inclusive cache: 7500 / 10000 = 75%)
      await mkdir(join(pilotDir, 'traces'), { recursive: true });
      await writeFile(
        join(pilotDir, 'traces', 'pilot-sess-1.jsonl'),
        [
          JSON.stringify({
            timestamp: '2026-12-20T10:00:00Z',
            sessionId: 'pilot-sess-1',
            runId: 'run-1',
            step: 1,
            callId: 'c1',
            name: 'edit_file',
            argsSummary: JSON.stringify({ path: `${fakeHome}/repo-a/App.java`, token: 'sk-1234567890abcdef' }),
            resultSummary: 'ERROR: 未找到 old_string，请先 read_file 核对行号',
            latencyMs: 120,
            decision: 'FAILED',
          }),
          JSON.stringify({
            timestamp: '2026-12-20T10:00:01Z',
            sessionId: 'pilot-sess-1',
            runId: 'run-1',
            step: 2,
            callId: 'c2',
            name: 'edit_file',
            argsSummary: JSON.stringify({ path: `${fakeHome}/repo-a/App.java` }),
            resultSummary: '已更新 App.java',
            latencyMs: 80,
            decision: 'EXECUTED',
          }),
          JSON.stringify({
            timestamp: '2026-12-20T10:00:02Z',
            sessionId: 'pilot-sess-1',
            runId: 'run-1',
            step: 3,
            callId: 'c3',
            name: 'edit_file',
            argsSummary: JSON.stringify({ path: `${fakeHome}/repo-a/Util.java` }),
            resultSummary: '已更新 Util.java',
            latencyMs: 60,
            decision: 'EXECUTED',
          }),
        ].join('\n'),
      );
      const pilotDb = new DatabaseSync(join(pilotDir, 'pilot.db'));
      pilotDb.exec(`
        CREATE TABLE sessions (id TEXT PRIMARY KEY, workspace TEXT, status TEXT);
        CREATE TABLE events (session_id TEXT, sequence INTEGER, type TEXT, payload TEXT);
        CREATE TABLE conversation_messages (session_id TEXT, seq INTEGER, role TEXT, content TEXT, tool_calls TEXT, tool_call_id TEXT);
      `);
      pilotDb.prepare('INSERT INTO sessions VALUES (?, ?, ?)').run('pilot-sess-1', `${fakeHome}/repo-a`, 'COMPLETED');
      pilotDb.prepare('INSERT INTO events VALUES (?, ?, ?, ?)').run(
        'pilot-sess-1',
        1,
        'model.request',
        JSON.stringify({
          report: { model: 'gpt-5', usage: { inputTokens: 10000, cachedInputTokens: 7500, outputTokens: 400 } },
        }),
      );
      pilotDb.prepare('INSERT INTO conversation_messages VALUES (?, ?, ?, ?, ?, ?)').run(
        'pilot-sess-1',
        1,
        'assistant',
        '',
        JSON.stringify([{ id: 'c1', name: 'edit_file' }, { id: 'c2', name: 'read_file' }]),
        null,
      );
      pilotDb.close();

      // 2. Codex: .jsonl + .zst (inclusive cache: 6000 / 10000 = 60%, plus abnormal end)
      await mkdir(join(codexDir, '2026', '12'), { recursive: true });
      await writeFile(
        join(codexDir, '2026', '12', 'rollout-1.jsonl'),
        [
          JSON.stringify({ type: 'session_meta', timestamp: '2026-12-20T11:00:00Z', payload: { id: 'codex-1', cwd: `${fakeHome}/repo-b` } }),
          JSON.stringify({ type: 'turn_context', timestamp: '2026-12-20T11:00:01Z', payload: { model: 'gpt-5-codex' } }),
          JSON.stringify({ type: 'response_item', timestamp: '2026-12-20T11:00:02Z', payload: { type: 'function_call', call_id: 'fc1', name: 'run_command', arguments: '{"cmd":"mvn test"}' } }),
          JSON.stringify({ type: 'response_item', timestamp: '2026-12-20T11:00:02Z', payload: { type: 'function_call', call_id: 'fc2', name: 'mcp__github__list_issues', arguments: '{}' } }),
          JSON.stringify({ type: 'response_item', timestamp: '2026-12-20T11:00:03Z', payload: { type: 'function_call_output', call_id: 'fc1', output: 'sandbox-exec: Operation not permitted\n退出码: 1' } }),
          JSON.stringify({ type: 'response_item', timestamp: '2026-12-20T11:00:03Z', payload: { type: 'function_call_output', call_id: 'fc2', output: 'ok' } }),
          JSON.stringify({ type: 'token_usage_record', timestamp: '2026-12-20T11:00:04Z', payload: { usage: { input_tokens: 10000, cached_input_tokens: 6000, output_tokens: 300 } } }),
          JSON.stringify({ type: 'event_msg', timestamp: '2026-12-20T11:00:05Z', payload: { type: 'turn_aborted', reason: 'user_cancelled' } }),
        ].join('\n'),
      );
      await writeFile(join(codexDir, '2026', '12', 'rollout-compressed.jsonl.zst'), 'fake-zst-bytes');

      // 3. Antigravity: additive cache: cache_read=8000, in=2000 -> 8000 / (2000 + 8000) = 80%
      const agUuid = '11111111-2222-3333-4444-555555555555';
      await mkdir(join(agDir, agUuid, '.system_generated', 'logs'), { recursive: true });
      await writeFile(
        join(agDir, agUuid, '.system_generated', 'logs', 'transcript.jsonl'),
        [
          JSON.stringify({
            step_index: 1,
            type: 'PLANNER_RESPONSE',
            status: 'DONE',
            created_at: '2026-12-20T12:00:00Z',
            model: 'gemini-3',
            input_tokens: 2000,
            cache_read_tokens: 8000,
            output_tokens: 500,
            tool_calls: [
              { name: 'read_file', args: { Path: `${fakeHome}/.agents/skills/check/SKILL.md` }, latency_ms: 40 },
              { name: 'edit_file', args: { Path: `${fakeHome}/repo-a/Main.java` }, latency_ms: 150 },
            ],
          }),
        ].join('\n'),
      );

      // 4. Cursor & Grok Build with shared UUID (must deduplicate!) + distinct Grok UUID
      const sharedUuid = 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee';
      const grokOnlyUuid = '99999999-8888-7777-6666-555555555555';
      await mkdir(join(cursorDir, 'Users-dev-repo-c', 'agent-transcripts', sharedUuid), { recursive: true });
      await writeFile(
        join(cursorDir, 'Users-dev-repo-c', 'agent-transcripts', sharedUuid, `${sharedUuid}.jsonl`),
        [
          JSON.stringify({
            role: 'assistant',
            message: {
              content: [
                { type: 'tool_use', id: 'tu1', name: 'StrReplace', input: { path: `${fakeHome}/repo-c/a.ts` } },
                { type: 'tool_result', tool_use_id: 'tu1', content: 'multiple matches found', is_error: true },
              ],
            },
          }),
        ].join('\n'),
      );
      await mkdir(join(grokDir, 'Users-dev-repo-c', 'agent-transcripts', sharedUuid), { recursive: true });
      await writeFile(
        join(grokDir, 'Users-dev-repo-c', 'agent-transcripts', sharedUuid, `${sharedUuid}.jsonl`),
        [
          JSON.stringify({
            role: 'assistant',
            message: {
              content: [{ type: 'tool_use', id: 'tu1', name: 'StrReplace', input: { path: `${fakeHome}/repo-c/a.ts` } }],
            },
          }),
        ].join('\n'),
      );
      await mkdir(join(grokDir, 'Users-dev-repo-d', 'agent-transcripts', grokOnlyUuid), { recursive: true });
      await writeFile(
        join(grokDir, 'Users-dev-repo-d', 'agent-transcripts', grokOnlyUuid, `${grokOnlyUuid}.jsonl`),
        [
          JSON.stringify({
            role: 'assistant',
            message: {
              content: [{ type: 'tool_use', id: 'tu2', name: 'Read', input: { path: `${fakeHome}/repo-d/b.ts` } }],
            },
          }),
        ].join('\n'),
      );

      // 5. OpenCode SQLite (additive cache: 7000 / (1000 + 7000 + 2000) = 70%)
      await mkdir(opencodeDir, { recursive: true });
      const ocDb = new DatabaseSync(join(opencodeDir, 'opencode.db'));
      ocDb.exec(`
        CREATE TABLE session (id TEXT PRIMARY KEY, directory TEXT, time_created INTEGER, time_updated INTEGER);
        CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT, time_created INTEGER, data TEXT);
        CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, session_id TEXT, time_created INTEGER, data TEXT);
      `);
      ocDb.prepare('INSERT INTO session VALUES (?, ?, ?, ?)').run('oc-1', `${fakeHome}/repo-e`, 1700000000000, 1700000010000);
      ocDb.prepare('INSERT INTO message VALUES (?, ?, ?, ?)').run(
        'm1',
        'oc-1',
        1700000001000,
        JSON.stringify({
          role: 'assistant',
          modelID: 'claude-sonnet',
          tokens: { input: 1000, output: 200, cache: { read: 7000, write: 2000 } },
        }),
      );
      ocDb.prepare('INSERT INTO part VALUES (?, ?, ?, ?, ?)').run(
        'p1',
        'm1',
        'oc-1',
        1700000002000,
        JSON.stringify({
          type: 'tool',
          tool: 'bash',
          callID: 'oc-c1',
          state: { status: 'completed', input: { command: 'ls' }, output: 'ok', time: { start: 1000, end: 1250 } },
        }),
      );
      ocDb.close();

      // 6. VS Code Chat (.jsonl delta format + sibling workspace.json)
      const vsChatDir = join(vscodeDir, 'workspaceStorage', 'ws-hash-1', 'chatSessions');
      await mkdir(vsChatDir, { recursive: true });
      await writeFile(
        join(vscodeDir, 'workspaceStorage', 'ws-hash-1', 'workspace.json'),
        JSON.stringify({ folder: `file://${fakeHome}/repo-f` }),
      );
      await writeFile(
        join(vsChatDir, 'vs-sess-1.jsonl'),
        [
          JSON.stringify({ kind: 0, v: { sessionId: 'vs-sess-1', creationDate: 1700000000000, requests: [] } }),
          JSON.stringify({
            kind: 2,
            k: ['requests'],
            v: [
              {
                requestId: 'r1',
                modelId: 'copilot/gpt-5',
                response: [
                  {
                    kind: 'toolInvocationSerialized',
                    toolId: 'replace_string_in_file',
                    toolCallId: 'vtc1',
                    isConfirmed: true,
                    durationMs: 90,
                    resultDetails: { isError: false },
                  },
                ],
                result: { metadata: { usage: { promptTokens: 5000, cachedPromptTokens: 2500, completionTokens: 100 } } },
              },
            ],
          }),
        ].join('\n'),
      );

      // Run discovery with missing zstd to verify graceful skip & warning
      const discovered = await discoverAndNormalizeTraces({
        pilotDir,
        codexDir,
        antigravityDir: agDir,
        cursorDir,
        grokDir,
        opencodeDir,
        vscodeDir,
        homeDir: fakeHome,
        zstdCommand: '__nonexistent_zstd_binary__',
      });

      // Verify all 6 sources (7 labels: pilot, codex, antigravity, cursor, grok, opencode, vscode)
      assert.equal(discovered.sourceStats.pilot.sessions, 1);
      assert.equal(discovered.sourceStats.codex.sessions, 1);
      assert.equal(discovered.sourceStats.codex.skippedFiles, 1);
      assert.ok(discovered.warnings.some((w) => w.includes('.zst')));
      assert.equal(discovered.sourceStats.antigravity.sessions, 1);
      assert.equal(discovered.sourceStats.cursor.sessions, 1);
      assert.equal(discovered.sourceStats.grok.sessions, 1);
      assert.equal(discovered.deduplication.duplicateCount, 1);
      assert.equal(discovered.deduplication.droppedBySource.grok, 1);
      assert.equal(discovered.sourceStats.opencode.sessions, 1);
      assert.equal(discovered.sourceStats.vscode.sessions, 1);

      const metrics = computeUnifiedMetrics(discovered.sessions);

      // Unified KV Cache hit rates by source
      assert.equal(metrics.bySource.pilot.kvCache.cacheHitRatePct, 75);
      assert.equal(metrics.bySource.codex.kvCache.cacheHitRatePct, 60);
      assert.equal(metrics.bySource.antigravity.kvCache.cacheHitRatePct, 80);
      assert.equal(metrics.bySource.opencode.kvCache.cacheHitRatePct, 70);
      assert.equal(metrics.bySource.vscode.kvCache.cacheHitRatePct, 50);
      // Overall: (7500 + 6000 + 8000 + 7000 + 2500) / (10000 + 10000 + 10000 + 10000 + 5000) = 31000 / 45000 = 68.89%
      assert.equal(metrics.overall.kvCache.cacheHitRatePct, 68.89);

      // Edit first-try hit rate:
      // Pilot: App.java failed then succeeded (0/1), Util.java succeeded first try (1/1) -> 50%
      assert.equal(metrics.bySource.pilot.edits.firstTryAttempts, 2);
      assert.equal(metrics.bySource.pilot.edits.firstTryHits, 1);
      assert.equal(metrics.bySource.pilot.edits.firstTryEditHitRatePct, 50);
      assert.equal(metrics.bySource.pilot.edits.errorBuckets.not_found_drift, 1);
      assert.equal(metrics.bySource.cursor.edits.errorBuckets.ambiguous_multi_match, 1);

      // Parallel tool batching
      assert.ok(metrics.overall.parallelism.avg_tools_per_turn > 1);
      assert.ok(metrics.overall.parallelism.parallel_turn_pct > 0);
      assert.equal(metrics.bySource.codex.parallelism.avg_tools_per_turn, 2);
      assert.equal(metrics.bySource.codex.parallelism.parallel_turn_pct, 100);

      // Abnormal end rate (1 of 7 sessions: codex)
      assert.equal(metrics.overall.abnormalEnd.abnormalSessions, 1);
      assert.equal(metrics.overall.abnormalEnd.totalSessions, 7);

      // Latency P50 / P95 & MCP / Skill distributions
      assert.ok(metrics.overall.latencyMs.samples >= 6);
      assert.ok(metrics.overall.latencyMs.p95 >= metrics.overall.latencyMs.p50);
      assert.equal(metrics.overall.distributions.topMcpServers[0].name, 'github');
      assert.equal(metrics.overall.distributions.topSkills[0].name, 'check');

      // Test --export-regression output & zero secret/PII leakage
      const exportDir = join(root, 'regression-out');
      const report = await runTraceMiner({
        pilotDir,
        codexDir,
        antigravityDir: agDir,
        cursorDir,
        grokDir,
        opencodeDir,
        vscodeDir,
        homeDir: fakeHome,
        exportRegression: true,
        exportDir,
        zstdCommand: '__nonexistent_zstd_binary__',
      });
      assert.ok(report.regressionExport.samplesCount >= 3);
      assert.ok(report.regressionExport.templatesCount >= 2);
      const samplesRaw = await readFile(join(exportDir, 'regression-samples.json'), 'utf8');
      const templatesRaw = await readFile(join(exportDir, 'eval-templates.json'), 'utf8');
      assert.equal(containsSensitiveData(samplesRaw, { homeDir: fakeHome }), false);
      assert.equal(containsSensitiveData(templatesRaw, { homeDir: fakeHome }), false);
      assert.ok(!samplesRaw.includes('sk-1234567890abcdef'));
    });
  });

  it('deduplicateCursorGrokSessions 独立验证：同 UUID 保留工具更全的一份', () => {
    const { sessions, deduplication } = deduplicateCursorGrokSessions([
      { source: 'grok', sessionId: '12345678-1234-1234-1234-123456789abc', uuid: '12345678-1234-1234-1234-123456789abc', toolCalls: [{}], turns: [{}] },
      { source: 'cursor', sessionId: '12345678-1234-1234-1234-123456789abc', uuid: '12345678-1234-1234-1234-123456789abc', toolCalls: [{}, {}], turns: [{}] },
    ]);
    assert.equal(sessions.length, 1);
    assert.equal(sessions[0].source, 'cursor');
    assert.equal(deduplication.duplicateCount, 1);
  });

  it('若宿主机存在 zstd，可流式解压读取 Codex .zst 会话', async (t) => {
    const probe = spawnSync('zstd', ['--version'], { stdio: 'ignore' });
    if (probe.error || probe.status !== 0) {
      t.skip('zstd not installed on host');
      return;
    }
    await withTempDir('pilot-zst-test-', async (root) => {
      const jsonlFile = join(root, 'session.jsonl');
      const zstFile = join(root, 'session.jsonl.zst');
      await writeFile(
        jsonlFile,
        [
          JSON.stringify({ type: 'session_meta', timestamp: '2026-12-20T09:00:00Z', payload: { id: 'zst-sess-1', cwd: '/tmp/ws' } }),
          JSON.stringify({ type: 'token_usage_record', timestamp: '2026-12-20T09:00:01Z', payload: { usage: { input_tokens: 4000, cached_input_tokens: 3000, output_tokens: 100 } } }),
        ].join('\n'),
      );
      const compress = spawnSync('zstd', ['-q', '-f', jsonlFile, '-o', zstFile]);
      assert.equal(compress.status, 0);
      await rm(jsonlFile);

      const discovered = await discoverAndNormalizeTraces({
        sources: ['codex'],
        codexDir: root,
        homeDir: root,
      });
      assert.equal(discovered.sessions.length, 1);
      assert.equal(discovered.sessions[0].sessionId, 'zst-sess-1');
      const metrics = computeUnifiedMetrics(discovered.sessions);
      assert.equal(metrics.overall.kvCache.cacheHitRatePct, 75);
    });
  });
});

describe('commit-survival.mjs 临时 Git 仓库存活率与返工率分析', () => {
  it('准确计算 Pilot 修改文件在后续 N 笔提交中的存活率、返工率与删除/回退计数', async () => {
    await withTempDir('pilot-commit-survival-', async (repoDir) => {
      runGitChecked(repoDir, ['init']);
      runGitChecked(repoDir, ['config', 'user.email', 'pilot-test@example.invalid']);
      runGitChecked(repoDir, ['config', 'user.name', 'Pilot Test']);

      // Commit 1: 初始基线
      await writeFile(join(repoDir, 'keep.txt'), 'v1\n');
      await writeFile(join(repoDir, 'rework.txt'), 'v1\n');
      await writeFile(join(repoDir, 'remove.txt'), 'v1\n');
      runGitChecked(repoDir, ['add', '.']);
      runGitChecked(repoDir, ['commit', '-m', 'init'], {
        GIT_AUTHOR_DATE: '2026-12-20T08:00:00Z',
        GIT_COMMITTER_DATE: '2026-12-20T08:00:00Z',
      });

      // Pilot trace 记录修改了 keep.txt / rework.txt / remove.txt（含失败的 edit 应被忽略）
      await mkdir(join(repoDir, '.pilot', 'traces'), { recursive: true });
      await writeFile(
        join(repoDir, '.pilot', 'traces', 'sess-1.jsonl'),
        [
          JSON.stringify({ timestamp: '2026-12-20T09:00:00Z', name: 'edit_file', argsSummary: JSON.stringify({ path: join(repoDir, 'keep.txt') }), decision: 'EXECUTED' }),
          JSON.stringify({ timestamp: '2026-12-20T09:00:01Z', name: 'edit_file', argsSummary: JSON.stringify({ path: 'rework.txt' }), decision: 'EXECUTED' }),
          JSON.stringify({ timestamp: '2026-12-20T09:00:02Z', name: 'write_file', argsSummary: JSON.stringify({ path: 'remove.txt' }), decision: 'EXECUTED' }),
          JSON.stringify({ timestamp: '2026-12-20T09:00:03Z', name: 'edit_file', argsSummary: JSON.stringify({ path: 'failed-ignored.txt' }), decision: 'FAILED' }),
        ].join('\n'),
      );

      // Commit 2: Pilot 改动落地
      await writeFile(join(repoDir, 'keep.txt'), 'v2-pilot\n');
      await writeFile(join(repoDir, 'rework.txt'), 'v2-pilot\n');
      await writeFile(join(repoDir, 'remove.txt'), 'v2-pilot\n');
      runGitChecked(repoDir, ['add', 'keep.txt', 'rework.txt', 'remove.txt']);
      const landingSha = runGitChecked(repoDir, ['commit', '-m', 'pilot changes'], {
        GIT_AUTHOR_DATE: '2026-12-20T09:01:00Z',
        GIT_COMMITTER_DATE: '2026-12-20T09:01:00Z',
      });
      assert.ok(landingSha);
      const landingCommitHash = runGitChecked(repoDir, ['rev-parse', 'HEAD']);

      // Commit 3: 人工返工 rework.txt
      await writeFile(join(repoDir, 'rework.txt'), 'v3-human-fix\n');
      runGitChecked(repoDir, ['add', 'rework.txt']);
      runGitChecked(repoDir, ['commit', '-m', 'rework file'], {
        GIT_AUTHOR_DATE: '2026-12-20T09:05:00Z',
        GIT_COMMITTER_DATE: '2026-12-20T09:05:00Z',
      });

      // Commit 4: 删除 remove.txt
      await rm(join(repoDir, 'remove.txt'));
      runGitChecked(repoDir, ['add', '-A', 'remove.txt']);
      runGitChecked(repoDir, ['commit', '-m', 'delete file'], {
        GIT_AUTHOR_DATE: '2026-12-20T09:10:00Z',
        GIT_COMMITTER_DATE: '2026-12-20T09:10:00Z',
      });

      // Commit 5: 无关文件提交
      await writeFile(join(repoDir, 'other.txt'), 'unrelated\n');
      runGitChecked(repoDir, ['add', 'other.txt']);
      runGitChecked(repoDir, ['commit', '-m', 'unrelated'], {
        GIT_AUTHOR_DATE: '2026-12-20T09:15:00Z',
        GIT_COMMITTER_DATE: '2026-12-20T09:15:00Z',
      });

      // 自动落地 commit 识别模式
      const report = await analyzeCommitSurvival({ repoPath: repoDir, windowCommits: 5 });
      assert.equal(report.available, true);
      assert.equal(report.trackedFiles, 3);
      assert.equal(report.survivedFiles, 1);
      assert.equal(report.reworkedFiles, 2);
      assert.equal(report.deletedOrRevertedFiles, 1);
      assert.equal(report.survivalRatePct, 33.33);
      assert.equal(report.reworkRatePct, 66.67);
      const byPath = Object.fromEntries(report.files.map((item) => [item.path, item]));
      assert.equal(byPath['keep.txt'].survived, true);
      assert.equal(byPath['rework.txt'].survived, false);
      assert.equal(byPath['rework.txt'].reworkCommits, 1);
      assert.equal(byPath['remove.txt'].deleted, true);

      // 显式 --since 模式
      const sinceReport = await analyzeCommitSurvival({
        repoPath: repoDir,
        windowCommits: 1,
        sinceCommit: landingCommitHash,
      });
      // 只看 landing 后第 1 笔提交（仅改了 rework.txt，未删 remove.txt）
      assert.equal(sinceReport.survivedFiles, 2);
      assert.equal(sinceReport.reworkedFiles, 1);
      assert.equal(sinceReport.survivalRatePct, 66.67);
    });
  });

  it('非 Git 目录优雅返回 unavailable 且不抛错', async () => {
    await withTempDir('pilot-non-git-', async (dir) => {
      const report = await analyzeCommitSurvival({ repoPath: dir });
      assert.equal(report.available, false);
      assert.equal(report.reason, 'not_a_git_repository');
    });
  });
});

describe('mine-traces.mjs 安全导出门禁与 CLI 参数解析', () => {
  it('拒绝向受 Git 追踪的目录导出回归样本，允许 .pilot-eval/ 与仓外目录', async () => {
    await withTempDir('pilot-export-guard-', async (repoDir) => {
      runGitChecked(repoDir, ['init']);
      await writeFile(join(repoDir, '.gitignore'), '.pilot-eval/\n');
      await mkdir(join(repoDir, 'tracked-dir'), { recursive: true });
      await writeFile(join(repoDir, 'tracked-dir', 'a.txt'), 'hi\n');
      runGitChecked(repoDir, ['add', '.gitignore', 'tracked-dir/a.txt']);
      runGitChecked(repoDir, ['commit', '-m', 'init']);

      assert.throws(
        () => assertSafeExportDirectory(join(repoDir, 'tracked-dir'), repoDir),
        /受 Git 追踪的目录/,
      );
      // 拦截 Git 仓库根目录本身（'.' 或 repoDir）
      assert.throws(
        () => assertSafeExportDirectory('.', repoDir),
        /受 Git 追踪的目录/,
      );
      assert.throws(
        () => assertSafeExportDirectory(repoDir, repoDir),
        /受 Git 追踪的目录/,
      );
      // 拦截从仓外 cwd 指向 Git 仓内受追踪子目录（含尚不存在的新子目录）
      await withTempDir('pilot-outside-cwd-', async (outsideDir) => {
        assert.throws(
          () => assertSafeExportDirectory(join(repoDir, 'tracked-dir'), outsideDir),
          /受 Git 追踪的目录/,
        );
        assert.throws(
          () => assertSafeExportDirectory(join(repoDir, 'new-tracked-sub', 'out'), outsideDir),
          /受 Git 追踪的目录/,
        );
        assert.doesNotThrow(() =>
          assertSafeExportDirectory(join(outsideDir, 'safe-out'), outsideDir),
        );
      });
      assert.doesNotThrow(() =>
        assertSafeExportDirectory(join(repoDir, '.pilot-eval', 'trace-flywheel'), repoDir),
      );
    });
  });

  it('VS Code Windows file:///C:/... URI 不残留前导斜杠且 JSONL patch 防原型污染', async () => {
    await withTempDir('pilot-vscode-win-uri-', async (root) => {
      const chatDir = join(root, 'workspaceStorage', 'win-ws', 'chatSessions');
      await mkdir(chatDir, { recursive: true });
      await writeFile(
        join(root, 'workspaceStorage', 'win-ws', 'workspace.json'),
        JSON.stringify({ folder: 'file:///C:/Users/alice/projects/demo' }),
      );
      await writeFile(
        join(chatDir, 'sess.jsonl'),
        [
          JSON.stringify({ kind: 0, v: { sessionId: 'vs-win-1', requests: [] } }),
          JSON.stringify({ kind: 1, k: ['__proto__', 'polluted'], v: 'yes' }),
          JSON.stringify({
            kind: 2,
            k: ['requests'],
            v: [{ response: [{ kind: 'toolInvocationSerialized', toolId: 'read_file', isConfirmed: true }] }],
          }),
        ].join('\n'),
      );

      const discovered = await discoverAndNormalizeTraces({
        sources: ['vscode'],
        vscodeDir: root,
        homeDir: 'C:\\Users\\alice',
      });
      assert.equal(discovered.sessions.length, 1);
      assert.equal(discovered.sessions[0].workspace, '<HOME>/projects/demo');
      assert.equal(({}).polluted, undefined);
    });
  });

  it('正确解析 CLI 参数', () => {
    const opts = parseCliArgs([
      '--sources', 'pilot,codex',
      '--export-regression',
      '--commit-survival',
      '--window', '15',
      '--max-files', '50',
      '--json',
    ]);
    assert.deepEqual(opts.sources, ['pilot', 'codex']);
    assert.equal(opts.exportRegression, true);
    assert.equal(opts.commitSurvival, true);
    assert.equal(opts.windowCommits, 15);
    assert.equal(opts.maxFiles, 50);
    assert.equal(opts.json, true);
  });

  it('CLI 入口支持 --help 与子进程 --commit-survival --json 执行', async () => {
    const cliPath = join(process.cwd(), 'scripts', 'trace-miner', 'mine-traces.mjs');
    const helpRes = spawnSync(process.execPath, [cliPath, '--help'], { encoding: 'utf8' });
    assert.equal(helpRes.status, 0);
    assert.ok(helpRes.stdout.includes('--export-regression'));
    assert.ok(helpRes.stdout.includes('--commit-survival'));

    await withTempDir('pilot-cli-smoke-', async (dir) => {
      const cliRes = spawnSync(process.execPath, [cliPath, '--commit-survival', '--repo', dir, '--json'], {
        encoding: 'utf8',
      });
      assert.equal(cliRes.status, 0);
      const parsed = JSON.parse(cliRes.stdout);
      assert.equal(parsed.commitSurvival.available, false);
      assert.equal(parsed.commitSurvival.reason, 'not_a_git_repository');
    });
  });
});
