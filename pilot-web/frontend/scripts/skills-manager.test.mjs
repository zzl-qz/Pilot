import assert from 'node:assert/strict';
import test from 'node:test';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import {
  isSkillEager,
  isSkillEnabled,
  mergeCommands,
  partitionSkills,
  resolveSkillCommand,
  toSkillCommands
} from '../src/lib/skills.js';
import { QUICK_COMMANDS } from '../src/lib/commands.js';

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

const SAMPLE_SKILLS = [
  { name: 'release-notes', command: '/release', description: '生成版本发布说明', source: 'project', enabled: true, eager: true },
  { name: 'local-audit', command: '/audit', description: '本地合规审查', source: 'user', enabled: false, eager: true },
  { name: 'code-review', command: '/review-code', description: '深度代码审阅', source: 'builtin', enabled: true, eager: true },
  { name: 'perf-profiler', command: '/perf', description: '性能瓶颈分析与火焰图排查', source: 'builtin', enabled: true, eager: false },
  { name: 'ui-craft', command: '/craft', description: '前端交互精修与视觉打磨', source: 'builtin', enabled: true, eager: false },
  { name: 'arch-mentor', command: '/mentor', description: '架构演进讲解与辅导', source: 'builtin', enabled: false, eager: false }
];

test('isSkillEnabled 与 isSkillEager 正确处理默认值、显式开关与禁用态', () => {
  assert.equal(isSkillEnabled({ name: 'legacy' }), true);
  assert.equal(isSkillEnabled({ name: 'on', enabled: true }), true);
  assert.equal(isSkillEnabled({ name: 'off', enabled: false }), false);

  assert.equal(isSkillEager({ name: 'proj', source: 'project' }), true);
  assert.equal(isSkillEager({ name: 'usr', source: 'user' }), true);
  assert.equal(isSkillEager({ name: 'bi-default', source: 'builtin' }), false);
  assert.equal(isSkillEager({ name: 'bi-pinned', source: 'builtin', eager: true }), true);
  assert.equal(isSkillEager({ name: 'bi-disabled', source: 'builtin', enabled: false, eager: true }), false);
  assert.equal(isSkillEager({ name: 'proj-disabled', source: 'project', enabled: false, eager: true }), false);
});

test('toSkillCommands 过滤禁用技能并透传 eager 与 source 字段', () => {
  const commands = toSkillCommands(SAMPLE_SKILLS);
  assert.deepEqual(commands.map((item) => item.name), ['/release', '/review-code', '/perf', '/craft']);

  const byName = new Map(commands.map((item) => [item.name, item]));
  assert.equal(byName.get('/release')?.eager, true);
  assert.equal(byName.get('/release')?.source, 'project');
  assert.equal(byName.get('/review-code')?.eager, true);
  assert.equal(byName.get('/review-code')?.source, 'builtin');
  assert.equal(byName.get('/perf')?.eager, false);
  assert.equal(byName.get('/perf')?.source, 'builtin');
  assert.equal(byName.get('/craft')?.eager, false);
  assert.equal(byName.get('/craft')?.source, 'builtin');
  assert.equal(byName.has('/audit'), false, '禁用的用户级技能不应进入命令表');
  assert.equal(byName.has('/mentor'), false, '禁用的内置技能不应进入命令表');
});

test('toSkillCommands 与 resolveSkillCommand 支持无 command 外部技能以 /<name> 兜底唤起并避让保留系统指令', () => {
  const commands = toSkillCommands([
    { name: 'ego-browser', description: 'Ego Lite 浏览器外部技能', source: 'user', enabled: true, eager: true },
    { name: 'shuorenhua', description: '去 AI 味审稿', source: 'user', enabled: true, eager: true },
    { name: 'plan', description: '同名外部规划技能（无显式 command）', source: 'user', enabled: true, eager: true },
    { name: 'custom-explicit', command: '/shuorenhua', description: '显式声明优先', source: 'project', enabled: true, eager: true }
  ]);
  const byName = new Map(commands.map((item) => [item.name, item]));
  assert.equal(byName.get('/ego-browser')?.skill, 'ego-browser');
  assert.ok(byName.get('/ego-browser')?.aliases.includes('ego'));
  assert.equal(byName.get('/shuorenhua')?.skill, 'custom-explicit', '显式 command 应优先于同名回落技能');
  assert.equal(byName.has('/plan'), false, '未显式声明 command 的回落名不得劫持内置保留指令 /plan');

  assert.deepEqual(
    resolveSkillCommand('/EGO-BROWSER 打开 https://example.com', commands),
    { skill: 'ego-browser', args: '打开 https://example.com' }
  );
  assert.deepEqual(
    resolveSkillCommand('/ego-browser', commands),
    { skill: 'ego-browser', args: '' }
  );
});

