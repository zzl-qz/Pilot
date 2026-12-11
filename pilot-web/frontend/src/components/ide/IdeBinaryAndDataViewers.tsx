import { useCallback, useEffect, useMemo, useState } from 'react';
import { apiFetch } from '../../api.js';
import { formatBytes } from '../../lib/attachments/attachments.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { errorInfo } from '../../lib/errors.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { ActionButton, EmptyState, StatusPill } from '../ui/index.js';
import {
  detectBinaryMagic,
  formatHexDumpLines,
  parseJsonForTree
} from './ide-file-types.js';
import './ide-viewers.css';

function countJsonStats(val: unknown): { nodes: number; depth: number } {
  if (!val || typeof val !== 'object') return { nodes: 1, depth: 1 };
  const entries = Array.isArray(val) ? val : Object.values(val as Record<string, unknown>);
  let nodes = 1;
  let maxChild = 0;
  for (const child of entries) {
    if (nodes > 4000) break;
    const sub = countJsonStats(child);
    nodes += sub.nodes;
    if (sub.depth > maxChild) maxChild = sub.depth;
  }
  return { nodes, depth: 1 + maxChild };
}

function formatJsonScalar(val: unknown): { text: string; kind: 'str' | 'num' | 'bool' | 'null' } {
  if (val === null) return { text: 'null', kind: 'null' };
  if (typeof val === 'string') return { text: JSON.stringify(val), kind: 'str' };
  if (typeof val === 'number') return { text: String(val), kind: 'num' };
  if (typeof val === 'boolean') return { text: String(val), kind: 'bool' };
  return { text: String(val), kind: 'null' };
}

function JsonNodeRow({
  nodeKey,
  value,
  jsonPath,
  depth,
  expandOverride,
  filterQuery,
  onCopyPath
}: {
  nodeKey?: string;
  value: unknown;
  jsonPath: string;
  depth: number;
  expandOverride: { gen: number; open: boolean } | null;
  filterQuery: string;
  onCopyPath: (path: string) => void;
}) {
  const isObj = Boolean(value && typeof value === 'object');
  const isArr = Array.isArray(value);
  const entries: Array<[string, unknown]> = useMemo(() => {
    if (!isObj) return [];
    if (isArr) return (value as unknown[]).map((v, i) => [String(i), v]);
    return Object.entries(value as Record<string, unknown>);
  }, [isObj, isArr, value]);

  const [open, setOpen] = useState(depth < 2);
  useEffect(() => {
    if (expandOverride) setOpen(expandOverride.open);
  }, [expandOverride]);

  const needle = filterQuery.trim().toLowerCase();
  const selfMatches = !needle || (nodeKey?.toLowerCase().includes(needle)) || (!isObj && String(value).toLowerCase().includes(needle));
  const visibleEntries = needle && !selfMatches
    ? entries.filter(([k, v]) => k.toLowerCase().includes(needle) || JSON.stringify(v).toLowerCase().includes(needle))
    : entries;

  if (needle && !selfMatches && visibleEntries.length === 0) return null;

  if (!isObj) {
    const scalar = formatJsonScalar(value);
    return (
      <div className="ide-json-row" style={{ paddingLeft: `${12 + depth * 16}px` }}>
        {nodeKey !== undefined && (
          <ActionButton
            size="xs"
            variant="ghost"
            className="ide-json-key-btn"
            title={`点击复制路径 ${jsonPath}`}
            onClick={() => onCopyPath(jsonPath)}
          >
            {nodeKey}
          </ActionButton>
        )}
        {nodeKey !== undefined && <span className="ide-json-colon">:</span>}
        <span className={`ide-json-val is-${scalar.kind}`}>{scalar.text}</span>
      </div>
    );
  }

  const label = isArr ? `Array(${entries.length})` : `Object{${entries.length}}`;
  return (
    <div className="ide-json-branch">
      <div className="ide-json-row" style={{ paddingLeft: `${10 + depth * 16}px` }}>
        <ActionButton
          size="xs"
          variant="ghost"
          className="ide-json-toggle"
          onClick={() => setOpen((v) => !v)}
        >
          <span>{open ? '▾' : '▸'}</span>
        </ActionButton>
        {nodeKey !== undefined && (
          <ActionButton
            size="xs"
            variant="ghost"
            className="ide-json-key-btn"
            title={`点击复制路径 ${jsonPath}`}
            onClick={() => onCopyPath(jsonPath)}
          >
            {nodeKey}
          </ActionButton>
        )}
        {nodeKey !== undefined && <span className="ide-json-colon">:</span>}
        <span className="ide-json-meta">{label}</span>
      </div>
      {open && visibleEntries.slice(0, 300).map(([k, v]) => {
        const nextPath = isArr ? `${jsonPath}[${k}]` : (/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(k) ? `${jsonPath}.${k}` : `${jsonPath}[${JSON.stringify(k)}]`);
        return (
          <JsonNodeRow
            key={k}
            nodeKey={k}
            value={v}
            jsonPath={nextPath}
            depth={depth + 1}
            expandOverride={expandOverride}
            filterQuery={filterQuery}
            onCopyPath={onCopyPath}
          />
        );
      })}
      {open && visibleEntries.length > 300 && (
        <div className="ide-json-more" style={{ paddingLeft: `${26 + depth * 16}px` }}>
          仅渲染前 300 项，共 {visibleEntries.length} 项
        </div>
      )}
    </div>
  );
}

