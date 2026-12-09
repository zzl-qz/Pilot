import React, { useEffect, useRef, useState, type RefObject } from 'react';
import type { QuickCommand } from '../../types/input.js';
import type { ComposerInputHandle } from './useComposerAttachments.js';
import { api } from '../../api.js';
import { useStore } from '../../store.js';
import { rankFileMatches } from '../../lib/mention.js';
import { filterQuickCommands, expandQuickCommand, stripSlashCommandPrefix } from '../../lib/commands.js';
import { ActionButton } from '../ui/ActionButton.js';

export interface ReferenceMenu {
  items: string[];
  message?: string;
  loading?: boolean;
}

export type SuggestionItem = string | QuickCommand;

const EMPTY_ITEMS: readonly SuggestionItem[] = [];

export interface UseComposerSuggestionsOptions {
  inputRef: RefObject<ComposerInputHandle | null>;
  sessionId: string | null;
  sessionEpoch: number;
  workspace: string;
}

type SlashCategoryKey = 'mode' | 'skill' | 'command';

export interface SlashCategoryMeta {
  key: SlashCategoryKey;
  groupTitle: string;
  badge: string;
}

const SLASH_CATEGORIES: Readonly<Record<SlashCategoryKey, SlashCategoryMeta>> = {
  mode: { key: 'mode', groupTitle: '模式与控制', badge: '模式' },
  skill: { key: 'skill', groupTitle: '已安装技能', badge: '技能' },
  command: { key: 'command', groupTitle: '快捷指令', badge: '快捷' }
};

const SLASH_CATEGORY_ORDER: readonly SlashCategoryKey[] = ['mode', 'skill', 'command'];

export interface SlashCommandGroup {
  meta: SlashCategoryMeta;
  entries: { command: QuickCommand; index: number }[];
}

export interface SlashCommandSelection {
  ordered: QuickCommand[];
  groups: SlashCommandGroup[];
  hiddenOnDemandCount: number;
}

const slashHiddenCounts = new WeakMap<readonly SuggestionItem[], number>();

function commandDisplayName(command: QuickCommand): string {
  return command.name.startsWith('/') ? command.name : '/' + command.name;
}

function isOnDemandSkill(command: QuickCommand): boolean {
  return command.kind === 'skill' && command.eager === false;
}

export function getSlashCommandCategory(command: QuickCommand): SlashCategoryMeta {
  if (command.kind === 'skill' || ('skill' in command && Boolean(command.skill))) {
    return SLASH_CATEGORIES.skill;
  }
  if (command.kind === 'mode') {
    return SLASH_CATEGORIES.mode;
  }
  return SLASH_CATEGORIES.command;
}

/** 按「模式 → 技能（常驻优先于按需） → 快捷」分桶并产出与键盘索引一致的扁平序列。 */
export function groupSlashCommands(commands: readonly QuickCommand[]): {
  ordered: QuickCommand[];
  groups: SlashCommandGroup[];
} {
  const buckets: Record<SlashCategoryKey, QuickCommand[]> = {
    mode: [],
    skill: [],
    command: []
  };
  const onDemandSkills: QuickCommand[] = [];
  for (const command of commands) {
    const key = getSlashCommandCategory(command).key;
    if (key === 'skill' && isOnDemandSkill(command)) {
      onDemandSkills.push(command);
    } else {
      buckets[key].push(command);
    }
  }
  if (onDemandSkills.length) {
    buckets.skill.push(...onDemandSkills);
  }
  const ordered: QuickCommand[] = [];
  const groups: SlashCommandGroup[] = [];
  for (const key of SLASH_CATEGORY_ORDER) {
    const list = buckets[key];
    if (!list.length) continue;
    const entries = list.map((command) => {
      const index = ordered.length;
      ordered.push(command);
      return { command, index };
    });
    groups.push({ meta: SLASH_CATEGORIES[key], entries });
  }
  return { ordered, groups };
}

/**
 * 渐进式 `/` 菜单裁剪：
 * - 裸 `/`（空查询）仅展示模式、常驻技能和快捷指令，并统计折叠的按需内置技能数；
 * - 输入关键词后检索全部已启用技能（含按需内置），常驻/项目/用户技能仍排在按需内置之前。
 */
