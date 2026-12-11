import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as nodeModule from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import {
  VOICE_FALLBACK_UNSUPPORTED,
  VOICE_SCREEN_CONFIRM_WARNING,
  classifyVoiceApprovalSafety,
  createVoiceConversationController,
  detectVoiceConversationSupport,
  isApprovalEligibleForVoiceConfirm,
  parseVerbalApprovalIntent
} from '../src/lib/voice-conversation.ts';

if (typeof nodeModule.registerHooks === 'function') {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      if (url.endsWith('.css')) {
        return { format: 'module', source: '', shortCircuit: true };
      }
      return nextLoad(url, context);
    }
  });
}

const { VoiceConversationTrigger, VoiceConversationOverlay } = await import(
  '../src/components/VoiceConversationOverlay.tsx'
);

const frontendRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function createMockVoiceEnv() {
  const recognitions = [];
  const spoken = [];
  let cancelCount = 0;

  class FakeSpeechRecognition {
    continuous = false;
    interimResults = false;
    lang = '';
    onstart = null;
    onspeechstart = null;
    onspeechend = null;
    onresult = null;
    onerror = null;
    onend = null;
    started = false;
    stopped = false;
    aborted = false;
    constructor() {
      recognitions.push(this);
    }
    start() {
      this.started = true;
      this.onstart?.();
    }
    stop() {
      this.stopped = true;
      this.onend?.();
    }
    abort() {
      this.aborted = true;
    }
  }

  class FakeUtterance {
    text;
    lang = '';
    rate = 1;
    onstart = null;
    onend = null;
    onerror = null;
    constructor(text) {
      this.text = text;
    }
  }

  const speechSynthesis = {
    speaking: false,
    pending: false,
    speak(utterance) {
      this.speaking = true;
      spoken.push(utterance);
      utterance.onstart?.();
    },
    cancel() {
      cancelCount += 1;
      this.speaking = false;
      this.pending = false;
    }
  };

  return {
    env: {
      SpeechRecognition: FakeSpeechRecognition,
      speechSynthesis,
      SpeechSynthesisUtterance: FakeUtterance,
      navigator: { language: 'zh-CN' },
      isSecureContext: true
    },
    recognitions,
    spoken,
    getCancelCount: () => cancelCount,
    finishLastUtterance() {
      const last = spoken.at(-1);
      if (last) {
        speechSynthesis.speaking = false;
        last.onend?.();
      }
    }
  };
}

function createFakeIntervals() {
  let nextId = 1;
  const intervals = new Map();
  const timeouts = new Map();
  return {
    setIntervalFn(fn, ms) {
      const id = nextId++;
      intervals.set(id, { fn, ms });
      return id;
    },
    clearIntervalFn(id) {
      intervals.delete(id);
    },
    setTimeoutFn(fn, ms) {
      const id = nextId++;
      timeouts.set(id, { fn, ms });
      return id;
    },
    clearTimeoutFn(id) {
      timeouts.delete(id);
    },
    tickIntervals() {
      for (const entry of [...intervals.values()]) entry.fn();
    },
    activeIntervalMs() {
      return [...intervals.values()].map((entry) => entry.ms);
    }
  };
}

