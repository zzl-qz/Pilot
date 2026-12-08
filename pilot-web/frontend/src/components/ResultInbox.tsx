import type * as S from '../types/server.js';
import { errorInfo } from '../lib/errors.js';
import { formatDateTime } from '../lib/date-format.js';
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Dialog } from '@astryxdesign/core/Dialog';
import { DropdownMenu } from '@astryxdesign/core/DropdownMenu';
import { SegmentedControl, SegmentedControlItem } from '@astryxdesign/core/SegmentedControl';
import { Banner } from '@astryxdesign/core/Banner';
import { supportsAnchoredLayers } from '../lib/theme.js';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { ResearchRecords } from './ResearchPanel.jsx';
import { verificationLabel, verificationHint, verificationTone, verificationNeedsRerun } from '../lib/verification/run.js';
import { reverifyPrompt } from '../lib/verification/products.js';
import { updateResultUnread } from '../lib/result-unread.js';
import { Icon } from './Icon.jsx';
import { MarkdownBody } from './MarkdownBody.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { EmptyState } from './ui/EmptyState.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill } from './ui/StatusPill.js';
import './results.css';

const labels: Record<string, string> = {
  COMPLETED: '执行结束',
  NEEDS_ATTENTION: '需要处理',
  AWAITING_REVIEW: '待验收',
  FAILED: '待处理',
  NEED_INPUT: '需要输入',
  BLOCKED: '遇到阻塞',
  BUDGET_LIMITED: '已达预算'
};

function formatResultTime(value?: string | number | null): string {
  if (value == null || value === '') return '';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleString();
}

// 与 results.css 断点一致：宽屏左右各自滚动，窄屏单栏整页滚动。
const NARROW = '(max-width: 900px)';

export default function ResultInbox() {
  const target = useStore(s => s.ui.resultTarget);
  return <InboxDialog target={target} />;
}

