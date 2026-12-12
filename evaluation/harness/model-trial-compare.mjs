#!/usr/bin/env node
// node evaluation/harness/model-trial-compare.mjs A-single.json B-single.json A-long.json B-long.json
// 参数按任务成对传入，重复轮也须提供双方结果。仅适用于 model-trial.mjs 生成的定向小样本。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { latency } from './model-trial-metrics.mjs';

const conditions = ['model', 'provider', 'reasoningEffort', 'node', 'platform', 'harnessHash'];
const taskFields = ['taskId', 'task', 'taskHash', 'fixtureHash', 'requestLimit', 'timeoutSeconds', 'initial'];

function checkRow(row) {
  for (const key of ['jarHash', 'harnessHash', 'fixtureHash', 'taskHash']) {
    assert.match(row[key], /^[a-f0-9]{64}$/, key + ' 缺失或无效');
  }
  assert(row.permissionsVerified === true, '缺少工作区审批规则生效证据');
  assert(row.initial?.assertion && row.initial.exitCode === 1 && row.initial.tests > 0, '初始测试未确认失败');
  assert(Number.isSafeInteger(row.forwarded) && row.forwarded >= 0 && row.forwarded <= row.requestLimit, '请求计数无效');
  assert(Number.isSafeInteger(row.timeoutSeconds) && row.timeoutSeconds > 0, '执行时限无效');
  if (row.error) {
    assert.equal(row.success, false, '执行器出错时不能宣称成功');
    return;
  }
  assert.equal(row.metrics?.requests, row.forwarded, '网关与统计请求数不一致');
  assert(Number.isFinite(row.executionSeconds) && row.executionSeconds >= 0, '缺少实际执行时长');
  if (row.metrics.wireTimings) assert.equal(row.metrics.wireTimings.length, row.forwarded, '转发耗时样本数不符');
  const v = row.acceptance;
  assert.equal(row.acceptanceRan, v.tests > 0, '验收执行状态矛盾');
  const original = row.testsUnchanged === true && v.exitCode === 0 && v.tests === row.initial.tests && v.passed === v.tests;
  assert.equal(row.originalAcceptancePassed, original, '原始测试结果矛盾');
  const acceptance = original && row.changeScopePassed === true && row.behavior?.passed === true;
  assert.equal(row.acceptancePassed, acceptance, '独立行为验收结果矛盾');
  const scenario = row.traceObserved === true && row.evidence?.covered === true;
  assert.equal(row.scenarioCovered, scenario, '场景证据矛盾');
  const ended = row.terminalStatus === 'COMPLETED' && row.runOutcome === 'COMPLETED';
  const timedOut = row.timedOut === true || row.executionSeconds >= row.timeoutSeconds;
  assert.equal(row.success, ended && acceptance && scenario && !timedOut && row.budgetRejected === 0, '任务成功标记与终态或验收矛盾');
}

function sameConditions(a, b, fields) {
  for (const field of fields) {
    assert(a[field] !== undefined && a[field] !== null && a[field] !== '', field + ' 缺失');
    assert.deepEqual(a[field], b[field], field + ' 不同，不能合并对照');
  }
}

function cost(values) {
  if (!values.every(c => Number.isFinite(c?.total) && c.currency && c.currency === values[0].currency)) return null;
  return { currency: values[0].currency, total: values.reduce((n, c) => n + c.total, 0) };
}

