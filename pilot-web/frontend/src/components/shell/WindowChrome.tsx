import { useStore } from '../../store.js';

/**
 * 桌面窗口标题带：系统交通灯/窗口按钮所在的独立一层。
 * 只放拖拽区与窗口标题，应用顶栏、侧栏、主区都在它下面一行；
 * 网页与 Linux 系统标题栏不渲染这条带（CSS 默认 display:none），不占高度。
 */
export function WindowChrome() {
  const title = useStore((state) => state.sessionTitle);
  return (
    <div className="window-chrome" aria-hidden="true">
      {title ? <span className="window-chrome-title">{title}</span> : null}
    </div>
  );
}
