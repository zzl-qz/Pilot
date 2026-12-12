#!/usr/bin/env node
// 离线统计已落库的单次请求。只读取 events 表的数字与分类，未知类别统一归入 other。
import assert from 'node:assert/strict';
import { DatabaseSync } from 'node:sqlite';
import { parseArgs } from 'node:util';

const { values } = parseArgs({ options: Object.fromEntries(
  ['db', 'provider', 'model', 'since', 'until'].map(key => [key, { type: 'string' }])) });
assert(values.db && values.provider && values.model, '须提供 --db、--provider、--model');
const since = values.since ? Date.parse(values.since) : 0;
const until = values.until ? Date.parse(values.until) : Number.MAX_SAFE_INTEGER;
assert(Number.isFinite(since) && Number.isFinite(until) && since < until, '时间区间无效');

const purposes = new Set(['main', 'compaction', 'subagent', 'browser', 'planning', 'execution',
  'code-review', 'adversarial-review', 'review', 'finalization']);
const changes = new Set(['initial', 'append_only', 'history_changed', 'tools_changed',
  'instructions_changed', 'model_changed']);
const total = { requests: 0, observed: 0 }, byPurpose = {}, byChange = {}, byPurposeAndChange = {};
const db = new DatabaseSync(values.db, { readOnly: true });
try {
  const query = db.prepare(`
    SELECT json_extract(payload, '$.report.purpose') AS purpose,
           json_extract(payload, '$.report.prefix.change') AS change,
           json_type(payload, '$.report.usage.cacheReadObserved') AS observed,
           json_extract(payload, '$.report.usage.inputTokens') AS input,
           json_extract(payload, '$.report.usage.cachedInputTokens') AS read
    FROM events
    WHERE type = 'model.request' AND json_valid(payload)
      AND json_extract(payload, '$.report.provider') = ?
      AND json_extract(payload, '$.report.model') = ?
      AND json_extract(payload, '$.report.startedAt') >= ?
      AND json_extract(payload, '$.report.startedAt') < ?`);
  for (const row of query.iterate(values.provider, values.model, since, until)) {
    const purpose = purposes.has(row.purpose) ? row.purpose : 'other';
    const change = changes.has(row.change) ? row.change : 'other';
    const categories = byPurposeAndChange[purpose] ??= {};
    const { input, read } = row;
    for (const group of [total, byPurpose[purpose] ??= {}, byChange[change] ??= {}, categories[change] ??= {}]) {
      group.requests = (group.requests ?? 0) + 1;
      group.observed ??= 0;
      if (row.observed !== 'true' || !Number.isSafeInteger(input) || input <= 0
        || !Number.isSafeInteger(read) || read < 0 || read > input) continue;
      group.observed++;
      group.input = (group.input ?? 0) + input;
      group.read = (group.read ?? 0) + read;
      group.missed = group.input - group.read;
      group.hitRatio = group.read / group.input;
      group.atLeast99 = (group.atLeast99 ?? 0) + Number(read / input >= 0.99);
    }
  }
} finally {
  db.close();
}
console.log(JSON.stringify({ total, byPurpose, byChange, byPurposeAndChange }, null, 2));
