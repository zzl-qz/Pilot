import { useEffect } from 'react';
import { api } from '../api.js';
import { useStore } from '../store.js';
import type { ResultInboxServiceItem } from '../types/server.js';

export type ResultFilterKey = 'pending' | 'unread' | 'all' | 'handled';

export function isPendingActionableResult(item: Pick<ResultInboxServiceItem, 'handled' | 'state' | 'source'>): boolean {
  if (item.handled) return false;
  return item.state !== 'COMPLETED' || item.source === 'SCHEDULE';
}

export function isActionableUnreadResult(item: Pick<ResultInboxServiceItem, 'read' | 'handled' | 'state' | 'source'>): boolean {
  return !item.read && isPendingActionableResult(item);
}

export function matchesResultFilter(
  filter: string,
  item: Pick<ResultInboxServiceItem, 'handled' | 'read' | 'state' | 'source'>
): boolean {
  if (filter === 'all') return true;
  if (filter === 'pending') return isPendingActionableResult(item);
  if (filter === 'unread') return isActionableUnreadResult(item);
  return Boolean(item.handled);
}

export function updateResultUnread(items: ResultInboxServiceItem[]) {
  const unread = items.filter(isActionableUnreadResult).length;
  const state = useStore.getState();
  if (unread !== state.ui.resultUnread) state.setUi({ resultUnread: unread });
}

export function useResultUnread(enabled: boolean) {
  useEffect(() => {
    if (!enabled) return;
    let current = true;
    let pending = false;
    async function poll() {
      if (pending) return;
      pending = true;
      try {
        const data = await api.results();
        if (current && Array.isArray(data?.items)) updateResultUnread(data.items);
      } catch {
        // 后台失败保留已有计数，打开收件箱后可以查看错误和重试。
      } finally {
        pending = false;
      }
    }
    void poll();
    const timer = setInterval(poll, 15000);
    return () => {
      current = false;
      clearInterval(timer);
    };
  }, [enabled]);
}
