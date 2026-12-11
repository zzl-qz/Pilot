import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import * as nodeModule from 'node:module';
import test from 'node:test';

nodeModule.registerHooks?.({
  load(url, context, nextLoad) {
    if (url.endsWith('.css')) return { format: 'module', shortCircuit: true, source: 'export default {};' };
    return nextLoad(url, context);
  }
});

const ROOT = new URL('..', import.meta.url);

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

test('NavigationRail 与 Sidebar 区分全文搜索与会话列表筛选，并提供温和的待审记忆横幅', async () => {
  ensureNodeBrowserGlobals();
  const navSrc = await readFile(new URL('src/components/NavigationRail.tsx', ROOT), 'utf8');
  const sidebarSrc = await readFile(new URL('src/components/Sidebar.tsx', ROOT), 'utf8');
  const sidebarCss = await readFile(new URL('src/components/sidebar.css', ROOT), 'utf8');

  assert.match(navSrc, /id="nav-message-search"[\s\S]*label="搜索消息与书签"[\s\S]*tooltip="全文搜索消息与书签"/);
  assert.match(sidebarSrc, /id="session-search"[\s\S]*label="搜索对话"[\s\S]*placeholder="筛选对话列表"/);
  assert.match(sidebarSrc, /id="sidebar-memory-banner"/);
  assert.match(sidebarSrc, /条新沉淀的规范记忆待审阅/);
  assert.match(sidebarSrc, /label="去审阅"/);
  assert.match(sidebarSrc, /label="暂不提醒"/);
  assert.match(sidebarSrc, /settingsOpen:\s*true,\s*settingsSection:\s*'memory'/);
  assert.match(sidebarSrc, /dismissedDraftCount !== pendingMemoryDrafts/);
  assert.match(sidebarCss, /\.sidebar-memory-banner\b/);

  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { NavigationRail } = await import('../src/components/NavigationRail.tsx');
  const { Sidebar } = await import('../src/components/Sidebar.tsx');

  const navHtml = renderToStaticMarkup(React.createElement(NavigationRail));
  assert.match(navHtml, /id="nav-message-search"/);
  assert.match(navHtml, /aria-label="搜索消息与书签"/);
  assert.match(navHtml, /title="全文搜索消息与书签"/);
  assert.match(navHtml, /rail-tooltip[^>]*>全文搜索消息与书签</);

  const sidebarHtml = renderToStaticMarkup(React.createElement(Sidebar));
  assert.match(sidebarHtml, /id="session-search"[^>]*placeholder="筛选对话列表"/);
  assert.doesNotMatch(sidebarHtml, /id="sidebar-memory-banner"/, '默认待审记忆为 0 时不显示横幅');
});

