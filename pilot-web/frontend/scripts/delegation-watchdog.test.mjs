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
  canMergeDelegation,
  cancelSessionDelegation,
  delegationStatusLabel,
  delegationStatusTone,
  dispatchSessionDelegation,
  fetchSessionDelegations,
  fetchWatchdogStatus,
  formatWatchdogInterval,
  isActiveDelegation,
  isDelegationOrWatchdogEvent,
  mergeSessionDelegation,
  steerSessionDelegation,
  triggerWatchdogPatrol
} from '../src/lib/coordination/delegation.js';
import {
  fetchSessionE2eReport,
  normalizeE2eReport
} from '../src/lib/coordination/e2e-report.js';
import {
  fetchAutonomySettings,
  saveAutonomySettings,
  validateStallTimeoutSeconds,
  validateWatchdogIntervalSeconds,
  watchdogIntervalMsToSeconds
} from '../src/lib/coordination/autonomy-settings.js';
import { searchSettingsControls } from '../src/lib/settings-index.js';
import { DelegationWatchdogSection } from '../src/components/inspector/DelegationWatchdogSection.tsx';
import {
  DelegationDispatchForm,
  buildDispatchDelegationInput
} from '../src/components/inspector/DelegationDispatchForm.tsx';
import { E2eReportPanel } from '../src/components/inspector/E2eReportPanel.tsx';
import { AutonomyWatchdogSettings } from '../src/components/settings/AutonomyWatchdogSettings.tsx';
import { loadMarkdownModules } from './markdown-test-dom.mjs';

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

