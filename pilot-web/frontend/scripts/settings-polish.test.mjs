import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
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
let fetchInterceptor = null;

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
    fetch: async (...args) => (fetchInterceptor ? fetchInterceptor(...args) : new Response('{}', { status: 200 })),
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
  assert.equal(allItems.length, 16, '应包含 16 个设置分组项（含插件包、SSH 远程主机与自治看门狗）');
  for (const item of allItems) {
    assert.ok(Array.isArray(item.keywords) && item.keywords.length > 0, `设置项 ${item.id} 应定义搜索关键词`);
  }

  const workflowGroup = SECTION_GROUPS.find((group) => group.id === 'workflow');
  assert.ok(workflowGroup?.items.some((item) => item.id === 'browser'), '浏览器设置应挂载在工作流分组中');
  assert.ok(workflowGroup?.items.some((item) => item.id === 'autonomy'), '自治与看门狗设置应挂载在工作流分组中');

  const pickIds = (query) => filterSettingsGroups(SECTION_GROUPS, query).flatMap((g) => g.items.map((item) => item.id));
  assert.deepEqual(pickIds('看门狗'), ['autonomy']);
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
  assert.deepEqual(pickIds('CDP'), ['browser']);
  assert.deepEqual(pickIds('Chrome'), ['browser']);
  assert.deepEqual(pickIds('9222'), ['browser']);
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
    Promise.resolve(readCssBundle(new URL('src/components/settings.css', ROOT))),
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

