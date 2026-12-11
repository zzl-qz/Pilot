import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { ideApi, type FindInFilesResponse, type TextSearchMatch } from '../../lib/ide/ide-api.js';
import { formatIdeShortcut } from '../../lib/ide/ide-keymap.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';

interface IdeFindInFilesModalProps {
  sessionId: string | null;
  workspace: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

function renderHighlightedLine(lineText: string, column: number, matchLength: number) {
  const start = Math.max(0, Math.min(column - 1, lineText.length));
  const end = Math.max(start, Math.min(start + matchLength, lineText.length));
  if (end <= start) return <span>{lineText}</span>;
  return (
    <>
      <span>{lineText.slice(0, start)}</span>
      <mark className="ide-fif-mark">{lineText.slice(start, end)}</mark>
      <span>{lineText.slice(end)}</span>
    </>
  );
}

/** JetBrains IDEA 经典双栏全局代码搜索弹窗（Find in Files · ⌘⇧F / Ctrl+Shift+F）。 */
export function IdeFindInFilesModal({ sessionId, workspace, onSendToChat }: IdeFindInFilesModalProps) {
  const open = useIdeStore((s) => s.searchModal === 'find-in-files');

  const [query, setQuery] = useState('');
  const [glob, setGlob] = useState('');
  const [caseSensitive, setCaseSensitive] = useState(false);
  const [wholeWord, setWholeWord] = useState(false);
  const [regex, setRegex] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [result, setResult] = useState<FindInFilesResponse | null>(null);
  const [activeIndex, setActiveIndex] = useState(0);

  const inputRef = useRef<HTMLInputElement | null>(null);
  const listRef = useRef<HTMLDivElement | null>(null);
  const prevFocusRef = useRef<HTMLElement | null>(null);
  const reqSeq = useRef(0);

  const close = useCallback(() => {
    useIdeStore.getState().setSearchModal(null);
    const prev = prevFocusRef.current;
    prevFocusRef.current = null;
    if (prev && prev.isConnected && typeof prev.focus === 'function') {
      requestAnimationFrame(() => prev.focus());
    }
  }, []);

  useEffect(() => {
    if (!open) return;
    if (typeof document !== 'undefined' && document.activeElement instanceof HTMLElement) {
      prevFocusRef.current = document.activeElement;
    }
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame(() => {
        inputRef.current?.focus();
        inputRef.current?.select();
      })
      : 0;
    return () => { if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf); };
  }, [open]);