export function selectVisibleSlashCommands(
  allCommands: readonly QuickCommand[],
  query: string
): SlashCommandSelection {
  const needle = String(query || '').trim();
  if (!needle) {
    let hiddenOnDemandCount = 0;
    const visible: QuickCommand[] = [];
    for (const command of allCommands || []) {
      if (isOnDemandSkill(command)) {
        hiddenOnDemandCount += 1;
        continue;
      }
      visible.push(command);
    }
    const { ordered, groups } = groupSlashCommands(visible);
    return { ordered, groups, hiddenOnDemandCount };
  }
  // 签名是 filterQuickCommands(query, commands)：参数写反会让命令菜单永远是空的
  const matched = filterQuickCommands(needle, allCommands || []);
  const { ordered, groups } = groupSlashCommands(matched);
  return { ordered, groups, hiddenOnDemandCount: 0 };
}

/** 计算选中某条斜杠指令时插入输入框的文本。 */
export function resolveSlashSelection(command: QuickCommand): string {
  if (command.kind === 'skill' || ('skill' in command && Boolean(command.skill))) {
    return `${commandDisplayName(command)} `;
  }
  if (command.keepPrefix) {
    return `${commandDisplayName(command)} `;
  }
  return expandQuickCommand(command, '');
}

function commandDescription(command: QuickCommand): string {
  const raw = String(command.hint || '').trim();
  if (command.kind === 'skill') {
    return raw.replace(/（技能）$/, '').trim();
  }
  return raw;
}

function suggestionAriaLabel(item: SuggestionItem): string {
  if (typeof item === 'string') return item;
  const desc = commandDescription(item) || item.label;
  return desc ? `${commandDisplayName(item)} · ${desc}` : commandDisplayName(item);
}

function referenceEmptyText(refMenu: ReferenceMenu): string {
  if (refMenu.loading) return '正在读取文件…';
  return refMenu.message || '没有匹配的文件';
}

/**
 * 管理输入区 `@` 文件引用与 `/` 快捷指令候选菜单的数据拉取、过滤与键盘导航。
 */