test('可打断通话（Barge-in）：播报中用户开口/临时识别/能量超阈值/手动打断均立即取消 TTS 并保留用户输入', async () => {
  const mock = createMockVoiceEnv();
  const tasks = [];
  const controller = createVoiceConversationController({
    environment: mock.env,
    onSendTask: (text) => tasks.push(text)
  });

  assert.equal(controller.start(), true);
  assert.equal(controller.getSnapshot().state, 'listening');
  const rec = mock.recognitions[0];
  assert.equal(rec.continuous, true);
  assert.equal(rec.interimResults, true);

  // 1) TTS 播报中收到 onspeechstart -> 立即 cancel 并切换到 listening，忽略旧 utterance 迟到的 onend
  assert.equal(controller.speak('第一条进度播报'), true);
  assert.equal(controller.speak('第二条排队播报'), true);
  assert.equal(controller.getSnapshot().state, 'speaking');
  const interruptedUtterance = mock.spoken[0];

  rec.onspeechstart?.();
  assert.equal(mock.getCancelCount(), 1);
  assert.equal(controller.getSnapshot().state, 'listening');
  assert.equal(controller.getSnapshot().isSpeaking, false);
  assert.equal(controller.getSnapshot().bargeInCount, 1);

  // 迟到 onend 不应拉起已被清空的队列
  interruptedUtterance.onend?.();
  assert.equal(mock.spoken.length, 1);

  // 2) TTS 播报中直接来 onresult（不先触发 onspeechstart）-> 立即取消 TTS 且绝不丢失用户输入
  controller.speak('正在汇报构建详情');
  assert.equal(controller.getSnapshot().state, 'speaking');
  rec.onresult?.({
    resultIndex: 0,
    results: [{ isFinal: false, 0: { transcript: '先帮我检查' } }]
  });
  assert.equal(mock.getCancelCount(), 2);
  assert.equal(controller.getSnapshot().state, 'listening');
  assert.equal(controller.getSnapshot().interimTranscript, '先帮我检查');

  rec.onresult?.({
    resultIndex: 0,
    results: [{ isFinal: true, 0: { transcript: '先帮我检查一下失败的单测' } }]
  });
  await Promise.resolve();
  assert.deepEqual(tasks, ['先帮我检查一下失败的单测']);

  // 3) 麦克风能量阈值打断：低噪音不打断，超过阈值立即打断
  controller.speak('正在读取日志摘要');
  assert.equal(controller.getSnapshot().state, 'speaking');
  controller.notifyMicEnergy(0.02);
  assert.equal(controller.getSnapshot().state, 'speaking');
  controller.notifyMicEnergy(0.25);
  assert.equal(controller.getSnapshot().state, 'listening');
  assert.equal(mock.getCancelCount(), 3);

  // 4) 口头说「停一下」「闭嘴」「打断」直接打断播报
  for (const phrase of ['停一下', '闭嘴', '打断']) {
    controller.speak('继续播报中');
    assert.equal(controller.getSnapshot().state, 'speaking');
    await controller.handleUserUtterance(phrase, true);
    assert.equal(controller.getSnapshot().state, 'listening');
    assert.equal(controller.getSnapshot().isSpeaking, false);
  }
  assert.deepEqual(tasks, ['先帮我检查一下失败的单测']);

  controller.dispose();
  assert.equal(controller.getSnapshot().state, 'idle');
});