test('BrowserSettings 跨平台启动命令、回环地址校验与 SSR 契约完整', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const {
    BrowserSettings,
    CDP_LAUNCH_COMMANDS,
    DEFAULT_CDP_ENDPOINT,
    detectBrowserGuidePlatform,
    isBrowserRuntimeTransitioning,
    isLoopbackCdpEndpoint
  } = await import('../src/components/settings/BrowserSettings.tsx');

  // 1. 跨平台自动检测（含避免 Darwin 误判 Windows）
  assert.equal(detectBrowserGuidePlatform({ platform: 'MacIntel' }), 'macos');
  assert.equal(detectBrowserGuidePlatform({ userAgentData: { platform: 'macOS' } }), 'macos');
  assert.equal(detectBrowserGuidePlatform({ platform: 'Darwin' }), 'macos');
  assert.equal(detectBrowserGuidePlatform({ platform: 'Win32' }), 'windows');
  assert.equal(detectBrowserGuidePlatform({ userAgentData: { platform: 'Windows' } }), 'windows');
  assert.equal(detectBrowserGuidePlatform({ userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64)' }), 'windows');
  assert.equal(detectBrowserGuidePlatform({ platform: 'Linux x86_64' }), 'linux');
  assert.equal(detectBrowserGuidePlatform({ userAgent: 'Mozilla/5.0 (X11; Linux x86_64)' }), 'linux');

  // 2. 三平台启动命令完整且包含独立 user-data-dir
  assert.equal(DEFAULT_CDP_ENDPOINT, 'http://127.0.0.1:9222');
  assert.equal(
    CDP_LAUNCH_COMMANDS.macos.command,
    'open -na "Google Chrome" --args --remote-debugging-port=9222 --user-data-dir="$HOME/.pilot-chrome-debug"'
  );
  assert.equal(
    CDP_LAUNCH_COMMANDS.windows.command,
    '& "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe" --remote-debugging-port=9222 --user-data-dir="$env:TEMP\\pilot-chrome-debug"'
  );
  assert.equal(
    CDP_LAUNCH_COMMANDS.linux.command,
    'google-chrome --remote-debugging-port=9222 --user-data-dir="$HOME/.pilot-chrome-debug"'
  );

  // 3. 回环地址白名单校验（与后端 BrowserSettings / browser-policy.mjs 保持一致：仅允许 HTTP(S) 回环）
  assert.equal(isLoopbackCdpEndpoint(''), true);
  assert.equal(isLoopbackCdpEndpoint('   '), true);
  assert.equal(isLoopbackCdpEndpoint('http://127.0.0.1:9222'), true);
  assert.equal(isLoopbackCdpEndpoint('http://localhost:9222'), true);
  assert.equal(isLoopbackCdpEndpoint('http://[::1]:9222'), true);
  assert.equal(isLoopbackCdpEndpoint('ws://127.0.0.1:9222/devtools/browser/demo'), false);
  assert.equal(isLoopbackCdpEndpoint('http://192.168.1.8:9222'), false);
  assert.equal(isLoopbackCdpEndpoint('https://example.com:9222'), false);
  assert.equal(isLoopbackCdpEndpoint('ftp://127.0.0.1:9222'), false);
  assert.equal(isLoopbackCdpEndpoint('not-a-valid-url'), false);

  // 3b. 连接过渡态识别（避免保存后短暂异步连接期误报为「运行时不可用」）
  assert.equal(isBrowserRuntimeTransitioning({ available: false, reason: '正在连接外部 Chrome (http://127.0.0.1:9222)，请稍候...' }), true);
  assert.equal(isBrowserRuntimeTransitioning({ available: false, lazyDeferred: true, reason: '内置浏览器按需待命（首次使用自动准备）' }), false);
  assert.equal(isBrowserRuntimeTransitioning({ available: true, reason: '' }), false);
  assert.equal(isBrowserRuntimeTransitioning({ available: false, reason: '浏览器运行时已在配置中关闭' }), false);

  // 4. SSR 渲染与静态源码契约
  const browserSettingsSrc = await readFile(new URL('src/components/settings/BrowserSettings.tsx', ROOT), 'utf8');
  const apiSrc = await readFile(new URL('src/api/settings.ts', ROOT), 'utf8');
  assert.match(browserSettingsSrc, /event\.nativeEvent\.isComposing \|\| event\.keyCode === 229/);
  assert.match(browserSettingsSrc, /navigator\?\.clipboard\?\.writeText/);
  assert.match(browserSettingsSrc, /切回内置浏览器/);
  assert.match(browserSettingsSrc, /已接管本机 Chrome \(CDP\)/);
  assert.match(browserSettingsSrc, /内置 Chromium/);
  assert.match(browserSettingsSrc, /Ego Lite 桥接/);
  assert.match(apiSrc, /\/api\/settings\/browser/);
  assert.match(apiSrc, /\/api\/settings\/browser\/probe-cdp/);
  assert.match(apiSrc, /\/api\/settings\/browser\/probe-ego/);

  const html = renderToStaticMarkup(React.createElement(BrowserSettings));
  assert.match(html, /id="browser-cdp-endpoint"/);
  assert.match(html, /id="browser-cdp-probe"/);
  assert.match(html, /id="browser-cdp-save"/);
  assert.match(html, /id="browser-cdp-platform"/);
  assert.match(html, /id="browser-cdp-copy-cmd"/);
  assert.match(html, /--user-data-dir/);
  assert.match(html, /复制命令/);
});

test('WebBrowserPanel 展示本机 Chrome CDP 徽标与快捷跳转入口，McpSettings 补齐免 Key 模板', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { WebBrowserPanel, browserCdpBadgeInfo } = await import('../src/components/inspector/browser/WebBrowserPanel.tsx');
  const { ZERO_KEY_MCP_TEMPLATES, mcpTemplateRuntimeHint } = await import('../src/components/settings/McpSettings.tsx');

  // 1. WebBrowserPanel CDP 徽标逻辑（开启带端点 / 无端点 / 关闭）与空态快捷入口 SSR
  assert.deepEqual(browserCdpBadgeInfo({ externalCdp: true, cdpEndpoint: 'http://127.0.0.1:9222' }), {
    label: '本机 Chrome',
    endpoint: 'http://127.0.0.1:9222',
    title: '已接管本机 Chrome (http://127.0.0.1:9222)，点击打开浏览器 CDP 设置'
  });
  assert.deepEqual(browserCdpBadgeInfo({ externalCdp: true, cdpEndpoint: '   ' }), {
    label: '本机 Chrome',
    endpoint: '',
    title: '已接管本机 Chrome (CDP)，点击打开浏览器 CDP 设置'
  });
  assert.equal(browserCdpBadgeInfo({ externalCdp: false, cdpEndpoint: 'http://127.0.0.1:9222' }), null);
  assert.equal(browserCdpBadgeInfo(null), null);

  const builtinHtml = renderToStaticMarkup(React.createElement(WebBrowserPanel));
  assert.doesNotMatch(builtinHtml, /id="browser-cdp-badge"/);
  assert.match(builtinHtml, /id="browser-cdp-empty-config"/);
  assert.match(builtinHtml, /配置本机 Chrome \(CDP\)/);

  const webBrowserSrc = await readFile(new URL('src/components/inspector/browser/WebBrowserPanel.tsx', ROOT), 'utf8');
  assert.match(webBrowserSrc, /id="browser-cdp-badge"/);
  assert.match(webBrowserSrc, /settingsOpen:\s*true,\s*settingsSection:\s*'browser'/);
  assert.match(webBrowserSrc, /id:\s*'browser-cdp-settings'/);

  // 2. McpSettings 新增 Playwright / SQLite 免 Key 模板与运行时提示
  const playwright = ZERO_KEY_MCP_TEMPLATES.find((item) => item.name === 'playwright');
  const sqlite = ZERO_KEY_MCP_TEMPLATES.find((item) => item.name === 'sqlite');
  assert.deepEqual(playwright, {
    label: 'Playwright',
    desc: '浏览器自动化',
    name: 'playwright',
    transport: 'stdio',
    command: 'npx',
    args: '-y @playwright/mcp@latest'
  });
  assert.deepEqual(sqlite, {
    label: 'SQLite',
    desc: '本地 SQLite 查询',
    name: 'sqlite',
    transport: 'stdio',
    command: 'uvx',
    args: 'mcp-server-sqlite --db-path ./data.db'
  });
  assert.match(mcpTemplateRuntimeHint('npx'), /Node\.js/);
  assert.match(mcpTemplateRuntimeHint('uvx'), /uv \/ Python/);
  assert.equal(mcpTemplateRuntimeHint('node'), '');

  const mcpSrc = await readFile(new URL('src/components/settings/McpSettings.tsx', ROOT), 'utf8');
  assert.match(mcpSrc, /selectedTemplate === template\.name/);
  assert.match(mcpSrc, /setCommand\(value\);\s*setSelectedTemplate\(null\);/);
});