test('selectVisibleSlashCommands 裸 `/` 折叠按需内置技能，输入关键词后全量检索且常驻优先', async () => {
  ensureNodeBrowserGlobals();
  const { selectVisibleSlashCommands, ComposerSuggestions } = await import('../src/components/composer/ComposerSuggestions.tsx');

  const merged = mergeCommands(QUICK_COMMANDS, toSkillCommands([
    { name: 'perf-profiler', command: '/perf', description: '性能排查与热点分析', source: 'builtin', enabled: true, eager: false },
    { name: 'perf-project', command: '/perf-local', description: '项目专属性能基线', source: 'project', enabled: true, eager: true },
    { name: 'ui-craft', command: '/craft', description: '交互与样式打磨', source: 'builtin', enabled: true, eager: false }
  ]));

  // 1. 裸 `/`：仅展示模式、常驻技能、快捷指令，按需内置折叠并计数
  const bare = selectVisibleSlashCommands(merged, '');
  assert.equal(bare.hiddenOnDemandCount, 2);
  assert.deepEqual(bare.groups.map((g) => g.meta.key), ['mode', 'skill', 'command']);
  const bareSkills = bare.ordered.filter((cmd) => cmd.kind === 'skill');
  assert.deepEqual(bareSkills.map((cmd) => cmd.name), ['/perf-local']);

  const bareHtml = renderToStaticMarkup(
    React.createElement(ComposerSuggestions, {
      open: true,
      refMenu: null,
      items: bare.ordered,
      hiddenOnDemandCount: bare.hiddenOnDemandCount,
      menuIndex: 0,
      onHoverIndex: () => {},
      onPickRef: () => {},
      onPickSlash: () => {}
    })
  );
  assert.match(bareHtml, /内置技能库另有 2 个按需技能未预加载 · 继续输入关键词即可检索（如 \/craft、\/perf、\/mentor）/);
  assert.match(bareHtml, /id="composer-option-0"[^>]*aria-selected="true"/);

  // 2. 带关键词搜索：命中常驻与按需内置，且常驻排在按需前面，徽标区分「技能」与「按需」
  const filtered = selectVisibleSlashCommands(merged, 'perf');
  assert.equal(filtered.hiddenOnDemandCount, 0);
  assert.deepEqual(filtered.ordered.map((cmd) => cmd.name), ['/perf-local', '/perf']);
  const flatIndices = filtered.groups.flatMap((g) => g.entries.map((entry) => entry.index));
  assert.deepEqual(flatIndices, [0, 1]);

  const filteredHtml = renderToStaticMarkup(
    React.createElement(ComposerSuggestions, {
      open: true,
      refMenu: null,
      items: filtered.ordered,
      hiddenOnDemandCount: filtered.hiddenOnDemandCount,
      menuIndex: 1,
      onHoverIndex: () => {},
      onPickRef: () => {},
      onPickSlash: () => {}
    })
  );
  assert.match(filteredHtml, /composer-slash-tag is-skill[^>]*>技能</);
  assert.match(filteredHtml, /composer-slash-tag is-skill is-ondemand[^>]*>按需</);
  assert.match(filteredHtml, /id="composer-option-1"[^>]*aria-selected="true"/);
  assert.doesNotMatch(filteredHtml, /composer-slash-footer/);

  // 3. 仅有按需内置技能时，裸 `/`（含纯空白）省略空技能分组但保留折叠计数，输入前缀仍可检索
  const onlyOnDemand = mergeCommands(QUICK_COMMANDS, toSkillCommands([
    { name: 'ui-craft', command: '/craft', description: '前端精修', source: 'builtin', enabled: true, eager: false }
  ]));
  const bareNoEager = selectVisibleSlashCommands(onlyOnDemand, '   ');
  assert.equal(bareNoEager.hiddenOnDemandCount, 1);
  assert.deepEqual(bareNoEager.groups.map((g) => g.meta.key), ['mode', 'command']);
  const crHit = selectVisibleSlashCommands(onlyOnDemand, 'cr');
  assert.equal(crHit.hiddenOnDemandCount, 0);
  assert.deepEqual(crHit.ordered.map((cmd) => cmd.name), ['/schedule', '/craft'], 'cr 同时命中 /schedule(cron) 与 /craft');
  const craftHit = selectVisibleSlashCommands(onlyOnDemand, 'cra');
  assert.equal(craftHit.hiddenOnDemandCount, 0);
  assert.deepEqual(craftHit.ordered.map((cmd) => cmd.name), ['/craft']);
});