/** 交互式 JSON / JSONC / JSONL 结构树视图（搜索、展开/收起与路径复制）。 */
export function IdeJsonTreeViewer({ content, path }: { content: string; path: string }) {
  const [filter, setFilter] = useState('');
  const [expandOverride, setExpandOverride] = useState<{ gen: number; open: boolean } | null>(null);
  const [copiedPath, setCopiedPath] = useState('');
  const parsed = useMemo(() => parseJsonForTree(content, path), [content, path]);
  const stats = useMemo(() => (parsed.ok ? countJsonStats(parsed.value) : null), [parsed]);

  const handleCopyPath = useCallback((jsonPath: string) => {
    void writeClipboard(jsonPath).then((ok) => {
      if (ok) {
        setCopiedPath(jsonPath);
        useIdeStore.getState().setNotice({ tone: 'ok', text: `已复制路径：${jsonPath}` });
      } else {
        useStore.getState().showNotice(`路径：${jsonPath}`);
      }
    });
  }, []);

  if (!parsed.ok) {
    return (
      <div className="ide-viewer-empty">
        <EmptyState borderless title="JSON 结构解析失败" description={parsed.error} />
      </div>
    );
  }

  return (
    <div className="ide-viewer-col">
      <div className="ide-preview-subbar">
        <input
          type="text"
          className="ide-subbar-input"
          aria-label="筛选 JSON 键名或值"
          placeholder="筛选键名或值…"
          value={filter}
          onChange={(e) => setFilter(e.target.value)}
        />
        <ActionButton size="xs" variant="ghost" label="全部展开" onClick={() => setExpandOverride((p) => ({ gen: (p?.gen ?? 0) + 1, open: true }))} />
        <ActionButton size="xs" variant="ghost" label="全部折叠" onClick={() => setExpandOverride((p) => ({ gen: (p?.gen ?? 0) + 1, open: false }))} />
        {stats && <span className="ide-subbar-meta">深度 {stats.depth} · {stats.nodes > 4000 ? '4000+' : stats.nodes} 节点</span>}
        {copiedPath && <StatusPill size="sm" tone="ok" mono>{copiedPath}</StatusPill>}
      </div>
      <div className="ide-json-scroll" role="tree" aria-label="JSON 结构树">
        <JsonNodeRow
          value={parsed.value}
          jsonPath="$"
          depth={0}
          expandOverride={expandOverride}
          filterQuery={filter}
          onCopyPath={handleCopyPath}
        />
      </div>
    </div>
  );
}

