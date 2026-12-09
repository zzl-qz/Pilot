import { useEffect } from 'react';
import type { ChangeFile, ChangeReport } from '../../../types/core.js';
import { safeSessionStorage } from '../../../lib/safe-storage.js';
import { useStore } from '../../../store.js';

export interface ReviewReport extends ChangeReport {
  diff?: string;
  snapshot?: boolean;
}

/** 未跟踪文件一次最多列这么多：几百个临时文件全铺出来既卡又没法看。 */
export const UNTRACKED_LIMIT = 80;

/** 单文件差异最多渲染这么多行：再多滚动会明显掉帧。 */
export const DIFF_LINE_LIMIT = 4000;

export function readReviewedSet(sessionId: string | null): Set<string> {
  if (!sessionId) return new Set();
  try {
    const raw = safeSessionStorage().getItem(`pilot.reviewed:${sessionId}`);
    const parsed = raw ? JSON.parse(raw) : [];
    return Array.isArray(parsed) ? new Set(parsed.filter((item): item is string => typeof item === 'string')) : new Set();
  } catch {
    return new Set();
  }
}

export function writeReviewedSet(sessionId: string | null, set: Set<string>) {
  if (!sessionId) return;
  try {
    safeSessionStorage().setItem(`pilot.reviewed:${sessionId}`, JSON.stringify([...set]));
  } catch { /* 存储受限时忽略 */ }
}

/**
 * 单文件的增删行。
 *
 * <p>后端算不出逐行差异时给 {@code countsKnown: false}（文件太大、二进制、副本被清掉），
 * 界面标注行数未知，悬停时显示原因。
 */
export function lineStat(file: Pick<ChangeFile, 'countsKnown' | 'note' | 'added' | 'removed'>, className: string) {
  if (file.countsKnown === false) {
    return (
      <span className={className} title={file.note || '没算出这个文件的逐行差异'}>
        <span className="change-unknown">行数未知</span>
      </span>
    );
  }
  return (
    <span className={className}>
      <span className="add">+{Number(file.added || 0)}</span>
      <span className="del">−{Number(file.removed || 0)}</span>
    </span>
  );
}

/** 审阅面板键盘导航：焦点在 #panel-changes 内时上下键切换文件、Esc 依次收起撤销确认/行批注/差异视图，不抢输入框按键。 */
export function useChangesKeyboard(
  view: string | null | undefined,
  viewIndex: number,
  trackedPaths: string[],
  hasConfirm: boolean,
  onClearConfirm: () => void,
  onCloseView?: () => void
) {
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.isComposing || event.keyCode === 229) return;
      if (event.altKey || event.ctrlKey || event.metaKey || document.querySelector('.modal, [data-workbench-menu-open]')) return;
      const panel = document.getElementById('panel-changes');
      const active = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      if (!panel || !active || !panel.contains(active) || active.closest('[role="menu"], [role="dialog"]') || active.closest('.changes-actions')?.querySelector('[aria-expanded="true"]')) return;
      if (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.isContentEditable) return;
      if (event.key === 'Escape') {
        if (hasConfirm) {
          event.preventDefault();
          event.stopImmediatePropagation();
          onClearConfirm();
          return;
        }
        // 有行批注浮层时交给 DiffView 自身先取消选行，不直接关掉整份差异
        if (panel.querySelector('.review-feedback')) return;
        if (!view) return;
        event.preventDefault();
        event.stopImmediatePropagation();
        if (onCloseView) onCloseView();
        else useStore.getState().setUi({ changeView: '' });
        return;
      }
      if (!view || !trackedPaths.length || (event.key !== 'ArrowDown' && event.key !== 'ArrowUp')) return;
      event.preventDefault();
      const current = viewIndex < 0 ? 0 : viewIndex;
      const next = event.key === 'ArrowDown'
        ? Math.min(trackedPaths.length - 1, current + 1)
        : Math.max(0, current - 1);
      useStore.getState().setUi({ changeView: trackedPaths[next] });
    };
    window.addEventListener('keydown', onKey, true);
    return () => window.removeEventListener('keydown', onKey, true);
  }, [view, viewIndex, trackedPaths, hasConfirm, onClearConfirm, onCloseView]);
}