test('定时进度播报：仅在 Agent 执行且未静音、未聆听时播报，空闲/静音/用户讲话时保持安静，支持语音改间隔', async () => {
  const mock = createMockVoiceEnv();
  const timers = createFakeIntervals();
  let running = true;
  let summary = '已完成两步重构，正在运行前端类型检查。';

  const controller = createVoiceConversationController({
    environment: mock.env,
    progressIntervalMs: 20_000,
    isAgentRunning: () => running,
    getProgressSummary: () => summary,
    ...timers
  });

  // 未启动通话（idle）时不播报
  assert.equal(controller.triggerProgressCheck(), false);
  assert.equal(mock.spoken.length, 0);

  controller.start();
  assert.deepEqual(timers.activeIntervalMs(), [20_000]);
  assert.equal(controller.getSnapshot().state, 'processing');

  // 正常执行中触发定时播报
  timers.tickIntervals();
  assert.equal(mock.spoken.length, 1);
  assert.equal(mock.spoken[0].text, summary);
  assert.equal(controller.getSnapshot().state, 'speaking');

  // 正在播报时不重复叠加
  timers.tickIntervals();
  assert.equal(mock.spoken.length, 1);
  mock.finishLastUtterance();
  assert.equal(controller.getSnapshot().state, 'processing');

  // 用户正在讲话（listening）时跳过播报
  controller.interrupt();
  assert.equal(controller.getSnapshot().state, 'listening');
  timers.tickIntervals();
  assert.equal(mock.spoken.length, 1);

  // 语音自定义间隔：「每15秒报进度」
  await controller.handleUserUtterance('每15秒报进度', true);
  assert.equal(controller.getSnapshot().progressIntervalMs, 15_000);
  assert.deepEqual(timers.activeIntervalMs(), [15_000]);
  assert.match(mock.spoken.at(-1).text, /15秒/);
  mock.finishLastUtterance();

  // 静音时跳过定时播报
  controller.setMuted(true);
  timers.tickIntervals();
  assert.equal(mock.spoken.length, 2);
  controller.setMuted(false);

  // Agent 空闲时跳过定时播报
  running = false;
  controller.setAgentRunning(false);
  assert.equal(controller.getSnapshot().state, 'listening');
  timers.tickIntervals();
  assert.equal(mock.spoken.length, 2);

  // 主动询问进度立即播报
  running = true;
  summary = '全部测试已通过，正在生成变更摘要。';
  await controller.handleUserUtterance('怎么样了', true);
  assert.equal(mock.spoken.at(-1).text, summary);

  controller.stop();
  assert.deepEqual(timers.activeIntervalMs(), []);
});

test('口头意图解析覆盖中英文批准/拒绝/查询进度/打断/防误判否定词与长任务语句', () => {
  for (const text of ['同意', '批准', '确认', '可以', '好的', 'yes', 'approve', '好的，批准']) {
    assert.equal(parseVerbalApprovalIntent(text).kind, 'approve', `expected approve for: ${text}`);
  }
  for (const text of ['拒绝', '取消', '不要', '停', 'no', 'deny', '不同意', '不批准', '不可以', '不确认']) {
    assert.equal(parseVerbalApprovalIntent(text).kind, 'deny', `expected deny for: ${text}`);
  }
  for (const text of ['进度', '怎么样了', '现在进度怎么样了', 'status']) {
    assert.equal(parseVerbalApprovalIntent(text).kind, 'status', `expected status for: ${text}`);
  }
  for (const text of ['停一下', '闭嘴', '打断', 'interrupt']) {
    assert.equal(parseVerbalApprovalIntent(text).kind, 'interrupt', `expected interrupt for: ${text}`);
  }
  const interval = parseVerbalApprovalIntent('每15秒报进度');
  assert.equal(interval.kind, 'set_progress_interval');
  assert.equal(interval.intervalSeconds, 15);
  assert.equal(parseVerbalApprovalIntent('帮我把取消按钮的样式改成圆角并确认单元测试通过').kind, 'task');
});

test('低风险沙箱内/可逆本地审批支持口头说「同意」批准或「拒绝」驳回', async () => {
  const mock = createMockVoiceEnv();
  const decisions = [];
  const safeEdit = {
    callId: 'call-safe-1',
    name: 'edit_file',
    args: 'src/components/Button.tsx',
    safetyTier: 'IN_SANDBOX'
  };
  const safeTestCmd = {
    callId: 'call-safe-2',
    name: 'run_command',
    command: 'npm test',
    risk: 'low',
    reversible: true
  };

  assert.equal(isApprovalEligibleForVoiceConfirm(safeEdit), true);
  assert.equal(isApprovalEligibleForVoiceConfirm(safeTestCmd), true);

  const controller = createVoiceConversationController({
    environment: mock.env,
    onResolveApproval: (callId, approved, reason) => {
      decisions.push({ callId, approved, reason });
    }
  });
  controller.start();

  controller.setPendingApproval(safeEdit);
  await controller.handleUserUtterance('同意', true);
  assert.deepEqual(decisions[0], {
    callId: 'call-safe-1',
    approved: true,
    reason: 'voice_verbal_approve'
  });

  controller.setPendingApproval(safeTestCmd);
  await controller.handleUserUtterance('拒绝', true);
  assert.deepEqual(decisions[1], {
    callId: 'call-safe-2',
    approved: false,
    reason: 'voice_verbal_deny'
  });
  controller.dispose();
});

