import { memo, useEffect, useLayoutEffect, useRef } from 'react';
import { useStore } from '../store.js';
import { createBlockStreamRenderer } from '../lib/content/markdown-stream.js';
import {
  cleanupMarkdownSandboxes,
  destroyDetachedSandboxes,
  markdownBlockRecords,
  patchMarkdownBlock,
  type MarkdownRenderOptions
} from '../lib/content/markdown-render.js';
import { nextSmoothLength, safeSliceLength } from '../lib/content/stream-smoother.js';

export interface MarkdownBodyProps extends MarkdownRenderOptions {
  text?: string | null;
  streaming?: boolean;
}

let reducedMotionQuery: MediaQueryList | null | undefined;
function prefersReducedMotion() {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return false;
  if (reducedMotionQuery === undefined) {
    reducedMotionQuery = window.matchMedia('(prefers-reduced-motion: reduce)');
  }
  return Boolean(reducedMotionQuery?.matches);
}

/**
 * 历史与流式回复共享块级增量渲染器：
 * - 非流式文本同步落位，切换会话/回放历史零延迟；
 * - 流式文本通过 rAF + 后台定时兜底自适应平滑消化突发块，结合就地尾块修补与延迟富预览，消除跳动与闪烁。
 */
export const MarkdownBody = memo(function MarkdownBody({
  text,
  streaming = false,
  workspace,
  resolveImageUrl,
  resolveLinkFile,
  openFile
}: MarkdownBodyProps) {
  const storeWorkspace = useStore((s) => s.workspace || s.draftSession?.workspace || '');
  const effectiveWorkspace = workspace ?? storeWorkspace;
  const ref = useRef<HTMLDivElement>(null);
  const renderer = useRef<ReturnType<typeof createBlockStreamRenderer> | null>(null);
  const targetRef = useRef('');
  const shownLenRef = useRef(0);
  const initializedRef = useRef(false);
  const streamingRef = useRef(false);
  const rafRef = useRef<number | undefined>(undefined);
  const timerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const renderOptionsRef = useRef<MarkdownRenderOptions>({ workspace: effectiveWorkspace, resolveImageUrl, resolveLinkFile, openFile });
  const appliedOptionsRef = useRef<MarkdownRenderOptions>({ workspace: effectiveWorkspace, resolveImageUrl, resolveLinkFile, openFile });

  const fullText = text || '';

  useLayoutEffect(() => {
    const element = ref.current;
    if (!element) return;
    const nextOptions: MarkdownRenderOptions = { workspace: effectiveWorkspace, resolveImageUrl, resolveLinkFile, openFile };
    const optionsChanged =
      appliedOptionsRef.current.workspace !== nextOptions.workspace
      || appliedOptionsRef.current.resolveImageUrl !== nextOptions.resolveImageUrl
      || appliedOptionsRef.current.resolveLinkFile !== nextOptions.resolveLinkFile
      || appliedOptionsRef.current.openFile !== nextOptions.openFile;
    appliedOptionsRef.current = nextOptions;
    renderOptionsRef.current = nextOptions;
    if (optionsChanged && renderer.current) {
      cleanupMarkdownSandboxes(element);
      renderer.current.reset();
    }
    renderer.current ??= createBlockStreamRenderer(element, {
      parse: (lines, offset, opts) => markdownBlockRecords(lines, offset, {
        ...(typeof opts === 'number' ? { depth: opts } : opts),
        ...renderOptionsRef.current
      }),
      patch: patchMarkdownBlock
    });

    const cancelPending = () => {
      if (rafRef.current != null && typeof cancelAnimationFrame === 'function') {
        cancelAnimationFrame(rafRef.current);
      }
      clearTimeout(timerRef.current);
      rafRef.current = undefined;
      timerRef.current = undefined;
    };

    targetRef.current = fullText;
    streamingRef.current = streaming;

    // 首次挂载（如切会话/重连恢复已生成文本）、非流式、后台标签、减少动效、文本缩短/重置、或增量很小：立刻全量渲染
    const hidden = typeof document !== 'undefined' && document.hidden;
    const isInitialMount = !initializedRef.current;
    initializedRef.current = true;
    const immediate = isInitialMount
      || optionsChanged
      || !streaming
      || hidden
      || prefersReducedMotion()
      || fullText.length <= shownLenRef.current
      || fullText.length - shownLenRef.current <= 6;

    const updateDom = (value: string, live: boolean) => {
      const prevHosts = Array.from(element.querySelectorAll('.md-preview.is-sandbox'));
      renderer.current?.update(value, { streaming: live });
      if (prevHosts.length) destroyDetachedSandboxes(prevHosts);
    };

    if (immediate) {
      cancelPending();
      shownLenRef.current = fullText.length;
      updateDom(fullText, streaming);
      return;
    }

    // 已有待执行帧时仅更新 targetRef，避免每次流式 delta 都在 useLayoutEffect 里同步额外重绘一帧。
    if (rafRef.current != null || timerRef.current != null) return;

    const step = () => {
      cancelPending();
      const target = targetRef.current;
      const live = streamingRef.current;
      const hiddenNow = typeof document !== 'undefined' && document.hidden;
      if (!live || hiddenNow || prefersReducedMotion() || target.length <= shownLenRef.current) {
        shownLenRef.current = target.length;
        updateDom(target, live);
        return;
      }
      const nextLen = safeSliceLength(target, nextSmoothLength(shownLenRef.current, target.length, false));
      shownLenRef.current = nextLen;
      updateDom(target.slice(0, nextLen), live);
      if (nextLen < target.length) {
        timerRef.current = setTimeout(step, 40);
        if (typeof requestAnimationFrame === 'function') {
          rafRef.current = requestAnimationFrame(step);
        }
      }
    };

    step();
  }, [fullText, streaming, effectiveWorkspace, resolveImageUrl, resolveLinkFile, openFile]);

  useEffect(() => () => {
    if (rafRef.current != null && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(rafRef.current);
    }
    clearTimeout(timerRef.current);
    rafRef.current = undefined;
    timerRef.current = undefined;
    cleanupMarkdownSandboxes(ref.current);
    renderer.current?.reset();
  }, []);

  return <div ref={ref} className={`bubble-md${streaming ? ' is-streaming' : ''}`} />;
});
