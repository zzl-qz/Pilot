import { useCallback, useEffect, useLayoutEffect, useMemo, useRef } from 'react';
import {
  CommandPalette,
  CommandPaletteFooter,
  CommandPaletteInput,
  useCommandPaletteContext
} from '@astryxdesign/core/CommandPalette';
import type { SearchSource, SearchableItem } from '@astryxdesign/core/Typeahead';
import { Kbd } from '@astryxdesign/core/Kbd';
import type { MessageLibraryHit, MessageLibraryPage } from '../types/server.js';
import { apiJson } from '../api.js';
import { useStore } from '../store.js';
import { useIdeStore } from '../lib/ide/ide-store.js';
import { buildPaletteEntries, type PaletteEntry } from '../lib/commands.js';
import { hasVisibleOverlay, isShortcutModifier, restoreFocus } from '../lib/interaction.js';
import { navigateToDiff, navigateToIdeOrInspector, type NavigationTarget } from '../lib/navigation.js';

const MESSAGE_SEARCH_DEBOUNCE_MS = 180;
const MESSAGE_SEARCH_LIMIT = 12;

interface PaletteRenderEntry {
  id: string;
  group: string;
  label: string;
  description?: string;
  badge?: string;
  shortcutKeys?: string;
}

interface PaletteSearchItem extends SearchableItem<{ group: string; entry: PaletteRenderEntry }> {
  id: string;
  label: string;
  auxiliaryData: { group: string; entry: PaletteRenderEntry };
}

function toSearchItems(entries: readonly PaletteRenderEntry[]): PaletteSearchItem[] {
  return entries.map((entry) => ({
    id: entry.id,
    label: entry.label,
    auxiliaryData: { group: entry.group, entry }
  }));
}

function formatMessageSnippet(text: string, maxLength = 108): string {
  const singleLine = String(text || '').replace(/\s+/g, ' ').trim();
  if (singleLine.length <= maxLength) return singleLine;
  return `${singleLine.slice(0, Math.max(1, maxLength - 1))}…`;
}

function formatMessageRoleBadge(hit: MessageLibraryHit): string {
  let roleLabel = '会话';
  if (hit.role === 'assistant') roleLabel = '助手';
  else if (hit.role === 'user') roleLabel = '你';
  return hit.sequence > 0 ? `${roleLabel} · #${hit.sequence}` : roleLabel;
}

function toMessageHitItem(hit: MessageLibraryHit): { id: string; item: PaletteSearchItem } {
  const id = `msg:${hit.sessionId}:${hit.sequence}:${hit.blockId || hit.anchor}`;
  const entry: PaletteRenderEntry = {
    id,
    group: '历史对话正文',
    label: hit.title || '未命名对话',
    description: formatMessageSnippet(hit.text),
    badge: formatMessageRoleBadge(hit)
  };
  return {
    id,
    item: {
      id,
      label: entry.label,
      auxiliaryData: { group: entry.group, entry }
    }
  };
}

/**
 * 封装 CommandPaletteInput：
 * 1) 保留 #palette-input 选择器；
 * 2) 修正 Astryx CommandPalette 每次搜索重置 highlightedIndex = -1 导致「输入即回车」无响应的体验缺口；
 * 3) 严格前置 IME 组合键守卫（isComposing / keyCode 229），中文选词按 Enter 绝不误执行。
 */
function PaletteInput() {
  const ctx = useCommandPaletteContext();
  const selectableItems = ctx?.selectableItems ?? [];
  const highlightedIndex = ctx?.highlightedIndex ?? -1;
  const setHighlightedIndex = ctx?.setHighlightedIndex;

  useEffect(() => {
    if (!ctx?.isOpen || !setHighlightedIndex || highlightedIndex >= 0 || !selectableItems.length) return;
    const firstEnabled = selectableItems.findIndex((item) => !item.disabled);
    if (firstEnabled >= 0) setHighlightedIndex(firstEnabled);
  }, [ctx?.isOpen, highlightedIndex, selectableItems, setHighlightedIndex]);

  return (
    <CommandPaletteInput
      id="palette-input"
      label="搜索命令或对话"
      placeholder="搜索会话、历史对话正文、切换 Plan/Act 或权限、打开审阅面板与设置…"
      onKeyDown={(event) => {
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        if (event.key === 'Enter' && ctx && ctx.highlightedIndex < 0) {
          const first = ctx.selectableItems.find((item) => !item.disabled);
          if (first) {
            event.preventDefault();
            event.stopPropagation();
            ctx.selectItem(first.value);
          }
        }
      }}
    />
  );
}

