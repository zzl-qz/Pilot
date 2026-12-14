/**
 * 独立浏览窗口关闭时的视图回收：
 * Electron 的 'closed' 触发时窗口已销毁，contentView 上的 WebContentsView 无法再安全摘除，
 * 因此必须在 'close'（窗口仍存活）时把视图挂回主窗口；'close' 与 'closed' 都可能触发，这里保证幂等。
 */
export function createDetachedWindowRestorer({ window: win, view, restore }) {
  let done = false;
  return function restoreDetachedView() {
    if (done) return;
    done = true;
    if (win && !win.isDestroyed()) {
      try {
        win.contentView.removeChildView(view);
      } catch (error) {
        // 视图可能已随窗口销毁或已被摘除，记录后继续把浏览器标签挂回主窗口
        console.debug('[pilot-detached-window] removeChildView skipped:', error?.message || error);
      }
    }
    restore?.();
  };
}
