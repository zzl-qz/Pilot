import test from 'node:test';
import assert from 'node:assert/strict';
import { latestThreadChecks, rerunFailedText, stripView } from '../src/lib/verification/strip.js';

const evidence = (over = {}) => ({
  id: 'val_1', sessionId: 's1', runId: 'r1', candidateHash: 'abc123def456',
  files: ['src/a.js', 'src/b.js'], checks: ['node --test → 通过'],
  status: 'passed', environmentFingerprint: 'win|amd64', source: 'run',
  recordedAt: '2026-11-16T10:00:00Z', ...over
});

const view = (report, recent = []) => ({ report, recent });

test('没跑过或还没加载时不显示，避免把空状态说成没有证据', () => {
  assert.equal(stripView(null, false).visible, false);
  assert.equal(stripView(undefined, true).visible, false, '未加载 ≠ 未验证');
  assert.equal(stripView(null, true).visible, false);
});

test('这一轮还在跑时不显示验证结论', () => {
  const sv = stripView(view({ current: false, code: 'no_evidence', reason: '还没有任何校验证据', latest: null }), true, true);
  assert.equal(sv.visible, false);
});

test('通过且有当前证据时显示已验证，不要求重新验证', () => {
  const sv = stripView(view({ current: true, code: 'ok', reason: '', latest: evidence() }), true);
  assert.equal(sv.visible, true);
  assert.equal(sv.label, '已验证');
  assert.equal(sv.tone, 'ok');
  assert.equal(sv.needsRerun, false);
  assert.match(sv.facts.join(' '), /node --test/);
});

test('证据过期要单独一档，并提示可以重新验证', () => {
  const sv = stripView(view({
    current: false, code: 'stale_candidate', reason: '最近一次校验针对的是旧产物，代码已变化', latest: evidence()
  }), true);
  assert.equal(sv.label, '证据已过期');
  assert.equal(sv.tone, 'stale');
  assert.equal(sv.needsRerun, true);
  assert.match(sv.detail, /旧产物/);
  // 与「未验证」必须是两种不同呈现
  const unverified = stripView(view({ current: false, code: 'no_evidence', reason: '', latest: null }), true);
  assert.notEqual(sv.tone, unverified.tone);
  assert.notEqual(sv.label, unverified.label);
});

test('校验被跳过时不说成没通过', () => {
  const skipped = stripView(view({ current: false, code: 'skipped', reason: '这一轮没有跑完校验', latest: evidence({ status: 'skipped', checks: [] }) }), true);
  assert.equal(skipped.label, '还没校验完');
  assert.equal(skipped.tone, 'muted');
  assert.equal(skipped.needsRerun, true);
  assert.doesNotMatch(skipped.detail, /没有通过/);
});

test('校验失败与账本异常各有自己的说法', () => {
  const failed = stripView(view({ current: false, code: 'failed', reason: '', latest: evidence({ status: 'failed' }) }), true);
  assert.equal(failed.label, '校验未通过');
  assert.equal(failed.tone, 'error');

  const degraded = stripView(view({ current: false, code: 'storage_degraded', reason: '账本写入失败', latest: null }), true);
  assert.equal(degraded.label, '证据不可核对');
  assert.equal(degraded.needsRerun, false, '账本坏了，重跑也拿不到可信结论');
  assert.match(degraded.detail, /账本写入失败/);
});

test('没有证据时如实说未验证，并给出依据为空', () => {
  const sv = stripView(view({ current: false, code: 'no_evidence', reason: '还没有任何校验证据', latest: null }), true);
  assert.equal(sv.label, '未验证');
  assert.equal(sv.tone, 'muted');
  assert.equal(sv.needsRerun, true);
  assert.deepEqual(sv.facts, []);
});

test('失败时给出可原样重跑的命令，退出码为 0 的不算失败', () => {
  const sv = stripView(view({
    current: false, code: 'failed', reason: '',
    latest: evidence({
      status: 'failed',
      checks: [
        'mvnw -B -ntp -pl pilot-server -am test -Dtest=A,B -DfailIfNoTests=false → exit 1',
        'node --test → exit 0',
        'mvnw spotless:check → exit 1 / 1200ms'
      ]
    })
  }), true);
  assert.deepEqual(sv.failedCommands, [
    'mvnw -B -ntp -pl pilot-server -am test -Dtest=A,B -DfailIfNoTests=false',
    'mvnw spotless:check'
  ]);
  const text = rerunFailedText(sv.failedCommands);
  assert.match(text, /原样重跑/);
  assert.match(text, /-DfailIfNoTests=false/);
  assert.doesNotMatch(text, /node --test/);
});

test('历史记录中的空测试和过期结果保留重新验证入口，报告失败仅提供可辨认的验证命令', () => {
  const fallback = (...checks) => stripView(view({ current: false, code: 'no_evidence', latest: null }), true,
    false, latestThreadChecks([{ type: 'result', checks }]));
  const skipped = fallback('mvn test → NO_TESTS（未执行有效用例，进程退出码 0）');
  assert.equal(skipped.visible, true);
  assert.equal(skipped.needsRerun, true);
  assert.match(skipped.detail, /未执行有效用例/);
  const stale = fallback('npm test → STALE（验证期间源码发生变化）');
  assert.equal(stale.tone, 'stale');
  assert.equal(stale.needsRerun, true);
  const failed = fallback('npm test → TEST_REPORT_FAILED（测试报告未通过，进程退出码 0）',
    'git push origin demo → exit 1', 'npm test && npm publish → exit 1',
    'npm run deploy → exit 1', 'mvn test deploy → exit 1');
  assert.equal(failed.tone, 'error');
  assert.deepEqual(failed.failedCommands, ['npm test']);
  const missing = fallback('node --test → CHANGE_TRACKING_INCOMPLETE');
  assert.equal(missing.needsRerun, true);
  assert.notEqual(missing.tone, 'ok');
});

