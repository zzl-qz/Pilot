import type { ResultRow } from '../../types/thread.js';
import type React from 'react';
import { useCallback, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
import { createPortal } from 'react-dom';
import { useStore } from '../../store.js';
import { api } from '../../api.js';
import { parseDiff } from '../../lib/diff.js';
import { sumChangeLines } from '../../lib/changes.js';
import { extractFileMeta } from '../../lib/tool-meta.js';
import { planProgressLabel } from '../../lib/events.js';
import { humanizeError } from '../../lib/errors.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { latestThreadChecks, partitionChecks, stripView, usesThreadChecks } from '../../lib/verification/strip.js';
import { extractLegacyHaltChecks, parseCheckEntry, type ParsedCheckEntry } from '../../lib/assistant-blocks.js';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { ActionButton, StatusPill } from '../ui/index.js';
import { TurnArtifactList } from './InlineArtifactCard.js';
import { ProcessChevron, ProcessKindIcon } from './ProcessDetails.js';

const CHANGED_COLLAPSED_ROWS = 3;
const CHANGED_COUNT = new Intl.NumberFormat('en-US');

type ChangedFile = ResultRow['changedFiles'][number];

function changedCount(value: number) {
  return CHANGED_COUNT.format(value);
}

/**
 * 改动卡的增删行。
 * 后端算不出逐行差异时（文件太大、二进制、完成态副本对不上）直接留空，避免在卡头与文件行重复刷出「行数未知」。
 */
function ChangedCounts({ added, removed, known = true }: {
  added: number;
  removed: number;
  known?: boolean;
}) {
  if (!known) return null;
  return (
    <span className="changed-counts tabular-nums">
      <span className="changed-added">+{changedCount(added)}</span>
      <span className="changed-deleted">-{changedCount(removed)}</span>
    </span>
  );
}

function EditedGlyph() {
  return (
    <svg viewBox="0 0 16 16" aria-hidden="true">
      <path d="M3.2 2.6h6.1L12.8 6v7.4H3.2z" />
      <path d="M9.1 2.8V6h3.4" />
      <path d="M5.2 8.6h5.2M5.2 10.8h3.2" />
    </svg>
  );
}

function UndoGlyph() {
  return (
    <svg viewBox="0 0 16 16" aria-hidden="true">
      <path d="M3.4 6.4h4.6a3.3 3.3 0 1 1 0 6.6H6.2" />
      <path d="M5.6 3.8 3.2 6.4l2.4 2.6" />
    </svg>
  );
}

const PREVIEW_DELAY_MS = 500;
const PREVIEW_FADE_MS = 100;
const PREVIEW_GRACE_MS = 200;
const PREVIEW_MAX_HEIGHT = 420;
const PREVIEW_INSET = 24;
const PREVIEW_GAP = 8;
const PREVIEW_MARGIN = 8;

function pointerCanHover(event: React.PointerEvent) {
  if (event.pointerType === 'touch') return false;
  if (event.pointerType === 'mouse' && !window.matchMedia('(any-hover: hover)').matches) return false;
  return true;
}

function ChangedFilePreview({ file, runId }: { file: ChangedFile; runId?: string }) {
  const [patch, setPatch] = useState<string>();
  const [failed, setFailed] = useState(false);
  const deferred = file.diff === null && Boolean(runId);
  useEffect(() => {
    if (!deferred || !runId) return;
    let active = true;
    api.runChanges(runId).then((report) => {
      const diff = report?.files?.find((item) => item.path === file.path)?.diff;
      if (active) setPatch(diff ?? '');
    }).catch(() => { if (active) setFailed(true); });
    return () => { active = false; };
  }, [deferred, file.path, runId]);
  const parsed = parseDiff(file.diff ?? patch)[0];
  const lines = (parsed?.lines || []).filter((line) => line.kind === 'add' || line.kind === 'del' || line.kind === 'ctx').slice(0, 240);
  return (
    <div className="changed-hover" data-changes-hover-preview>
      <div className="changed-hover-path" data-changes-preview-path>{file.path}</div>
      {deferred && patch === undefined
        ? <p className="changed-hover-empty" role="status">{failed ? '预览加载失败，可点击文件查看变更。' : '正在加载差异…'}</p>
        : lines.length === 0
          ? <p className="changed-hover-empty" data-diff-note="empty">{file.note || '暂无逐行差异'}</p>
          : (
            <div className="changed-hover-body" data-review-view="unified">
              {lines.map((line, index) => (
                <div key={index} className={`changed-hover-line is-${line.kind}`} data-diff-line={line.kind}>
                  <span className="changed-hover-no tabular-nums">{line.old === '' ? '' : line.old}</span>
                  <span className="changed-hover-no tabular-nums">{line.next === '' ? '' : line.next}</span>
                  <span className="changed-hover-sign">{line.kind === 'add' ? '+' : line.kind === 'del' ? '-' : ''}</span>
                  <span className="changed-hover-text">{line.text}</span>
                </div>
              ))}
            </div>
          )}
    </div>
  );
}

function ChangedFilesCard({ files, runId, canRollback, rolledBack, onOpen, onRollback }: {
  files: ResultRow['changedFiles'];
  runId?: string;
  canRollback: boolean;
  rolledBack: boolean;
  onOpen: (file: ChangedFile) => void;
  onRollback: () => void;
}) {
  const cardRef = useRef<HTMLElement>(null);
  const anchorRef = useRef<HTMLElement | null>(null);
  const popRef = useRef<HTMLDivElement>(null);
  const openTimer = useRef<number | null>(null);
  const closeTimer = useRef<number | null>(null);
  const [expanded, setExpanded] = useState(false);
  const [preview, setPreview] = useState<number | null>(null);
  const [closing, setClosing] = useState(false);
  const [place, setPlace] = useState<{ left: number; top: number; width: number; maxHeight: number } | null>(null);
  const { added, removed, known } = sumChangeLines(files);
  const foldable = files.length > CHANGED_COLLAPSED_ROWS;
  const rows = foldable && !expanded ? files.slice(0, CHANGED_COLLAPSED_ROWS) : files;
  const hiddenCount = files.length - rows.length;

  const clearOpen = () => {
    if (openTimer.current != null) window.clearTimeout(openTimer.current);
    openTimer.current = null;
  };
  const clearClose = () => {
    if (closeTimer.current != null) window.clearTimeout(closeTimer.current);
    closeTimer.current = null;
  };
  const dismissPreview = useCallback((immediate = false) => {
    clearOpen();
    clearClose();
    if (immediate) {
      setClosing(false);
      setPreview(null);
      return;
    }
    setClosing(true);
    closeTimer.current = window.setTimeout(() => {
      closeTimer.current = null;
      setClosing(false);
      setPreview(null);
    }, PREVIEW_FADE_MS);
  }, []);
  const armClose = () => {
    clearOpen();
    if (preview == null) return;
    clearClose();
    closeTimer.current = window.setTimeout(() => {
      closeTimer.current = null;
      dismissPreview();
    }, PREVIEW_GRACE_MS);
  };
  const schedulePreview = (index: number, anchor: HTMLElement, event: React.PointerEvent) => {
    if (!pointerCanHover(event)) return;
    clearClose();
    anchorRef.current = anchor;
    if (preview === index) {
      setClosing(false);
      return;
    }
    clearOpen();
    openTimer.current = window.setTimeout(() => {
      openTimer.current = null;
      setClosing(false);
      setPreview(index);
    }, PREVIEW_DELAY_MS);
  };
  useEffect(() => () => { clearOpen(); clearClose(); }, []);
  useEffect(() => {
    if (preview == null) return undefined;
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229) return;
      event.preventDefault();
      event.stopPropagation();
      dismissPreview();
    };
    window.addEventListener('keydown', onKey, true);
    return () => window.removeEventListener('keydown', onKey, true);
  }, [preview, dismissPreview]);
  useLayoutEffect(() => {
    if (preview == null) {
      setPlace(null);
      return undefined;
    }
    const measure = () => {
      const anchor = anchorRef.current;
      const card = cardRef.current;
      if (!anchor || !card) return;
      const row = anchor.getBoundingClientRect();
      const bounds = card.getBoundingClientRect();
      const height = popRef.current?.offsetHeight ?? 0;
      const width = Math.max(0, Math.min(bounds.width - PREVIEW_INSET * 2, window.innerWidth - PREVIEW_MARGIN * 2));
      const belowTop = Math.max(PREVIEW_MARGIN, row.bottom + PREVIEW_GAP);
      const above = Math.max(0, row.top - PREVIEW_GAP - PREVIEW_MARGIN);
      const below = Math.max(0, window.innerHeight - belowTop - PREVIEW_MARGIN);
      const onTop = above >= Math.min(PREVIEW_MAX_HEIGHT, below);
      const maxHeight = Math.min(PREVIEW_MAX_HEIGHT, onTop ? above : below);
      const shown = Math.min(height || maxHeight, maxHeight);
      setPlace({
        left: Math.max(PREVIEW_MARGIN, Math.min(bounds.left + PREVIEW_INSET, window.innerWidth - width - PREVIEW_MARGIN)),
        top: onTop ? Math.max(PREVIEW_MARGIN, row.top - shown - PREVIEW_GAP) : belowTop,
        width,
        maxHeight
      });
    };
    measure();
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(measure);
    if (popRef.current) observer?.observe(popRef.current);
    if (cardRef.current) observer?.observe(cardRef.current);
    window.addEventListener('scroll', measure, true);
    window.addEventListener('resize', measure);
    return () => {
      observer?.disconnect();
      window.removeEventListener('scroll', measure, true);
      window.removeEventListener('resize', measure);
    };
  }, [preview]);

  return (
    <section ref={cardRef} className="changed-card turn-card-files" data-changed-files>
      <div className="changed-bar">
        <span className="changed-tile"><EditedGlyph /></span>
        <span className="changed-titles">
          <span className="changed-title">{`已编辑 ${files.length} 个文件`}</span>
          <ChangedCounts added={added} removed={removed} known={known} />
        </span>
        <span className="changed-actions">
          {canRollback && rolledBack && <span className="changed-undone">已撤销</span>}
          {canRollback && !rolledBack && (
            <ActionButton
              variant="ghost"
              size="xs"
              className="changed-undo"
              title="撤回这一轮写进工作区的文件"
              label="撤销"
              endContent={<UndoGlyph />}
              onClick={onRollback}
            />
          )}
          <ActionButton
            variant="secondary"
            size="sm"
            className="changed-review"
            label="查看变更"
            onClick={() => { dismissPreview(true); onOpen(files[0]); }}
          />
        </span>
      </div>
      <ul className="changed-list">
        {rows.map((file, index) => (
          <li key={file.path}>
            <ActionButton
              variant="ghost"
              size="sm"
              width="100%"
              className="changed-row"
              aria-label={`查看 ${file.path} 的改动`}
              title={file.countsKnown === false && file.note ? file.note : undefined}
              onClick={() => { dismissPreview(true); onOpen(file); }}
              onPointerEnter={(event) => schedulePreview(index, event.currentTarget, event)}
              onPointerLeave={() => armClose()}
            >
              <span className="changed-row-inner">
                <span className="changed-file-label">
                  <ProcessKindIcon kind={extractFileMeta(file.path).kind} />
                  <span className="changed-path">{file.path}</span>
                </span>
                <ChangedCounts
                  added={Number(file.added || 0)}
                  removed={Number(file.removed || 0)}
                  known={file.countsKnown !== false}
                />
              </span>
            </ActionButton>
          </li>
        ))}
      </ul>
      {foldable && (
        <ActionButton
          variant="ghost"
          size="sm"
          width="100%"
          className="changed-toggle"
          aria-expanded={expanded}
          aria-label={expanded ? '收起改动文件列表' : `再显示 ${hiddenCount} 个改动文件`}
          onClick={() => setExpanded((value) => !value)}
        >
          <span className="changed-toggle-inner">
            <span>{expanded ? '收起' : `再显示 ${hiddenCount} 个文件`}</span>
            <svg viewBox="0 0 16 16" aria-hidden="true"><path d={expanded ? 'M4 10l4-4 4 4' : 'M4 6l4 4 4-4'} /></svg>
          </span>
        </ActionButton>
      )}
      {preview != null && files[preview] && place && createPortal(
        <div
          ref={popRef}
          className="changed-hover-card"
          data-closing={closing || undefined}
          style={{ left: place.left, top: place.top, width: place.width, maxHeight: place.maxHeight }}
          onPointerEnter={() => { clearClose(); setClosing(false); }}
          onPointerLeave={() => armClose()}
        >
          <ChangedFilePreview key={files[preview].path} file={files[preview]} runId={runId} />
        </div>,
        document.body
      )}
    </section>
  );
}

