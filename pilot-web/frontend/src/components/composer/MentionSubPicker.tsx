import { useCallback, useEffect, useRef, useState, type RefObject } from 'react';
import type { MessageLibraryPage } from '../../types/server.js';
import type { MentionSubPickerKind } from '../../lib/mention.js';
import type { ComposerInputHandle } from './useComposerAttachments.js';
import { apiJson } from '../../api.js';
import { useStore } from '../../store.js';
import { ActionButton } from '../ui/ActionButton.js';

const SUB_PICKER_DEBOUNCE_MS = 140;

interface RuleListItem { id: string; path: string; label: string; kind: string; line: number; excerpt: string }
interface SymbolListItem { name: string; kind: string; path: string; line: number }

export interface SubPickerOption {
  kind: 'subpicker';
  subKind: MentionSubPickerKind;
  id: string;
  badge: string;
  title: string;
  status: string;
  description: string;
  insertValue: string;
  chipBadge: string;
  chipLabel: string;
  chipTitle: string;
}

export interface SubPickerState {
  kind: MentionSubPickerKind;
  query: string;
  items: SubPickerOption[];
  loading: boolean;
  error: string;
}

export function isSubPickerOption(value: unknown): value is SubPickerOption {
  return typeof value === 'object' && value !== null && (value as { kind?: unknown }).kind === 'subpicker';
}

const clipText = (text: string, max: number) => {
  const clean = String(text || '').replace(/\s+/g, ' ').trim();
  return clean.length <= max ? clean : `${clean.slice(0, Math.max(1, max - 1))}…`;
};

const cleanHistoryTitle = (title: string) =>
  clipText(String(title || '未命名对话').replace(/[\[\]\r\n]+/g, ' '), 24);

/** 将光标前正在输入的 `@...` 替换为纯文本（如 `@rules:`），保留光标并立即进入子选择器。 */
export function replaceAtTriggerWithText(input: ComposerInputHandle | null, replacement: string): void {
  const root = input?.root;
  if (!input || !root) return;
  const sel = typeof window !== 'undefined' ? window.getSelection() : null;
  if (sel && sel.rangeCount > 0) {
    const caret = sel.getRangeAt(0);
    if (caret.collapsed && root.contains(caret.endContainer) && caret.endContainer.nodeType === Node.TEXT_NODE) {
      const before = input.textBeforeCaret?.() || '';
      const match = before.match(/(?:^|\s)(@[^\s@\uFFFC]*)$/);
      if (match) {
        const textNode = caret.endContainer as Text;
        const val = textNode.nodeValue || '';
        const end = caret.endOffset;
        const start = Math.max(0, end - match[1].length);
        if (val.slice(start, end) === match[1]) {
          textNode.nodeValue = `${val.slice(0, start)}${replacement}${val.slice(end)}`;
          const nextRange = document.createRange();
          nextRange.setStart(textNode, start + replacement.length);
          nextRange.collapse(true);
          sel.removeAllRanges();
          sel.addRange(nextRange);
          input.notifyChange();
          input.focus();
          return;
        }
      }
    }
  }
  input.appendText(replacement);
  input.focusEnd();
}

/** 复用 mention 芯片样式展示 `@rules:` / `@history[...]` / `@symbol:` 选定结果。 */
export function decorateSubPickerChip(root: HTMLElement | null | undefined, option: SubPickerOption): void {
  if (!root) return;
  const chips = root.querySelectorAll<HTMLElement>('[data-chip="mention"]:not([data-context])');
  const chip = chips.length ? chips[chips.length - 1] : null;
  if (!chip || chip.dataset.path !== option.insertValue) return;
  chip.classList.add('is-context-mention');
  chip.dataset.context = option.subKind;
  chip.title = option.chipTitle;
  const badge = chip.querySelector<HTMLElement>('.chip-badge');
  if (badge) { badge.className = 'chip-badge is-context'; badge.textContent = option.chipBadge; }
  const name = chip.querySelector<HTMLElement>('.chip-name');
  if (name) name.textContent = option.chipLabel;
}