  useEffect(() => {
    if (!open || !sessionId) return;
    const trimmed = query.trim();
    if (!trimmed) {
      setResult(null);
      setError('');
      setLoading(false);
      return;
    }
    const controller = new AbortController();
    const seq = ++reqSeq.current;
    setLoading(true);
    setError('');
    const timer = setTimeout(() => {
      void ideApi.findInFiles(sessionId, trimmed, {
        caseSensitive,
        wholeWord,
        regex,
        glob: glob.trim() || undefined,
        limit: 160,
        signal: controller.signal
      })
        .then((res) => {
          if (reqSeq.current !== seq) return;
          setResult(res);
          setActiveIndex(0);
          setLoading(false);
        })
        .catch((err) => {
          if (controller.signal.aborted || reqSeq.current !== seq) return;
          setLoading(false);
          setError(errorInfo(err).message || '全文搜索失败');
        });
    }, 150);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [open, sessionId, query, glob, caseSensitive, wholeWord, regex]);

  const items = useMemo<TextSearchMatch[]>(() => result?.items ?? [], [result]);
  const safeIndex = items.length > 0 ? Math.min(activeIndex, items.length - 1) : -1;
  const selected = safeIndex >= 0 ? items[safeIndex] : null;

  useEffect(() => {
    if (!open) return;
    const activeEl = listRef.current?.querySelector<HTMLElement>('[aria-selected="true"]');
    activeEl?.scrollIntoView?.({ block: 'nearest' });
  }, [safeIndex, open]);

  const jumpToMatch = useCallback(async (match: TextSearchMatch) => {
    close();
    await useIdeStore.getState().openFile(sessionId, workspace, match.path, {
      line: match.line,
      column: match.column
    });
  }, [close, sessionId, workspace]);

  const askPilotAboutMatch = useCallback(async (match: TextSearchMatch) => {
    if (!onSendToChat) return;
    const snippet = [...match.beforeLines, match.lineText, ...match.afterLines].join('\n');
    const prompt = `请查看 \`${match.path}:${match.line}\` 附近关于 \`${query.trim()}\` 的代码实现与上下文，帮我分析其作用或潜在问题：\n\`\`\`\n${snippet}\n\`\`\``;
    close();
    await onSendToChat(prompt);
  }, [onSendToChat, query, close]);

  if (!open) return null;

  const shortcutHint = formatIdeShortcut('find-in-files', 'jetbrains');

  const handleKeyDown = (event: React.KeyboardEvent) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Escape') {
      event.preventDefault();
      close();
      return;
    }
    if (event.key === 'ArrowDown' && items.length > 0) {
      event.preventDefault();
      setActiveIndex((prev) => (prev + 1) % items.length);
      return;
    }
    if (event.key === 'ArrowUp' && items.length > 0) {
      event.preventDefault();
      setActiveIndex((prev) => (prev - 1 + items.length) % items.length);
      return;
    }
    if (event.key === 'Enter' && selected) {
      event.preventDefault();
      void jumpToMatch(selected);
    }
  };

  return (
    <div
      className="ide-se-backdrop"
      role="presentation"
      onMouseDown={(event) => { if (event.target === event.currentTarget) close(); }}
    >
      <div
        id="ide-find-in-files-modal"
        className="ide-se-dialog ide-fif-dialog"
        role="dialog"
        aria-modal="true"
        aria-label="全局代码搜索 (Find in Files)"
        onKeyDown={handleKeyDown}
      >
        <div className="ide-se-header">
          <div className="ide-se-title-row">
            <span className="ide-fif-title">
              <IdeIcon name="find-in-files" colored />
              <span>全局代码搜索 (Find in Files)</span>
            </span>
            <div className="ide-se-header-meta">
              <span className="ide-se-hint">{shortcutHint} · ↑↓ 预览 · Enter 跳转</span>
              <IconActionButton size="xs" variant="ghost" label="关闭全局搜索" icon={<Icon name="close" />} onClick={close} />
            </div>
          </div>

          <div className="ide-fif-controls">
            <div className="ide-se-input-wrap ide-fif-query-wrap">
              <Icon name="search" className="ide-se-input-icon" />
              <input
                ref={inputRef}
                id="ide-fif-input"
                type="text"
                className="ide-se-input"
                value={query}
                placeholder="输入代码关键词、类名、方法名或正则…"
                aria-label="全局代码搜索关键词"
                onChange={(e) => setQuery(e.target.value)}
              />
              <div className="ide-fif-flags" role="group" aria-label="搜索选项">
                <ActionButton
                  size="xs"
                  variant="ghost"
                  active={caseSensitive}
                  title="区分大小写 (Match Case)"
                  onClick={() => setCaseSensitive((v) => !v)}
                >
                  Cc
                </ActionButton>
                <ActionButton
                  size="xs"
                  variant="ghost"
                  active={wholeWord}
                  title="全词匹配 (Whole Words)"
                  onClick={() => setWholeWord((v) => !v)}
                >
                  W
                </ActionButton>
                <ActionButton
                  size="xs"
                  variant="ghost"
                  active={regex}
                  title="正则表达式 (Regex)"
                  onClick={() => setRegex((v) => !v)}
                >
                  .*
                </ActionButton>
              </div>
            </div>

            <div className="ide-fif-glob-wrap">
              <span className="ide-fif-glob-label">掩码</span>
              <input
                id="ide-fif-glob"
                type="text"
                className="ide-fif-glob-input"
                value={glob}
                placeholder="*.java / src/**"
                aria-label="文件路径掩码过滤"
                onChange={(e) => setGlob(e.target.value)}
              />
            </div>
          </div>
        </div>

        <div ref={listRef} className="ide-se-list ide-fif-list" role="listbox" aria-label="代码命中列表">
          {!sessionId && <div className="ide-se-empty">请先绑定会话与工作区后再搜索代码。</div>}
          {sessionId && !query.trim() && (
            <div className="ide-se-empty">输入任意代码文本即可跨工作区全文检索，支持 Cc 大小写 / W 全词 / .* 正则与路径掩码。</div>
          )}
          {loading && <div className="ide-se-empty">正在扫描工作区代码…</div>}
          {!loading && error && <div className="ide-se-empty is-error">{error}</div>}
          {!loading && !error && query.trim() && items.length === 0 && (
            <div className="ide-se-empty">没有找到匹配“{query.trim()}”的代码行</div>
          )}
          {!loading && items.map((item, idx) => {
            const isSelected = idx === safeIndex;
            const fileName = item.path.split('/').pop() || item.path;
            return (
              <ActionButton
                key={`${item.path}:${item.line}:${item.column}:${idx}`}
                role="option"
                variant="ghost"
                size="xs"
                aria-selected={isSelected}
                className={`ide-fif-row${isSelected ? ' is-active' : ''}`}
                onMouseEnter={() => setActiveIndex(idx)}
                onClick={() => { void jumpToMatch(item); }}
              >
                <span className="ide-fif-row-code">
                  <IdeFileIcon name={fileName} />
                  <span className="ide-fif-line-snippet">
                    {renderHighlightedLine(item.lineText, item.column, item.matchLength)}
                  </span>
                </span>
                <span className="ide-fif-row-loc" title={`${item.path}:${item.line}`}>
                  {item.path}:{item.line}
                </span>
              </ActionButton>
            );
          })}
        </div>

        {selected && (
          <div className="ide-fif-preview" aria-label="命中代码上下文预览">
            <div className="ide-fif-preview-head">
              <span className="ide-fif-preview-path">
                <IdeFileIcon name={selected.path.split('/').pop() || selected.path} />
                <span>{selected.path}:{selected.line}:{selected.column}</span>
              </span>
              <div className="ide-fif-preview-ops">
                {onSendToChat && (
                  <ActionButton
                    size="xs"
                    variant="subtle"
                    icon={<IdeIcon name="sparkle" colored />}
                    onClick={() => { void askPilotAboutMatch(selected); }}
                  >
                    发给 Pilot 分析
                  </ActionButton>
                )}
                <ActionButton size="xs" variant="primary" onClick={() => { void jumpToMatch(selected); }}>
                  打开并定位
                </ActionButton>
              </div>
            </div>
            <pre className="ide-fif-preview-code">
              {selected.beforeLines.map((line, i) => (
                <div key={`b-${i}`} className="ide-fif-ctx-line">
                  <span className="ide-fif-ln">{selected.line - selected.beforeLines.length + i}</span>
                  <span>{line}</span>
                </div>
              ))}
              <div className="ide-fif-ctx-line is-hit">
                <span className="ide-fif-ln">{selected.line}</span>
                <span>{renderHighlightedLine(selected.lineText, selected.column, selected.matchLength)}</span>
              </div>
              {selected.afterLines.map((line, i) => (
                <div key={`a-${i}`} className="ide-fif-ctx-line">
                  <span className="ide-fif-ln">{selected.line + i + 1}</span>
                  <span>{line}</span>
                </div>
              ))}
            </pre>
          </div>
        )}

        <footer className="ide-se-footer">
          <span>
            {result
              ? `共命中 ${result.totalMatches} 处 · 涉及 ${result.fileCount} 个文件${result.truncated ? '（已截断，请收窄条件）' : ''}`
              : '支持快捷键 ⌘⇧F / Ctrl+Shift+F 随时唤起'}
          </span>
          {result?.truncated && <StatusPill tone="warn" size="sm">结果已上限截断</StatusPill>}
        </footer>
      </div>
    </div>
  );
}
