import test from 'node:test';
import assert from 'node:assert/strict';
import { readCssBundle } from './css-test-utils.mjs';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';

// Minimal SSR browser globals for store/api imports in Node test runner
if (typeof globalThis.window === 'undefined') {
  const storage = new Map();
  const mockStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k),
    clear: () => storage.clear(),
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
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} }),
  };
  globalThis.requestAnimationFrame ??= () => 1;
  globalThis.cancelAnimationFrame ??= () => {};
}

const {
  ThinkingBlock,
  ToolGroup,
  AgentGroup,
  LiveActivityStrip,
  LiveCommandTail,
  ProcessKindIcon,
  ProcessScrollViewport,
} = await import('../src/components/thread/ProcessDetails.tsx');
const { ResultCard } = await import('../src/components/thread/OutcomeCards.tsx');
const { AssistantTurnBlocks } = await import('../src/components/thread/AssistantBlocks.tsx');
const { hasExplicitTaskContract } = await import('../src/components/modals/TaskContract.tsx');
const { PlanStepAnnotationEditor } = await import('../src/components/thread/PlanReview.tsx');
const { ThreadLoadingSkeleton, ThreadBottomButton, RetryRow } = await import('../src/components/thread/ThreadChrome.tsx');
const { ThreadEmptyState } = await import('../src/components/thread/ThreadEmptyState.tsx');
const { useStore } = await import('../src/store.js');

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const componentsDir = resolve(root, 'src/components');
const threadDir = resolve(componentsDir, 'thread');

const SQUAD_C_CSS_FILES = [
  'thread/thread-layout.css',
  'thread/process-narrative.css',
  'thread/markdown-prose.css',
  'thread/outcome-plan.css',
  'thread-navigator.css',
  'verification-strip.css',
  'request-usage.css',
];

const SQUAD_C_TSX_FILES = [
  'Thread.tsx',
  'ThreadNavigator.tsx',
  'MarkdownBody.tsx',
  'VerificationStrip.tsx',
  ...readdirSync(threadDir)
    .filter((f) => /\.(ts|tsx)$/.test(f))
    .sort()
    .map((f) => `thread/${f}`),
];

function stripCssComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

test('Zero raw <button> elements remain across Squad C TSX territory', () => {
  const violations = [];
  for (const rel of SQUAD_C_TSX_FILES) {
    const src = readFileSync(resolve(componentsDir, rel), 'utf8');
    const matches = [...src.matchAll(/<button\b/g)];
    if (matches.length > 0) violations.push(`${rel}: ${matches.length}`);
  }
  assert.deepEqual(violations, [], `Found raw <button> elements in Squad C TSX: ${violations.join(', ')}`);
});

