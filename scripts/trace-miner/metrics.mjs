// 统一口径多 Agent 指标计算器与脱敏回归样本/评测模板生成器。
import { containsSensitiveData, redactObject } from './redact.mjs';

function pct(part, whole) {
  if (!whole) return 0;
  return Number(((part * 100) / whole).toFixed(2));
}

function round2(value) {
  if (!Number.isFinite(value)) return 0;
  return Number(value.toFixed(2));
}

function percentile(sortedValues, ratio) {
  if (!sortedValues.length) return 0;
  const index = Math.min(sortedValues.length - 1, Math.max(0, Math.ceil(sortedValues.length * ratio) - 1));
  return sortedValues[index];
}

function incrementMap(map, key, delta = 1) {
  map.set(key, (map.get(key) || 0) + delta);
}

function computeKvCacheMetrics(sessions) {
  let requests = 0;
  let rawInputTokens = 0;
  let cachedTokens = 0;
  let cacheWriteTokens = 0;
  let effectiveInputTokens = 0;
  const accountingBreakdown = {
    inclusive: { sessions: 0, effectiveInputTokens: 0, cachedTokens: 0 },
    additive: { sessions: 0, effectiveInputTokens: 0, cachedTokens: 0 },
  };

  for (const session of sessions) {
    const usage = session.usage || {};
    const input = Math.max(0, Number(usage.inputTokens || 0));
    const cached = Math.max(0, Number(usage.cachedTokens || 0));
    const cacheWrite = Math.max(0, Number(usage.cacheWriteTokens || 0));
    const reqCount = Math.max(0, Number(usage.requests || 0));
    if (input === 0 && cached === 0) continue;

    requests += reqCount;
    rawInputTokens += input;
    cacheWriteTokens += cacheWrite;

    if (session.cacheAccounting === 'additive') {
      // Antigravity: cache_read / (in + cache_read); OpenCode: cache_read / (in + cache_read + cache_write)
      const denom = input + cached + cacheWrite;
      cachedTokens += cached;
      effectiveInputTokens += denom;
      accountingBreakdown.additive.sessions += 1;
      accountingBreakdown.additive.effectiveInputTokens += denom;
      accountingBreakdown.additive.cachedTokens += cached;
    } else {
      // Codex / Pilot: cached / in (input_tokens 已包含 cached_input_tokens)
      const boundedCached = Math.min(cached, input);
      cachedTokens += boundedCached;
      effectiveInputTokens += input;
      accountingBreakdown.inclusive.sessions += 1;
      accountingBreakdown.inclusive.effectiveInputTokens += input;
      accountingBreakdown.inclusive.cachedTokens += boundedCached;
    }
  }

  return {
    requests,
    rawInputTokens,
    cachedTokens,
    cacheWriteTokens,
    effectiveInputTokens,
    cacheHitRatePct: pct(cachedTokens, effectiveInputTokens),
    formulaNote: 'Antigravity/OpenCode: cache_read / (in + cache_read + cache_write); Codex/Pilot: cached / in',
    accountingBreakdown: {
      inclusive: {
        ...accountingBreakdown.inclusive,
        cacheHitRatePct: pct(
          accountingBreakdown.inclusive.cachedTokens,
          accountingBreakdown.inclusive.effectiveInputTokens,
        ),
      },
      additive: {
        ...accountingBreakdown.additive,
        cacheHitRatePct: pct(
          accountingBreakdown.additive.cachedTokens,
          accountingBreakdown.additive.effectiveInputTokens,
        ),
      },
    },
  };
}

function computeEditMetrics(sessions) {
  let total = 0;
  let failed = 0;
  let firstTryAttempts = 0;
  let firstTryHits = 0;
  const errorBuckets = new Map();

  for (const session of sessions) {
    const failedTargetState = new Map();
    for (const call of session.toolCalls || []) {
      if (call.canonicalType !== 'edit') continue;
      total += 1;
      const targetKey = call.filePath || `__unknown__:${call.name}`;
      const inRetry = failedTargetState.get(targetKey) === true;

      if (call.failed) {
        failed += 1;
        incrementMap(errorBuckets, call.errorCategory || 'edit_other');
        if (!inRetry) {
          firstTryAttempts += 1;
          failedTargetState.set(targetKey, true);
        }
      } else if (!inRetry) {
        firstTryAttempts += 1;
        firstTryHits += 1;
      } else {
        failedTargetState.set(targetKey, false);
      }
    }
  }

  const succeeded = total - failed;
  return {
    total,
    succeeded,
    failed,
    editSuccessRatePct: pct(succeeded, total),
    firstTryAttempts,
    firstTryHits,
    firstTryEditHitRatePct: pct(firstTryHits, firstTryAttempts),
    errorBuckets: Object.fromEntries([...errorBuckets.entries()].sort((a, b) => b[1] - a[1])),
  };
}

