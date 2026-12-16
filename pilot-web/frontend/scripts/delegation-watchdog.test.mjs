import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { ApiError } from '../src/api/client.js';
import { WORKSPACE_EVENT_TYPES } from '../src/types/coordination.js';
import { createCoordinationFeed } from '../src/lib/coordination/feed.js';
import {
  cancelSessionDelegation,
  delegationStatusLabel,
  delegationStatusTone,
  dispatchSessionDelegation,
  fetchSessionDelegations,
  fetchWatchdogStatus,
  formatWatchdogInterval,
  isActiveDelegation,
  isDelegationOrWatchdogEvent,
  steerSessionDelegation,
  triggerWatchdogPatrol
} from '../src/lib/coordination/delegation.js';
import { DelegationWatchdogSection } from '../src/components/inspector/DelegationWatchdogSection.tsx';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function sampleDelegation(overrides = {}) {
  return {
    id: 'del-1',
    masterSessionId: 'master-1',
    masterTitle: '主控会话',
    workerSessionId: 'worker-1',
    workerTitle: '执行会话 A',
    title: '重构支付校验',
    objective: '补齐边界用例并修复空指针',
    acceptanceCriteria: '单测全绿',
    workspace: '/repo',
    worktreeIsolated: true,
    status: 'RUNNING',
    autoRetry: true,
    retryCount: 1,
    maxRetries: 3,
    nudgeCount: 1,
    maxNudges: 2,
    resultSummary: '已完成接口拆分，正在跑测试',
    errorDetail: null,
    lastActivityAt: '2026-12-16T04:20:00Z',
    createdAt: '2026-12-16T04:00:00Z',
    updatedAt: '2026-12-16T04:20:00Z',
    completedAt: null,
    ...overrides
  };
}

function samplePatrol(overrides = {}) {
  return {
    timestamp: '2026-12-16T04:30:00Z',
    durationMs: 42,
    sweptClaimsAndRequests: 2,
    deadlocksDetected: 0,
    stalledSessionsDetected: 1,
    delegationsChecked: 3,
    nudgesSent: 1,
    autoRetriesTriggered: 0,
    masterWakeupsTriggered: 1,
    summary: '检查 3 项委派，催办 1 项停滞任务，唤醒主会话 1 次',
    ...overrides
  };
}

function sampleWatchdog(overrides = {}) {
  return {
    enabled: true,
    intervalMs: 60_000,
    stallTimeoutSeconds: 300,
    lastPatrolAt: '2026-12-16T04:30:00Z',
    totalPatrols: 12,
    activeDelegations: 2,
    stalledDelegations: 1,
    totalNudges: 4,
    totalAutoRetries: 1,
    totalMasterWakeups: 2,
    recentPatrols: [samplePatrol()],
    ...overrides
  };
}

test('WORKSPACE_EVENT_TYPES 包含委派与看门狗 SSE 事件，并被事件流订阅交付', () => {
  for (const type of ['delegation.created', 'delegation.updated', 'watchdog.patrol']) {
    assert.ok(WORKSPACE_EVENT_TYPES.includes(type), `missing event type ${type}`);
    assert.equal(isDelegationOrWatchdogEvent(type), true);
  }
  assert.equal(isDelegationOrWatchdogEvent('file.claimed'), false);

  const listeners = new Map();
  const received = [];
  const feed = createCoordinationFeed({
    url: (cursor) => `/api/workspace/events?after=${cursor}`,
    createSource: () => ({
      addEventListener(type, fn) {
        listeners.set(type, [...(listeners.get(type) || []), fn]);
      },
      close() {},
      onerror: null
    }),
    onEvent: (frame) => received.push(frame)
  });
  feed.start();

  const emit = (type, seq) => {
    for (const fn of listeners.get(type) || []) {
      fn({ data: JSON.stringify({ type, sequence: seq, timestamp: '2026-12-16T04:30:00Z' }) });
    }
  };
  emit('delegation.created', 1);
  emit('delegation.updated', 2);
  emit('watchdog.patrol', 3);
  assert.deepEqual(received.map((f) => f.type), ['delegation.created', 'delegation.updated', 'watchdog.patrol']);
});