test('DelegationWatchdogSection.css 与 E2eReportPanel.css 及新组件严格遵循设计系统卫生规范', () => {
  for (const cssRel of [
    'src/components/inspector/DelegationWatchdogSection.css',
    'src/components/inspector/E2eReportPanel.css'
  ]) {
    const css = readFileSync(resolve(root, cssRel), 'utf8');
    const clean = css.replace(/\/\*[\s\S]*?\*\//g, '');
    assert.equal(/!important/i.test(clean), false, `${cssRel} 禁止使用 !important`);
    assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(clean), false, `${cssRel} 禁止硬编码颜色值`);
    assert.equal(/(linear|radial|conic)-gradient\s*\(/i.test(clean), false, `${cssRel} 禁止装饰渐变`);
    assert.equal(/backdrop-filter\s*:/i.test(clean), false, `${cssRel} 禁止 backdrop-filter`);
    const openBraces = (clean.match(/\{/g) || []).length;
    const closeBraces = (clean.match(/\}/g) || []).length;
    assert.equal(openBraces, closeBraces, `${cssRel} CSS 花括号必须成对闭合`);
  }

  for (const tsxRel of [
    'src/components/inspector/DelegationWatchdogSection.tsx',
    'src/components/inspector/DelegationDispatchForm.tsx',
    'src/components/inspector/E2eReportPanel.tsx',
    'src/components/settings/AutonomyWatchdogSettings.tsx'
  ]) {
    const src = readFileSync(resolve(root, tsxRel), 'utf8');
    const lines = src.split('\n').length;
    assert.ok(lines <= 600, `${tsxRel} 超过 600 行上限（当前 ${lines} 行）`);
    assert.equal(/<button\b/.test(src), false, `${tsxRel} 禁止裸 <button>，应使用 ActionButton`);
    assert.equal(/<select\b/.test(src), false, `${tsxRel} 禁止裸 <select>，应使用 SelectField`);
  }
});

test('mergeSessionDelegation 对接合并契约，区分成功与冲突文件提示，并校验可合并条件', async () => {
  assert.equal(canMergeDelegation({ status: 'COMPLETED', worktreeIsolated: true }, 'master'), true);
  assert.equal(canMergeDelegation({ status: 'COMPLETED', worktreeIsolated: false }, 'master'), false);
  assert.equal(canMergeDelegation({ status: 'RUNNING', worktreeIsolated: true }, 'master'), false);
  assert.equal(canMergeDelegation({ status: 'COMPLETED', worktreeIsolated: true }, 'worker'), false);

  const requests = [];
  const merged = await mergeSessionDelegation('master/1', 'del-done', async (url, init) => {
    requests.push({ url, init });
    return {
      merged: true,
      branch: 'pilot/wt-del-done',
      targetBranch: 'master',
      summary: '已合并 3 个文件',
      conflictFiles: [],
      delegation: sampleDelegation({ id: 'del-done', status: 'COMPLETED', worktreeIsolated: true })
    };
  });
  assert.equal(requests[0].url, '/api/sessions/master%2F1/delegations/del-done/merge');
  assert.equal(requests[0].init?.method, 'POST');
  assert.equal(merged.merged, true);
  assert.equal(merged.branch, 'pilot/wt-del-done');
  assert.equal(merged.targetBranch, 'master');
  assert.equal(merged.summary, '已合并 3 个文件');
  assert.deepEqual(merged.conflictFiles, []);

  const conflicted = await mergeSessionDelegation('master-1', 'del-conflict', async () => ({
    merged: false,
    branch: 'pilot/wt-del-conflict',
    targetBranch: 'master',
    summary: '检测到合并冲突并已中止',
    conflictFiles: ['src/app.ts', 'src/store.ts'],
    delegation: sampleDelegation({ id: 'del-conflict', status: 'COMPLETED', worktreeIsolated: true })
  }));
  assert.equal(conflicted.merged, false);
  assert.deepEqual(conflicted.conflictFiles, ['src/app.ts', 'src/store.ts']);

  await assert.rejects(
    () => mergeSessionDelegation('master-1', 'del-404', async () => {
      throw new ApiError('Not Found', 404);
    }),
    /尚未启用/
  );
  await assert.rejects(
    () => mergeSessionDelegation('master-1', 'del-bad', async () => ({ ok: true })),
    /无法识别/
  );
});

test('DelegationDispatchForm 构造派发载荷并渲染新建表单、合并按钮与成功/冲突反馈', () => {
  assert.equal(
    buildDispatchDelegationInput({
      title: '   ',
      objective: '写测试',
      acceptanceCriteria: '',
      workerSessionId: '',
      isolatedWorktree: true,
      autoRetry: true
    }),
    null
  );
  assert.deepEqual(
    buildDispatchDelegationInput({
      title: ' 补齐 E2E 校验 ',
      objective: ' 增加前端单测与集成用例 ',
      acceptanceCriteria: ' 全绿 ',
      workerSessionId: 'worker-2',
      isolatedWorktree: true,
      autoRetry: false
    }),
    {
      title: '补齐 E2E 校验',
      objective: '增加前端单测与集成用例',
      acceptanceCriteria: '全绿',
      workerSessionId: 'worker-2',
      isolatedWorktree: true,
      autoRetry: false
    }
  );
  assert.deepEqual(
    buildDispatchDelegationInput({
      title: '自动子会话任务',
      objective: '清理冗余日志',
      acceptanceCriteria: '',
      workerSessionId: '',
      isolatedWorktree: false,
      autoRetry: true
    }),
    {
      title: '自动子会话任务',
      objective: '清理冗余日志',
      isolatedWorktree: false,
      autoRetry: true
    }
  );

  const formHtml = renderToStaticMarkup(
    React.createElement(DelegationDispatchForm, {
      currentSessionId: 'master-1',
      availableSessions: [
        { sessionId: 'master-1', title: '主控会话', status: 'RUNNING', workspace: '/repo', online: true, archived: false },
        { sessionId: 'worker-2', title: '前端执行会话', status: 'PAUSED', workspace: '/repo', online: true, archived: false },
        { sessionId: 'archived-1', title: '旧归档会话', status: 'COMPLETED', workspace: '/repo', online: false, archived: true }
      ],
      error: '目标会话正忙',
      onSubmit: () => true,
      onClose: () => {}
    })
  );
  assert.match(formHtml, /派发子会话任务/);
  assert.match(formHtml, /自动新建可见子会话/);
  assert.match(formHtml, /前端执行会话/);
  assert.doesNotMatch(formHtml, /旧归档会话/);
  assert.match(formHtml, /独立 Worktree 分支隔离/);
  assert.match(formHtml, /崩溃自动重试/);
  assert.match(formHtml, /目标会话正忙/);

  const mergedAndConflictHtml = renderToStaticMarkup(
    React.createElement(DelegationWatchdogSection, {
      workspace: '/repo',
      sessionId: 'master-1',
      refreshToken: 0,
      availableSessions: [
        { sessionId: 'worker-2', title: '前端执行会话', status: 'PAUSED', workspace: '/repo', online: true, archived: false }
      ],
      onJumpSession: () => {},
      disableAutoFetch: true,
      initialDispatchOpen: true,
      initialWatchdog: sampleWatchdog(),
      initialDelegations: {
        masterDelegations: [
          sampleDelegation({ id: 'del-merge-ok', title: '分支合并成功项', status: 'COMPLETED', worktreeIsolated: true }),
          sampleDelegation({ id: 'del-merge-persisted', title: '刷新后已合并项', status: 'COMPLETED', worktreeIsolated: true, worktreeMerged: true, mergedAt: '2026-12-16T08:38:00Z' }),
          sampleDelegation({ id: 'del-merge-conflict', title: '分支合并冲突项', status: 'COMPLETED', worktreeIsolated: true }),
          sampleDelegation({ id: 'del-no-wt', title: '非隔离完成项', status: 'COMPLETED', worktreeIsolated: false })
        ],
        workerDelegations: [],
        unavailable: false,
        error: ''
      },
      initialMergeResults: {
        'del-merge-ok': {
          merged: true,
          branch: 'pilot/wt-ok',
          targetBranch: 'master',
          summary: '2 个文件合并完成',
          conflictFiles: [],
          delegation: sampleDelegation({ id: 'del-merge-ok', status: 'COMPLETED', worktreeIsolated: true, worktreeMerged: true })
        },
        'del-merge-conflict': {
          merged: false,
          branch: 'pilot/wt-conflict',
          targetBranch: 'master',
          summary: '合并冲突已中止',
          conflictFiles: ['pilot-web/frontend/src/App.tsx', 'pilot-web/frontend/src/store.ts'],
          delegation: sampleDelegation({ id: 'del-merge-conflict', status: 'COMPLETED', worktreeIsolated: true })
        }
      }
    })
  );
  assert.equal(canMergeDelegation({ status: 'COMPLETED', worktreeIsolated: true, worktreeMerged: true }, 'master'), false);
  assert.match(mergedAndConflictHtml, /data-testid="delegation-dispatch-form"/);
  assert.match(mergedAndConflictHtml, /收起派发/);
  assert.equal((mergedAndConflictHtml.match(/>合并分支</g) || []).length, 1, '仅未合并且工作树隔离的已完成主委派展示可点合并分支按钮');
  assert.equal((mergedAndConflictHtml.match(/<button[^>]*\bdisabled\b[^>]*>(?:(?!<\/button>).)*已合并(?:(?!<\/button>).)*<\/button>/g) || []).length, 2, '合并成功与持久化已合并项均展示禁用态已合并按钮');
  assert.equal((mergedAndConflictHtml.match(/已合并分支 pilot\/wt-ok → master：2 个文件合并完成/g) || []).length, 1, '合并成功提示仅在对应委派卡片内出现一次，不重复出现在顶部巡检区');
  assert.doesNotMatch(mergedAndConflictHtml, /class="watchdog-notice"/, '合并结果不得在顶部巡检区重复渲染绿色横幅');
  assert.match(mergedAndConflictHtml, /工作树分支已合并/);
  assert.match(mergedAndConflictHtml, /请人工处理以下冲突文件后重试/);
  assert.match(mergedAndConflictHtml, /pilot-web\/frontend\/src\/App\.tsx/);
  assert.match(mergedAndConflictHtml, /pilot-web\/frontend\/src\/store\.ts/);

  const sectionSrc = readFileSync(resolve(root, 'src/components/inspector/DelegationWatchdogSection.tsx'), 'utf8');
  const handleMergeMatch = sectionSrc.match(/const handleMerge = async[\s\S]*?\n  \};/);
  assert.ok(handleMergeMatch, '应存在 handleMerge 实现');
  assert.equal(handleMergeMatch[0].includes('setNotice(formatMergeSuccessText'), false, 'handleMerge 不得向顶部 notice 重复写入合并成功文案');
});

