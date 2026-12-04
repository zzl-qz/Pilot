import type { MessageLibraryBookmark } from '../types/server.js';
export interface BookmarkView extends MessageLibraryBookmark { id: string }
import { api } from '../api.js';
import { safeLocalStorage, safeSetItem } from './safe-storage.js';
const storage = safeLocalStorage();
export function normalizeBookmarks(values: unknown): BookmarkView[] {
  if (!Array.isArray(values) || values.some(e => !e || !Number.isSafeInteger(e.sequence) || e.sequence < 0 || typeof e.title !== 'string')) throw new Error('书签服务返回格式无效');
  return values.map((e: MessageLibraryBookmark) => ({ ...e, id: String(e.sequence) }));
}
const pending = new Map<string, Promise<BookmarkView[]>>();
export function syncBookmarks(session: string): Promise<BookmarkView[]> {
  if (pending.has(session)) return pending.get(session)!;
  const promise = api.bookmarks(session).then(normalizeBookmarks).finally(() => pending.delete(session));
  pending.set(session, promise);
  return promise;
}
export const BOOKMARK_SIGNAL = 'pilot.bookmarks-changed';
export function bookmarksChanged(session: string) {
  window.dispatchEvent(new CustomEvent('pilot:bookmarks-changed', { detail: session }));
  // storage 事件送达同源的其它窗口；每次值不同，连续编辑也不会丢通知。
  return safeSetItem(storage, BOOKMARK_SIGNAL, JSON.stringify({ session, nonce: `${Date.now()}:${Math.random()}` }));
}