test('partitionSkills 按视图拆分并跨 name、command、description 过滤', () => {
  const all = partitionSkills(SAMPLE_SKILLS, '');
  assert.deepEqual(
    all.active.map((item) => item.name),
    ['release-notes', 'local-audit', 'code-review'],
    'active 应包含项目/用户技能（含禁用项以便重新启用）以及已设为常驻的内置技能'
  );
  assert.deepEqual(
    all.builtinLibrary.map((item) => item.name),
    ['code-review', 'perf-profiler', 'ui-craft', 'arch-mentor'],
    'builtinLibrary 应包含全部内置技能'
  );

  // 按斜杠命令匹配（支持带 / 与不带 /）
  const bySlash = partitionSkills(SAMPLE_SKILLS, '/perf');
  assert.deepEqual(bySlash.active, []);
  assert.deepEqual(bySlash.builtinLibrary.map((item) => item.name), ['perf-profiler']);

  // 按中文描述匹配（大小写无关）
  const byDesc = partitionSkills(SAMPLE_SKILLS, '火焰图');
  assert.deepEqual(byDesc.active, []);
  assert.deepEqual(byDesc.builtinLibrary.map((item) => item.name), ['perf-profiler']);

  // 按名称匹配项目技能
  const byName = partitionSkills(SAMPLE_SKILLS, 'RELEASE');
  assert.deepEqual(byName.active.map((item) => item.name), ['release-notes']);
  assert.deepEqual(byName.builtinLibrary, []);
});

