import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

const ROOT = new URL('..', import.meta.url);

const SQUAD_D_TSX = [
  'src/components/Composer.tsx',
  'src/components/MessageQueue.tsx',
  'src/components/composer/ComposerDocks.tsx',
  'src/components/composer/ComposerToolbar.tsx',
  'src/components/composer/ComposerSuggestions.tsx',
  'src/components/composer/ApprovalDock.tsx',
  'src/components/composer/QuestionDock.tsx',
  'src/components/composer/ChangesStripDock.tsx',
  'src/components/composer/BrowserHandoffDock.tsx',
  'src/components/composer/ResumeAndAgentDock.tsx',
  'src/components/composer/dock-helpers.tsx'
];

const SQUAD_D_CSS = [
  'src/components/composer/composer.css',
  'src/components/pdf-attachment.css',
  'src/components/model/model-picker.css'
];

const LEGACY_CSS_VARS = [
  '--bg', '--bg-soft', '--side-bg', '--toolbar-bg',
  '--panel', '--panel-2', '--panel-3', '--surface-2', '--ui-surface-2',
  '--line', '--border', '--line-2', '--line-soft', '--line-strong', '--composer-edge',
  '--ink', '--text', '--ink-2', '--muted', '--ink-soft', '--dim', '--ink-faint',
  '--accent', '--accent-soft', '--accent-line', '--on-accent',
  '--ok', '--warn', '--err', '--danger', '--violet',
  '--r-sm', '--r-md', '--r-lg', '--sheet-radius',
  '--ui-control', '--ui-row', '--ui-radius', '--ui-hover', '--ui-selected', '--ui-field',
  '--sans', '--mono'
];

function stripCssComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

