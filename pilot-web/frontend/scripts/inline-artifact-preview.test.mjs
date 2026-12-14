import { readCssBundle } from './css-test-utils.mjs';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import assert from 'node:assert/strict';
import { register } from 'node:module';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

if (typeof globalThis.window === 'undefined') {
  const storage = new Map();
  const mockStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k),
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
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const {
  collectTurnArtifacts,
  formatArtifactBytes,
  InlineArtifactCard,
  isRichDeliverablePath,
  parsePublishArtifactTool,
  resolveArtifactKindLabel
} = await import('../src/components/thread/InlineArtifactCard.js');
const {
  collectPreviewCandidates,
  filterPreviewSwitcherItems,
  formatCandidateLocation,
  formatCandidateSubtitle,
  isWorkspacePreviewNoise,
  pickAutoPreviewTarget
} = await import('../src/components/inspector/preview-candidates.js');
const { PreviewPanel } = await import('../src/components/inspector/PreviewPanel.js');
const {
  detectSandboxSourceIssue,
  resolveSandboxDownloadMeta,
  SandboxFrame
} = await import('../src/components/SandboxFrame.js');

test('parsePublishArtifactTool 兼容 2A 完整字段、120 字截断 JSON 与旧版返回值', () => {
  // 1. 2A 新增完整字段 + 验证通过
  const full = parsePublishArtifactTool({
    callId: 'c1',
    name: 'publish_artifact',
    args: '{}',
    status: 'ok',
    meta: '',
    body: JSON.stringify({
      id: 'art_1',
      path: 'reports/q4-dashboard.html',
      filename: 'q4-dashboard.html',
      mediaType: 'text/html',
      bytes: 43827,
      status: 'saved',
      title: 'Q4 营收分析看板',
      summary: '核心指标交互式分析报告',
      verification: { status: 'verified' }
    })
  });
  assert.ok(full);
  assert.equal(full.title, 'Q4 营收分析看板');
  assert.equal(full.path, 'reports/q4-dashboard.html');
  assert.equal(full.kindLabel, 'HTML');
  assert.equal(full.bytes, 43827);
  assert.equal(formatArtifactBytes(full.bytes), '43 KB');
  assert.equal(full.statusLabel, '已验证');

  // 2. 模拟 ToolExecutor 120 字符截断 + tool.args 兜底 + products 列表补齐
  const truncatedBody = '{"id":"art_2","path":"charts/trend.svg","filename":"trend.svg","mediaType":"image/svg+xml","bytes":12800,"status":"saved","title":"趋势';
  const truncated = parsePublishArtifactTool(
    {
      callId: 'c2',
      name: 'publish_artifact',
      args: '{"title":"月度趋势图","path":"charts/trend.svg"}',
      status: 'ok',
      meta: '',
      body: truncatedBody
    },
    [
      {
        id: 'art_2',
        sessionId: 's1',
        runId: 'r1',
        title: '月度趋势图',
        summary: '',
        filename: 'trend.svg',
        sourcePath: 'charts/trend.svg',
        mediaType: 'image/svg+xml',
        bytes: 12800,
        sha256: 'abc',
        sources: [],
        createdAt: '2026-12-08T10:00:00Z',
        verification: { status: 'verified', reason: '', code: '', candidateHash: '', evidenceId: '', recordedAt: '' }
      }
    ]
  );
  assert.ok(truncated);
  assert.equal(truncated.path, 'charts/trend.svg');
  assert.equal(truncated.title, '月度趋势图');
  assert.equal(truncated.kindLabel, 'SVG');
  assert.equal(truncated.bytes, 12800);
  assert.equal(truncated.statusLabel, '已验证');

  // 3. 失败工具不产出交付卡片
  const failed = parsePublishArtifactTool({
    callId: 'c3',
    name: 'publish_artifact',
    args: '{"path":"broken.html"}',
    status: 'failed',
    meta: '',
    body: '{"error":"boom"}'
  });
  assert.equal(failed, null);
});