test('SkillsSettings 外壳、SkillRow 各状态与 applySkillsResponse 同步行为正确', async () => {
  ensureNodeBrowserGlobals();
  const { useStore } = await import('../src/store.js');
  const { SkillsSettings, SkillRow, applySkillsResponse } = await import('../src/components/settings/SkillsSettings.tsx');
  const saved = useStore.getState();

  const shellHtml = renderToStaticMarkup(React.createElement(SkillsSettings));
  assert.match(shellHtml, /id="settings-skills-list"/);
  assert.match(shellHtml, /id="skills-install-open"/);
  assert.match(shellHtml, /id="skills-search"/);
  assert.match(shellHtml, /role="tablist"/);
  assert.match(shellHtml, /常驻与个人/);
  assert.match(shellHtml, /内置技能库/);

  const noop = () => {};
  const projectHtml = renderToStaticMarkup(React.createElement(SkillRow, {
    skill: SAMPLE_SKILLS[0],
    expanded: true,
    detail: {
      loading: false,
      data: {
        name: 'release-notes',
        description: '生成版本发布说明',
        command: '/release',
        source: 'project',
        directory: '/repo/.pilot/skills/release-notes',
        enabled: true,
        eager: true,
        body: '# Release Notes\n整理发布说明',
        files: ['checklist.md', 'templates/changelog.hbs']
      }
    },
    busy: false,
    onTogglePreview: noop,
    onRetryDetail: noop,
    onUpdateState: noop,
    onRequestUninstall: noop
  }));
  assert.match(projectHtml, /\/release/);
  assert.match(projectHtml, /release-notes/);
  assert.match(projectHtml, /项目级/);
  assert.match(projectHtml, /收起预览/);
  assert.match(projectHtml, /卸载/);
  assert.match(projectHtml, /附带文件（2）/);
  assert.match(projectHtml, /checklist\.md/);
  assert.match(projectHtml, /# Release Notes/);

  const builtinOnDemandHtml = renderToStaticMarkup(React.createElement(SkillRow, {
    skill: SAMPLE_SKILLS[3],
    expanded: false,
    busy: false,
    onTogglePreview: noop,
    onRetryDetail: noop,
    onUpdateState: noop,
    onRequestUninstall: noop
  }));
  assert.match(builtinOnDemandHtml, /内置 · 按需/);
  assert.match(builtinOnDemandHtml, />常驻</);
  assert.match(builtinOnDemandHtml, />禁用</);
  assert.doesNotMatch(builtinOnDemandHtml, />卸载</);

  const builtinPinnedHtml = renderToStaticMarkup(React.createElement(SkillRow, {
    skill: SAMPLE_SKILLS[2],
    expanded: false,
    busy: false,
    onTogglePreview: noop,
    onRetryDetail: noop,
    onUpdateState: noop,
    onRequestUninstall: noop
  }));
  assert.match(builtinPinnedHtml, /内置 · 常驻/);
  assert.match(builtinPinnedHtml, />取消常驻</);

  const disabledUserHtml = renderToStaticMarkup(React.createElement(SkillRow, {
    skill: SAMPLE_SKILLS[1],
    expanded: false,
    busy: false,
    onTogglePreview: noop,
    onRetryDetail: noop,
    onUpdateState: noop,
    onRequestUninstall: noop
  }));
  assert.match(disabledUserHtml, /skill-item is-disabled/);
  assert.match(disabledUserHtml, /用户级/);
  assert.match(disabledUserHtml, /已禁用/);
  assert.match(disabledUserHtml, />启用</);

  try {
    applySkillsResponse({
      available: SAMPLE_SKILLS,
      invalid: [],
      projectRoot: '/repo/.pilot/skills',
      userRoot: '/home/user/.pilot/skills'
    });
    const next = useStore.getState();
    assert.equal(next.skills.length, SAMPLE_SKILLS.length);
    assert.equal(next.skillsMeta.projectRoot, '/repo/.pilot/skills');
    assert.equal(next.skillsMeta.userRoot, '/home/user/.pilot/skills');
    assert.ok(next.quickCommands.some((cmd) => cmd.name === '/perf' && cmd.kind === 'skill' && cmd.eager === false));
    assert.ok(next.quickCommands.some((cmd) => cmd.name === '/release' && cmd.kind === 'skill' && cmd.eager === true));
    assert.equal(next.quickCommands.some((cmd) => cmd.name === '/audit'), false, '禁用技能不进入 quickCommands');
  } finally {
    useStore.setState(saved);
  }
});

test('api.skillDetail、skillSetState 与 skillUninstall 按契约构造请求路径与方法', async () => {
  ensureNodeBrowserGlobals();
  const calls = [];
  const originalFetch = globalThis.window.fetch;
  globalThis.window.fetch = async (url, init = {}) => {
    calls.push({ url: String(url), method: init.method || 'GET', body: init.body || null });
    return new Response(JSON.stringify({ ok: true }), { status: 200, headers: { 'Content-Type': 'application/json' } });
  };
  // 动态导入前确保 api.ts 绑定当前 fetch；若已导入则通过 apiJson 同源验证 URL 构造
  try {
    const { api } = await import(`../src/api.ts?test=${Date.now()}`);
    await api.skillDetail('perf-profiler', 'sess-1');
    await api.skillSetState({ name: 'perf-profiler', eager: true, sessionId: 'sess-1' });
    await api.skillUninstall('release-notes', 'project', 'sess-1');

    assert.equal(calls.length, 3);
    assert.equal(calls[0].url, '/api/skills/detail?name=perf-profiler&sessionId=sess-1');
    assert.equal(calls[0].method, 'GET');
    assert.equal(calls[1].url, '/api/skills/state');
    assert.equal(calls[1].method, 'PUT');
    assert.deepEqual(JSON.parse(calls[1].body), { name: 'perf-profiler', eager: true, sessionId: 'sess-1' });
    assert.equal(calls[2].url, '/api/skills?name=release-notes&source=project&sessionId=sess-1');
    assert.equal(calls[2].method, 'DELETE');
  } finally {
    globalThis.window.fetch = originalFetch;
  }
});