test('ComposerToolbar 清晰区分执行模式与权限档位，支持 `/` 按钮触发并在未配置模型时直达模型设置', async () => {
  ensureNodeBrowserGlobals();
  const { permissionOf } = await import('../src/lib/permission.ts');
  const {
    ComposerToolbar,
    formatPermissionChipLabel,
    formatPermissionChipTitle,
    shouldPromptModelSetup
  } = await import('../src/components/composer/ComposerToolbar.tsx');
  const { computeSlashInsertion } = await import('../src/components/Composer.tsx');

  // 1. READ_ONLY 文案明确区别于只读规划模式
  const readOnly = permissionOf('READ_ONLY');
  assert.equal(readOnly.label, '只读');
  assert.equal(readOnly.hint, '执行模式下也禁止改文件与跑写命令');

  // 2. plan 模式下的组合标签与提示语
  assert.equal(formatPermissionChipLabel('act', 'ASK'), '逐次批准');
  assert.equal(formatPermissionChipLabel('plan', 'ASK'), '规划 · 逐次批准');
  assert.equal(formatPermissionChipLabel('plan', 'AUTO'), '规划 · 完全放行');
  assert.equal(formatPermissionChipLabel('plan', 'READ_ONLY'), '规划 · 只读');
  assert.equal(
    formatPermissionChipTitle('plan', 'ASK'),
    '当前为只读规划模式（不改文件）；切回执行模式后将按「逐次批准」生效'
  );
  assert.match(formatPermissionChipTitle('act', 'AUTO_EDIT'), /执行模式.*自动改文件/);

  // 3. `/` 按钮插入逻辑：空文本、尾空格、已有正文、防重复 `//`
  assert.equal(computeSlashInsertion(''), '/');
  assert.equal(computeSlashInsertion('请检查 '), '/');
  assert.equal(computeSlashInsertion('第一行\n'), '/');
  assert.equal(computeSlashInsertion('请检查'), ' /');
  assert.equal(computeSlashInsertion('/'), '');
  assert.equal(computeSlashInsertion('请检查 /'), '');
  assert.equal(computeSlashInsertion('src/App.tsx'), ' /');

  // 4. 未配置模型直达 CTA 判定：保护冷启动桩与已有端点场景
  assert.equal(shouldPromptModelSetup(null, []), false);
  assert.equal(shouldPromptModelSetup({}, []), false);
  assert.equal(shouldPromptModelSetup({ model: '', modelEndpoint: '', modelApiKeySet: false }, []), true);
  assert.equal(shouldPromptModelSetup({ model: '', modelEndpoint: 'https://api.openai.com/v1', modelApiKeySet: false }, []), true);
  assert.equal(shouldPromptModelSetup({ model: 'gpt-4o', modelEndpoint: 'https://api.openai.com/v1', modelApiKeySet: false }, []), true);
  assert.equal(shouldPromptModelSetup({ model: '', modelEndpoint: 'https://saved.example/v1', modelApiKeySet: true }, []), false);
  assert.equal(shouldPromptModelSetup({ model: '', modelEndpoint: 'http://127.0.0.1:11434/v1', modelApiKeySet: false }, []), false);
  assert.equal(shouldPromptModelSetup({ model: 'qwen2.5-coder:14b', modelEndpoint: 'http://127.0.0.1:11434/v1', modelApiKeySet: false }, []), false);
  assert.equal(shouldPromptModelSetup({ model: 'gpt-5', modelEndpoint: 'https://api.example.com/v1', modelApiKeySet: true }, []), false);
  assert.equal(shouldPromptModelSetup({ model: '', modelEndpoint: '', modelApiKeySet: false }, ['gpt-5']), false);

  // 5. 工具栏渲染与静态契约验证
  const toolbarSrc = await readFile(new URL('src/components/composer/ComposerToolbar.tsx', ROOT), 'utf8');
  assert.doesNotMatch(toolbarSrc, /id="notes-chip"/, 'ComposerToolbar 不再重复放置 #notes-chip');
  assert.match(toolbarSrc, /id="slash-chip"/);
  assert.match(toolbarSrc, /label="快捷指令与技能"/);
  assert.match(toolbarSrc, /权限档位（切回执行模式后生效）/);
  assert.match(toolbarSrc, /先梳理方案再动手，确认后切回执行模式/);
  assert.match(toolbarSrc, /配置模型 →/);
  assert.match(toolbarSrc, /settingsOpen:\s*true,\s*settingsSection:\s*'model'/);

  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const html = renderToStaticMarkup(React.createElement(ComposerToolbar, {
    sessionId: 's1',
    sessionEpoch: 1,
    workspace: '/workspace/pilot',
    executionMode: 'plan',
    submitting: false,
    pendingFiles: 0,
    voiceBusy: false,
    steerPending: false,
    hasDraftText: false,
    attachmentCount: 0,
    sendAction: { mode: 'send', stop: false, disabled: true, label: '发送', ariaLabel: '发送任务', title: '发送任务' },
    sendTitle: '发送任务',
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
  assert.match(html, /id="slash-chip"/);
  assert.match(html, /规划 · 完全放行/);
  assert.match(html, /当前为只读规划模式（不改文件）；切回执行模式后将按「完全放行」生效/);
});

test('Settings 更新技能说明并支持左侧导航即时搜索过滤', async () => {
  ensureNodeBrowserGlobals();
  const { SECTION_GROUPS, filterSettingsGroups } = await import('../src/components/Settings.tsx');
  const settingsSrc = await readFile(new URL('src/components/Settings.tsx', ROOT), 'utf8');

  const allItems = SECTION_GROUPS.flatMap((group) => group.items);
  const skillsSection = allItems.find((item) => item.id === 'skills');
  assert.ok(skillsSection, '应存在 skills 设置项');
  assert.equal(skillsSection.description, '管理常驻技能、按需内置技能库与外部技能安装。');

  assert.equal(filterSettingsGroups(SECTION_GROUPS, '').flatMap((g) => g.items).length, allItems.length);
  assert.equal(filterSettingsGroups(SECTION_GROUPS, '   ').flatMap((g) => g.items).length, allItems.length);

  const byLabel = filterSettingsGroups(SECTION_GROUPS, '记忆').flatMap((g) => g.items);
  assert.deepEqual(byLabel.map((item) => item.id), ['memory']);

  const byDesc = filterSettingsGroups(SECTION_GROUPS, '内置技能库').flatMap((g) => g.items);
  assert.deepEqual(byDesc.map((item) => item.id), ['skills']);

  const byId = filterSettingsGroups(SECTION_GROUPS, 'mcp').flatMap((g) => g.items);
  assert.deepEqual(byId.map((item) => item.id), ['plugins', 'mcp']);

  assert.deepEqual(filterSettingsGroups(SECTION_GROUPS, '绝对不存在的关键词'), []);
  assert.match(settingsSrc, /id="settings-nav-search"/);
  assert.match(settingsSrc, /placeholder="查找设置或控件…"/);
  assert.match(settingsSrc, /setNavQuery\(''\)/);
});

test('CapabilitiesPanel 移除默认内部运维文案，仅在存在异常项时提示进入诊断', async () => {
  const capSrc = await readFile(new URL('src/components/inspector/CapabilitiesPanel.tsx', ROOT), 'utf8');
  assert.doesNotMatch(capSrc, /升级前可以先看清哪些会失效/);
  assert.doesNotMatch(capSrc, /查看可粘贴的兼容报告/);
  assert.match(capSrc, /data-plugin-summary=\{data\?\.pluginCounts\?\.broken \? 'broken' : 'ok'\}/);
  assert.match(capSrc, /\(data\?\.pluginCounts\?\.broken \?\? 0\) > 0/);
  assert.match(capSrc, /发现异常项，可在设置 → 诊断查看详情/);
  assert.match(capSrc, /settingsOpen:\s*true,\s*settingsSection:\s*'diagnostics'/);
});

test('WorkspaceDialog 简化并行副本措辞并折叠高级选项，保留核心操作与默认状态', async () => {
  const src = await readFile(new URL('src/components/WorkspaceDialog.tsx', ROOT), 'utf8');
  assert.match(src, /并行副本（Git Worktree）/);
  assert.match(src, /在不影响当前工作区的前提下开一条独立分支并行开发/);
  assert.match(src, /label="基线分支"/);
  assert.match(src, /label="创建并行副本"/);
  assert.match(src, /label="合并回主工作区"/);
  assert.match(src, /label="删除副本"/);

  const disclosures = src.match(/<details className="workbench-worktree-advanced">\s*<summary>高级选项<\/summary>/g) || [];
  assert.equal(disclosures.length, 2, '创建和合并的高级选项均应默认折叠在 details.workbench-worktree-advanced 中');
  assert.doesNotMatch(src, /<details[^>]*className="workbench-worktree-advanced"[^>]*\bopen\b/, '高级选项默认应处于收起状态');
  assert.match(src, /const \[includeUncommitted, setIncludeUncommitted\] = useState\(true\)/);
  assert.match(src, /const \[cleanupAfterHandoff, setCleanupAfterHandoff\] = useState\(true\)/);
  assert.match(src, /const \[deleteBranchAfterHandoff, setDeleteBranchAfterHandoff\] = useState\(true\)/);
  assert.match(src, /const \[verifyAfterHandoff, setVerifyAfterHandoff\] = useState\(false\)/);
});
