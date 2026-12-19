import type React from 'react';
import { useCallback, useEffect, useLayoutEffect, useRef } from 'react';
import { useStickToBottom } from 'use-stick-to-bottom';
import type { ThreadRow } from '../../types/thread.js';
import { useStore } from '../../store.js';
import { historyPrefetchDistance } from '../../lib/history.js';

/* 回到底部的弹簧参数：库的默认值在长距离上要 1s 以上，这里压到 ~200ms 收敛。 */
const BACK_TO_LATEST = { stiffness: 0.2, damping: 0.9, mass: 1 };

export function latestAnimation() {
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : BACK_TO_LATEST;
}

/**
 * 统一管理对话流的贴底跟随、用户上滑即解绑与零抖动元素级前插历史锚定：
 * 1. use-stick-to-bottom 保持 initial / resize === 'instant'，流式吐字不落后也不误触回底按钮；
 * 2. 上滑立刻 detachStickToBottom，绝不与用户回看抢滚；
 * 3. 前插历史前锁定视口首个 [data-row-key] 元素偏移，useLayoutEffect 同步补偿 drift 实现 0.0px 漂移；
 * 4. 顶部哨兵 IntersectionObserver(760px) + 180ms 空闲预取无缝衔接更早历史。
 */
export function useThreadScroll(rows: ThreadRow[]) {
  const history = useStore((state) => state.thread.history);
  const eventCount = useStore((state) => state.thread.windowEvents.length);
  const firstWindowSeq = useStore((state) => state.thread.windowEvents[0]?.sequence ?? null);
  const bottomSignal = useStore((state) => state.ui.bottomSignal);
  const requestEarlierHistory = useStore((state) => state.requestEarlierHistory);
  const requestLaterHistory = useStore((state) => state.requestLaterHistory);

  const { scrollRef, contentRef, scrollToBottom, isAtBottom, stopScroll } = useStickToBottom({
    initial: 'instant',
    resize: 'instant'
  });

  const topSentinelRef = useRef<HTMLDivElement>(null);
  const lastScrollTop = useRef(0);
  const lastScrollHeight = useRef(0);
  const lastViewportRef = useRef({ width: 0, height: 0 });
  const lastTouchYRef = useRef<number | null>(null);
  const userDetachedRef = useRef(false);
  const earlierPending = useRef(false);
  const pointerHeld = useRef(false);
  const navigationUntil = useRef(0);
  const continueFrameRef = useRef<number | undefined>(undefined);
  const idlePrefetchRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const navigationResumeRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const prependAnchorRef = useRef<{
    active: boolean;
    key: string | null;
    offsetTop: number;
    scrollHeight: number;
    scrollTop: number;
    firstKey: string | null;
    firstSeq: number | null;
    count: number;
  }>({
    active: false,
    key: null,
    offsetTop: 0,
    scrollHeight: 0,
    scrollTop: 0,
    firstKey: null,
    firstSeq: null,
    count: 0
  });

  const capturePrependAnchor = useCallback((el: HTMLElement) => {
    const containerTop = el.getBoundingClientRect().top;
    let anchorKey: string | null = null;
    let anchorOffsetTop = 0;
    const nodes = el.querySelectorAll<HTMLElement>('[data-row-key]');
    for (const node of nodes) {
      const rect = node.getBoundingClientRect();
      if (rect.bottom > containerTop + 1) {
        anchorKey = node.dataset.rowKey || null;
        anchorOffsetTop = rect.top - containerTop;
        break;
      }
    }
    const state = useStore.getState();
    prependAnchorRef.current = {
      active: true,
      key: anchorKey,
      offsetTop: anchorOffsetTop,
      scrollHeight: el.scrollHeight,
      scrollTop: el.scrollTop,
      firstKey: state.thread.rows[0]?.key ?? null,
      firstSeq: state.thread.windowEvents[0]?.sequence ?? null,
      count: state.thread.rows.length
    };
    el.style.overflowAnchor = 'none';
  }, []);

  const isAtBottomRef = useRef(isAtBottom);
  isAtBottomRef.current = isAtBottom;
  const hasEvents = eventCount > 0;

  const detachStickToBottom = useCallback(() => {
    userDetachedRef.current = true;
    isAtBottomRef.current = false;
    stopScroll();
  }, [stopScroll]);

  const followBottom = useCallback((options?: Parameters<typeof scrollToBottom>[0]) => {
    userDetachedRef.current = false;
    return scrollToBottom(options);
  }, [scrollToBottom]);

  // 防止 use-stick-to-bottom 在内容轻微收缩（如工具块收起）且距底 <= 70px 时擅自重新锁死贴底。
  useEffect(() => {
    if (!userDetachedRef.current || !isAtBottom) return;
    const el = scrollRef.current;
    if (el && el.scrollHeight - el.clientHeight - el.scrollTop > 8) {
      isAtBottomRef.current = false;
      stopScroll();
    }
  }, [isAtBottom, scrollRef, stopScroll]);

  const triggerEarlierAuto = useCallback(() => {
    const el = scrollRef.current;
    const state = useStore.getState();
    if (!el || pointerHeld.current) return;
    const navRemaining = navigationUntil.current - performance.now();
    if (navRemaining > 0) {
      // 导航静音窗结束后自动复检一次，避免跳转落点位于顶部预加载区或紧接着上翻时被永久吞掉。
      clearTimeout(navigationResumeRef.current);
      navigationResumeRef.current = setTimeout(() => {
        navigationResumeRef.current = undefined;
        triggerEarlierAuto();
      }, Math.ceil(navRemaining) + 16);
      return;
    }
    if (earlierPending.current || !state.thread.history.hasMore || state.thread.history.loading || state.thread.history.error) return;
    const scrollable = el.scrollHeight - el.clientHeight;
    const toBottom = scrollable - el.scrollTop;
    // 长内容贴底或首屏尚未由 useStickToBottom 贴底时绝不打断贴底；用户一旦上离底部即接管自动加载。
    if (scrollable >= 8 && (toBottom < 8 || (isAtBottomRef.current && el.scrollTop === 0 && lastScrollTop.current === 0))) return;
    const triggerZone = Math.max(760, historyPrefetchDistance(el.clientHeight) * 0.6);
    if (scrollable >= 8 && el.scrollTop > triggerZone) return;
    earlierPending.current = true;
    if (scrollable >= 8) detachStickToBottom();
    capturePrependAnchor(el);
    void requestEarlierHistory().finally(() => {
      if (earlierPending.current) {
        setTimeout(() => {
          earlierPending.current = false;
          if (scrollRef.current) scrollRef.current.style.overflowAnchor = '';
        }, 0);
      }
    });
  }, [capturePrependAnchor, detachStickToBottom, requestEarlierHistory, scrollRef]);

  useLayoutEffect(() => {
    const el = scrollRef.current;
    const prev = prependAnchorRef.current;
    const currentFirstKey = rows[0]?.key ?? null;
    const seqMovedEarlier = prev.firstSeq != null && firstWindowSeq != null && firstWindowSeq < prev.firstSeq;
    const keyPrepended = prev.count > 0 && currentFirstKey !== prev.firstKey && rows.length >= prev.count;
    const prepended = prev.active && (seqMovedEarlier || keyPrepended);

    if (el && prepended) {
      const wasAtBottom = prev.scrollHeight - el.clientHeight - prev.scrollTop < 8;
      if (!wasAtBottom) {
        const containerTop = el.getBoundingClientRect().top;
        let compensated = false;
        if (prev.key) {
          const escaped = typeof CSS !== 'undefined' && typeof CSS.escape === 'function'
            ? CSS.escape(prev.key) : prev.key.replace(/"/g, '\\"');
          const target = el.querySelector<HTMLElement>(`[data-row-key="${escaped}"]`);
          if (target) {
            const newOffsetTop = target.getBoundingClientRect().top - containerTop;
            const drift = newOffsetTop - prev.offsetTop;
            if (Math.abs(drift) > 0.5) {
              el.scrollTop += drift;
              lastScrollTop.current = el.scrollTop;
              lastScrollHeight.current = el.scrollHeight;
            }
            compensated = true;
          }
        }
        if (!compensated && prev.scrollHeight > 0) {
          const deltaHeight = el.scrollHeight - prev.scrollHeight;
          if (deltaHeight > 0) {
            el.scrollTop = prev.scrollTop + deltaHeight;
            lastScrollTop.current = el.scrollTop;
            lastScrollHeight.current = el.scrollHeight;
          }
        }
      }
      el.style.overflowAnchor = '';
      earlierPending.current = false;
      prependAnchorRef.current = {
        active: false,
        key: null,
        offsetTop: 0,
        scrollHeight: el.scrollHeight,
        scrollTop: el.scrollTop,
        firstKey: currentFirstKey,
        firstSeq: firstWindowSeq,
        count: rows.length
      };
      // 若前插后仍位于顶部自动加载区，下一帧自动衔接下一页。
      const latestHistory = useStore.getState().thread.history;
      const scrollable = el.scrollHeight - el.clientHeight;
      if (latestHistory.hasMore && !latestHistory.loading && !latestHistory.error && !pointerHeld.current
        && (scrollable < 8 || el.scrollTop <= Math.max(760, historyPrefetchDistance(el.clientHeight) * 0.6))) {
        if (continueFrameRef.current != null) cancelAnimationFrame(continueFrameRef.current);
        continueFrameRef.current = requestAnimationFrame(() => {
          continueFrameRef.current = undefined;
          triggerEarlierAuto();
        });
      }
    } else if (!prev.active) {
      prependAnchorRef.current = {
        active: false,
        key: null,
        offsetTop: 0,
        scrollHeight: 0,
        scrollTop: 0,
        firstKey: currentFirstKey,
        firstSeq: firstWindowSeq,
        count: rows.length
      };
    }
  }, [rows, eventCount, firstWindowSeq, scrollRef, triggerEarlierAuto]);

  const beforeNavigation = useCallback(() => {
    if (continueFrameRef.current != null) cancelAnimationFrame(continueFrameRef.current);
    continueFrameRef.current = undefined;
    clearTimeout(navigationResumeRef.current);
    navigationResumeRef.current = undefined;
    navigationUntil.current = performance.now() + 250;
  }, []);

  useEffect(() => () => {
    if (continueFrameRef.current != null) cancelAnimationFrame(continueFrameRef.current);
    clearTimeout(idlePrefetchRef.current);
    clearTimeout(navigationResumeRef.current);
  }, []);

  /* 进入带历史的会话后静默空闲预取前一页；依赖仅含 hasEvents/firstWindowSeq，避免流式吐字频繁清零定时器。 */
  useEffect(() => {
    clearTimeout(idlePrefetchRef.current);
    if (!history.hasMore || history.loading || history.error || !hasEvents) return;
    idlePrefetchRef.current = setTimeout(() => {
      const state = useStore.getState();
      if (state.thread.history.hasMore && !state.thread.history.loading && !state.thread.history.error) {
        void state.prefetchEarlier();
      }
    }, 180);
    return () => clearTimeout(idlePrefetchRef.current);
  }, [history.hasMore, history.loading, history.error, hasEvents, firstWindowSeq]);

  const scheduleEarlierFrame = useCallback(() => {
    if (continueFrameRef.current != null) return;
    continueFrameRef.current = requestAnimationFrame(() => {
      continueFrameRef.current = undefined;
      triggerEarlierAuto();
    });
  }, [triggerEarlierAuto]);

  /* 用户刚脱离贴底且已位于顶部预加载区时兜底触发一次，避免 IntersectionObserver 只在穿越边界瞬间触发。 */
  useEffect(() => {
    const el = scrollRef.current;
    if (isAtBottom || !el || !history.hasMore || history.loading || history.error) return;
    const triggerZone = Math.max(760, historyPrefetchDistance(el.clientHeight) * 0.6);
    if (el.scrollTop <= triggerZone) {
      scheduleEarlierFrame();
    }
  }, [isAtBottom, history.hasMore, history.loading, history.error, scrollRef, scheduleEarlierFrame]);

  /* 顶部哨兵 IntersectionObserver：距顶 760px 即在下一帧自动接管加载。 */
  useEffect(() => {
    const rootEl = scrollRef.current;
    const sentinelEl = topSentinelRef.current;
    if (!rootEl || !sentinelEl || !history.hasMore || typeof IntersectionObserver !== 'function') return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) {
          scheduleEarlierFrame();
        }
      },
      { root: rootEl, rootMargin: '760px 0px 0px 0px', threshold: 0 }
    );
    observer.observe(sentinelEl);
    return () => observer.disconnect();
  }, [history.hasMore, scrollRef, scheduleEarlierFrame]);

  const handleScroll = useCallback((event: React.UIEvent<HTMLDivElement>) => {
    const el = event.currentTarget;
    if (event.target !== el) return;
    const threshold = historyPrefetchDistance(el.clientHeight);
    const toTop = el.scrollTop;
    const height = el.scrollHeight;
    const vw = el.clientWidth;
    const vh = el.clientHeight;
    const toBottom = Math.max(0, height - toTop - vh);
    const prevTop = lastScrollTop.current;
    const prevHeight = lastScrollHeight.current;
    const sameViewport = lastViewportRef.current.width === vw && lastViewportRef.current.height === vh;
    const goingUp = prevTop > 0 && toTop < prevTop - 2;
    const goingDown = toTop > prevTop;
    lastScrollTop.current = toTop;
    lastScrollHeight.current = height;
    lastViewportRef.current = { width: vw, height: vh };
    // 流式输出期间 ResizeObserver 可能吞掉部分上滑事件；视口未变且内容未收缩时，哪怕微小上滑也立即解绑贴底。
    if (sameViewport && goingUp && height >= prevHeight - 2 && toBottom > 4) {
      if (isAtBottomRef.current || !userDetachedRef.current) detachStickToBottom();
    } else if (goingDown && toBottom <= 8) {
      userDetachedRef.current = false;
    }
    if (earlierPending.current) capturePrependAnchor(el);
    if (performance.now() < navigationUntil.current) return;
    if (toTop <= threshold && toBottom >= 8 && history.hasMore && !history.loading && !history.error) {
      void useStore.getState().prefetchEarlier();
      if (toTop <= Math.max(760, threshold * 0.6)) {
        scheduleEarlierFrame();
      }
    }
    if (goingDown && toBottom <= threshold) {
      void requestLaterHistory();
    }
  }, [capturePrependAnchor, detachStickToBottom, history.error, history.hasMore, history.loading, requestLaterHistory, scheduleEarlierFrame]);

  const handlePointerDown = useCallback(() => {
    pointerHeld.current = true;
    if (continueFrameRef.current != null) cancelAnimationFrame(continueFrameRef.current);
    continueFrameRef.current = undefined;
  }, []);

  const handlePointerRelease = useCallback(() => {
    pointerHeld.current = false;
    const el = scrollRef.current;
    if (el && el.scrollTop <= Math.max(760, historyPrefetchDistance(el.clientHeight) * 0.6)) {
      scheduleEarlierFrame();
    }
  }, [scrollRef, scheduleEarlierFrame]);

  const handleWheel = useCallback((event: React.WheelEvent<HTMLDivElement>) => {
    const el = event.currentTarget;
    if (event.deltaY < 0) {
      // 无论鼠标停在正文、代码块还是工具滚动区内，只要向上滚轮即立刻解除贴底，彻底避免与流式吐字抢滚。
      if (el.scrollHeight > el.clientHeight + 2) detachStickToBottom();
      if (el.scrollTop <= 12) scheduleEarlierFrame();
    } else if (event.deltaY > 0 && el.scrollHeight - el.clientHeight - el.scrollTop <= 8) {
      userDetachedRef.current = false;
    }
  }, [detachStickToBottom, scheduleEarlierFrame]);

  const handleTouchStart = useCallback((event: React.TouchEvent<HTMLDivElement>) => {
    lastTouchYRef.current = event.touches[0]?.clientY ?? null;
  }, []);

  const handleTouchMove = useCallback((event: React.TouchEvent<HTMLDivElement>) => {
    const y = event.touches[0]?.clientY;
    if (y == null) return;
    const prev = lastTouchYRef.current;
    lastTouchYRef.current = y;
    const el = event.currentTarget;
    // 手指下滑即内容向上翻看历史，立即解除贴底跟随。
    if (prev != null && y > prev + 2 && el.scrollHeight > el.clientHeight + 2) {
      detachStickToBottom();
    }
  }, [detachStickToBottom]);

  const handleTouchEnd = useCallback(() => {
    lastTouchYRef.current = null;
  }, []);

  const handleKeyDown = useCallback((event: React.KeyboardEvent<HTMLDivElement>) => {
    const el = event.currentTarget;
    if (el.scrollHeight <= el.clientHeight + 2) return;
    const target = event.target as HTMLElement | null;
    if (target && (target.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(target.tagName))) return;
    if (event.key === 'PageUp' || event.key === 'Home' || event.key === 'ArrowUp') {
      detachStickToBottom();
    }
  }, [detachStickToBottom]);

  const loadEarlierManually = useCallback(() => {
    stopScroll();
    const el = scrollRef.current;
    if (el) capturePrependAnchor(el);
    earlierPending.current = true;
    void requestEarlierHistory({ force: true }).finally(() => {
      if (earlierPending.current) {
        setTimeout(() => {
          earlierPending.current = false;
          if (scrollRef.current) scrollRef.current.style.overflowAnchor = '';
        }, 0);
      }
    });
  }, [capturePrependAnchor, requestEarlierHistory, scrollRef, stopScroll]);

  useEffect(() => {
    window.addEventListener('pointerup', handlePointerRelease);
    window.addEventListener('pointercancel', handlePointerRelease);
    return () => {
      window.removeEventListener('pointerup', handlePointerRelease);
      window.removeEventListener('pointercancel', handlePointerRelease);
    };
  }, [handlePointerRelease]);

  /* 内容不足一屏时主动补更早的一页，否则历史永远加载不出来。 */
  useEffect(() => {
    const el = scrollRef.current;
    if (!el || !history.hasMore || history.loading || history.error) return;
    if (el.scrollHeight - el.clientHeight < 8) {
      const timer = setTimeout(() => triggerEarlierAuto(), 0);
      return () => clearTimeout(timer);
    }
  }, [rows.length, eventCount, history.hasMore, history.loading, history.error, scrollRef, triggerEarlierAuto]);

  /* 发送消息 / 切换会话后主动贴底。 */
  const lastSignal = useRef(bottomSignal);
  useEffect(() => {
    if (bottomSignal === lastSignal.current) return;
    lastSignal.current = bottomSignal;
    followBottom({ animation: latestAnimation() });
  }, [bottomSignal, followBottom]);

  return {
    history,
    eventCount,
    scrollRef,
    contentRef,
    topSentinelRef,
    isAtBottom,
    scrollToBottom: followBottom,
    stopScroll: detachStickToBottom,
    beforeNavigation,
    handleScroll,
    handlePointerDown,
    handleWheel,
    handleTouchStart,
    handleTouchMove,
    handleTouchEnd,
    handleKeyDown,
    loadEarlierManually,
    requestLaterHistory
  };
}