test('仅运行测试未编辑文件时，未执行用例仍能重新验证，纯问答保持安静', () => {
  const latest = latestThreadChecks([{ type: 'result', checks: ['npm test → NO_TESTS（未执行有效用例，进程退出码 0）'] }]);
  const nothingChanged = view({ current: false, code: 'no_changes', latest: null });
  assert.equal(stripView(nothingChanged, true, false, []).visible, false);
  const skipped = stripView(nothingChanged, true, false, latest);
  assert.equal(skipped.visible, true);
  assert.equal(skipped.needsRerun, true);
  assert.match(skipped.detail, /未执行有效用例/);
  const recorded = stripView(view({ current: false, code: 'skipped', reason: '这一轮没有跑完校验',
    latest: evidence({ status: 'skipped', checks: latest.map(item => item.raw) }) }), true);
  assert.match(recorded.detail, /未执行有效用例/);
});

test('没有可解析的失败命令时不编造重跑命令', () => {
  const sv = stripView(view({
    current: false, code: 'failed', reason: '',
    latest: evidence({ status: 'failed', checks: ['node --test → 通过'] })
  }), true);
  assert.deepEqual(sv.failedCommands, []);
});

test('依据里放可核对的东西：检查命令、覆盖文件数、记录时间', () => {
  const sv = stripView(view({ current: true, code: 'ok', reason: '', latest: evidence() }), true);
  const joined = sv.facts.join(' ');
  assert.match(joined, /node --test → 通过/);
  assert.match(joined, /覆盖文件 2 个/);
  assert.match(joined, /记录时间/);

  // 没有记录检查命令时要说出来，不能留空让人以为是「不需要检查」
  const noChecks = stripView(view({ current: true, code: 'ok', reason: '', latest: evidence({ checks: [] }) }), true);
  assert.match(noChecks.facts.join(' '), /没有记录任何检查命令/);

  // 文件很多时不铺满，截断并标省略
  const many = stripView(view({
    current: true, code: 'ok', reason: '',
    latest: evidence({ files: ['a', 'b', 'c', 'd', 'e', 'f', 'g'] })
  }), true);
  assert.match(many.facts.join(' '), /覆盖文件 7 个/);
  assert.match(many.facts.join(' '), /…/);
});

test('历史会话已有检查记录而账本返回 no_evidence 时不得误报「未验证 · 还没有任何校验证据」', () => {
  const mixedRows = [
    { type: 'user', text: '修复测试并跑全套检查' },
    {
      type: 'result',
      tone: 'ok',
      title: '完成',
      detail: '已执行 21 项检查',
      changedFiles: [{ path: 'a.ts', adds: 1, dels: 0 }],
      runIds: ['r1'],
      checks: [
        ...Array.from({ length: 12 }, (_, idx) => `npm run check-${idx} -> exit 0`),
        ...Array.from({ length: 9 }, (_, idx) => `npm run fail-${idx} -> exit 1`)
      ]
    }
  ];
  const latest = latestThreadChecks(mixedRows);
  assert.equal(latest.length, 21);

  const failedReconciled = stripView(
    view({ current: false, code: 'no_evidence', reason: '还没有任何校验证据', latest: null }),
    true,
    false,
    latest
  );
  assert.equal(failedReconciled.visible, true);
  assert.equal(failedReconciled.label, '校验未通过');
  assert.notEqual(failedReconciled.label, '未验证');
  assert.equal(failedReconciled.tone, 'error');
  assert.match(failedReconciled.detail, /9\/21/);
  assert.equal(failedReconciled.failedCommands?.length, 9);

  // 全通过但缺账本哈希的历史会话：收口隐藏，绝不弹出「还没有任何校验证据」
  const passOnlyRows = [
    { type: 'user', text: '跑检查' },
    {
      type: 'result',
      tone: 'ok',
      title: '完成',
      detail: null,
      changedFiles: [],
      runIds: ['r2'],
      checks: ['npm test -> exit 0', 'npm run build -> exit 0']
    }
  ];
  const passHidden = stripView(
    view({ current: false, code: 'no_evidence', reason: '还没有任何校验证据', latest: null }),
    true,
    false,
    latestThreadChecks(passOnlyRows)
  );
  assert.equal(passHidden.visible, false);

  // 新的一轮在上一轮检查之后又提出修改但本轮 0 检查：不得跨 user 消息复用旧检查记录，仍保留未验证提醒
  const newerTurnNoChecks = latestThreadChecks([
    ...passOnlyRows,
    { type: 'user', text: '再改一下入口文件' },
    { type: 'result', tone: 'ok', title: '已改', detail: null, changedFiles: [{ path: 'x.ts', adds: 2, dels: 0 }], runIds: ['r3'] }
  ]);
  assert.deepEqual(newerTurnNoChecks, []);
  const stillUnverified = stripView(
    view({ current: false, code: 'no_evidence', reason: '还没有任何校验证据', latest: null }),
    true,
    false,
    newerTurnNoChecks
  );
  assert.equal(stillUnverified.visible, true);
  assert.equal(stillUnverified.label, '未验证');
});
