import { useEffect, useState } from 'react';
import { apiJson } from '../../../api.js';
import { formatBytes } from '../../../lib/attachments/attachments.js';
import { humanizeError } from '../../../lib/errors.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { StatusPill, type StatusPillTone } from '../../ui/StatusPill.js';
import './BrowserPerfDrawer.css';

type CwvRating = 'good' | 'needs-improvement' | 'poor' | 'unknown';
type NetworkPreset = 'none' | 'fast-3g' | 'slow-3g' | 'offline';
type VideoFormat = 'mp4' | 'webm';

interface PerfMetrics {
  lcpMs: number | null;
  cls: number | null;
  inpMs: number | null;
  fcpMs: number | null;
  ttfbMs: number | null;
  jsHeapUsedBytes: number;
  jsHeapTotalBytes: number;
  nodes: number;
  layoutCount: number;
  consoleErrors: number;
  failedRequests: number;
}

interface PerfAuditPayload {
  ok: boolean;
  error?: string;
  metrics?: PerfMetrics;
  ratings?: Record<'lcp' | 'cls' | 'inp' | 'fcp' | 'ttfb', CwvRating>;
  throttle?: { cpuRate: number; networkPreset: NetworkPreset };
  trace?: { filename: string; sizeBytes: number; eventCount: number; truncated: boolean; downloadUrl?: string };
}

interface LighthouseDiagnostic {
  id: string;
  category: string;
  severity: 'error' | 'warn' | 'info';
  title: string;
  detail: string;
}

interface LighthousePayload {
  ok: boolean;
  error?: string;
  engine?: 'lighthouse' | 'builtin-cdp-audit';
  scores?: { performance: number; accessibility: number; bestPractices: number; seo: number };
  diagnostics?: LighthouseDiagnostic[];
  note?: string;
}

interface HeapSnapshotPayload {
  ok: boolean;
  error?: string;
  filename?: string;
  downloadUrl?: string;
  sizeBytes?: number;
  truncated?: boolean;
}

interface ThrottlePayload {
  ok: boolean;
  error?: string;
  cpuRate?: number;
  networkPreset?: NetworkPreset;
}

interface VideoExportPayload {
  ok: boolean;
  format?: string;
  filename?: string;
  downloadUrl?: string;
  sizeBytes?: number;
  frameCount?: number;
  fallbackReason?: string;
  installHint?: string;
  replayUrl?: string;
  error?: string;
}

const CPU_RATES = [1, 4, 6] as const;
const NETWORK_OPTIONS: ReadonlyArray<{ id: NetworkPreset; label: string }> = [
  { id: 'none', label: '无节流' },
  { id: 'fast-3g', label: 'Fast 3G' },
  { id: 'slow-3g', label: 'Slow 3G' },
  { id: 'offline', label: '离线' }
];
const LIGHTHOUSE_ITEMS: ReadonlyArray<{ key: 'performance' | 'accessibility' | 'bestPractices' | 'seo'; label: string }> = [
  { key: 'performance', label: '性能' },
  { key: 'accessibility', label: '无障碍' },
  { key: 'bestPractices', label: '最佳实践' },
  { key: 'seo', label: 'SEO' }
];

function ratingTone(rating: CwvRating | undefined): StatusPillTone {
  if (rating === 'good') return 'ok';
  if (rating === 'needs-improvement') return 'warn';
  if (rating === 'poor') return 'danger';
  return 'neutral';
}

function ratingText(rating: CwvRating | undefined): string {
  if (rating === 'good') return '良好';
  if (rating === 'needs-improvement') return '待优化';
  if (rating === 'poor') return '较差';
  return '未采集';
}

function scoreTone(score: number): StatusPillTone {
  if (score >= 90) return 'ok';
  if (score >= 50) return 'warn';
  return 'danger';
}

function diagTone(severity: LighthouseDiagnostic['severity']): StatusPillTone {
  if (severity === 'error') return 'danger';
  if (severity === 'warn') return 'warn';
  return 'info';
}

function formatMs(val: number | null | undefined): string {
  if (typeof val !== 'number' || !Number.isFinite(val)) return '—';
  return val >= 1000 ? `${(val / 1000).toFixed(2)}s` : `${Math.round(val)}ms`;
}

function formatCls(val: number | null | undefined): string {
  return typeof val === 'number' && Number.isFinite(val) ? val.toFixed(3) : '—';
}

function postJson<T>(url: string, body: Record<string, unknown>, timeoutMs = 45000): Promise<T | null> {
  return apiJson<T>(
    url,
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) },
    timeoutMs
  );
}

