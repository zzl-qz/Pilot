import type { ReactNode } from 'react';
import {
  EmptyState as AstryxEmptyState,
  type EmptyStateProps as AstryxEmptyStateProps
} from '@astryxdesign/core/EmptyState';

export interface EmptyStateProps extends Omit<AstryxEmptyStateProps, 'isCompact' | 'actions'> {
  /** Single primary action (alias for Astryx `actions`). */
  action?: ReactNode;
  actions?: ReactNode;
  /** Compact density for inspector panes & cards (defaults to true). */
  compact?: boolean;
  isCompact?: boolean;
  /** Removes the hairline border box when rendered inside an already-framed surface. */
  borderless?: boolean;
}

export function EmptyState({
  icon,
  action,
  actions,
  compact = true,
  isCompact,
  borderless = false,
  className,
  ...rest
}: EmptyStateProps) {
  const classes = [
    'pilot-empty-state',
    borderless ? 'pilot-empty-state--borderless' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  return (
    <AstryxEmptyState
      {...rest}
      icon={icon ? <span className="pilot-empty-state__icon">{icon}</span> : undefined}
      actions={actions ?? action}
      isCompact={isCompact ?? compact}
      className={classes}
    />
  );
}