function buildRecentSessionHistoryOptions(): SubPickerOption[] {
  const state = useStore.getState();
  const sideIds = new Set((state.sideChats.items || []).map((item) => item.id));
  const list: SubPickerOption[] = [];
  for (const session of state.sessions || []) {
    if (session.isBlank || sideIds.has(session.id)) continue;
    const title = cleanHistoryTitle(session.title || '新对话');
    list.push({
      kind: 'subpicker', subKind: 'history', id: `hist-sess:${session.id}`,
      badge: '近期会话', title, status: session.id === state.sessionId ? '当前会话' : '历史会话',
      description: session.workspace || '引用该会话近期对话摘要',
      insertValue: `history[${title}#0]`, chipBadge: '@history', chipLabel: title, chipTitle: `@history[${title}#0]`
    });
    if (list.length >= 10) break;
  }
  return list;
}

async function fetchSubPickerOptions(
  kind: MentionSubPickerKind,
  trimmed: string,
  sessionId: string | null,
  signal: AbortSignal
): Promise<SubPickerOption[]> {
  if (kind === 'rules' && sessionId) {
    const data = await apiJson<RuleListItem[]>(
      `/api/sessions/${encodeURIComponent(sessionId)}/rules/list?q=${encodeURIComponent(trimmed)}`,
      { signal }
    );
    return (Array.isArray(data) ? data : []).map((entry) => {
      const slug = entry.kind === 'heading' ? `${entry.path}#${entry.label.replace(/\s+/g, '-')}` : entry.path;
      return {
        kind: 'subpicker', subKind: 'rules', id: `rule:${entry.id}`,
        badge: entry.kind === 'heading' ? '章节' : '规则', title: entry.label,
        status: entry.kind === 'heading' ? `${entry.path}:${entry.line}` : entry.path,
        description: clipText(entry.excerpt || entry.path, 88), insertValue: `rules:${slug}`,
        chipBadge: '@rules', chipLabel: entry.kind === 'heading' ? entry.label : entry.path, chipTitle: `@rules:${slug}`
      };
    });
  }
  if (kind === 'symbol' && sessionId) {
    const data = await apiJson<SymbolListItem[]>(
      `/api/sessions/${encodeURIComponent(sessionId)}/files/symbols?q=${encodeURIComponent(trimmed)}&limit=20`,
      { signal }
    );
    return (Array.isArray(data) ? data : []).map((sym) => {
      const loc = `${sym.path}:${sym.line}`;
      return {
        kind: 'subpicker', subKind: 'symbol', id: `sym:${loc}:${sym.name}`,
        badge: sym.kind, title: sym.name, status: loc, description: `${sym.kind} ${sym.name} · ${loc}`,
        insertValue: `symbol:${sym.name}(${loc})`, chipBadge: '@symbol', chipLabel: sym.name,
        chipTitle: `@symbol:${sym.name}(${loc})`
      };
    });
  }
  const params = new URLSearchParams({ q: trimmed, sessionId: '', saved: 'false', offset: '0' });
  const page = await apiJson<MessageLibraryPage>('/api/library/search?' + params, { signal });
  return (Array.isArray(page?.items) ? page.items.slice(0, 12) : []).map((hit) => {
    const title = cleanHistoryTitle(hit.title || '未命名对话');
    const seq = hit.sequence > 0 ? hit.sequence : hit.anchor;
    let roleLabel = '会话';
    if (hit.role === 'assistant') roleLabel = '助手';
    else if (hit.role === 'user') roleLabel = '你';
    return {
      kind: 'subpicker', subKind: 'history', id: `hist:${hit.sessionId}:${seq}:${hit.blockId || ''}`,
      badge: `${roleLabel} #${seq}`, title, status: `#${seq}`, description: clipText(hit.text, 92),
      insertValue: `history[${title}#${seq}]`, chipBadge: '@history', chipLabel: `${title}#${seq}`,
      chipTitle: `@history[${title}#${seq}]`
    };
  });
}