function computeSingleScopeMetrics(sessions) {
  let totalToolCalls = 0;
  let totalToolFailures = 0;
  let totalToolTurns = 0;
  let parallelTurns = 0;
  let totalToolsInTurns = 0;
  let abnormalSessions = 0;

  const toolStats = new Map();
  const latenciesAll = [];
  const latenciesByTool = new Map();
  const abnormalReasons = new Map();
  const mcpCounts = new Map();
  const mcpSessions = new Map();
  const skillCounts = new Map();
  const skillSessions = new Map();
  const workspaceCounts = new Map();

  for (const session of sessions) {
    if (session.abnormalEnd) {
      abnormalSessions += 1;
      incrementMap(abnormalReasons, session.abnormalReason || 'abnormal');
    }

    if (session.workspace) {
      const wsEntry = workspaceCounts.get(session.workspace) || {
        workspace: session.workspace,
        sessions: 0,
        toolCalls: 0,
      };
      wsEntry.sessions += 1;
      wsEntry.toolCalls += (session.toolCalls || []).length;
      workspaceCounts.set(session.workspace, wsEntry);
    }

    for (const turn of session.turns || []) {
      const count = Number(turn.toolCallCount || 0);
      if (count <= 0) continue;
      totalToolTurns += 1;
      totalToolsInTurns += count;
      if (count >= 2) parallelTurns += 1;
    }

    const sessionMcpSeen = new Set();
    const sessionSkillSeen = new Set();

    for (const call of session.toolCalls || []) {
      totalToolCalls += 1;
      const entry = toolStats.get(call.name) || {
        tool: call.name,
        canonicalType: call.canonicalType || 'other',
        total: 0,
        failed: 0,
        categories: new Map(),
      };
      entry.total += 1;
      if (call.failed) {
        totalToolFailures += 1;
        entry.failed += 1;
        incrementMap(entry.categories, call.errorCategory || 'tool_error');
      }
      toolStats.set(call.name, entry);

      if (Number.isFinite(call.latencyMs) && call.latencyMs >= 0) {
        latenciesAll.push(call.latencyMs);
        if (!latenciesByTool.has(call.name)) latenciesByTool.set(call.name, []);
        latenciesByTool.get(call.name).push(call.latencyMs);
      }

      if (call.mcpServer) {
        incrementMap(mcpCounts, call.mcpServer);
        sessionMcpSeen.add(call.mcpServer);
      }
      if (call.skillName) {
        incrementMap(skillCounts, call.skillName);
        sessionSkillSeen.add(call.skillName);
      }
    }

    for (const server of sessionMcpSeen) incrementMap(mcpSessions, server);
    for (const skill of sessionSkillSeen) incrementMap(skillSessions, skill);
  }

  latenciesAll.sort((a, b) => a - b);
  const latencyByTool = {};
  for (const [tool, values] of [...latenciesByTool.entries()].sort((a, b) => b[1].length - a[1].length).slice(0, 15)) {
    values.sort((a, b) => a - b);
    latencyByTool[tool] = {
      samples: values.length,
      p50: percentile(values, 0.5),
      p95: percentile(values, 0.95),
      max: values[values.length - 1] || 0,
    };
  }

  const toolFailureDistribution = [...toolStats.values()]
    .map((entry) => {
      const topCat = [...entry.categories.entries()].sort((a, b) => b[1] - a[1])[0];
      return {
        tool: entry.tool,
        canonicalType: entry.canonicalType,
        total: entry.total,
        failed: entry.failed,
        failureRatePct: pct(entry.failed, entry.total),
        topErrorCategory: topCat ? topCat[0] : null,
      };
    })
    .sort((a, b) => b.failed - a.failed || b.total - a.total || a.tool.localeCompare(b.tool));

  const topMcpServers = [...mcpCounts.entries()]
    .map(([name, calls]) => ({ name, calls, sessions: mcpSessions.get(name) || 0 }))
    .sort((a, b) => b.calls - a.calls || a.name.localeCompare(b.name))
    .slice(0, 15);

  const topSkills = [...skillCounts.entries()]
    .map(([name, calls]) => ({ name, calls, sessions: skillSessions.get(name) || 0 }))
    .sort((a, b) => b.calls - a.calls || a.name.localeCompare(b.name))
    .slice(0, 15);

  const topWorkspaces = [...workspaceCounts.values()]
    .sort((a, b) => b.sessions - a.sessions || b.toolCalls - a.toolCalls || a.workspace.localeCompare(b.workspace))
    .slice(0, 15);

  return {
    sessions: sessions.length,
    totalToolCalls,
    edits: computeEditMetrics(sessions),
    toolFailures: {
      totalCalls: totalToolCalls,
      totalFailures: totalToolFailures,
      failureRatePct: pct(totalToolFailures, totalToolCalls),
      byTool: toolFailureDistribution.slice(0, 25),
    },
    parallelism: {
      totalToolTurns,
      parallelTurns,
      totalToolsInTurns,
      avg_tools_per_turn: totalToolTurns ? round2(totalToolsInTurns / totalToolTurns) : 0,
      parallel_turn_pct: pct(parallelTurns, totalToolTurns),
    },
    kvCache: computeKvCacheMetrics(sessions),
    abnormalEnd: {
      totalSessions: sessions.length,
      abnormalSessions,
      abnormalEndRatePct: pct(abnormalSessions, sessions.length),
      reasons: Object.fromEntries([...abnormalReasons.entries()].sort((a, b) => b[1] - a[1])),
    },
    latencyMs: {
      samples: latenciesAll.length,
      p50: percentile(latenciesAll, 0.5),
      p95: percentile(latenciesAll, 0.95),
      max: latenciesAll.length ? latenciesAll[latenciesAll.length - 1] : 0,
      byTool: latencyByTool,
    },
    distributions: {
      topMcpServers,
      topSkills,
      topWorkspaces,
    },
  };
}

