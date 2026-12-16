import { useCallback, useEffect, useRef, useState } from 'react';
import { fetchSessionE2eReport } from '../../lib/coordination/e2e-report.js';
import { formatDateTime } from '../../lib/date-format.js';
import type { E2eReportPayload } from '../../types/coordination.js';
import { MarkdownBody } from '../MarkdownBody.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import './E2eReportPanel.css';

interface E2eReportPanelProps {
  sessionId: string | null;
  refreshToken?: number;
  initialReport?: E2eReportPayload | null;
  initialExpanded?: boolean;
  disableAutoFetch?: boolean;
}

/**
 * 检查器概览中的 E2E 验收报告直览卡片：
 * 当服务端返回 available === true 时呈现通过/失败状态、统计计数、更新时间与可折叠报告正文；
 * 当不可用（或 404 / 网络异常降级）时不占用版面空间。
 */
export function E2eReportPanel({
  sessionId,
  refreshToken = 0,
  initialReport = null,
  initialExpanded = false,
  disableAutoFetch = false
}: E2eReportPanelProps) {
  const [report, setReport] = useState<E2eReportPayload | null>(initialReport);
  const [loading, setLoading] = useState(false);
  const [expanded, setExpanded] = useState(initialExpanded);
  const requestSeq = useRef(0);
  const prevSessionId = useRef(sessionId);

  const load = useCallback(async (targetSessionId: string) => {
    const seq = ++requestSeq.current;
    setLoading(true);
    try {
      const next = await fetchSessionE2eReport(targetSessionId);
      if (seq !== requestSeq.current) return;
      setReport(next);
    } finally {
      if (seq === requestSeq.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (prevSessionId.current === sessionId) return;
    prevSessionId.current = sessionId;
    setExpanded(false);
  }, [sessionId]);

  useEffect(() => {
    if (disableAutoFetch) return;
    if (!sessionId) {
      requestSeq.current++;
      setReport(null);
      setLoading(false);
      return;
    }
    void load(sessionId);
  }, [sessionId, refreshToken, disableAutoFetch, load]);

  if (!sessionId || !report || !report.available) {
    return null;
  }

  const updatedLabel = formatDateTime(report.updatedAt, { fallback: '时间未记录' });
  const hasDetails = report.markdown.trim().length > 0;
  const cardClass = report.passed ? 'e2e-report-card is-passed' : 'e2e-report-card is-failed';

  return (
    <section className={cardClass} data-testid="e2e-report-panel" aria-label="E2E 验收报告">
      <div className="e2e-report-head">
        <div className="e2e-report-title-group">
          <h4>E2E 验收报告</h4>
          <StatusPill size="sm" dot tone={report.passed ? 'ok' : 'danger'}>
            {report.passed ? '通过' : '未通过'}
          </StatusPill>
          <StatusPill size="sm" mono tone="neutral">
            {report.passedCount} / {report.totalCount}
          </StatusPill>
          {report.failedCount > 0 && (
            <StatusPill size="sm" mono tone="danger">
              失败 {report.failedCount}
            </StatusPill>
          )}
        </div>
        <div className="e2e-report-actions">
          {hasDetails && (
            <ActionButton
              size="xs"
              variant="secondary"
              label={expanded ? '收起详情' : '展开详情'}
              aria-expanded={expanded}
              onClick={() => setExpanded((value) => !value)}
            />
          )}
          <ActionButton
            size="xs"
            variant="ghost"
            label="刷新"
            loading={loading}
            loadingLabel="刷新中…"
            onClick={() => void load(sessionId)}
          />
        </div>
      </div>

      <div className="e2e-report-meta">
        <span>通过 {report.passedCount} / 总计 {report.totalCount}</span>
        <span>更新 {updatedLabel}</span>
      </div>

      {expanded && hasDetails && (
        <div className="e2e-report-body" data-testid="e2e-report-markdown">
          <div className="e2e-report-markdown">
            <MarkdownBody text={report.markdown} />
          </div>
        </div>
      )}
    </section>
  );
}