/** 异步管理 `@rules:` / `@history:` / `@symbol:` 子选择器拉取与防抖取消。 */
export function useMentionSubPicker() {
  const [state, setState] = useState<SubPickerState | null>(null);
  const seqRef = useRef(0);
  const timerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const abortRef = useRef<AbortController | null>(null);

  const cancelInFlight = useCallback(() => {
    seqRef.current += 1;
    clearTimeout(timerRef.current);
    timerRef.current = undefined;
    abortRef.current?.abort();
    abortRef.current = null;
  }, []);

  const clear = useCallback(() => { cancelInFlight(); setState(null); }, [cancelInFlight]);
  useEffect(() => () => { cancelInFlight(); }, [cancelInFlight]);

  const open = useCallback((kind: MentionSubPickerKind, query: string) => {
    cancelInFlight();
    const seq = seqRef.current;
    const trimmed = query.trim();
    const sessionId = useStore.getState().sessionId;
    if ((kind === 'rules' || kind === 'symbol') && !sessionId) {
      setState({
        kind, query, items: [], loading: false,
        error: kind === 'rules' ? '请先打开或新建会话后再检索工作区规则' : '请先打开或新建会话后再检索代码符号'
      });
      return;
    }
    if (kind === 'history' && !trimmed) {
      setState({ kind, query, items: buildRecentSessionHistoryOptions(), loading: false, error: '' });
      return;
    }
    setState((prev) => ({ kind, query, items: prev?.kind === kind ? prev.items : [], loading: true, error: '' }));
    const controller = new AbortController();
    abortRef.current = controller;
    timerRef.current = setTimeout(() => {
      timerRef.current = undefined;
      if (seq !== seqRef.current || controller.signal.aborted) return;
      fetchSubPickerOptions(kind, trimmed, sessionId, controller.signal)
        .then((items) => {
          if (seq === seqRef.current && !controller.signal.aborted) {
            setState({ kind, query, items, loading: false, error: '' });
          }
        })
        .catch(() => {
          if (seq === seqRef.current && !controller.signal.aborted) {
            setState({ kind, query, items: [], loading: false, error: '加载候选项失败，请重试' });
          }
        });
    }, SUB_PICKER_DEBOUNCE_MS);
  }, [cancelInFlight]);

  return { state, open, clear };
}

const SUB_PICKER_META: Record<MentionSubPickerKind, { title: string; empty: string; hint: string }> = {
  rules: {
    title: '项目规则（@rules:）',
    empty: '未找到匹配的规则文件或章节',
    hint: '支持筛选 AGENTS.md、CLAUDE.md、.pilot/rules 与 .cursor/rules'
  },
  history: {
    title: '历史对话（@history:）',
    empty: '没有匹配的历史对话消息，输入关键词继续检索',
    hint: '输入关键词实时搜索跨会话历史正文，回车插入精简引用'
  },
  symbol: {
    title: '代码符号（@symbol:）',
    empty: '未找到匹配的类、接口或函数符号',
    hint: '输入类名、接口名或函数名定位工作区代码符号'
  }
};

export function MentionSubPicker({
  state,
  menuIndex,
  menuRef,
  onHoverIndex,
  onPick
}: {
  state: SubPickerState;
  menuIndex: number;
  menuRef: RefObject<HTMLDivElement | null>;
  onHoverIndex: (index: number) => void;
  onPick: (option: SubPickerOption) => void;
}) {
  const meta = SUB_PICKER_META[state.kind];
  return (
    <div className="composer-suggestions composer-flyout is-ref-grouped" onMouseDown={(event) => event.preventDefault()}>
      <div id="composer-suggestions" role="listbox" aria-label={meta.title} ref={menuRef}>
        <div className="composer-suggestions-group" role="group" aria-labelledby="composer-suggestions-group-sub">
          <div id="composer-suggestions-group-sub" className="composer-suggestions-group-label" aria-hidden="true">
            {meta.title}{state.loading ? ' · 检索中…' : ''}
          </div>
          {!state.items.length ? (
            <div className="ref-empty" role="status">{state.loading ? '正在检索…' : state.error || meta.empty}</div>
          ) : state.items.map((option, index) => (
            <ActionButton
              key={option.id}
              id={'composer-option-' + index}
              label={`${option.title} · ${option.status}`}
              className="ref-item is-context is-live"
              size="sm"
              variant="ghost"
              width="100%"
              role="option"
              aria-selected={index === menuIndex}
              tabIndex={-1}
              onMouseDown={(event) => event.preventDefault()}
              onMouseEnter={() => onHoverIndex(index)}
              onClick={() => onPick(option)}
            >
              <span className="composer-context-option">
                <span className="composer-context-head">
                  <span className="composer-context-token">{option.badge}</span>
                  <span className="composer-context-title">{option.title}</span>
                  <span className="composer-context-status is-live">{option.status}</span>
                </span>
                <span className="composer-context-desc">{option.description}</span>
              </span>
            </ActionButton>
          ))}
        </div>
      </div>
      <div className="composer-ref-footer" role="status">{meta.hint}</div>
    </div>
  );
}
