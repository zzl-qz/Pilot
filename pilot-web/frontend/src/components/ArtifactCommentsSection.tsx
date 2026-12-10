import { useCallback, useEffect, useState } from 'react';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { errorInfo } from '../lib/errors.js';
import { formatDateTime } from '../lib/date-format.js';
import type { ApiResults } from '../types/api.js';
import { ActionButton } from './ui/ActionButton.js';
import { StatusPill } from './ui/StatusPill.js';

type CommentItem = ApiResults['artifactComments'][number];

/** 结构化产物内联评论区：支持在计划、走查文档或任意成果上批注并一键回传 Agent 继续修改。 */
export function ArtifactCommentsSection({ session, productId }: { session: string; productId: string }) {
  const [comments, setComments] = useState<CommentItem[]>([]);
  const [anchor, setAnchor] = useState('');
  const [body, setBody] = useState('');
  const [busy, setBusy] = useState<'' | 'add' | 'submit' | string>('');
  const [error, setError] = useState('');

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
    void loadComments(controller.signal);
    return () => controller.abort();
  }, [loadComments]);

  const openComments = comments.filter((item) => item.status !== 'submitted');

  const handleAdd = async () => {
    const trimmed = body.trim();
    if (!trimmed || busy) return;
    setBusy('add');
    setError('');
    try {
      const quote = typeof window !== 'undefined' ? (window.getSelection()?.toString() || '').trim().slice(0, 300) : '';
      const created = await api.addArtifactComment(session, productId, {
        anchor: anchor.trim(),
        quote,
        body: trimmed
      });
      if (created) setComments((prev) => [...prev, created]);
      setAnchor('');
      setBody('');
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
      const res = await api.submitArtifactComments(session, productId);
      await loadComments();
      if (res?.prompt) {
        await useStore.getState().submitInput(res.prompt);
        useStore.getState().showNotice(`已将 ${res.count} 条产物评论发给 Agent 吸收修改`);
      }
    } catch (err) {
      setError(errorInfo(err).message || '提交评论失败');
    } finally {
      setBusy('');
    }
  };

  return (
    <section className="work-comments" aria-label="产物评审评论">
      <div className="work-toolbar">
        <h3>评审评论（{comments.length}）</h3>
        {openComments.length > 0 && (
          <ActionButton
            size="sm"
            variant="primary"
            label={busy === 'submit' ? '正在提交…' : `提交 ${openComments.length} 条评论给 Agent`}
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
          placeholder="直接在产物上写下修改意见（选中正文文本再提交会自动附带摘录）…"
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
