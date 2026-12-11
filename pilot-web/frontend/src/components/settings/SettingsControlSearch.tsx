import { useEffect, useRef, type KeyboardEvent } from 'react';
import { type SettingsControlItem } from '../../lib/settings-index.js';
import { ActionButton } from '../ui/ActionButton.js';

interface SettingsControlSearchProps {
  query: string;
  matches: readonly SettingsControlItem[];
  activeIndex: number;
  onActiveIndexChange: (index: number) => void;
  onSelect: (item: SettingsControlItem) => void;
  onClear?: () => void;
}

export function SettingsControlSearch({
  query,
  matches,
  activeIndex,
  onActiveIndexChange,
  onSelect,
  onClear
}: SettingsControlSearchProps) {
  const listRef = useRef<HTMLDivElement>(null);
  const trimmed = query.trim();

  useEffect(() => {
    if (!trimmed || !matches.length) return;
    const node = listRef.current?.querySelector<HTMLElement>(`[data-control-index="${activeIndex}"]`);
    node?.scrollIntoView?.({ block: 'nearest' });
  }, [activeIndex, matches.length, trimmed]);

  if (!trimmed) return null;

  function handleListKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.key === 'Escape' && onClear) {
      event.preventDefault();
      event.stopPropagation();
      onClear();
      return;
    }
    if (!matches.length) return;
    if (event.key === 'ArrowDown') {
      event.preventDefault();
      onActiveIndexChange((activeIndex + 1) % matches.length);
    } else if (event.key === 'ArrowUp') {
      event.preventDefault();
      onActiveIndexChange((activeIndex - 1 + matches.length) % matches.length);
    } else if (event.key === 'Enter') {
      event.preventDefault();
      onSelect(matches[activeIndex] ?? matches[0]);
    }
  }

  return (
    <div
      id="settings-control-search"
      className="settings-control-search"
      aria-label="控件级设置搜索结果"
      onKeyDown={handleListKeyDown}
    >
      <div className="settings-control-search-head">
        <span className="settings-control-search-summary" role="status">
          {matches.length > 0 ? `匹配到 ${matches.length} 项具体设置` : '没有匹配的具体设置控件'}
        </span>
        {matches.length > 0 && (
          <span className="settings-control-search-hint">↑↓ 选择 · Enter 跳转定位</span>
        )}
      </div>
      {matches.length > 0 && (
        <div
          ref={listRef}
          className="settings-control-list"
          role="listbox"
          aria-label="匹配的设置控件"
        >
          {matches.map((item, index) => {
            const selected = index === activeIndex;
            return (
              <ActionButton
                key={item.id}
                role="option"
                variant="ghost"
                size="sm"
                label={`${item.label}（${item.sectionLabel}）`}
                aria-selected={selected}
                data-control-index={index}
                className={`settings-control-item${selected ? ' is-selected' : ''}`}
                onMouseEnter={() => { if (activeIndex !== index) onActiveIndexChange(index); }}
                onClick={() => onSelect(item)}
              >
                <span className="settings-control-copy">
                  <span className="settings-control-top">
                    <strong className="settings-control-label">{item.label}</strong>
                    <span className="settings-control-badge">{item.sectionLabel}</span>
                  </span>
                  <span className="settings-control-desc">{item.description}</span>
                </span>
              </ActionButton>
            );
          })}
        </div>
      )}
    </div>
  );
}
