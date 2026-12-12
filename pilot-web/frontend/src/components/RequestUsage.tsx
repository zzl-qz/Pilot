import type { RequestReport, ContextStatus } from '../types/runtime.js';
import type { RunUsage } from '../types/thread.js';
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Button } from '@astryxdesign/core/Button';
import { IconButton } from '@astryxdesign/core/IconButton';
import { Badge } from '@astryxdesign/core/Badge';
import { Spinner } from '@astryxdesign/core/Spinner';
import { useStore } from '../store.js';
import { errorInfo } from '../lib/errors.js';
import { Icon } from './Icon.jsx';
import { formatTokens } from '../lib/context-usage.js';
import { cacheBreakdown, formatCache, formatCost, totalCost, requestContext, REQUEST_PURPOSES, groupRequests } from '../lib/request-usage.js';
import './request-usage.css';

const CHANGE_LABELS: Record<string, string> = { initial: '首次请求', append_only: '历史前缀保持一致', instructions_changed: '系统内容已变化',
  tools_changed: '工具定义已变化', history_changed: '历史已压缩或调整', model_changed: '模型已切换' };

export function RequestList({ reports = [] }: { reports?: RequestReport[] }) {
  if (!reports.length) return <p className="request-empty">还没有请求明细。后续模型请求会在这里记录。</p>;
  return <div className="request-groups">
    {groupRequests(reports).map(group => <details key={group.purpose} className="request-group" data-purpose={group.purpose}>
      <summary>
        <span className="request-group-title">{REQUEST_PURPOSES[group.purpose] || '其他'}请求 <span className="request-count">{group.reports.length} 次</span></span>
        {group.failed > 0 && <Badge className="request-failure" variant="error" label={group.failed + " 次失败"} />}
        <span className="request-cost">{group.pricedRequests ? `≈ ${totalCost(group)}${group.pricedRequests < group.reports.length ? ' · 部分有价' : ''}` : '未计价'}</span>
      </summary>
      {group.purpose === 'subagent' && <p className="request-note request-group-note">同一子智能体可多次请求模型，此处按请求计数。</p>}
      <RequestRows reports={group.reports} />
    </details>)}
  </div>;
}

function duration(ms: number | null | undefined) {
  return ms == null ? '—' : (ms / 1000).toFixed(2) + 's';
}

function RequestRows({ reports }: { reports: RequestReport[] }) {
  return <ol className="request-list">
    {[...reports].reverse().map((report, index) => <li key={report.id || index}>
      <details className="request-item">
        <summary><span className="request-number">第 {reports.length - index} 次</span><span className="request-identity" title={report.model}>{report.model || '模型未提供'}</span>
          {report.status === 'failed' && <Badge className="request-failure" variant="error" label="请求失败" />}
          <span className="request-cost">{report.cost?.total != null ? `≈ ${formatCost(report.cost.total, report.cost.currency)}` : ''}</span></summary>
        <dl className="request-values">
          <div><dt>输入 / 输出</dt><dd>{report.usage?.exact ? '' : '≈ '}{formatTokens(report.usage?.inputTokens)} / {formatTokens(report.usage?.outputTokens)} tokens</dd></div>
          <div><dt>缓存命中</dt><dd>{formatCache(report.usage)}{report.usage?.cacheReadObserved ? ` · ${formatTokens(report.usage.cachedInputTokens)} tokens` : ' · 端点未提供'}</dd></div>
          <div><dt>耗时 / 首段输出</dt><dd>{duration(report.durationMs)} / {duration(report.firstTokenMs)}</dd></div>
          {report.cost?.total != null && <>
            <div><dt>普通输入</dt><dd>{formatCost(report.cost.input, report.cost.currency)}</dd></div>
            <div><dt>缓存读取</dt><dd>{formatCost(report.cost.cachedInput, report.cost.currency)}</dd></div>
            <div><dt>缓存写入</dt><dd>{formatCost(report.cost.cacheWrite, report.cost.currency)}</dd></div>
            <div><dt>输出</dt><dd>{formatCost(report.cost.output, report.cost.currency)}</dd></div>
          </>}
        </dl>
        <p className="request-note">{report.cost?.note || '未计价'}{report.cost?.source ? ` · ${report.cost.source}` : ''}</p>
        <p className="request-note">{cacheBreakdown(report.usage)}</p>
        {report.prefix && <p className="request-note">请求结构：{CHANGE_LABELS[report.prefix.change || ''] || report.prefix.change}。实际缓存命中以端点用量为准。</p>}
      </details>
    </li>)}
  </ol>;
}