test('collectTurnArtifacts 对双源成果与富文件进行归一化去重并过滤非交付及已删除文件', () => {
  assert.equal(isRichDeliverablePath('dist/report.html'), true);
  assert.equal(isRichDeliverablePath('charts\\diagram.svg'), true);
  assert.equal(isRichDeliverablePath('docs/brief.docx'), true);
  assert.equal(isRichDeliverablePath('sheets/data.xlsx'), true);
  assert.equal(isRichDeliverablePath('slides/deck.pptx'), true);
  assert.equal(isRichDeliverablePath('docs/manual.pdf'), true);
  assert.equal(isRichDeliverablePath('src/index.ts'), false);
  assert.equal(isRichDeliverablePath('README.md'), false);

  const artifacts = collectTurnArtifacts({
    tools: [
      {
        callId: 'c1',
        name: 'write_file',
        args: '{"path":"./reports\\\\dashboard.html"}',
        status: 'ok',
        meta: '',
        body: '',
        agentId: null
      },
      {
        callId: 'c2',
        name: 'publish_artifact',
        args: '{"path":"reports/dashboard.html"}',
        status: 'ok',
        meta: '',
        body: JSON.stringify({
          id: 'p1',
          path: 'reports/dashboard.html',
          filename: 'dashboard.html',
          mediaType: 'text/html',
          bytes: 8192,
          status: 'saved',
          title: '实时看板'
        }),
        agentId: null
      }
    ],
    changedFiles: [
      { path: 'reports/dashboard.html', status: 'M' },
      { path: 'exports/summary.pdf', status: 'A' },
      { path: 'old/obsolete.html', status: 'D' },
      { path: 'src/app.tsx', status: 'M' }
    ]
  });

  assert.equal(artifacts.length, 2, '同一路径的 write_file、publish_artifact 与 changedFiles 必须去重合并');
  assert.equal(artifacts[0].title, '实时看板');
  assert.equal(artifacts[0].bytes, 8192);
  assert.equal(artifacts[0].kindLabel, 'HTML');
  assert.equal(artifacts[1].path, 'exports/summary.pdf');
  assert.equal(artifacts[1].kindLabel, 'PDF');
  assert.equal(artifacts[1].statusLabel, '新生成');
});

test('preview-candidates 遵守智能打开优先级、Windows 路径规范化与根目录零点号约束', () => {
  assert.deepEqual(formatCandidateLocation('README.md'), { dir: '', name: 'README.md', locationLabel: '根目录' });
  assert.deepEqual(formatCandidateLocation('./package.json'), { dir: '', name: 'package.json', locationLabel: '根目录' });
  assert.deepEqual(formatCandidateLocation('reports\\q4\\board.html'), { dir: 'reports/q4', name: 'board.html', locationLabel: 'reports/q4' });

  const rootSubtitle = formatCandidateSubtitle({ path: 'README.md', fallbackTag: '最近读取' });
  assert.equal(rootSubtitle, '根目录 · 最近读取');
  assert.equal(rootSubtitle.includes('. ·'), false, '根目录严禁出现孤立 . ·');

  // 仅工作区近期读取文件时，不应自动打开
  const onlyRecent = collectPreviewCandidates({
    turnRows: [
      {
        type: 'turn',
        key: 't1',
        start: 0,
        end: 1,
        runIds: ['r1'],
        tools: [
          {
            callId: 'r1',
            name: 'read_file',
            args: '{"path":"README.md"}',
            status: 'ok',
            meta: '',
            body: '',
            agentId: null
          }
        ],
        toolIndex: {},
        thinking: null,
        reply: { text: 'ok', live: false },
        stats: null,
        agents: {}
      }
    ],
    changedFiles: [{ path: 'deleted.html', status: 'D' }]
  });
  assert.equal(pickAutoPreviewTarget(onlyRecent), null, '仅有 read_file 和已删除文件时不触发自动打开');
  assert.equal(onlyRecent[0].subtitle, '根目录 · 最近读取');

  // 有 product、deliverable、changedFiles 时按 priority: product -> deliverable -> changed
  const withProduct = collectPreviewCandidates({
    products: [
      {
        id: 'p1',
        sessionId: 's1',
        runId: 'r1',
        title: '产物一',
        summary: '',
        filename: 'final.html',
        sourcePath: 'dist/final.html',
        mediaType: 'text/html',
        bytes: 4096,
        sha256: 'x',
        sources: [],
        createdAt: '2026-12-08T01:00:00Z',
        verification: { status: 'verified', reason: '', code: '', candidateHash: '', evidenceId: '', recordedAt: '' }
      }
    ],
    changedFiles: [{ path: 'src/main.ts', status: 'M' }]
  });
  assert.equal(pickAutoPreviewTarget(withProduct), 'dist/final.html');

  const withoutProduct = collectPreviewCandidates({
    changedFiles: [
      { path: 'src/helper.ts', status: 'M' },
      { path: 'charts/out.svg', status: 'A' }
    ]
  });
  assert.equal(pickAutoPreviewTarget(withoutProduct), 'charts/out.svg', '本轮交付优先级高于普通代码改动');

  const searched = filterPreviewSwitcherItems({
    candidates: withoutProduct,
    workspaceFiles: ['README.md', 'docs/guide.md', 'charts/out.svg'],
    query: 'guide'
  });
  assert.equal(searched[0]?.path, 'docs/guide.md');
});

