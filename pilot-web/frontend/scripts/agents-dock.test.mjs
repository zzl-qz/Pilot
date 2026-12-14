import test from 'node:test';
import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import {
  agentActivityLine,
  agentBadges,
  agentElapsedMs,
  cleanAgentTask
} from '../src/lib/agents.js';
import {
  isSubstantiveCheck,
  partitionChecks,
  stripView
} from '../src/lib/verification/strip.js';
import { parseCheckEntry } from '../src/lib/assistant-blocks.js';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

test('合入冲突确认后仍绑定原预览，拒绝过期预览和缺失版本', async () => {
  const { mergeReviewedWorktree } = await import('../src/lib/agents.js');
  const calls = [];
  const conflict = Object.assign(new Error('三方合并存在冲突，尚未交回任何改动'), { status: 409 });
  const stale = Object.assign(new Error('预览后目标分支或文件已变化，请重新预览再合入'), { status: 409 });
  const merge = async options => {
    calls.push(options);
    if (calls.length === 1) throw conflict;
    throw stale;
  };
  let confirms = 0;
  const confirm = async () => { confirms++; return true; };
  await assert.rejects(mergeReviewedWorktree('v1', merge, confirm), stale);
  assert.deepEqual(calls, [
    { expectedRevision: 'v1', allowConflicts: false, deleteBranch: true },
    { expectedRevision: 'v1', allowConflicts: true, deleteBranch: false }
  ]);
  await assert.rejects(mergeReviewedWorktree('v2', merge, confirm), stale);
  await assert.rejects(mergeReviewedWorktree('', merge, confirm), /预览/);
  assert.equal(confirms, 1);
  assert.equal(calls.length, 3);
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
  globalThis.document ??= { title: '', hidden: false, querySelector: () => null, getElementById: () => null };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

test('agentActivityLine: 运行中优先最新工具动作或 latest，结束后优先结果首行/结论/停机原因', () => {
  assert.equal(
    agentActivityLine({
      status: 'running',
      task: '排查构建失败',
      latest: '旧步骤',
      tools: [
        { name: 'read_file', args: '{path=pom.xml}', status: 'ok' },
        { name: 'run_command', args: '{"command":"npm run build"}', status: 'run' }
      ]
    }),
    '正在 命令 npm run build'
  );

  assert.equal(
    agentActivityLine({
      status: 'running',
      tools: [{ name: 'edit_file', args: '{path=src/App.tsx}', status: 'wait' }]
    }),
    '等待批准 编辑 App.tsx'
  );

  assert.equal(
    agentActivityLine({
      status: 'running',
      latest: '读取 src/store.ts',
      task: '核对状态同步',
      tools: [{ name: 'read_file', args: '{path=README.md}', status: 'ok' }]
    }),
    '正在 读取 src/store.ts'
  );

  assert.equal(
    agentActivityLine({ status: 'running', task: '统计所有前端单测' }),
    '统计所有前端单测'
  );

  assert.equal(agentActivityLine({ status: 'running' }), '正在思考…');

  assert.equal(
    agentActivityLine({
      status: 'done',
      result: '\n已完成接口对齐。\n次行细节\n\n<subagent_result>\nchanged_files: [src/a.ts]\nchecks: [npm test -> exit 0]\nopen_steps: []\n</subagent_result>'
    }),
    '已完成接口对齐。'
  );

  assert.equal(
    agentActivityLine({ status: 'done', result: '', conclusion: '  只读扫描完成\n第二行' }),
    '只读扫描完成'
  );

  assert.equal(
    agentActivityLine({ status: 'partial', result: '', stopReason: 'MAX_STEPS' }),
    '达到步数上限，已阶段交付'
  );

  assert.equal(
    agentActivityLine({ status: 'failed', result: '' }),
    '执行失败，未返回原因'
  );

  assert.equal(
    cleanAgentTask('【角色设定】\n你是只读代码库调研子代理。\n\n【任务目标】\n检查 pricing.js 的边界条件'),
    '检查 pricing.js 的边界条件'
  );
  assert.equal(
    agentActivityLine({
      status: 'running',
      task: '【角色设定】\n你是只读代码库调研子代理。\n\n【任务目标】\n检查 pricing.js 的边界条件'
    }),
    '检查 pricing.js 的边界条件'
  );
  assert.equal(
    agentActivityLine({
      status: 'done',
      result: '## 结论\n\n- 发现金额舍入与超大数值边界缺口\n- 建议补全用例'
    }),
    '发现金额舍入与超大数值边界缺口'
  );
  assert.equal(
    agentActivityLine({
      status: 'done',
      result: '1) 审查结论\n\n边界校验覆盖完整'
    }),
    '边界校验覆盖完整'
  );
  const composerCss = readCssBundle(resolve(root, 'src/components/composer/composer.css'));
  assert.match(composerCss, /\.composer-docks\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\);/s);
});

test('agentElapsedMs: 计算结束耗时、运行中耗时与边界无效值', () => {
  assert.equal(agentElapsedMs({ status: 'done', startedAt: 1000, finishedAt: 13_500 }, 99_000), 12_500);
  assert.equal(agentElapsedMs({ status: 'running', startedAt: 10_000 }, 22_000), 12_000);
  assert.equal(agentElapsedMs({ status: 'running', startedAt: 25_000 }, 22_000), 0);
  assert.equal(agentElapsedMs({ status: 'done', startedAt: 10_000 }, 22_000), null);
  assert.equal(agentElapsedMs({ status: 'running', startedAt: 0 }, 22_000), null);
  assert.equal(agentElapsedMs({ status: 'running' }, 22_000), null);
  assert.equal(agentElapsedMs(null, 22_000), null);
});

test('agentBadges: 汇总角色、工作树/分支与后台标签并去重截断至 3 个', () => {
  assert.deepEqual(
    agentBadges({ role: 'verifier', isolation: 'worktree', worktreeBranch: 'refs/heads/pilot/wt-1', background: true }),
    ['verifier', 'pilot/wt-1', '后台']
  );
  assert.deepEqual(
    agentBadges({ role: 'explorer', isolation: 'worktree', background: false }),
    ['explorer', '工作树']
  );
  assert.deepEqual(
    agentBadges({ role: '后台', background: true }),
    ['后台']
  );
  assert.deepEqual(agentBadges({}), []);
});

test('AgentDock SSR: 并发控制条保留契约 ID/ARIA、两行摘要与展开详情且无嵌套 li 或裸 button', async () => {
  ensureNodeBrowserGlobals();
  const { AgentDock } = await import('../src/components/composer/ResumeAndAgentDock.tsx');

  const src = readFileSync(resolve(root, 'src/components/composer/ResumeAndAgentDock.tsx'), 'utf8');
  assert.equal(/<button\b/.test(src), false, 'ResumeAndAgentDock.tsx 严禁出现裸 <button>');

  // 1. 仅已结束且收起时不渲染
  assert.equal(
    renderToStaticMarkup(React.createElement(AgentDock, {
      agents: {
        a_done: {
          id: 'agent_11223344',
          name: '前端排查',
          task: '核对组件渲染',
          status: 'done',
          startedAt: 1000,
          finishedAt: 7000,
          tools: [],
          result: '排查完成'
        }
      },
      open: false
    })),
    ''
  );

  // 2. 运行中 + 展开态：is-running、徽标、操作数与耗时、两行结构、详情抽屉（5 工具 + 8 文件 + 其余）
  const manyTools = Array.from({ length: 7 }, (_, i) => ({
    callId: `call-${i}`,
    name: i === 6 ? 'run_command' : 'read_file',
    args: i === 6 ? '{command=npm run check}' : `{path=src/file${i}.ts}`,
    status: i === 6 ? 'run' : 'ok',
    meta: '',
    body: '',
    agentId: 'agent_run1'
  }));
  const manyFiles = Array.from({ length: 10 }, (_, i) => `src/mod/file-${i}.ts`);

  const html = renderToStaticMarkup(React.createElement(AgentDock, {
    agents: {
      agent_done1: {
        id: 'agent_done1234',
        name: '',
        task: '',
        status: 'done',
        startedAt: 1000,
        finishedAt: 5000,
        tools: [],
        result: ''
      },
      agent_run1: {
        id: 'agent_run1',
        name: '并发验收子代理',
        task: '完整核对多子代理控制面板与验证结果过滤逻辑',
        status: 'running',
        role: 'verifier',
        isolation: 'worktree',
        worktreeBranch: 'pilot/dock-v2',
        background: true,
        startedAt: Date.now() - 12_000,
        tools: manyTools,
        changedFiles: manyFiles,
        result: '初步验证通过。\n\n<subagent_result>\nchanged_files: [src/mod/file-0.ts, src/mod/file-1.ts]\nchecks: [npm run check -> exit 0]\nopen_steps: []\n</subagent_result>'
      }
    },
    open: true,
    defaultExpandedIds: ['agent_run1']
  }));

  assert.match(html, /id="agents-dock"[^>]*class="agents-dock is-running"/);
  assert.match(html, /class="[^"]*agents-dock-head[^"]*"[^>]*aria-expanded="true"[^>]*aria-controls="agents-dock-list"/);
  assert.match(html, /id="agents-dock-list"/);
  assert.equal((html.match(/<li\b/g) || []).length, 2, '展开详情抽屉后 .agents-dock-list li 数量仍严格等于子代理数');
  assert.match(html, /并发验收子代理/);
  assert.match(html, /done12/, '缺 name 时回退到 shortAgentId(id)');
  assert.match(html, /verifier/);
  assert.match(html, /pilot\/dock-v2/);
  assert.match(html, /后台/);
  assert.match(html, /7 项操作/);
  assert.match(html, /正在 命令 npm run check/);
  assert.match(html, /改动 2 个文件 · 校验 1 项/);
  assert.match(html, /最近 5 \/ 7 项操作/);
  assert.match(html, /改动文件（10）/);
  assert.match(html, /其余 2 个文件/);
  assert.match(html, /初步验证通过/);
  // 无详情的 agent_done1 不应渲染展开按钮（总共只有 1 个 agents-dock-toggle）
  assert.equal((html.match(/agents-dock-toggle/g) || []).length, 1);

  // 3. 全部已结束且手动打开时不含「运行中」
  const settledHtml = renderToStaticMarkup(React.createElement(AgentDock, {
    agents: {
      a1: { id: 'a1', name: '子代理一', task: '任务一', status: 'done', startedAt: 1000, finishedAt: 4000, tools: [], result: '完成' },
      a2: { id: 'a2', name: '子代理二', task: '任务二', status: 'failed', startedAt: 1000, finishedAt: 5000, tools: [], result: '失败原因' }
    },
    open: true
  }));
  assert.doesNotMatch(settledHtml, /is-running/);
  assert.doesNotMatch(settledHtml, /运行中/);
  assert.equal((settledHtml.match(/<li\b/g) || []).length, 2);
});

test('isSubstantiveCheck: 永远保留失败检查，精准过滤只读探查命令并识别实质验证命令', () => {
  // 失败检查永远保留，哪怕是纯只读探测命令
  for (const failedRaw of [
    'git status -> exit 128',
    'grep -rn foo src -> exit 2',
    'ls /nonexistent -> exit 1',
    'cat missing.txt -> exit 1',
    'npm test -> exit 1'
  ]) {
    assert.equal(isSubstantiveCheck(parseCheckEntry(failedRaw)), true, `失败检查必须保留: ${failedRaw}`);
  }

  // 通过的纯只读探测命令归类为辅助探查
  for (const probeRaw of [
    'git status -> exit 0',
    'git diff --stat -> exit 0',
    'git -C /repo --no-pager log -n 5 -> exit 0',
    'git show HEAD --stat -> exit 0',
    'git branch -a -> exit 0',
    'git rev-parse --short HEAD -> exit 0',
    'git ls-files src -> exit 0',
    'git grep foo -> exit 0',
    'ls -la -> exit 0',
    'dir /b -> exit 0',
    'pwd -> exit 0',
    'cat package.json -> exit 0',
    'head -n 20 src/App.tsx -> exit 0',
    'tail -n 30 log.txt -> exit 0',
    "sed -n '1,40p' src/App.tsx -> exit 0",
    "awk '{print $1}' data.txt -> exit 0",
    'wc -l src/App.tsx -> exit 0',
    'find src -name "*.ts" -> exit 0',
    'grep -n foo src/App.tsx -> exit 0',
    'egrep "a|b" src/App.tsx -> exit 0',
    'fgrep foo src/App.tsx -> exit 0',
    'rg --files src | wc -l -> exit 0',
    'which node -> exit 0',
    'where git -> exit 0',
    'type npm -> exit 0',
    'stat package.json -> exit 0',
    'file dist/app.js -> exit 0',
    'echo ok -> exit 0',
    'printf "%s\\n" hi -> exit 0',
    'env -> exit 0',
    'uname -a -> exit 0',
    'date -> exit 0',
    'true -> exit 0',
    'cd /repo/pilot && git status --short -> exit 0',
    'FOO=1 cat README.md -> exit 0',
    'bash -lc "cd /repo && git diff --stat" -> exit 0',
    'cmd /c dir -> exit 0',
    'Get-ChildItem src -> exit 0'
  ]) {
    assert.equal(isSubstantiveCheck(parseCheckEntry(probeRaw)), false, `应归类为辅助探查: ${probeRaw}`);
  }

  // 通过的实质验证命令必须保留
  for (const realRaw of [
    'mvn -pl pilot-server test -> exit 0',
    'mvnw spotless:check -> exit 0',
    'npm run build -> exit 0',
    'npm run check -> exit 0',
    'npm test -> exit 0',
    'pytest tests/ -> exit 0',
    'npx tsc --noEmit -> exit 0',
    'cd pilot-web/frontend && npm run build -> exit 0',
    'export JAVA_HOME=/opt/jdk && mvn test | tail -n 30 -> exit 0',
    'env CI=1 npm test -> exit 0',
    "sed -i 's/a/b/' file.txt -> exit 0",
    'git branch -D old-branch -> exit 0'
  ]) {
    assert.equal(isSubstantiveCheck(parseCheckEntry(realRaw)), true, `应保留为实质验证: ${realRaw}`);
  }
});

test('partitionChecks 与 OutcomeCards: 混合检查优先展示实质验证并折叠辅助命令，全辅助时原样保留', async () => {
  ensureNodeBrowserGlobals();
  const { useStore } = await import('../src/store.js');
  const { ResultCard, ChecksSummaryCard } = await import('../src/components/thread/OutcomeCards.tsx');
  const saved = useStore.getState();

  const mixed = [
    'git status -> exit 0',
    'cd /repo && git diff --stat -> exit 0',
    'rg --files src | wc -l -> exit 0',
    'npm run check -> exit 0',
    'npm run build -> exit 0',
    'ls -la -> exit 0'
  ].map(parseCheckEntry);

  const part = partitionChecks(mixed);
  assert.equal(part.filtered, true);
  assert.equal(part.primary.length, 2);
  assert.equal(part.auxiliary.length, 4);

  // 全辅助命令：原样返回，避免信息归零
  const probesOnly = ['git status -> exit 0', 'ls -la -> exit 0', 'pwd -> exit 0'].map(parseCheckEntry);
  const fallback = partitionChecks(probesOnly);
  assert.equal(fallback.filtered, false);
  assert.equal(fallback.primary.length, 3);
  assert.equal(fallback.auxiliary.length, 0);

  // stripView 在混合检查有失败时仅按实质检查计分母
  const mixedWithFail = [
    'git status -> exit 0',
    'ls -la -> exit 0',
    'mvn test -> exit 1'
  ].map(parseCheckEntry);
  const sv = stripView({ report: { current: false, code: 'no_evidence', reason: '', latest: null }, recent: [] }, true, false, mixedWithFail);
  assert.equal(sv.label, '校验未通过');
  assert.match(sv.detail, /1\/1 项检查未通过/);

  try {
    useStore.getState().setShowChecksSummary(true);

    const resultHtml = renderToStaticMarkup(
      React.createElement(ResultCard, {
        row: {
          key: 'result:mixed',
          type: 'result',
          start: 1,
          end: 2,
          runIds: ['r_mix'],
          tone: 'ok',
          title: '已完成',
          detail: '构建与测试全部通过。',
          changedFiles: [{ path: 'src/lib/agents.ts', added: 20, removed: 2 }],
          checks: mixed.map((entry) => entry.raw)
        },
        duplicate: false,
        hasPrecedingReply: false,
        isLastResult: true
      })
    );
    assert.match(resultHtml, /已执行 2 项检查/);
    assert.doesNotMatch(resultHtml, /已执行 6 项检查/);
    assert.match(resultHtml, /检查记录 · 2 项通过/);

    const expandedCardHtml = renderToStaticMarkup(
      React.createElement(ChecksSummaryCard, { checks: mixed, defaultOpen: true })
    );
    assert.match(expandedCardHtml, /npm run check/);
    assert.match(expandedCardHtml, /npm run build/);
    assert.match(expandedCardHtml, /另含 4 条辅助命令/);

    const incomplete = [
      'mvn test → NO_TESTS（未执行有效用例，进程退出码 0）',
      'npm test → TEST_REPORT_FAILED（测试报告未通过，进程退出码 0）',
      'node --test → STALE（验证期间源码发生变化）'
    ].map(parseCheckEntry);
    const incompleteCard = renderToStaticMarkup(
      React.createElement(ChecksSummaryCard, { checks: incomplete, defaultOpen: true })
    );
    assert.doesNotMatch(incompleteCard, /3 项通过/);
    assert.match(incompleteCard, /未执行有效用例/);
    assert.match(incompleteCard, /报告未通过/);
    assert.match(incompleteCard, /已过期/);
    assert.doesNotMatch(incompleteCard, />exit 0</);

    // 失败的只读命令绝不隐藏
    const failedProbeMix = [
      'git status -> exit 128',
      'ls -la -> exit 0',
      'pwd -> exit 0'
    ].map(parseCheckEntry);
    const failedCardHtml = renderToStaticMarkup(
      React.createElement(ChecksSummaryCard, { checks: failedProbeMix, defaultOpen: true })
    );
    assert.match(failedCardHtml, /检查记录 · 1\/1 项未通过/);
    assert.match(failedCardHtml, /git status/);
    assert.match(failedCardHtml, /另含 2 条辅助命令/);

    // 全辅助命令按原样展示，无「另含」副行
    const probesOnlyHtml = renderToStaticMarkup(
      React.createElement(ChecksSummaryCard, { checks: probesOnly, defaultOpen: true })
    );
    assert.match(probesOnlyHtml, /检查记录 · 3 项通过/);
    assert.doesNotMatch(probesOnlyHtml, /另含/);
  } finally {
    useStore.setState(saved);
  }
});