function InboxDialog({ target }: { target?: string | null }) {
  const ref = useRef<HTMLDialogElement>(null), alive = useRef(true), request = useRef(0), listRequest = useRef(0);
  const listInFlight = useRef(false);
  const bodyRef = useRef<HTMLDivElement>(null), detailRef = useRef<HTMLElement>(null), listRef = useRef<HTMLElement>(null);
  const rowRefs = useRef(new Map<string, HTMLButtonElement>()), lastRow = useRef<string | null>(null), listScroll = useRef(0);
  const [items, setItems] = useState<S.ResultInboxServiceItem[]>([]), [truncated, setTruncated] = useState(false), [loading, setLoading] = useState(true);
  const [selected, setSelected] = useState(target || null), [detail, setDetail] = useState<S.ResultInboxServiceDetail | null>(null), [detailLoading, setDetailLoading] = useState(false);
  const [reload, setReload] = useState(0);
  const [listError, setListError] = useState(''), [hasLoaded, setHasLoaded] = useState(false);
  const [filter, setFilter] = useState('pending'), [error, setError] = useState(''), [busy, setBusy] = useState(false), [preview, setPreview] = useState<S.GitWorktreesPreview | null>(null), [diff, setDiff] = useState<string | null>(null);
  const listScroller = () => window.matchMedia(NARROW).matches ? bodyRef.current : listRef.current;
  const close = () => useStore.getState().setUi({ resultsOpen: false, resultTarget: null });

  const refresh = useCallback(async (background = false) => {
    // 慢连接下不让每轮轮询使上一轮失效；主动读取仍可取代旧响应。
    if (background && listInFlight.current) return;
    listInFlight.current = true;
    const token = ++listRequest.current;
    if (!background) setLoading(true);
    try {
      const data = required(await api.results());
      if (alive.current && token === listRequest.current) {
        const rows = data.items || []; setItems(rows); setTruncated(!!data.truncated); updateResultUnread(rows);
        setHasLoaded(true); setListError('');
      }
    } catch (e) {
      if (alive.current && token === listRequest.current) setListError(`读取结果失败：${errorInfo(e).message}`);
    } finally { if (alive.current && token === listRequest.current) { listInFlight.current = false; setLoading(false); } }
  }, []);

  useEffect(() => {
    alive.current = true; refresh();
    const timer = setInterval(() => { void refresh(true); }, 15000);
    return () => { alive.current = false; request.current++; listRequest.current++; clearInterval(timer); };
  }, [refresh]);

  useLayoutEffect(() => {
    if (selected) {
      detailRef.current?.focus({ preventScroll: true });
      // 换一条结果从顶部读：宽屏滚详情那一栏，窄屏滚整页。
      const top = window.matchMedia(NARROW).matches ? bodyRef.current : detailRef.current;
      if (top) top.scrollTop = 0;
    } else if (lastRow.current) {
      const destination = rowRefs.current.get(lastRow.current)
        || ref.current?.querySelector<HTMLButtonElement>('[role="radio"][aria-checked="true"]');
      destination?.focus({ preventScroll: true });
      const list = listScroller();
      if (list) list.scrollTop = listScroll.current;
      lastRow.current = null;
    }
  }, [selected]);

  useEffect(() => {
    const token = ++request.current; setDetail(null); setPreview(null); setDiff(null); setError(''); setDetailLoading(!!selected);
    if (selected) (async () => {
      try {
        const data = required(await api.result(selected)); if (!alive.current || token !== request.current) return;
        if (!data.item.read) data.item = required(await api.resultReceipt(selected, { revision: data.item.revision, action: 'read' }));
        if (!alive.current || token !== request.current) return;
        setDetail(data); await refresh();
      } catch (e) { if (alive.current && token === request.current) setError(errorInfo(e).message || '操作失败'); }
      finally { if (alive.current && token === request.current) setDetailLoading(false); }
    })();
  }, [selected, refresh, reload]);

  async function act(fn: (current: () => boolean) => Promise<void>) {
    const token = request.current; setBusy(true); setError('');
    try { await fn(() => alive.current && token === request.current); }
    catch (e) { if (alive.current && token === request.current) setError(errorInfo(e).message || '操作失败'); }
    finally { if (alive.current) setBusy(false); }
  }

  const item = detail?.item;
  const visible = items.filter(i => matchesResultFilter(filter, i));
  const unreadItems = items.filter((entry) => !entry.read);

  async function receipt(action: string) {
    if (!item) return;
    await act(async current => { const updated = required(await api.resultReceipt(item.id, { revision: item.revision, action })); if (current()) { setDetail(d => d && ({ ...d, item: updated })); await refresh(); } });
  }

  async function markAllRead() {
    if (!unreadItems.length) return;
    await act(async () => {
      await Promise.allSettled(unreadItems.map((entry) => api.resultReceipt(entry.id, { revision: entry.revision, action: 'read' })));
      await refresh();
    });
  }

  const openNotifications = () => { close(); useStore.getState().setUi({ notificationsOpen: true }); };
  const gotoSection = (key: string) => {
    const section = detailRef.current?.querySelector<HTMLElement>(`#result-${key}`);
    // 宽屏滚动详情那一栏，窄屏滚动整页；两者都只在自己内部移动。
    const box = window.matchMedia(NARROW).matches ? bodyRef.current : detailRef.current;
    if (section && box) box.scrollTop += section.getBoundingClientRect().top - box.getBoundingClientRect().top - 20;
  };

  return <Dialog ref={ref} isOpen onOpenChange={next => { if (!next) close(); }} purpose="form" width={1120} maxHeight="calc(100dvh - 48px)" padding={0} className="results-dialog" aria-labelledby="results-title" onKeyDown={e => e.stopPropagation()}>
    <header className="results-header">
      <div><h1 id="results-title">任务收件箱</h1><p>核对执行结果与验证依据，再标记已处理。</p></div>
      <IconActionButton label="关闭任务收件箱" icon={<Icon name="close" />} size="md" variant="ghost" className="results-close" onClick={close} />
    </header>
    <div ref={bodyRef} className="results-body">
    <div className="results-toolbar">
      <SegmentedControl label="结果筛选" value={filter} isDisabled={busy} onChange={value => { lastRow.current = null; setFilter(value); setSelected(null); }}>
        {[["pending", "待处理"], ["unread", "未读"], ["all", "全部"], ["handled", "已处理"]].map(([value, label]) => <SegmentedControlItem key={value} value={value} label={label} />)}
      </SegmentedControl>
      <div className="results-actions">
        <ActionButton
          variant="ghost"
          size="sm"
          label="全部标为已读"
          disabled={busy || loading || unreadItems.length === 0}
          onClick={() => { void markAllRead(); }}
        />
        {supportsAnchoredLayers() ? <DropdownMenu button={{ label: '结果操作', variant: 'secondary', isDisabled: busy || loading }} menuWidth={180} alignment="end" items={[
          { label: '刷新结果', onClick: () => { void refresh(); } },
          { label: '通知与投递', onClick: openNotifications }
        ]} /> : <>
          <ActionButton variant="secondary" label="刷新结果" disabled={busy || loading} onClick={() => { void refresh(); }} />
          <ActionButton variant="secondary" label="通知与投递" onClick={openNotifications} />
        </>}
      </div>
    </div>
    <p className="results-count" role="status">{formatResultsCount(loading, hasLoaded, listError, visible.length)}</p>
    {listError && <Banner className="results-error" status="error" role="alert" title={listError} description={hasLoaded ? '当前显示上次成功读取的结果。' : '连接恢复后重新加载。'} endContent={<ActionButton variant="secondary" size="sm" label="重新加载结果" disabled={busy || loading} onClick={() => { void refresh(); }} />} />}
    {error && <Banner className="results-error" status="error" role="alert" title={error} endContent={<ActionButton variant="secondary" size="sm" label="重新加载详情" disabled={busy} onClick={() => { setError(''); setReload(v => v + 1); }} />} />}
    {truncated && <p className="results-note">仅展示最近 500 条结果；更早记录可在原对话查看。</p>}
    <div className={`results-layout${selected ? ' has-detail' : ''}`}>
      <section ref={listRef} className="results-list" aria-label="结果列表" aria-busy={loading}>
        {hasLoaded && !loading && !listError && !visible.length && (
          <EmptyState
            borderless
            title={`暂无${RESULT_FILTER_EMPTY_LABELS[filter] ?? ''}结果`}
            description={filter === 'all' ? '任务完成或需要处理时，结果会显示在这里。' : '可以切换到全部查看其他结果。'}
          />
        )}
        {visible.map(row => {
          const stateLabel = row.handled ? '已处理' : labels[row.state] || row.state || '待查看';
          const timeText = formatResultTime(row.at);
          const cardLabel = `${!row.read ? '未读 ' : ''}${row.title || '未命名任务'} · ${stateLabel}`;
          return (
            <ActionButton
              key={row.id}
              ref={node => { if (node) rowRefs.current.set(row.id, node); else rowRefs.current.delete(row.id); }}
              variant="ghost"
              className={`result-card${row.id === selected ? ' is-selected' : ''}`}
              label={cardLabel}
              disabled={busy}
              aria-pressed={row.id === selected}
              onClick={() => {
                lastRow.current = row.id;
                listScroll.current = listScroller()?.scrollTop || 0;
                setSelected(row.id);
              }}
            >
              <span className="result-card-head">
                <strong className="result-card-title">{!row.read && <span className="result-unread" aria-label="未读" />}{row.title || '未命名任务'}</strong>
                <StatusPill size="sm" tone={row.state === 'NEEDS_ATTENTION' && !row.handled ? 'warn' : 'neutral'}>{stateLabel}</StatusPill>
              </span>
              <small className="result-card-summary">{resultSummary(row.summary) || '暂无摘要'}</small>
              <small className="result-card-meta">{row.source === 'SCHEDULE' ? '定时任务' : '对话任务'}{timeText ? ` · ${timeText}` : ''}</small>
            </ActionButton>
          );
        })}
      </section>
      {selected && <section ref={detailRef} className="result-detail" tabIndex={-1} aria-label="结果详情" aria-busy={detailLoading}>
        <ActionButton className="results-back" label="返回结果列表" variant="ghost" disabled={busy} onClick={() => { lastRow.current = selected; setSelected(null); }} />
        {detailLoading && <p role="status">正在读取详情…</p>}
        {item && detail && (() => {
          const hasChangesSection = item.changedFiles.length > 0 || diff !== null;
          const hasResearchSection = Boolean(detail.research?.length);
          const sectionLinks: [string, string][] = [
            ['verification', '验收'],
            ...(hasChangesSection ? [['changes', '改动'] as [string, string]] : []),
            ...(item.workspace ? [['workspace', '工作区'] as [string, string]] : []),
            ...(hasResearchSection ? [['research', '开源参考'] as [string, string]] : [])
          ];
          return <><h2>{item.title || '未命名任务'}</h2><p>{labels[item.state] || item.state} · {item.handled ? '已处理' : '待处理'}</p><div className="result-summary"><MarkdownBody text={item.summary || '暂无摘要，请打开执行对话查看。'} /></div>
            {sectionLinks.length > 1 && (
              <nav className="result-sections" aria-label="结果内容导航">{sectionLinks.map(([key, text]) => <ActionButton key={key} size="sm" label={text} variant="ghost" onClick={() => gotoSection(key)} />)}</nav>
            )}
            <h3 id="result-verification">验收与验证</h3><p data-verification-phase={detail.verification} data-verification-tone={verificationTone(detail.verification)}><span className="result-verification-badge">{verificationLabel(detail.verification)}</span>{verificationHint(detail.verification) && <span className="results-note">{verificationHint(detail.verification)}</span>}</p>
            {verificationNeedsRerun(detail.verification) && <ActionButton size="sm" variant="secondary" label="重新验证" disabled={busy} onClick={() => act(async () => { await useStore.getState().activate(item.sessionId); await useStore.getState().submitInput(reverifyPrompt(verificationHint(detail.verification))); close(); })} />}
            {detail.verificationDetail && <p className="results-note">{detail.verificationDetail}</p>}
            {!!detail.acceptance?.length && <ul>{detail.acceptance.map((a, i) => <li key={i}>{a.checked ? '已满足' : '待核对'} · {a.text}{a.evidence && <small>{a.evidence}</small>}</li>)}</ul>}
            {!!item.checks.length && <ResultList title="记录的验证项" rows={item.checks} />}
            {!!item.openSteps.length && <ResultList title="未完成事项" rows={item.openSteps} />}
            <div className="results-actions result-receipt-actions">
              <ActionButton label={item.handled ? '重新打开' : '标记已处理'} variant={preview ? 'secondary' : 'primary'} disabled={busy} onClick={() => receipt(item.handled ? 'reopen' : 'handle')} />
              <ActionButton variant="secondary" label={item.read ? '标记未读' : '标记已读'} disabled={busy} onClick={() => receipt(item.read ? 'unread' : 'read')} />
              <ActionButton variant="secondary" label="打开执行对话" disabled={busy} onClick={() => act(async () => { await useStore.getState().activate(item.sessionId); close(); })} />
            </div>
            {hasChangesSection && <><h3 id="result-changes">文件改动</h3><ResultList rows={item.changedFiles} /></>}
            {item.runId && hasChangesSection && <ActionButton variant="secondary" disabled={busy} onClick={() => act(async current => { const data = required(await api.runChanges(item.runId)); if (current()) setDiff((data.files || []).map(f => f.diff || '').join('\n') || '没有可用的运行差异。'); })} label="查看本次运行差异" />}
            {diff !== null && <pre className="result-diff" tabIndex={0} aria-label="运行差异">{diff}</pre>}
            {item.workspace && <><h3 id="result-workspace">执行工作区</h3><dl><dt>{item.workspace.mode === 'ISOLATED' ? '独立工作区' : '原目录执行'}</dt><dd>{item.workspace.path || '默认工作区'}</dd>{item.workspace.mode === 'ISOLATED' && <><dt>交回目录</dt><dd>{item.workspace.base}</dd><dt>创建基线</dt><dd>{item.workspace.commit}</dd></>}</dl>
              {item.workspace.handedOffAt ? <p role="status">已于 {formatDateTime(item.workspace.handedOffAt, { fallback: item.workspace.handedOffAt })} 交回；执行目录仍保留。</p> : item.workspace.mode === 'ISOLATED' && <ActionButton variant="secondary" disabled={busy} onClick={() => act(async current => { setPreview(null); const data = await api.scheduleHandoffPreview(item.scheduleId); if (current()) setPreview(data); })} label="预览交回改动" />}
            </>}
            {preview && <div className="result-handoff"><h3>交回预览 · {preview.files.length} 个文件</h3><p>包含从创建基线开始的全部改动。交回到：{preview.base}</p><ResultList rows={preview.files} />{preview.conflict && <p role="alert">{preview.conflict}</p>}{preview.truncated && <p>差异超过展示上限；请在独立工作区查看完整内容。</p>}<pre className="result-diff" tabIndex={0} aria-label="交回差异">{preview.diff || '没有需要交回的改动。'}</pre><ActionButton variant="primary" disabled={busy || !!preview.conflict || !preview.files.length} onClick={() => act(async current => { const revision = preview.revision; setPreview(null); await api.scheduleHandoff(item.scheduleId, { revision }); if (current()) { setDetail(await api.result(item.id)); await refresh(); } })} label="交回原目录" /></div>}
            {hasResearchSection && <><h3 id="result-research">开源参考</h3><ResearchRecords records={detail.research} /></>}
          </>;
        })()}
      </section>}
    </div>
    </div>
  </Dialog>;
}

