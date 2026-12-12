import type { CacheMetrics, ContextStatus, RequestReport, RequestGroup } from '../types/runtime.js';
/** 缓存命中率只用有观测的请求作分母，未知数据不补零。 */
export function cacheCounts(value: CacheMetrics | null | undefined) {
  if (!value) return null;
  const observed = value.observedCacheRequests != null
    ? Number(value.observedCacheRequests) > 0 : value.cacheReadObserved === true;
  const aggregate = value.observedCacheRequests != null;
  const total = aggregate ? value.observedCacheInputTokens : value.inputTokens;
  const read = aggregate ? value.cacheReadTokens : value.cachedInputTokens;
  if (!observed || total == null || read == null || !String(read).trim()) return null;
  const input = Number(total), cached = Number(read);
  if (!Number.isSafeInteger(input) || input <= 0 || !Number.isSafeInteger(cached) || cached < 0 || cached > input) return null;
  return { input, cached, missed: input - cached };
}

export function cacheRatio(value: CacheMetrics | null | undefined) {
  const counts = cacheCounts(value);
  return counts ? counts.cached / counts.input : null;
}

export function formatCache(value: CacheMetrics | null | undefined) {
  const ratio = cacheRatio(value);
  if (ratio == null) return '—';
  if (ratio === 1) return '100%';
  if (ratio > 0 && ratio < 0.0005) return '<0.1%';
  const percent = ratio * 100;
  if (percent >= 99.95) return percent > 99.99 ? '>99.99%' : percent.toFixed(2) + '%';
  return percent.toFixed(1).replace(/\.0$/, '') + '%';
}

export function cacheBreakdown(value: CacheMetrics | null | undefined) {
  const counts = cacheCounts(value);
  if (!counts) return '端点未提供完整缓存用量';
  const { input, cached, missed } = counts;
  return `已观测输入 ${input.toLocaleString()} tokens，命中 ${cached.toLocaleString()}，未命中 ${missed.toLocaleString()}`;
}

export function formatCost(value: unknown, currency = 'USD') {
  if (value == null || value === '' || !Number.isFinite(Number(value)) || Number(value) < 0) return '—';
  const amount = Number(value);
  if (amount > 0 && amount < 0.000001) return `${currency} <0.000001`;
  return `${currency} ${amount.toLocaleString('en-US', { maximumFractionDigits: 6 })}`;
}

export function totalCost(details: Partial<RequestGroup> | null | undefined) {
  const costs = Object.entries(details?.costs || {});
  return Number(details?.pricedRequests) > 0 && costs.length
    ? costs.map(([currency, amount]) => formatCost(amount, currency)).join(' · ') : '—';
}

export const MANUAL_COMPACTION = 'manual-compaction';

/** 优先读取本轮用量，缺失时汇总本轮已计价请求，手动压缩单独列在明细中。 */
export function formatCompactSessionCost(
  runUsage: { details?: Partial<RequestGroup> | null } | null | undefined,
  requestReports: readonly (RequestReport | null | undefined)[] = [],
): string | null {
  const fromDetails = totalCost(runUsage?.details);
  if (fromDetails !== '—') return fromDetails;
  if (!requestReports.length) return null;
  const groups = groupRequests(requestReports);
  let pricedRequests = 0;
  const costs: Record<string, number> = {};
  for (const group of groups) {
    if (group.purpose === MANUAL_COMPACTION) continue;
    pricedRequests += group.pricedRequests;
    for (const [currency, amount] of Object.entries(group.costs)) {
      costs[currency] = (costs[currency] || 0) + amount;
    }
  }
  if (pricedRequests <= 0) return null;
  const summary = totalCost({ pricedRequests, costs });
  return summary === '—' ? null : summary;
}

export const REQUEST_PURPOSES: Record<string, string> = {
  main: '主任务', planning: '规划', execution: '执行', subagent: '子代理', browser: '浏览器',
  compaction: '上下文压缩', [MANUAL_COMPACTION]: '手动压缩',
  'code-review': '代码复核', 'adversarial-review': '对抗复核', review: '核验', finalization: '收尾'
};

/** 按请求用途归类，不能用子代理请求次数推算智能体个数。未知价格不记为零，不混加币种。 */
export function groupRequests(reports: readonly (RequestReport | null | undefined)[] = []) {
  const groups = new Map<string, RequestGroup>(), seen = new Set<string>();
  for (const report of reports) {
    if (!report || (report.id && seen.has(report.id))) continue;
    if (report.id) seen.add(report.id);
    const purpose = Object.hasOwn(REQUEST_PURPOSES, report.purpose ?? '') ? report.purpose! : 'other';
    if (!groups.has(purpose)) groups.set(purpose, { purpose, reports: [], failed: 0, pricedRequests: 0, costs: {} });
    const group = groups.get(purpose)!;
    group.reports.push(report);
    if (report.status === 'failed') group.failed++;
    const amount = report.cost?.total, currency = report.cost?.currency || 'USD';
    if (amount != null && amount !== '' && Number.isFinite(Number(amount)) && Number(amount) >= 0) {
      group.pricedRequests++;
      group.costs[currency] = (group.costs[currency] || 0) + Number(amount);
    }
  }
  return [...Object.keys(REQUEST_PURPOSES), 'other'].flatMap(key => groups.has(key) ? [groups.get(key)!] : []);
}

export function requestContext(status: ContextStatus | null | undefined, report: RequestReport | null | undefined) {
  const parts = Array.isArray(report?.context?.parts) ? report.context.parts.filter(p => Number(p.tokens) > 0) : [];
  const used = parts.length ? parts.reduce((sum, item) => sum + Number(item.tokens), 0)
    : Math.max(0, Number(report?.context ? report.context.totalTokens : status?.usedTokens) || 0);
  const limit = Number(status?.limitTokens) > 1 ? Number(status!.limitTokens) : null;
  return { parts, used, limit, percent: limit ? Math.min(100, Math.max(0, used / limit * 100)) : null,
    attachments: Number(report?.context?.attachments) || 0, fromRequest: Boolean(report?.context) };
}
