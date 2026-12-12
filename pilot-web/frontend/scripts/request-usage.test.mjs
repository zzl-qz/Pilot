import assert from 'node:assert/strict';
import test from 'node:test';
import { cacheBreakdown, formatCache, formatCost, formatCompactSessionCost, totalCost, requestContext, groupRequests } from '../src/lib/request-usage.js';
import { EVENT_TYPES } from '../src/event-types.js';
import { applyEvent, initialThread } from '../src/thread-reducer.js';

test('手动压缩单独计费，实时及历史回放都保留本轮用量、缓存命中和自动压缩开销', () => {
  for (const live of [true, false]) {
    const draft = { thread: initialThread(), ui: {}, timeline: [], pendingInputs: [], queue: [], agents: {} };
    let sequence = 0;
    const send = (type, payload, runId = 'run_a') =>
      applyEvent(draft, { sequence: ++sequence, type, runId, payload }, { live });
    send('run.started', { input: '修复任务' });
    send('model.request', { report: { id: 'main', purpose: 'main', cost: { total: 0.10 } } });
    send('model.request', { report: { id: 'auto', purpose: 'compaction', cost: { total: 0.02 } } });
    send('run.usage', { inputTokens: 500, modelRequests: 2, details: {
      observedCacheRequests: 2, observedCacheInputTokens: 500, cacheReadTokens: 400, pricedRequests: 2, costs: { USD: 0.12 }
    } });
    send('run.completed', { summary: '已完成' });
    const before = structuredClone(draft.runUsage);
    const manual = { id: 'manual', purpose: 'compaction', cost: { total: 0.01 } };
    send('model.request', { report: manual }, 'compact_x');
    send('model.request', { report: manual }, 'compact_x');
    send('run.usage', { inputTokens: 100, modelRequests: 1, details: {
      observedCacheRequests: 1, observedCacheInputTokens: 100, cacheReadTokens: 0, pricedRequests: 1, costs: { USD: 0.01 }
    } }, 'compact_x');
    send('context.compacted', { coveredMessages: 2, summary: '摘要' }, 'compact_x');
    assert.deepEqual(draft.runUsage, before);
    assert.equal(draft.latestContextReport, null);
    assert.equal(draft.requestReports.length, 3);
    assert.deepEqual(draft.thread.rows.find(row => row.type === 'turn').requests.map(report => report.id), ['main', 'auto']);
    assert.equal(formatCache(draft.runUsage.details), '80%');
    assert.equal(formatCompactSessionCost(draft.runUsage, draft.requestReports), 'USD 0.12');
    assert.equal(formatCompactSessionCost(null, draft.requestReports), 'USD 0.12');
    assert.equal(formatCompactSessionCost(null, draft.requestReports.slice(-1)), null);
    assert.deepEqual(groupRequests(draft.requestReports).map(g => [g.purpose, totalCost(g)]), [
      ['main', 'USD 0.1'], ['compaction', 'USD 0.02'], ['manual-compaction', 'USD 0.01']
    ]);
    assert.equal(manual.purpose, 'compaction');
  }
});

