import React, { useEffect, useRef, useState, type RefObject } from 'react';
import { Kbd } from '@astryxdesign/core/Kbd';
import type { QuickCommand } from '../../types/input.js';
import type { ComposerInputHandle } from './useComposerAttachments.js';
import { api } from '../../api.js';
import { useStore } from '../../store.js';
import {
  extractWorkspaceFolders,
  filterServerReferenceMentions,
  filterSmartContextMentions,
  filterSymbolReferenceMentions,
  isMentionSubPickerTrigger,
  isSmartContextMention,
  parseMentionSubQuery,
  rankFileMatches,
  type SmartContextMention,
  type SmartMentionSnapshot
} from '../../lib/mention.js';
import { filterQuickCommands, expandQuickCommand, stripSlashCommandPrefix } from '../../lib/commands.js';
import { ActionButton } from '../ui/ActionButton.js';
import type { SlashCommandChipOptions } from '../../lib/composer-input.js';
import {
  MentionSubPicker,
  decorateSubPickerChip,
  isSubPickerOption,
  replaceAtTriggerWithText,
  useMentionSubPicker,
  type SubPickerOption,
  type SubPickerState
} from './MentionSubPicker.js';

export type RefSuggestionItem = string | SmartContextMention | SubPickerOption;

export interface ReferenceMenu {
  items: RefSuggestionItem[];
  message?: string;
  loading?: boolean;
  fileNotice?: string;
  subPicker?: SubPickerState;
}

export type SuggestionItem = RefSuggestionItem | QuickCommand;
export { isSmartContextMention };

/** 组合 `@` 候选列表：命中的智能实时上下文与规则/历史/符号引用排在工作区文件与目录之前。 */
export function buildRefSuggestionItems(
  query: string,
  files: readonly string[] | null | undefined,
  snapshot: SmartMentionSnapshot | null | undefined,
  fileLimit = 8
): RefSuggestionItem[] {
  const contexts = filterSmartContextMentions(query, snapshot);
  const serverRefs = filterServerReferenceMentions(query);
  const hasFiles = Array.isArray(files) && files.length > 0;
  const symbolRefs = filterSymbolReferenceMentions(query, hasFiles);
  const needle = String(query || '').trim().replace(/^@+/, '').toLowerCase();
  const folderCandidates = needle && (needle.startsWith('folder') || needle.includes('/'))
    ? rankFileMatches(extractWorkspaceFolders(files), needle.replace(/^folder:?/, ''), 4)
    : [];
  const rankedFiles = rankFileMatches(files, query, fileLimit).slice(0, fileLimit);
  const mergedPaths = Array.from(new Set([...folderCandidates, ...rankedFiles])).slice(0, fileLimit);
  return [...contexts, ...serverRefs, ...symbolRefs, ...mergedPaths];
}

const EMPTY_ITEMS: readonly SuggestionItem[] = [];

export interface UseComposerSuggestionsOptions {
  inputRef: RefObject<ComposerInputHandle | null>;
  sessionId: string | null;
  sessionEpoch: number;
  workspace: string;
}

type SlashCategoryKey = 'mode' | 'skill' | 'command';

