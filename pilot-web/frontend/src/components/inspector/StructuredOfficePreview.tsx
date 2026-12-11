import { useEffect, useState } from 'react';
import { formatBytes } from '../../lib/attachments/attachments.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import './universal-preview.css';
import type {
  UniversalArchiveItem, UniversalDocBlock, UniversalSheetData, UniversalSlideData, UniversalStructuredPreview
} from '../../types/api.js';

export default function StructuredOfficeViewer({ structured }: { structured: UniversalStructuredPreview }) {
  if (structured.error) return <div className="panel-empty"><EmptyState borderless title="结构化预览失败" description={structured.error} /></div>;
  if (structured.kind === 'docx') return <DocxViewer blocks={structured.blocks || []} truncated={Boolean(structured.truncated)} />;
  if (structured.kind === 'xlsx') return <XlsxViewer sheets={structured.sheets || []} truncated={Boolean(structured.truncated)} />;
  if (structured.kind === 'sqlite') return <XlsxViewer sheets={structured.sheets || []} truncated={Boolean(structured.truncated)} isSqlite />;
  if (structured.kind === 'pptx') return <PptxViewer slides={structured.slides || []} truncated={Boolean(structured.truncated)} />;
  if (structured.kind === 'archive') return <ArchiveViewer entries={structured.entries || []} truncated={Boolean(structured.truncated)} />;
  return <div className="panel-empty"><EmptyState borderless title="暂不支持该结构化预览类型" /></div>;
}

function DocxViewer({ blocks, truncated }: { blocks: UniversalDocBlock[]; truncated: boolean }) {
  if (!blocks.length) return <div className="panel-empty"><EmptyState borderless title="文档内容为空" /></div>;
  return (
    <div className="upv-doc-sheet">
      {blocks.map((block, idx) => {
        if (block.type === 'table' && block.rows?.length) return renderOfficeTable(block.rows, idx);
        const level = block.level || 0;
        if (level === 1) return <h1 key={idx} className="upv-doc-h1">{block.text}</h1>;
        if (level === 2) return <h2 key={idx} className="upv-doc-h2">{block.text}</h2>;
        if (level >= 3) return <h3 key={idx} className="upv-doc-h3">{block.text}</h3>;
        return <p key={idx} className="upv-doc-p">{block.text}</p>;
      })}
      {truncated && <p className="upv-trunc">内容较长，仅展示前段内容；完整阅读请点击「系统打开」。</p>}
    </div>
  );
}

function renderOfficeTable(rows: string[][], key: number) {
  return (
    <div key={key} className="upv-table-scroll"><table className="upv-table"><tbody>
      {rows.map((row, r) => <tr key={r}>{row.map((cell, c) => r === 0 ? <th key={c}>{cell}</th> : <td key={c}>{cell}</td>)}</tr>)}
    </tbody></table></div>
  );
}

function XlsxViewer({ sheets, truncated, isSqlite = false }: { sheets: UniversalSheetData[]; truncated: boolean; isSqlite?: boolean }) {
  const [active, setActive] = useState(0);
  useEffect(() => { setActive(0); }, [sheets]);
  const sheet = sheets[active] || sheets[0];
  if (!sheet) return <div className="panel-empty"><EmptyState borderless title={isSqlite ? '数据库中暂无数据表' : '工作簿中没有工作表'} /></div>;
  const [header, ...body] = sheet.rows || [];
  return (
    <div className="upv-xlsx">
      <div className="upv-sheet-tabs" role="tablist" aria-label={isSqlite ? '数据表切换' : '工作表切换'}>
        {sheets.map((item, idx) => (
          <ActionButton
            key={`${item.name}-${idx}`}
            size="sm"
            variant="ghost"
            role="tab"
            aria-selected={idx === active}
            label={`${item.name}（${item.totalRows}）`}
            className={`upv-sheet-tab${idx === active ? ' is-active' : ''}`}
            onClick={() => setActive(idx)}
          />
        ))}
      </div>
      <div className="upv-table-scroll upv-xlsx-grid">
        {!header ? <div className="panel-empty"><EmptyState borderless title={isSqlite ? '当前数据表为空' : '当前工作表为空'} /></div> : <table className="upv-table">
          <thead><tr><th className="upv-rownum">#</th>{header.map((col, c) => <th key={c}>{col || `列 ${c + 1}`}</th>)}</tr></thead>
          <tbody>{body.map((row, r) => <tr key={r}><td className="upv-rownum">{isSqlite ? r + 1 : r + 2}</td>{row.map((cell, c) => <td key={c}>{cell}</td>)}</tr>)}</tbody>
        </table>}
      </div>
      {(truncated || sheet.truncated) && (
        <p className="upv-trunc">
          {isSqlite ? '数据行或列较多，已做只读预览截断；完整数据请下载或用本机工具查看。' : '表格行数或列数较多，已做预览截断；完整数据请点击「系统打开」。'}
        </p>
      )}
    </div>
  );
}