test('InlineArtifactCard 与 PreviewPanel SSR 渲染符合双行防折行、无裸 button 与空态契约', () => {
  const htmlMarkup = renderToStaticMarkup(
    React.createElement(InlineArtifactCard, {
      item: {
        key: 'k1',
        title: '季度经营看板',
        path: 'reports/q4-board.html',
        filename: 'q4-board.html',
        mediaType: 'text/html',
        bytes: 43827,
        kindLabel: 'HTML',
        statusLabel: '已保存',
        statusTone: 'ok',
        source: 'publish'
      }
    })
  );
  assert.match(htmlMarkup, /class="artifact-card"/);
  assert.match(htmlMarkup, /artifact-title-row/);
  assert.match(htmlMarkup, /artifact-meta-fixed">· HTML · 43 KB</);
  assert.match(htmlMarkup, />展开画布</);
  assert.match(htmlMarkup, />预览</);
  assert.match(htmlMarkup, />全屏</);

  const runningHtmlMarkup = renderToStaticMarkup(
    React.createElement(InlineArtifactCard, {
      item: {
        key: 'k1-running',
        title: '生成中的看板',
        path: 'reports/wip.html',
        filename: 'wip.html',
        mediaType: 'text/html',
        kindLabel: 'HTML',
        statusLabel: '生成中',
        statusTone: 'warn',
        source: 'publish',
        running: true
      }
    })
  );
  assert.doesNotMatch(runningHtmlMarkup, />展开画布</, '生成中的画布在落盘完成前不展示内联展开按钮');

  const pdfMarkup = renderToStaticMarkup(
    React.createElement(InlineArtifactCard, {
      item: {
        key: 'k2',
        title: '汇报胶片',
        path: 'slides/deck.pdf',
        filename: 'deck.pdf',
        bytes: 10240,
        kindLabel: 'PDF',
        statusLabel: '新生成',
        statusTone: 'ok',
        source: 'changed'
      }
    })
  );
  assert.doesNotMatch(pdfMarkup, />全屏</, 'PDF 交付卡不展示全屏交互按钮');
  assert.doesNotMatch(pdfMarkup, />展开画布</, 'PDF 交付卡不展示内联画布展开按钮');

  // PreviewPanel 初始 SSR 渲染验证：默认空态与面包屑切换器（无顶栏常驻裸路径输入框）
  const emptyMarkup = renderToStaticMarkup(React.createElement(PreviewPanel));
  assert.match(emptyMarkup, /preview-switcher-btn/);
  assert.match(emptyMarkup, /preview-empty-wrap/);
  assert.equal(emptyMarkup.includes('. ·'), false);
  assert.doesNotMatch(emptyMarkup, /<input[^>]+id="preview-path"/, '顶栏默认态不渲染裸文件路径输入框');
});

test('SandboxFrame 工具条去重、HTML/SVG 跨平台下载识别、主题映射与语法错误条', () => {
  const winSvg = resolveSandboxDownloadMeta({
    title: '架构图',
    fileName: 'diagrams\\arch.svg',
    centerSvg: true,
    source: '<svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="4" /></svg>'
  });
  assert.equal(winSvg.fileName, 'arch.svg');
  assert.equal(winSvg.mimeType, 'image/svg+xml;charset=utf-8');
  assert.equal(winSvg.label, '下载 .svg');
  assert.equal(winSvg.isSvg, true);

  const untitledSvg = resolveSandboxDownloadMeta({
    title: '拓扑图',
    centerSvg: true,
    source: '<svg viewBox="0 0 10 10"></svg>'
  });
  assert.equal(untitledSvg.fileName, '拓扑图.svg');
  assert.equal(untitledSvg.label, '下载 .svg');

  const htmlMeta = resolveSandboxDownloadMeta({
    title: '交互看板',
    fileName: 'reports/board.html',
    source: '<!doctype html><html><body><div>ok</div></body></html>'
  });
  assert.equal(htmlMeta.fileName, 'board.html');
  assert.equal(htmlMeta.mimeType, 'text/html;charset=utf-8');
  assert.equal(htmlMeta.label, '下载 .html');

  assert.ok(detectSandboxSourceIssue('   ').includes('画布源码为空'));
  assert.ok(detectSandboxSourceIssue('<svg viewBox="0 0 100 100"><rect width="10"', true).includes('未闭合'));
  assert.equal(detectSandboxSourceIssue('<svg viewBox="0 0 100 100"><rect width="10" height="10" /></svg>', true), '');
  assert.equal(detectSandboxSourceIssue('<!doctype html><html><body><div>ok</div></body></html>', false), '');

  const fullMarkup = renderToStaticMarkup(
    React.createElement(SandboxFrame, {
      source: '<!doctype html><html><body><p>hi</p></body></html>',
      title: '数据面板',
      fileName: 'reports/board.html',
      mode: 'inline',
      onOpenInPanel: () => {},
      onFullscreen: () => {}
    })
  );
  assert.match(fullMarkup, /data-theme="(?:light|dark)"/, 'SandboxFrame 根容器应显式标记解析后的主题');
  assert.match(fullMarkup, />查看源码</);
  assert.match(fullMarkup, />右侧打开</);
  assert.match(fullMarkup, />全屏</);
  assert.match(fullMarkup, />复制源码</);
  assert.match(fullMarkup, />下载 \.html</);
  assert.doesNotMatch(fullMarkup, /pilot-sandbox-alert/);

  const embeddedSvgMarkup = renderToStaticMarkup(
    React.createElement(SandboxFrame, {
      source: '<svg viewBox="0 0 10 10"><rect width="5"',
      title: '残缺 SVG',
      centerSvg: true,
      hideTitle: true
    })
  );
  assert.match(embeddedSvgMarkup, /pilot-sandbox-title" aria-hidden="true"><\/span>/, 'hideTitle 时不重复展示标题文字');
  assert.doesNotMatch(embeddedSvgMarkup, />右侧打开</, '未传入 onOpenInPanel 时不渲染重复入口');
  assert.doesNotMatch(embeddedSvgMarkup, />全屏</, '未传入 onFullscreen 时不渲染重复全屏按钮');
  assert.match(embeddedSvgMarkup, />下载 \.svg</);
  assert.match(embeddedSvgMarkup, /class="pilot-sandbox-alert" role="alert"/);
  assert.match(embeddedSvgMarkup, />切源码排查</);
});

test('视频走查回归：预览扩展名只解析文件名且过滤运行时噪声，草稿态可读取工作区预览与整洁分栏 diff', async () => {
  // 1. resolveArtifactKindLabel 只看 basename，不被目录版本号或隐藏文件污染成 4/BIN/NO / PILOT-MA
  assert.equal(resolveArtifactKindLabel('.pilot-eval/tools/node-v22.23.4/bin/node', ''), 'FILE');
  assert.equal(resolveArtifactKindLabel('.pilot-maintenance/state.lock', ''), 'LOCK');
  assert.equal(resolveArtifactKindLabel('.pilot-verified', '.pilot-verified'), 'FILE');
  assert.equal(resolveArtifactKindLabel('docs/README.md', ''), 'MD');
  assert.equal(resolveArtifactKindLabel('pilot-web/frontend/src/App.tsx', ''), 'TSX');

  // 2. isWorkspacePreviewNoise 与 fallback 候选列表剔除内部运行目录/锁文件并把说明与配置排前
  assert.equal(isWorkspacePreviewNoise('.pilot-eval/tools/node-v22.23.4/bin/node'), true);
  assert.equal(isWorkspacePreviewNoise('.pilot-maintenance/run.lock'), true);
  assert.equal(isWorkspacePreviewNoise('.pilot-tmp/make-replay.mjs'), true);
  assert.equal(isWorkspacePreviewNoise('.pilot/browser/browser-logs/ses_123.log'), true);
  assert.equal(isWorkspacePreviewNoise('target/app.jar'), true);
  assert.equal(isWorkspacePreviewNoise('.gitignore'), true);
  assert.equal(isWorkspacePreviewNoise('AGENTS.md'), false);
  assert.equal(isWorkspacePreviewNoise('pom.xml'), false);

  const fallback = collectPreviewCandidates({
    turnRows: [
      {
        type: 'turn',
        key: 't-noise',
        start: 0,
        end: 1,
        runIds: ['r-noise'],
        tools: [
          { callId: 'c1', name: 'read_file', args: '{"path":".pilot/browser/browser-logs/ses_1.log"}', status: 'ok', meta: '', body: '', agentId: null },
          { callId: 'c2', name: 'write_file', args: '{"path":".pilot-tmp/make-replay.mjs"}', status: 'ok', meta: '', body: '', agentId: null }
        ],
        toolIndex: {},
        thinking: null,
        reply: { text: 'ok', live: false },
        stats: null,
        agents: {}
      }
    ],
    workspaceFiles: [
      '.pilot-eval/tools/node-v22.23.4/bin/node',
      '.pilot-maintenance/state.lock',
      'pilot-web/frontend/src/App.tsx',
      'pom.xml',
      'README.md',
      'AGENTS.md'
    ]
  });
  assert.equal(fallback.some((item) => item.path.startsWith('.pilot')), false);
  assert.deepEqual(fallback.slice(0, 3).map((item) => item.path), ['AGENTS.md', 'README.md', 'pom.xml']);
  assert.equal(fallback[0].subtitle, '根目录 · 工作区文件');
  assert.equal(fallback.some((item) => item.badge.includes('/')), false);

  // 3. 草稿态工作区回退、失败清理路径、分栏 diff 不拆断标识符、会话看板在线文案与浏览器工作台回归
  const rootDir = resolve(dirname(fileURLToPath(import.meta.url)), '..');
  const previewSrc = readFileSync(resolve(rootDir, 'src/components/inspector/PreviewPanel.tsx'), 'utf8');
  const panelsSrc = readFileSync(resolve(rootDir, 'src/store/panels.ts'), 'utf8');
  const inspectorCss = readCssBundle(resolve(rootDir, 'src/components/inspector/inspector.css'));
  const webBrowserSrc = readFileSync(resolve(rootDir, 'src/components/inspector/browser/WebBrowserPanel.tsx'), 'utf8');
  const browserSharedSrc = readFileSync(resolve(rootDir, 'src/components/inspector/browser/shared.tsx'), 'utf8');
  const { connectionLabel } = await import('../src/lib/coordination/board.js');
  const { formatBrowserDiagnosticsPrompt } = await import('../src/components/inspector/browser/shared.js');

  assert.match(previewSrc, /s\.workspace\s*\|\|\s*s\.draftSession\?\.workspace\s*\|\|\s*''/);
  assert.match(previewSrc, /loadWorkspaceIndex\(\)/);
  assert.match(panelsSrc, /activeWorkspace\s*\|\|\s*draftSession\?\.workspace\s*\|\|\s*''/);
  assert.match(panelsSrc, /draft\.ui\.previewPath\s*=\s*'';/);
  assert.match(inspectorCss, /\.diff-split-cell\s+code\.diff-code\s*\{[\s\S]*?white-space:\s*pre;[\s\S]*?overflow-wrap:\s*normal;/);
  assert.equal(connectionLabel('live', 12, 0), '实时同步');
  const diagPrompt = formatBrowserDiagnosticsPrompt({
    networkLog: false,
    text: '控制台记录 1 条（显示最近 1 条）。完整日志: /tmp/local.log\n[error] boom',
    pageUrl: 'http://127.0.0.1:5173/'
  });
  assert.doesNotMatch(diagPrompt, /完整日志:/);
  assert.match(diagPrompt, /\[error\] boom/);
  assert.match(browserSharedSrc, /!focused\s*&&\s*!value\s*&&\s*<kbd className="browser-address-kbd"/);
  assert.match(webBrowserSrc, /(?:frameSrc|hasFrame)\s*&&\s*mirror\.url\s*!==\s*'about:blank'/);
  assert.match(webBrowserSrc, /emulatedOffline\s*\?\s*'✓ 关闭离线模式'\s*:\s*'开启离线模式'/);
});
