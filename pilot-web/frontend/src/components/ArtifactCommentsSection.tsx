import { useCallback, useEffect, useState } from 'react';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { errorInfo } from '../lib/errors.js';
import { formatDateTime } from '../lib/date-format.js';
import type { ApiResults } from '../types/api.js';
import type { StoreState } from '../types/store.js';
import { ActionButton } from './ui/ActionButton.js';
import { StatusPill } from './ui/StatusPill.js';

type CommentItem = ApiResults['artifactComments'][number];

export interface ArtifactCommentProductMeta {
  title?: string | null;
  kind?: string | null;
  filename?: string | null;
}

interface ArtifactCommentsSectionProps {
  session: string;
  productId: string;
  productMeta?: ArtifactCommentProductMeta | null;
  pendingQuote?: string;
  onClearPendingQuote?: () => void;
  pendingPlanCallId?: string | null;
}

/** 查找指定会话当前待处理的计划审批（兼容当前会话与全局挂起列表）。 */
export function findPendingPlanApproval(
  state: Pick<StoreState, 'sessionId' | 'pendingApprovals' | 'globalPendingApprovals'>,
  session: string
): { callId: string; busy: boolean } | null {
  if (state.sessionId === session) {
    for (const item of Object.values(state.pendingApprovals || {})) {
      const name = item.name || (item as { tool?: string }).tool || '';
      if (name === 'request_plan_approval' && item.callId) {
        return { callId: item.callId, busy: Boolean(item.busy) };
      }
    }
  }
  const globalMatch = (state.globalPendingApprovals || []).find(
    (item) => item.sessionId === session && item.toolName === 'request_plan_approval' && item.callId
  );
  return globalMatch ? { callId: globalMatch.callId, busy: false } : null;
}

function commentKindLabel(kind: string | null | undefined): string {
  if (kind === 'implementation_plan' || kind === 'plan') return '实施计划';
  if (kind === 'walkthrough') return '走查文档';
  if (kind === 'task_list') return '任务清单';
  return '交付成果';
}

/** 在真正投递前先汇编结构化评论提示词，确保投递失败时不提前把评论标成 submitted。 */
export function buildArtifactCommentsPrompt(
  comments: readonly Pick<CommentItem, 'anchor' | 'quote' | 'body'>[],
  productMeta?: ArtifactCommentProductMeta | null
): string {
  const title = String(productMeta?.title || '').trim() || '当前产物';
  const kind = commentKindLabel(productMeta?.kind);
  const filename = String(productMeta?.filename || '').trim();
  const filePart = filename ? `，文件：${filename}` : '';
  const lines = [
    `请根据我对产物《${title}》（类型：${kind}${filePart}）的以下 ${comments.length} 条评审评论吸收修改并继续推进：`,
    ''
  ];
  comments.forEach((item, index) => {
    const anchor = String(item.anchor || '').trim();
    const prefix = anchor ? `【位置：${anchor}】` : '';
    lines.push(`${index + 1}. ${prefix}${String(item.body || '').trim()}`);
    const quote = String(item.quote || '').replace(/\r?\n/g, ' ').trim();
    if (quote) lines.push(`   > 原文摘录：${quote}`);
  });
  lines.push('', '请在修改并验证完成后，同步更新对应计划或走查产物并说明改动要点。');
  return lines.join('\n').trim();
}

/** 投递待提交评论：若有挂起计划审批则直连驳回该审批，否则发往对话输入；仅在投递成功后才回调持久化标记 submitted。 */
export async function deliverArtifactComments({
  session,
  currentSessionId,
  pendingPlanCallId,
  comments,
  productMeta,
  resolveApproval,
  submitInput,
  markSubmitted
}: {
  session: string;
  currentSessionId: string | null;
  pendingPlanCallId: string | null;
  comments: readonly Pick<CommentItem, 'anchor' | 'quote' | 'body'>[];
  productMeta?: ArtifactCommentProductMeta | null;
  resolveApproval: (callId: string, approved: boolean, sessionId?: string, reason?: string) => Promise<boolean>;
  submitInput: (text: string) => Promise<boolean>;
  markSubmitted: () => Promise<{ count?: number } | null | undefined>;
}): Promise<{ delivered: boolean; count: number; viaPlanApproval: boolean; markError?: string }> {
  const prompt = buildArtifactCommentsPrompt(comments, productMeta);
  const viaPlanApproval = Boolean(pendingPlanCallId);
  const delivered = pendingPlanCallId
    ? await resolveApproval(pendingPlanCallId, false, currentSessionId === session ? undefined : session, prompt)
    : await submitInput(prompt);
  if (!delivered) {
    return { delivered: false, count: 0, viaPlanApproval };
  }
  try {
    const res = await markSubmitted();
    return { delivered: true, count: res?.count ?? comments.length, viaPlanApproval };
  } catch (err) {
    return {
      delivered: true,
      count: comments.length,
      viaPlanApproval,
      markError: errorInfo(err).message || '请刷新重试'
    };
  }
}