/** 字体预览器：动态挂载 FontFace 提供多字号与代码/中英文/数字字形标本预览。 */
export function IdeFontViewer({
  url,
  name,
  onOpenNative,
  onDownload
}: {
  url: string;
  name: string;
  onOpenNative?: () => void;
  onDownload?: () => void;
}) {
  const [fontSize, setFontSize] = useState(28);
  const [sample, setSample] = useState('The quick brown fox jumps over the lazy dog · 永和九年，岁在癸丑 · 0O 1lI {} [] => !==');
  const [status, setStatus] = useState<'loading' | 'ready' | 'error'>('loading');
  const [errorMsg, setErrorMsg] = useState('');
  const familyName = useMemo(() => `PilotPreviewFont_${Math.random().toString(36).slice(2, 9)}`, [url]);

  useEffect(() => {
    if (!url || typeof FontFace !== 'function' || typeof document === 'undefined' || !document.fonts) {
      setStatus('error');
      setErrorMsg('当前运行环境不支持 FontFace 在线渲染');
      return;
    }
    let alive = true;
    let loadedFace: FontFace | null = null;
    setStatus('loading');
    setErrorMsg('');
    const face = new FontFace(familyName, `url(${JSON.stringify(url)})`);
    void face.load().then((ready) => {
      if (!alive) return;
      loadedFace = ready;
      document.fonts.add(ready);
      setStatus('ready');
    }).catch((err) => {
      if (!alive) return;
      setStatus('error');
      setErrorMsg(errorInfo(err).message || '字体加载或解码失败');
    });
    return () => {
      alive = false;
      if (loadedFace && document.fonts) document.fonts.delete(loadedFace);
    };
  }, [url, familyName]);

  if (status === 'error') {
    return (
      <div className="ide-viewer-empty">
        <EmptyState
          borderless
          title={`字体 ${name} 无法预览`}
          description={errorMsg}
          action={(onOpenNative || onDownload) ? (
            <div className="ide-empty-actions">
              {onOpenNative && <ActionButton size="sm" variant="secondary" label="系统打开" onClick={onOpenNative} />}
              {onDownload && <ActionButton size="sm" variant="secondary" label="下载文件" onClick={onDownload} />}
            </div>
          ) : undefined}
        />
      </div>
    );
  }

  return (
    <div className="ide-viewer-col">
      <div className="ide-preview-subbar">
        <label className="ide-font-size-ctrl">
          <span>字号 {fontSize}px</span>
          <input
            type="range"
            min={14}
            max={64}
            value={fontSize}
            aria-label="预览字号"
            onChange={(e) => setFontSize(Number(e.target.value))}
          />
        </label>
        <input
          type="text"
          className="ide-subbar-input"
          aria-label="自定义字体标本文本"
          value={sample}
          onChange={(e) => setSample(e.target.value)}
        />
        <StatusPill size="sm" tone={status === 'ready' ? 'ok' : 'info'}>
          {status === 'ready' ? '已加载' : '加载中…'}
        </StatusPill>
      </div>
      <div className="ide-font-stage" style={{ fontFamily: `"${familyName}", var(--font-sans)` }}>
        <p className="ide-font-specimen" style={{ fontSize: `${fontSize}px` }}>{sample || 'AaBbCc 123'}</p>
        <div className="ide-font-grid">
          <div className="ide-font-card">
            <span className="ide-font-card-label">拉丁字母</span>
            <p style={{ fontSize: '20px' }}>ABCDEFGHIJKLMNOPQRSTUVWXYZ abcdefghijklmnopqrstuvwxyz</p>
          </div>
          <div className="ide-font-card">
            <span className="ide-font-card-label">数字与编程连字</span>
            <p style={{ fontSize: '20px' }}>0123456789 · 0O 1lI · != !== == === =&gt; -&gt; &lt;- :: &amp;&amp; ||</p>
          </div>
          <div className="ide-font-card">
            <span className="ide-font-card-label">中文与标点</span>
            <p style={{ fontSize: '20px' }}>敏捷代码工作台，所见即所得！《设计规范》：100% 语义色。</p>
          </div>
        </div>
      </div>
    </div>
  );
}