test('All refactored Squad C stylesheets enforce strict Design System token purity', () => {
  const tokensCss = readFileSync(resolve(root, 'src/styles/tokens.css'), 'utf8');
  const baseCss = readFileSync(resolve(root, 'src/styles/base.css'), 'utf8');
  const primitivesCss = readFileSync(resolve(root, 'src/components/ui/primitives.css'), 'utf8');
  const definedVars = new Set([
    ...[...tokensCss.matchAll(/(--[a-z0-9-]+)\s*:/gi)].map((m) => m[1]),
    ...[...baseCss.matchAll(/(--[a-z0-9-]+)\s*:/gi)].map((m) => m[1]),
    ...[...primitivesCss.matchAll(/(--[a-z0-9-]+)\s*:/gi)].map((m) => m[1]),
  ]);

  const legacyExact = new Set([
    '--bg', '--bg-soft', '--panel', '--panel-2', '--panel-3',
    '--line', '--line-soft', '--line-strong', '--border',
    '--ink', '--ink-2', '--muted', '--dim',
    '--accent', '--accent-soft', '--accent-line',
    '--ok', '--warn', '--err', '--violet',
    '--sans', '--mono', '--r-sm', '--r-md', '--r-lg',
    '--ui-hover', '--ui-selected', '--ui-border-subtle', '--ui-surface-subtle',
  ]);
  const externalSharedVars = new Set(['--conversation-gutter', '--conversation-control', '--reach']);

  for (const rel of SQUAD_C_CSS_FILES) {
    const clean = stripCssComments(readFileSync(resolve(componentsDir, rel), 'utf8'));
    const localDefs = new Set([...clean.matchAll(/(--[a-z0-9-]+)\s*:/gi)].map((m) => m[1]));
    const usedVars = [...clean.matchAll(/var\(\s*(--[a-z0-9-]+)/gi)].map((m) => m[1]);

    const legacy = [...new Set(usedVars.filter((v) => legacyExact.has(v)))];
    assert.deepEqual(legacy, [], `${rel} still uses legacy CSS variables: ${legacy.join(', ')}`);

    const unknown = [...new Set(usedVars.filter((v) => (
      !definedVars.has(v) && !localDefs.has(v) && !externalSharedVars.has(v) && !v.startsWith('--astryx-')
    )))];
    assert.deepEqual(unknown, [], `${rel} references unknown CSS variables: ${unknown.join(', ')}`);

    const hardcodedColors = [...clean.matchAll(/#[0-9a-fA-F]{3,8}\b|\brgba?\s*\(|\bhsla?\s*\(/g)].map((m) => m[0]);
    assert.deepEqual(hardcodedColors, [], `${rel} contains hardcoded colors: ${hardcodedColors.join(', ')}`);

    const backdrops = [...clean.matchAll(/backdrop-filter/gi)];
    assert.equal(backdrops.length, 0, `${rel} must not use backdrop-filter`);

    const sub11FontSize = [...clean.matchAll(/font-size:\s*([0-9]+(?:\.[0-9]+)?)px/g)]
      .filter((m) => parseFloat(m[1]) < 11)
      .map((m) => m[0]);
    const sub11FontShorthand = [...clean.matchAll(/\bfont:\s*[^;{}]*?\b([0-9]+(?:\.[0-9]+)?)px(?:\s*\/|\s+)/g)]
      .filter((m) => parseFloat(m[1]) < 11)
      .map((m) => m[0]);
    assert.deepEqual([...sub11FontSize, ...sub11FontShorthand], [], `${rel} contains sub-11px font sizes`);

    const invalidPseudoInIs = [...clean.matchAll(/:is\([^)]*::/g)];
    assert.equal(invalidPseudoInIs.length, 0, `${rel} must not place pseudo-elements inside :is(...)`);
  }
});

test('CSS cascade specificity, reduced-motion shimmer legibility, and navigator tick contracts hold', () => {
  const markdownCss = readFileSync(resolve(componentsDir, 'thread/markdown-prose.css'), 'utf8');
  const layoutCss = readFileSync(resolve(componentsDir, 'thread/thread-layout.css'), 'utf8');
  const narrativeCss = readFileSync(resolve(componentsDir, 'thread/process-narrative.css'), 'utf8');
  const outcomeCss = readFileSync(resolve(componentsDir, 'thread/outcome-plan.css'), 'utf8');
  const navCss = readFileSync(resolve(componentsDir, 'thread-navigator.css'), 'utf8');

  assert.match(markdownCss, /html\[data-theme\]\s+:is\(\.conversation-thread\s+\.msg-assistant,\s*#panel-preview\s+\.preview-markdown\)\s+\.bubble-md\s*\{/);
  assert.match(markdownCss, /line-height:\s*1\.65/);
  assert.match(markdownCss, /max-width:\s*72ch/);
  assert.match(markdownCss, /html\[data-theme\]\s+\.bubble-md\s+pre\s+code\s+\.tok-kw\b/, 'Syntax tokens must remain scoped to .bubble-md so SideChat keeps highlighting');
  assert.match(markdownCss, /\.file-ref-line\s*\{[^}]*background:\s*transparent/, 'Dark mode .file-ref-line must clear legacy #333 background');
  assert.match(markdownCss, /\.md-code-head\s*\{[^}]*justify-content:\s*flex-start/, '.md-code-head must reset legacy justify-content: space-between');
  const toggleIdx = markdownCss.indexOf('.md-code-toggle {');
  const firstToggleIdx = markdownCss.indexOf('.md-code-toggle:first-of-type');
  assert.ok(toggleIdx > 0 && firstToggleIdx > toggleIdx, '.md-code-toggle:first-of-type must come after base .md-code-toggle margin reset');
  assert.match(markdownCss, /\.md-code-toggle\s*\{[^}]*margin-left:\s*0;[^}]*margin-inline-start:\s*0;/);

  assert.match(layoutCss, /html\[data-theme\]\s+\.conversation-thread\s+\.conversation-reply-head\s+\.who\s*\{/);
  assert.match(layoutCss, /\.thread-bottom-dock\s*\{[^}]*height:\s*var\(--space-10\)/);
  assert.match(layoutCss, /\.message-action\.pilot-icon-btn\s*\{[^}]*padding:\s*0;[^}]*color:\s*var\(--ink-secondary\)/);
  assert.doesNotMatch(layoutCss, /\.conversation-prompt\s*>\s*span\s*\{/, 'Astryx Button span penetration must exclude role="status" VisuallyHidden');

  assert.match(narrativeCss, /\.tool-group-count\s*\{[^}]*margin-left:\s*0;[^}]*padding:\s*0;[^}]*border-radius:\s*0;[^}]*background:\s*transparent;/, '.tool-group-count must clear legacy styles.css pill box');
  assert.match(narrativeCss, /\.agent-head\s+\.agent-name\s*\{[^}]*flex:\s*1 1 auto;[^}]*min-width:\s*0;[^}]*text-overflow:\s*ellipsis;/, '.agent-name must shrink and ellipsis-truncate inside .agent-head');
  assert.match(
    narrativeCss,
    /@media\s*\(prefers-reduced-motion:\s*reduce\)\s*\{[\s\S]*?\.process-live-shimmer\.pilot-shimmer[\s\S]*?color:\s*var\(--ink-secondary\)/,
    'Reduced motion must restore visible ink color on text-clipped .process-live-shimmer',
  );

  assert.match(outcomeCss, /\.turn-card-head\s+\.turn-resolved\.pilot-status-pill\s*\{[^}]*margin:\s*0;/, '.turn-resolved StatusPill must reset legacy 8px top margin');
  assert.match(outcomeCss, /\.ctx-card\.is-divider\s*>\s*\.ctx-head::-webkit-details-marker\s*\{\s*display:\s*none;\s*\}/, '.ctx-head must hide Safari disclosure marker');

  assert.match(navCss, /\.thread-nav-tick-bar\b/);
  assert.doesNotMatch(navCss, /\.thread-nav-tick\s+span\b/, 'Navigator tick CSS must target .thread-nav-tick-bar, not Astryx wrapper spans');
  assert.doesNotMatch(navCss, /\.pilot-btn\s*>\s*span[,{]/, 'Navigator Astryx Button span rules must exclude role="status" VisuallyHidden');
});

test('conversation.css preserves shared & Inspector boundaries while Squad D owns extracted Composer rules', () => {
  const convCss = readFileSync(resolve(componentsDir, 'conversation.css'), 'utf8');
  const composerCss = readCssBundle(resolve(componentsDir, 'composer/composer.css'));
  const lines = convCss.split('\n').length;
  assert.ok(lines <= 460, `conversation.css should stay trimmed below 460 lines after Stage 2.5 sweep, got ${lines}`);

  for (const preserved of [
    ':is(.conversation-thread, .conversation-composer)',
    '.approval-actions',
    '.message-queue',
    '.composer-voice-panel',
    '.changes-reviewed-progress',
    '.change-review-toggle',
  ]) {
    assert.ok(convCss.includes(preserved), `conversation.css must preserve ${preserved} for shared / Inspector / standalone fixtures`);
  }

  for (const ownedByComposer of [
    '.conversation-composer',
    '.composer-plan-banner',
    '.composer-changes-strip',
    '.question-pager',
  ]) {
    assert.ok(composerCss.includes(ownedByComposer), `composer/composer.css must own ${ownedByComposer}`);
  }

  for (const removed of [
    '.tool-group',
    '.think-block',
    '.plan-card',
    '.result-card',
    '.thread-empty',
    '.is-asking',
    '.is-inline',
  ]) {
    assert.equal(convCss.includes(removed), false, `conversation.css should no longer contain extracted/dead selector ${removed}`);
  }
});

test('Architectural decomposition & 60fps memo comparator invariants hold', () => {
  const processBarrel = readFileSync(resolve(threadDir, 'ProcessDetails.tsx'), 'utf8');
  const threadEntry = readFileSync(resolve(componentsDir, 'Thread.tsx'), 'utf8');
  assert.ok(processBarrel.split('\n').length <= 30, 'ProcessDetails.tsx should be a thin barrel');
  assert.ok(threadEntry.split('\n').length <= 200, 'Thread.tsx should be a concise orchestrator');

  assert.equal(typeof ThinkingBlock, 'object');
  assert.equal(typeof ToolGroup, 'object');
  assert.equal(typeof AgentGroup, 'object');
  assert.equal(typeof LiveActivityStrip, 'object');
  assert.equal(typeof LiveCommandTail, 'function');
  assert.equal(typeof ProcessKindIcon, 'function');
  assert.equal(typeof ProcessScrollViewport, 'function');

  // ThinkingBlock memo comparator: 5-field stability check
  assert.equal(ThinkingBlock.$$typeof, Symbol.for('react.memo'));
  assert.equal(typeof ThinkingBlock.compare, 'function');
  const thinking = { text: 'Inspecting files', live: true, action: 'Reading', startedAt: 1000, finishedAt: null };
  assert.equal(ThinkingBlock.compare({ thinking }, { thinking: { ...thinking } }), true);
  assert.equal(ThinkingBlock.compare({ thinking }, { thinking: { ...thinking, text: 'Inspecting more' } }), false);
  assert.equal(ThinkingBlock.compare({ thinking }, { thinking: { ...thinking, live: false } }), false);

  // ToolGroup memo comparator: shallow item-identity bailout for streaming replies
  assert.equal(ToolGroup.$$typeof, Symbol.for('react.memo'));
  assert.equal(typeof ToolGroup.compare, 'function');
  const t1 = { callId: 't1', name: 'read_file', status: 'run', input: '{"path":"src/App.tsx"}', result: '' };
  assert.equal(ToolGroup.compare({ tools: [t1] }, { tools: [t1] }), true);
  assert.equal(ToolGroup.compare({ tools: [t1] }, { tools: [{ ...t1, status: 'ok' }] }), false);
});

test('SSR DOM contracts: ThinkingBlock, ToolGroup lazy-mount & shimmer, LiveActivityStrip, PlanReview, OutcomeCards, ThreadChrome', () => {
  // ThinkingBlock live shimmer + 2-line preview, collapsed body lazy-mounted
    const thinkingLiveHtml = renderToStaticMarkup(
      React.createElement(ThinkingBlock, {
        thinking: {
          text: 'Checking cascade specificity across stylesheets.\nVerifying reduced-motion legibility.',
          live: true,
          action: 'Auditing CSS',
          startedAt: Date.now() - 2000,
          finishedAt: null,
        },
      }),
    );
    assert.match(thinkingLiveHtml, /class="[^"]*think-block is-live"/);
    assert.match(thinkingLiveHtml, /pilot-shimmer process-live-shimmer/);
    assert.match(thinkingLiveHtml, /think-live-snippet/);
    assert.doesNotMatch(thinkingLiveHtml, /class="[^"]*think-body/, 'Collapsed ThinkingBlock must not mount body DOM');

    // ThinkingBlock settled should NOT shimmer
    const thinkingDoneHtml = renderToStaticMarkup(
      React.createElement(ThinkingBlock, {
        thinking: { text: 'Done reasoning.', live: false, startedAt: 1000, finishedAt: 2000 },
      }),
    );
    assert.doesNotMatch(thinkingDoneHtml, /pilot-shimmer/);

    // ToolGroup collapsed lazy-mounts zero .tool-row nodes and uses ActionButton for attention filter
    const sampleTools = [
      { callId: 't-read', name: 'read_file', status: 'ok', args: '{"path":"src/components/Thread.tsx"}', result: 'ok', latencyMs: 42 },
      { callId: 't-run', name: 'run_command', status: 'error', args: '{"command":"npm run typecheck"}', result: 'failed', startedAt: Date.now() - 1500 },
    ];
    const collapsedToolsHtml = renderToStaticMarkup(
      React.createElement(ToolGroup, { tools: sampleTools }),
    );
    assert.match(collapsedToolsHtml, /class="[^"]*tool-group conversation-tools/);
    assert.match(collapsedToolsHtml, /pilot-btn[^"]*conversation-tool-attention/);
    assert.doesNotMatch(collapsedToolsHtml, /class="[^"]*tool-row\b/, 'Collapsed ToolGroup must lazy-mount zero .tool-row elements');

    // LiveActivityStrip renders shimmer + semantic icon + mono target capsule
    const liveStripHtml = renderToStaticMarkup(
      React.createElement(LiveActivityStrip, {
        tools: [{ callId: 't-live', name: 'run_command', status: 'run', args: '{"command":"npm run typecheck"}', result: '', startedAt: Date.now() - 2500 }],
      }),
    );
    assert.match(liveStripHtml, /tool-group-live-feed/);
    assert.match(liveStripHtml, /process-live-shimmer/);
    assert.match(liveStripHtml, /process-kind-icon is-terminal/);
    assert.match(liveStripHtml, /tool-live-target/);
    assert.match(liveStripHtml, /npm run typecheck/);

    // PlanStepAnnotationEditor chips use role="radio" WITHOUT aria-pressed
    const planEditorHtml = renderToStaticMarkup(
      React.createElement(PlanStepAnnotationEditor, {
        stepIndex: 0,
        stepText: 'Split ProcessDetails cleanly',
        hasExisting: false,
        action: 'revise',
        comment: '',
        onActionChange: () => {},
        onCommentChange: () => {},
        onSave: () => {},
        onCancel: () => {},
        onRemove: () => {},
      }),
    );
    assert.match(planEditorHtml, /role="radiogroup"/);
    assert.match(planEditorHtml, /role="radio"/);
    assert.doesNotMatch(planEditorHtml, /role="radio"[^>]*aria-pressed/, 'role="radio" chips must not carry aria-pressed');

    // ResultCard renders semantic .turn-card + StatusPill + ChangedFilesCard
    const resultHtml = renderToStaticMarkup(
      React.createElement(ResultCard, {
        row: {
          type: 'result',
          key: 'res-1',
          runIds: ['run_1'],
          tone: 'error',
          title: '本轮执行失败',
          detail: 'npm run build exited with code 1',
          changedFiles: [{ path: 'src/components/Thread.tsx', added: 12, removed: 48 }],
          checks: ['npm run typecheck'],
          ts: Date.now(),
        },
        duplicate: false,
        hasPrecedingReply: false,
        isLastResult: true,
      }),
    );
    assert.match(resultHtml, /class="[^"]*turn-card is-error/);
    assert.match(resultHtml, /changed-card/);
    assert.match(resultHtml, /Thread\.tsx/);

    // ThreadLoadingSkeleton + ThreadBottomButton + RetryRow + ThreadEmptyState
    const skeletonHtml = renderToStaticMarkup(React.createElement(ThreadLoadingSkeleton));
    assert.match(skeletonHtml, /pilot-shimmer/);

    const bottomBtnHtml = renderToStaticMarkup(
      React.createElement(ThreadBottomButton, {
        visible: true,
        hasNewer: false,
        hint: '3 条新消息',
        onJump: () => {},
        onReturnLatest: () => {},
      }),
    );
    assert.match(bottomBtnHtml, /thread-bottom-dock is-visible/);
    assert.match(bottomBtnHtml, /pilot-icon-btn[^"]*conversation-latest/);

    const retryHtml = renderToStaticMarkup(
      React.createElement(RetryRow, { label: '重试', onClick: () => {} }),
    );
    assert.match(retryHtml, /history-more-wrap/);
    assert.match(retryHtml, /pilot-btn--ghost/);

    const emptyHtml = renderToStaticMarkup(React.createElement(ThreadEmptyState));
    assert.match(emptyHtml, /conversation-empty/);
    assert.match(emptyHtml, /conversation-prompt/);

    // V5 Gate-4 fix 1: 普通 COMPLETED 对话即使含 execution.gap 也绝不弹出顶部任务目标栏
    assert.equal(hasExplicitTaskContract({
      originalGoal: '普通问答任务',
      status: 'COMPLETED',
      constraints: [],
      acceptance: [],
      execution: { mode: 'DIRECT', phase: 'NOT_RUN', gap: '历史遗留未清空缺口' }
    }), false);
    assert.equal(hasExplicitTaskContract({
      originalGoal: '只读完成后带缺口字段',
      status: 'COMPLETED',
      constraints: [],
      acceptance: [],
      execution: { phase: 'NOT_RUN', gap: '仍存在gap' }
    }), false);
    assert.equal(hasExplicitTaskContract({
      originalGoal: '目标模式任务',
      status: 'COMPLETED',
      constraints: [],
      acceptance: [],
      execution: { mode: 'GOAL', phase: 'CHECKS_PASSED', gap: '' }
    }), true);
    assert.equal(hasExplicitTaskContract({
      originalGoal: '部分交付任务',
      status: 'PARTIAL',
      constraints: [],
      acceptance: [],
      execution: { mode: 'DIRECT', phase: 'CHECKS_FAILED', gap: '剩1项验证' }
    }), true);
    assert.equal(hasExplicitTaskContract({
      originalGoal: '带约束对话',
      status: 'COMPLETED',
      constraints: ['只改前端'],
      acceptance: [],
      execution: { mode: 'DIRECT', phase: 'NOT_RUN' }
    }), true);

    // V5 Gate-4 fix 2: ChangedFilesCard countsKnown=false 时不输出重复「行数未知」；部分交付正文+结果卡去重只保留1张 ChecksSummaryCard
    // 检查记录卡受设置里的开关控制：关掉时整块不渲染，打开后仍只保留 1 张。
    assert.equal(Boolean(useStore.getState().ui.showChecksSummary), false, '检查记录卡默认隐藏');
    useStore.getState().setShowChecksSummary(false);
    assert.equal(globalThis.localStorage.getItem('pilot.showChecksSummary'), '0');
    const hiddenChecksHtml = renderToStaticMarkup(
      React.createElement(ResultCard, {
        row: {
          key: 'result:hidden-checks',
          type: 'result',
          runIds: ['r_hidden'],
          tone: 'warn',
          title: '部分交付',
          detail: '停机总结。',
          changedFiles: [],
          checks: ['npm test -> exit 1'],
          ts: Date.now()
        },
        duplicate: false,
        hasPrecedingReply: false,
        isLastResult: true
      })
    );
    assert.equal((hiddenChecksHtml.match(/checks-summary-card/g) || []).length, 0, '开关关闭时不应渲染检查记录卡');

    useStore.getState().setShowChecksSummary(true);
    assert.equal(globalThis.localStorage.getItem('pilot.showChecksSummary'), '1');
    const unknownLinesHtml = renderToStaticMarkup(
      React.createElement(ResultCard, {
        row: {
          key: 'result:unknown',
          type: 'result',
          runIds: ['r_unk'],
          tone: 'warn',
          title: '部分交付',
          detail: '停机总结。\n\n已有检查记录：npm test -> exit 1; npm run build -> exit 0',
          changedFiles: [{ path: 'src/App.tsx', countsKnown: false }],
          checks: ['npm test -> exit 1', 'npm run build -> exit 0'],
          ts: Date.now()
        },
        duplicate: false,
        hasPrecedingReply: false,
        isLastResult: true
      })
    );
    assert.doesNotMatch(unknownLinesHtml, /行数未知/);
    assert.equal((unknownLinesHtml.match(/checks-summary-card/g) || []).length, 1);

    const suppressedTurnChecksHtml = renderToStaticMarkup(
      React.createElement(AssistantTurnBlocks, {
        row: {
          key: 'turn:partial',
          type: 'turn',
          start: 1,
          end: 2,
          runIds: ['r_partial'],
          tools: [],
          toolIndex: {},
          thinking: null,
          reply: { text: '部分完成。\n\n已有检查记录：npm test -> exit 1; npm run build -> exit 0', preview: '', live: false },
          blocks: [{
            blockId: 'r_partial:0:0',
            ordinal: 0,
            kind: 'text',
            phase: 'final',
            revision: 1,
            settled: true,
            text: '部分完成。\n\n已有检查记录：npm test -> exit 1; npm run build -> exit 0'
          }],
          stats: null,
          agents: {}
        },
        isLast: false,
        activeRunning: false,
        hasFollowingResultChecks: true
      })
    );
    assert.equal((suppressedTurnChecksHtml.match(/checks-summary-card/g) || []).length, 0);
    assert.doesNotMatch(suppressedTurnChecksHtml, /已有检查记录/);

    const fallbackTurnChecksHtml = renderToStaticMarkup(
      React.createElement(AssistantTurnBlocks, {
        row: {
          key: 'turn:legacy-only',
          type: 'turn',
          start: 1,
          end: 2,
          runIds: ['r_legacy'],
          tools: [],
          toolIndex: {},
          thinking: null,
          reply: { text: '历史结论。\n\n已有检查记录：npm test -> exit 1; npm run build -> exit 0', preview: '', live: false },
          blocks: [{
            blockId: 'r_legacy:0:0',
            ordinal: 0,
            kind: 'text',
            phase: 'final',
            revision: 1,
            settled: true,
            text: '历史结论。\n\n已有检查记录：npm test -> exit 1; npm run build -> exit 0'
          }],
          stats: null,
          agents: {}
        },
        isLast: false,
        activeRunning: false,
        hasFollowingResultChecks: false
      })
    );
    assert.equal((fallbackTurnChecksHtml.match(/checks-summary-card/g) || []).length, 1);

    // 设置面板「外观」里的开关必须真的接上 setShowChecksSummary，否则开关会被藏起来。
    const settingsSource = readFileSync(resolve(root, 'src/components/Settings.tsx'), 'utf8');
    assert.match(settingsSource, /id="checks-summary-options"/);
    assert.match(settingsSource, /setShowChecksSummary\(value === 'show'\)/);
});