export function CommandPaletteModal({ onRunCommand }: { onRunCommand: (action: string) => void }) {
  const sessions = useStore((state) => state.sessions);
  const sideChatItems = useStore((state) => state.sideChats.items);
  const currentSessionId = useStore((state) => state.sessionId);
  const executionMode = useStore((state) => state.ui.executionMode);
  const permissionMode = useStore((state) => state.permissionMode);
  const inspectorOpen = useStore((state) => state.ui.inspectorOpen);
  const inspectorTab = useStore((state) => state.ui.inspectorTab);
  const ideMode = useStore((state) => Boolean(state.ui.ideMode));
  const ideLeftTab = useIdeStore((state) => state.leftSidebarTab);
  const ideLeftCollapsed = useIdeStore((state) => state.leftSidebarCollapsed);
  const effectiveInspectorOpen = ideMode ? (!ideLeftCollapsed && ideLeftTab === 'changes') : inspectorOpen;

  const entryMapRef = useRef(new Map<string, PaletteEntry>());
  const messageHitMapRef = useRef(new Map<string, MessageLibraryHit>());
  const requestSeqRef = useRef(0);
  const debounceTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const abortRef = useRef<AbortController | null>(null);
  const sideChatIds = useMemo(() => new Set((sideChatItems || []).map((item) => item.id)), [sideChatItems]);

  const cancelAsyncSearch = useCallback(() => {
    requestSeqRef.current += 1;
    clearTimeout(debounceTimerRef.current);
    debounceTimerRef.current = undefined;
    abortRef.current?.abort();
    abortRef.current = null;
  }, []);

  useEffect(() => () => {
    cancelAsyncSearch();
  }, [cancelAsyncSearch]);

  const snapshot = useMemo(() => ({
    sessions,
    sideChatIds,
    currentSessionId,
    executionMode,
    permissionMode,
    inspectorOpen: effectiveInspectorOpen,
    inspectorTab
  }), [sessions, sideChatIds, currentSessionId, executionMode, permissionMode, effectiveInspectorOpen, inspectorTab]);

  const searchSource = useMemo<SearchSource<PaletteSearchItem>>(() => {
    const queryLocalItems = (query: string) => {
      const entries = buildPaletteEntries(query, snapshot);
      const map = new Map<string, PaletteEntry>();
      for (const entry of entries) map.set(entry.id, entry);
      entryMapRef.current = map;
      return toSearchItems(entries);
    };
    return {
      cancel: cancelAsyncSearch,
      bootstrap: () => {
        cancelAsyncSearch();
        messageHitMapRef.current = new Map();
        return queryLocalItems('');
      },
      search: (query: string) => {
        const localItems = queryLocalItems(query);
        const trimmed = String(query || '').trim();
        cancelAsyncSearch();
        if (trimmed.length < 2) {
          messageHitMapRef.current = new Map();
          return localItems;
        }
        const seq = requestSeqRef.current;
        const controller = new AbortController();
        abortRef.current = controller;
        return new Promise<PaletteSearchItem[]>((resolve) => {
          const finishWithLocal = () => resolve(localItems);
          controller.signal.addEventListener('abort', finishWithLocal, { once: true });
          debounceTimerRef.current = setTimeout(() => {
            debounceTimerRef.current = undefined;
            if (seq !== requestSeqRef.current || controller.signal.aborted) {
              finishWithLocal();
              return;
            }
            const params = new URLSearchParams({
              q: trimmed,
              sessionId: '',
              saved: 'false',
              offset: '0'
            });
            apiJson<MessageLibraryPage>('/api/library/search?' + params, { signal: controller.signal })
              .then((page) => {
                if (seq !== requestSeqRef.current || controller.signal.aborted) {
                  finishWithLocal();
                  return;
                }
                const hits = Array.isArray(page?.items) ? page.items.slice(0, MESSAGE_SEARCH_LIMIT) : [];
                const hitMap = new Map<string, MessageLibraryHit>();
                const messageItems: PaletteSearchItem[] = [];
                for (const hit of hits) {
                  const built = toMessageHitItem(hit);
                  hitMap.set(built.id, hit);
                  messageItems.push(built.item);
                }
                messageHitMapRef.current = hitMap;
                resolve([...localItems, ...messageItems]);
              })
              .catch(() => {
                finishWithLocal();
              });
          }, MESSAGE_SEARCH_DEBOUNCE_MS);
        });
      }
    };
  }, [snapshot, cancelAsyncSearch]);

  const close = useCallback(() => {
    useStore.getState().setUi({ paletteOpen: false });
  }, []);

  useLayoutEffect(() => {
    const previous = document.activeElement;
    return () => {
      requestAnimationFrame(() => {
        const active = document.activeElement;
        const focusLost = !active || active === document.body || !active.isConnected;
        if (focusLost && !hasVisibleOverlay()) {
          restoreFocus(previous === document.body ? null : previous);
        }
      });
    };
  }, []);

  const execute = useCallback((id: string) => {
    const hit = messageHitMapRef.current.get(id);
    if (hit) {
      const state = useStore.getState();
      state.setUi({ paletteOpen: false });
      void (async () => {
        const activated = hit.sessionId === state.sessionId ? true : await state.activate(hit.sessionId);
        if (activated === false) return;
        const targetSequence = hit.blockId ? hit.sequence : hit.anchor;
        if (targetSequence > 0) {
          useStore.getState().setUi({
            navigationTarget: {
              sessionId: hit.sessionId,
              sequence: targetSequence,
              blockId: hit.blockId ?? null,
              around: true
            }
          });
        }
      })();
      return;
    }
    const entry = entryMapRef.current.get(id);
    if (!entry) return;
    const state = useStore.getState();
    const { action } = entry;
    switch (action.kind) {
      case 'session':
        state.setUi({ paletteOpen: false });
        if (action.sessionId !== state.sessionId) void state.activate(action.sessionId);
        return;
      case 'execution-mode':
        state.setUi({ paletteOpen: false, executionMode: action.mode });
        state.showNotice(action.mode === 'plan' ? '已切换为规划模式 (Plan · 只读分析)' : '已切换为执行模式 (Act)');
        return;
      case 'permission-mode':
        state.setUi({ paletteOpen: false });
        void state.savePermissionMode(action.mode);
        return;
      case 'inspector-tab': {
        state.setUi({ paletteOpen: false });
        const tab = action.tab;
        if (tab === 'changes') {
          void navigateToDiff();
        } else if (tab === 'preview') {
          navigateToIdeOrInspector('files');
        } else if (tab === 'files') {
          navigateToIdeOrInspector('workbench-files');
        } else {
          navigateToIdeOrInspector(tab as NavigationTarget);
        }
        return;
      }
      case 'settings':
        state.setUi({ paletteOpen: false, settingsOpen: true, settingsSection: action.section || 'appearance' });
        return;
      case 'open-search':
        state.setUi({ paletteOpen: false, searchOpen: true });
        return;
      case 'command':
        state.setUi({ paletteOpen: false });
        onRunCommand(action.name);
        return;
    }
  }, [onRunCommand]);

  return (
    <CommandPalette<PaletteSearchItem>
      id="palette"
      className="pilot-dialog modal pilot-command-palette"
      isOpen
      label="命令面板"
      width={600}
      maxHeight={532}
      searchSource={searchSource}
      emptySearchText="没有匹配的会话或命令，试试搜索「权限」「变更」「模型」或会话名。"
      input={<PaletteInput />}
      footer={<CommandPaletteFooter />}
      onOpenChange={(open) => { if (!open) close(); }}
      onValueChange={execute}
      onKeyDown={(event) => {
        if (event.key === 'Escape') {
          // 阻止冒泡至 App 全局 Esc（含 IME 拼写阶段），绝不在关闭面板时误中止正在运行的任务。
          if (event.nativeEvent.isComposing || event.keyCode === 229) event.preventDefault();
          event.stopPropagation();
          return;
        }
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        if (isShortcutModifier(event.nativeEvent) && !event.shiftKey && !event.altKey && !event.repeat && event.key.toLowerCase() === 'k') {
          event.preventDefault();
          event.stopPropagation();
          close();
        }
      }}
      renderItem={(item) => {
        const entry = item.auxiliaryData.entry;
        return (
          <div className="pilot-palette-row">
            <div className="pilot-palette-copy">
              <span className="pilot-palette-label">{entry.label}</span>
              {entry.description && <span className="pilot-palette-desc">{entry.description}</span>}
            </div>
            <div className="pilot-palette-meta">
              {entry.badge && <span className="pilot-palette-badge">{entry.badge}</span>}
              {entry.shortcutKeys && <Kbd keys={entry.shortcutKeys} />}
            </div>
          </div>
        );
      }}
    />
  );
}