function summarize(rows) {
  const count = field => rows.filter(r => r[field] === true).length;
  const sum = get => rows.every(r => Number.isFinite(get(r))) ? rows.reduce((n, r) => n + get(r), 0) : null;
  const requests = sum(r => r.forwarded);
  const covered = rows.filter(r => r.metrics?.cacheObservedRequests > 0);
  const inputs = covered.reduce((n, r) => n + r.metrics.observedInputTokens, 0);
  const hits = covered.reduce((n, r) => n + r.metrics.observedCachedInputTokens, 0);
  const observed = inputs > 0 ? hits / inputs : null;
  const cacheObservedRequests = sum(r => r.metrics?.cacheObservedRequests);
  const reports = rows.flatMap(r => r.modelRequestTrace ?? []);
  const timings = rows.flatMap(r => r.metrics?.wireTimings ?? []);
  const failed = timings.filter(t => t.endReason !== 'completed' && !t.observed);
  return { jarHash: rows[0].jarHash, trials: rows.length, successful: count('success'),
    originalTestsPassed: count('originalAcceptancePassed'), acceptancePassed: count('acceptancePassed'),
    scenarioCovered: count('scenarioCovered'), executorErrors: rows.filter(r => r.error).length,
    earlyCompletion: count('earlyCompletion'), unverifiedCompletion: count('unverifiedCompletion'),
    requests, budgetRejected: sum(r => r.budgetRejected), completedTools: sum(r => r.completedTools),
    toolErrors: sum(r => r.toolErrorCount), modelRetries: sum(r => r.modelRetryCount),
    unobservedResponses: sum(r => r.metrics?.unobservedResponses), emptyResponses: sum(r => r.metrics?.emptyResponses),
    repeatedToolCalls: sum(r => r.metrics?.repeatedToolCalls), malformedToolCalls: sum(r => r.metrics?.malformedToolCalls),
    cacheObservedRequests, observedCacheHitRatio: observed,
    observedCacheInputTokens: covered.length ? inputs : null, observedCacheReadTokens: covered.length ? hits : null,
    observedCacheMissTokens: covered.length ? inputs - hits : null,
    cacheHitRatio: requests > 0 && cacheObservedRequests === requests ? observed : null,
    providerCost: cost(rows.map(r => r.metrics?.providerCost)), estimatedCost: cost(rows.map(r => r.metrics?.estimatedCost)),
    executionSeconds: sum(r => r.executionSeconds), timedOut: count('timedOut'),
    promptTokens: sum(r => r.metrics?.promptTokens), completionTokens: sum(r => r.metrics?.completionTokens),
    reasoningTokens: sum(r => r.metrics?.reasoningTokens), firstToolDelta: latency(timings.map(t => t.firstToolDeltaMs)),
    localReadRetries: sum(r => r.localReadRetries), localRetryWaitMs: sum(r => r.localRetryWaitMs),
    retryScheduledMs: sum(r => r.retryScheduledMs), reportedRequests: reports.length,
    firstByte: latency(timings.map(t => t.firstByteMs)), wireWait: latency(timings.map(t => t.durationMs)),
    failedWireWait: latency(failed.map(t => t.durationMs)), reportedWireTimings: timings.length,
    firstToken: latency(reports.map(r => r.firstTokenMs)), request: latency(reports.map(r => r.durationMs)) };
}

export function compareTrials(pairs) {
  assert(pairs.length, '请至少传入一对运行记录');
  const seen = new Set(), byTask = new Map();
  const trials = [];
  for (const [a, b] of pairs) {
    assert(a && b, '每个任务都须同时提供 A、B 两份记录');
    assert.notEqual(a.jarHash, b.jarHash, '两个构建完全相同，不能作为不同构建对照');
    for (const row of [a, b]) {
      assert.equal(row.route, pairs[0][0].route, '请求路由不同，不能合并对照');
      assert(!row.invalidPayload, '模型请求不符合试验配置');
      checkRow(row);
      const fingerprint = JSON.stringify(row);
      assert(!seen.has(fingerprint), '不能把同一份记录重复计入样本');
      seen.add(fingerprint);
      sameConditions(pairs[0][0], row, conditions);
      sameConditions(byTask.get(row.taskId) ?? a, row, taskFields);
      byTask.set(row.taskId, row);
    }
    assert.equal(a.jarHash, pairs[0][0].jarHash, 'A 组混入多个构建');
    assert.equal(b.jarHash, pairs[0][1].jarHash, 'B 组混入多个构建');
    sameConditions(a, b, taskFields);
    trials.push({ task: a.task, taskHash: a.taskHash, fixtureHash: a.fixtureHash,
      requestLimit: a.requestLimit, timeoutSeconds: a.timeoutSeconds, A: a.success, B: b.success });
  }
  return { ...Object.fromEntries(conditions.map(k => [k, pairs[0][0][k]])), route: pairs[0][0].route,
    trials, A: summarize(pairs.map(p => p[0])), B: summarize(pairs.map(p => p[1])) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const files = process.argv.slice(2);
  assert(files.length && files.length % 2 === 0, '请按 A-1.json B-1.json A-2.json B-2.json 的顺序提供记录');
  const rows = await Promise.all(files.map(async f => JSON.parse(await readFile(f, 'utf8'))));
  const pairs = Array.from({ length: rows.length / 2 }, (_, i) => rows.slice(i * 2, i * 2 + 2));
  console.log(JSON.stringify(compareTrials(pairs), null, 2));
}