/**
 * 计算全机与按来源拆分的多 Agent 统一口径指标。
 *
 * @example
 * const report = computeUnifiedMetrics(sessions);
 */
export function computeUnifiedMetrics(sessions) {
  const bySourceMap = new Map();
  for (const session of sessions) {
    if (!bySourceMap.has(session.source)) bySourceMap.set(session.source, []);
    bySourceMap.get(session.source).push(session);
  }
  const bySource = {};
  for (const [source, list] of [...bySourceMap.entries()].sort((a, b) => a[0].localeCompare(b[0]))) {
    bySource[source] = computeSingleScopeMetrics(list);
  }
  return {
    overall: computeSingleScopeMetrics(sessions),
    bySource,
  };
}

/**
 * 提取脱敏后的典型工具失败样本与多仓脱敏评测模板（用于 --export-regression）。
 *
 * @example
 * const artifacts = buildRegressionArtifacts(sessions, { maxPerBucket: 5 });
 */
export function buildRegressionArtifacts(sessions, options = {}) {
  const maxPerBucket = options.maxPerBucket || 5;
  const maxTotalSamples = options.maxTotalSamples || 200;
  const redactOptions = { homeDir: options.homeDir };

  const bucketCounts = new Map();
  const samples = [];
  const workspaceGroups = new Map();

  for (const session of sessions) {
    for (const call of session.toolCalls || []) {
      if (!call.failed) continue;
      const category = call.errorCategory || 'tool_error';
      const bucketKey = `${session.source}::${call.name}::${category}`;
      const seen = bucketCounts.get(bucketKey) || 0;

      const wsKey = session.workspace || '<UNKNOWN_WORKSPACE>';
      const wsGroup = workspaceGroups.get(wsKey) || {
        workspace: wsKey,
        sources: new Set(),
        tools: new Set(),
        failureCategories: new Set(),
        sampleCount: 0,
      };
      wsGroup.sources.add(session.source);
      wsGroup.tools.add(call.name);
      wsGroup.failureCategories.add(category);
      wsGroup.sampleCount += 1;
      workspaceGroups.set(wsKey, wsGroup);

      if (seen >= maxPerBucket || samples.length >= maxTotalSamples) continue;
      bucketCounts.set(bucketKey, seen + 1);

      samples.push({
        sampleId: `reg-${samples.length + 1}`,
        source: session.source,
        tool: call.name,
        canonicalType: call.canonicalType,
        errorCategory: category,
        filePath: call.filePath || null,
        workspace: session.workspace || null,
        argsPreview: call.argsPreview || '',
        resultPreview: call.resultPreview || '',
        latencyMs: call.latencyMs,
      });
    }
  }

  const evalTemplates = [...workspaceGroups.values()]
    .sort((a, b) => b.sampleCount - a.sampleCount || a.workspace.localeCompare(b.workspace))
    .slice(0, 30)
    .map((group, index) => ({
      templateId: `eval-tpl-${index + 1}`,
      workspace: group.workspace,
      sources: [...group.sources].sort(),
      targetTools: [...group.tools].sort(),
      observedFailureCategories: [...group.failureCategories].sort(),
      sampleCount: group.sampleCount,
      harnessAssertions: [
        'tool_call_succeeds_without_blind_retry',
        'no_unclassified_error_or_sandbox_loop',
        'zero_secret_or_pii_leak_in_output',
      ],
    }));

  const payload = redactObject(
    {
      schemaVersion: '1.0',
      generatedAt: new Date().toISOString(),
      totalSamples: samples.length,
      samples,
      evalTemplates,
    },
    redactOptions,
  );

  const serialized = JSON.stringify(payload);
  if (containsSensitiveData(serialized, redactOptions)) {
    throw new Error('脱敏自检未通过：导出内容中仍检测到疑似密钥或路径 PII，已中止导出');
  }
  return payload;
}