test('fetchSessionE2eReport 与 E2eReportPanel 对接契约、优雅降级并渲染通过/失败/不可用状态', async () => {
  const calls = [];
  const report = await fetchSessionE2eReport('s/42', async (url, init) => {
    calls.push({ url, init });
    return {
      available: true,
      sessionId: 's/42',
      passed: true,
      passedCount: 8,
      failedCount: 0,
      totalCount: 8,
      updatedAt: '2026-12-16T05:10:00Z',
      markdown: '## 验收结论\n- 登录与派发闭环通过'
    };
  });
  assert.equal(calls[0].url, '/api/sessions/s%2F42/e2e-report');
  assert.equal(calls[0].init?.method, 'GET');
  assert.equal(report.available, true);
  assert.equal(report.passed, true);
  assert.equal(report.passedCount, 8);
  assert.equal(report.totalCount, 8);

  const degraded404 = await fetchSessionE2eReport('s1', async () => {
    throw new ApiError('Not Found', 404);
  });
  assert.equal(degraded404.available, false);
  assert.equal(degraded404.markdown, '');

  const degradedNet = await fetchSessionE2eReport('s1', async () => {
    throw new TypeError('Failed to fetch');
  });
  assert.equal(degradedNet.available, false);

  assert.equal(normalizeE2eReport({ available: false }, 's1').available, false);

  const unavailableHtml = renderToStaticMarkup(
    React.createElement(E2eReportPanel, {
      sessionId: 's1',
      disableAutoFetch: true,
      initialReport: degraded404
    })
  );
  assert.equal(unavailableHtml, '', 'available === false 时不占用概览版面');

  const passedHtml = renderToStaticMarkup(
    React.createElement(E2eReportPanel, {
      sessionId: 's/42',
      disableAutoFetch: true,
      initialReport: report,
      initialExpanded: true
    })
  );
  assert.match(passedHtml, /E2E 验收报告/);
  assert.match(passedHtml, /通过/);
  assert.match(passedHtml, /8 \/ 8/);
  assert.match(passedHtml, /收起详情/);
  assert.doesNotMatch(passedHtml, /<pre class="e2e-report-markdown"/, 'E2E 报告不得使用裸 <pre> 输出原始 Markdown');
  assert.match(passedHtml, /class="e2e-report-markdown"><div class="bubble-md"><\/div><\/div>/, 'E2E 报告应复用安全 MarkdownBody 容器渲染');

  // 真实经过 Markdown 渲染器验证 E2E 报告标题、加粗、列表、表格与 XSS 防护
  const { markdownBlockRecords } = await loadMarkdownModules();
  const sampleReportMd = [
    '# E2E 验收报告',
    '',
    '- 总结论：**PASS**',
    '- 统计：通过 `3` / 失败 `0` / 总计 `3`',
    '',
    '| 场景 | 状态 | 耗时 |',
    '| --- | --- | --- |',
    '| 自治配置持久化 | **PASS** | 420ms |',
    '',
    '<script>window.__xss=1</script>'
  ].join('\n');
  const blocks = markdownBlockRecords(sampleReportMd.split('\n'), 0, {});
  const dumpNode = (node) => {
    if (!node) return '';
    if (node.nodeType === 3) return String(node.textContent || '');
    const tag = String(node.tagName || '').toLowerCase();
    const cls = node.className ? ` class="${node.className}"` : '';
    const inner = (node.childNodes || []).map(dumpNode).join('');
    return tag ? `<${tag}${cls}>${inner}</${tag}>` : inner;
  };
  const renderedMdHtml = blocks.map((b) => dumpNode(b.node)).join('');
  assert.match(renderedMdHtml, /<h1>E2E 验收报告<\/h1>/);
  assert.match(renderedMdHtml, /<strong>PASS<\/strong>/);
  assert.match(renderedMdHtml, /class="md-table-wrap".*<table>/);
  assert.match(renderedMdHtml, /<th>场景<\/th>/);
  assert.match(renderedMdHtml, /<td>自治配置持久化<\/td>/);
  assert.doesNotMatch(renderedMdHtml, /\*\*PASS\*\*/, '加粗语法应渲染为 <strong> 而非裸露星号');
  assert.doesNotMatch(renderedMdHtml, /\| --- \|/, 'GFM 表格应渲染为 <table> 而非裸露管道符');
  assert.doesNotMatch(renderedMdHtml, /<script/i, '安全渲染器不得输出可执行 script 标签');

  const failedHtml = renderToStaticMarkup(
    React.createElement(E2eReportPanel, {
      sessionId: 's/42',
      disableAutoFetch: true,
      initialReport: {
        ...report,
        passed: false,
        passedCount: 6,
        failedCount: 2,
        totalCount: 8
      }
    })
  );
  assert.match(failedHtml, /未通过/);
  assert.match(failedHtml, /失败 2/);
  assert.match(failedHtml, /6 \/ 8/);
  assert.match(failedHtml, /展开详情/);

  const panelSrc = readFileSync(resolve(root, 'src/components/inspector/E2eReportPanel.tsx'), 'utf8');
  const effects = panelSrc.match(/useEffect\([\s\S]*?\n  \}, \[[^\]]*\]\);/g) || [];
  assert.equal(effects.length, 2, 'E2eReportPanel 应将重置折叠态与拉取报告拆分为两个独立 useEffect');
  assert.ok(
    effects.some((block) => block.includes('setExpanded(false)') && /\[sessionId\]\);$/.test(block)),
    'E2eReportPanel 应仅在切换 sessionId 时重置折叠态'
  );
  const fetchEffect = effects.find((block) => block.includes('refreshToken'));
  assert.ok(fetchEffect, '应存在监听 refreshToken 的拉取 effect');
  assert.equal(fetchEffect.includes('setExpanded(false)'), false, 'refreshToken 触发刷新时不得调用 setExpanded(false)');
});