/** 二进制文件魔数识别 + 16 字节对齐只读十六进制检视器（仅拉取前 4 KB 切片）。 */
export function IdeHexViewer({
  headUrl,
  path,
  size,
  onOpenNative,
  onReveal,
  onDownload
}: {
  headUrl: string;
  path: string;
  size?: number;
  onOpenNative?: () => void;
  onReveal?: () => void;
  onDownload?: () => void;
}) {
  const [bytes, setBytes] = useState<Uint8Array | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!headUrl) { setLoading(false); setBytes(new Uint8Array()); return; }
    const ctrl = new AbortController();
    setLoading(true);
    setError('');
    void apiFetch(headUrl, { signal: ctrl.signal }).then(async (res) => {
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const buf = await res.arrayBuffer();
      if (!ctrl.signal.aborted) {
        setBytes(new Uint8Array(buf));
        setLoading(false);
      }
    }).catch((err) => {
      if (!ctrl.signal.aborted) {
        setError(errorInfo(err).message || '读取二进制头失败');
        setLoading(false);
      }
    });
    return () => ctrl.abort();
  }, [headUrl]);

  const magic = useMemo(() => (bytes ? detectBinaryMagic(bytes) : null), [bytes]);
  const lines = useMemo(() => (bytes ? formatHexDumpLines(bytes, 4096) : []), [bytes]);

  return (
    <div className="ide-viewer-col">
      <div className="ide-preview-subbar">
        <StatusPill size="sm" tone="info">{magic ? magic.format : '二进制文件'}</StatusPill>
        {magic && <span className="ide-subbar-meta">{magic.detail}</span>}
        {size != null && <span className="ide-subbar-meta">总大小 {formatBytes(size, '0 B')}</span>}
        <div className="ide-subbar-actions">
          {onOpenNative && <ActionButton size="xs" variant="secondary" label="系统打开" onClick={onOpenNative} />}
          {onReveal && <ActionButton size="xs" variant="ghost" label="显示位置" onClick={onReveal} />}
          {onDownload && <ActionButton size="xs" variant="ghost" label="下载" onClick={onDownload} />}
        </div>
      </div>
      {loading && <div className="ide-tree-note">正在读取 {path} 头部字节…</div>}
      {error && <div className="ide-editor-banner" role="alert"><span>{error}</span></div>}
      {!loading && !error && (
        <div className="ide-hex-scroll" role="region" aria-label="十六进制字节视图">
          <div className="ide-hex-table">
            {lines.map((row) => (
              <div key={row.offset} className="ide-hex-row">
                <span className="ide-hex-off">{row.offset}</span>
                <span className="ide-hex-bytes">{row.hexLeft}  {row.hexRight}</span>
                <span className="ide-hex-ascii">{row.ascii}</span>
              </div>
            ))}
            {lines.length === 0 && <div className="ide-tree-note">（空文件，0 字节）</div>}
          </div>
          {bytes && size != null && size > bytes.length && (
            <p className="ide-hex-note">仅展示前 {formatBytes(bytes.length, '4 KB')}（共 {formatBytes(size, '0 B')}），完整内容请下载或使用本机应用查看。</p>
          )}
        </div>
      )}
    </div>
  );
}

/** 超过 512 KB 的大文本文件提示与 64 KB 有界只读预览器。 */
export function IdeLargeFileViewer({
  headUrl,
  path,
  size,
  onOpenNative,
  onReveal,
  onDownload
}: {
  headUrl: string;
  path: string;
  size?: number;
  onOpenNative?: () => void;
  onReveal?: () => void;
  onDownload?: () => void;
}) {
  const [excerpt, setExcerpt] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    setExcerpt(null);
    setError('');
  }, [headUrl]);

  const loadExcerpt = () => {
    if (!headUrl || loading) return;
    setLoading(true);
    setError('');
    void apiFetch(headUrl).then(async (res) => {
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const buf = await res.arrayBuffer();
      const text = new TextDecoder('utf-8', { fatal: false }).decode(buf);
      setExcerpt(text);
    }).catch((err) => {
      setError(errorInfo(err).message || '读取文件头部失败');
    }).finally(() => setLoading(false));
  };

  if (excerpt !== null) {
    return (
      <div className="ide-viewer-col">
        <div className="ide-preview-subbar">
          <StatusPill size="sm" tone="warn">只读节选（前 64 KB）</StatusPill>
          {size != null && <span className="ide-subbar-meta">原文件 {formatBytes(size, '0 B')}</span>}
          <div className="ide-subbar-actions">
            {onOpenNative && <ActionButton size="xs" variant="secondary" label="系统打开" onClick={onOpenNative} />}
            {onDownload && <ActionButton size="xs" variant="ghost" label="下载完整文件" onClick={onDownload} />}
          </div>
        </div>
        <pre className="ide-large-pre">{excerpt}</pre>
      </div>
    );
  }

  return (
    <div className="ide-viewer-empty">
      <EmptyState
        borderless
        title="大文本文件暂未全量载入编辑器"
        description={`${path}${size != null ? `（${formatBytes(size, '0 B')}）` : ''} 超过 512 KB 在线编辑上限，可只读预览前 64 KB 或用系统应用打开。`}
        action={(
          <div className="ide-empty-actions">
            <ActionButton size="sm" variant="primary" label={loading ? '正在加载…' : '加载前 64 KB 只读预览'} disabled={loading || !headUrl} onClick={loadExcerpt} />
            {onOpenNative && <ActionButton size="sm" variant="secondary" label="系统打开" onClick={onOpenNative} />}
            {onReveal && <ActionButton size="sm" variant="ghost" label="显示位置" onClick={onReveal} />}
            {onDownload && <ActionButton size="sm" variant="ghost" label="下载" onClick={onDownload} />}
          </div>
        )}
      />
      {error && <div className="ide-editor-banner" role="alert"><span>{error}</span></div>}
    </div>
  );
}