const RESULT_FILTER_EMPTY_LABELS: Record<string, string> = {
  handled: '已处理',
  unread: '未读',
  pending: '待处理',
};

function matchesResultFilter(filter: string, item: { handled?: boolean; read?: boolean }): boolean {
  if (filter === 'all') return true;
  if (filter === 'pending') return !item.handled;
  if (filter === 'unread') return !item.read && !item.handled;
  return Boolean(item.handled);
}

function formatResultsCount(loading: boolean, hasLoaded: boolean, listError: string, count: number): string {
  if (loading) return hasLoaded ? '正在刷新结果…' : '正在读取结果…';
  if (!hasLoaded) return '结果尚未读取成功';
  return `${listError ? '上次读取到 ' : ''}${count} 条结果`;
}

function ResultList({ title, rows = [], empty }: { title?: string; rows?: string[]; empty?: string }) {
  if (rows.length) {
    return <>{title && <h4>{title}</h4>}<ul>{rows.map((row, i) => <li key={i}>{row}</li>)}</ul></>;
  }
  return <>{title && <h4>{title}</h4>}{empty ? <p>{empty}</p> : null}</>;
}

function resultSummary(value?: string | null) {
  return (value || '').replace(/^\s{0,3}#{1,6}\s+/gm, '').replace(/\*\*([^*\n]+)\*\*/g, '$1')
    .replace(/(^|[\s(（【"'“])__([^_\n]+)__(?=$|[\s.,;:!?）)】"'”])/g, '$1$2')
    .replace(/\*([^*\n]+)\*/g, '$1')
    .replace(/(^|[\s(（【"'“])_([^_\n]+)_(?=$|[\s.,;:!?）)】"'”])/g, '$1$2')
    .replace(/~~([^~\n]+)~~/g, '$1').replace(/`+/g, '').replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/\s+/g, ' ').trim();
}

function required<T>(value: T | null): T { if (value === null) throw new Error('服务端返回空结果，请重新加载'); return value; }
