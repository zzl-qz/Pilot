#!/usr/bin/env node
/**
 * Pilot 本地 soak 脚本：按并发持续打只读接口，报告延迟分位与错误率。
 *
 * 用法：
 *   node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
 *
 * 只打 /api/health、/api/sessions、/api/projects、/api/settings，不创建会话、不改配置；
 * 适合在开发机上跑几分钟做冒烟，也可以把 --seconds 调到 28800 做长稳观察。
 */
import { performance } from 'node:perf_hooks';

const args = new Map();
for (let i = 2; i < process.argv.length; i += 2) {
  args.set(process.argv[i], process.argv[i + 1]);
}
const base = (args.get('--base') || 'http://127.0.0.1:9999').replace(/\/$/, '');
const seconds = Math.max(1, Number(args.get('--seconds') || 30));
const concurrency = Math.max(1, Number(args.get('--concurrency') || 4));
const endpoints = ['/api/health', '/api/sessions', '/api/projects', '/api/settings'];

const latencies = [];
const errors = new Map();
let requests = 0;
const deadline = performance.now() + seconds * 1000;

async function worker(index) {
  let cursor = 0;
  while (performance.now() < deadline) {
    const path = endpoints[(cursor + index) % endpoints.length];
    cursor += 1;
    const started = performance.now();
    try {
      const response = await fetch(base + path, { headers: { Accept: 'application/json' } });
      await response.arrayBuffer();
      if (!response.ok) {
        errors.set(`${path} ${response.status}`, (errors.get(`${path} ${response.status}`) || 0) + 1);
      } else {
        latencies.push(performance.now() - started);
      }
    } catch (error) {
      const key = `${path} ${error?.code || 'fetch-error'}`;
      errors.set(key, (errors.get(key) || 0) + 1);
    }
    requests += 1;
  }
}

function quantile(sorted, ratio) {
  if (sorted.length === 0) return 0;
  return sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * ratio))];
}

const startedAt = new Date().toISOString();
await Promise.all(Array.from({ length: concurrency }, (_, index) => worker(index)));
latencies.sort((left, right) => left - right);
const totalErrors = [...errors.values()].reduce((sum, value) => sum + value, 0);
const report = {
  startedAt,
  base,
  seconds,
  concurrency,
  requests,
  ok: latencies.length,
  errors: totalErrors,
  errorBreakdown: Object.fromEntries(errors),
  latencyMs: {
    p50: Math.round(quantile(latencies, 0.5)),
    p95: Math.round(quantile(latencies, 0.95)),
    p99: Math.round(quantile(latencies, 0.99)),
    max: Math.round(latencies[latencies.length - 1] || 0)
  }
};
console.log(JSON.stringify(report, null, 2));
process.exit(totalErrors === 0 ? 0 : 1);
