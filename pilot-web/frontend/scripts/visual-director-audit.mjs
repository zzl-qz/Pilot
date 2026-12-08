import { existsSync } from 'node:fs';
import { cp, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { build, preview } from 'vite';
import { chromium, _electron } from 'playwright-core';
import { browserOptions } from './browser-options.mjs';
import { electronBinary } from '../../../pilot-desktop/brand-host.mjs';

const root = fileURLToPath(new URL('..', import.meta.url));
const repoRoot = resolve(root, '../..');
const outDir = process.env.PILOT_VISUAL_QA_DIR
  || (process.platform === 'win32' ? join(tmpdir(), 'pilot-wave4-visual-qa') : '/tmp/pilot-wave4-visual-qa');
const buildTmp = await mkdtemp(join(tmpdir(), 'pilot-visual-director-build-'));
const entryName = `.visual-director-audit-${process.pid}.html`;
const entryFile = join(root, entryName);

await mkdir(outDir, { recursive: true });

// 1x1 PNG data payload used for real image attachment testing in Scenario 5
const SAMPLE_PNG_BASE64 = 'iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAAS0lEQVR4nO3PQQ0AIADAQJT/oJ4gR4J8G83M3N07M+d79g3M/J8NQIAAAQIECBAgQIAAAQIECBAgQIAAAQIECBAgQIAAAQIECBD4N63eAQG/g1p6AAAAAElFTkSuQmCC';

const SANDBOX_WIDGET_HTML = [
  '<div style="font-family: var(--pilot-font-sans, system-ui); display: grid; gap: 10px; padding: 4px 0;">',
  '  <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;">',
  '    <div style="display:flex;align-items:center;gap:8px;">',
  '      <strong style="font-size:13px;">渲染帧率与 CSS 体积对比</strong>',
  '      <span id="theme-pill" style="font-size:11px;opacity:0.75;padding:2px 6px;border-radius:4px;border:1px solid var(--pilot-border, rgba(128,128,128,0.3));">theme:sync</span>',
  '    </div>',
  '    <div style="display:flex;gap:6px;">',
  '      <button id="toggle-metric" type="button" style="cursor:pointer;font-size:12px;padding:4px 10px;border-radius:6px;border:1px solid var(--pilot-border, rgba(128,128,128,0.3));background:transparent;color:inherit;">切换指标：FPS</button>',
  '      <button id="inc-sample" type="button" style="cursor:pointer;font-size:12px;padding:4px 10px;border-radius:6px;border:1px solid var(--pilot-border, rgba(128,128,128,0.3));background:transparent;color:inherit;">采样 +1 (12)</button>',
  '    </div>',
  '  </div>',
  '  <svg viewBox="0 0 420 74" width="100%" height="74" style="display:block;">',
  '    <rect x="0" y="8" width="176" height="18" rx="4" fill="var(--pilot-accent, #005fcc)" opacity="0.28"></rect>',
  '    <text x="8" y="21" font-size="11" fill="currentColor">Baseline 51.72 kB</text>',
  '    <rect x="0" y="38" width="158" height="18" rx="4" fill="var(--pilot-accent, #005fcc)"></rect>',
  '    <text x="166" y="51" font-size="11" fill="currentColor" font-weight="600">Wave 4 46.55 kB (-10.0%)</text>',
  '  </svg>',
  '</div>',
  '<script>',
  '  let samples = 12;',
  '  let mode = "FPS";',
  '  const pill = document.getElementById("theme-pill");',
  '  const sync = () => { pill.textContent = "theme:" + (document.documentElement.dataset.theme || "light"); };',
  '  sync();',
  '  window.addEventListener("pilot:theme-change", (e) => { pill.textContent = "theme:" + e.detail.theme; });',
  '  document.getElementById("inc-sample").addEventListener("click", (e) => { samples += 1; e.target.textContent = "采样 +1 (" + samples + ")"; });',
  '  document.getElementById("toggle-metric").addEventListener("click", (e) => { mode = mode === "FPS" ? "Gzip" : "FPS"; e.target.textContent = "切换指标：" + mode; });',
  '</script>',
].join('\n');

const SAMPLE_DIFF = [
  'diff --git a/pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx b/pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx',
  'index 3e11a8b..9c42f10 100644',
  '--- a/pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx',
  '+++ b/pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx',
  '@@ -18,11 +18,15 @@ export const ToolGroup = memo(function ToolGroup({ tools }: { tools: ToolRow[] }) {',
  '   const running = tools.some((item) => item.status === \'running\');',
  '-  const headline = running ? `正在执行 ${tools.length} 项工具` : `已执行 ${tools.length} 项工具`;',
  '+  const activeTool = tools.find((item) => item.status === \'running\') ?? tools.at(-1);',
  '+  const headline = running',
  '+    ? `${activeTool?.meta || activeTool?.name || \'工具\'} 执行中`',
  '+    : `已完成 ${tools.length} 项步骤`;',
  '   return (',
  '-    <details className="tool-group-box">',
  '+    <details className={`tool-group${running ? \' is-live\' : \'\'}`} open={open}>',
  '       <summary className="tool-group-summary">',
  '-        <span className="tool-label">{headline}</span>',
  '+        <span className={`tool-label${running ? \' pilot-shimmer\' : \'\'}`}>{headline}</span>',
  '         <ProcessChevron />',
  '       </summary>',
  '     </details>',
].join('\n');

const SAMPLE_PREVIEW_TS = Array.from({ length: 140 }, (_, i) => {
  const n = i + 1;
  if (n === 1) return "import { memo, useMemo } from 'react';";
  if (n === 2) return "import { useStore } from '../store.js';";
  if (n === 3) return '';
  if (n === 4) return '/** 保持纯中性炭黑表面阶梯与发丝线一致性，禁止硬编码 rgba 或模糊玻璃层。 */';
  if (n === 34) return 'export function computeSurfaceElevation(level: 0 | 1 | 2 | 3): string {';
  if (n === 35) return "  const ladder = ['--surface-ground', '--surface-sidebar', '--surface-canvas', '--surface-elevated'];";
  if (n === 36) return '  return `var(${ladder[level]})`;';
  if (n === 37) return '}';
  return `export const tokenCheckLine${n} = (value: number) => Math.max(0, value + ${n});`;
}).join('\n');

const fixtureHtml = `<html lang="zh-CN">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Pilot Visual Director QA</title>
  <link rel="icon" href="data:,">
</head>
<body>
  <div id="root"></div>
  <script type="module">
    import React from 'react';
    import { createRoot } from 'react-dom/client';
    import App from '/src/components/App.jsx';
    import { useStore } from '/src/store.js';
    import { api } from '/src/api.js';
    import { setMarkdownContext, setMarkdownNotifier } from '/src/lib/content/markdown-render.js';
    import '/src/styles.css';

    window.store = useStore;
    window.api = api;

    // Neutralize all API endpoints with rich, realistic Wave 4 mock payloads
    for (const k of Object.keys(api)) {
      if (typeof api[k] === 'function') api[k] = async () => ({});
    }

    const SAMPLE_DIFF = ${JSON.stringify(SAMPLE_DIFF)};
    const SAMPLE_PREVIEW_TS = ${JSON.stringify(SAMPLE_PREVIEW_TS)};

    api.schedules = async () => [];
    api.bookmarks = async () => [];
    api.skillDrafts = async () => [];
    api.queue = async () => ({ items: [], entries: [], held: false });
    api.worktreeInfo = async () => ({
      gitRepository: true,
      branch: 'local/wave4-squad-f-visual-qa',
      worktree: false,
      dirty: true,
      ahead: 2,
      behind: 0
    });
    api.files = async () => ({
      entries: [
        { name: 'pilot-core', path: 'pilot-core', directory: true },
        { name: 'pilot-server', path: 'pilot-server', directory: true },
        { name: 'pilot-web', path: 'pilot-web', directory: true },
        { name: 'pilot-desktop', path: 'pilot-desktop', directory: true },
        { name: 'README.md', path: 'README.md', directory: false }
      ]
    });
    api.file = async (_session, path) => ({
      path: path || 'pilot-web/frontend/src/styles/elevation.ts',
      size: SAMPLE_PREVIEW_TS.length,
      binary: false,
      truncated: false,
      content: SAMPLE_PREVIEW_TS
    });
    api.diff = async () => ({
      gitRepository: true,
      branch: 'local/wave4-squad-f-visual-qa',
      files: [
        { path: 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx', status: 'M', added: 7, removed: 3, diff: SAMPLE_DIFF },
        { path: 'pilot-web/frontend/src/styles/tokens.css', status: 'M', added: 24, removed: 18 },
        { path: 'pilot-web/frontend/src/components/composer/composer.css', status: 'M', added: 42, removed: 19 },
        { path: 'evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md', status: '??', added: 112, removed: 0 }
      ],
      diff: SAMPLE_DIFF
    });
    api.runChanges = async () => ({
      files: [
        { path: 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx', status: 'M', added: 7, removed: 3, diff: SAMPLE_DIFF }
      ]
    });
    api.workProducts = async () => ([
      {
        id: 'wp-dashboard-1',
        title: 'Wave 4 性能与包体交互看板',
        summary: '汇总 index.css 瘦身、60fps 流式帧耗时与 WCAG 对比度检验的可交互 HTML 交付产物',
        filename: 'wave4-metrics-dashboard.html',
        bytes: 4280,
        createdAt: '2026-12-08T07:30:00Z',
        sources: ['evaluation/V2_FINAL_FLASH_2026-12-08.md', 'pilot-web/frontend/src/styles/tokens.css']
      },
      {
        id: 'wp-spec-2',
        title: '设计系统 Token 规范清单',
        summary: '纯中性炭黑暗色阶梯与 4px 栅格规范文档',
        filename: 'design-tokens-spec.md',
        bytes: 6144,
        createdAt: '2026-12-08T07:12:00Z',
        sources: ['pilot-web/frontend/src/styles/tokens.css']
      }
    ]);
    api.productPreview = async () => ({
      format: 'html',
      text: '<!doctype html><html><body style="font-family:system-ui;padding:12px;margin:0;display:grid;gap:10px;"><div style="display:flex;justify-content:space-between;align-items:center;"><strong>Wave 4 终审指标概览</strong><span style="font-size:12px;opacity:.7;">46.55 kB gzip</span></div><div style="display:grid;grid-template-columns:repeat(3,1fr);gap:8px;"><div style="padding:10px;border:1px solid rgba(128,128,128,.25);border-radius:8px;"><div style="font-size:11px;opacity:.7;">裸按钮</div><div style="font-size:18px;font-weight:600;">4 (白名单)</div></div><div style="padding:10px;border:1px solid rgba(128,128,128,.25);border-radius:8px;"><div style="font-size:11px;opacity:.7;">Blur 玻璃</div><div style="font-size:18px;font-weight:600;">0 处</div></div><div style="padding:10px;border:1px solid rgba(128,128,128,.25);border-radius:8px;"><div style="font-size:11px;opacity:.7;">暗色偏色</div><div style="font-size:18px;font-weight:600;">|B-R| ≤ 4</div></div></div></body></html>',
      notice: '只读 HTML 安全沙箱快照',
      truncated: false
    });
    api.browserStatus = async () => ({
      enabled: true,
      capable: true,
      available: true,
      paused: false,
      agentControlled: true,
      controlStatus: 'ACTIVE',
      headless: false,
      activeLane: 'lane-main',
      lanes: [
        { id: 'lane-main', title: 'Pilot 本地工作台预览', url: 'http://127.0.0.1:4173/workbench', active: true }
      ],
      handoffs: [],
      evidenceCount: 3
    });
    api.browserLogs = async () => ({
      ok: true,
      lines: [
        '[15:42:08] console.info: Design system tokens hydrated (theme=dark, accent=sky)',
        '[15:42:09] network: GET /api/sessions/qa-active/validation 200 OK (14ms)'
      ]
    });
    api.browserEvidence = async () => ({ items: [] });
    api.commandTasks = async () => ([
      {
        taskId: 'cmd-build-1',
        sessionId: 'qa-active',
        command: 'npm run typecheck && npm run build',
        workdir: '/workspace/pilot/pilot-web/frontend',
        status: 'COMPLETED',
        pid: 48210,
        exitCode: 0,
        startedAt: '2026-12-08T07:40:00Z',
        finishedAt: '2026-12-08T07:40:04Z',
        background: false,
        timeoutSeconds: 120,
        reason: ''
      },
      {
        taskId: 'cmd-test-2',
        sessionId: 'qa-active',
        command: 'node --import ./scripts/register-typescript.mjs --test scripts/design-system.test.mjs',
        workdir: '/workspace/pilot/pilot-web/frontend',
        status: 'RUNNING',
        pid: 48291,
        exitCode: 0,
        startedAt: '2026-12-08T07:44:12Z',
        finishedAt: '',
        background: true,
        timeoutSeconds: 300,
        reason: ''
      }
    ]);
    api.commandLog = async () => ({
      taskId: 'cmd-test-2',
      offset: 0,
      nextOffset: 512,
      text: [
        '> node --import ./scripts/register-typescript.mjs --test scripts/design-system.test.mjs',
        '',
        '✔ WCAG 2.1 AA >= 4.5:1 across all text, action, tooltip, status pairs (1.77ms)',
        '✔ Dark theme neutral surfaces and inks are pure charcoal |B - R| <= 4 (0.07ms)',
        '✔ Full-site bare <button> whitelist guard (ErrorBoundary:3 + DiffView:1 = 4) (10.55ms)',
        'ℹ tests 32 | pass 32 | fail 0'
      ].join('\\n'),
      eof: false,
      truncated: false
    });
    api.settings = async () => ({
      model: 'claude-sonnet-4-5',
      provider: 'anthropic',
      baseUrl: 'https://api.anthropic.com/v1',
      apiKeyConfigured: true,
      temperature: 0.2,
      maxTokens: 8192,
      reasoningEffort: 'medium',
      attachmentLimits: { maxFiles: 64, maxFileBytes: 2097152, maxTotalBytes: 26214400, maxRequestBytes: 37000000 },
      profiles: [
        { id: 'prof-main', name: '主力架构模型', model: 'claude-sonnet-4-5', baseUrl: 'https://api.anthropic.com/v1', active: true },
        { id: 'prof-fast', name: '本地极速补全', model: 'qwen2.5-coder:32b', baseUrl: 'http://127.0.0.1:11434/v1', active: false }
      ]
    });
    api.modelProfiles = async () => ([
      { id: 'prof-main', name: '主力架构模型', model: 'claude-sonnet-4-5', baseUrl: 'https://api.anthropic.com/v1', active: true },
      { id: 'prof-fast', name: '本地极速补全', model: 'qwen2.5-coder:32b', baseUrl: 'http://127.0.0.1:11434/v1', active: false }
    ]);
    api.localModelServices = async () => ([
      { id: 'ollama', name: 'Ollama', baseUrl: 'http://127.0.0.1:11434/v1', available: true, models: ['qwen2.5-coder:32b', 'deepseek-r1:14b'] }
    ]);
    api.mcpServers = async () => ([
      {
        name: 'filesystem-local',
        source: 'project',
        command: 'npx -y @modelcontextprotocol/server-filesystem /workspace/pilot',
        commandOnly: 'npx',
        usable: true,
        running: true,
        failure: '',
        unsupported: '',
        toolCount: 8,
        tools: ['read_file', 'list_directory', 'search_files'],
        trustState: 'TRUSTED',
        trustNote: '已绑定配置摘要 sha256:9f2c…4a1b',
        configHash: 'sha256:9f2c4a1b'
      },
      {
        name: 'postgres-readonly',
        source: 'user',
        command: 'uvx mcp-server-postgres postgresql://localhost/pilot_dev',
        commandOnly: 'uvx',
        usable: true,
        running: false,
        failure: '',
        unsupported: '',
        toolCount: 4,
        tools: ['query', 'list_tables'],
        trustState: 'UNTRUSTED',
        trustNote: '首次调用前需人工确认启动命令',
        configHash: 'sha256:3d8e110c'
      },
      {
        name: 'figma-design-tokens',
        source: 'project',
        command: 'node scripts/figma-mcp.mjs --readonly',
        commandOnly: 'node',
        usable: false,
        running: false,
        failure: '环境变量 FIGMA_TOKEN 未设置',
        unsupported: '',
        toolCount: 0,
        tools: [],
        trustState: 'STALE',
        trustNote: '命令参数已变化，需重新审阅信任',
        configHash: 'sha256:7b11ee42'
      }
    ]);
    api.maintenanceStatus = async () => ({
      dataDir: '/Users/smt/.pilot',
      databaseSizeBytes: 18432000,
      eventCount: 14820,
      sessionCount: 24,
      backupCount: 5,
      lastBackupAt: '2026-12-08T06:00:00Z',
      lastBackupValid: true,
      diskFreeBytes: 86400000000
    });
    api.metrics = async () => ({
      uptimeSeconds: 14520,
      activeSessions: 1,
      activeRuns: 0,
      totalRuns: 68,
      failedRuns: 2,
      toolCalls: 412,
      avgRunMs: 6840
    });
    api.recovery = async () => ({
      cleanStartup: true,
      recoveredRuns: 0,
      orphanedLocks: 0,
      checkedAt: '2026-12-08T07:00:00Z'
    });
    api.diagnostics = async () => ({
      sessionId: 'qa-active',
      status: 'COMPLETED',
      events: 142,
      runs: 4,
      lastRunId: 'run-4',
      verificationStatus: 'VERIFIED',
      commandTasks: []
    });
    api.validation = async () => ({
      report: {
        current: false,
        code: 'stale_candidate',
        reason: '最近校验后又编辑了 ToolNarrativeGroup.tsx，建议重跑单测确认无回归。',
        latest: {
          status: 'passed',
          checks: ['npm run typecheck → exit 0', 'node --test scripts/design-system.test.mjs → exit 0'],
          files: ['pilot-web/frontend/src/styles/tokens.css', 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx'],
          recordedAt: '2026-12-08T07:38:00Z'
        }
      },
      recent: []
    });

    setMarkdownNotifier((text) => useStore.getState().showNotice(text));
    setMarkdownContext({
      getWorkspace: () => useStore.getState().workspace,
      openFile: (path, line) => useStore.getState().openPreview(path, line),
      openSandboxModal: (payload) => useStore.getState().setUi({ sandboxModal: payload })
    });

    const sessions = [
      { id: 'qa-active', title: 'Wave 4 工作台视觉与设计系统终审', projectId: 'pilot', status: 'RUNNING', isBlank: false, pinned: true, unread: false },
      { id: 'qa-diff', title: '重构 Diff 分栏审阅与行级批注交互', projectId: 'pilot', status: 'COMPLETED', isBlank: false, pinned: false, unread: true },
      { id: 'qa-tokens', title: '收口纯中性炭黑暗色 Token 与对比度', projectId: 'pilot', status: 'COMPLETED', isBlank: false, pinned: false, unread: false },
      { id: 'qa-blank', title: '新会话', projectId: 'pilot', status: 'IDLE', isBlank: true, pinned: false, unread: false }
    ];

    useStore.setState({
      init: async () => {},
      ready: true,
      sessionId: 'qa-active',
      sessionTitle: sessions[0].title,
      workspace: '/workspace/pilot',
      currentProjectId: 'pilot',
      sessions,
      projects: [{ id: 'pilot', name: 'pilot', folders: ['/workspace/pilot'] }],
      settingsData: {
        model: 'claude-sonnet-4-5',
        attachmentLimits: { maxFiles: 64, maxFileBytes: 2097152, maxTotalBytes: 26214400, maxRequestBytes: 37000000 }
      },
      contextStatus: { usedTokens: 28420, limitTokens: 200000 },
      hasRun: true,
      submitInput: async () => true,
      answerQuestion: async () => true,
      resolveApproval: async () => true,
      cancelRun: async () => {}
    });
    useStore.getState().setUi({
      themeMode: 'light',
      accent: 'sky',
      sidebarOpen: true,
      inspectorOpen: false,
      resultUnread: 2,
      executionMode: 'act'
    });

    createRoot(document.getElementById('root')).render(React.createElement(App));
  </script>
</body>
</html>`;

// Reusable in-page DOM geometry, overlap, truncation & WCAG AA contrast auditor
async function auditPage(page, label) {
  return page.evaluate((sceneLabel) => {
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const docOverflowX = Math.max(0, document.documentElement.scrollWidth - document.documentElement.clientWidth);

    // Detect if a modal/dialog is currently active so we audit the active interaction layer
    const dialogs = [...document.querySelectorAll('[role="dialog"], dialog[open], #palette, .pilot-command-palette, .modal-panel, .palette-panel')]
      .filter((el) => {
        const s = getComputedStyle(el);
        const r = el.getBoundingClientRect();
        return s.display !== 'none' && s.visibility !== 'hidden' && r.width > 40 && r.height > 40;
      });
    const activeDialog = dialogs.at(-1) || null;
    const auditRoot = activeDialog || document.body;

    // Container overflow checks
    const containerOverflows = [];
    for (const sel of ['.composer', '#activity', '[role="dialog"]', '.topbar', '.sidebar']) {
      const el = document.querySelector(sel);
      if (!el) continue;
      const r = el.getBoundingClientRect();
      if (r.width === 0 || r.height === 0) continue;
      if (sel === '.sidebar' && r.right <= 1) continue; // closed offscreen mobile drawer
      if (r.right > vw + 2 || r.left < -2) {
        containerOverflows.push({
          selector: sel,
          left: Math.round(r.left),
          right: Math.round(r.right),
          viewportWidth: vw
        });
      }
      if (sel === '[role="dialog"]' && el.scrollWidth > el.clientWidth + 2) {
        containerOverflows.push({
          selector: `${sel} (scrollWidth)`,
          scrollWidth: Math.round(el.scrollWidth),
          clientWidth: Math.round(el.clientWidth)
        });
      }
    }

    // Helper: compute visible clipped rect inside viewport & overflow-hidden ancestors
    function isInsideClosedDetails(el) {
      let cur = el;
      while (cur && cur !== document.documentElement) {
        const parent = cur.parentElement;
        if (parent && parent.tagName === 'DETAILS' && !parent.hasAttribute('open')) {
          if (cur.tagName !== 'SUMMARY') return true;
        }
        cur = parent;
      }
      return false;
    }

    function visibleRect(el) {
      if (isInsideClosedDetails(el)) return null;
      const s = getComputedStyle(el);
      if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return null;
      const r = el.getBoundingClientRect();
      if (r.width < 1 || r.height < 1) return null;
      let left = Math.max(0, r.left);
      let top = Math.max(0, r.top);
      let right = Math.min(vw, r.right);
      let bottom = Math.min(vh, r.bottom);
      let p = el.parentElement;
      while (p && p !== document.documentElement) {
        const ps = getComputedStyle(p);
        if (ps.display === 'none' || ps.visibility === 'hidden' || parseFloat(ps.opacity) === 0) return null;
        if (/(hidden|clip|auto|scroll)/.test(ps.overflowX + ' ' + ps.overflowY)) {
          const pr = p.getBoundingClientRect();
          left = Math.max(left, pr.left);
          top = Math.max(top, pr.top);
          right = Math.min(right, pr.right);
          bottom = Math.min(bottom, pr.bottom);
        }
        p = p.parentElement;
      }
      if (right - left < 2 || bottom - top < 2) return null;
      return { left, top, right, bottom, width: right - left, height: bottom - top };
    }

    function shortSelector(el) {
      if (el.id) return `#${el.id}`;
      const cls = typeof el.className === 'string'
        ? el.className.trim().split(/\s+/).filter(Boolean).slice(0, 2).join('.')
        : '';
      return `${el.tagName.toLowerCase()}${cls ? '.' + cls : ''}`;
    }

    // 1) Interactive control & floating hint overlap audit (plus ChangeRow name/stat collision check)
    const interactives = [...auditRoot.querySelectorAll('button, a[href], input:not([type="hidden"]), select, textarea, [role="tab"], [role="button"], [role="menuitem"], summary, .latest-hint')]
      .filter((el) => !el.closest('.sr-only, [aria-hidden="true"]'))
      .map((el) => ({
        el,
        rect: visibleRect(el),
        layer: el.closest('[popover], [role="menu"], [role="dialog"], .composer-suggest, .changed-hover-pop') || auditRoot
      }))
      .filter((item) => item.rect);

    const overlaps = [];
    for (let i = 0; i < interactives.length; i++) {
      const a = interactives[i];
      for (let j = i + 1; j < interactives.length; j++) {
        const b = interactives[j];
        if (a.layer !== b.layer) continue;
        if (a.el.contains(b.el) || b.el.contains(a.el)) continue;
        const ow = Math.min(a.rect.right, b.rect.right) - Math.max(a.rect.left, b.rect.left);
        const oh = Math.min(a.rect.bottom, b.rect.bottom) - Math.max(a.rect.top, b.rect.top);
        if (ow >= 3 && oh >= 3 && ow * oh >= 20) {
          overlaps.push({
            a: `${shortSelector(a.el)}("${(a.el.innerText || a.el.getAttribute('aria-label') || '').trim().slice(0, 20)}")`,
            b: `${shortSelector(b.el)}("${(b.el.innerText || b.el.getAttribute('aria-label') || '').trim().slice(0, 20)}")`,
            overlapPx: `${Math.round(ow)}x${Math.round(oh)}`
          });
        }
      }
    }
    // Also detect sibling text collisions inside file rows (e.g. .change-row-name colliding with .change-row-stat)
    for (const row of auditRoot.querySelectorAll('.change-row')) {
      const nameEl = row.querySelector('.change-row-name');
      const statEl = row.querySelector('.change-row-stat');
      if (!nameEl || !statEl) continue;
      const nr = visibleRect(nameEl);
      const sr = visibleRect(statEl);
      if (!nr || !sr) continue;
      const ow = Math.min(nr.right, sr.right) - Math.max(nr.left, sr.left);
      const oh = Math.min(nr.bottom, sr.bottom) - Math.max(nr.top, sr.top);
      if (ow >= 2 && oh >= 2) {
        overlaps.push({
          a: `.change-row-name("${nameEl.innerText.trim().slice(0, 24)}")`,
          b: `.change-row-stat("${statEl.innerText.trim().slice(0, 16)}")`,
          overlapPx: `${Math.round(ow)}x${Math.round(oh)}`
        });
      }
    }

    // 2) Truncation / clipping audit on critical UI chrome & controls
    const truncations = [];
    const checkClipSelectors = [
      'button', '[role="tab"]', '.status-pill', '#run-state', '.run-state-label',
      '.settings-category', '.verification-strip-badge', '.turn-card-title',
      '.approval-title', '.question-title', 'h1', 'h2', 'h3'
    ].join(',');
    for (const el of auditRoot.querySelectorAll(checkClipSelectors)) {
      if (el.closest('.sr-only, [aria-hidden="true"]')) continue;
      const r = visibleRect(el);
      if (!r) continue;
      const s = getComputedStyle(el);
      const text = (el.innerText || '').trim();
      if (!text) continue;
      // Ignore intentional ellipsis on session titles / long file path buttons
      const isIntentionalEllipsis = s.textOverflow === 'ellipsis' && el.matches('.session-main, .session-title, .change-file-btn, .work-item, .file-ref, .topbar-title, .workspace-trigger, .model-trigger, #workspace-name, #model-trigger');
      if (!isIntentionalEllipsis && el.scrollWidth > el.clientWidth + 2 && /(hidden|clip)/.test(s.overflowX)) {
        truncations.push({
          kind: 'horizontal-clip',
          selector: shortSelector(el),
          text: text.slice(0, 32),
          scrollWidth: Math.round(el.scrollWidth),
          clientWidth: Math.round(el.clientWidth)
        });
      }
      if (el.scrollHeight > el.clientHeight + 4 && /(hidden|clip)/.test(s.overflowY) && s.webkitLineClamp === 'none') {
        truncations.push({
          kind: 'vertical-clip',
          selector: shortSelector(el),
          text: text.slice(0, 32),
          scrollHeight: Math.round(el.scrollHeight),
          clientHeight: Math.round(el.clientHeight)
        });
      }
    }

    // 3) WCAG 2.1 AA contrast spot-check using real canvas alpha compositing
    const canvas = document.createElement('canvas');
    canvas.width = 1;
    canvas.height = 1;
    const ctx = canvas.getContext('2d', { willReadFrequently: true });

    function parseRgba(cssColor) {
      ctx.clearRect(0, 0, 1, 1);
      ctx.fillStyle = cssColor;
      ctx.fillRect(0, 0, 1, 1);
      const [r, g, b, a] = ctx.getImageData(0, 0, 1, 1).data;
      return [r, g, b, a / 255];
    }

    function effectiveBg(el) {
      const chain = [];
      let node = el;
      while (node && node.nodeType === 1) {
        const bg = getComputedStyle(node).backgroundColor;
        if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') chain.push(bg);
        node = node.parentElement;
      }
      const theme = document.documentElement.dataset.theme;
      const rootFallback = theme === 'dark' ? '#161618' : '#ffffff';
      ctx.clearRect(0, 0, 1, 1);
      ctx.fillStyle = rootFallback;
      ctx.fillRect(0, 0, 1, 1);
      for (let i = chain.length - 1; i >= 0; i--) {
        ctx.fillStyle = chain[i];
        ctx.fillRect(0, 0, 1, 1);
      }
      const [r, g, b] = ctx.getImageData(0, 0, 1, 1).data;
      return [r, g, b];
    }

    function luminance([r, g, b]) {
      return [r, g, b]
        .map((v) => v / 255)
        .map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
        .reduce((acc, v, i) => acc + v * [0.2126, 0.7152, 0.0722][i], 0);
    }

    function contrastRatio(fgCss, bgRgb) {
      // Composite fg over bgRgb so semi-transparent inks are measured accurately
      ctx.clearRect(0, 0, 1, 1);
      ctx.fillStyle = `rgb(${bgRgb[0]}, ${bgRgb[1]}, ${bgRgb[2]})`;
      ctx.fillRect(0, 0, 1, 1);
      ctx.fillStyle = fgCss;
      ctx.fillRect(0, 0, 1, 1);
      const [fr, fg, fb] = ctx.getImageData(0, 0, 1, 1).data;
      const l1 = luminance([fr, fg, fb]);
      const l2 = luminance(bgRgb);
      return {
        ratio: (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05),
        fgHex: `#${[fr, fg, fb].map((x) => x.toString(16).padStart(2, '0')).join('')}`,
        bgHex: `#${bgRgb.map((x) => x.toString(16).padStart(2, '0')).join('')}`
      };
    }

    const contrastFailures = [];
    let contrastChecked = 0;
    const seenContrastKeys = new Set();
    const walker = document.createTreeWalker(auditRoot, NodeFilter.SHOW_TEXT);
    let node;
    while ((node = walker.nextNode())) {
      const txt = node.nodeValue?.trim();
      if (!txt || txt.length === 0) continue;
      const el = node.parentElement;
      if (!el) continue;
      if (el.closest('.sr-only, [aria-hidden="true"], svg, style, script, pre code')) continue;
      if (el.closest('button:disabled, [disabled], [aria-disabled="true"], .is-disabled')) continue;
      const r = visibleRect(el);
      if (!r) continue;
      const s = getComputedStyle(el);
      if (s.webkitTextFillColor === 'rgba(0, 0, 0, 0)' || s.backgroundClip === 'text') continue; // shimmer text uses background-clip
      const opacity = parseFloat(s.opacity);
      if (opacity < 0.85) continue; // quiet/faded decorative chrome or disabled state
      const fontSize = parseFloat(s.fontSize) || 13;
      const fontWeight = parseInt(s.fontWeight, 10) || 400;
      const isLarge = fontSize >= 24 || (fontSize >= 18.66 && fontWeight >= 700);
      const threshold = isLarge ? 3.0 : 4.5;
      const bg = effectiveBg(el);
      const res = contrastRatio(s.color, bg);
      contrastChecked += 1;
      if (res.ratio < threshold - 0.05) {
        const key = `${shortSelector(el)}|${res.fgHex}|${res.bgHex}`;
        if (!seenContrastKeys.has(key)) {
          seenContrastKeys.add(key);
          contrastFailures.push({
            selector: shortSelector(el),
            text: txt.slice(0, 28),
            fg: res.fgHex,
            bg: res.bgHex,
            ratio: Number(res.ratio.toFixed(2)),
            threshold,
            fontSize: Math.round(fontSize)
          });
        }
      }
    }

    // 4) Check dark mode neutral surface RGB bias (|B - R|) on live computed surfaces
    const theme = document.documentElement.dataset.theme;
    const neutralChecks = [];
    if (theme === 'dark') {
      const rootStyle = getComputedStyle(document.documentElement);
      for (const token of ['--surface-ground', '--surface-sidebar', '--surface-canvas', '--surface-subtle', '--surface-elevated', '--ink-primary', '--ink-secondary', '--ink-tertiary']) {
        const val = rootStyle.getPropertyValue(token).trim();
        if (!val) continue;
        const [r, g, b] = parseRgba(val);
        neutralChecks.push({ token, value: val, diffBR: Math.abs(b - r) });
      }
    }

    return {
      scene: sceneLabel,
      theme,
      viewport: `${vw}x${vh}`,
      docOverflowX,
      containerOverflows,
      overlapCount: overlaps.length,
      overlaps: overlaps.slice(0, 10),
      truncationCount: truncations.length,
      truncations: truncations.slice(0, 10),
      contrastChecked,
      contrastFailureCount: contrastFailures.length,
      contrastFailures: contrastFailures.slice(0, 12),
      darkNeutralMaxBR: neutralChecks.length ? Math.max(...neutralChecks.map((x) => x.diffBR)) : null
    };
  }, label);
}

async function settleAndCapture(page, filename, label) {
  await page.mouse.move(0, 0);
  await page.evaluate(async () => {
    await document.fonts?.ready;
    await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)));
  });
  await page.waitForTimeout(180);
  const fullPath = join(outDir, filename);
  await page.screenshot({ path: fullPath, timeout: 25000, animations: 'disabled' });
  const metrics = await auditPage(page, label);
  return { filename, path: fullPath, ...metrics };
}

