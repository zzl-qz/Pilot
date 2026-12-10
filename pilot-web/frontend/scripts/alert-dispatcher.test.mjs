import test from 'node:test';
import assert from 'node:assert/strict';

const { DEFAULT_ALERT_PREFS, resetSoundCooldown } = await import('../src/lib/sound.ts');
const { classifyApprovalRisk, suggestAllowRule } = await import('../src/lib/attention.ts');
const {
  buildApprovalFloatingAlert,
  buildQuestionFloatingAlert,
  buildRunFloatingAlert,
  dispatchAttentionAlert,
  resetAlertDedup,
  resolveNotificationChannel,
  shouldShowFloatingAlert
} = await import('../src/lib/alert-dispatcher.ts');

test('悬浮窗策略按桌面桥可用性、模式和后台状态决定', () => {
  assert.equal(shouldShowFloatingAlert('background', false, true), false);
  assert.equal(shouldShowFloatingAlert('background', true, true), true);
  assert.equal(shouldShowFloatingAlert('always', false, true), true);
  assert.equal(shouldShowFloatingAlert('off', true, true), false);
  assert.equal(shouldShowFloatingAlert('always', true, false), false);
});

test('通知通道在前台、桌面端与普通浏览器下准确分流', () => {
  assert.equal(resolveNotificationChannel({
    kind: 'done', hidden: false, notifyEnabled: true, desktopNotifyOnBackground: true,
    browserPermission: 'granted', hasDesktopBridge: true
  }), 'none');
  assert.equal(resolveNotificationChannel({
    kind: 'attention', hidden: true, notifyEnabled: false, desktopNotifyOnBackground: true,
    browserPermission: 'denied', hasDesktopBridge: true
  }), 'desktop');
  assert.equal(resolveNotificationChannel({
    kind: 'done', hidden: true, notifyEnabled: true, desktopNotifyOnBackground: false,
    browserPermission: 'granted', hasDesktopBridge: false
  }), 'web');
});

test('同一事件键在去重窗口内不会重复弹窗与双倍通知，各端桥接参数准确', async () => {
  resetAlertDedup();
  resetSoundCooldown();
  const floatingCalls = [];
  const nativeCalls = [];
  const windowAttentionCalls = [];
  const desktop = {
    async showFloatingAlert(payload) { floatingCalls.push(payload); return { ok: true, id: payload.id }; },
    async showNativeNotification(payload) { nativeCalls.push(payload); return { ok: true }; },
    async setWindowAttention(payload) { windowAttentionCalls.push(payload); return { ok: true }; }
  };
  const approvalAlert = buildApprovalFloatingAlert({
    callId: 'c1',
    sessionId: 's2',
    sessionTitle: '构建项目',
    toolName: 'run_command',
    argsSummary: 'rm -rf ./tmp-cache',
    structuredArgs: { command: 'rm -rf ./tmp-cache' },
    requestedAt: '2026-01-01T00:00:00Z',
    expiresAt: '2026-01-01T00:05:00Z'
  }, 'dark');
  assert.equal(approvalAlert.highRisk, true);
  assert.equal(approvalAlert.categoryLabel, '执行命令');

  const first = await dispatchAttentionAlert({
    eventKey: 'approval:c1',
    kind: 'approval',
    sessionId: 's2',
    title: '构建项目 · 等待批准',
    body: approvalAlert.body,
    prefs: { ...DEFAULT_ALERT_PREFS, soundEnabled: false },
    backgrounded: true,
    notifyEnabled: true,
    theme: 'dark',
    floatingAlert: approvalAlert,
    urgentCount: 2,
    desktop,
    now: 1000
  });
  assert.equal(first.deduped, false);
  assert.equal(first.floatingShown, true);
  assert.equal(first.notified, 'desktop');
  assert.equal(floatingCalls.length, 1);
  assert.equal(nativeCalls.length, 1);
  assert.deepEqual(windowAttentionCalls[0], { urgentCount: 2, kind: 'attention', bounce: true });

  const second = await dispatchAttentionAlert({
    eventKey: 'approval:c1',
    kind: 'approval',
    sessionId: 's2',
    title: '构建项目 · 等待批准',
    body: approvalAlert.body,
    prefs: { ...DEFAULT_ALERT_PREFS, soundEnabled: false },
    backgrounded: true,
    notifyEnabled: true,
    theme: 'dark',
    floatingAlert: approvalAlert,
    urgentCount: 2,
    desktop,
    now: 2000
  });
  assert.equal(second.deduped, true);
  assert.equal(floatingCalls.length, 1);

  const qAlert = buildQuestionFloatingAlert({
    callId: 'q1',
    sessionId: 's2',
    sessionTitle: '构建项目',
    question: '选哪项？',
    options: ['甲', '乙'],
    requestedAt: '2026-01-01T00:00:00Z'
  }, 'light');
  assert.deepEqual(qAlert.options, ['甲', '乙']);
  const runAlert = buildRunFloatingAlert('done', 's2', '构建项目', '所有测试已通过', 'light');
  assert.equal(runAlert.kind, 'done');
  assert.equal(runAlert.autoCloseMs, 6500);

  // 开启勿扰模式时：不响铃、不弹浮窗、不发原生通知
  const mutedRes = await dispatchAttentionAlert({
    eventKey: 'approval:c-dnd',
    kind: 'approval',
    sessionId: 's2',
    title: '构建项目',
    body: 'npm test',
    prefs: { ...DEFAULT_ALERT_PREFS, dndUntil: -1 },
    backgrounded: true,
    notifyEnabled: true,
    floatingAlert: approvalAlert,
    urgentCount: 1,
    desktop,
    now: 3000
  });
  assert.equal(mutedRes.floatingShown, false);
  assert.equal(mutedRes.sounded, false);
  assert.equal(mutedRes.notified, 'none');
  assert.equal(floatingCalls.length, 1);
});