function PptxViewer({ slides, truncated }: { slides: UniversalSlideData[]; truncated: boolean }) {
  if (!slides.length) return <div className="panel-empty"><EmptyState borderless title="演示文稿为空" /></div>;
  return <div className="upv-slides">{slides.map((slide) => <article key={slide.index} className="upv-slide-card">
    <header className="upv-slide-head"><span className="upv-slide-no">第 {slide.index} 页</span>{slide.title && <strong>{slide.title}</strong>}</header>
    {slide.paragraphs.length > 0 && <ul className="upv-slide-list">{slide.paragraphs.map((line, i) => <li key={i}>{line}</li>)}</ul>}
    {slide.tables?.map((rows, t) => renderOfficeTable(rows, t))}
    {slide.notes && <details className="upv-slide-notes"><summary>演讲者备注</summary><p>{slide.notes}</p></details>}
  </article>)}{truncated && <p className="upv-trunc">幻灯片页数较多，仅展示前段内容。</p>}</div>;
}

function ArchiveViewer({ entries, truncated }: { entries: UniversalArchiveItem[]; truncated: boolean }) {
  const [filter, setFilter] = useState('');
  if (!entries.length) return <div className="panel-empty"><EmptyState borderless title="压缩包为空" /></div>;
  const needle = filter.trim().toLowerCase();
  const visible = needle ? entries.filter((e) => e.path.toLowerCase().includes(needle)) : entries;
  let fileCount = 0;
  let dirCount = 0;
  let totalRaw = 0;
  let totalComp = 0;
  for (const e of entries) {
    if (e.directory) dirCount += 1;
    else {
      fileCount += 1;
      totalRaw += e.size || 0;
      totalComp += e.compressedSize || 0;
    }
  }
  const ratio = totalRaw > 0 ? Math.max(0, Math.round((1 - totalComp / totalRaw) * 100)) : 0;
  return (
    <div className="upv-xlsx">
      <div className="upv-subbar">
        <input
          type="text"
          className="upv-archive-filter"
          aria-label="筛选压缩包内部路径"
          placeholder="筛选内部路径…"
          value={filter}
          onChange={(e) => setFilter(e.target.value)}
        />
        <span className="upv-dim-badge">
          共 {entries.length} 项（{fileCount} 文件 / {dirCount} 目录）· {formatBytes(totalRaw, '0 B')} → {formatBytes(totalComp, '0 B')}（省 {ratio}%）
        </span>
      </div>
      <div className="upv-table-scroll upv-archive">
        <table className="upv-table">
          <thead><tr><th>内部路径</th><th>原始大小</th><th>压缩大小</th></tr></thead>
          <tbody>{visible.map((entry, idx) => <tr key={`${entry.path}-${idx}`}>
            <td className="upv-mono">{entry.directory ? `${entry.path}/` : entry.path}</td>
            <td>{entry.directory ? '—' : formatBytes(entry.size, '0 B')}</td><td>{entry.directory ? '—' : formatBytes(entry.compressedSize, '0 B')}</td>
          </tr>)}</tbody>
        </table>
        {visible.length === 0 && <p className="upv-trunc">没有匹配“{filter.trim()}”的压缩包条目。</p>}
        {truncated && <p className="upv-trunc">条目较多，仅展示前 500 项。</p>}
      </div>
    </div>
  );
}
