import { useCallback, useEffect, useRef, useState } from 'react';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';

/** 跨平台跳转到指定行:列弹窗（Go to Line:Column，快捷键跟随当前键位方案）。 */
export function IdeGoToLineModal() {
  const open = useIdeStore((s) => s.searchModal === 'goto-line');
  const keymap = useIdeStore((s) => s.keymap);
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const tabs = useIdeStore((s) => s.tabs);
  const activeTab = tabs.find((t) => t.path === activeTabPath) ?? null;

  const [raw, setRaw] = useState('');
  const [error, setError] = useState('');
  const inputRef = useRef<HTMLInputElement | null>(null);

  const close = useCallback(() => {
    useIdeStore.getState().setSearchModal(null);
  }, []);

  useEffect(() => {
    if (!open) return;
    setError('');
    setRaw(activeTab ? `${activeTab.cursorLine}:${activeTab.cursorCol}` : '1');
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame(() => {
        inputRef.current?.focus();
        inputRef.current?.select();
      })
      : 0;
    return () => { if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf); };
  }, [open, activeTab?.path]);

  if (!open) return null;

  const totalLines = activeTab ? Math.max(1, activeTab.content.split('\n').length) : 1;
  const hint = formatIdeShortcut('goto-line', keymap);

  const submit = () => {
    if (!activeTab) { close(); return; }
    const match = /^\s*(\d+)(?:\s*[:：,]\s*(\d+))?\s*$/.exec(raw);
    if (!match) {
      setError('请输入有效行号，如 42 或 42:12');
      return;
    }
    const line = Math.max(1, Math.min(totalLines, Number(match[1])));
    const col = match[2] ? Math.max(1, Number(match[2])) : 1;
    useIdeStore.getState().revealTabLine(activeTab.path, line, col);
    close();
  };

  return (
    <div
      className="ide-se-backdrop"
      role="presentation"
      onMouseDown={(event) => { if (event.target === event.currentTarget) close(); }}
    >
      <div
        id="ide-goto-line-modal"
        className="ide-se-dialog ide-goto-dialog"
        role="dialog"
        aria-modal="true"
        aria-label="跳转到行:列"
        onKeyDown={(event) => {
          if (isImeComposing(event)) return;
          if (event.key === 'Escape') { event.preventDefault(); close(); }
          if (event.key === 'Enter') { event.preventDefault(); submit(); }
        }}
      >
        <div className="ide-se-header">
          <div className="ide-se-title-row">
            <span className="ide-fif-title">
              <IdeIcon name="goto-line" colored />
              <span>跳转到行:列</span>
            </span>
            <div className="ide-se-header-meta">
              <kbd className="ide-kbd">{hint}</kbd>
              <IconActionButton size="xs" variant="ghost" label="关闭跳转弹窗" icon={<Icon name="close" />} onClick={close} />
            </div>
          </div>
          <div className="ide-se-input-wrap">
            <input
              ref={inputRef}
              id="ide-goto-line-input"
              type="text"
              className="ide-se-input"
              value={raw}
              placeholder={`输入 1..${totalLines} 或 行:列（如 42:8）`}
              aria-label="输入目标行号与列号"
              onChange={(e) => { setRaw(e.target.value); if (error) setError(''); }}
            />
            <ActionButton size="xs" variant="primary" onClick={submit}>跳转</ActionButton>
          </div>
          {error && <div className="ide-inline-error">{error}</div>}
          <div className="ide-goto-hint">
            {activeTab ? `${activeTab.title} · 共 ${totalLines} 行 · 当前 L${activeTab.cursorLine}:C${activeTab.cursorCol}` : '当前未打开文件'}
          </div>
        </div>
      </div>
    </div>
  );
}