test('fetchSessionDelegations 对接约定契约并对 404 与网络异常优雅降级', async () => {
  const calls = [];
  const res = await fetchSessionDelegations('s/1', async (url, init) => {
    calls.push({ url, init });
    return {
      masterDelegations: [sampleDelegation()],
      workerDelegations: [sampleDelegation({ id: 'del-2', status: 'WAITING_APPROVAL' })]
    };
  });
  assert.equal(calls[0].url, '/api/sessions/s%2F1/delegations');
  assert.equal(calls[0].init?.method, 'GET');
  assert.equal(res.unavailable, false);
  assert.equal(res.error, '');
  assert.equal(res.masterDelegations.length, 1);
  assert.equal(res.workerDelegations.length, 1);
  assert.equal(res.masterDelegations[0].worktreeIsolated, true);

  const notFound = await fetchSessionDelegations('s1', async () => {
    throw new ApiError('Not Found', 404);
  });
  assert.deepEqual(notFound.masterDelegations, []);
  assert.deepEqual(notFound.workerDelegations, []);
  assert.equal(notFound.unavailable, true);
  assert.equal(notFound.error, '');

  const offline = await fetchSessionDelegations('s1', async () => {
    throw new TypeError('Failed to fetch');
  });
  assert.deepEqual(offline.masterDelegations, []);
  assert.equal(offline.unavailable, true);
  assert.match(offline.error || '', /网络/);
});

test('dispatch / steer / cancel 严格按契约发请求并校验响应与错误提示', async () => {
  const requests = [];
  const dispatched = await dispatchSessionDelegation(
    'master-1',
    {
      workerSessionId: 'worker-1',
      title: '补齐单测',
      objective: '新增覆盖用例',
      acceptanceCriteria: '全绿',
      isolatedWorktree: true,
      autoRetry: false,
      skill: 'test',
      modelProfileId: 'fast'
    },
    async (url, init) => {
      requests.push({ url, init });
      return sampleDelegation({ id: 'del-new', status: 'DISPATCHED' });
    }
  );
  assert.equal(requests[0].url, '/api/sessions/master-1/delegations');
  assert.equal(requests[0].init?.method, 'POST');
  assert.equal(JSON.parse(String(requests[0].init?.body)).isolatedWorktree, true);
  assert.equal(dispatched.id, 'del-new');
  assert.equal(dispatched.status, 'DISPATCHED');

  const steered = await steerSessionDelegation('master-1', 'del-1', '请优先修单测', async (url, init) => {
    requests.push({ url, init });
    return { delivered: true, delegation: sampleDelegation({ nudgeCount: 2 }) };
  });
  assert.equal(requests[1].url, '/api/sessions/master-1/delegations/del-1/steer');
  assert.deepEqual(JSON.parse(String(requests[1].init?.body)), { message: '请优先修单测' });
  assert.equal(steered.delivered, true);
  assert.equal(steered.delegation.nudgeCount, 2);

  const cancelled = await cancelSessionDelegation('master-1', 'del-1', '需求变更', async (url, init) => {
    requests.push({ url, init });
    return sampleDelegation({ status: 'CANCELLED' });
  });
  assert.equal(requests[2].url, '/api/sessions/master-1/delegations/del-1/cancel');
  assert.deepEqual(JSON.parse(String(requests[2].init?.body)), { reason: '需求变更' });
  assert.equal(cancelled.status, 'CANCELLED');

  await assert.rejects(
    () => steerSessionDelegation('master-1', 'del-1', '   '),
    /请填写纠偏说明/
  );
  await assert.rejects(
    () => cancelSessionDelegation('master-1', 'del-1', undefined, async () => {
      throw new ApiError('Not Found', 404);
    }),
    /尚未启用/
  );
});

test('fetchWatchdogStatus 与 triggerWatchdogPatrol 契约解析及异常降级', async () => {
  const status = await fetchWatchdogStatus(async (url) => {
    assert.equal(url, '/api/coordination/watchdog/status');
    return sampleWatchdog();
  });
  assert.ok(status);
  assert.equal(status.enabled, true);
  assert.equal(status.totalPatrols, 12);
  assert.equal(status.recentPatrols[0].delegationsChecked, 3);

  assert.equal(await fetchWatchdogStatus(async () => {
    throw new ApiError('Not Found', 404);
  }), null);
  assert.equal(await fetchWatchdogStatus(async () => {
    throw new TypeError('Failed to fetch');
  }), null);

  const patrol = await triggerWatchdogPatrol(async (url, init) => {
    assert.equal(url, '/api/coordination/watchdog/patrol');
    assert.equal(init?.method, 'POST');
    return samplePatrol({ summary: '手动巡检通过' });
  });
  assert.equal(patrol.summary, '手动巡检通过');

  await assert.rejects(
    () => triggerWatchdogPatrol(async () => {
      throw new TypeError('network down');
    }),
    /网络连接异常/
  );
});