/** 结果区的检查记录卡是否显示：跟随设置开关，服务端渲染取当前值而不是初始快照。 */
const subscribeChecksSummary = (onChange: () => void) => useStore.subscribe(() => onChange());
const readChecksSummary = () => Boolean(useStore.getState().ui.showChecksSummary);

function useChecksSummaryVisible(): boolean {
  return useSyncExternalStore(subscribeChecksSummary, readChecksSummary, readChecksSummary);
}

const CHECK_STATUS = {
  passed: { label: '通过', tone: 'ok' },
  failed: { label: '失败', tone: 'danger' },
  skipped: { label: '跳过', tone: 'warn' },
  stale: { label: '过期', tone: 'warn' },
  incomplete: { label: '未完成', tone: 'neutral' }
} as const;

export function ChecksSummaryCard({ checks, defaultOpen = false }: {
  checks: readonly ParsedCheckEntry[];
  defaultOpen?: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  const [auxOpen, setAuxOpen] = useState(false);
  const visible = useChecksSummaryVisible();
  if (!visible || !checks.length) return null;
  const { primary, auxiliary } = partitionChecks(checks);
  const failedCount = primary.filter((item) => item.status === 'failed').length;
  let title = failedCount > 0
    ? `检查记录 · ${failedCount}/${primary.length} 项未通过`
    : `检查记录 · ${primary.length} 项通过`;
  const pending = primary.some(item => item.status !== 'passed' && item.status !== 'failed');
  if (pending) {
    const parts = Object.entries(CHECK_STATUS).map(([status, meta]) => {
      const count = primary.filter(item => item.status === status).length;
      return count ? `${count} 项${meta.label}` : '';
    });
    title = '检查记录 · ' + parts.filter(Boolean).join(' · ');
  }
  return (
    <details
      className={`checks-summary-card${failedCount > 0 || pending ? ' is-warn' : ''}`}
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary className="checks-summary-head">
        <span className="checks-summary-title">{title}</span>
        <span className="checks-summary-meta tabular-nums">{primary.length} 项</span>
        <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
      </summary>
      {open && (
        <>
          <ul className="checks-summary-list">
            {primary.map((item, index) => (
              <li key={`${index}-${item.raw}`} className={`checks-summary-row is-${item.status}`}>
                <code className="checks-summary-cmd" title={item.raw}>{item.command}</code>
                <StatusPill tone={CHECK_STATUS[item.status].tone} size="sm" className="checks-summary-exit">
                  {item.label || (item.exitCode != null ? `exit ${item.exitCode}` : CHECK_STATUS[item.status].label)}
                </StatusPill>
              </li>
            ))}
          </ul>
          {auxiliary.length > 0 && (
            <details
              className="checks-summary-aux"
              open={auxOpen}
              onToggle={(event) => {
                event.stopPropagation();
                setAuxOpen(event.currentTarget.open);
              }}
            >
              <summary className="checks-summary-head">
                <span className="checks-summary-aux-label">
                  {`另含 ${auxiliary.length} 条辅助命令`}
                </span>
                <span className="checks-summary-meta tabular-nums">{auxiliary.length} 项</span>
                <span className={`process-chevron checks-summary-aux-chevron${auxOpen ? ' is-open' : ''}`} aria-hidden="true">
                  <ProcessChevron />
                </span>
              </summary>
              {auxOpen && (
                <ul className="checks-summary-list">
                  {auxiliary.map((item, index) => (
                    <li key={`${index}-${item.raw}`} className={`checks-summary-row is-${item.status}`}>
                      <code className="checks-summary-cmd" title={item.command}>{item.command}</code>
                      <StatusPill tone="neutral" size="sm" className="checks-summary-exit">
                        {item.exitCode != null ? `exit ${item.exitCode}` : '通过'}
                      </StatusPill>
                    </li>
                  ))}
                </ul>
              )}
            </details>
          )}
        </>
      )}
    </details>
  );
}

export function ResultCard({ row, duplicate, hasPrecedingReply = false, hasFollowingResultChecks = false, isLastResult = false }: {
  row: ResultRow;
  duplicate: boolean;
  hasPrecedingReply?: boolean;
  hasFollowingResultChecks?: boolean;
  isLastResult?: boolean;
}) {
  const rollbackRun = useStore((state) => state.rollbackRun);
  const rolledBackRuns = useStore((state) => state.rolledBackRuns);
  const running = useStore((state) => isLastResult && state.running);
  const hasMatchingTurn = useStore((state) => (
    row.runIds.length > 0
    && state.thread.rows.some((r) => r.type === 'turn' && r.runIds.some((id) => row.runIds.includes(id)))
  ));
  const validationShown = useStore((state) => {
    if (!isLastResult || state.running || !state.hasRun) return false;
    const latestChecks = usesThreadChecks(state.validation)
      ? latestThreadChecks(state.thread?.rows)
      : undefined;
    return stripView(state.validation, state.hasRun, state.running, latestChecks).visible;
  });
  const [copiedError, setCopiedError] = useState<'idle' | 'ok' | 'fail'>('idle');
  const copyTimerRef = useRef<number | null>(null);
  const files = row.changedFiles || [];
  const rawChecks = row.checks || [];
  const openSteps = row.openSteps || [];
  const blockedSteps = row.blockedSteps || [];
  const settled = row.tone === 'ok' || row.tone === 'text';
  const isError = row.tone === 'error' || row.tone === 'err';
  const legacyCheckSplit = !isError && row.detail ? extractLegacyHaltChecks(row.detail) : null;
  const resolvedChecks = rawChecks.length > 0
    ? rawChecks.map(parseCheckEntry)
    : (legacyCheckSplit?.checks || []);
  const { primary: primaryChecks } = partitionChecks(resolvedChecks);
  const cleanDetail = legacyCheckSplit ? (legacyCheckSplit.bodyText || null) : (row.detail || null);
  const planText = planProgressLabel(row.planDone, row.planTotal).replace(/^\s*·\s*/, '');
  const facts: string[] = [];
  if (planText) facts.push(planText);
  if (files.length > 0) facts.push(`已改动 ${files.length} 个文件`);
  if (primaryChecks.length > 0) {
    const allRan = primaryChecks.every(item => item.status === 'passed' || item.status === 'failed');
    facts.push(`${allRan ? '已执行' : '已记录'} ${primaryChecks.length} 项检查`);
  }
  const steps = blockedSteps.length ? blockedSteps : openSteps;
  const stepsHeading = blockedSteps.length ? '阻塞项' : '待完成步骤';

  const errorView = isError
    ? humanizeError(row.detail || row.title, {
      context: row.errorCode === 'MODEL_ERROR' || row.errorCode === 'MODEL_NETWORK' ? 'model' : 'api',
      code: row.errorCode,
      fallback: '本轮未能完成，可展开技术详情核对原因后重试。'
    })
    : null;
  const visibleDetail = isError ? errorView?.message || null : cleanDetail;
  const techDetail = isError && errorView?.detail && errorView.detail !== visibleDetail ? errorView.detail : null;
  const hasBody = Boolean((visibleDetail && !duplicate) || facts.length || steps.length || techDetail);

  useEffect(() => {
    setCopiedError('idle');
    if (copyTimerRef.current != null) {
      window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = null;
    }
    return () => {
      if (copyTimerRef.current != null) {
        window.clearTimeout(copyTimerRef.current);
        copyTimerRef.current = null;
      }
    };
  }, [row.key, techDetail]);

  const compact = !hasBody || Boolean(row.continued);
  const hideStatus = settled && hasPrecedingReply && !row.continued && !row.resumable && !steps.length && (!visibleDetail || duplicate);

  const fillPrompt = (prompt: string, mode?: 'act' | 'plan') => {
    const state = useStore.getState();
    if (mode) state.setUi({ executionMode: mode });
    state.composerApi?.setText(prompt);
    state.composerApi?.focus();
  };
  const copyTechDetail = async () => {
    if (!techDetail) return;
    if (copyTimerRef.current != null) {
      window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = null;
    }
    const ok = await writeClipboard(techDetail);
    setCopiedError(ok ? 'ok' : 'fail');
    if (ok) {
      copyTimerRef.current = window.setTimeout(() => {
        copyTimerRef.current = null;
        setCopiedError('idle');
      }, 1600);
    }
  };

  const showNextSteps = isLastResult && !running && !row.continued && !row.resumable;
  const nextSteps = showNextSteps ? (
    isError ? (
      <div className="result-next-steps" aria-label="推荐下一步">
        {errorView?.action === 'model-settings' ? (
          <>
            <ActionButton
              size="sm"
              variant="primary"
              label="去模型设置"
              onClick={() => useStore.getState().setUi({ settingsOpen: true, settingsSection: 'model' })}
            />
            <ActionButton
              size="sm"
              variant="subtle"
              label="重试"
              onClick={() => fillPrompt('请重新尝试上一轮未完成的任务。', 'act')}
            />
          </>
        ) : errorView?.action === 'compact' ? (
          <ActionButton
            size="sm"
            variant="primary"
            label="压缩上下文"
            onClick={() => { void useStore.getState().compactContext(); }}
          />
        ) : errorView?.action === 'reconnect' ? (
          <ActionButton
            size="sm"
            variant="primary"
            label="重新连接"
            onClick={() => { void useStore.getState().refreshWorkbench({ full: true, reconnect: true }); }}
          />
        ) : (
          <>
            <ActionButton
              size="sm"
              variant="secondary"
              label="带错误上下文重试"
              onClick={() => fillPrompt('请结合刚才的失败信息继续排查并完成修复。', 'act')}
            />
            <ActionButton
              size="sm"
              variant="subtle"
              label="切到分析模式排查"
              onClick={() => fillPrompt('请以只读分析模式排查上一轮运行失败的根因，先定位问题再给出修复方案。', 'plan')}
            />
          </>
        )}
      </div>
    ) : settled && files.length > 0 ? (
      <div className="result-next-steps" aria-label="快捷下一步">
        {!validationShown && (
          <ActionButton
            size="sm"
            variant="subtle"
            className="result-next-step-btn"
            label="运行验证测试"
            onClick={() => fillPrompt('请运行本仓库相关测试并核对改动结果，确认没有回归。')}
          />
        )}
        <ActionButton
          size="sm"
          variant="subtle"
          className="result-next-step-btn"
          label="生成中文提交说明"
          onClick={() => fillPrompt('请基于本次实际修改生成简洁准确的中文 Git 提交标题与正文。', 'plan')}
        />
      </div>
    ) : null
  ) : null;

  const checksCard = !row.continued && !hasFollowingResultChecks && resolvedChecks.length > 0 && <ChecksSummaryCard checks={resolvedChecks} />;
  const orphanArtifacts = !hasMatchingTurn && !hasPrecedingReply && files.length > 0
    ? <TurnArtifactList changedFiles={files} />
    : null;
  if (hideStatus && !files.length && !checksCard && !nextSteps) return null;
  const rolledBackRunId = row.key.startsWith('result:run_') ? row.key.slice('result:'.length) : row.runIds.at(-1);
  const filesCard = files.length > 0 && (
    <ChangedFilesCard
      files={files}
      runId={row.runIds.at(-1)}
      canRollback={!row.continued}
      rolledBack={Boolean(rolledBackRunId && rolledBackRuns[rolledBackRunId])}
      onRollback={() => {
        const runId = row.key.startsWith('result:run_') ? row.key.slice('result:'.length) : row.runIds.at(-1);
        if (runId) rollbackRun(runId);
      }}
      onOpen={(file) => {
        const state = useStore.getState();
        const runId = row.runIds.at(-1);
        if (runId) state.setUi({ inspectorOpen: true, inspectorTab: 'changes', reviewRunId: runId, changeView: file.path, ideMode: false });
        else state.openPreview(file.path);
      }}
    />
  );
  if (hideStatus) return <>{orphanArtifacts}{filesCard}{checksCard}{nextSteps}</>;
  return (
    <>
      <article className={`turn-card is-${row.tone}${compact ? ' is-compact' : ''}${row.continued ? ' is-continued' : ''}`} data-row-key={row.key}>
        <div className="turn-card-head">
          <span className="turn-card-title">{row.title}</span>
          {row.continued && <StatusPill className="turn-resolved" tone="neutral" size="sm">已继续执行</StatusPill>}
          {!row.continued && facts.length > 0 && (
            <span className="turn-card-facts" aria-label="本轮已完成事实">
              {facts.map((fact) => <StatusPill key={fact} className="turn-card-fact" tone="neutral" size="sm">{fact}</StatusPill>)}
            </span>
          )}
        </div>
        {visibleDetail && !duplicate && (
          row.continued
            ? (
              <details className="turn-card-more">
                <summary>
                  <span>查看错误详情</span>
                  <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
                </summary>
                <div className="turn-card-detail"><MarkdownBody text={visibleDetail} /></div>
              </details>
            )
            : String(visibleDetail).length > 280
              ? (
                <details className="turn-card-more">
                  <summary>
                    <span>查看完整说明</span>
                    <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
                  </summary>
                  <div className="turn-card-detail"><MarkdownBody text={visibleDetail} /></div>
                </details>
              )
              : <div className="turn-card-detail"><MarkdownBody text={visibleDetail} /></div>
        )}
        {!row.continued && steps.length > 0 && (
          <div className="turn-card-steps">
            <span className="turn-card-steps-label">{stepsHeading}</span>
            <ul>
              {steps.slice(0, 3).map((step, index) => <li key={`${index}-${step}`}>{step}</li>)}
              {steps.length > 3 && <li className="turn-card-steps-more">其余 {steps.length - 3} 项未展开</li>}
            </ul>
          </div>
        )}
        {!row.continued && techDetail && (
          <details className="turn-card-more turn-card-tech">
            <summary>
              <span>查看技术详情</span>
              <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
            </summary>
            <pre className="turn-card-tech-body">{techDetail}</pre>
            <div className="turn-card-tech-actions">
              <ActionButton
                size="xs"
                variant="ghost"
                label={copiedError === 'ok' ? '已复制详情' : '复制错误详情'}
                onClick={() => { void copyTechDetail(); }}
              />
              {copiedError === 'fail' && <span className="turn-card-copy-hint" role="status">当前浏览器不允许自动复制，请手动选中上方详情复制。</span>}
            </div>
          </details>
        )}
      </article>
      {orphanArtifacts}
      {filesCard}
      {checksCard}
      {nextSteps}
    </>
  );
}
