import type { HTMLAttributes, ReactNode, Ref } from 'react';

export interface PanelHeaderProps extends Omit<HTMLAttributes<HTMLElement>, 'title'> {
  ref?: Ref<HTMLElement>;
  title: ReactNode;
  subtitle?: ReactNode;
  /** Optional counter displayed as a mono tabular-nums badge next to the title. */
  count?: number | string;
  /** Optional inline metadata slot after title/count. */
  meta?: ReactNode;
  /** Trailing-aligned action controls (ActionButton / IconActionButton). */
  actions?: ReactNode;
  /** Uses 36px compact header height instead of 44px. */
  compact?: boolean;
  /** Omits bottom hairline divider when embedded inside bordered cards. */
  borderless?: boolean;
  headingAs?: 'h2' | 'h3' | 'h4' | 'div';
}

export function PanelHeader({
  ref,
  title,
  subtitle,
  count,
  meta,
  actions,
  compact = false,
  borderless = false,
  headingAs = 'h3',
  className,
  ...rest
}: PanelHeaderProps) {
  const HeadingTag = headingAs;
  const classes = [
    'pilot-panel-header',
    compact ? 'pilot-panel-header--compact' : '',
    borderless ? 'pilot-panel-header--borderless' : '',
    className ?? ''
  ].filter(Boolean).join(' ');

  return (
    <header ref={ref} className={classes} {...rest}>
      <div className="pilot-panel-header__main">
        <div className="pilot-panel-header__title-row">
          <HeadingTag className="pilot-panel-header__title">{title}</HeadingTag>
          {count !== undefined && <span className="pilot-panel-header__count">{count}</span>}
          {meta && <span className="pilot-panel-header__meta">{meta}</span>}
        </div>
        {subtitle && <p className="pilot-panel-header__subtitle">{subtitle}</p>}
      </div>
      {actions && <div className="pilot-panel-header__actions">{actions}</div>}
    </header>
  );
}
