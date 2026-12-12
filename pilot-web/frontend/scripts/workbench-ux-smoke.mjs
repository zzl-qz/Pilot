import assert from 'node:assert/strict';
import { createServer } from 'vite';
import { chromium } from 'playwright-core';
import { fileURLToPath } from 'node:url';
import { browserOptions } from './browser-options.mjs';

/**
 * Wave 1 工作台 UI & UX 真实浏览器端到端回归：
 * - P0-1: 正常完成零噪音、部分交付事实+原因+唯一动作、硬失败人话+技术详情+去模型设置、取消/验证未通过状态一致且不与 VerificationStrip 叠条；
 * - P0-2: 全局 ⌘K/Ctrl+K 命令面板开关、IME 防误触、全键盘导航执行（Plan/Act、权限、检查器、会话切换）、ESC 不误中止运行、首次空态本地免密/离线恢复。
 */
const root = fileURLToPath(new URL('..', import.meta.url));
const fixture = `<!doctype html><html lang="zh-CN" data-theme="dark"><head><meta charset="utf-8"><title>Workbench UX Smoke</title></head>
<body><div id="root"></div><script type="module">
import React from 'react';
import { createRoot } from 'react-dom/client';
import '/src/styles.css';
import App from '/src/components/App.jsx';
import { useStore } from '/src/store.js';
import { api } from '/src/api.js';
import { applyEvent } from '/src/thread-reducer.js';

window.store = useStore;
window.api = api;
window.applyEvent = applyEvent;
window.calls = [];

api.health = async () => ({ ok: true });
api.projects = async () => [{ id: 'p1', name: 'Pilot', folders: ['/workspace/pilot'] }];
api.sessions = async () => [];
api.settings = async () => ({ model: 'gpt-5', modelEndpoint: 'https://api.example.com/v1', modelApiKeySet: true, permissionMode: 'AUTO_EDIT' });
api.skills = async () => [];
api.memoryDraftCount = async () => ({ count: 0 });
api.pendingInteractions = async () => ({ approvals: [], questions: [] });
api.worktreeInfo = async () => ({ branch: 'main', worktree: false });
api.files = async () => ({ entries: [] });
api.filesFlat = async () => ({ files: [] });
api.workspaceFiles = async () => ({ files: [] });
api.savePermissionMode = async (mode) => { window.calls.push(['savePermissionMode', mode]); return { permissionMode: mode }; };
api.cancelRun = async (runId) => { window.calls.push(['cancelRun', runId]); return { ok: true }; };
api.submissionToken = async () => ({ requestId: 'req-' + Date.now() });
api.acknowledgeSubmission = async () => ({ ok: true });
api.sendMessage = async (id, body) => { window.calls.push(['sendMessage', id, body.content]); return { sessionId: id, runId: 'run-new' }; };
api.continueRun = async (id) => { window.calls.push(['continueRun', id]); return { sessionId: id, runId: 'run-cont' }; };
api.session = async (id) => ({ id, title: '会话 ' + id, workspace: '/workspace/pilot', projectId: 'p1', permissionMode: 'AUTO_EDIT' });
api.history = async () => ({ historyRevision: 1, hasMore: false, events: [], runChanges: {} });
api.plan = async () => ({ items: [] });
api.queue = async () => ({ entries: [], revision: '0' });
api.task = async () => null;
api.context = async () => null;
api.validation = async () => ({ report: { current: false, code: 'no_changes', reason: '' } });
api.diff = async () => ({ files: [], diff: '', git: true });
api.browserStatus = async () => ({ available: false, active: false, reason: 'smoke' });
api.commandTasks = async () => ({ tasks: [] });
api.workProducts = async () => ({ items: [] });
api.capabilities = async () => ({ workspace: '/workspace/pilot', model: 'gpt-5', permissionMode: 'AUTO_EDIT', tools: [], mcpServers: [], localCapabilities: [], skills: [] });

createRoot(document.getElementById('root')).render(React.createElement(App));
</script></body></html>`;

const server = await createServer({
  root,
  optimizeDeps: { include: ['react/jsx-dev-runtime', 'pdfjs-dist'] },
  server: { host: '127.0.0.1', port: 0, hmr: false, proxy: {} },
  plugins: [{
    name: 'workbench-ux-smoke',
    configureServer(viteServer) {
      viteServer.middlewares.use('/__ux', async (_req, res) => {
        res.setHeader('Content-Type', 'text/html');
        res.end(await viteServer.transformIndexHtml('/__ux', fixture));
      });
    }
  }]
});