test('Squad D TSX files have zero raw <button> tags and zero root @astryxdesign/core barrel imports', async () => {
  for (const rel of SQUAD_D_TSX) {
    const src = await readFile(new URL(rel, ROOT), 'utf8');
    assert.equal(/<button\b/.test(src), false, `${rel} must not contain raw <button> elements`);
    assert.equal(/from\s+['"]@astryxdesign\/core['"]/.test(src), false, `${rel} must not import root @astryxdesign/core barrel`);
    assert.equal(/from\s+['"]@astryxdesign\/core\/(Button|IconButton)['"]/.test(src), false, `${rel} should use src/components/ui primitives instead of raw Astryx Button/IconButton`);
  }
});

test('Squad D CSS files use 100% authoritative semantic tokens with zero hardcoded colors, gradients, blur, !important, or sub-11px text', async () => {
  const legacyPattern = new RegExp(`var\\(\\s*(${LEGACY_CSS_VARS.map((v) => v.replace(/[-/\\^$*+?.()|[\]{}]/g, '\\$&')).join('|')})(?=[,\\s)])`);
  for (const rel of SQUAD_D_CSS) {
    const raw = await readFile(new URL(rel, ROOT), 'utf8');
    const css = stripCssComments(raw);
    assert.equal(/#[0-9a-fA-F]{3,8}\b/.test(css), false, `${rel} must not contain hardcoded hex colors`);
    assert.equal(/\brgba?\s*\(/.test(css), false, `${rel} must not contain hardcoded rgb/rgba colors`);
    assert.equal(/linear-gradient|radial-gradient|conic-gradient/i.test(css), false, `${rel} must not use decorative gradients`);
    for (const match of css.matchAll(/backdrop-filter\s*:\s*([^;}]+)/gi)) {
      assert.equal(match[1].trim(), 'none', `${rel} must not use backdrop-filter ${match[1].trim()}`);
    }
    assert.equal(/!important\b/i.test(css), false, `${rel} must not use !important`);
    const legacyMatch = css.match(legacyPattern);
    assert.equal(legacyMatch, null, `${rel} uses legacy CSS token ${legacyMatch?.[1]}`);
    for (const match of css.matchAll(/font-size\s*:\s*([0-9.]+)px/g)) {
      assert.ok(Number(match[1]) >= 11, `${rel} has font-size ${match[1]}px below 11px floor`);
    }
  }
});

test('composer.css enforces hero elevation, unified dock stack, a11y focus, VisuallyHidden safety, and MessageQueue invariants', async () => {
  const css = stripCssComments(readCssBundle(new URL('src/components/composer/composer.css', ROOT)));
  assert.ok(css.includes('box-shadow: var(--shadow-composer)'), 'Hero composer must use --shadow-composer');
  assert.ok(css.includes('border-radius: var(--radius-lg)'), 'Hero composer must use --radius-lg (12px)');
  assert.ok(css.includes('background: var(--action-primary-bg)'), '#send must use --action-primary-bg');
  assert.ok(css.includes('color: var(--action-primary-ink)'), '#send must use --action-primary-ink');
  assert.ok(css.includes('#model-chip:focus-visible'), '#model-chip must preserve visible keyboard focus ring');
  assert.ok(/\.message-queue\.message-queue\s*\{[^}]*overflow\s*:\s*visible\b/.test(css), 'MessageQueue must stay overflow: visible for sticky header');
  assert.ok(/\.queue-head-row\s*\{[^}]*position\s*:\s*sticky\b/.test(css), 'Queue header must stay position: sticky');
  assert.ok(/\.queue-list\s*\{[^}]*overflow\s*:\s*visible\b/.test(css), 'Queue list must stay overflow: visible for single-scroll container');
  assert.ok(/\.queue-actions\s*\{[^}]*opacity\s*:\s*1\b/.test(css), 'Queue actions container must remain opacity: 1');
  assert.ok(/\.queue-actions\s*>\s*:not\(\.queue-steer-action\)\s*\{[^}]*opacity\s*:\s*1\b/.test(css), 'Queue action items must keep opacity: 1 for WCAG AA contrast');
  // Never style Astryx <VisuallyHidden role="status"> span inside ActionButton
  for (const btnClass of ['#model-chip', '\\.composer-permission-option', '\\.ref-item', '\\.question-option', '\\.agents-dock-head', '\\.queue-head', '\\.queue-text\\.pilot-btn']) {
    const bareSpan = new RegExp(`${btnClass}[^>]*>\\s*span(?!:not\\(\\[role="status"\\]\\))`);
    assert.equal(bareSpan.test(css), false, `composer.css must filter :not([role="status"]) on ${btnClass} > span`);
  }
});

test('Composer and MessageQueue import composer.css and ComposerDocks preserves all named exports', async () => {
  const composerSrc = await readFile(new URL('src/components/Composer.tsx', ROOT), 'utf8');
  const queueSrc = await readFile(new URL('src/components/MessageQueue.tsx', ROOT), 'utf8');
  const docksSrc = await readFile(new URL('src/components/composer/ComposerDocks.tsx', ROOT), 'utf8');
  assert.ok(composerSrc.includes("import './composer/composer.css'"), 'Composer.tsx must import ./composer/composer.css');
  assert.ok(composerSrc.indexOf("import './conversation.css'") < composerSrc.indexOf("import './composer/composer.css'"), 'composer.css must be imported after conversation.css');
  assert.ok(queueSrc.includes("import './composer/composer.css'"), 'MessageQueue.tsx must import ./composer/composer.css for standalone fixtures');
  for (const symbol of ['ResumeBar', 'ApprovalDock', 'QuestionDock', 'AgentDock', 'ComposerChangesStrip', 'BrowserControlDock', 'BrowserHandoffDock', 'ComposerTopDocks']) {
    assert.ok(docksSrc.includes(symbol), `ComposerDocks.tsx must continue exporting ${symbol}`);
  }
});

test('ComposerToolbar avoids Astryx tooltip on #send and #steer-current to preserve native disabled semantics', async () => {
  const toolbarSrc = await readFile(new URL('src/components/composer/ComposerToolbar.tsx', ROOT), 'utf8');
  assert.equal(/\btooltip=/.test(toolbarSrc), false, 'ComposerToolbar must use native title rather than Astryx tooltip prop');
  assert.equal(/\bactive=/.test(toolbarSrc), false, 'ComposerToolbar popup/menu triggers must not pass active prop (avoids aria-pressed conflict)');
});

function ensureNodeBrowserGlobals() {
  if (typeof globalThis.window !== 'undefined') return;
  const storage = new Map();
  const mockStorage = {
    get length() { return storage.size; },
    key: (index) => [...storage.keys()][index] ?? null,
    getItem: (key) => (storage.has(key) ? storage.get(key) : null),
    setItem: (key, value) => storage.set(key, String(value)),
    removeItem: (key) => storage.delete(key),
    clear: () => storage.clear()
  };
  globalThis.localStorage = mockStorage;
  globalThis.sessionStorage = mockStorage;
  globalThis.window = {
    fetch: async () => new Response('{}', { status: 200 }),
    localStorage: mockStorage,
    sessionStorage: mockStorage,
    location: { origin: 'http://127.0.0.1:8080', pathname: '/', search: '', hash: '', href: 'http://127.0.0.1:8080/' },
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })
  };
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

test('ComposerSuggestions groups slash commands, preserves prefixes for mode/skill commands, and renders accessible markup', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { QUICK_COMMANDS } = await import('../src/lib/commands.js');
  const { toSkillCommands, mergeCommands } = await import('../src/lib/skills.js');
  const {
    ComposerSuggestions,
    groupSlashCommands,
    resolveSlashSelection,
    resolveSlashCommandChip
  } = await import('../src/components/composer/ComposerSuggestions.tsx');

  const merged = mergeCommands(QUICK_COMMANDS, toSkillCommands([
    { name: 'release-notes', description: '生成版本发布说明', command: '/release', argumentHint: '[版本范围]' }
  ]));

  const { ordered, groups } = groupSlashCommands(merged);
  assert.deepEqual(groups.map((g) => g.meta.key), ['mode', 'skill', 'command']);
  assert.equal(ordered.length, merged.length);
  const flatIndices = groups.flatMap((g) => g.entries.map((entry) => entry.index));
  assert.deepEqual(flatIndices, ordered.map((_, i) => i), '分组后键盘索引必须与渲染顺序严格一致');

  for (const name of ['/goal', '/plan', '/review', '/browser', '/ego-browser', '/compact', '/schedule', '/release']) {
    const cmd = ordered.find((item) => item.name === name);
    assert.equal(resolveSlashSelection(cmd), `${name} `, `${name} 选中后应保留前缀并附带尾部空格`);
    const chip = resolveSlashCommandChip(cmd);
    assert.equal(chip?.command, name, `${name} 应渲染成保留命令名的行内芯片`);
    assert.equal(chip?.label, cmd.label);
    assert.equal(chip?.kind, name === '/release' ? 'skill' : 'mode');
  }
  const testCmd = ordered.find((item) => item.name === '/test');
  assert.match(resolveSlashSelection(testCmd), /运行项目测试/, '展开型指令应调用 expandQuickCommand');
  assert.equal(resolveSlashCommandChip(testCmd), null, '展开成自然语言的快捷指令不渲染命令芯片');

  const html = renderToStaticMarkup(
    React.createElement(ComposerSuggestions, {
      open: true,
      refMenu: null,
      items: ordered,
      menuIndex: 0,
      onHoverIndex: () => {},
      onPickRef: () => {},
      onPickSlash: () => {}
    })
  );
  assert.match(html, /composer-suggestions-group-label[^>]*>模式与控制</);
  assert.match(html, /composer-suggestions-group-label[^>]*>已安装技能</);
  assert.match(html, /composer-suggestions-group-label[^>]*>快捷指令</);
  assert.match(html, /composer-slash-cmd[^>]*>\/goal</);
  assert.match(html, /composer-slash-tag is-mode[^>]*>模式</);
  assert.match(html, /composer-slash-tag is-skill[^>]*>技能</);
  assert.match(html, /composer-slash-tag is-command[^>]*>快捷</);
  assert.match(html, /\[长期目标或完整交付要求\]/);
  assert.match(html, /id="composer-option-0"[^>]*aria-selected="true"/);
});

test('submitInput routes /compact, /schedule, /plan, /goal, and /browser with strict word boundaries', async () => {
  ensureNodeBrowserGlobals();
  const { useStore } = await import('../src/store.js');
  const { api } = await import('../src/api.js');
  const { initialThread } = await import('../src/thread-reducer.js');

  const savedStore = useStore.getState();
  const originalApi = { ...api };
  const sent = [];
  const notices = [];
  const compactCalls = [];
  let seq = 0;

  api.submissionToken = async () => ({ requestId: `slash-req-${++seq}` });
  api.acknowledgeSubmission = async () => ({ acknowledged: true });
  api.sendMessage = async (sessionId, body) => {
    sent.push({ sessionId, body });
    return { sessionId, runId: `run-${seq}` };
  };

  try {
    useStore.setState({
      sessionId: null,
      sessionEpoch: 1,
      running: false,
      compactingContext: false,
      skills: [],
      thread: initialThread(),
      modelReady: () => true,
      loadSessions: async () => [],
      loadQueue: async () => {},
      compactContext: async (focus) => {
        compactCalls.push(focus);
        return true;
      },
      showNotice: (message) => notices.push(message)
    });

    // 1. /compact 无会话：提示并返回 true，不发消息
    assert.equal(await useStore.getState().submitInput('/compact'), true);
    assert.equal(sent.length, 0);
    assert.equal(compactCalls.length, 0);
    assert.match(notices.at(-1), /当前尚无会话内容可压缩/);

    // 2. /compact 有会话 + 保留焦点（忽略大小写）
    useStore.setState({ sessionId: 'session-1' });
    assert.equal(await useStore.getState().submitInput('/COMPACT 保留接口契约'), true);
    assert.equal(sent.length, 0);
    assert.deepEqual(compactCalls, ['保留接口契约']);

    // 3. /schedule 无参数：打开定时管理面板
    useStore.getState().setUi({ schedulesOpen: false });
    assert.equal(await useStore.getState().submitInput('/schedule'), true);
    assert.equal(useStore.getState().ui.schedulesOpen, true);
    assert.equal(sent.length, 0);

    // 4. /schedule 带参数：转为明确中文定时提示发给后端
    assert.equal(await useStore.getState().submitInput('/schedule 每天早上9点检查构建'), true);
    assert.equal(sent.length, 1);
    assert.match(sent.at(-1).body.content, /定时任务.*每天早上9点检查构建/);

    // 5. /plan 无参数：切到 plan 模式并提示，不发消息
    useStore.getState().setUi({ executionMode: 'act' });
    assert.equal(await useStore.getState().submitInput('/PLAN'), true);
    assert.equal(useStore.getState().ui.executionMode, 'plan');
    assert.match(notices.at(-1), /已切换至只读规划模式，可继续描述要规划的任务/);
    assert.equal(sent.length, 1);

    // 6. /plan 带参数：切到 plan 模式并以 mode='plan' 发送剩余需求正文
    useStore.getState().setUi({ executionMode: 'act' });
    assert.equal(await useStore.getState().submitInput('/plan 分析登录流程改造'), true);
    assert.equal(useStore.getState().ui.executionMode, 'plan');
    assert.equal(sent.length, 2);
    assert.equal(sent.at(-1).body.mode, 'plan');
    assert.equal(sent.at(-1).body.content, '分析登录流程改造');

    // 7. /goal 与 /browser 在 plan 模式下仍强制本轮 mode='act' 并透传原文
    useStore.getState().setUi({ executionMode: 'plan' });
    assert.equal(await useStore.getState().submitInput('/goal 端到端交付前端改版'), true);
    assert.equal(sent.at(-1).body.mode, 'act');
    assert.equal(sent.at(-1).body.content, '/goal 端到端交付前端改版');

    assert.equal(await useStore.getState().submitInput('/BROWSER 打开 https://example.com 验收'), true);
    assert.equal(sent.at(-1).body.mode, 'act');
    assert.equal(sent.at(-1).body.content, '/BROWSER 打开 https://example.com 验收');

    // 7b. /ego-browser 在 plan 模式下同样强制 mode='act'（无论是否已加载 ego-browser 技能）
    assert.equal(await useStore.getState().submitInput('/ego-browser 检查已登录页面'), true);
    assert.equal(sent.at(-1).body.mode, 'act');
    assert.equal(sent.at(-1).body.content, '/ego-browser 检查已登录页面');
    assert.equal(sent.at(-1).body.skill, undefined);

    useStore.setState({
      skills: [{ name: 'ego-browser', description: 'Ego Lite 外部技能', source: 'user', enabled: true, eager: true }]
    });
    assert.equal(await useStore.getState().submitInput('/EGO-BROWSER 打开控制台'), true);
    assert.equal(sent.at(-1).body.mode, 'act');
    assert.equal(sent.at(-1).body.skill, 'ego-browser');
    assert.equal(sent.at(-1).body.content, '打开控制台');
    useStore.setState({ skills: [] });

    // 8. 词边界护栏：/planner 不应误命中 /plan
    useStore.getState().setUi({ executionMode: 'act' });
    assert.equal(await useStore.getState().submitInput('/planner 说明'), true);
    assert.equal(useStore.getState().ui.executionMode, 'act');
    assert.equal(sent.at(-1).body.mode, 'act');
    assert.equal(sent.at(-1).body.content, '/planner 说明');

    const beforeEffort = sent.length;
    for (const level of ['minimal', 'xhigh', 'off', 'low', 'medium', 'max']) {
      assert.equal(await useStore.getState().submitInput(`/effort ${level}`), true);
      assert.equal(useStore.getState().ui.reasoningEffort, level);
    }
    assert.equal(await useStore.getState().submitInput('/effort'), false);
    assert.equal(await useStore.getState().submitInput('/effort hihg 不应发送'), false);
    assert.equal(await useStore.getState().submitInput('/effort low', [{ name: 'note.txt' }]), false);
    assert.equal(sent.length, beforeEffort, '设置档位、误拼和有附件无正文时不能当普通任务发出');
    assert.equal(await useStore.getState().submitInput('/effort XHIGH\n仅此一条\n保留换行'), true);
    assert.equal(sent.at(-1).body.content, '仅此一条\n保留换行');
    assert.equal(sent.at(-1).body.reasoningEffort, 'xhigh');
    assert.equal(await useStore.getState().submitInput('/effort auto 跟随模型'), true);
    assert.equal(sent.at(-1).body.reasoningEffort, undefined);
    assert.equal(useStore.getState().ui.reasoningEffort, 'max');
    assert.equal(await useStore.getState().submitInput('/effort none'), true);
    assert.equal(useStore.getState().ui.reasoningEffort, 'off');
    assert.equal(await useStore.getState().submitInput('/effort auto'), true);
    assert.equal(useStore.getState().ui.reasoningEffort, '');
  } finally {
    Object.assign(api, originalApi);
    useStore.setState(savedStore);
  }
});

test('TaskContract GOAL mode badge and ThreadEmptyState slash shortcuts render cleanly', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { TaskContractView } = await import('../src/components/modals/TaskContract.tsx');
  const { ThreadEmptyState } = await import('../src/components/thread/ThreadEmptyState.tsx');

  const goalHtml = renderToStaticMarkup(React.createElement(TaskContractView, {
    task: {
      originalGoal: '持续推进端到端重构',
      status: 'ACTIVE',
      constraints: [],
      acceptance: [],
      execution: { mode: 'GOAL', phase: 'NOT_RUN' }
    }
  }));
  assert.match(goalHtml, /task-contract is-goal-mode/);
  assert.match(goalHtml, /task-contract-label is-goal-badge[^>]*>目标推进</);

  const directHtml = renderToStaticMarkup(React.createElement(TaskContractView, {
    task: {
      originalGoal: '常规约束任务',
      status: 'ACTIVE',
      constraints: ['只改前端'],
      acceptance: [],
      execution: { mode: 'DIRECT', phase: 'NOT_RUN' }
    }
  }));
  assert.match(directHtml, /class="task-contract-label">任务目标</);
  assert.doesNotMatch(directHtml, /is-goal-badge/);

  const emptyHtml = renderToStaticMarkup(React.createElement(ThreadEmptyState));
  assert.match(emptyHtml, /empty-slash-bar/);
  assert.match(emptyHtml, /\/goal/);
  assert.match(emptyHtml, /持续推进/);
  assert.match(emptyHtml, /\/plan/);
  assert.match(emptyHtml, /只读规划/);
  assert.match(emptyHtml, /\/review/);
  assert.match(emptyHtml, /独立审查/);
  assert.match(emptyHtml, /\/browser/);
  assert.match(emptyHtml, /浏览器任务/);
});

test('ComposerToolbar keeps dedicated stop button visible while typing during active run (Antigravity parity)', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { useStore } = await import('../src/store.js');
  const { resolveComposerAction } = await import('../src/lib/composer-state.js');
  const { ComposerToolbar } = await import('../src/components/composer/ComposerToolbar.tsx');

  const saved = useStore.getState();
  const origUseSyncExternalStore = React.useSyncExternalStore;
  React.useSyncExternalStore = (subscribe, getSnapshot) => origUseSyncExternalStore(subscribe, getSnapshot, getSnapshot);
  useStore.setState({
    running: true,
    cancelling: false,
    permissionMode: 'AUTO',
    settingsData: { model: 'deepseek-flash', modelEndpoint: 'https://api.deepseek.com', modelApiKeySet: true }
  });
  try {
    const queueAction = resolveComposerAction({ running: true, hasText: true, composerEnabled: true });
    assert.equal(queueAction.mode, 'queue');
    assert.equal(queueAction.stop, false);
    assert.equal(queueAction.label, '加入下一步');

    const html = renderToStaticMarkup(React.createElement(ComposerToolbar, {
      sessionId: 'ses-1',
      sessionEpoch: 1,
      workspace: '/tmp/ws',
      executionMode: 'act',
      submitting: false,
      pendingFiles: 0,
      voiceBusy: false,
      steerPending: false,
      hasDraftText: true,
      attachmentCount: 0,
      sendAction: queueAction,
      sendTitle: '加入下一步 (Enter)',
      sendShortcut: 'Enter',
      voiceFeedbackRef: { current: null },
      openContextRef: { current: null },
      onAddFiles: () => {},
      onClearSuggestions: () => {},
      onTriggerSlash: () => {},
      onSteer: async () => {},
      onVoiceBusy: () => {},
      onVoiceText: () => {}
    }));
    assert.match(html, /id="composer-plus-chip"/, '加号入口常驻');
    assert.match(html, /id="perm-chip"[\s\S]*工作区内修改/, '权限短词常驻底栏');
    assert.match(html, /id="model-chip"[\s\S]*deepseek-flash/, '模型名常驻底栏');
    assert.match(html, /id="context-chip"/, '运行中保留紧凑用量圆环');
    assert.match(html, /id="stop-run"/, '运行中输入草稿时仍保留独立停止按钮');
    assert.match(html, /id="send"[\s\S]*加入下一步/, '运行中输入草稿时发送按钮显示为「加入下一步」');
    assert.doesNotMatch(html, /id="steer-current"/, '底栏不再弹出重复的「纠正本轮」按钮');
    assert.doesNotMatch(html, /voice-button|composer-phase-badge|effort-menu|schedule-compose/, '底栏不再直接堆放语音、阶段徽标、力度或定时开关');

    const stopAction = resolveComposerAction({ running: true, hasText: false, composerEnabled: true });
    assert.equal(stopAction.stop, true);
    const stopOnlyHtml = renderToStaticMarkup(React.createElement(ComposerToolbar, {
      sessionId: 'ses-1',
      sessionEpoch: 1,
      workspace: '/tmp/ws',
      executionMode: 'act',
      submitting: false,
      pendingFiles: 0,
      voiceBusy: false,
      steerPending: false,
      hasDraftText: false,
      attachmentCount: 0,
      sendAction: stopAction,
      sendTitle: stopAction.title,
      sendShortcut: 'Escape',
      voiceFeedbackRef: { current: null },
      openContextRef: { current: null },
      onAddFiles: () => {},
      onClearSuggestions: () => {},
      onTriggerSlash: () => {},
      onSteer: async () => {},
      onVoiceBusy: () => {},
      onVoiceText: () => {}
    }));
    assert.doesNotMatch(stopOnlyHtml, /id="stop-run"/, '运行中草稿为空时主按钮本身就是停止键，不重复渲染 #stop-run');
    assert.match(stopOnlyHtml, /id="send"[^>]*aria-label="停止当前任务"/, '运行中草稿为空时 #send 切换为停止当前任务');
    assert.match(stopOnlyHtml, /id="perm-chip"/, '运行中草稿为空时权限短词仍保留');
    assert.match(stopOnlyHtml, /id="model-chip"/, '运行中草稿为空时模型名仍保留');
    assert.match(stopOnlyHtml, /id="context-chip"/, '运行中草稿为空时紧凑用量圆环仍保留');

    const toolbarSrc = await readFile(new URL('src/components/composer/ComposerToolbar.tsx', ROOT), 'utf8');
    assert.match(toolbarSrc, /id="voice-input-menu-item"/, '语音输入收口在加号菜单内');
  } finally {
    React.useSyncExternalStore = origUseSyncExternalStore;
    useStore.setState(saved);
  }
});

test('Antigravity workflow combo presets, progressive slash folding, and inline code editor keys work cleanly', async () => {
  ensureNodeBrowserGlobals();
  const {
    WORKFLOW_PRESETS,
    WORKSPACE_WORKFLOW_PRESETS,
    resolveActiveWorkflowPreset,
    resolveWorkspaceWorkflowPreset
  } = await import('../src/lib/permission.ts');
  const { QUICK_COMMANDS } = await import('../src/lib/commands.js');
  const { selectVisibleSlashCommands } = await import('../src/components/composer/ComposerSuggestions.tsx');
  const { applyCodeEditorKey } = await import('../src/components/inspector/preview-pair.ts');

  // 1. 组合拳预设映射覆盖全部核心模式，自定义组合返回 null 以自动展开微调区
  assert.equal(WORKFLOW_PRESETS.length, 4);
  assert.equal(WORKSPACE_WORKFLOW_PRESETS.length, 4);
  assert.equal(resolveActiveWorkflowPreset({ executionMode: 'act', permissionMode: 'AUTO', completionChecks: false }), 'fast');
  assert.equal(resolveActiveWorkflowPreset({ executionMode: 'act', permissionMode: 'AUTO_EDIT', completionChecks: false }), 'safe_edit');
  assert.equal(resolveActiveWorkflowPreset({ executionMode: 'act', permissionMode: 'ASK', completionChecks: true }), 'review');
  assert.equal(resolveActiveWorkflowPreset({ executionMode: 'plan', permissionMode: 'AUTO', completionChecks: false }), 'planning');
  assert.equal(resolveActiveWorkflowPreset({ executionMode: 'act', permissionMode: 'READ_ONLY', completionChecks: false }), null);
  assert.equal(resolveActiveWorkflowPreset({ executionMode: 'act', permissionMode: 'AUTO', completionChecks: true }), null);
  assert.equal(resolveWorkspaceWorkflowPreset({ permissionMode: 'READ_ONLY', completionChecks: false }), 'readonly');
  assert.equal(resolveWorkspaceWorkflowPreset({ permissionMode: 'ASK', completionChecks: false }), null);

  // 2. 裸 `/` 自动折叠低频编排模式 /swarm、/pipeline，输入关键词立即命中
  const bare = selectVisibleSlashCommands(QUICK_COMMANDS, '');
  assert.deepEqual(bare.hiddenAdvancedModes, ['/swarm', '/pipeline']);
  assert.ok(bare.ordered.some((item) => item.name === '/teamwork'));
  assert.equal(bare.ordered.some((item) => item.name === '/swarm'), false);
  assert.equal(bare.ordered.some((item) => item.name === '/pipeline'), false);
  const swarmSearch = selectVisibleSlashCommands(QUICK_COMMANDS, 'swarm');
  assert.deepEqual(swarmSearch.hiddenAdvancedModes, []);
  assert.ok(swarmSearch.ordered.some((item) => item.name === '/swarm'));
  const pipeSearch = selectVisibleSlashCommands(QUICK_COMMANDS, '流水线');
  assert.ok(pipeSearch.ordered.some((item) => item.name === '/pipeline'));

  // 3. 行内代码编辑器 Tab / Shift+Tab / Enter 缩进体验
  const tabSingle = applyCodeEditorKey('const a = 1;', 0, 0, 'Tab', false);
  assert.deepEqual(tabSingle, { value: '  const a = 1;', selectionStart: 2, selectionEnd: 2 });
  const tabMulti = applyCodeEditorKey('a()\nb()', 0, 7, 'Tab', false);
  assert.equal(tabMulti?.value, '  a()\n  b()');
  const shiftTab = applyCodeEditorKey('  a()\n  b()', 2, 11, 'Tab', true);
  assert.equal(shiftTab?.value, 'a()\nb()');
  const enterIndent = applyCodeEditorKey('  if (ok) {', 11, 11, 'Enter', false);
  assert.deepEqual(enterIndent, { value: '  if (ok) {\n  ', selectionStart: 14, selectionEnd: 14 });
});
