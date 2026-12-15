import type { CSSProperties, HTMLAttributes } from 'react';

export type SkeletonVariant = 'text' | 'rect' | 'circle' | 'pill';

export interface SkeletonProps extends HTMLAttributes<HTMLSpanElement> {
  variant?: SkeletonVariant;
  width?: number | string;
  height?: number | string;
}

function toSize(value?: number | string): string | undefined {
  if (value === undefined) return undefined;
  return typeof value === 'number' ? `${value}px` : value;
}

/** 单块令牌化骨架占位：复用 base.css `.pilot-shimmer`，遵守 `prefers-reduced-motion`。 */
export function Skeleton({
  variant = 'text',
  width,
  height,
  className,
  style,
  ...rest
}: SkeletonProps) {
  const classes = [
    'pilot-skeleton',
    `pilot-skeleton--${variant}`,
    'pilot-shimmer',
    className ?? ''
  ].filter(Boolean).join(' ');

  const mergedStyle: CSSProperties = {
    ...style,
    ...(width !== undefined ? { width: toSize(width) } : null),
    ...(height !== undefined ? { height: toSize(height) } : null)
  };

  return <span className={classes} style={mergedStyle} aria-hidden="true" {...rest} />;
}

const DEFAULT_LINE_WIDTHS = ['92%', '76%', '60%', '84%', '48%'] as const;

export interface SkeletonLinesProps extends HTMLAttributes<HTMLDivElement> {
  lines?: number;
  /** Accessible status label announced to screen readers while loading. */
  label?: string;
  /** Compact spacing for popovers and dense lists. */
  compact?: boolean;
  /** Optional explicit width pattern per line. */
  widths?: readonly (number | string)[];
}

/** 多行文本/列表加载骨架：自然交错宽度，保持布局稳定、零跳动。 */
export function SkeletonLines({
  lines = 3,
  label = '正在加载',
  compact = false,
  widths = DEFAULT_LINE_WIDTHS,
  className,
  ...rest
}: SkeletonLinesProps) {
  const count = Math.max(1, Math.min(12, Math.floor(lines)));
  const classes = [
    'pilot-skeleton-lines',
    compact ? 'pilot-skeleton-lines--compact' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  return (
    <div className={classes} role="status" aria-label={label} aria-busy="true" {...rest}>
      {Array.from({ length: count }, (_, index) => (
        <Skeleton
          key={index}
          variant="text"
          width={widths[index % widths.length]}
        />
      ))}
    </div>
  );
}
