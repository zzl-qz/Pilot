// 已遵守 Clean Code 规范版本：v1.0
/** 兼容 React 合成事件、原生 DOM 与遗留单测夹具的最小键盘事件结构。 */
interface KeyboardCompositionEvent {
  readonly isComposing?: boolean;
  readonly key?: string;
  readonly keyCode?: number;
  readonly nativeEvent?: {
    readonly isComposing?: boolean;
    readonly keyCode?: number;
  };
}

/**
 * 判断键盘事件是否处于输入法组合态（集中封装跨浏览器与 React 合成事件判定）。
 *
 * @example
 * if (isImeComposing(event)) return;
 */
export function isImeComposing(event: KeyboardCompositionEvent | null | undefined): boolean {
  if (!event) return false;
  if (event.isComposing === true) return true;
  if (event.nativeEvent?.isComposing === true) return true;
  if (event.key === 'Process') return true;
  // 部分旧版 WebKit/React 合成事件与单测夹具仅提供 keyCode 229，统一收敛在此单点处理。
  return event.keyCode === 229 || event.nativeEvent?.keyCode === 229;
}