interface SlashCategoryMeta {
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

interface SlashCommandGroup {
  meta: SlashCategoryMeta;
  entries: { command: QuickCommand; index: number }[];
}

interface SlashCommandSelection {
  ordered: QuickCommand[];
  groups: SlashCommandGroup[];
  hiddenOnDemandCount: number;
  hiddenAdvancedModes: string[];
}

const slashHiddenCounts = new WeakMap<readonly SuggestionItem[], number>();
const slashHiddenAdvancedModes = new WeakMap<readonly SuggestionItem[], string[]>();

const commandDisplayName = (command: QuickCommand) => (command.name.startsWith('/') ? command.name : '/' + command.name);
const isOnDemandSkill = (command: QuickCommand) => command.kind === 'skill' && command.eager === false;
const isAdvancedModeCommand = (command: QuickCommand) => command.kind === 'mode' && 'advanced' in command && command.advanced === true;

export function getSlashCommandCategory(command: QuickCommand): SlashCategoryMeta {
  if (command.kind === 'skill' || ('skill' in command && Boolean(command.skill))) return SLASH_CATEGORIES.skill;
  return command.kind === 'mode' ? SLASH_CATEGORIES.mode : SLASH_CATEGORIES.command;
}

/** 按「模式 → 技能（常驻优先于按需） → 快捷」分桶并产出与键盘索引一致的扁平序列。 */
export function groupSlashCommands(commands: readonly QuickCommand[]): {
  ordered: QuickCommand[];
  groups: SlashCommandGroup[];
} {
  const buckets: Record<SlashCategoryKey, QuickCommand[]> = { mode: [], skill: [], command: [] };
  const onDemandSkills: QuickCommand[] = [];
  for (const command of commands) {
    const key = getSlashCommandCategory(command).key;
    if (key === 'skill' && isOnDemandSkill(command)) onDemandSkills.push(command);
    else buckets[key].push(command);
  }
  if (onDemandSkills.length) buckets.skill.push(...onDemandSkills);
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

/** 渐进式 `/` 菜单裁剪：裸 `/` 折叠低频高级编排与按需技能，有关键词时全量检索。 */
export function selectVisibleSlashCommands(allCommands: readonly QuickCommand[], query: string): SlashCommandSelection {
  const needle = String(query || '').trim();
  if (!needle) {
    let hiddenOnDemandCount = 0;
    const hiddenAdvancedModes: string[] = [];
    const visible: QuickCommand[] = [];
    for (const command of allCommands || []) {
      if (isOnDemandSkill(command)) { hiddenOnDemandCount += 1; continue; }
      if (isAdvancedModeCommand(command)) { hiddenAdvancedModes.push(commandDisplayName(command)); continue; }
      visible.push(command);
    }
    const { ordered, groups } = groupSlashCommands(visible);
    if (hiddenOnDemandCount > 0) slashHiddenCounts.set(ordered, hiddenOnDemandCount);
    if (hiddenAdvancedModes.length > 0) slashHiddenAdvancedModes.set(ordered, hiddenAdvancedModes);
    return { ordered, groups, hiddenOnDemandCount, hiddenAdvancedModes };
  }
  const { ordered, groups } = groupSlashCommands(filterQuickCommands(needle, allCommands || []));
  return { ordered, groups, hiddenOnDemandCount: 0, hiddenAdvancedModes: [] };
}

/** 计算选中某条斜杠指令时插入输入框的文本。 */
export function resolveSlashSelection(command: QuickCommand): string {
  if (command.kind === 'skill' || ('skill' in command && Boolean(command.skill)) || command.keepPrefix) {
    return `${commandDisplayName(command)} `;
  }
  return expandQuickCommand(command, '');
}

export function resolveSlashCommandChip(command: QuickCommand): SlashCommandChipOptions | null {
  const keepsPrefix = command.kind === 'skill' || ('skill' in command && Boolean(command.skill)) || Boolean(command.keepPrefix);
  if (!keepsPrefix) return null;
  const category = getSlashCommandCategory(command);
  return {
    command: commandDisplayName(command),
    label: command.label || '',
    summary: commandDescription(command),
    kind: category.key === 'skill' ? 'skill' : 'mode'
  };
}

function commandDescription(command: QuickCommand): string {
  const raw = String(command.hint || '').trim();
  return command.kind === 'skill' ? raw.replace(/（技能）$/, '').trim() : raw;
}

function suggestionAriaLabel(item: SuggestionItem): string {
  if (typeof item === 'string') return item;
  if (isSubPickerOption(item)) return `${item.title} · ${item.status}`;
  if (isSmartContextMention(item)) return `${item.token} · ${item.label} · ${item.status}`;
  const desc = commandDescription(item) || item.label;
  return desc ? `${commandDisplayName(item)} · ${desc}` : commandDisplayName(item);
}

function referenceEmptyText(refMenu: ReferenceMenu): string {
  return refMenu.loading ? '正在读取文件…' : refMenu.message || '没有匹配的文件';
}

function decorateSmartContextChip(root: HTMLElement | null | undefined, item: SmartContextMention) {
  if (!root) return;
  const chips = root.querySelectorAll<HTMLElement>(`[data-chip="mention"][data-path="${item.id}"]:not([data-context])`);
  const chip = chips.length ? chips[chips.length - 1] : null;
  if (!chip) return;
  chip.classList.add('is-context-mention');
  chip.dataset.context = item.id;
  chip.title = `${item.token} · ${item.label}（${item.description}）`;
  const badge = chip.querySelector<HTMLElement>('.chip-badge');
  if (badge) { badge.className = 'chip-badge is-context'; badge.textContent = item.token; }
  const name = chip.querySelector<HTMLElement>('.chip-name');
  if (name) name.textContent = item.label;
}

/** 管理输入区 `@` 上下文/子选择器/文件引用与 `/` 快捷指令的数据拉取、过滤与键盘导航。 */
export function useComposerSuggestions({
  inputRef,
  sessionId,
  sessionEpoch,
  workspace
}: UseComposerSuggestionsOptions) {
  const referenceRequest = useRef(0);
  const [baseRefMenu, setBaseRefMenu] = useState<ReferenceMenu | null>(null);
  const [slashMenu, setSlashMenu] = useState<{ items: QuickCommand[]; query: string; hiddenOnDemandCount: number } | null>(null);
  const [menuIndex, setMenuIndex] = useState(0);
  const subPicker = useMentionSubPicker();

  async function openRefMenu(query: string) {
    const subQuery = parseMentionSubQuery(query);
    if (subQuery) {
      referenceRequest.current += 1;
      setBaseRefMenu(null);
      setSlashMenu(null);
      setMenuIndex(0);
      subPicker.open(subQuery.kind, subQuery.query);
      return;
    }
    subPicker.clear();
    const state = useStore.getState();
    const owner = state.sessionId;
    const activeWorkspace = state.workspace || state.draftSession?.workspace;
    const key = owner || activeWorkspace ? `${owner || 'draft'}:${activeWorkspace || ''}` : '';
    const request = ++referenceRequest.current;
    const contextItems = [
      ...filterSmartContextMentions(query, state),
      ...filterServerReferenceMentions(query),
      ...filterSymbolReferenceMentions(query, false)
    ];
    setSlashMenu(null);
    setMenuIndex(0);
    if (!key) {
      setBaseRefMenu(
        contextItems.length
          ? { items: contextItems, fileNotice: '先选择工作区，再引用文件' }
          : { items: [], message: '先选择工作区，再引用文件' }
      );
      return;
    }
    const cachedFiles = state.fileIndex.key === key ? state.fileIndex.items : null;
    if (cachedFiles) {
      const merged = buildRefSuggestionItems(query, cachedFiles, state);
      setBaseRefMenu(merged.length ? { items: merged } : { items: [], message: '没有匹配的文件' });
      return;
    }
    setBaseRefMenu({
      items: contextItems,
      loading: true,
      ...(contextItems.length ? { fileNotice: '正在读取文件…' } : {})
    });
    try {
      const data = owner ? await api.filesFlat(owner) : await api.workspaceFiles(activeWorkspace || '');
      const items = data?.files || (Array.isArray(data) ? data : []);
      if (request !== referenceRequest.current) return;
      useStore.setState({ fileIndex: { items, key, sessionId: owner, loading: false } });
      const merged = buildRefSuggestionItems(query, items, useStore.getState());
      setBaseRefMenu(merged.length ? { items: merged } : { items: [], message: '没有匹配的文件' });
    } catch {
      if (request !== referenceRequest.current) return;
      const fallback = buildRefSuggestionItems(query, [], useStore.getState());
      setBaseRefMenu(
        fallback.length
          ? { items: fallback, fileNotice: '读取文件失败，可继续选择实时上下文或重新输入 @ 重试' }
          : { items: [], message: '读取文件失败，请重新输入 @ 重试' }
      );
    }
  }

  function openSlashMenu(query = '') {
    referenceRequest.current += 1;
    subPicker.clear();
    const selection = selectVisibleSlashCommands(useStore.getState().quickCommands || [], query);
    if (selection.hiddenOnDemandCount > 0) slashHiddenCounts.set(selection.ordered, selection.hiddenOnDemandCount);
    setBaseRefMenu(null);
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
    if (atMatch) { void openRefMenu(atMatch[2]); return; }
    const slashMatch = textBefore.match(/(^|\s)\/([^\s/\uFFFC]*)$/);
    if (slashMatch) { openSlashMenu(slashMatch[2]); return; }
    subPicker.clear();
    setBaseRefMenu(null);
    setSlashMenu(null);
  }

  function pickRef(item: RefSuggestionItem) {
    const input = inputRef.current;
    if (isSubPickerOption(item)) {
      input?.insertMention(item.insertValue);
      decorateSubPickerChip(input?.root, item);
      input?.focus();
      clearSuggestions();
      return;
    }
    if (isSmartContextMention(item) && isMentionSubPickerTrigger(item.id)) {
      replaceAtTriggerWithText(input, `@${item.id}:`);
      void openRefMenu(`${item.id}:`);
      return;
    }
    if (isSmartContextMention(item)) {
      input?.insertMention(item.id);
      decorateSmartContextChip(input?.root, item);
    } else {
      input?.insertMention(item);
    }
    input?.focus();
    clearSuggestions();
  }

  function pickSlash(command: QuickCommand) {
    const expansion = resolveSlashSelection(command);
    const input = inputRef.current;
    if (expansion && input) {
      if (!input.replaceCommand(expansion, resolveSlashCommandChip(command) || undefined)) {
        const root = input.root;
        if (root?.querySelector('[data-chip="mention"]')) {
          const first = root.firstChild;
          if (first && first.nodeType === 3) {
            const rest = stripSlashCommandPrefix(first.nodeValue || '').trimStart();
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
    subPicker.clear();
    setBaseRefMenu(null);
    setSlashMenu(null);
  }

  useEffect(() => {
    clearSuggestions();
  }, [sessionId, sessionEpoch, workspace]);

  const refMenu: ReferenceMenu | null = subPicker.state
    ? { items: subPicker.state.items, loading: subPicker.state.loading, subPicker: subPicker.state }
    : baseRefMenu;
  const items: readonly SuggestionItem[] = refMenu?.items || slashMenu?.items || EMPTY_ITEMS;
  const open = Boolean(refMenu || slashMenu);

  useEffect(() => {
    if (menuIndex >= items.length && items.length > 0) setMenuIndex(0);
  }, [items.length, menuIndex]);

  function handleKeyDown(event: React.KeyboardEvent<HTMLDivElement>): boolean {
    if (!open) return false;
    if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      clearSuggestions();
      return true;
    }
    if (refMenu?.loading && !items.length && event.key === 'Enter' && !event.shiftKey) {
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
      if (typeof item === 'string' || isSmartContextMention(item) || isSubPickerOption(item)) pickRef(item);
      else pickSlash(item);
      return true;
    }
    return false;
  }

  return {
    open, slashOpen: Boolean(slashMenu), refMenu, items,
    hiddenOnDemandCount: slashMenu?.hiddenOnDemandCount ?? 0,
    menuIndex, setMenuIndex, openSlashMenu, onInput, clearSuggestions, handleKeyDown, pickRef, pickSlash
  };
}

export interface ComposerSuggestionsProps {
  open: boolean; refMenu: ReferenceMenu | null; items: readonly SuggestionItem[];
  hiddenOnDemandCount?: number; menuIndex: number;
  onHoverIndex: (index: number) => void; onPickRef: (item: RefSuggestionItem) => void;
  onPickSlash: (command: QuickCommand) => void;
}

export function ComposerSuggestions({
  open, refMenu, items, hiddenOnDemandCount, menuIndex, onHoverIndex, onPickRef, onPickSlash
}: ComposerSuggestionsProps) {
  const menuRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!open) return;
    const menu = menuRef.current;
    if (!menu) return;
    if (menuIndex === 0) { menu.scrollTop = 0; return; }
    const item = menu.querySelector('[aria-selected="true"]');
    if (!item) return;
    const bounds = menu.getBoundingClientRect();
    const option = item.getBoundingClientRect();
    if (option.top < bounds.top) menu.scrollTop += option.top - bounds.top;
    if (option.bottom > bounds.bottom) menu.scrollTop += option.bottom - bounds.bottom;
  }, [menuIndex, open, refMenu, items]);

  if (!open) return null;

  if (refMenu?.subPicker) {
    return (
      <MentionSubPicker
        state={refMenu.subPicker} menuIndex={menuIndex} menuRef={menuRef}
        onHoverIndex={onHoverIndex} onPick={onPickRef}
      />
    );
  }

  if (refMenu && !refMenu.items.length) {
    return (
      <div className="composer-suggestions composer-flyout" onMouseDown={(event) => event.preventDefault()}>
        <div className="ref-empty" role="status">{referenceEmptyText(refMenu)}</div>
      </div>
    );
  }

  if (refMenu) {
    const contextEntries: { item: SmartContextMention; index: number }[] = [];
    const fileEntries: { path: string; index: number }[] = [];
    items.forEach((item, index) => {
      if (isSmartContextMention(item)) contextEntries.push({ item, index });
      else if (typeof item === 'string') fileEntries.push({ path: item, index });
    });
    const showGroups = contextEntries.length > 0;
    const renderFileOption = (path: string, index: number) => (
      <ActionButton
        key={path} id={'composer-option-' + index} label={suggestionAriaLabel(path)}
        className="ref-item" size="sm" variant="ghost" width="100%" role="option"
        aria-selected={index === menuIndex} tabIndex={-1}
        onMouseDown={(event) => event.preventDefault()} onMouseEnter={() => onHoverIndex(index)}
        onClick={() => onPickRef(path)}
      >
        <span className="composer-option-label">{path}</span>
      </ActionButton>
    );

    return (
      <div className={`composer-suggestions composer-flyout${showGroups ? ' is-ref-grouped' : ''}`} onMouseDown={(event) => event.preventDefault()}>
        <div id="composer-suggestions" role="listbox" aria-label={showGroups ? '实时上下文与文件引用' : '文件引用'} ref={menuRef}>
          {contextEntries.length > 0 && (
            <div className="composer-suggestions-group" role="group" aria-labelledby="composer-suggestions-group-context">
              <div id="composer-suggestions-group-context" className="composer-suggestions-group-label" aria-hidden="true">实时上下文</div>
              {contextEntries.map(({ item, index }) => (
                <ActionButton
                  key={item.token} id={'composer-option-' + index} label={suggestionAriaLabel(item)}
                  className={`ref-item is-context${item.active ? ' is-live' : ' is-empty'}`}
                  size="sm" variant="ghost" width="100%" role="option" aria-selected={index === menuIndex} tabIndex={-1}
                  onMouseDown={(event) => event.preventDefault()} onMouseEnter={() => onHoverIndex(index)}
                  onClick={() => onPickRef(item)}
                >
                  <span className="composer-context-option">
                    <span className="composer-context-head">
                      <span className="composer-context-token">{item.token}</span>
                      <span className="composer-context-title">{item.label}</span>
                      <span className={`composer-context-status${item.active ? ' is-live' : ''}`}>{item.status}</span>
                    </span>
                    <span className="composer-context-desc">{item.description}</span>
                  </span>
                </ActionButton>
              ))}
            </div>
          )}
          {fileEntries.length > 0 && (showGroups ? (
            <div className="composer-suggestions-group" role="group" aria-labelledby="composer-suggestions-group-files">
              <div id="composer-suggestions-group-files" className="composer-suggestions-group-label" aria-hidden="true">工作区文件</div>
              {fileEntries.map(({ path, index }) => renderFileOption(path, index))}
            </div>
          ) : fileEntries.map(({ path, index }) => renderFileOption(path, index)))}
        </div>
        {refMenu.fileNotice && <div className="composer-ref-footer" role="status">{refMenu.fileNotice}</div>}
        <div className="composer-suggest-kbd-bar" role="note" aria-label="快捷按键提示">
          <span className="composer-suggest-kbd-item"><Kbd keys="enter" /> 选择</span>
          <span className="composer-suggest-kbd-item"><Kbd keys="tab" /> 补全</span>
          <span className="composer-suggest-kbd-item"><Kbd keys="escape" /> 关闭</span>
        </div>
      </div>
    );
  }

  const slashItems = items.filter((item): item is QuickCommand =>
    typeof item !== 'string' && !isSmartContextMention(item) && !isSubPickerOption(item)
  );
  const groups = groupSlashCommands(slashItems).groups;
  const foldedOnDemandCount = hiddenOnDemandCount ?? slashHiddenCounts.get(items) ?? 0;
  const foldedAdvancedModes = slashHiddenAdvancedModes.get(items) ?? [];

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
              <div id={groupLabelId} className="composer-suggestions-group-label" aria-hidden="true">{group.meta.groupTitle}</div>
              {group.entries.map(({ command, index }) => {
                const desc = commandDescription(command);
                const onDemand = isOnDemandSkill(command);
                return (
                  <ActionButton
                    key={command.name} id={'composer-option-' + index} label={suggestionAriaLabel(command)}
                    className="ref-item is-slash" size="sm" variant="ghost" width="100%" role="option"
                    aria-selected={index === menuIndex} tabIndex={-1}
                    onMouseDown={(event) => event.preventDefault()} onMouseEnter={() => onHoverIndex(index)}
                    onClick={() => onPickSlash(command)}
                  >
                    <span className="composer-slash-option">
                      <span className="composer-slash-head">
                        <span className="composer-slash-cmd">{commandDisplayName(command)}</span>
                        <span className={`composer-slash-tag is-${group.meta.key}${onDemand ? ' is-ondemand' : ''}`}>
                          {onDemand ? '按需' : group.meta.badge}
                        </span>
                        {command.argumentHint && <span className="composer-slash-args">{command.argumentHint}</span>}
                      </span>
                      {(command.label || desc) && (
                        <span className="composer-slash-desc">
                          {command.label && <strong className="composer-slash-title">{command.label}</strong>}
                          {command.label && desc ? ' · ' : ''}{desc}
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
      {(foldedOnDemandCount > 0 || foldedAdvancedModes.length > 0) && (
        <div className="composer-slash-footer" role="note">
          {foldedOnDemandCount > 0 && (
            <div>内置技能库另有 {foldedOnDemandCount} 个按需技能未预加载 · 继续输入关键词即可检索（如 /craft、/perf、/mentor）</div>
          )}
          {foldedAdvancedModes.length > 0 && (
            <div>另有高级协作模式：{foldedAdvancedModes.join('、')} · 输入关键词即可调出</div>
          )}
        </div>
      )}
      <div className="composer-suggest-kbd-bar" role="note" aria-label="快捷按键提示">
        <span className="composer-suggest-kbd-item"><Kbd keys="enter" /> 插入</span>
        <span className="composer-suggest-kbd-item"><Kbd keys="tab" /> 补全</span>
        <span className="composer-suggest-kbd-item"><Kbd keys="escape" /> 关闭</span>
      </div>
    </div>
  );
}
