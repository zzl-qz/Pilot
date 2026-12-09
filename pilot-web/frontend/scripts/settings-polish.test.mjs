import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { registerHooks } from 'node:module';
import test from 'node:test';

registerHooks({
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

test('filterSettingsGroups 支持按功能关键词检索并在所有分组中提供关键词', async () => {
  ensureNodeBrowserGlobals();
  const { SECTION_GROUPS, filterSettingsGroups } = await import('../src/components/Settings.tsx');

  const allItems = SECTION_GROUPS.flatMap((group) => group.items);
  assert.equal(allItems.length, 12, '应包含 12 个设置分组项');
  for (const item of allItems) {
    assert.ok(Array.isArray(item.keywords) && item.keywords.length > 0, `设置项 ${item.id} 应定义搜索关键词`);
  }

  const pickIds = (query) => filterSettingsGroups(SECTION_GROUPS, query).flatMap((g) => g.items.map((item) => item.id));
  assert.deepEqual(pickIds('勿扰'), ['alerts']);
  assert.deepEqual(pickIds('Ollama'), ['model']);
  assert.deepEqual(pickIds('ollama'), ['model']);
  assert.deepEqual(pickIds('Whisper'), ['model']);
  assert.deepEqual(pickIds('SearXNG'), ['search']);
  assert.deepEqual(pickIds('Tavily'), ['search']);
  assert.deepEqual(pickIds('斜杠'), ['skills']);
  assert.deepEqual(pickIds('门禁'), ['permission']);
  assert.deepEqual(pickIds('审阅'), ['memory']);
  assert.deepEqual(pickIds('脱敏'), ['diagnostics']);
});

test('跨平台路径占位符与全局快捷键示例按操作系统区分且避免 Darwin 误判 Windows', async () => {
  ensureNodeBrowserGlobals();
  const { mcpArgsPlaceholder } = await import('../src/components/settings/McpSettings.tsx');
  const { skillLocalPathExample } = await import('../src/components/settings/SkillsSettings.tsx');
  const { globalShortcutExample, normalizeGlobalShortcutInput } = await import('../src/components/settings/AlertSettings.tsx');

  // POSIX (macOS / Darwin / Linux)
  for (const plat of ['MacIntel', 'macOS', 'Darwin', 'Linux x86_64', '']) {
    assert.match(mcpArgsPlaceholder(plat), /\/path\/to\/dir/);
    assert.doesNotMatch(mcpArgsPlaceholder(plat), /D:\\/);
    assert.equal(skillLocalPathExample(plat), '/path/to/skills/review');
  }

  // Windows
  for (const plat of ['Win32', 'Win64', 'Windows', 'win32']) {
    assert.match(mcpArgsPlaceholder(plat), /D:\\my dir/);
    assert.equal(skillLocalPathExample(plat), 'D:\\skills\\review');
  }

  // 全局快捷键示例与输入归一化
  assert.deepEqual(globalShortcutExample({ platform: 'MacIntel' }), { primary: '⌘⇧P', secondary: '⌥Space' });
  assert.deepEqual(globalShortcutExample({ userAgentData: { platform: 'macOS' } }), { primary: '⌘⇧P', secondary: '⌥Space' });
  assert.deepEqual(globalShortcutExample({ platform: 'Win32' }), { primary: 'Ctrl+Shift+P', secondary: 'Alt+Space' });
  assert.deepEqual(globalShortcutExample({ platform: 'Linux x86_64' }), { primary: 'Ctrl+Shift+P', secondary: 'Alt+Space' });
  assert.equal(normalizeGlobalShortcutInput('⌘⇧P'), 'Command+Shift+P');
  assert.equal(normalizeGlobalShortcutInput('⌥Space'), 'Alt+Space');
  assert.equal(normalizeGlobalShortcutInput('Ctrl+Shift+P'), 'Ctrl+Shift+P');
  assert.equal(normalizeGlobalShortcutInput('   '), '');
});

test('搜索源、通知权限与记忆类型状态映射输出自然中文且回退安全', async () => {
  ensureNodeBrowserGlobals();
  const { webSearchProviderLabel } = await import('../src/components/settings/WebSearchSettings.tsx');
  const { formatNotificationPermissionStatus } = await import('../src/components/settings/AlertSettings.tsx');
  const { MEMORY_TYPE_LABELS, memoryTypeLabel } = await import('../src/components/settings/MemorySettings.tsx');

  const catalog = [
    { id: 'bocha', label: '博查 Bocha（国内直连）' },
    { id: 'searxng', label: '本机 / 自建 SearXNG' }
  ];
  assert.equal(webSearchProviderLabel('bocha', catalog), '博查 Bocha（国内直连）');
  assert.equal(webSearchProviderLabel('searxng'), '本机 / 自建 SearXNG');
  assert.equal(webSearchProviderLabel('public'), '公开只读知识源');
  assert.equal(webSearchProviderLabel('custom-gateway'), 'custom-gateway');
  assert.equal(webSearchProviderLabel(''), '');

  // 桌面客户端模式不误报浏览器“待授权”
  const desktopStatus = formatNotificationPermissionStatus(true, 'default');
  assert.doesNotMatch(desktopStatus, /待授权/);
  assert.match(desktopStatus, /桌面客户端/);
  assert.match(formatNotificationPermissionStatus(false, 'default'), /待授权/);
  assert.match(formatNotificationPermissionStatus(false, 'granted'), /已授权/);
  assert.match(formatNotificationPermissionStatus(false, 'denied'), /已被拒绝/);
  assert.match(formatNotificationPermissionStatus(false, 'unsupported'), /不支持/);

  assert.deepEqual(MEMORY_TYPE_LABELS, {
    feedback: '协作偏好',
    project: '项目规范',
    user: '个人习惯',
    reference: '参考资料'
  });
  assert.equal(memoryTypeLabel('feedback'), '协作偏好');
  assert.equal(memoryTypeLabel('project'), '项目规范');
  assert.equal(memoryTypeLabel('user'), '个人习惯');
  assert.equal(memoryTypeLabel('reference'), '参考资料');
  assert.equal(memoryTypeLabel('custom_kind'), 'custom_kind');
});

test('Settings 表单、响应布局与开发术语清理契约均到位', async () => {
  const [
    settingsTsx,
    settingsCss,
    modelProfilesTsx,
    modelFormTsx,
    modelRuntimeTsx,
    mcpTsx,
    usageTsx,
    alertTsx,
    memoryTsx,
    agentsTsx,
    agentsStateTs,
    diagnosticsTsx,
    permissionTsx,
    webSearchTsx
  ] = await Promise.all([
    readFile(new URL('src/components/Settings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings.css', ROOT), 'utf8'),
    readFile(new URL('src/components/model/ModelProfiles.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/model/ModelForm.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/model/ModelRuntimeSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/McpSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/UsageSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/AlertSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/MemorySettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/AgentProfilesSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/agent-profiles-state.ts', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/DiagnosticsSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/PermissionSettings.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/settings/WebSearchSettings.tsx', ROOT), 'utf8')
  ]);

  // 1. 移动端搜索与响应式规则级联顺序
  assert.match(settingsTsx, /id="settings-mobile-search"/);
  assert.match(settingsCss, /\.model-profile-item\s*\{[^}]*flex-wrap:\s*wrap;/s);
  const createRuleIdx = settingsCss.indexOf('.model-profile-create {');
  const mobile430Idx = settingsCss.indexOf('@media (max-width: 430px)');
  assert.ok(createRuleIdx > 0 && createRuleIdx < mobile430Idx, '.model-profile-create 基础规则必须位于 @media (max-width: 430px) 之前');
  assert.match(settingsCss.slice(mobile430Idx), /\.model-profile-create\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\);/s);
  assert.doesNotMatch(settingsCss, /!important/);

  // 2. ModelProfiles 回车提交与 ModelForm 同步 contextTokens/maxOutputTokens
  assert.match(modelProfilesTsx, /<form[\s\S]*className="settings-source-row model-profile-create"/);
  assert.match(modelProfilesTsx, /id="settings-model-profile-save"[\s\S]*type="submit"/);
  assert.match(modelFormTsx, /updateContext\(settings\.contextTokens == null \? '' : String\(settings\.contextTokens\)\)/);
  assert.match(modelFormTsx, /updateOutput\(settings\.maxOutputTokens == null \? '' : String\(settings\.maxOutputTokens\)\)/);

  // 3. McpSettings 表单 submit、覆盖取消回调、环境变量脱敏、稳定 key、编辑滚动与去术语
  assert.match(mcpTsx, /id="mcp-add-submit"\s+type="submit"/);
  assert.match(mcpTsx, /id="mcp-import-submit"\s+type="submit"/);
  assert.match(mcpTsx, /onCancel:\s*\(\)\s*=>/);
  assert.doesNotMatch(mcpTsx, /key=\{index\}/);
  assert.match(mcpTsx, /type=\{row\.revealed \? 'text' : 'password'\}/);
  assert.match(mcpTsx, /scrollIntoView\?\.\(\{\s*behavior:\s*'smooth',\s*block:\s*'nearest'\s*\}\)/);
  assert.doesNotMatch(mcpTsx, /pilotPermissions/);

  // 4. UsageSettings 失败回退范围与 AlertSettings 权限 state + form
  assert.match(usageTsx, /setRequestedDays\(useStore\.getState\(\)\.ui\.usageDays\)/);
  assert.match(alertTsx, /useState<NotificationPermissionState>/);
  assert.match(alertTsx, /setPermission\(granted\)/);
  assert.doesNotMatch(alertTsx, /CommandOrControl\+Shift\+P/);

  // 5. 编辑滚动与开发术语清理
  assert.match(memoryTsx, /scrollIntoView\?\.\(\{\s*behavior:\s*'smooth',\s*block:\s*'nearest'\s*\}\)/);
  assert.doesNotMatch(memoryTsx, /\(feedback\)|\(project\)|\(user\)|\(reference\)/);
  assert.doesNotMatch(memoryTsx, /模型调用 remember/);
  assert.doesNotMatch(memoryTsx, />Why: /);
  assert.match(memoryTsx, /项目标识/);

  assert.match(agentsTsx, /scrollIntoView\?\.\(\{\s*behavior:\s*'smooth',\s*block:\s*'nearest'\s*\}\)/);
  assert.doesNotMatch(agentsTsx, /frontmatter/i);
  assert.doesNotMatch(agentsStateTs, /frontmatter/i);
  assert.match(agentsTsx, /顶部配置段（说明信息）/);

  assert.doesNotMatch(permissionTsx, /Goal 模式与自定义 Stop Hook/);
  assert.match(permissionTsx, /目标推进模式与自定义收尾规则/);

  assert.doesNotMatch(modelRuntimeTsx, /include_usage/);
  assert.doesNotMatch(modelRuntimeTsx, /system 指令/);
  assert.match(modelRuntimeTsx, /精确用量统计/);
  assert.match(modelRuntimeTsx, /系统提示词/);

  assert.doesNotMatch(webSearchTsx, /绕过短时熔断冷却/);
  assert.match(webSearchTsx, /强制重试（忽略临时冷却）/);

  assert.doesNotMatch(diagnosticsTsx, /\/api\/diagnostics\/export/);
  assert.match(diagnosticsTsx, /<dt>实例标识<\/dt>/);
});

test('Settings 各子面板 SSR 渲染无异常且桌面端提醒页不误报待授权', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { AlertSettings } = await import('../src/components/settings/AlertSettings.tsx');
  const { PermissionSettings } = await import('../src/components/settings/PermissionSettings.tsx');
  const { UsageSettings } = await import('../src/components/settings/UsageSettings.tsx');
  const { MemorySettings } = await import('../src/components/settings/MemorySettings.tsx');
  const { McpSettings } = await import('../src/components/settings/McpSettings.tsx');
  const { DiagnosticsSettings } = await import('../src/components/settings/DiagnosticsSettings.tsx');
  const { WebSearchSettings } = await import('../src/components/settings/WebSearchSettings.tsx');
  const { ModelProfiles } = await import('../src/components/model/ModelProfiles.tsx');

  const prevDesktop = globalThis.window.pilotDesktop;
  const prevNotification = globalThis.Notification;
  try {
    // 浏览器环境：default 权限展示待授权
    globalThis.window.pilotDesktop = undefined;
    globalThis.Notification = { permission: 'default' };
    const browserAlertHtml = renderToStaticMarkup(React.createElement(AlertSettings));
    assert.match(browserAlertHtml, /当前浏览器通知权限：待授权/);

    // Electron 桌面环境：不误报浏览器待授权，且快捷键表单带 <form> 提交
    globalThis.window.pilotDesktop = {
      showFloatingAlert: async () => ({ ok: true }),
      setGlobalShortcut: async () => ({ ok: true, accelerator: '' })
    };
    const desktopAlertHtml = renderToStaticMarkup(React.createElement(AlertSettings));
    assert.doesNotMatch(desktopAlertHtml, /通知权限：待授权/);
    assert.match(desktopAlertHtml, /桌面客户端已接管原生系统通知/);
    assert.match(desktopAlertHtml, /<form[^>]*class="alert-sound-actions"/);
    assert.doesNotMatch(desktopAlertHtml, /CommandOrControl\+Shift\+P/);
  } finally {
    globalThis.window.pilotDesktop = prevDesktop;
    if (prevNotification === undefined) delete globalThis.Notification;
    else globalThis.Notification = prevNotification;
  }

  const permHtml = renderToStaticMarkup(React.createElement(PermissionSettings));
  assert.match(permHtml, /目标推进模式与自定义收尾规则/);
  assert.doesNotMatch(permHtml, /Goal 模式|Stop Hook/);

  const memHtml = renderToStaticMarkup(React.createElement(MemorySettings));
  assert.match(memHtml, /对话中自动沉淀/);
  assert.doesNotMatch(memHtml, /模型调用 remember/);

  const profilesHtml = renderToStaticMarkup(React.createElement(ModelProfiles, {
    draft: { model: '', endpoint: '', apiKey: '', contextTokens: '', maxOutputTokens: '', childModel: '' },
    onActivated: () => {}
  }));
  assert.match(profilesHtml, /<form[^>]*class="settings-source-row model-profile-create"/);
  assert.match(profilesHtml, /<button[^>]*type="submit"[^>]*id="settings-model-profile-save"/);

  assert.match(renderToStaticMarkup(React.createElement(UsageSettings)), /id="usage-range"/);
  assert.match(renderToStaticMarkup(React.createElement(McpSettings)), /MCP 服务器/);
  assert.match(renderToStaticMarkup(React.createElement(DiagnosticsSettings)), /脱敏诊断包/);
  assert.match(renderToStaticMarkup(React.createElement(WebSearchSettings)), /正在读取联网搜索设置/);
});