export function useComposerSuggestions({
  inputRef,
  sessionId,
  sessionEpoch,
  workspace
}: UseComposerSuggestionsOptions) {
  const referenceRequest = useRef(0);
  const [refMenu, setRefMenu] = useState<ReferenceMenu | null>(null);
  const [slashMenu, setSlashMenu] = useState<{ items: QuickCommand[]; query: string; hiddenOnDemandCount: number } | null>(null);
  const [menuIndex, setMenuIndex] = useState(0);

  async function openRefMenu(query: string) {
    const state = useStore.getState();
    const owner = state.sessionId;
    const activeWorkspace = state.workspace || state.draftSession?.workspace;
    const key = owner || activeWorkspace ? `${owner || 'draft'}:${activeWorkspace || ''}` : '';
    const request = ++referenceRequest.current;
    setSlashMenu(null);
    setMenuIndex(0);
    if (!key) {
      setRefMenu({ items: [], message: '先选择工作区，再引用文件' });
      return;
    }
    setRefMenu({ items: [], loading: true });
    try {
      let items = state.fileIndex.key === key ? state.fileIndex.items : null;
      if (!items) {
        const data = owner ? await api.filesFlat(owner) : await api.workspaceFiles(activeWorkspace || '');
        items = data?.files || (Array.isArray(data) ? data : []);
        if (request !== referenceRequest.current) return;
        useStore.setState({ fileIndex: { items, key, sessionId: owner, loading: false } });
      }
      if (request === referenceRequest.current) setRefMenu({ items: rankFileMatches(items, query).slice(0, 8) });
    } catch {
      if (request === referenceRequest.current) setRefMenu({ items: [], message: '读取文件失败，请重新输入 @ 重试' });
    }
  }

  function openSlashMenu(query = '') {
    referenceRequest.current += 1;
    const selection = selectVisibleSlashCommands(useStore.getState().quickCommands || [], query);
    if (selection.hiddenOnDemandCount > 0) {
      slashHiddenCounts.set(selection.ordered, selection.hiddenOnDemandCount);
    }
    setRefMenu(null);
    setSlashMenu(
      selection.ordered.length || selection.hiddenOnDemandCount > 0
        ? { items: selection.ordered, query, hiddenOnDemandCount: selection.hiddenOnDemandCount }
        : null
    );
    setMenuIndex(0);
  }

  function onInput(event: React.FormEvent<HTMLDivElement>) {
    if ((event.nativeEvent as InputEvent).isComposing) return;
    const textBefore = inputRef.current?.textBeforeCaret?.() || '';
    referenceRequest.current += 1;
    const atMatch = textBefore.match(/(^|\s)@([^\s@\uFFFC]*)$/);
    if (atMatch) {
      void openRefMenu(atMatch[2]);
      return;
    }
    const slashMatch = textBefore.match(/(^|\s)\/([^\s/\uFFFC]*)$/);
    if (slashMatch) {
      openSlashMenu(slashMatch[2]);
      return;
    }
    setRefMenu(null);
    setSlashMenu(null);
  }

  function pickRef(path: string) {
    inputRef.current?.insertMention(path);
    inputRef.current?.focus();
    referenceRequest.current += 1;
    setRefMenu(null);
  }

  function pickSlash(command: QuickCommand) {
    const expansion = resolveSlashSelection(command);
    const input = inputRef.current;
    if (expansion && input) {
      if (!input.replaceCommand(expansion)) {
        // 通过 `/` 按钮在已有斜杠命令草稿上打开菜单时，替换首段斜杠命令并保留 @mention 节点
        const root = input.root;
        if (root?.querySelector('[data-chip="mention"]')) {
          const first = root.firstChild;
          if (first && first.nodeType === 3) {
            const value = first.nodeValue || '';
            const rest = stripSlashCommandPrefix(value).trimStart();
            first.nodeValue = rest ? `${expansion.trimEnd()} ${rest}` : expansion;
          } else {
            root.insertBefore(root.ownerDocument.createTextNode(expansion), first);
          }
          input.notifyChange();
        } else {
          const rest = stripSlashCommandPrefix(input.getText()).trimStart();
          input.replaceText(rest ? `${expansion.trimEnd()} ${rest}` : expansion);
        }
        input.focusEnd();
      } else {
        input.focus();
      }
    }
    setSlashMenu(null);
  }

  function clearSuggestions() {
    referenceRequest.current += 1;
    setRefMenu(null);
    setSlashMenu(null);
  }

  useEffect(() => {
    clearSuggestions();
  }, [sessionId, sessionEpoch, workspace]);

  const items: readonly SuggestionItem[] = refMenu?.items || slashMenu?.items || EMPTY_ITEMS;
  const open = Boolean(refMenu || slashMenu);

  function handleKeyDown(event: React.KeyboardEvent<HTMLDivElement>): boolean {
    if (!open) return false;
    if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      clearSuggestions();
      return true;
    }
    if (refMenu?.loading && event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      return true;
    }
    if ((event.key === 'ArrowDown' || event.key === 'ArrowUp') && items.length) {
      event.preventDefault();
      const delta = event.key === 'ArrowDown' ? 1 : -1;
      setMenuIndex((index) => (index + delta + items.length) % items.length);
      return true;
    }
    if ((event.key === 'Enter' || event.key === 'Tab') && !event.shiftKey && items.length) {
      event.preventDefault();
      const item = items[Math.min(menuIndex, items.length - 1)];
      if (typeof item === 'string') pickRef(item);
      else pickSlash(item);
      return true;
    }
    return false;
  }

  return {
    open,
    slashOpen: Boolean(slashMenu),
    refMenu,
    items,
    hiddenOnDemandCount: slashMenu?.hiddenOnDemandCount ?? 0,
    menuIndex,
    setMenuIndex,
    openSlashMenu,
    onInput,
    clearSuggestions,
    handleKeyDown,
    pickRef,
    pickSlash
  };
}

export interface ComposerSuggestionsProps {
  open: boolean;
  refMenu: ReferenceMenu | null;
  items: readonly SuggestionItem[];
  hiddenOnDemandCount?: number;
  menuIndex: number;
  onHoverIndex: (index: number) => void;
  onPickRef: (path: string) => void;
  onPickSlash: (command: QuickCommand) => void;
}