export function ContextUsagePanel({ status, report, reports, usage, compacting, onCompact, onClose, onSettings }: { status?: ContextStatus | null; report?: RequestReport | null; reports?: RequestReport[]; usage?: RunUsage | null; compacting?: boolean; onCompact: (focus?: string) => Promise<boolean> | void; onClose: () => void; onSettings: () => void }) {
  const [view, setView] = useState<'context' | 'requests'>('context');
  const [attempt, setAttempt] = useState(0);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [focus, setFocus] = useState('');
  const headingRef = useRef<HTMLHeadingElement>(null);
  const sessionId = useStore(state => state.sessionId);
  const refreshContext = useStore(state => state.refreshContext);
  useLayoutEffect(() => headingRef.current?.focus({ preventScroll: true }), []);
  useEffect(() => {
    if (!sessionId) return;
    let active = true;
    setLoading(true);
    setLoadError('');
    refreshContext({ strict: true })
      .catch(error => { if (active) setLoadError(errorInfo(error).message || '请重试。'); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [sessionId, refreshContext, attempt]);
  const context = requestContext(status, report);
  const latest = reports?.at(-1) || report;
  const details = usage?.details;
  const percent = context.percent;
  return <section className="request-usage-panel composer-flyout" id="context-menu" role="dialog" aria-labelledby="context-menu-title">
    <header className="request-panel-head">
      <h2 id="context-menu-title" tabIndex={-1} ref={headingRef}>上下文与请求用量</h2>
      <IconButton variant="ghost" size="sm" label="收起用量面板" icon={<Icon name="close" />} onClick={onClose} />
    </header>
    <div className="request-view-actions">
      <strong>{view === 'context' ? '上下文使用' : '请求明细'}</strong>
      <Button size="sm" variant="ghost" label={view === 'context' ? '查看请求明细' : '返回上下文'}
        onClick={() => setView(view === 'context' ? 'requests' : 'context')} />
    </div>
    {loading && <p className="request-note request-load" role="status"><Spinner size="sm" shade="subtle" aria-hidden="true" />正在刷新上下文…</p>}
    {loadError && <div className="request-load request-load-error">
      <p className="request-note" role="alert">上下文刷新失败。{loadError}</p>
      <Button size="sm" variant="ghost" label="重试" onClick={() => {
        headingRef.current?.focus({ preventScroll: true });
        setAttempt(value => value + 1);
      }} />
    </div>}
    {view === 'context' ? <>
      <div className="request-capacity"><span>{percent == null ? '预算未提供' : `${Math.round(percent)}% 已用`}</span>
        <span>{report?.context || status?.usedTokens != null ? '≈ ' + formatTokens(context.used) : '—'} / {formatTokens(context.limit)} tokens</span></div>
      <div className="context-composition-bar" role="img" aria-label={`上下文预算已用 ${percent == null ? '未知' : Math.round(percent) + '%'}`}>
        {context.parts.length ? context.parts.map(part => <span key={part.category} className={`context-part part-${part.category}`}
          title={`${part.label}：约 ${Number(part.tokens).toLocaleString()} tokens`}
          style={{ width: `${context.limit ? Number(part.tokens) / Math.max(context.limit, context.used || 0) * 100 : 0}%` }} />)
          : <span className="context-part part-conversation" style={{ width: `${percent || 0}%` }} />}
      </div>
      {context.parts.length ? <ul className="context-composition-list">{context.parts.map(part => <li key={part.category}>
        <span><i aria-hidden="true" className={`context-part part-${part.category}`} />{part.label}</span>
        <span title={`约 ${Number(part.tokens).toLocaleString()} tokens`}>{formatTokens(part.tokens)}</span>
      </li>)}</ul> : <p className="request-empty">尚无完整请求构成。发送任务后可查看系统提示、工具、规则和对话的占用。</p>}
      <p className="request-note">{context.fromRequest ? '最近一次主请求的组成，分项为文本估算。' : '当前仅显示已保存历史的估算。'}{context.attachments > 0 ? `含 ${context.attachments} 个媒体附件，媒体开销未计入分项。` : ''}厂商额外开销可能不同。</p>
      <dl className="request-overview">
        <div><dt>最近请求命中</dt><dd>{formatCache(latest?.usage)}</dd></div>
        <div><dt>最近请求费用</dt><dd>{latest?.cost?.total != null ? '≈ ' : ''}{formatCost(latest?.cost?.total, latest?.cost?.currency)}</dd></div>
        <div><dt>本轮缓存命中</dt><dd>{formatCache(details)}</dd></div>
        <div><dt>本轮费用</dt><dd>{(details?.pricedRequests || 0) > 0 ? '≈ ' : ''}{totalCost(details)}</dd></div>
      </dl>
      {Number(details?.observedCacheRequests) > 0 && <p className="request-note">{cacheBreakdown(details)}</p>}
      {details && details.requests > 0 && <p className="request-note">缓存数据 {details.observedCacheRequests}/{details.requests} 次 · 可计价 {details.pricedRequests}/{details.requests} 次{details.pricedRequests < details.requests ? '，费用合计不完整' : ''}</p>}
      {latest?.cost?.total == null && <Button size="sm" variant="ghost" className="request-price-link" label="配置当前模型单价" onClick={onSettings} />}
      <div className="request-compact-focus">
        <input type="text" maxLength={500} value={focus} disabled={!sessionId || compacting}
          aria-label="压缩重点保留提示"
          placeholder="可选：压缩时重点保留（如接口契约、已排除方案）"
          onChange={event => setFocus(event.target.value)} />
      </div>
      <div className="request-panel-foot"><span>{context.fromRequest ? '最近请求快照' : '历史消息'} · token 估算</span>
        <Button size="sm" label={compacting ? '正在压缩…' : '压缩上下文'}
          isLoading={compacting} isDisabled={!sessionId || status?.canCompact === false} onClick={async () => {
            const ok = await onCompact(focus);
            if (ok !== false) setFocus('');
          }} /></div>
    </> : <><p className="request-note">最近 {reports?.length || 0} 次请求，包含压缩与子代理。金额按各次请求使用的单价估算。</p><RequestList reports={reports} /></>}
  </section>;
}