test('状态文案、色调、活跃判定与巡检间隔格式化', () => {
  assert.equal(delegationStatusLabel('STALLED'), '已停滞');
  assert.equal(delegationStatusLabel('WAITING_APPROVAL'), '待审批');
  assert.equal(delegationStatusTone('RUNNING'), 'info');
  assert.equal(delegationStatusTone('COMPLETED'), 'ok');
  assert.equal(delegationStatusTone('STALLED'), 'warn');
  assert.equal(delegationStatusTone('FAILED'), 'danger');
  assert.equal(isActiveDelegation('RUNNING'), true);
  assert.equal(isActiveDelegation('STALLED'), true);
  assert.equal(isActiveDelegation('INTERRUPTED'), true);
  assert.equal(isActiveDelegation('COMPLETED'), false);
  assert.equal(isActiveDelegation('FAILED'), false);
  assert.equal(isActiveDelegation('CANCELLED'), false);
  assert.equal(formatWatchdogInterval(30_000), '30 秒');
  assert.equal(formatWatchdogInterval(1_800_000), '30 分钟');
  assert.equal(formatWatchdogInterval(3_600_000), '1 小时');
  assert.equal(formatWatchdogInterval(0), '未配置');
});

test('DelegationWatchdogSection 渲染看门狗状态、主从视图与降级空态', () => {
  const fullHtml = renderToStaticMarkup(
    React.createElement(DelegationWatchdogSection, {
      workspace: '/repo',
      sessionId: 'master-1',
      refreshToken: 0,
      onJumpSession: () => {},
      disableAutoFetch: true,
      initialWatchdog: sampleWatchdog(),
      initialDelegations: {
        masterDelegations: [
          sampleDelegation({ id: 'del-active', status: 'STALLED' }),
          sampleDelegation({ id: 'del-done', title: '已完成任务', status: 'COMPLETED', resultSummary: '全部通过' })
        ],
        workerDelegations: [
          sampleDelegation({
            id: 'del-incoming',
            masterSessionId: 'boss-1',
            masterTitle: '总控会话',
            workerSessionId: 'master-1',
            title: '上级委派调研',
            status: 'RUNNING',
            errorDetail: '缺少测试凭据'
          })
        ],
        unavailable: false,
        error: ''
      }
    })
  );

  assert.match(fullHtml, /看门狗巡检/);
  assert.match(fullHtml, /运行中/);
  assert.match(fullHtml, /停滞 1/);
  assert.match(fullHtml, /立即巡检/);
  assert.match(fullHtml, /检查 3 项委派/);
  assert.match(fullHtml, /派出的子会话任务（2）/);
  assert.match(fullHtml, /收到的上级委派（1）/);
  assert.match(fullHtml, /独立工作树/);
  assert.match(fullHtml, /催办 1\/2/);
  assert.match(fullHtml, /重试 1\/3（自动）/);
  assert.match(fullHtml, /跳转会话/);
  assert.match(fullHtml, /纠偏/);
  assert.match(fullHtml, /取消/);
  assert.match(fullHtml, /异常：缺少测试凭据/);

  const interruptedHtml = renderToStaticMarkup(
    React.createElement(DelegationWatchdogSection, {
      workspace: '/repo',
      sessionId: 'master-1',
      refreshToken: 0,
      onJumpSession: () => {},
      disableAutoFetch: true,
      initialWatchdog: sampleWatchdog(),
      initialDelegations: {
        masterDelegations: [
          sampleDelegation({ id: 'del-interrupted', title: '中断待恢复任务', status: 'INTERRUPTED' })
        ],
        workerDelegations: [],
        unavailable: false,
        error: ''
      }
    })
  );
  assert.match(interruptedHtml, /已中断/);
  assert.match(interruptedHtml, /纠偏/);
  assert.match(interruptedHtml, /取消/);

  const degradedHtml = renderToStaticMarkup(
    React.createElement(DelegationWatchdogSection, {
      workspace: '/repo',
      sessionId: 's1',
      refreshToken: 0,
      onJumpSession: () => {},
      disableAutoFetch: true,
      initialWatchdog: null,
      initialDelegations: { masterDelegations: [], workerDelegations: [], unavailable: true, error: '' }
    })
  );
  assert.match(degradedHtml, /未就绪/);
  assert.match(degradedHtml, /看门狗巡检接口未就绪/);
  assert.match(degradedHtml, /当前会话暂无派出或收到的委派任务/);
});

test('DelegationWatchdogSection.css 严格遵循语义令牌、无硬编码颜色与 !important', () => {
  const css = readFileSync(resolve(root, 'src/components/inspector/DelegationWatchdogSection.css'), 'utf8');
  const clean = css.replace(/\/\*[\s\S]*?\*\//g, '');
  assert.equal(/!important/i.test(clean), false, '禁止使用 !important');
  assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(clean), false, '禁止硬编码颜色值');
  assert.equal(/(linear|radial|conic)-gradient\s*\(/i.test(clean), false, '禁止装饰渐变');
  assert.equal(/backdrop-filter\s*:/i.test(clean), false, '禁止 backdrop-filter');
  const openBraces = (clean.match(/\{/g) || []).length;
  const closeBraces = (clean.match(/\}/g) || []).length;
  assert.equal(openBraces, closeBraces, 'CSS 花括号必须成对闭合');
});
