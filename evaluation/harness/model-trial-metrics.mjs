// 只保留计数与内部去重摘要。原始响应、工具实参和思考片段不进入报告。
import { createHash } from 'node:crypto';
import { setTimeout as pause } from 'node:timers/promises';

const quantity = n => Number.isSafeInteger(n) && n >= 0;
const finite = n => Number.isFinite(n) && n >= 0;

// 仅供临时后端的本地 API 使用。轮询和取历史共享速率，绝不重发审批、消息或模型调用。
export function localRequestGate(stats, now = Date.now, sleep = pause) {
  let nextRead = 0;
  stats.localReadRetries = 0;
  stats.localRetryWaitMs = 0;
  return async (method, send, deadline = 0) => {
    if (method !== 'GET') return send();
    const end = Math.min(deadline || Infinity, now() + 65000);
    for (let retry = 0; ; retry++) {
      if (now() < nextRead) await sleep(nextRead - now());
      if (now() >= end) throw Error('本地读请求等待超时');
      nextRead = now() + 350;
      const response = await send();
      if (response.status !== 429 || retry >= 6) return response;
      const hint = response.headers.get('Retry-After')?.trim();
      const delay = /^\d+$/.test(hint) ? Number(hint) * 1000 : Date.parse(hint) - now();
      const wait = finite(delay) ? Math.max(350, delay) : Math.min(30000, 1000 * 2 ** retry);
      if (now() + wait >= end) return response;
      await response.body?.cancel();
      stats.localReadRetries++;
      stats.localRetryWaitMs += wait;
      await sleep(wait);
    }
  };
}

export function finishWire(record, start, endReason) {
  if (record.endReason) return;
  record.endReason = endReason;
  record.durationMs = Math.round(performance.now() - start);
}
function stable(value) {
  if (Array.isArray(value)) return value.map(stable);
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.keys(value).sort().map(k => [k, stable(value[k])]));
  }
  return value;
}

function chunks(text) {
  if (text.trimStart().startsWith('{')) return [JSON.parse(text)];
  const data = text.split(/\r?\n/).filter(s => s.startsWith('data:')).map(s => s.slice(5).trim());
  const done = data.at(-1) === '[DONE]';
  if (done) data.pop();
  const frames = data.filter(Boolean).map(s => JSON.parse(s));
  // 部分客户端收到 finish_reason 和独立用量帧后会先关连接。缺 [DONE] 时两者都须完整收齐。
  if (!done && (!/\r?\n\r?\n$/.test(text) || !frames.some(f => f.choices?.[0]?.finish_reason)
    || !quantity(frames.at(-1)?.usage?.prompt_tokens) || !quantity(frames.at(-1)?.usage?.completion_tokens))) {
    throw Error('SSE 未完整结束');
  }
  return frames;
}

export function inspectWire(bytes) {
  try {
    const parts = chunks(bytes.toString('utf8'));
    const usage = parts.findLast(p => p.usage)?.usage;
    const tokens = usage?.prompt_tokens;
    const completion = usage?.completion_tokens;
    const reasoning = usage?.completion_tokens_details?.reasoning_tokens ?? usage?.reasoning_tokens;
    const hits = usage?.prompt_cache_hit_tokens ?? usage?.prompt_tokens_details?.cached_tokens;
    const misses = usage?.prompt_cache_miss_tokens;
    const validCache = quantity(tokens) && quantity(hits) && hits <= tokens
      && (misses === undefined || misses === tokens - hits);
    const calls = new Map();
    let text = false, hasMessage = false, malformed = 0;
    for (const part of parts) {
      const choice = part.choices?.[0];
      const message = choice?.delta ?? choice?.message;
      if (!message) continue;
      hasMessage = true;
      if (typeof message.content === 'string' && message.content.trim()) text = true;
      for (const [i, item] of (message.tool_calls ?? []).entries()) {
        const index = item.index ?? i;
        const call = calls.get(index) ?? { name: '', args: '' };
        call.name += item.function?.name ?? '';
        call.args += item.function?.arguments ?? '';
        calls.set(index, call);
      }
    }
    const fingerprints = [];
    for (const { name, args } of calls.values()) {
      try {
        const input = JSON.parse(args);
        if (!name || !input || typeof input !== 'object' || Array.isArray(input)) throw Error('格式不符');
        fingerprints.push(createHash('sha256').update(JSON.stringify([name, stable(input)])).digest('hex'));
      } catch {
        malformed++;
      }
    }
    return { observed: hasMessage, empty: hasMessage && !text && !calls.size, fingerprints, malformed,
      tokens: quantity(tokens) ? tokens : null,
      completion: quantity(completion) ? completion : null,
      reasoning: quantity(reasoning) && (!quantity(completion) || reasoning <= completion) ? reasoning : null,
      hits: validCache ? hits : null,
      cost: finite(usage?.cost) ? usage.cost : null,
      currency: /^[A-Z]{3}$/.test(usage?.currency) ? usage.currency : null };
  } catch {
    return { observed: false };
  }
}

