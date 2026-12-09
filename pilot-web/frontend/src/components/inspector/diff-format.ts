import type { DiffLine } from '../../types/core.js';

export function statusLetter(status?: string) {
  const raw = String(status || 'M').trim().replace(/\?/g, 'U');
  return (raw || 'M').slice(0, 1).toUpperCase();
}

/** 格式化已选中 Diff 行范围的紧凑提示标签，供行号批注条展示。 */
export function formatSelectedRangeLabel(lines: readonly DiffLine[]): string {
  const selected = lines.filter((line) => line.kind !== 'hunk' && line.kind !== 'meta');
  if (!selected.length) return '已选中代码';
  const point = (line: DiffLine) => (line.kind === 'del' ? `原文件第 ${line.old} 行` : `第 ${line.next} 行`);
  if (selected.length === 1) return `已选中${point(selected[0])}`;
  const first = selected[0];
  const last = selected[selected.length - 1];
  const startNo = first.kind === 'del' ? first.old : first.next;
  const endNo = last.kind === 'del' ? last.old : last.next;
  if (first.kind !== 'del' && last.kind !== 'del' && startNo !== '' && endNo !== '') {
    return `已选中第 ${startNo}–${endNo} 行（${selected.length} 行）`;
  }
  return `已选中 ${selected.length} 行（${point(first)} → ${point(last)}）`;
}
