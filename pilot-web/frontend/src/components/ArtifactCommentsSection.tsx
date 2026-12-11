import { useCallback, useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { errorInfo } from '../lib/errors.js';
import { formatDateTime } from '../lib/date-format.js';
import { isImeComposing } from '../lib/ime-guard.js';
import {
  deliverArtifactComments,
  fillArtifactCommentsToComposer,
  findPendingPlanApproval,
  formatCommentSubmitShortcut,
  parseCommentLineNumber,
  readCommentStatusOverrides,
  resolveCommentDisplayStatus,
  shouldSubmitCommentOnKeyDown,
  writeCommentStatusOverrides,
  type ArtifactCommentProductMeta
} from '../lib/artifact-comments.js';
import type { ApiResults } from '../types/api.js';
import { ActionButton } from './ui/ActionButton.js';
import { StatusPill, type StatusPillTone } from './ui/StatusPill.js';

export * from '../lib/artifact-comments.js';

type CommentItem = ApiResults['artifactComments'][number];
type CommentFilter = 'all' | 'open' | 'resolved';

interface ArtifactCommentsSectionProps {
  session: string;
  productId: string;
  productMeta?: ArtifactCommentProductMeta | null;
  pendingQuote?: string;
  pendingAnchor?: string;
  onClearPendingQuote?: () => void;
  onLocateComment?: (comment: Pick<CommentItem, 'anchor' | 'quote' | 'body'>) => void;
  pendingPlanCallId?: string | null;
  initialComments?: readonly CommentItem[];
}

function displayStatusMeta(status: 'open' | 'resolved' | 'submitted'): { label: string; tone: StatusPillTone } {
  if (status === 'resolved') return { label: '已解决', tone: 'ok' };
  if (status === 'submitted') return { label: '已发给 Agent', tone: 'info' };
  return { label: '未处理', tone: 'warn' };
}

/** 结构化产物内联批注区：支持状态快速切换、定位原文、Cmd/Ctrl+Enter 提交与一键打包交回 Agent 修订。 */
export function ArtifactCommentsSection({
  session,
  productId,
  productMeta,
  pendingQuote = '',
  pendingAnchor = '',
  onClearPendingQuote,
  onLocateComment,
  pendingPlanCallId,
  initialComments
}: ArtifactCommentsSectionProps) {
  const [comments, setComments] = useState<CommentItem[]>(() => (initialComments ? [...initialComments] : []));
  const [statusOverrides, setStatusOverrides] = useState<Record<string, 'open' | 'resolved'>>(
    () => readCommentStatusOverrides(session, productId)
  );
  const [filter, setFilter] = useState<CommentFilter>('all');
  const [anchor, setAnchor] = useState('');
  const [anchorTouched, setAnchorTouched] = useState(false);
  const [body, setBody] = useState('');
  const [localQuote, setLocalQuote] = useState('');
  const [busy, setBusy] = useState<'' | 'add' | 'submit' | string>('');
  const [error, setError] = useState('');
  const composingRef = useRef(false);
  const storePlanCallId = useStore((state) => findPendingPlanApproval(state, session)?.callId ?? null);
  const effectivePlanCallId = pendingPlanCallId !== undefined ? pendingPlanCallId : storePlanCallId;
  const activeQuote = (pendingQuote || localQuote).trim();
  const effectiveAnchor = anchorTouched ? anchor : (anchor || pendingAnchor);
  const submitShortcutHint = formatCommentSubmitShortcut();

  const loadComments = useCallback(async (signal?: AbortSignal) => {
    try {
      const list = await api.artifactComments(session, productId, signal);
      if (!signal?.aborted) setComments(Array.isArray(list) ? list : []);
    } catch (err) {
      if (!signal?.aborted) setError(errorInfo(err).message || '加载批注失败');
    }
  }, [session, productId]);

  useEffect(() => {
    const controller = new AbortController();
    setError('');
    setLocalQuote('');
    setAnchor('');
    setAnchorTouched(false);
    setFilter('all');
    setStatusOverrides(readCommentStatusOverrides(session, productId));
    void loadComments(controller.signal);
    return () => controller.abort();
  }, [loadComments, session, productId]);

  const clearQuote = useCallback(() => {
    setLocalQuote('');
    onClearPendingQuote?.();
  }, [onClearPendingQuote]);

  const clearComposerDraft = useCallback(() => {
    setAnchor('');
    setAnchorTouched(false);
    setBody('');
    clearQuote();
  }, [clearQuote]);

  const unresolvedComments = useMemo(
    () => comments.filter((item) => resolveCommentDisplayStatus(item, statusOverrides) === 'open'),
    [comments, statusOverrides]
  );
  const resolvedCount = useMemo(
    () => comments.filter((item) => resolveCommentDisplayStatus(item, statusOverrides) === 'resolved').length,
    [comments, statusOverrides]
  );
  const visibleComments = useMemo(() => {
    if (filter === 'open') return unresolvedComments;
    if (filter === 'resolved') return comments.filter((item) => resolveCommentDisplayStatus(item, statusOverrides) === 'resolved');
    return comments;
  }, [comments, filter, statusOverrides, unresolvedComments]);

  const handleAdd = async () => {
    const trimmed = body.trim();
    if (!trimmed || busy) return;
    setBusy('add');
    setError('');
    try {
      const liveSelection = typeof window !== 'undefined'
        ? (window.getSelection()?.toString() || '').trim().slice(0, 300)
        : '';
      const quote = (activeQuote || liveSelection).slice(0, 300);
      const created = await api.addArtifactComment(session, productId, {
        anchor: effectiveAnchor.trim(),
        quote,
        body: trimmed
      });
      if (created) setComments((prev) => [...prev, created]);
      clearComposerDraft();
    } catch (err) {
      setError(errorInfo(err).message || '添加批注失败');
    } finally {
      setBusy('');
    }
  };

  const handleToggleStatus = (item: CommentItem) => {
    const currentStatus = resolveCommentDisplayStatus(item, statusOverrides);
    const nextOverride: 'open' | 'resolved' = currentStatus === 'resolved' ? 'open' : 'resolved';
    setStatusOverrides((prev) => {
      const next = { ...prev, [item.id]: nextOverride };
      if (nextOverride === 'open' && item.status !== 'submitted' && item.status !== 'resolved') {
        delete next[item.id];
      }
      writeCommentStatusOverrides(session, productId, next);
      return next;
    });
  };

  const handleDelete = async (commentId: string) => {
    if (busy) return;
    setBusy(commentId);
    setError('');
    try {
      await api.deleteArtifactComment(session, productId, commentId);
      setComments((prev) => prev.filter((item) => item.id !== commentId));
      setStatusOverrides((prev) => {
        if (!(commentId in prev)) return prev;
        const next = { ...prev };
        delete next[commentId];
        writeCommentStatusOverrides(session, productId, next);
        return next;
      });
    } catch (err) {
      setError(errorInfo(err).message || '删除批注失败');
    } finally {
      setBusy('');
    }
  };

  const handleSubmitToAgent = async () => {
    if (!unresolvedComments.length || busy) return;
    setBusy('submit');
    setError('');
    try {
      const store = useStore.getState();
      const planCallId = effectivePlanCallId ?? findPendingPlanApproval(store, session)?.callId ?? null;
      const hasBackendOpen = unresolvedComments.some((item) => item.status !== 'submitted');
      const sentIds = new Set(unresolvedComments.map((item) => item.id));
      const outcome = await deliverArtifactComments({
        session,
        currentSessionId: store.sessionId,
        pendingPlanCallId: planCallId,
        comments: unresolvedComments,
        productMeta,
        resolveApproval: store.resolveApproval,
        submitInput: store.submitInput,
        markSubmitted: hasBackendOpen ? () => api.submitArtifactComments(session, productId) : undefined
      });
      if (!outcome.delivered) {
        setError(outcome.viaPlanApproval
          ? '未能回传计划修订意见，批注已保留为未处理状态，请重试。'
          : '未能将批注发送给 Agent，批注已保留为未处理状态，请重试。');
        return;
      }
      if (outcome.markError) {
        setError(`修订意见已发送，但更新批注状态失败：${outcome.markError}`);
        return;
      }
      setStatusOverrides((prev) => {
        let changed = false;
        const next = { ...prev };
        for (const id of sentIds) {
          if (next[id] === 'open') { delete next[id]; changed = true; }
        }
        if (changed) writeCommentStatusOverrides(session, productId, next);
        return changed ? next : prev;
      });
      if (!body.trim()) clearComposerDraft();
      else clearQuote();
      if (hasBackendOpen) await loadComments();
      store.showNotice(outcome.viaPlanApproval
        ? `已将 ${outcome.count} 条未解决批注交回计划修订`
        : `已将 ${outcome.count} 条未解决批注发给 Agent 修订`);
    } catch (err) {
      setError(errorInfo(err).message || '提交批注失败');
    } finally {
      setBusy('');
    }
  };

  const handleFillComposer = () => {
    if (!unresolvedComments.length || busy) return;
    const store = useStore.getState();
    const res = fillArtifactCommentsToComposer({
      comments: unresolvedComments,
      productMeta,
      composerApi: store.composerApi
    });
    if (!res.filled) {
      setError('当前无法填入对话输入框，请直接点击发送或稍后重试。');
      return;
    }
    if (!body.trim()) clearComposerDraft();
    else clearQuote();
    store.showNotice(res.deduplicated
      ? '未解决批注已在输入框中，已为你定位到输入框'
      : `已将 ${res.count} 条未解决批注填入输入框，可补充后发送`);
  };

  const handleInputKeyDown = (event: ReactKeyboardEvent<HTMLTextAreaElement | HTMLInputElement>) => {
    if (event.key === 'Escape' && !isImeComposing(event) && !composingRef.current) {
      event.stopPropagation();
      return;
    }
    if (shouldSubmitCommentOnKeyDown(event, composingRef.current)) {
      event.preventDefault();
      if (body.trim() && !busy) void handleAdd();
    }
  };

  let submitLabel = `打包 ${unresolvedComments.length} 条交回修订`;
  if (busy === 'submit') submitLabel = '正在发送…';
  else if (effectivePlanCallId) submitLabel = `交回 ${unresolvedComments.length} 条计划修订`;

  return (
    <section className="work-comments" aria-label="产物评审评论">
      <div className="work-comments-head">
        <div className="work-comments-title-group">
          <h3>审阅批注（{comments.length}）</h3>
          {unresolvedComments.length > 0 && <StatusPill size="sm" tone="warn">{unresolvedComments.length} 条未处理</StatusPill>}
          {comments.length > 0 && unresolvedComments.length === 0 && resolvedCount > 0 && (
            <StatusPill size="sm" tone="ok">全部已解决</StatusPill>
          )}
        </div>
        {unresolvedComments.length > 0 && (
          <div className="work-comments-batch-actions">
            <ActionButton size="sm" variant="secondary" label="填入输入框" disabled={Boolean(busy)} onClick={handleFillComposer} />
            <ActionButton size="sm" variant="primary" label={submitLabel} disabled={Boolean(busy)} onClick={() => { void handleSubmitToAgent(); }} />
          </div>
        )}
      </div>
      {error && <p className="work-error" role="alert">{error}</p>}
      <form className="work-comment-form" onSubmit={(event) => { event.preventDefault(); void handleAdd(); }}>
        {activeQuote && (
          <div className="work-comment-quote-chip" role="status" aria-label="已摘录正文片段">
            <span className="work-comment-quote-chip-label">已摘录</span>
            <span className="work-comment-quote-chip-text" title={activeQuote}>{activeQuote}</span>
            <ActionButton size="xs" variant="ghost" label="移除摘录" disabled={busy === 'add'} onClick={clearQuote} />
          </div>
        )}
        <input
          type="text"
          className="work-comment-anchor"
          aria-label="批注位置标注"
          placeholder="可选：章节或行号标注（如“第 2 节”或“第 42 行”）"
          value={effectiveAnchor}
          onChange={(event) => { setAnchor(event.target.value); setAnchorTouched(true); }}
          onCompositionStart={() => { composingRef.current = true; }}
          onCompositionEnd={() => { composingRef.current = false; }}
          onKeyDown={handleInputKeyDown}
          disabled={busy === 'add'}
        />
        <textarea
          className="work-comment-input"
          aria-label="批注修改意见"
          rows={2}
          placeholder={`写下修改意见（划选上方正文会自动摘录并定位，${submitShortcutHint} 快速提交）…`}
          value={body}
          onChange={(event) => setBody(event.target.value)}
          onCompositionStart={() => { composingRef.current = true; }}
          onCompositionEnd={() => { composingRef.current = false; }}
          onKeyDown={handleInputKeyDown}
          disabled={busy === 'add'}
        />
        <div className="work-comment-form-foot">
          <span className="work-comment-shortcut">{submitShortcutHint} 提交批注</span>
          <ActionButton
            size="sm"
            variant="secondary"
            label={busy === 'add' ? '保存中…' : '添加批注'}
            disabled={Boolean(busy) || !body.trim()}
            onClick={() => { void handleAdd(); }}
          />
        </div>
      </form>
      {comments.length > 0 && (
        <div className="work-comment-filters" role="tablist" aria-label="批注状态筛选">
          {([
            ['all', `全部 (${comments.length})`],
            ['open', `未处理 (${unresolvedComments.length})`],
            ['resolved', `已解决 (${resolvedCount})`]
          ] as const).map(([value, label]) => (
            <ActionButton
              key={value}
              role="tab"
              aria-selected={filter === value}
              size="xs"
              variant="subtle"
              className={`work-seg-btn${filter === value ? ' is-active' : ''}`}
              label={label}
              onClick={() => setFilter(value)}
            />
          ))}
        </div>
      )}
      {comments.length > 0 && visibleComments.length === 0 && <p className="work-hint">当前筛选下暂无批注。</p>}
      {visibleComments.length > 0 && (
        <ul className="work-comment-list">
          {visibleComments.map((item) => {
            const status = resolveCommentDisplayStatus(item, statusOverrides);
            const badge = displayStatusMeta(status);
            const lineNumber = parseCommentLineNumber(item.anchor);
            const canLocate = Boolean(onLocateComment && (item.quote || item.anchor));
            const locateLabel = lineNumber ? `定位到第 ${lineNumber} 行` : '定位原文';
            return (
              <li key={item.id} className={`work-comment-item is-${status}`}>
                <div className="work-comment-meta">
                  {item.anchor && <StatusPill size="sm" tone="info">{item.anchor}</StatusPill>}
                  <StatusPill size="sm" tone={badge.tone}>{badge.label}</StatusPill>
                  <small>{formatDateTime(item.createdAt)}</small>
                </div>
                {item.quote && <blockquote className="work-comment-quote">{item.quote}</blockquote>}
                <p className="work-comment-body">{item.body}</p>
                <div className="work-comment-item-actions">
                  {canLocate && (
                    <ActionButton size="xs" variant="ghost" label={locateLabel} disabled={Boolean(busy)} onClick={() => onLocateComment?.(item)} />
                  )}
                  <ActionButton
                    size="xs"
                    variant="ghost"
                    label={status === 'resolved' ? '标为未处理' : '标为已解决'}
                    disabled={Boolean(busy)}
                    onClick={() => handleToggleStatus(item)}
                  />
                  <ActionButton size="xs" variant="ghost" label="删除" disabled={Boolean(busy)} onClick={() => { void handleDelete(item.id); }} />
                </div>
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}

/** 实施计划产物顶部的审批操作条，复用统一审批通道且支持 Cmd/Ctrl+Enter 快速打回。 */
export function WorkPlanApprovalBar({
  session,
  productId,
  pendingPlanCallId,
  pendingPlanBusy,
  expanded = false,
  onToggleExpand
}: {
  session: string;
  productId: string;
  pendingPlanCallId: string;
  pendingPlanBusy: boolean;
  expanded?: boolean;
  onToggleExpand?: () => void;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [rejectReason, setRejectReason] = useState('');
  const composingRef = useRef(false);
  const shortcutHint = formatCommentSubmitShortcut();

  useEffect(() => {
    setRejectOpen(false);
    setRejectReason('');
  }, [productId]);

  const resolvePendingPlan = async (approved: boolean, reason?: string) => {
    if (pendingPlanBusy) return;
    const store = useStore.getState();
    const targetSession = store.sessionId === session ? undefined : session;
    const ok = await store.resolveApproval(pendingPlanCallId, approved, targetSession, reason?.trim() || undefined);
    if (ok) {
      setRejectOpen(false);
      setRejectReason('');
    }
  };

  return (
    <section className="work-plan-approval" aria-label="实施计划审批">
      <div className="work-plan-approval-head">
        <StatusPill size="sm" tone="warn">待确认计划</StatusPill>
        <span>计划已就绪，批准后将按此方案开始实施。</span>
      </div>
      <div className="work-toolbar-actions">
        <ActionButton size="sm" variant="primary" label={pendingPlanBusy ? '正在确认…' : '批准执行'} disabled={pendingPlanBusy} onClick={() => { void resolvePendingPlan(true); }} />
        <ActionButton size="sm" variant="secondary" label={rejectOpen ? '收起意见框' : '带修改意见打回'} disabled={pendingPlanBusy} onClick={() => setRejectOpen((open) => !open)} />
        {onToggleExpand && <ActionButton size="sm" variant="ghost" label={expanded ? '收起全文' : '展开全文'} onClick={onToggleExpand} />}
      </div>
      {rejectOpen && (
        <form className="work-plan-reject-form" onSubmit={(event) => { event.preventDefault(); void resolvePendingPlan(false, rejectReason); }}>
          <textarea
            rows={2}
            className="work-comment-input"
            aria-label="计划修改意见"
            placeholder={`写下需要调整的步骤、边界或验证方式（${shortcutHint} 提交，也可在下方逐条批注后打包交回）…`}
            value={rejectReason}
            onChange={(event) => setRejectReason(event.target.value)}
            onCompositionStart={() => { composingRef.current = true; }}
            onCompositionEnd={() => { composingRef.current = false; }}
            onKeyDown={(event) => {
              if (event.key === 'Escape' && !isImeComposing(event) && !composingRef.current) {
                event.preventDefault();
                event.stopPropagation();
                setRejectOpen(false);
                return;
              }
              if (shouldSubmitCommentOnKeyDown(event, composingRef.current)) {
                event.preventDefault();
                void resolvePendingPlan(false, rejectReason);
              }
            }}
            disabled={pendingPlanBusy}
          />
          <div className="work-toolbar-actions">
            <ActionButton type="submit" size="sm" variant="primary" label="提交修改意见" disabled={pendingPlanBusy} />
            <ActionButton size="sm" variant="ghost" label="取消" disabled={pendingPlanBusy} onClick={() => setRejectOpen(false)} />
          </div>
        </form>
      )}
    </section>
  );
}
