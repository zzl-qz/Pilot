import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { auditTracesDirectory, classifyTraceContent } from './trace-audit.mjs';

test('classifyTraceContent filters tiny, synthetic/temp, and low-tool sessions', () => {
  assert.equal(classifyTraceContent('short', 10, 5, 100).reason, 'tiny_file');
  const tempBody = 'C:\\Users\\demo\\AppData\\Local\\Temp\\pilot-test-123\n'.repeat(40);
  assert.equal(classifyTraceContent(tempBody, tempBody.length, 5, 100).reason, 'synthetic_or_temp');
  const fewTools = `${JSON.stringify({ tool: 'read_file', resultSummary: 'ok' })}\n`.repeat(3).padEnd(200, ' ');
  assert.equal(classifyTraceContent(fewTools, fewTools.length, 5, 100).reason, 'too_few_tools');
});

test('auditTracesDirectory computes edit, move_file, boilerplate, and repeated-read KPIs on real traces only', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pilot-trace-audit-unit-'));
  try {
    // 1. Synthetic trace must be filtered out
    const fakeLines = Array.from({ length: 8 }, () =>
      JSON.stringify({
        tool: 'edit_file',
        argsSummary: '{"path":"/tmp/pilot-e2e/foo.ts"}',
        resultSummary: 'ERROR: 未找到 old_string',
      }),
    ).join('\n');
    await writeFile(join(dir, 'ses_fake.jsonl'), fakeLines.padEnd(2000, ' '), 'utf8');

    // 2. Real trace with edits, move_file, command headers, and repeated reads
    const realEvents = [
      { tool: 'read_file', argsSummary: '{"path":"src/App.java"}', resultSummary: 'line1' },
      { tool: 'read_file', argsSummary: '{"path":"src/App.java"}', resultSummary: 'line1' },
      { tool: 'read_file', argsSummary: '{"path":"src/App.java"}', resultSummary: 'line1' },
      { tool: 'edit_file', argsSummary: '{"path":"src/App.java"}', resultSummary: '已修改 src/App.java' },
      {
        tool: 'edit_file',
        argsSummary: '{"path":"src/App.java"}',
        resultSummary: 'ERROR: edits[0] 匹配到多处（第 10、20 行）',
      },
      {
        tool: 'move_file',
        argsSummary: '{"source":"a.db","destination":"b.db"}',
        resultSummary: 'ERROR: 移动前请先读取源文件: a.db',
      },
      {
        tool: 'run_command',
        argsSummary: '{"command":"git status"}',
        resultSummary: '任务ID: cmd_1\n状态: COMPLETED\n退出码: 0\n输出:\nclean\n',
      },
    ];
    const realRaw = `${realEvents.map((e) => JSON.stringify(e)).join('\n')}\n${' '.repeat(1500)}`;
    await writeFile(join(dir, 'ses_real.jsonl'), realRaw, 'utf8');

    const report = await auditTracesDirectory(dir, { minTools: 5, minBytes: 500 });
    assert.equal(report.available, true);
    assert.equal(report.sessions.kept, 1);
    assert.equal(report.sessions.filtered, 1);
    assert.equal(report.sessions.filterReasons.synthetic_or_temp, 1);
    assert.equal(report.edits.total, 2);
    assert.equal(report.edits.failed, 1);
    assert.equal(report.edits.failureRatePct, 50);
    assert.equal(report.edits.errorBuckets.ambiguous_multi_match, 1);
    assert.equal(report.moveFile.total, 1);
    assert.equal(report.moveFile.failed, 1);
    assert.equal(report.repeatedReads.countGe3, 1);
    assert.equal(report.repeatedReads.top[0].file, 'App.java');
    assert.ok(report.commands.boilerplatePct > 0 && report.commands.boilerplatePct < 100);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});