// Helper to build turn blocks cleanly
function makeScenarioStates() {
  const now = Date.now();

  const activeThreadRows = [
    {
      type: 'user',
      key: 'u-1',
      sequence: 1,
      text: '帮我把工作台的暗色表面体系收口到纯中性炭黑，并检查高频流式输出时的工具叙事行是否卡顿。',
      attachments: [],
      imagePositions: []
    },
    {
      type: 'turn',
      key: 't-1',
      runIds: ['run-1'],
      tools: [
        { callId: 'c1', name: 'read_file', args: '{"path":"pilot-web/frontend/src/styles/tokens.css"}', status: 'ok', meta: '读取 tokens.css', body: '418 lines', startedAt: now - 42000, finishedAt: now - 40500, agentId: null, runId: 'run-1' },
        { callId: 'c2', name: 'rg_search', args: '{"pattern":"backdrop-filter"}', status: 'ok', meta: '检索模糊玻璃残留', body: '0 matches', startedAt: now - 40000, finishedAt: now - 39100, agentId: null, runId: 'run-1' }
      ],
      toolIndex: {},
      thinking: null,
      blocks: [
        { blockId: 'run-1:0', runId: 'run-1', ordinal: 0, kind: 'reasoning', phase: 'reasoning', revision: 1, settled: true, text: '先检查 tokens.css 中全部深色表面的 RGB 通道差值，确认是否存在蓝灰偏色；再扫描所有 CSS 文件确认无 backdrop-filter: blur。', startedAt: now - 44000, finishedAt: now - 42100 },
        { blockId: 'run-1:1', runId: 'run-1', ordinal: 1, kind: 'tool', phase: 'tool', revision: 1, settled: true, toolCall: { callId: 'c1', name: 'read_file', args: '{"path":"pilot-web/frontend/src/styles/tokens.css"}', status: 'ok', meta: '读取 tokens.css', body: '已读取 418 行语义 Token 定义' }, startedAt: now - 42000, finishedAt: now - 40500 },
        { blockId: 'run-1:2', runId: 'run-1', ordinal: 2, kind: 'tool', phase: 'tool', revision: 1, settled: true, toolCall: { callId: 'c2', name: 'rg_search', args: '{"pattern":"backdrop-filter"}', status: 'ok', meta: '检索 backdrop-filter 残留', body: '0 处业务样式匹配' }, startedAt: now - 40000, finishedAt: now - 39100 },
        { blockId: 'run-1:3', runId: 'run-1', ordinal: 3, kind: 'text', phase: 'final', revision: 1, settled: true, text: '已完成首轮基线扫描：\n\n1. `tokens.css` 暗色表面阶梯（`#0e0e10` → `#121214` → `#161618` → `#1c1c1e` → `#232326`）全部满足 `|B - R| ≤ 4`，无蓝灰偏色。\n2. 业务样式中 `backdrop-filter: blur` 为 **0 处**，卡片层级保持零阴影与发丝线分割。' }
      ],
      reply: { text: '已完成首轮基线扫描。', live: false },
      stats: { startedAt: now - 44000, finishedAt: now - 35000, modelRequests: 2, inputTokens: 14280, outputTokens: 412, cachedInputTokens: 11200, contextTokens: 14692, contextLimit: 200000, exact: true },
      agents: {}
    },
    {
      type: 'user',
      key: 'u-2',
      sequence: 2,
      text: '继续验证 60fps 高频流式增量渲染与工具执行时的微流光状态。',
      attachments: [],
      imagePositions: []
    },
    {
      type: 'turn',
      key: 't-2',
      runIds: ['run-2'],
      tools: [],
      toolIndex: {},
      thinking: null,
      blocks: [
        { blockId: 'run-2:0', runId: 'run-2', ordinal: 0, kind: 'reasoning', phase: 'reasoning', revision: 4, settled: false, text: '正在核对 AssistantTurnBlocks 的 React.memo 浅比较边界，确保工具组与已完成块在正文流式 delta 期间不触发整页重绘。\n下一步执行 120 帧连续推流压测并采样 P95 帧耗时。', startedAt: now - 4500, finishedAt: null },
        { blockId: 'run-2:1', runId: 'run-2', ordinal: 1, kind: 'tool', phase: 'tool', revision: 2, settled: true, toolCall: { callId: 'c3', name: 'read_file', args: '{"path":"pilot-web/frontend/src/components/thread/AssistantBlocks.tsx"}', status: 'ok', meta: '检查记忆化边界', body: 'memo comparator verified' }, startedAt: now - 3600, finishedAt: now - 2400 },
        { blockId: 'run-2:2', runId: 'run-2', ordinal: 2, kind: 'tool', phase: 'tool', revision: 3, settled: false, toolCall: { callId: 'c4', name: 'run_command', args: '{"command":"node scripts/thread-craft.test.mjs"}', status: 'running', meta: '验证 60fps 帧耗时与流光叙事行', body: 'Running 60fps frame stability check...' }, startedAt: now - 2100, finishedAt: undefined }
      ],
      reply: { text: '', live: true },
      stats: { runId: 'run-2', startedAt: now - 4500, finishedAt: null, modelRequests: 1, inputTokens: 16400, outputTokens: 148, cachedInputTokens: 13100, contextTokens: 16548, contextLimit: 200000, exact: true },
      agents: {}
    }
  ];

  const richMarkdownText = [
    '## Wave 4 终审排版与沙箱交互核验',
    '',
    '### 核心工程指标对比（无斑马纹极简数据表）',
    '',
    '| 门禁维度 | Wave 3 基线 | Wave 4 实测 | 状态 |',
    '| --- | ---: | ---: | --- |',
    '| 主样式 `index.css` gzip | 51.72 kB | **46.55 kB** | 通过 (-10.0%) |',
    '| 全站裸 `<button>` 数量 | 42 处 | **4 处**（白名单） | 通过 |',
    '| 暗色纯中性偏色 `\\|B-R\\|` | 18 | **≤ 4** | 通过 |',
    '',
    '```ts',
    'export function assertHairlineContrast(fg: string, bg: string): boolean {',
    '  return contrastRatio(fg, bg) >= 4.5; // WCAG 2.1 AA',
    '}',
    '```',
    '',
    '```html-widget title="Wave 4 指标交互沙箱"',
    SANDBOX_WIDGET_HTML,
    '```'
  ].join('\n');

  const richAndPlanRows = [
    {
      type: 'user',
      key: 'u-rich',
      sequence: 1,
      text: '汇总 Wave 4 关键指标表格、示例代码与可交互沙箱卡片，并给出下一步验收计划。',
      attachments: [],
      imagePositions: []
    },
    {
      type: 'turn',
      key: 't-rich',
      runIds: ['run-rich'],
      tools: [],
      toolIndex: {},
      thinking: null,
      blocks: [
        { blockId: 'run-rich:0', runId: 'run-rich', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: richMarkdownText }
      ],
      reply: { text: richMarkdownText, live: false },
      stats: { startedAt: now - 12000, finishedAt: now - 8500, modelRequests: 1, inputTokens: 18200, outputTokens: 520, cachedInputTokens: 14900, contextTokens: 18720, contextLimit: 200000, exact: true },
      agents: {}
    },
    {
      type: 'plan',
      key: 'plan-qa-review',
      items: [
        { step: '验证 Chromium 10 大核心场景明暗双主题与 DOM 几何零溢出', status: 'pending' },
        { step: '核验 Electron 真实桌面窗口安全区与顶部红绿灯避让', status: 'pending' },
        { step: '逐张人工肉眼审图并输出冷酷终审裁决报告', status: 'pending' }
      ]
    }
  ];

  const outcomeRows = [
    {
      type: 'user',
      key: 'u-out-1',
      sequence: 1,
      text: '执行全量跨平台冒烟与设计系统单测，并汇报异常或阻塞项。',
      attachments: [],
      imagePositions: []
    },
    {
      type: 'turn',
      key: 't-out-1',
      runIds: ['run-out-1'],
      tools: [],
      toolIndex: {},
      thinking: null,
      blocks: [
        { blockId: 'run-out-1:0', runId: 'run-out-1', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: true, text: '首轮调用外部校验模型时触发网关超时，已自动记录技术上下文；随后继续完成了本地离线单测并标记剩余阻塞项。' }
      ],
      reply: { text: '首轮调用外部校验模型时触发网关超时。', live: false },
      stats: null,
      agents: {}
    },
    {
      type: 'result',
      key: 'res-error-human',
      tone: 'error',
      title: '模型服务暂时不可用',
      detail: 'HTTP 502 Bad Gateway: upstream anthropic proxy timed out after 30000ms (request_id=req_wave4_9921a)',
      errorCode: 'MODEL_ERROR',
      runIds: ['run-out-1'],
      continued: false,
      resumable: false,
      changedFiles: [],
      checks: ['design-system.test.mjs'],
      planDone: 2,
      planTotal: 4
    },
    {
      type: 'result',
      key: 'res-partial-blocked',
      tone: 'warn',
      title: '部分完成 · 仍有 1 项阻塞待确认',
      detail: '已完成设计系统静态单测与生产包体校验，但仍有 1 项依赖本机凭据的外部检查未能自动完成。',
      runIds: ['run-out-2'],
      outcome: 'PARTIAL',
      continued: false,
      resumable: false,
      planDone: 3,
      planTotal: 4,
      blockedSteps: [
        'Figma MCP 服务端缺少 FIGMA_TOKEN 环境变量，已跳过线上比对',
        '等待确认是否保留 ErrorBoundary 3 处裸按钮白名单'
      ],
      checks: ['npm run typecheck', 'npm run build', 'design-system.test.mjs'],
      changedFiles: [
        { path: 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx', status: 'M', added: 7, removed: 3, diff: SAMPLE_DIFF },
        { path: 'pilot-web/frontend/src/styles/tokens.css', status: 'M', added: 24, removed: 18 },
        { path: 'pilot-web/frontend/src/components/composer/composer.css', status: 'M', added: 42, removed: 19 }
      ]
    }
  ];

  return { activeThreadRows, richAndPlanRows, outcomeRows };
}

let server;
let browser;
let electronApp;

const results = [];
const consoleErrors = [];
const pageErrors = [];
let streamingBench = null;
let electronStatus = 'pending';

try {
  await writeFile(entryFile, fixtureHtml, 'utf8');
  try {
    await build({
      root,
      logLevel: 'warn',
      build: { outDir: buildTmp, emptyOutDir: false, rollupOptions: { input: entryFile } }
    });
  } finally {
    await rm(entryFile, { force: true });
  }
  const fontsDir = join(root, '../src/main/resources/static/fonts');
  if (existsSync(fontsDir)) {
    await cp(fontsDir, join(buildTmp, 'fonts'), { recursive: true });
  }
  server = await preview({ root, build: { outDir: buildTmp }, preview: { host: '127.0.0.1', port: 0, proxy: {} } });
  const url = `http://127.0.0.1:${server.httpServer.address().port}/${entryName}`;

  const states = makeScenarioStates();

  browser = await chromium.launch(browserOptions({ headless: true }));
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
  const page = await context.newPage();
  page.setDefaultTimeout(12000);
  page.on('console', (msg) => {
    if (msg.type() === 'error') consoleErrors.push(msg.text());
  });
  page.on('pageerror', (err) => pageErrors.push(err.message));
  const mockTasksPayload = [
    {
      taskId: 'cmd-build-1',
      sessionId: 'qa-active',
      command: 'npm run typecheck && npm run build',
      workdir: '/workspace/pilot/pilot-web/frontend',
      status: 'COMPLETED',
      pid: 48210,
      exitCode: 0,
      startedAt: '2026-12-08T07:40:00Z',
      finishedAt: '2026-12-08T07:40:04Z',
      background: false,
      timeoutSeconds: 120,
      reason: ''
    },
    {
      taskId: 'cmd-test-2',
      sessionId: 'qa-active',
      command: 'node --import ./scripts/register-typescript.mjs --test scripts/design-system.test.mjs',
      workdir: '/workspace/pilot/pilot-web/frontend',
      status: 'RUNNING',
      pid: 48291,
      exitCode: null,
      startedAt: '2026-12-08T07:44:12Z',
      finishedAt: '',
      background: true,
      timeoutSeconds: 300,
      reason: ''
    }
  ];
  await page.route('**/api/**', (route) => {
    const reqUrl = route.request().url();
    const accept = route.request().headers()['accept'] || '';
    if (accept.includes('text/event-stream') || /\/(events|stream|mirror)(\?|$)/.test(reqUrl)) {
      return route.fulfill({ status: 200, contentType: 'text/event-stream', body: ': ok\n\n' });
    }
    if (/\/commands(\?|$)/.test(reqUrl)) {
      return route.fulfill({ json: { tasks: mockTasksPayload } });
    }
    return route.fulfill({ json: {} });
  });

  await page.goto(url);
  await page.waitForFunction(() => Boolean(window.store?.getState?.().ready));

  async function resetBase(theme, patch = {}, uiPatch = {}) {
    await page.evaluate(({ theme, patch, uiPatch }) => {
      const s = window.store.getState();
      s.setTheme(theme);
      s.setUi({
        themeMode: theme,
        accent: 'sky',
        sidebarOpen: window.innerWidth > 960,
        inspectorOpen: false,
        inspectorTab: 'changes',
        changeView: null,
        reviewRunId: null,
        reviewExpanded: false,
        settingsOpen: false,
        paletteOpen: false,
        workspaceDialogOpen: false,
        sandboxModal: null,
        notice: null,
        mirror: { mode: 'idle', url: '', headless: false, paused: false, agentControlled: false, controlStatus: '', activeLane: '', lanes: [], handoffs: [], lastAction: null, evidenceCount: 0, evidenceVersion: 0 },
        browserStatus: null,
        executionMode: 'act',
        ...uiPatch
      });
      window.store.setState({
        sessionId: 'qa-active',
        sessionTitle: 'Wave 4 工作台视觉与设计系统终审',
        running: false,
        cancelling: false,
        hasRun: true,
        lastOutcome: 'completed',
        validation: null,
        pendingApprovals: {},
        pendingQuestions: {},
        queueEntries: [],
        queueHeld: false,
        ...patch
      });
    }, { theme, patch, uiPatch });
  }

  // =========================================================================
  // SCENARIO 1: Empty State / Onboarding (1440x900 Light & Dark)
  // =========================================================================
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      sessionId: 'qa-blank',
      sessionTitle: '新会话',
      hasRun: false,
      lastOutcome: '',
      thread: {
        rows: [],
        windowEvents: [],
        cursor: 0,
        replaying: false,
        activityCount: 0,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    });
    results.push(await settleAndCapture(page, `01-empty-onboarding-${theme}.png`, `S1 Empty/Onboarding (${theme})`));
  }

  // =========================================================================
  // SCENARIO 2: Active Multi-turn + Shimmer Tool Narrative + Live Thinking (Light & Dark)
  // =========================================================================
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      running: true,
      runId: 'run-2',
      runStartedAt: Date.now() - 4500,
      lastEventAt: Date.now(),
      lastOutcome: '',
      thread: {
        rows: states.activeThreadRows,
        windowEvents: [],
        cursor: 10,
        replaying: false,
        activityCount: 4,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    });
    results.push(await settleAndCapture(page, `02-active-thread-live-${theme}.png`, `S2 Active Thread + Live Shimmer (${theme})`));
  }

  // =========================================================================
  // SCENARIO 3: Rich Markdown (Headings/Table/Code) + Sandbox UI + Plan Review Annotations (Light & Dark)
  // =========================================================================
  await page.setViewportSize({ width: 1440, height: 900 });
  await resetBase('light', {
    thread: {
      rows: states.richAndPlanRows,
      windowEvents: [],
      cursor: 12,
      replaying: false,
      activityCount: 2,
      history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
    }
  }, { executionMode: 'plan' });
  await page.locator('.md-code.is-sandbox iframe.pilot-sandbox-iframe[data-sandbox-ready="true"]').first().waitFor({ timeout: 10000 });
  // Add 1 saved annotation on Plan step 1 so we verify PlanReview inline annotation UI too
  const planCard = page.locator('.plan-card.is-plan-review');
  await planCard.waitFor();
  await planCard.getByRole('button', { name: '批注第 1 步' }).click();
  await planCard.getByLabel('第 1 步批注内容').fill('重点核查暗色中性偏色与 390px 窄屏截断');
  await planCard.getByRole('button', { name: '保存批注', exact: true }).click();
  await planCard.getByText('已收集 1 条批注').waitFor();

  for (const theme of ['light', 'dark']) {
    await page.evaluate((t) => {
      window.store.getState().setTheme(t);
      const scroller = document.querySelector('.thread');
      if (scroller) scroller.scrollTop = 0;
    }, theme);
    await page.waitForTimeout(220);
    results.push(await settleAndCapture(page, `03a-rich-md-sandbox-${theme}.png`, `S3a Rich Markdown + Table + Code (${theme})`));
    await page.evaluate(() => {
      const scroller = document.querySelector('.thread');
      if (scroller) scroller.scrollTop = scroller.scrollHeight;
    });
    results.push(await settleAndCapture(page, `03b-plan-review-${theme}.png`, `S3b Sandbox Widget + Plan Review Card (${theme})`));
  }

  // =========================================================================
  // SCENARIO 4: Outcomes (Partial / Blocked / Human Error Card) + VerificationStrip (Light & Dark)
  // =========================================================================
  const mockValidation = {
    report: {
      current: false,
      code: 'stale_candidate',
      reason: '最近校验后又修改了 ToolNarrativeGroup.tsx，建议重跑单测确认无回归。',
      latest: {
        status: 'passed',
        checks: ['npm run typecheck → exit 0', 'node --test scripts/design-system.test.mjs → exit 0'],
        files: ['pilot-web/frontend/src/styles/tokens.css', 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx'],
        recordedAt: '2026-12-08T07:38:00Z'
      }
    },
    recent: []
  };
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      hasRun: true,
      validation: mockValidation,
      lastOutcome: 'PARTIAL',
      thread: {
        rows: states.outcomeRows,
        windowEvents: [],
        cursor: 20,
        replaying: false,
        activityCount: 3,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    });
    await page.locator('#verification-strip').waitFor();
    await page.evaluate(() => {
      const el = document.querySelector('[data-row-key="res-partial-blocked"]');
      el?.scrollIntoView({ block: 'end', behavior: 'instant' });
    });
    results.push(await settleAndCapture(page, `04-outcomes-verification-${theme}.png`, `S4 Outcomes + VerificationStrip (${theme})`));
  }

  // =========================================================================
  // SCENARIO 5: Hero Composer + Attachments + MessageQueue + ApprovalDock + QuestionDock (Light & Dark)
  // =========================================================================
  const attPngPath = join(buildTmp, 'preview-shot.png');
  const attMdPath = join(buildTmp, 'design-notes.md');
  await writeFile(attPngPath, Buffer.from(SAMPLE_PNG_BASE64, 'base64'));
  await writeFile(attMdPath, '# Design QA Notes\n- Check hairline contrast\n- Verify dock spacing\n', 'utf8');

  await page.setViewportSize({ width: 1440, height: 900 });
  await resetBase('light', {
    running: true,
    runId: 'run-dock',
    lastEventAt: Date.now(),
    thread: {
      rows: states.activeThreadRows.slice(0, 2),
      windowEvents: [],
      cursor: 5,
      replaying: false,
      activityCount: 2,
      history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
    },
    queueEntries: [
      { text: '完成后把 Inspector 变更面板切到分栏模式核对 Diff 行号对齐', mode: 'act' },
      { text: '导出最终视觉终审报告并核查 390px 移动端抽屉交互', mode: 'plan' }
    ],
    pendingApprovals: {
      'apr-1': {
        callId: 'apr-1',
        agent: null,
        name: 'mcp_call',
        args: '调用 filesystem-local.write_file 写入验收快照配置',
        structuredArgs: { server: 'filesystem-local', tool: 'write_file', configHash: 'sha256:9f2c', toolHash: 'sha256:4a1b' },
        requestedAt: Date.now()
      }
    },
    pendingQuestions: {
      'q-1': {
        callId: 'q-1',
        question: '检测到 2 项待定样式微调，下一步优先按哪种策略处理？',
        options: ['严格按 Linear 发丝线与零阴影规范收口 (Recommended)', '保留当前卡片边框厚度', '仅在暗色主题收紧表面阶梯'],
        requestedAt: Date.now()
      }
    }
  });
  await page.locator('input[type="file"]').first().setInputFiles([attPngPath, attMdPath]);
  await page.locator('#input-flow').fill('请结合附件中的设计规范与截图，优先确认 Dock 堆栈与主输入框的视觉层次。');
  await page.locator('#approval-dock').waitFor();
  await page.locator('#question-dock').waitFor();

  for (const theme of ['light', 'dark']) {
    await page.evaluate((t) => window.store.getState().setTheme(t), theme);
    results.push(await settleAndCapture(page, `05-composer-docks-${theme}.png`, `S5 Hero Composer + All Docks (${theme})`));
  }

  // Clear composer draft & attachments for clean subsequent scenarios
  await page.locator('#input-flow').fill('');
  while (await page.locator('.composer-att-remove, .composer-files button[aria-label*="移除"], .attachment-chip button').count()) {
    await page.locator('.composer-att-remove, .composer-files button[aria-label*="移除"], .attachment-chip button').first().click();
  }
  await page.evaluate(() => {
    window.store.getState().setUi({
      notice: null,
      mirror: { mode: 'idle', url: '', headless: false, paused: false, agentControlled: false, controlStatus: '', activeLane: '', lanes: [], handoffs: [], lastAction: null, evidenceCount: 0, evidenceVersion: 0 },
      browserStatus: null
    });
  });

  // =========================================================================
  // SCENARIO 6: Inspector ChangesPanel (Split Syntax Diff + Review Comment) & PreviewPanel (Light & Dark)
  // =========================================================================
  const changeReport = {
    gitRepository: true,
    branch: 'local/wave4-squad-f-visual-qa',
    files: [
      { path: 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx', status: 'M', added: 7, removed: 3, diff: SAMPLE_DIFF },
      { path: 'pilot-web/frontend/src/styles/tokens.css', status: 'M', added: 24, removed: 18 },
      { path: 'pilot-web/frontend/src/components/composer/composer.css', status: 'M', added: 42, removed: 19 },
      { path: 'evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md', status: '??', added: 112, removed: 0 }
    ],
    diff: SAMPLE_DIFF
  };
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.evaluate(() => localStorage.setItem('pilot.diffMode', 'split'));
    await resetBase(theme, {
      changeReport,
      lastRunId: 'run-1',
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    }, {
      sidebarOpen: false,
      inspectorOpen: true,
      inspectorTab: 'changes',
      changeView: 'pilot-web/frontend/src/components/thread/ToolNarrativeGroup.tsx',
      reviewExpanded: true
    });
    await page.locator('#change-diff').waitFor();
    // Click a real diff line-number gutter button (not hunk undo!) to open inline review comment bar
    const gutterBtn = page.locator('#change-diff .diff-line.is-add button.n, #change-diff .diff-line button.n').first();
    if (await gutterBtn.count()) {
      await gutterBtn.click();
    }
    results.push(await settleAndCapture(page, `06a-inspector-changes-split-${theme}.png`, `S6a Inspector ChangesPanel Split Diff (${theme})`));
  }

  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      _previewData: {
        path: 'pilot-web/frontend/src/styles/elevation.ts',
        size: SAMPLE_PREVIEW_TS.length,
        binary: false,
        truncated: false,
        content: SAMPLE_PREVIEW_TS
      },
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    }, {
      sidebarOpen: true,
      inspectorOpen: true,
      inspectorTab: 'preview',
      previewPath: 'pilot-web/frontend/src/styles/elevation.ts',
      previewLine: 35
    });
    await page.locator('#preview-body').waitFor();
    results.push(await settleAndCapture(page, `06b-inspector-preview-${theme}.png`, `S6b Inspector PreviewPanel (${theme})`));
  }

  // =========================================================================
  // SCENARIO 7: Inspector BrowserPanel + CommandsPanel + WorkProductsPanel (Light & Dark coverage)
  // =========================================================================
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    }, {
      sidebarOpen: true,
      inspectorOpen: true,
      inspectorTab: 'browser',
      mirror: {
        mode: 'live',
        url: 'http://127.0.0.1:4173/workbench',
        headless: false,
        paused: false,
        agentControlled: true,
        controlStatus: 'ACTIVE',
        activeLane: 'lane-main',
        lanes: [{ id: 'lane-main', title: 'Pilot 本地工作台', url: 'http://127.0.0.1:4173/workbench', active: true }],
        handoffs: [],
        lastAction: { kind: 'click', label: '核查暗色主题对比度', at: Date.now() },
        evidenceCount: 3,
        evidenceVersion: 1
      },
      browserStatus: {
        enabled: true,
        capable: true,
        available: true,
        agentControlled: true,
        controlStatus: 'ACTIVE',
        activeLane: 'lane-main',
        lanes: [{ id: 'lane-main', title: 'Pilot 本地工作台', url: 'http://127.0.0.1:4173/workbench', active: true }],
        handoffs: [],
        evidenceCount: 3
      }
    });
    await page.locator('#panel-browser').waitFor();
    results.push(await settleAndCapture(page, `07a-inspector-browser-${theme}.png`, `S7a Inspector BrowserPanel (${theme})`));
  }

  // CommandsPanel (Light & Dark)
  const mockCmdTasks = await page.evaluate(() => window.api.commandTasks());
  const mockCmdLog = await page.evaluate(() => window.api.commandLog());
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      commandTasks: mockCmdTasks,
      commandDetail: mockCmdTasks[1],
      commandLog: { text: mockCmdLog.text, offset: 0, trimmed: 0, truncated: false, eof: false },
      commandLogTaskId: mockCmdTasks[1].taskId,
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    }, { sidebarOpen: true, inspectorOpen: true, inspectorTab: 'commands' });
    await page.locator('#inspector-panel-commands').waitFor();
    results.push(await settleAndCapture(page, `07b-inspector-commands-${theme}.png`, `S7b Inspector CommandsPanel (${theme})`));
  }

  // WorkProductsPanel (Dark & Light)
  await page.setViewportSize({ width: 1440, height: 900 });
  await resetBase('dark', {
    thread: {
      rows: states.activeThreadRows.slice(0, 2),
      windowEvents: [],
      cursor: 6,
      replaying: false,
      activityCount: 2,
      history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
    }
  }, { sidebarOpen: true, inspectorOpen: true, inspectorTab: 'products' });
  await page.getByRole('button', { name: /Wave 4 性能与包体交互看板/ }).waitFor();
  await page.getByRole('button', { name: /Wave 4 性能与包体交互看板/ }).click();
  await page.locator('.work-preview iframe.pilot-sandbox-iframe').waitFor({ timeout: 8000 });
  for (const theme of ['dark', 'light']) {
    await page.evaluate((t) => window.store.getState().setTheme(t), theme);
    results.push(await settleAndCapture(page, `07c-inspector-products-${theme}.png`, `S7c Inspector WorkProductsPanel (${theme})`));
  }

  // =========================================================================
  // SCENARIO 8: Global Cmd+K Command Palette + Modal Dialog (Light & Dark)
  // =========================================================================
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    }, { paletteOpen: true });
    await page.locator('#palette, .pilot-command-palette').first().waitFor();
    results.push(await settleAndCapture(page, `08a-command-palette-${theme}.png`, `S8a Command Palette Cmd+K (${theme})`));
  }

  // Workspace Dialog Modal (Light & Dark)
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    });
    await page.locator('#workspace-name').click();
    await page.getByRole('dialog', { name: '工作区', exact: true }).waitFor();
    results.push(await settleAndCapture(page, `08b-modal-workspace-${theme}.png`, `S8b Workspace Modal Dialog (${theme})`));
    await page.keyboard.press('Escape');
  }

  // =========================================================================
  // SCENARIO 9: Settings Workbench (Appearance / Model / MCP / Diagnostics) (Light & Dark)
  // =========================================================================
  const settingsViews = [
    ['appearance', 'light', '09a-settings-appearance-light.png', 'S9a Settings Appearance (light)'],
    ['model', 'dark', '09b-settings-model-dark.png', 'S9b Settings Model (dark)'],
    ['mcp', 'light', '09c-settings-mcp-light.png', 'S9c Settings MCP (light)'],
    ['diagnostics', 'dark', '09d-settings-diagnostics-dark.png', 'S9d Settings Diagnostics (dark)']
  ];
  for (const [section, theme, file, label] of settingsViews) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await resetBase(theme, {}, { settingsOpen: true, settingsSection: section });
    await page.locator('#settings-page').waitFor();
    await page.waitForTimeout(260);
    results.push(await settleAndCapture(page, file, label));
  }

  // =========================================================================
  // SCENARIO 10A: Compact Split 1024x768 & Mobile Narrow 390x844 (Light & Dark)
  // =========================================================================
  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 1024, height: 768 });
    await resetBase(theme, {
      changeReport,
      thread: {
        rows: states.activeThreadRows.slice(0, 2),
        windowEvents: [],
        cursor: 6,
        replaying: false,
        activityCount: 2,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      }
    }, { sidebarOpen: false, inspectorOpen: true, inspectorTab: 'changes', changeView: null });
    results.push(await settleAndCapture(page, `10a-compact-1024-${theme}.png`, `S10a Compact Split 1024x768 (${theme})`));
  }

  for (const theme of ['light', 'dark']) {
    await page.setViewportSize({ width: 390, height: 844 });
    await resetBase(theme, {
      thread: {
        rows: states.activeThreadRows,
        windowEvents: [],
        cursor: 10,
        replaying: false,
        activityCount: 4,
        history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
      },
      pendingQuestions: {
        'q-mobile': {
          callId: 'q-mobile',
          question: '窄屏移动端下优先如何展示检查器？',
          options: ['全屏抽屉覆盖显示 (Recommended)', '折叠到顶部菜单'],
          requestedAt: Date.now()
        }
      }
    }, { sidebarOpen: false, inspectorOpen: false });
    results.push(await settleAndCapture(page, `10b-mobile-390-${theme}.png`, `S10b Mobile Narrow 390x844 (${theme})`));
  }

  // =========================================================================
  // 60fps High-Frequency Streaming Delta Benchmark (120 chunks @ ~16ms)
  // =========================================================================
  await page.setViewportSize({ width: 1440, height: 900 });
  await resetBase('dark', {
    running: true,
    runId: 'run-fps',
    runStartedAt: Date.now(),
    lastEventAt: Date.now(),
    thread: {
      rows: [
        { type: 'user', key: 'u-fps', sequence: 1, text: '测试高频流式输出帧率稳定性', attachments: [], imagePositions: [] },
        {
          type: 'turn',
          key: 't-fps',
          runIds: ['run-fps'],
          tools: [],
          toolIndex: {},
          thinking: null,
          blocks: [
            { blockId: 'run-fps:0', runId: 'run-fps', ordinal: 0, kind: 'text', phase: 'final', revision: 1, settled: false, text: '开始流式输出…\n\n' }
          ],
          reply: { text: '开始流式输出…\n\n', live: true },
          stats: { runId: 'run-fps', startedAt: Date.now(), finishedAt: null, modelRequests: 1, inputTokens: 8200, outputTokens: 20, contextTokens: 8220, contextLimit: 200000, exact: true },
          agents: {}
        }
      ],
      windowEvents: [],
      cursor: 2,
      replaying: false,
      activityCount: 1,
      history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
    }
  });
  await page.waitForTimeout(200);
  streamingBench = await page.evaluate(async () => {
    const chunks = Array.from({ length: 120 }, (_, i) =>
      i % 20 === 0
        ? `\n### 第 ${Math.floor(i / 20) + 1} 节流式性能采样\n- 检查帧间隔与布局抖动（批次 #${i}）\n`
        : `增量 token_${i} 保持纯中性表面阶梯与零重排，`
    );
    const frameDeltas = [];
    let running = true;
    let lastTs = performance.now();
    function tick(ts) {
      frameDeltas.push(ts - lastTs);
      lastTs = ts;
      if (running) requestAnimationFrame(tick);
    }
    requestAnimationFrame(tick);

    let acc = '开始流式输出…\n\n';
    for (let i = 0; i < chunks.length; i++) {
      acc += chunks[i];
      window.store.setState((draft) => {
        const turn = draft.thread.rows[1];
        if (turn && turn.type === 'turn') {
          turn.blocks[0].text = acc;
          turn.blocks[0].revision = i + 2;
          turn.reply.text = acc;
        }
      });
      await new Promise((r) => setTimeout(r, 16));
    }
    await new Promise((r) => setTimeout(r, 120));
    running = false;
    const sorted = [...frameDeltas].sort((a, b) => a - b);
    const pct = (p) => sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * p))] || 0;
    return {
      totalChunks: chunks.length,
      framesMeasured: frameDeltas.length,
      p50Ms: Number(pct(0.5).toFixed(2)),
      p95Ms: Number(pct(0.95).toFixed(2)),
      p99Ms: Number(pct(0.99).toFixed(2)),
      maxMs: Number((sorted.at(-1) || 0).toFixed(2)),
      over16_7ms: frameDeltas.filter((d) => d > 16.7).length,
      over33_3ms: frameDeltas.filter((d) => d > 33.3).length
    };
  });

  await context.close();
  await browser.close();
  browser = null;

  // =========================================================================
  // SCENARIO 10B: Real Electron Desktop Window (Dark & Light)
  // =========================================================================
  const candidateElectronBins = [
    electronBinary(),
    electronBinary(resolve(repoRoot, 'pilot-desktop')),
    ...(process.platform === 'darwin'
      ? ['/Users/smt/Desktop/pilot/pilot-desktop/node_modules/electron/dist/Electron.app/Contents/MacOS/Electron']
      : [])
  ];
  const resolvedElectron = candidateElectronBins.find((p) => p && existsSync(p));
  if (resolvedElectron) {
    try {
      const mainCjs = join(buildTmp, 'electron-main.cjs');
      await writeFile(mainCjs, `
        const { app, BrowserWindow } = require('electron');
        app.whenReady().then(() => {
          const win = new BrowserWindow({
            width: 1440,
            height: 900,
            show: false,
            titleBarStyle: process.platform === 'darwin' ? 'hiddenInset' : 'default',
            webPreferences: { contextIsolation: true, nodeIntegration: false }
          });
          win.loadURL(${JSON.stringify(url)});
        });
      `, 'utf8');
      const env = { ...process.env };
      delete env.ELECTRON_RUN_AS_NODE;
      electronApp = await _electron.launch({ executablePath: resolvedElectron, args: [mainCjs], env });
      const winPage = await electronApp.firstWindow();
      winPage.setDefaultTimeout(12000);
      winPage.on('console', (msg) => { if (msg.type() === 'error') consoleErrors.push(`[electron] ${msg.text()}`); });
      winPage.on('pageerror', (err) => pageErrors.push(`[electron] ${err.message}`));
      await winPage.route('**/api/**', (route) => {
        const reqUrl = route.request().url();
        const accept = route.request().headers()['accept'] || '';
        if (accept.includes('text/event-stream') || /\/(events|stream|mirror)(\?|$)/.test(reqUrl)) {
          return route.fulfill({ status: 200, contentType: 'text/event-stream', body: ': ok\n\n' });
        }
        return route.fulfill({ json: {} });
      });
      await winPage.setViewportSize({ width: 1440, height: 900 });
      await winPage.waitForFunction(() => Boolean(window.store?.getState?.().ready));

      const desktopPlatform = process.platform === 'darwin' ? 'darwin' : process.platform === 'win32' ? 'win32' : 'standard';
      for (const theme of ['dark', 'light']) {
        await winPage.evaluate(({ theme, rows, report, desktopPlatform }) => {
          document.documentElement.dataset.desktopChrome = desktopPlatform;
          const s = window.store.getState();
          s.setTheme(theme);
          s.setUi({ themeMode: theme, accent: 'sky', sidebarOpen: true, inspectorOpen: true, inspectorTab: 'changes', changeView: null });
          window.store.setState({
            running: true,
            runId: 'run-2',
            runStartedAt: Date.now() - 4500,
            lastEventAt: Date.now(),
            changeReport: report,
            thread: {
              rows,
              windowEvents: [],
              cursor: 10,
              replaying: false,
              activityCount: 4,
              history: { hasMore: false, hasNewer: false, loading: false, forwardError: false, error: false, pageSize: 40, loadId: 1 }
            }
          });
        }, { theme, rows: states.activeThreadRows, report: changeReport, desktopPlatform });
        results.push(await settleAndCapture(winPage, `10c-electron-desktop-${theme}.png`, `S10c Real Electron Desktop (${theme})`));
      }
      electronStatus = `PASS (${resolvedElectron})`;
    } catch (err) {
      electronStatus = `FAILED (${err instanceof Error ? err.message : String(err)})`;
    } finally {
      await electronApp?.close();
      electronApp = null;
    }
  } else {
    electronStatus = 'SKIPPED (Electron binary not found)';
  }

  const summary = {
    generatedAt: new Date().toISOString(),
    outputDirectory: outDir,
    totalScreenshots: results.length,
    electronStatus,
    consoleErrorCount: consoleErrors.length,
    consoleErrors,
    pageErrorCount: pageErrors.length,
    pageErrors,
    streamingBench,
    totals: {
      docOverflows: results.filter((r) => r.docOverflowX > 0).length,
      containerOverflows: results.reduce((s, r) => s + r.containerOverflows.length, 0),
      overlaps: results.reduce((s, r) => s + r.overlapCount, 0),
      truncations: results.reduce((s, r) => s + r.truncationCount, 0),
      contrastFailures: results.reduce((s, r) => s + r.contrastFailureCount, 0)
    },
    scenes: results
  };

  await writeFile(join(outDir, 'audit-report.json'), JSON.stringify(summary, null, 2), 'utf8');

  console.log(`\n=== Pilot Wave 4 Visual Director Audit Complete ===`);
  console.log(`Screenshots saved: ${results.length} -> ${outDir}`);
  console.log(`Electron: ${electronStatus}`);
  console.log(`Console errors: ${consoleErrors.length} | Page errors: ${pageErrors.length}`);
  console.log(`60fps streaming bench:`, streamingBench);
  console.log(`Geometry totals:`, summary.totals);
  console.log('');
  for (const r of results) {
    const flags = [
      r.docOverflowX > 0 ? `overflowX=${r.docOverflowX}` : null,
      r.containerOverflows.length ? `cOverflow=${r.containerOverflows.length}` : null,
      r.overlapCount ? `overlaps=${r.overlapCount}` : null,
      r.truncationCount ? `trunc=${r.truncationCount}` : null,
      r.contrastFailureCount ? `contrastFail=${r.contrastFailureCount}` : null
    ].filter(Boolean);
    console.log(`  [${flags.length ? 'WARN' : 'OK  '}] ${r.filename.padEnd(42)} ${r.viewport.padEnd(10)} ${flags.join(' | ') || 'clean'}`);
  }
} finally {
  await browser?.close();
  await electronApp?.close();
  if (server?.httpServer) await new Promise((resolveDone) => server.httpServer.close(resolveDone));
  await rm(buildTmp, { recursive: true, force: true });
}