test('安全硬边界：不可逆/高危/支付/删除/对外发送审批严格禁止口头批准，即使说「同意」「approve」也保持 waiting_screen_confirm', async () => {
  const dangerousCases = [
    { label: 'permissionTier=OUT_OF_SANDBOX_IRREVERSIBLE', approval: { callId: 'd1', name: 'custom_op', permissionTier: 'OUT_OF_SANDBOX_IRREVERSIBLE', summary: '普通描述' } },
    { label: 'tier=OUT_OF_SANDBOX_IRREVERSIBLE', approval: { callId: 'd2', tool: 'custom_op', tier: 'OUT_OF_SANDBOX_IRREVERSIBLE', summary: '普通描述' } },
    { label: 'risk=high', approval: { callId: 'd3', tool: 'custom_op', risk: 'high', summary: '普通描述' } },
    { label: 'risk=critical', approval: { callId: 'd4', tool: 'custom_op', risk: 'critical', summary: '普通描述' } },
    { label: 'rm -rf', approval: { callId: 'd5', name: 'run_command', command: 'rm -rf ./build' } },
    { label: 'git push --force', approval: { callId: 'd6', name: 'run_command', command: 'git push --force origin main' } },
    { label: 'DROP TABLE', approval: { callId: 'd7', name: 'sql_exec', command: 'DROP TABLE sessions;' } },
    { label: 'DELETE SQL', approval: { callId: 'd8', name: 'sql_exec', command: 'DELETE FROM orders WHERE id = 42' } },
    { label: 'payment/支付', approval: { callId: 'd9', name: 'browser', summary: '点击支付订单 ¥199', structuredArgs: { browserSensitiveReason: 'payment' } } },
    { label: 'checkout/pay', approval: { callId: 'd10', name: 'browser', summary: 'Proceed to checkout and pay' } },
    { label: '删除中文描述', approval: { callId: 'd11', name: 'workspace_op', summary: '删除历史备份目录' } },
    { label: '外发/发送邮件', approval: { callId: 'd12', name: 'mcp_call', title: '发送邮件给全部客户' } },
    { label: 'publish/deploy', approval: { callId: 'd13', name: 'run_command', command: 'npm publish --access public' } },
    { label: 'sudo/chmod/kill', approval: { callId: 'd14', name: 'run_command', command: 'sudo chmod 777 /tmp/app && kill -9 88' } },
    { label: 'credential/secret', approval: { callId: 'd15', name: 'export_tool', summary: '导出 API secret credential' } }
  ];

  for (const item of dangerousCases) {
    const result = classifyVoiceApprovalSafety(item.approval);
    assert.equal(result.eligible, false, `must reject verbal approval for ${item.label}`);
    assert.equal(isApprovalEligibleForVoiceConfirm(item.approval), false, `isApprovalEligibleForVoiceConfirm must be false for ${item.label}`);
    assert.ok(result.matchedRules.length > 0, `expected matchedRules for ${item.label}`);
  }

  // 端到端控制器验证：危险审批到达 -> 播报固定警告并进入 waiting_screen_confirm；用户说「同意」「approve」仍坚决拒绝自动放行
  const mock = createMockVoiceEnv();
  const resolved = [];
  const blocked = [];
  const controller = createVoiceConversationController({
    environment: mock.env,
    onResolveApproval: (callId, approved) => resolved.push({ callId, approved }),
    onSafetyBlocked: (approval, safety) => blocked.push({ id: approval.callId, eligible: safety.eligible })
  });
  controller.start();

  const paymentApproval = {
    callId: 'pay-99',
    name: 'browser',
    summary: '确认支付并提交外部订单',
    permissionTier: 'OUT_OF_SANDBOX_IRREVERSIBLE'
  };
  controller.setPendingApproval(paymentApproval);
  assert.equal(controller.getSnapshot().state, 'waiting_screen_confirm');
  assert.equal(mock.spoken.at(-1).text, VOICE_SCREEN_CONFIRM_WARNING);
  assert.equal(blocked.length, 1);

  for (const phrase of ['同意', 'approve', '确认']) {
    await controller.handleUserUtterance(phrase, true);
    assert.equal(resolved.length, 0, `must NEVER auto-approve dangerous action on "${phrase}"`);
    assert.equal(controller.getSnapshot().state, 'waiting_screen_confirm');
    assert.equal(mock.spoken.at(-1).text, VOICE_SCREEN_CONFIRM_WARNING);
  }
  assert.ok(blocked.length >= 4);

  // 口头拒绝危险操作是安全方向，可以立即拒绝
  await controller.handleUserUtterance('拒绝', true);
  assert.deepEqual(resolved, [{ callId: 'pay-99', approved: false }]);
  controller.dispose();
});