/** 结构化产物内联评论区：支持在计划、走查文档或任意成果上批注并一键回传 Agent 或当前计划审批。 */
export function ArtifactCommentsSection({
  session,
  productId,
  productMeta,
  pendingQuote = '',
  onClearPendingQuote,
  pendingPlanCallId
}: ArtifactCommentsSectionProps) {
  const [comments, setComments] = useState<CommentItem[]>([]);
  const [anchor, setAnchor] = useState('');
  const [body, setBody] = useState('');
  const [localQuote, setLocalQuote] = useState('');
  const [busy, setBusy] = useState<'' | 'add' | 'submit' | string>('');
  const [error, setError] = useState('');
  const storePlanCallId = useStore((state) => findPendingPlanApproval(state, session)?.callId ?? null);
  const effectivePlanCallId = pendingPlanCallId !== undefined ? pendingPlanCallId : storePlanCallId;
  const activeQuote = (pendingQuote || localQuote).trim();

  const loadComments = useCallback(async (signal?: AbortSignal) => {
    try {
      const list = await api.artifactComments(session, productId, signal);
      if (!signal?.aborted) setComments(Array.isArray(list) ? list : []);
    } catch (err) {
      if (!signal?.aborted) setError(errorInfo(err).message || '加载评论失败');
    }
  }, [session, productId]);

  useEffect(() => {
    const controller = new AbortController();
    setError('');
    setLocalQuote('');
    void loadComments(controller.signal);
    return () => controller.abort();
  }, [loadComments]);

  const clearQuote = useCallback(() => {
    setLocalQuote('');
    onClearPendingQuote?.();
  }, [onClearPendingQuote]);

  const openComments = comments.filter((item) => item.status !== 'submitted');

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
        anchor: anchor.trim(),
        quote,
        body: trimmed
      });
      if (created) setComments((prev) => [...prev, created]);
      setAnchor('');
      setBody('');
      clearQuote();
    } catch (err) {
      setError(errorInfo(err).message || '添加评论失败');
    } finally {
      setBusy('');
    }
  };

  const handleDelete = async (commentId: string) => {
    if (busy) return;
    setBusy(commentId);
    setError('');
    try {
      await api.deleteArtifactComment(session, productId, commentId);
      setComments((prev) => prev.filter((item) => item.id !== commentId));
    } catch (err) {
      setError(errorInfo(err).message || '删除评论失败');
    } finally {
      setBusy('');
    }
  };

  const handleSubmitToAgent = async () => {
    if (!openComments.length || busy) return;
    setBusy('submit');
    setError('');
    try {
      const store = useStore.getState();
      const planCallId = effectivePlanCallId ?? findPendingPlanApproval(store, session)?.callId ?? null;
      const outcome = await deliverArtifactComments({
        session,
        currentSessionId: store.sessionId,
        pendingPlanCallId: planCallId,
        comments: openComments,
        productMeta,
        resolveApproval: store.resolveApproval,
        submitInput: store.submitInput,
        markSubmitted: () => api.submitArtifactComments(session, productId)
      });
      if (!outcome.delivered) {
        setError(outcome.viaPlanApproval
          ? '未能回传计划修订意见，评论已保留为待提交状态，请重试。'
          : '未能将评论发送给 Agent，评论已保留为待提交状态，请重试。');
        return;
      }
      if (outcome.markError) {
        setError(`意见已发送，但更新评论状态失败：${outcome.markError}`);
        return;
      }
      await loadComments();
      store.showNotice(outcome.viaPlanApproval
        ? `已将 ${outcome.count} 条修订意见提交给当前计划审批`
        : `已将 ${outcome.count} 条产物评论发给 Agent 吸收修改`);
    } catch (err) {
      setError(errorInfo(err).message || '提交评论失败');
    } finally {
      setBusy('');
    }
  };

  let submitLabel = `提交 ${openComments.length} 条评论给 Agent`;
  if (busy === 'submit') {
    submitLabel = '正在提交…';
  } else if (effectivePlanCallId) {
    submitLabel = `提交 ${openComments.length} 条计划修订意见`;
  }

  return (
    <section className="work-comments" aria-label="产物评审评论">
      <div className="work-toolbar">
        <h3>评审评论（{comments.length}）</h3>
        {openComments.length > 0 && (
          <ActionButton
            size="sm"
            variant="primary"
            label={submitLabel}
            disabled={Boolean(busy)}
            onClick={() => { void handleSubmitToAgent(); }}
          />
        )}
      </div>
      {error && <p className="work-error" role="alert">{error}</p>}
      <form
        className="work-comment-form"
        onSubmit={(event) => {
          event.preventDefault();
          void handleAdd();
        }}
      >
        {activeQuote && (
          <div className="work-comment-quote-chip" role="status" aria-label="已摘录正文片段">
            <span className="work-comment-quote-chip-label">已摘录</span>
            <span className="work-comment-quote-chip-text" title={activeQuote}>{activeQuote}</span>
            <ActionButton
              size="xs"
              variant="ghost"
              label="移除摘录"
              disabled={busy === 'add'}
              onClick={clearQuote}
            />
          </div>
        )}
        <input
          type="text"
          className="work-comment-anchor"
          placeholder="可选：章节或行号标注（如“第 2 节 / 数据库设计”）"
          value={anchor}
          onChange={(event) => setAnchor(event.target.value)}
          disabled={busy === 'add'}
        />
        <textarea
          className="work-comment-input"
          rows={2}
          placeholder="直接在产物上写下修改意见（划选上方正文会自动保留摘录）…"
          value={body}
          onChange={(event) => setBody(event.target.value)}
          disabled={busy === 'add'}
        />
        <div className="work-toolbar-actions">
          <ActionButton
            size="sm"
            variant="secondary"
            label={busy === 'add' ? '保存中…' : '添加评论'}
            disabled={Boolean(busy) || !body.trim()}
            onClick={() => { void handleAdd(); }}
          />
        </div>
      </form>
      {comments.length > 0 && (
        <ul className="work-comment-list">
          {comments.map((item) => (
            <li key={item.id} className={`work-comment-item is-${item.status}`}>
              <div className="work-comment-meta">
                {item.anchor && <StatusPill size="sm" tone="info">{item.anchor}</StatusPill>}
                <StatusPill size="sm" tone={item.status === 'submitted' ? 'ok' : 'warn'}>
                  {item.status === 'submitted' ? '已发给 Agent' : '待提交'}
                </StatusPill>
                <small>{formatDateTime(item.createdAt)}</small>
                <ActionButton
                  size="xs"
                  variant="ghost"
                  label="删除"
                  disabled={Boolean(busy)}
                  onClick={() => { void handleDelete(item.id); }}
                />
              </div>
              {item.quote && <blockquote className="work-comment-quote">{item.quote}</blockquote>}
              <p className="work-comment-body">{item.body}</p>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

/** 实施计划产物顶部的审批操作条，复用统一审批通道。 */
export function WorkPlanApprovalBar({ session, productId, pendingPlanCallId, pendingPlanBusy }: {
  session: string;
  productId: string;
  pendingPlanCallId: string;
  pendingPlanBusy: boolean;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [rejectReason, setRejectReason] = useState('');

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
        <StatusPill size="sm" tone="warn">等待审批</StatusPill>
        <span>当前实施计划正等待你确认，批准后将解锁代码修改工具并开始编码。</span>
      </div>
      <div className="work-toolbar-actions">
        <ActionButton
          size="sm"
          variant="primary"
          label={pendingPlanBusy ? '正在确认…' : '批准并开始编码'}
          disabled={pendingPlanBusy}
          onClick={() => { void resolvePendingPlan(true); }}
        />
        <ActionButton
          size="sm"
          variant="secondary"
          label={rejectOpen ? '收起意见框' : '驳回并提出意见'}
          disabled={pendingPlanBusy}
          onClick={() => setRejectOpen((open) => !open)}
        />
      </div>
      {rejectOpen && (
        <form
          className="work-plan-reject-form"
          onSubmit={(event) => {
            event.preventDefault();
            void resolvePendingPlan(false, rejectReason);
          }}
        >
          <textarea
            rows={2}
            className="work-comment-input"
            placeholder="说明需要调整的步骤、边界或验证方式（也可在下方添加分段评论后一键提交）…"
            value={rejectReason}
            onChange={(event) => setRejectReason(event.target.value)}
            disabled={pendingPlanBusy}
          />
          <div className="work-toolbar-actions">
            <ActionButton
              type="submit"
              size="sm"
              variant="primary"
              label="提交修订意见"
              disabled={pendingPlanBusy}
            />
            <ActionButton
              size="sm"
              variant="ghost"
              label="取消"
              disabled={pendingPlanBusy}
              onClick={() => setRejectOpen(false)}
            />
          </div>
        </form>
      )}
    </section>
  );
}
