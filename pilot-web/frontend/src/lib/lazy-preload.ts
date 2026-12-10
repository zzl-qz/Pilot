import { createElement, lazy, type ComponentType } from 'react';

type PropsOf<C> = C extends ComponentType<infer P> ? P & object : never;

/** preload：提前把代码块拉下来；完成后再渲染就是同步的，不会经过 Suspense。 */
export type PreloadableComponent<C extends ComponentType<never>> =
  ((props: PropsOf<C>) => ReturnType<typeof createElement>) & { preload(): Promise<void> };

/**
 * 可预载的 lazy。
 * React.lazy 首次渲染一定会先挂起一次，而 Suspense 显示过 fallback 后会把真实内容再压后最多 300ms，
 * 即使代码块早已在内存里，打开设置/命令面板也会白白慢上一拍。预载完成后直接渲染真实组件就能绕开。
 */
export function lazyPreloadable<C extends ComponentType<never>>(
  load: () => Promise<{ default: C }>,
  options: { idle?: boolean } = {}
): PreloadableComponent<C> {
  let loaded: C | null = null;
  const remember = (module: { default: C }) => { loaded = module.default; return module; };
  const Lazy = lazy(() => load().then(remember) as unknown as Promise<{ default: ComponentType<PropsOf<C>> }>);
  const render = (props: PropsOf<C>) => createElement((loaded ?? Lazy) as unknown as ComponentType<PropsOf<C>>, props);
  const preload = () => load().then(remember).then(() => undefined);
  if (options.idle) scheduleIdlePreload(preload);
  return Object.assign(render, { preload });
}

/** 浏览器空闲后再悄悄拉代码块；失败就算了，真用到时 React.lazy 会重新加载并走错误边界。 */
export function scheduleIdlePreload(task: () => Promise<unknown>) {
  if (typeof window === 'undefined' || typeof globalThis.setTimeout !== 'function') return;
  const run = () => { void task().catch(() => {}); };
  if (typeof window.requestIdleCallback === 'function') window.requestIdleCallback(run, { timeout: 4000 });
  else globalThis.setTimeout(run, 1500);
}