test('跨平台优雅降级：无 Web Speech/TTS 环境绝不崩溃并给出中文回退说明', () => {
  const none = detectVoiceConversationSupport({});
  assert.equal(none.supported, false);
  assert.equal(none.canListen, false);
  assert.equal(none.canSpeak, false);
  assert.equal(none.fallbackReason, VOICE_FALLBACK_UNSUPPORTED);

  const controller = createVoiceConversationController({ environment: {} });
  assert.equal(controller.start(), false);
  assert.equal(controller.getSnapshot().state, 'idle');
  assert.equal(controller.getSnapshot().error, VOICE_FALLBACK_UNSUPPORTED);
  controller.interrupt();
  controller.stop();

  const webkitOnly = detectVoiceConversationSupport({
    webkitSpeechRecognition: class {},
    isSecureContext: true
  });
  assert.equal(webkitOnly.supported, true);
  assert.equal(webkitOnly.canListen, true);
  assert.equal(webkitOnly.canSpeak, false);
  assert.match(webkitOnly.fallbackReason, /浏览器未提供语音识别\/朗读接口/);

  const insecure = detectVoiceConversationSupport({
    SpeechRecognition: class {},
    isSecureContext: false
  });
  assert.equal(insecure.canListen, false);
  assert.match(insecure.fallbackReason, /HTTPS/);
});