test('单次出沙箱审批始终归类为高风险且不提供永久白名单建议', () => {
  const risk = classifyApprovalRisk(
    'run_command',
    '申请临时脱离 OS 沙箱在宿主机执行',
    { command: 'brew install jq', unsandboxed: true, sandboxMode: 'unsandboxed_once', highRisk: true }
  );
  assert.equal(risk.highRisk, true);
  assert.equal(risk.category, '脱离沙箱（仅本次）');
  assert.equal(
    suggestAllowRule('run_command', 'brew install jq', { command: 'brew install jq', unsandboxed: true, sandboxMode: 'unsandboxed_once', highRisk: true }),
    null
  );
  // 即使未显式带 unsandboxed 标记，三平台全局安装也归类为高风险且不生成永久白名单建议
  for (const cmd of ['npm install -g typescript', 'brew install jq', 'winget install Git.Git', 'apt install jq']) {
    assert.equal(classifyApprovalRisk('run_command', cmd, { command: cmd }).highRisk, true, cmd);
    assert.equal(suggestAllowRule('run_command', cmd, { command: cmd }), null, cmd);
  }
});

test('浏览器脚本按站点记住授权，只放行 evaluate 这一个动作', () => {
  const args = { browserAction: 'evaluate', browserOrigin: 'https://example.com:8443', highRisk: true };
  assert.equal(classifyApprovalRisk('browser', '执行页面脚本', args).highRisk, true, 'evaluate 仍是高风险');
  assert.deepEqual(suggestAllowRule('browser', '执行页面脚本', args), {
    rule: 'browser(evaluate:https://example.com:8443)',
    label: '允许在 example.com:8443 执行脚本'
  });

  // 普通页面操作沿用站点规则，不带动作前缀
  assert.deepEqual(
    suggestAllowRule('browser', '点击按钮', { browserAction: 'click', browserOrigin: 'https://example.com' }),
    { rule: 'browser(https://example.com)', label: '允许在 example.com 操作' }
  );

  // 上传下载属于敏感动作，不提供记住
  for (const action of ['upload', 'download']) {
    assert.equal(
      suggestAllowRule('browser', action, { browserAction: action, browserOrigin: 'https://example.com' }),
      null,
      action
    );
  }
  // 没有站点信息时不猜
  assert.equal(suggestAllowRule('browser', '执行页面脚本', { browserAction: 'evaluate' }), null);
});

test('浏览器敏感操作与非白名单外网域名归类清晰，不生成绕过白名单的通用规则', async () => {
  const { buildModelUpdate, recommendLightBrowserModel } = await import('../src/lib/model-settings.ts');

  const unlisted = {
    browserAction: 'navigate',
    browserOrigin: 'https://demo.example.org',
    browserDomain: 'demo.example.org',
    browserDomainApproval: true,
    browserSensitiveReason: 'unlisted_domain',
    highRisk: true
  };
  assert.equal(classifyApprovalRisk('browser', '访问非白名单站点', unlisted).category, '外网站点白名单');
  assert.equal(suggestAllowRule('browser', '访问非白名单站点', unlisted), null);

  for (const [reason, expectedCategory] of [
    ['upload', '文件上传确认'],
    ['download', '文件下载确认'],
    ['auth', '登录页确认'],
    ['payment', '支付页确认']
  ]) {
    const args = { browserAction: 'navigate', browserOrigin: 'https://shop.example', browserSensitiveReason: reason };
    const risk = classifyApprovalRisk('browser', reason, args);
    assert.equal(risk.highRisk, true, reason);
    assert.equal(risk.category, expectedCategory, reason);
    assert.equal(suggestAllowRule('browser', reason, args), null, reason);
  }

  assert.equal(recommendLightBrowserModel('claude-sonnet-4-5'), 'claude-haiku-4-5');
  assert.equal(recommendLightBrowserModel('gemini-2.5-pro'), 'gemini-2.5-flash');
  assert.equal(recommendLightBrowserModel('gpt-5.2'), 'gpt-5-mini');
  assert.equal(
    buildModelUpdate({ model: 'claude-sonnet-4-5', endpoint: 'https://api.anthropic.com/v1/messages', browserModel: ' claude-haiku-4-5 ' }).browserModel,
    'claude-haiku-4-5'
  );
});
