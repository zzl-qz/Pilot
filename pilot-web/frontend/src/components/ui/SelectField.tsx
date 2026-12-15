import { useId, type ReactNode, type Ref, type SelectHTMLAttributes } from 'react';
import { Icon } from '../Icon.jsx';

export type SelectFieldSize = 'xs' | 'sm' | 'md' | 'lg';

export interface SelectOption {
  value: string;
  label: string;
  disabled?: boolean;
}

export interface SelectFieldProps extends Omit<SelectHTMLAttributes<HTMLSelectElement>, 'size'> {
  ref?: Ref<HTMLSelectElement>;
  /** Visible label; omit or set `hideLabel` for inline toolbar selects (still requires `aria-label`). */
  label?: string;
  hideLabel?: boolean;
  description?: string;
  error?: string;
  size?: SelectFieldSize;
  options?: readonly SelectOption[];
  wrapperClassName?: string;
  children?: ReactNode;
}

/**
 * 跨平台原生下拉选择包装器：
 * 统一 Windows / macOS / Linux 外观高度、自定义线性箭头、聚焦环与深色下拉选项可读性。
 */
export function SelectField({
  ref,
  id,
  label,
  hideLabel = false,
  description,
  error,
  size = 'md',
  options,
  disabled,
  className,
  wrapperClassName,
  children,
  'aria-describedby': ariaDescribedBy,
  ...rest
}: SelectFieldProps) {
  const autoId = useId();
  const selectId = id ?? autoId;
  const descId = description ? `${selectId}-desc` : undefined;
  const errorId = error ? `${selectId}-error` : undefined;
  const describedBy = [ariaDescribedBy, descId, errorId].filter(Boolean).join(' ') || undefined;

  const wrapperClasses = [
    'pilot-select-field',
    `pilot-select-field--${size}`,
    disabled ? 'is-disabled' : '',
    error ? 'is-invalid' : '',
    wrapperClassName ?? ''
  ].filter(Boolean).join(' ');

  const selectClasses = ['pilot-select-field__control', className ?? ''].filter(Boolean).join(' ');

  return (
    <div className={wrapperClasses}>
      {label && !hideLabel && (
        <label className="pilot-select-field__label" htmlFor={selectId}>
          {label}
        </label>
      )}
      <div className="pilot-select-field__shell">
        <select
          ref={ref}
          id={selectId}
          className={selectClasses}
          disabled={disabled}
          aria-label={hideLabel && label && !rest['aria-label'] ? label : rest['aria-label']}
          aria-invalid={error ? true : rest['aria-invalid']}
          aria-describedby={describedBy}
          {...rest}
        >
          {options
            ? options.map((opt) => (
              <option key={opt.value} value={opt.value} disabled={opt.disabled}>
                {opt.label}
              </option>
            ))
            : children}
        </select>
        <span className="pilot-select-field__chevron" aria-hidden="true">
          <Icon name="chevronDown" />
        </span>
      </div>
      {description && !error && (
        <span id={descId} className="pilot-select-field__hint">{description}</span>
      )}
      {error && (
        <span id={errorId} className="pilot-select-field__error" role="alert">{error}</span>
      )}
    </div>
  );
}