test('VoiceConversationOverlay 组件渲染与 TSX/CSS 设计规范卫生检查', () => {
  const tsxSrc = readFileSync(resolve(frontendRoot, 'src/components/VoiceConversationOverlay.tsx'), 'utf8');
  const cssSrc = readFileSync(resolve(frontendRoot, 'src/components/VoiceConversationOverlay.css'), 'utf8');
  const cleanCss = cssSrc.replace(/\/\*[\s\S]*?\*\//g, '');

  // TSX 卫生：零裸 <button>、零 @astryxdesign/core 根桶导入、零 ui/index 桶导入
  assert.equal(/<button\b/.test(tsxSrc), false, 'VoiceConversationOverlay.tsx must not contain bare <button>');
  assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(tsxSrc), false, 'Must not import root @astryxdesign/core barrel');
  assert.equal(/from\s+['"][^'"]*\/ui\/index(?:\.(?:js|ts))?['"]/.test(tsxSrc), false, 'Must not import ui/index barrel');

  // CSS 卫生：<= 400 行、括号配平、零硬编码颜色、零 !important、零 blur/gradient、字号 >= 11px
  assert.ok(cssSrc.split('\n').length <= 400, 'VoiceConversationOverlay.css must stay <= 400 lines');
  assert.equal((cleanCss.match(/\{/g) || []).length, (cleanCss.match(/\}/g) || []).length, 'CSS braces must balance');
  assert.equal(/(#[0-9a-f]{3,8}\b|rgba?\s*\(|hsla?\s*\()/i.test(cleanCss), false, 'CSS must not contain hardcoded colors');
  assert.equal(/!important\b/i.test(cleanCss), false, 'CSS must not contain !important');
  assert.equal(/backdrop-filter\s*:\s*(?!none\b)/i.test(cleanCss), false, 'CSS must not use backdrop-filter blur');
  assert.equal(/(linear|radial|conic)-gradient\s*\(/i.test(cleanCss), false, 'CSS must not use decorative gradients');
  for (const match of cleanCss.matchAll(/font-size\s*:\s*([0-9.]+)px/gi)) {
    assert.ok(parseFloat(match[1]) >= 11, `CSS font-size must be >= 11px, got ${match[0]}`);
  }

  // SSR 渲染验证 Trigger + Overlay（安全审批 vs 高危屏幕确认）
  const support = detectVoiceConversationSupport({});
  const triggerHtml = renderToStaticMarkup(
    React.createElement(VoiceConversationTrigger, { active: true, state: 'listening', support, onToggle: () => {} })
  );
  assert.match(triggerHtml, /voice-call-trigger/);
  assert.match(triggerHtml, /aria-pressed="true"/);

  const safeApproval = { callId: 's1', name: 'edit_file', args: 'src/a.ts', safetyTier: 'IN_SANDBOX' };
  const safeHtml = renderToStaticMarkup(
    React.createElement(VoiceConversationOverlay, {
      active: true,
      pendingApproval: safeApproval,
      snapshotOverride: {
        active: true,
        state: 'listening',
        muted: false,
        isSpeaking: false,
        userSpeaking: false,
        isAgentRunning: false,
        progressIntervalMs: 20_000,
        interimTranscript: '',
        lastTranscript: '',
        lastAnnouncement: '',
        pendingApproval: safeApproval,
        pendingApprovalSafety: classifyVoiceApprovalSafety(safeApproval),
        bargeInCount: 0,
        fallbackReason: null,
        error: null,
        support: { supported: true, canListen: true, canSpeak: true, speechRecognition: true, speechSynthesis: true, isSecureContext: true, fallbackReason: null }
      }
    })
  );
  assert.match(safeHtml, /聆听中/);
  assert.match(safeHtml, /打断说话/);
  assert.match(safeHtml, /可口头说「批准」或「拒绝」/);
  assert.match(safeHtml, /结束通话/);

  const dangerApproval = { callId: 'd1', name: 'run_command', command: 'rm -rf /tmp/prod', permissionTier: 'OUT_OF_SANDBOX_IRREVERSIBLE' };
  const dangerHtml = renderToStaticMarkup(
    React.createElement(VoiceConversationOverlay, {
      active: true,
      pendingApproval: dangerApproval,
      snapshotOverride: {
        active: true,
        state: 'waiting_screen_confirm',
        muted: false,
        isSpeaking: false,
        userSpeaking: false,
        isAgentRunning: true,
        progressIntervalMs: 20_000,
        interimTranscript: '',
        lastTranscript: '',
        lastAnnouncement: VOICE_SCREEN_CONFIRM_WARNING,
        pendingApproval: dangerApproval,
        pendingApprovalSafety: classifyVoiceApprovalSafety(dangerApproval),
        bargeInCount: 0,
        fallbackReason: null,
        error: null,
        support: { supported: true, canListen: true, canSpeak: true, speechRecognition: true, speechSynthesis: true, isSecureContext: true, fallbackReason: null }
      }
    })
  );
  assert.match(dangerHtml, /等待屏幕确认/);
  assert.match(dangerHtml, /高危\/不可逆操作 — 必须点击屏幕确认（禁止语音代批）/);
  assert.match(dangerHtml, /前往审批/);
});
