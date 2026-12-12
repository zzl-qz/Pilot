import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { parseHunkHeader } from './diff-window.js';

/**
 * Codex/Antigravity 风格 Hunk 标题头：展示行号范围胶囊、函数上下文标签与单块折叠切换。
 */
export function DiffHunkLabel({
  rawText,
  hunkIndex,
  collapsed,
  hiddenCount,
  onToggleCollapse,
}: {
  rawText: string;
  hunkIndex: number;
  collapsed: boolean;
  hiddenCount: number;
  onToggleCollapse: (hunkIndex: number) => void;
}) {
  const parsed = parseHunkHeader(rawText);
  return (
    <div className="diff-hunk-frame" title={rawText}>
      <ActionButton
        size="xs"
        variant="ghost"
        className={`diff-hunk-toggle${collapsed ? ' is-collapsed' : ''}`}
        label={collapsed ? `展开改动块 ${parsed.rangeLabel}` : `折叠改动块 ${parsed.rangeLabel}`}
        aria-expanded={!collapsed}
        onClick={() => onToggleCollapse(hunkIndex)}
      >
        <Icon name="chevron" className="diff-hunk-chevron" />
        <span className="diff-hunk-range">{parsed.rangeLabel}</span>
      </ActionButton>
      {parsed.contextLabel && (
        <span className="diff-hunk-context">{parsed.contextLabel}</span>
      )}
      {collapsed && hiddenCount > 0 && (
        <span className="diff-hunk-collapsed-count">{`已折叠 ${hiddenCount} 行`}</span>
      )}
    </div>
  );
}