export function ComposerSuggestions({
  open,
  refMenu,
  items,
  hiddenOnDemandCount,
  menuIndex,
  onHoverIndex,
  onPickRef,
  onPickSlash
}: ComposerSuggestionsProps) {
  const menuRef = useRef<HTMLDivElement>(null);

  /* 方向键只滚动候选列表，保持消息区和输入框的位置。 */
  useEffect(() => {
    if (!open) return;
    const menu = menuRef.current;
    if (!menu) return;
    if (menuIndex === 0) {
      menu.scrollTop = 0;
      return;
    }
    const item = menu.querySelector('[aria-selected="true"]');
    if (!item) return;
    const bounds = menu.getBoundingClientRect();
    const option = item.getBoundingClientRect();
    if (option.top < bounds.top) menu.scrollTop += option.top - bounds.top;
    if (option.bottom > bounds.bottom) menu.scrollTop += option.bottom - bounds.bottom;
  }, [menuIndex, open, refMenu, items]);

  if (!open) return null;

  if (refMenu && !refMenu.items.length) {
    return (
      <div className="composer-suggestions composer-flyout" onMouseDown={(event) => event.preventDefault()}>
        <div className="ref-empty" role="status">{referenceEmptyText(refMenu)}</div>
      </div>
    );
  }

  if (refMenu) {
    return (
      <div className="composer-suggestions composer-flyout" onMouseDown={(event) => event.preventDefault()}>
        <div id="composer-suggestions" role="listbox" aria-label="文件引用" ref={menuRef}>
          {items.map((item, index) => (
            <ActionButton
              key={typeof item === 'string' ? item : item.name}
              id={'composer-option-' + index}
              label={suggestionAriaLabel(item)}
              className="ref-item"
              size="sm"
              variant="ghost"
              width="100%"
              role="option"
              aria-selected={index === menuIndex}
              tabIndex={-1}
              onMouseDown={(event) => event.preventDefault()}
              onMouseEnter={() => onHoverIndex(index)}
              onClick={() => (typeof item === 'string' ? onPickRef(item) : onPickSlash(item))}
            >
              <span className="composer-option-label">{typeof item === 'string' ? item : commandDisplayName(item)}</span>
            </ActionButton>
          ))}
        </div>
      </div>
    );
  }

  const slashItems = items.filter((item): item is QuickCommand => typeof item !== 'string');
  const groups = groupSlashCommands(slashItems).groups;
  const foldedOnDemandCount = hiddenOnDemandCount ?? slashHiddenCounts.get(items) ?? 0;

  return (
    <div
      className="composer-suggestions composer-flyout is-slash-menu"
      onMouseDown={(event) => event.preventDefault()}
    >
      <div id="composer-suggestions" role="listbox" aria-label="快捷指令" ref={menuRef}>
        {groups.map((group) => {
          const groupLabelId = `composer-suggestions-group-${group.meta.key}`;
          return (
            <div key={group.meta.key} className="composer-suggestions-group" role="group" aria-labelledby={groupLabelId}>
              <div id={groupLabelId} className="composer-suggestions-group-label" aria-hidden="true">
                {group.meta.groupTitle}
              </div>
              {group.entries.map(({ command, index }) => {
                const desc = commandDescription(command);
                const onDemand = isOnDemandSkill(command);
                return (
                  <ActionButton
                    key={command.name}
                    id={'composer-option-' + index}
                    label={suggestionAriaLabel(command)}
                    className="ref-item is-slash"
                    size="sm"
                    variant="ghost"
                    width="100%"
                    role="option"
                    aria-selected={index === menuIndex}
                    tabIndex={-1}
                    onMouseDown={(event) => event.preventDefault()}
                    onMouseEnter={() => onHoverIndex(index)}
                    onClick={() => onPickSlash(command)}
                  >
                    <span className="composer-slash-option">
                      <span className="composer-slash-head">
                        <span className="composer-slash-cmd">{commandDisplayName(command)}</span>
                        <span className={`composer-slash-tag is-${group.meta.key}${onDemand ? ' is-ondemand' : ''}`}>
                          {onDemand ? '按需' : group.meta.badge}
                        </span>
                        {command.argumentHint && (
                          <span className="composer-slash-args">{command.argumentHint}</span>
                        )}
                      </span>
                      {(command.label || desc) && (
                        <span className="composer-slash-desc">
                          {command.label && <strong className="composer-slash-title">{command.label}</strong>}
                          {command.label && desc ? ' · ' : ''}
                          {desc}
                        </span>
                      )}
                    </span>
                  </ActionButton>
                );
              })}
            </div>
          );
        })}
      </div>
      {foldedOnDemandCount > 0 && (
        <div className="composer-slash-footer" role="note">
          内置技能库另有 {foldedOnDemandCount} 个按需技能未预加载 · 继续输入关键词即可检索（如 /craft、/perf、/mentor）
        </div>
      )}
    </div>
  );
}