// 只被动观察网关已有流量，统计失败不能中断或重试模型请求。
export function observeWire(response, record, start) {
  const parts = [];
  let size = 0, pending = '', settled = false;
  response.on('data', block => {
    record.firstByteMs ??= Math.round(performance.now() - start);
    size += block.length;
    if (size > 1024 * 1024) return;
    parts.push(block);
    if (record.firstToolDeltaMs != null || response.statusCode !== 200) return;
    const lines = (pending + block.toString('utf8')).split('\n');
    pending = lines.pop();
    for (const line of lines) {
      if (!line.startsWith('data:') || !line.includes('tool_calls')) continue;
      try {
        const calls = JSON.parse(line.slice(5)).choices?.[0]?.delta?.tool_calls;
        if (Array.isArray(calls) && calls.length) record.firstToolDeltaMs ??= Math.round(performance.now() - start);
      } catch { /* 未完整的增量不能用作时间证据。 */ }
    }
  });
  const finish = reason => {
    if (settled) return;
    settled = true;
    finishWire(record, start, response.statusCode === 200 ? reason : 'http_error');
    if (response.statusCode === 200 && size <= 1024 * 1024) Object.assign(record, inspectWire(Buffer.concat(parts)));
  };
  response.on('end', () => finish('completed'));
  response.on('aborted', () => finish('aborted'));
  response.on('close', () => finish('closed'));
}

export function latency(samples) {
  const values = samples.filter(finite).sort((a, b) => a - b);
  const percentile = p => values[Math.ceil(p * values.length) - 1] ?? null;
  return { observed: values.length, p50Ms: percentile(0.5), p95Ms: percentile(0.95) };
}

export function summarizeTrial(rows, reports = []) {
  const observed = rows.filter(r => r.observed);
  const cache = rows.filter(r => quantity(r.hits) && quantity(r.tokens));
  const inputs = cache.reduce((n, r) => n + r.tokens, 0);
  const hits = cache.reduce((n, r) => n + r.hits, 0);
  const ratio = inputs > 0 ? hits / inputs : null;
  const calls = observed.flatMap(r => r.fingerprints);
  const priced = rows.filter(r => finite(r.cost) && r.currency);
  const providerCost = priced.length && priced.length === rows.length
    && priced.every(r => r.currency === priced[0].currency)
    ? { total: priced.reduce((n, r) => n + r.cost, 0), currency: priced[0].currency } : null;
  const costs = reports.map(r => r?.cost);
  const estimatedCost = costs.length && costs.length === rows.length
    && costs.every(c => finite(c?.total) && c.currency && c.currency === costs[0].currency)
    ? { total: costs.reduce((n, c) => n + c.total, 0), currency: costs[0].currency } : null;
  const wireTimings = rows.map(r => ({ firstByteMs: r.firstByteMs ?? null, durationMs: r.durationMs ?? null,
    firstToolDeltaMs: r.firstToolDeltaMs ?? null, endReason: r.endReason ?? 'incomplete', observed: r.observed }));
  const total = field => rows.length && rows.every(r => quantity(r[field]))
    ? rows.reduce((sum, r) => sum + r[field], 0) : null;
  return { requests: rows.length, unobservedResponses: rows.length - observed.length, wireTimings,
    promptTokens: total('tokens'), completionTokens: total('completion'), reasoningTokens: total('reasoning'),
    firstToolDelta: latency(rows.map(r => r.firstToolDeltaMs)),
    emptyResponses: observed.length ? observed.filter(r => r.empty).length : null,
    // 同参复用包括修改后重跑同一验证命令，不能据此认定无进展。
    repeatedToolCalls: observed.length ? calls.length - new Set(calls).size : null,
    malformedToolCalls: observed.length ? observed.reduce((n, r) => n + r.malformed, 0) : null,
    cacheObservedRequests: cache.length, observedInputTokens: cache.length ? inputs : null,
    observedCachedInputTokens: cache.length ? hits : null,
    observedCacheHitRatio: ratio, cacheHitRatio: cache.length === rows.length ? ratio : null,
    providerCost, estimatedCost, firstByte: latency(rows.map(r => r.firstByteMs)),
    response: latency(rows.map(r => r.durationMs)), firstToken: latency(reports.map(r => r?.firstTokenMs)) };
}