await server.listen();
const port = server.config.server.port || server.httpServer.address().port;
const url = `http://127.0.0.1:${port}/__ux`;
const browser = await chromium.launch(browserOptions());
const mod = process.platform === 'darwin' ? 'Meta' : 'Control';

try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));
  page.setDefaultTimeout(6000);
  await page.route('**/api/library/search*', (route) => route.fulfill({ json: { items: [] } }));

  await page.goto(url);
  await page.locator('#input-flow').waitFor();

  // 1. P0-2 空态：云端未配密钥显示 1/2；切到本地免密 Ollama 立刻就绪；断线显示 Banner
  await page.evaluate(() => {
    localStorage.removeItem('pilot.onboarding.dismissed');
    store.setState({
      sessionId: null,
      workspace: '/workspace/pilot',
      settingsData: { model: 'gpt-5', modelEndpoint: 'https://api.openai.com/v1', modelApiKeySet: false },
      thread: { ...store.getState().thread, rows: [], windowEvents: [] }
    });
  });
  await page.locator('.onboarding-checklist').waitFor();
  assert.match(await page.locator('.onboarding-progress').innerText(), /1\s*\/\s*2/);
  // 未配置模型时尝试发送，守卫拦截并提示去模型设置
  await page.evaluate(async () => {
    await store.getState().submitInput('测试拦截');
  });
  await page.locator('#notice').waitFor();
  assert.match(await page.locator('#notice-text').innerText(), /先配置对话模型/);
  assert.equal(await page.locator('#notice .notice-action').innerText(), '去模型设置');

  // 本地免密模型直接就绪，就绪检查自动退场
  await page.evaluate(() => {
    store.setState({
      settingsData: { model: 'qwen2.5-coder:14b', modelEndpoint: 'http://127.0.0.1:11434/v1', modelApiKeySet: false }
    });
  });
  assert.equal(await page.locator('.onboarding-checklist').count(), 0, '本地免密模型应被识别为已就绪');

  // 服务离线时，空态内直接展示 Banner + 重新连接按钮
  await page.evaluate(() => {
    store.setState({ settingsData: null });
    store.getState().setUi({ connection: { status: 'error', text: '无法连接后端' }, syncError: '无法连接到 Pilot 服务' });
  });
  await page.getByRole('button', { name: '重新连接', exact: true }).waitFor();
  await page.evaluate(() => {
    store.setState({ settingsData: { model: 'gpt-5', modelEndpoint: 'https://api.example.com/v1', modelApiKeySet: true } });
    store.getState().setUi({ connection: { status: 'ok', text: '已连接' }, syncError: '' });
  });
  console.log('PASS P0-2 空态就绪检查、发送守卫、本地免密与离线恢复');

  // 2. P0-1 正常完成零噪音 + no_changes 隐藏未验证条
  await page.evaluate(() => {
    store.setState((draft) => {
      draft.sessionId = 's-ok';
      draft.hasRun = true;
      draft.running = true;
      draft.validation = { report: { current: false, code: 'no_changes', reason: '' } };
      draft.thread.rows = [
        { key: 'u1', type: 'user', sequence: 1, text: '解释一下架构', attachments: [], imagePositions: [], start: 1, end: 1 },
        {
          key: 't1', type: 'turn', runIds: ['r-ok'], start: 2, end: 2, tools: [], toolIndex: {}, thinking: null,
          commentaries: [], reply: { text: '这是完整的架构说明。', preview: '', live: false },
          blocks: [{ blockId: 'b1', kind: 'text', text: '这是完整的架构说明。', settled: true, revision: 1 }],
          stats: null, agents: {}
        }
      ];
      applyEvent(draft, {
        type: 'run.ended',
        sequence: 3,
        runId: 'r-ok',
        payload: { outcome: 'COMPLETED', code: '', summary: '', changedFiles: [], checks: [], planDone: 0, planTotal: 0, openSteps: [], blockedSteps: [], nextActions: [], resumable: true }
      }, { live: true });
    });
  });
  assert.equal(await page.locator('.turn-card.is-warn, .turn-card.is-error').count(), 0, 'run.ended(COMPLETED) 不应产生警告或错误卡片');
  assert.equal(await page.locator('#verification-strip').count(), 0, '纯问答 no_changes 不应弹出未验证条');
  assert.equal(await page.locator('#run-state .run-state-label').innerText(), '就绪');

  // 3. P0-1 部分交付：事实 + 原因默认展开可见，底部唯一 ResumeBar，VerificationStrip 互斥隐藏
  await page.evaluate(() => {
    store.setState((draft) => {
      draft.sessionId = 's-partial';
      draft.hasRun = true;
      draft.running = true;
      draft.validation = { report: { current: false, code: 'no_evidence', reason: '还没有证据' } };
      draft.thread.rows = [
        { key: 'u2', type: 'user', sequence: 1, text: '重构设置页', attachments: [], imagePositions: [], start: 1, end: 1 }
      ];
      applyEvent(draft, {
        type: 'run.ended',
        sequence: 2,
        runId: 'r-partial',
        payload: {
          outcome: 'PARTIAL',
          code: 'BUDGET_LIMITED',
          summary: '本轮已完成表单拆解，因预算上限暂停，剩余验证尚未执行。',
          changedFiles: ['src/Settings.tsx'],
          checks: ['npm run typecheck -> exit 0'],
          planDone: 2,
          planTotal: 3,
          openSteps: ['补充集成测试'],
          blockedSteps: [],
          nextActions: [],
          resumable: true
        }
      }, { live: true });
    });
  });
  const partialCard = page.locator('.turn-card.is-warn');
  await partialCard.waitFor();
  const partialText = await partialCard.innerText();
  assert.match(partialText, /计划 2\/3/);
  assert.match(partialText, /已改动 1 个文件/);
  assert.match(partialText, /已执行 1 项检查/);
  assert.match(partialText, /因预算上限暂停/, '部分交付原因必须默认可见，不能藏进折叠框');
  assert.match(partialText, /补充集成测试/);
  assert.equal(await page.locator('#task-resume').count(), 1);
  assert.equal(await page.locator('#verification-strip').count(), 0, '有 ResumeBar 时 VerificationStrip 互斥隐藏');

  // 4. P0-1 模型硬失败：人话说明 + 技术详情折叠 + 去模型设置按钮 + VerificationStrip 互斥隐藏
  await page.evaluate(() => {
    store.setState((draft) => {
      draft.sessionId = 's-err';
      draft.hasRun = true;
      draft.running = true;
      draft.validation = { report: { current: false, code: 'no_evidence', reason: '无证据' } };
      draft.thread.rows = [
        { key: 'u3', type: 'user', sequence: 1, text: '帮我修复问题', attachments: [], imagePositions: [], start: 1, end: 1 }
      ];
      applyEvent(draft, {
        type: 'run.failed',
        sequence: 2,
        runId: 'r-err',
        payload: { code: 'MODEL_ERROR', message: 'HTTP 401 Unauthorized: invalid_api_key', retryable: false }
      }, { live: true });
    });
  });
  const errCard = page.locator('.turn-card.is-error');
  await errCard.waitFor();
  const errText = await errCard.innerText();
  assert.match(errText, /API Key 未配置或已失效/);
  assert.doesNotMatch(errText, /invalid_api_key/, '原始英文错误详情默认折叠，不直接甩给用户');
  await errCard.locator('.turn-card-tech > summary').click();
  await errCard.getByText(/invalid_api_key/).waitFor();
  assert.equal(await page.locator('#verification-strip').count(), 0, '硬失败时不叠放未验证条');
  await page.locator('.result-next-steps').getByRole('button', { name: '去模型设置', exact: true }).click();
  await page.locator('#settings').waitFor();
  await page.keyboard.press('Escape');

  // 5. P0-1 VERIFICATION_FAILED 与 CANCELLED 顶栏口径一致
  await page.evaluate(() => {
    store.setState({ running: false, lastOutcome: 'VERIFICATION_FAILED' });
  });
  assert.equal(await page.locator('#run-state .run-state-label').innerText(), '验证未通过');
  assert.equal(await page.locator('#run-state').getAttribute('data-tone'), 'attention');
  await page.evaluate(() => {
    store.setState({ running: false, lastOutcome: 'CANCELLED' });
  });
  assert.equal(await page.locator('#run-state .run-state-label').innerText(), '已取消');
  assert.equal(await page.locator('#run-state').getAttribute('data-tone'), 'paused');

  // 5b. 回归：PARTIAL 摘要与前一条正文重复但带事实与待办步骤时，仍保持非 compact 语义卡；NEED_INPUT 点击继续发送用户补充草稿
  await page.evaluate(() => {
    window.calls.length = 0;
    store.setState((draft) => {
      draft.sessionId = 's-need-input';
      draft.hasRun = true;
      draft.running = true;
      draft.thread.rows = [
        { key: 'u4', type: 'user', sequence: 1, text: '发布版本', attachments: [], imagePositions: [], start: 1, end: 1 },
        {
          key: 't4', type: 'turn', runIds: ['r-need'], start: 2, end: 2, tools: [], toolIndex: {}, thinking: null,
          commentaries: [], reply: { text: '请确认要发布的目标环境。', preview: '', live: false },
          blocks: [{ blockId: 'b4', kind: 'text', text: '请确认要发布的目标环境。', settled: true, revision: 1 }],
          stats: null, agents: {}
        }
      ];
      applyEvent(draft, {
        type: 'run.ended',
        sequence: 3,
        runId: 'r-need',
        payload: {
          outcome: 'NEED_INPUT',
          code: 'NEED_INPUT',
          summary: '请确认要发布的目标环境。',
          changedFiles: [],
          checks: ['npm run build -> exit 0'],
          planDone: 1,
          planTotal: 2,
          openSteps: ['确认环境后执行发布'],
          blockedSteps: ['等待指定环境'],
          nextActions: [],
          resumable: true
        }
      }, { live: true });
    });
  });
  const needCard = page.locator('.turn-card.is-warn');
  await needCard.waitFor();
  assert.equal(await needCard.evaluate((el) => el.classList.contains('is-compact')), false, '重复摘要但带事实/阻塞项时不得压成 is-compact');
  // 草稿为空点继续按钮：聚焦输入框并提示先补充，不发出 continueRun
  await page.locator('#task-resume').click();
  assert.equal(await page.evaluate(() => window.calls.length), 0, 'NEED_INPUT 草稿为空时不得空跑 continueRun');
  assert.match(await page.locator('#notice-text').innerText(), /补充信息/);
  // 输入补充正文后再点继续按钮：完整提交用户草稿正文（绝不静默丢弃草稿）
  await page.evaluate(() => { store.getState().composerApi?.setText('发布到预发环境 staging'); });
  await page.locator('#task-resume').click();
  await page.waitForFunction(() => window.calls.some(([name]) => name === 'sendMessage'));
  assert.deepEqual(
    await page.evaluate(() => window.calls.find(([name]) => name === 'sendMessage')),
    ['sendMessage', 's-need-input', '发布到预发环境 staging'],
    'NEED_INPUT 有草稿时点击继续按钮必须发送用户的补充草稿'
  );
  console.log('PASS P0-1 运行结束态零误导、事实+原因展开、错因动作、NEED_INPUT 草稿提交与互斥不叠条');

  // 6. P0-2 全局 ⌘K / Ctrl+K 命令面板（大量会话不挤命令 + 全键盘操作 + IME + 再次 ⌘K 开关 + Esc 不中止运行）
  await page.evaluate(() => {
    const many = Array.from({ length: 24 }, (_, idx) => ({
      id: `sess-${idx}`,
      title: `会话任务 ${idx}`,
      workspace: `/workspace/repo-${idx % 3}`,
      status: idx === 0 ? 'IDLE' : 'COMPLETED'
    }));
    store.setState({ sessions: many, running: false });
    store.getState().setUi({ executionMode: 'act', inspectorOpen: false });
  });
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette').waitFor();
  assert.equal(await page.locator('.modal#palette').count(), 1, '保留 #palette 与 .modal 兼容选择器');
  const input = page.locator('#palette-input');
  await input.waitFor();
  // IME 确认候选词不能误执行
  await input.fill('新任务');
  await input.dispatchEvent('keydown', { key: 'Enter', isComposing: true });
  assert.equal(await page.locator('#palette').count(), 1, 'IME 组合态 Enter 不能关闭或执行命令');

  // 搜索 plan 并直接回车切换为 Plan 模式
  await input.fill('plan');
  await page.waitForTimeout(60);
  await input.press('Enter');
  await page.locator('#palette').waitFor({ state: 'detached' });
  assert.equal(await page.evaluate(() => store.getState().ui.executionMode), 'plan');

  // 再次按 ⌘K/Ctrl+K 打开，再按一次 ⌘K/Ctrl+K 直接关闭
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette').waitFor();
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette').waitFor({ state: 'detached' });

  // 搜索检查器浏览器并按回车打开检查器 browser tab
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette-input').fill('浏览器');
  await page.waitForTimeout(60);
  await page.locator('#palette-input').press('Enter');
  await page.locator('#palette').waitFor({ state: 'detached' });
  assert.deepEqual(
    await page.evaluate(() => ({ open: store.getState().ui.inspectorOpen, tab: store.getState().ui.inspectorTab })),
    { open: true, tab: 'browser' }
  );

  // 搜索权限模式并用方向键选中后回车触发 savePermissionMode
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette-input').fill('权限');
  await page.locator('#palette').getByText('权限模式 · 逐次批准').waitFor();
  await page.locator('#palette-input').press('ArrowDown');
  await page.locator('#palette-input').press('ArrowDown');
  await page.locator('#palette-input').press('Enter');
  await page.locator('#palette').waitFor({ state: 'detached' });
  assert.ok(await page.evaluate(() => window.calls.some(([name, mode]) => name === 'savePermissionMode' && mode === 'ASK')), '键盘 ArrowDown 选择权限档位并回车执行');

  // 搜索并切换会话
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette-input').fill('会话任务 5');
  await page.locator('#palette').getByText('会话任务 5').waitFor();
  await page.locator('#palette-input').press('Enter');
  await page.locator('#palette').waitFor({ state: 'detached' });
  await page.waitForFunction(() => store.getState().sessionId === 'sess-5');

  // 运行中打开命令面板按 Esc 仅关面板，绝不中止运行
  await page.evaluate(() => {
    window.calls.length = 0;
    store.setState({ running: true, runId: 'run-live' });
  });
  await page.keyboard.press(`${mod}+k`);
  await page.locator('#palette').waitFor();
  await page.keyboard.press('Escape');
  await page.locator('#palette').waitFor({ state: 'detached' });
  assert.equal(await page.evaluate(() => window.calls.some(([name]) => name === 'cancelRun')), false, '关闭命令面板按 Esc 绝不能取消运行中的任务');
  console.log('PASS P0-2 全局 ⌘K/Ctrl+K 命令面板全键盘交互、IME、开关与 Esc 防误取消');

  // 7. 顶栏审阅按钮点击可靠性：三平台 desktop chrome 拖拽区隔离 + 无 popover tooltip 遮挡 + 连点/边界/窄屏互斥
  for (const platform of ['darwin', 'win32']) {
    const regions = await page.evaluate((plat) => {
      document.documentElement.dataset.desktopChrome = plat;
      const read = (sel) => {
        const el = document.querySelector(sel);
        if (!el) return null;
        const cs = getComputedStyle(el);
        return cs.getPropertyValue('-webkit-app-region') || cs.appRegion || '';
      };
      return {
        chrome: read('.window-chrome'),
        topbar: read('.topbar'),
        topbarRight: read('.topbar-right'),
        reviewBtn: read('#toggle-activity'),
        reviewLabel: read('#toggle-activity > span')
      };
    }, platform);
    assert.equal(regions.chrome, 'drag', `${platform} 独立窗口标题带必须保持 drag`);
    assert.equal(regions.topbar, 'no-drag', `${platform} 应用顶栏必须为 no-drag`);
    assert.equal(regions.topbarRight, 'no-drag', `${platform} 顶栏右侧容器必须为 no-drag`);
    assert.equal(regions.reviewBtn, 'no-drag', `${platform} 审阅按钮必须为 no-drag`);
    assert.equal(regions.reviewLabel, 'no-drag', `${platform} 审阅按钮内部节点必须继承 no-drag`);
  }

  await page.evaluate(() => {
    store.setState({ running: true, runStartedAt: Date.now() - 4000 });
    store.getState().setUi({ inspectorOpen: false, reviewExpanded: false, inspectorTab: 'changes' });
  });
  const reviewBtn = page.locator('#toggle-activity');
  const reviewBox = await reviewBtn.boundingBox();
  assert.ok(reviewBox && reviewBox.height >= 32, '桌面态审阅按钮高度应不小于 32px 以保证稳定点击热区');
  // 悬停 300ms 不应挂载会干扰点击的 Astryx tooltip popover，且边缘与中心点击均稳定生效
  await page.mouse.move(reviewBox.x + reviewBox.width / 2, reviewBox.y + reviewBox.height / 2);
  await page.waitForTimeout(300);
  assert.equal(await page.locator('[role="tooltip"]:popover-open').count(), 0, '顶栏审阅按钮不应挂载顶部 popover tooltip');
  await page.mouse.click(reviewBox.x + reviewBox.width - 4, reviewBox.y + 4);
  await page.waitForFunction(() => store.getState().ui.inspectorOpen === true);
  // 全屏展开审阅后再点顶栏审阅按钮，应同步收起审阅面板并清零 reviewExpanded
  await page.evaluate(() => store.getState().setUi({ reviewExpanded: true }));
  await page.mouse.click(reviewBox.x + 6, reviewBox.y + reviewBox.height - 4);
  await page.waitForFunction(() => store.getState().ui.inspectorOpen === false && store.getState().ui.reviewExpanded === false);

  // 窄屏下侧栏抽屉打开时点审阅按钮，应自动收起侧栏避免遮罩盖住审阅面板
  await page.setViewportSize({ width: 820, height: 800 });
  await page.waitForTimeout(80);
  await page.evaluate(() => store.getState().setUi({ sidebarOpen: true, inspectorOpen: false }));
  await reviewBtn.click();
  await page.waitForFunction(() => store.getState().ui.inspectorOpen === true && store.getState().ui.sidebarOpen === false);
  await page.setViewportSize({ width: 1440, height: 900 });

  // 选中靠近消息区顶部的正文时，SelectionQuote 必须落在 .topbar 下方，滚出视口后自动隐藏
  await page.evaluate(() => {
    document.documentElement.dataset.desktopChrome = 'darwin';
    store.getState().setUi({ inspectorOpen: false });
    const rows = Array.from({ length: 12 }, (_, idx) => ({
      key: `q-${idx}`,
      type: 'turn',
      runIds: [`r-q-${idx}`],
      start: idx + 1,
      end: idx + 1,
      tools: [],
      toolIndex: {},
      thinking: null,
      commentaries: [],
      reply: { text: `第 ${idx + 1} 段用于验证选中文本浮条不会盖住顶栏或窗口标题带。`.repeat(6), preview: '', live: false },
      blocks: [{ blockId: `b-q-${idx}`, kind: 'text', text: `第 ${idx + 1} 段用于验证选中文本浮条不会盖住顶栏或窗口标题带。`.repeat(6), settled: true, revision: 1 }],
      stats: null,
      agents: {}
    }));
    store.setState({ sessionId: 'sess-quote', thread: { ...store.getState().thread, rows, windowEvents: [] } });
  });
  await page.locator('.thread .msg-assistant').first().waitFor();
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  const quoteTop = await page.evaluate(() => {
    const thread = document.querySelector('.thread');
    thread.scrollTop = 0;
    const p = thread.querySelector('.msg-assistant p') || thread.querySelector('.msg-assistant');
    const range = document.createRange();
    range.selectNodeContents(p);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
    document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));
    return { topbarBottom: Math.round(document.querySelector('.topbar').getBoundingClientRect().bottom) };
  });
  const quoteBar = page.locator('.selection-actions');
  await quoteBar.waitFor();
  const quoteBox = await quoteBar.boundingBox();
  assert.ok(quoteBox && quoteBox.y >= quoteTop.topbarBottom, `SelectionQuote top (${quoteBox?.y}) 不得盖住顶栏 (bottom=${quoteTop.topbarBottom})`);
  await page.evaluate(() => {
    const thread = document.querySelector('.thread');
    thread.scrollTop = thread.scrollHeight;
    thread.dispatchEvent(new Event('scroll'));
  });
  await quoteBar.waitFor({ state: 'detached' });
  await page.evaluate(() => {
    window.getSelection()?.removeAllRanges();
    delete document.documentElement.dataset.desktopChrome;
  });
  console.log('PASS 顶栏审阅按钮拖拽区隔离、边缘点击、状态清零、窄屏互斥与选中浮条防遮挡');

  assert.deepEqual(pageErrors, [], '运行全程不允许产生未捕获前端异常');
  console.log('ALL PASS workbench-ux-smoke');
} finally {
  await browser.close();
  await server.close();
}