export function BrowserPerfDrawer({
  sessionId,
  latestRecordingId,
  onExportedVideo
}: {
  sessionId: string | null;
  latestRecordingId?: string | null;
  onExportedVideo?: (url: string, format: string) => void;
}) {
  const [cpuRate, setCpuRate] = useState<number>(1);
  const [networkPreset, setNetworkPreset] = useState<NetworkPreset>('none');
  const [busyAction, setBusyAction] = useState<string>('');
  const [errorText, setErrorText] = useState<string>('');
  const [perfData, setPerfData] = useState<PerfAuditPayload | null>(null);
  const [lighthouseData, setLighthouseData] = useState<LighthousePayload | null>(null);
  const [heapData, setHeapData] = useState<HeapSnapshotPayload | null>(null);
  const [exportData, setExportData] = useState<VideoExportPayload | null>(null);

  useEffect(() => {
    setCpuRate(1);
    setNetworkPreset('none');
    setBusyAction('');
    setErrorText('');
    setPerfData(null);
    setLighthouseData(null);
    setHeapData(null);
    setExportData(null);
  }, [sessionId]);

  if (!sessionId) {
    return (
      <EmptyState
        compact
        className="browser-perf-empty"
        title="未选择会话"
        description="选择或新建会话后即可执行浏览器性能采样、体检、堆快照与视频导出。"
      />
    );
  }

  const base = `/api/sessions/${encodeURIComponent(sessionId)}/browser`;
  const busy = busyAction !== '';

  async function runAction(key: string, fallback: string, work: () => Promise<void>) {
    setBusyAction(key);
    setErrorText('');
    try {
      await work();
    } catch (err) {
      setErrorText(humanizeError(err, { fallback }).message);
    } finally {
      setBusyAction('');
    }
  }

  function applyThrottle(nextCpu: number, nextNet: NetworkPreset) {
    void runAction('throttle', '应用节流预设失败', async () => {
      const res = await postJson<ThrottlePayload>(`${base}/throttle`, { cpuRate: nextCpu, networkPreset: nextNet });
      if (!res?.ok) { setErrorText(res?.error || '应用节流预设失败'); return; }
      setCpuRate(res.cpuRate ?? nextCpu);
      setNetworkPreset(res.networkPreset ?? nextNet);
    });
  }

  function runPerfAudit(withTrace: boolean) {
    void runAction(withTrace ? 'trace' : 'perf', '性能采样失败', async () => {
      const res = await postJson<PerfAuditPayload>(`${base}/perf-audit`, { trace: withTrace });
      if (!res?.ok) { setErrorText(res?.error || '性能采样失败'); return; }
      setPerfData(res);
      if (res.throttle) {
        setCpuRate(res.throttle.cpuRate);
        setNetworkPreset(res.throttle.networkPreset);
      }
    });
  }

  function runLighthouse() {
    void runAction('lighthouse', '页面体检失败', async () => {
      const res = await postJson<LighthousePayload>(`${base}/lighthouse`, {}, 60000);
      if (!res?.ok) { setErrorText(res?.error || '页面体检失败'); return; }
      setLighthouseData(res);
    });
  }

  function takeHeapSnapshot() {
    void runAction('heap', '采集堆快照失败', async () => {
      const res = await postJson<HeapSnapshotPayload>(`${base}/heap-snapshot`, {}, 60000);
      if (!res?.ok) { setErrorText(res?.error || '采集堆快照失败'); return; }
      setHeapData(res);
    });
  }

  function exportVideo(format: VideoFormat) {
    if (!latestRecordingId) return;
    void runAction(`export-${format}`, '导出录像失败', async () => {
      const recId = encodeURIComponent(latestRecordingId);
      const res = await postJson<VideoExportPayload>(`${base}/recordings/${recId}/export`, { format }, 95000);
      if (!res) { setErrorText('导出录像未收到服务端响应'); return; }
      setExportData(res);
      if (res.ok && res.downloadUrl) {
        onExportedVideo?.(res.downloadUrl, res.format || format);
      } else if (!res.ok && !res.fallbackReason && res.error) {
        setErrorText(res.error);
      }
    });
  }

  const metrics = perfData?.metrics;
  const ratings = perfData?.ratings;
  const cwvCards: ReadonlyArray<{ key: 'lcp' | 'cls' | 'inp' | 'fcp' | 'ttfb'; label: string; value: string }> = [
    { key: 'lcp', label: 'LCP', value: formatMs(metrics?.lcpMs) },
    { key: 'cls', label: 'CLS', value: formatCls(metrics?.cls) },
    { key: 'inp', label: 'INP', value: formatMs(metrics?.inpMs) },
    { key: 'fcp', label: 'FCP', value: formatMs(metrics?.fcpMs) },
    { key: 'ttfb', label: 'TTFB', value: formatMs(metrics?.ttfbMs) }
  ];
  const engineLabel = lighthouseData?.engine === 'lighthouse' ? 'Lighthouse' : '内置 CDP 审计';
  const throttled = cpuRate > 1 || networkPreset !== 'none';

  return (
    <div className="browser-perf-drawer" aria-label="浏览器性能审计面板">
      {errorText && (
        <div className="browser-perf-alert is-danger" role="alert">
          <span>{errorText}</span>
        </div>
      )}

      <section className="browser-perf-section" aria-label="节流控制">
        <div className="browser-perf-head">
          <h4 className="browser-perf-title">节流控制</h4>
          {throttled && <StatusPill tone="warn" size="sm" mono>{`CPU ${cpuRate}x · ${networkPreset}`}</StatusPill>}
        </div>
        <div className="browser-perf-throttle-row">
          <span className="browser-perf-label">CPU</span>
          <div className="browser-perf-btn-group" role="group" aria-label="CPU 倍速">
            {CPU_RATES.map((rate) => (
              <ActionButton key={rate} variant="ghost" size="xs" active={cpuRate === rate} disabled={busy} onClick={() => applyThrottle(rate, networkPreset)}>
                {`${rate}x`}
              </ActionButton>
            ))}
          </div>
        </div>
        <div className="browser-perf-throttle-row">
          <span className="browser-perf-label">网络</span>
          <div className="browser-perf-btn-group" role="group" aria-label="网络节流预设">
            {NETWORK_OPTIONS.map((opt) => (
              <ActionButton key={opt.id} variant="ghost" size="xs" active={networkPreset === opt.id} disabled={busy} onClick={() => applyThrottle(cpuRate, opt.id)}>
                {opt.label}
              </ActionButton>
            ))}
          </div>
        </div>
      </section>

      <section className="browser-perf-section" aria-label="核心指标 Core Web Vitals">
        <div className="browser-perf-head">
          <h4 className="browser-perf-title">核心指标 (Core Web Vitals)</h4>
          <div className="browser-perf-actions">
            <ActionButton variant="primary" size="xs" disabled={busy} onClick={() => runPerfAudit(false)}>
              {busyAction === 'perf' ? '采样中…' : '一键性能采样'}
            </ActionButton>
            <ActionButton variant="secondary" size="xs" disabled={busy} onClick={() => runPerfAudit(true)}>
              {busyAction === 'trace' ? '录制中…' : '采样 + Trace'}
            </ActionButton>
          </div>
        </div>
        <div className="browser-perf-cwv-grid">
          {cwvCards.map((card) => (
            <div key={card.key} className="browser-perf-cwv-card">
              <div className="browser-perf-cwv-top">
                <span className="browser-perf-cwv-name">{card.label}</span>
                <StatusPill tone={ratingTone(ratings?.[card.key])} size="sm">{ratingText(ratings?.[card.key])}</StatusPill>
              </div>
              <div className="browser-perf-cwv-val mono tabular-nums">{card.value}</div>
            </div>
          ))}
        </div>
        {metrics && (
          <div className="browser-perf-summary mono tabular-nums">
            <span>{`JS 堆 ${formatBytes(metrics.jsHeapUsedBytes)} / ${formatBytes(metrics.jsHeapTotalBytes)}`}</span>
            <span>{`DOM ${metrics.nodes} 节点`}</span>
            <span>{`重排 ${metrics.layoutCount}`}</span>
            <span className={metrics.consoleErrors > 0 ? 'is-danger' : ''}>{`报错 ${metrics.consoleErrors}`}</span>
            <span className={metrics.failedRequests > 0 ? 'is-warn' : ''}>{`失败请求 ${metrics.failedRequests}`}</span>
          </div>
        )}
        {perfData?.trace?.downloadUrl && (
          <div className="browser-perf-artifact">
            <span>{`CDP Trace：${perfData.trace.eventCount} 条事件（${formatBytes(perfData.trace.sizeBytes)}）`}</span>
            <a className="browser-perf-link" href={perfData.trace.downloadUrl} download={perfData.trace.filename}>下载 Trace JSON</a>
          </div>
        )}
      </section>

      <section className="browser-perf-section" aria-label="Lighthouse 页面体检">
        <div className="browser-perf-head">
          <div className="browser-perf-title-wrap">
            <h4 className="browser-perf-title">Lighthouse 审计</h4>
            {lighthouseData?.engine && (
              <StatusPill tone={lighthouseData.engine === 'lighthouse' ? 'info' : 'neutral'} size="sm">{engineLabel}</StatusPill>
            )}
          </div>
          <ActionButton variant="secondary" size="xs" disabled={busy} onClick={runLighthouse}>
            {busyAction === 'lighthouse' ? '体检中…' : '运行页面体检'}
          </ActionButton>
        </div>
        {lighthouseData?.scores && (
          <>
            <div className="browser-perf-score-grid">
              {LIGHTHOUSE_ITEMS.map((item) => {
                const score = lighthouseData.scores?.[item.key] ?? 0;
                return (
                  <div key={item.key} className="browser-perf-score-card">
                    <span className="browser-perf-score-label">{item.label}</span>
                    <StatusPill tone={scoreTone(score)} size="md" mono>{score}</StatusPill>
                  </div>
                );
              })}
            </div>
            {lighthouseData.note && <p className="browser-perf-note">{lighthouseData.note}</p>}
            {lighthouseData.diagnostics && lighthouseData.diagnostics.length > 0 && (
              <ul className="browser-perf-diag-list">
                {lighthouseData.diagnostics.map((diag, idx) => (
                  <li key={`${diag.id}-${idx}`} className="browser-perf-diag-item">
                    <div className="browser-perf-diag-head">
                      <StatusPill tone={diagTone(diag.severity)} size="sm">{diag.category}</StatusPill>
                      <span className="browser-perf-diag-title">{diag.title}</span>
                    </div>
                    {diag.detail && <span className="browser-perf-diag-detail">{diag.detail}</span>}
                  </li>
                ))}
              </ul>
            )}
          </>
        )}
      </section>

      <section className="browser-perf-section" aria-label="堆快照与录像导出">
        <div className="browser-perf-head">
          <h4 className="browser-perf-title">堆快照 &amp; 录像导出</h4>
        </div>
        <div className="browser-perf-actions">
          <ActionButton variant="secondary" size="xs" disabled={busy} onClick={takeHeapSnapshot}>
            {busyAction === 'heap' ? '采集中…' : '采集堆快照 (.heapsnapshot)'}
          </ActionButton>
          <ActionButton
            variant="secondary"
            size="xs"
            disabled={busy || !latestRecordingId}
            title={latestRecordingId ? '将最近一次录屏转码为 MP4' : '请先完成一次浏览器录屏'}
            onClick={() => exportVideo('mp4')}
          >
            {busyAction === 'export-mp4' ? '转码中…' : '导出录像为 MP4'}
          </ActionButton>
          <ActionButton
            variant="secondary"
            size="xs"
            disabled={busy || !latestRecordingId}
            title={latestRecordingId ? '将最近一次录屏转码为 WebM' : '请先完成一次浏览器录屏'}
            onClick={() => exportVideo('webm')}
          >
            {busyAction === 'export-webm' ? '转码中…' : '导出录像为 WebM'}
          </ActionButton>
        </div>
        {!latestRecordingId && (
          <p className="browser-perf-note">完成一次浏览器操作录屏后，可在此导出为 MP4 或 WebM 视频。</p>
        )}
        {heapData?.ok && (
          <div className="browser-perf-artifact">
            <span className="mono tabular-nums">
              {`堆快照：${heapData.filename || 'heap.heapsnapshot'}（${formatBytes(heapData.sizeBytes ?? 0)}${heapData.truncated ? '，已按安全上限截断' : ''}）`}
            </span>
            {heapData.downloadUrl && (
              <a className="browser-perf-link" href={heapData.downloadUrl} download={heapData.filename}>下载堆快照</a>
            )}
          </div>
        )}
        {exportData?.ok && exportData.downloadUrl && (
          <div className="browser-perf-artifact">
            <span className="mono tabular-nums">
              {`已导出 ${String(exportData.format || 'mp4').toUpperCase()}（${exportData.frameCount ?? 0} 帧，${formatBytes(exportData.sizeBytes ?? 0)}）`}
            </span>
            <a className="browser-perf-link" href={exportData.downloadUrl} download={exportData.filename}>
              {`下载 ${exportData.filename || '视频'}`}
            </a>
          </div>
        )}
        {exportData && !exportData.ok && exportData.fallbackReason && (
          <div className="browser-perf-alert is-warn" role="status">
            <span>{exportData.fallbackReason}</span>
            {exportData.installHint && <code className="browser-perf-hint mono">{exportData.installHint}</code>}
            {exportData.replayUrl && (
              <a className="browser-perf-link" href={exportData.replayUrl} target="_blank" rel="noreferrer">
                打开原始 .replay.json 录像
              </a>
            )}
          </div>
        )}
      </section>
    </div>
  );
}