test('零会话全局 MCP 接口路由回退与 McpSettings 无会话可用契约完整', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { api } = await import('../src/api.ts');
  const { useStore } = await import('../src/store.ts');
  const { McpSettings } = await import('../src/components/settings/McpSettings.tsx');

  // 1. 拦截实际 fetch 请求，验证 5 个 MCP 接口在无会话/空会话时走全局路径，有会话时走会话路径
  const calls = [];
  fetchInterceptor = async (url, init = {}) => {
    calls.push({ url: String(url), method: init.method || 'GET' });
    return new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
  };
  try {
    await api.mcpServers();
    await api.mcpServers(null);
    await api.mcpServers('   ');
    await api.mcpAddServer(null, { name: 'fetch', command: 'uvx', args: 'mcp-server-fetch' });
    await api.mcpImportServers(undefined, { config: '{}' });
    await api.mcpProbeServer(null, 'my server');
    await api.mcpDeleteServer('', 'my server');

    await api.mcpServers('s/1');
    await api.mcpAddServer('s/1', { name: 'fetch', command: 'uvx', args: 'mcp-server-fetch' });
    await api.mcpImportServers('s/1', { config: '{}' });
    await api.mcpProbeServer('s/1', 'my server');
    await api.mcpDeleteServer('s/1', 'my server');
    await api.mcpTrust('s/1', { action: 'revoke', server: 'fetch' });
  } finally {
    fetchInterceptor = null;
  }

  assert.deepEqual(calls, [
    { url: '/api/mcp/servers', method: 'GET' },
    { url: '/api/mcp/servers', method: 'GET' },
    { url: '/api/mcp/servers', method: 'GET' },
    { url: '/api/mcp/servers', method: 'POST' },
    { url: '/api/mcp/servers/import', method: 'POST' },
    { url: '/api/mcp/servers/my%20server/probe', method: 'POST' },
    { url: '/api/mcp/servers/my%20server', method: 'DELETE' },
    { url: '/api/sessions/s%2F1/mcp/servers', method: 'GET' },
    { url: '/api/sessions/s%2F1/mcp/servers', method: 'POST' },
    { url: '/api/sessions/s%2F1/mcp/servers/import', method: 'POST' },
    { url: '/api/sessions/s%2F1/mcp/servers/my%20server/probe', method: 'POST' },
    { url: '/api/sessions/s%2F1/mcp/servers/my%20server', method: 'DELETE' },
    { url: '/api/sessions/s%2F1/mcp/trust', method: 'POST' }
  ]);

  // 2. 无 sessionId 时 McpSettings SSR 仍展示全局配置说明与「添加服务器…」入口
  const prevSessionId = useStore.getState().sessionId;
  useStore.setState({ sessionId: null });
  try {
    const html = renderToStaticMarkup(React.createElement(McpSettings));
    assert.match(html, /用户级全局配置/);
    assert.match(html, /\.mcp\.json/);
    assert.match(html, /id="mcp-add-open"/);
    assert.match(html, /添加服务器/);
    assert.doesNotMatch(html, /开始一个对话后即可管理当前工作区的 MCP 服务器/);
  } finally {
    useStore.setState({ sessionId: prevSessionId });
  }

  // 3. 静态源码守卫：列表/添加/导入/探测/删除不再受 !sessionId 阻断，仅信任操作保留会话提示
  const mcpSrc = await readFile(new URL('src/components/settings/McpSettings.tsx', ROOT), 'utf8');
  assert.match(mcpSrc, /开始任一对话后可记住信任，或在首次调用时批准/);
  assert.doesNotMatch(mcpSrc, /\{sessionId && adding &&/);
  assert.doesNotMatch(mcpSrc, /\{sessionId && editing &&/);
  assert.match(mcpSrc, /id="mcp-edit-form"/);
});

test('buildArchitectReviewPrompt 与 ReviewActions 一键架构师审阅契约完整', async () => {
  ensureNodeBrowserGlobals();
  const React = (await import('react')).default;
  const { renderToStaticMarkup } = await import('react-dom/server');
  const { useStore } = await import('../src/store.ts');
  const { ReviewActions, buildArchitectReviewPrompt } = await import('../src/components/ReviewActions.tsx');

  const sampleFiles = [
    { path: 'src/api.ts', status: 'M' },
    { path: 'src/components/ReviewActions.tsx', status: 'M' },
    { path: 'src/components/settings/McpSettings.tsx', status: 'M' }
  ];

  // 1. 默认 pair 模式：未勾选或全选均审阅全部当前改动文件
  const fullPair = buildArchitectReviewPrompt(sampleFiles);
  assert.match(fullPair, /^\/pair\b/);
  assert.match(fullPair, /git_diff/);
  assert.match(fullPair, /调用方影响面/);
  assert.match(fullPair, /P0 \/ P1 \/ P2/);
  assert.match(fullPair, /不要直接覆盖/);
  assert.match(fullPair, /全部 3 个未提交改动文件/);
  assert.match(fullPair, /- src\/api\.ts/);
  assert.match(fullPair, /- src\/components\/ReviewActions\.tsx/);
  assert.match(fullPair, /- src\/components\/settings\/McpSettings\.tsx/);

  const allSelectedPair = buildArchitectReviewPrompt(sampleFiles, sampleFiles.map((f) => f.path));
  assert.match(allSelectedPair, /全部 3 个未提交改动文件/);
  assert.doesNotMatch(allSelectedPair, /仅审阅以下勾选/);

  // 2. 部分有效勾选：优先只审阅勾选文件，自动忽略失效路径
  const partialPair = buildArchitectReviewPrompt(sampleFiles, ['src/api.ts', 'src/deleted.ts']);
  assert.match(partialPair, /^\/pair\b/);
  assert.match(partialPair, /仅审阅以下勾选的 1 个改动文件（当前共 3 个改动文件）/);
  assert.match(partialPair, /- src\/api\.ts/);
  assert.doesNotMatch(partialPair, /ReviewActions\.tsx/);
  assert.doesNotMatch(partialPair, /deleted\.ts/);

  // 3. 超过 20 个文件时最多列 20 个路径并附带其余数量
  const manyFiles = Array.from({ length: 25 }, (_, i) => ({
    path: `src/mod-${String(i + 1).padStart(2, '0')}.ts`,
    status: 'M'
  }));
  const capped = buildArchitectReviewPrompt(manyFiles);
  assert.match(capped, /- src\/mod-01\.ts/);
  assert.match(capped, /- src\/mod-20\.ts/);
  assert.doesNotMatch(capped, /src\/mod-21\.ts/);
  assert.match(capped, /其余 5 个文件/);

  // 4. craft 模式：生成 /craft 精修请求并保留勾选子集与验证要求
  const partialCraft = buildArchitectReviewPrompt(sampleFiles, ['src/components/ReviewActions.tsx'], 'craft');
  assert.match(partialCraft, /^\/craft\b/);
  assert.match(partialCraft, /高信噪比/);
  assert.match(partialCraft, /验证/);
  assert.match(partialCraft, /仅针对以下勾选的 1 个改动文件/);
  assert.match(partialCraft, /- src\/components\/ReviewActions\.tsx/);
  assert.doesNotMatch(partialCraft, /src\/api\.ts/);

  // 5. 空列表兜底安全
  assert.match(buildArchitectReviewPrompt([]), /^\/pair\b/);
  assert.match(buildArchitectReviewPrompt([], [], 'craft'), /^\/craft\b/);

  // 6. ReviewActions SSR：未 scoped 且有文件时在刷新按钮左侧展示「架构师审阅」，scoped 或空文件时不展示
  const prevRunning = useStore.getState().running;
  useStore.setState({ running: false });
  try {
    const html = renderToStaticMarkup(React.createElement(ReviewActions, {
      files: sampleFiles,
      isGit: true,
      canUndo: true,
      loading: false,
      restoring: false,
      scoped: false,
      selectedPaths: ['src/api.ts'],
      onRefresh: () => {}
    }));
    const reviewIdx = html.indexOf('id="changes-architect-review"');
    const refreshIdx = html.indexOf('id="changes-refresh"');
    assert.ok(reviewIdx > 0 && refreshIdx > reviewIdx, '「架构师审阅」按钮应展示在刷新按钮左侧');
    assert.match(html, /架构师审阅/);

    const scopedHtml = renderToStaticMarkup(React.createElement(ReviewActions, {
      files: sampleFiles,
      isGit: true,
      canUndo: false,
      loading: false,
      restoring: false,
      scoped: true,
      onRefresh: () => {}
    }));
    assert.doesNotMatch(scopedHtml, /id="changes-architect-review"/);

    const emptyHtml = renderToStaticMarkup(React.createElement(ReviewActions, {
      files: [],
      isGit: true,
      canUndo: false,
      loading: false,
      restoring: false,
      scoped: false,
      onRefresh: () => {}
    }));
    assert.doesNotMatch(emptyHtml, /id="changes-architect-review"/);
  } finally {
    useStore.setState({ running: prevRunning });
  }

  // 7. 静态契约：无裸 button、含 /craft 菜单项、ChangesPanel 透传 scoped/selectedPaths 且行数 <= 420
  const [reviewSrc, changesSrc] = await Promise.all([
    readFile(new URL('src/components/ReviewActions.tsx', ROOT), 'utf8'),
    readFile(new URL('src/components/inspector/ChangesPanel.tsx', ROOT), 'utf8')
  ]);
  assert.doesNotMatch(reviewSrc, /<button\b/);
  assert.match(reviewSrc, /按代码匠艺精修 \(\/craft\)/);
  assert.match(reviewSrc, /submitInput\(prompt\)/);
  assert.match(changesSrc, /<ReviewActions[\s\S]*scoped=\{scoped\}[\s\S]*selectedPaths=\{selectedPaths\}/);
  assert.ok(changesSrc.split('\n').length <= 420, `ChangesPanel.tsx 行数超限：${changesSrc.split('\n').length}`);
});