test('cache coverage distinguishes missing, actual zero and weighted totals', () => {
  assert.equal(formatCache({ inputTokens: 100, cachedInputTokens: 0 }), '—');
  assert.equal(formatCache({ inputTokens: 100, cachedInputTokens: 0, cacheReadObserved: true }), '0%');
  assert.equal(formatCache({ inputTokens: 100, cachedInputTokens: 70, cacheReadObserved: true }), '70%');
  assert.equal(formatCache({ observedCacheRequests: 2, observedCacheInputTokens: 1000, cacheReadTokens: 800, inputTokens: 10000 }), '80%');
  assert.equal(formatCache({ inputTokens: 0, cachedInputTokens: 0, cacheReadObserved: true }), '—');
  assert.equal(formatCache({ inputTokens: 10000, cachedInputTokens: 9999, cacheReadObserved: true }), '99.99%');
  assert.equal(formatCache({ inputTokens: 1e9, cachedInputTokens: 1e9 - 1, cacheReadObserved: true }), '>99.99%');
  assert.equal(formatCache({ inputTokens: 1e9, cachedInputTokens: 1e9, cacheReadObserved: true }), '100%');
  assert.equal(formatCache({ inputTokens: 200, cachedInputTokens: 201, cacheReadObserved: true }), '—');
  assert.equal(formatCache({ inputTokens: 200, cachedInputTokens: null, cacheReadObserved: true }), '—');
  assert.match(cacheBreakdown({ observedCacheRequests: 1, observedCacheInputTokens: 99, cacheReadTokens: 80, inputTokens: 431 }), /输入 99 tokens，命中 80，未命中 19/);
  assert.equal(formatCache({ observedCacheRequests: 1, inputTokens: 100, cacheReadTokens: 20 }), '—');
  assert.ok(EVENT_TYPES.includes('model.request'));
});
test('money never turns unknown into free and never sums different currencies', () => {
  assert.equal(formatCost(null), '—'); assert.equal(formatCost(-1), '—'); assert.equal(formatCost(0), 'USD 0');
  assert.equal(formatCost(0.0000001), 'USD <0.000001');
  assert.equal(totalCost({ pricedRequests: 2, costs: { USD: 0.01, CNY: 0.02 } }), 'USD 0.01 · CNY 0.02');
  assert.equal(totalCost({ pricedRequests: 0, costs: {} }), '—');
});
test('composition sums real parts while preserving unknown capacity and attachment caveat', () => {
  const report = { context: { parts: [{ category: 'system', tokens: 10 }, { category: 'tools', tokens: 20 }], attachments: 2 } };
  assert.equal(requestContext({ limitTokens: 100 }, report).percent, 30);
  assert.equal(requestContext({ limitTokens: 1 }, report).percent, null);
  assert.equal(requestContext({}, report).attachments, 2);
  assert.equal(requestContext({ usedTokens: 10, limitTokens: 100 }, null).fromRequest, false);
});

test('request groups count requests, preserve failures and never infer agent counts', () => {
  const reports = Array.from({ length: 16 }, (_, i) => ({ id: `r${i}`, purpose: i < 10 ? 'main' : 'subagent', status: i === 15 ? 'failed' : 'completed' }));
  const groups = groupRequests([...reports, reports[15]]);
  assert.deepEqual(groups.map(g => [g.purpose, g.reports.length, g.failed]), [['main', 10, 0], ['subagent', 6, 1]]);
  assert.equal(groups[1].agentCount, undefined);
  assert.equal(groups[1].pricedRequests, 0);
});

test('group prices preserve zero, partial coverage and separate currencies', () => {
  const costs = [null, {}, { total: '' }, { total: -1 }, { total: Infinity }, { currency: 'USD', total: 0 }, { currency: 'USD', total: 0.02 }, { currency: 'CNY', total: 0.5 }];
  const [group] = groupRequests(costs.map((cost, i) => ({ id: `r${i}`, purpose: 'subagent', cost })));
  assert.equal(group.pricedRequests, 3);
  assert.equal(totalCost(group), 'USD 0.02 · CNY 0.5');
});

test('按模型请求区分浏览器、复核与规划执行，不把重放的请求重复计费', () => {
  const purposes = ['main', 'planning', 'execution', 'subagent', 'browser', 'compaction', 'code-review', 'adversarial-review', 'review', 'finalization'];
  const reports = purposes.map((purpose, id) => ({ id: String(id), purpose, cost: { total: '0.04', currency: 'USD' } }));
  const groups = groupRequests([...reports, ...reports]);
  assert.deepEqual(groups.map(g => g.purpose), purposes);
  assert.ok(groups.every(g => g.pricedRequests === 1 && g.costs.USD === 0.04));
});

test('empty, unknown purpose and old records without ids remain safe', () => {
  assert.deepEqual(groupRequests([]), []);
  const groups = groupRequests([null, { purpose: 'future' }, { purpose: '__proto__' }, { purpose: 'main' }]);
  assert.deepEqual(groups.map(g => [g.purpose, g.reports.length]), [['main', 1], ['other', 2]]);
});