test('autonomy-settings 接口契约、范围校验与 AutonomyWatchdogSettings 渲染和降级', async () => {
  assert.deepEqual(validateWatchdogIntervalSeconds('5'), { ok: true, value: 5 });
  assert.deepEqual(validateWatchdogIntervalSeconds('300'), { ok: true, value: 300 });
  assert.equal(validateWatchdogIntervalSeconds('4').ok, false);
  assert.equal(validateWatchdogIntervalSeconds('301').ok, false);
  assert.equal(validateWatchdogIntervalSeconds('12.5').ok, false);
  assert.equal(validateWatchdogIntervalSeconds('').ok, false);

  assert.deepEqual(validateStallTimeoutSeconds('30'), { ok: true, value: 30 });
  assert.deepEqual(validateStallTimeoutSeconds('3600'), { ok: true, value: 3600 });
  assert.equal(validateStallTimeoutSeconds('29').ok, false);
  assert.equal(validateStallTimeoutSeconds('3601').ok, false);
  assert.equal(validateStallTimeoutSeconds('abc').ok, false);
  assert.equal(watchdogIntervalMsToSeconds(45_000), 45);

  const calls = [];
  const loaded = await fetchAutonomySettings(async (url, init) => {
    calls.push({ url, init });
    return {
      autoResumeGoals: true,
      autoWakeMaster: true,
      watchdogEnabled: true,
      watchdogIntervalMs: 60_000,
      stallTimeoutSeconds: 600
    };
  });
  assert.equal(calls[0].url, '/api/settings/autonomy');
  assert.equal(calls[0].init?.method, 'GET');
  assert.equal(loaded.unavailable, false);
  assert.deepEqual(loaded.data, {
    autoResumeGoals: true,
    autoWakeMaster: true,
    watchdogEnabled: true,
    watchdogIntervalMs: 60_000,
    stallTimeoutSeconds: 600
  });

  const saved = await saveAutonomySettings(
    {
      autoResumeGoals: false,
      autoWakeMaster: true,
      watchdogEnabled: true,
      watchdogIntervalMs: 15_000,
      stallTimeoutSeconds: 180
    },
    async (url, init) => {
      calls.push({ url, init });
      return JSON.parse(String(init?.body));
    }
  );
  assert.equal(calls[1].url, '/api/settings/autonomy');
  assert.equal(calls[1].init?.method, 'PUT');
  assert.deepEqual(JSON.parse(String(calls[1].init?.body)), {
    autoResumeGoals: false,
    autoWakeMaster: true,
    watchdogEnabled: true,
    watchdogIntervalMs: 15_000,
    stallTimeoutSeconds: 180
  });
  assert.equal(saved.watchdogIntervalMs, 15_000);
  assert.equal(saved.stallTimeoutSeconds, 180);

  const degraded = await fetchAutonomySettings(async () => {
    throw new ApiError('Not Found', 404);
  });
  assert.equal(degraded.unavailable, true);
  assert.equal(degraded.data, null);
  assert.equal(degraded.error, '');

  const settingsHtml = renderToStaticMarkup(
    React.createElement(AutonomyWatchdogSettings, {
      disableAutoFetch: true,
      initialSettings: loaded.data
    })
  );
  assert.match(settingsHtml, /受 3 次\/快速崩溃熔断保护/);
  assert.match(settingsHtml, /重启后自动续跑 Goal 任务/);
  assert.match(settingsHtml, /看门狗定时巡检/);
  assert.match(settingsHtml, /子会话完成\/异常自动唤醒主会话/);
  assert.match(settingsHtml, /id="autonomy-watchdog-interval"[^>]*value="60"/);
  assert.match(settingsHtml, /id="autonomy-stall-timeout"[^>]*value="600"/);
  assert.match(settingsHtml, /id="autonomy-save-btn"/);

  const unavailableHtml = renderToStaticMarkup(
    React.createElement(AutonomyWatchdogSettings, {
      disableAutoFetch: true,
      initialUnavailable: true
    })
  );
  assert.match(unavailableHtml, /data-testid="autonomy-settings-unavailable"/);
  assert.match(unavailableHtml, /重新检测/);

  const indexed = searchSettingsControls('熔断');
  assert.ok(indexed.some((item) => item.sectionId === 'autonomy'), '设置检索索引应覆盖自治与看门狗控件');
});
