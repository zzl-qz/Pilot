import type { LocalModelService } from "../types/api.js";
import { useEffect, useMemo, useRef, useState, type ComponentType, type KeyboardEvent } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { SegmentedControl, SegmentedControlItem } from "@astryxdesign/core/SegmentedControl";
import { errorInfo } from "../lib/errors.js";
import { PILOT_GITHUB_URL, openExternalUrl } from "../lib/external-links.js";
import { shortcut } from "../lib/interaction.js";
import { permissionLabel } from "../lib/permission.js";
import {
  PET_PREFS_EVENT,
  notifyPetPositionReset,
  notifyPetPreferencesChanged,
  readPetPreferences,
  writePetPreferences,
  type PetPreferences
} from "../lib/pet-companion.js";
import { safeLocalStorage } from "../lib/safe-storage.js";
import { CLOUD_MODEL_TEMPLATES, isLocalEndpoint, recommendLightBrowserModel, recommendModelCapacity, sameModelOrigin, type CloudModelTemplate } from "../lib/model-settings.js";
import { useStore } from "../store.js";
import { api } from "../api.js";
import { Icon } from "./Icon.jsx";
import { Modal } from "./Modal.jsx";
import { ActionButton } from "./ui/ActionButton.js";
import { IconActionButton } from "./ui/IconActionButton.js";
import { SelectField } from "./ui/SelectField.js";
import { ModelOptions, useModelDiscovery } from "./model/ModelDiscovery.jsx";
import { ModelSaveFeedback, useModelForm } from "./model/ModelForm.jsx";
import { ModelProfiles } from "./model/ModelProfiles.js";
import { LocalServicesList } from "./model/LocalServicesList.js";
import { ModelRuntimeSettings } from "./model/ModelRuntimeSettings.jsx";
import { VoiceSettings } from "./model/VoiceSettingsSection.js";
import { PermissionSettings } from "./settings/PermissionSettings.js";
import { AutonomyWatchdogSettings } from "./settings/AutonomyWatchdogSettings.js";
import { AlertSettings } from "./settings/AlertSettings.js";
import { BackgroundSettings } from "./settings/BackgroundSettings.js";
import { SkillsSettings } from "./settings/SkillsSettings.js";
import { PluginsSettings } from "./settings/PluginsSettings.js";
import { AgentProfilesSettings } from "./settings/AgentProfilesSettings.js";
import { MemorySettings } from "./settings/MemorySettings.js";
import { McpSettings } from "./settings/McpSettings.js";
import { BrowserSettings } from "./settings/BrowserSettings.js";
import { SshHostsSettings } from "./settings/SshHostsSettings.js";
import { WebSearchSettings } from "./settings/WebSearchSettings.js";
import { UsageSettings } from "./settings/UsageSettings.js";
import { DiagnosticsSettings } from "./settings/DiagnosticsSettings.js";
import { SettingsControlSearch } from "./settings/SettingsControlSearch.js";
import {
  WORKBENCH_LAYOUT_EVENT,
  highlightSettingControl,
  readWorkbenchLayout,
  searchSettingsControls,
  writeWorkbenchLayout,
  type SettingsControlItem,
  type WorkbenchLayout
} from "../lib/settings-index.js";
import "./settings.css";

interface SettingsSection {
  id: string;
  label: string;
  icon: string;
  description: string;
  keywords?: readonly string[];
  Content: ComponentType;
}

interface SettingsGroup {
  id: string;
  label: string;
  items: readonly SettingsSection[];
}

export const SECTION_GROUPS: readonly SettingsGroup[] = [
  {
    id: 'general',
    label: '常规',
    items: [
      { id: 'model', label: '模型', icon: 'model', description: '配置聊天模型、语音输入，以及请求计价与缓存。', keywords: ['API', 'Key', 'Ollama', 'LM Studio', '语音', 'Whisper', '端点', '预设', '缓存', '计价', '推理'], Content: ModelSettings },
      { id: 'appearance', label: '外观', icon: 'sun', description: '调整工作区主题、强调色、背景图与工作台布局，更改即时生效。', keywords: ['主题', '浅色', '深色', '强调色', '背景', '壁纸', '背景图', '模糊', '工作台布局', '知识工作布局', '检查记录', '桌宠', 'doro', '伙伴'], Content: AppearanceSettings },
      { id: 'search', label: '搜索', icon: 'search', description: '配置联网搜索提供商、API 密钥、本机 SearXNG 与自动回退。', keywords: ['联网', 'SearXNG', '代理', 'Tavily', '博查', 'Brave', 'Exa', 'Serper', '回退'], Content: WebSearchSettings },
      { id: 'alerts', label: '提醒', icon: 'bell', description: '管理完成提示音、窗口外悬浮提醒、系统通知与任务栏提示。', keywords: ['勿扰', '声音', '提示音', '通知', '快捷键', '托盘', '悬浮窗', '休眠', 'Webhook'], Content: AlertSettings }
    ]
  },
  {
    id: 'workflow',
    label: '工作流',
    items: [
      { id: 'permission', label: '权限与模式', icon: 'shield', description: '一键切换工作模式组合，或按需微调权限档位、规则与安全隔离。', keywords: ['自动', '只读', '审批', '门禁', '放行', '规则', '收尾', '组合', '预设'], Content: PermissionSettings },
      { id: 'autonomy', label: '自治与看门狗', icon: 'pulse', description: '配置重启自动续跑 Goal、看门狗定时巡检周期、停滞超时与子会话自动唤醒主会话。', keywords: ['自治', '无人值守', '看门狗', 'watchdog', 'Goal', '续跑', '熔断', '巡检', '停滞', '自动唤醒', '委派'], Content: AutonomyWatchdogSettings },
      { id: 'skills', label: '技能', icon: 'skill', description: '管理常驻技能、按需内置技能库与外部技能安装。', keywords: ['斜杠', '按需', '内置', '安装', '常驻', 'SKILL'], Content: SkillsSettings },
      { id: 'plugins', label: '插件包', icon: 'plug', description: '统一安装、启停与卸载打包 skills / agents / rules / mcp / hooks 的插件目录包。', keywords: ['插件', 'plugin', 'bundle', '五件套', 'hooks', 'rules', '安装', '启停'], Content: PluginsSettings },
      { id: 'mcp', label: 'MCP', icon: 'plug', description: '管理 MCP 服务器与信任关系，接入外部工具。', keywords: ['服务器', '信任', 'stdio', 'HTTP', '外部工具', 'JSON'], Content: McpSettings },
      { id: 'browser', label: '浏览器', icon: 'globe', description: '配置本机 Chrome 远程调试（CDP）接入或内置 Chromium 浏览器。', keywords: ['Chrome', 'Chromium', 'CDP', '调试端口', '9222', '内置浏览器', '登录态', '接管'], Content: BrowserSettings },
      { id: 'ssh', label: 'SSH 主机', icon: 'code', description: '管理远程 Linux 开发机连接、测试连通性、执行远程命令与终端桥接。', keywords: ['SSH', 'Linux', '远程', '服务器', '私钥', '终端', '开发机'], Content: SshHostsSettings },
      { id: 'memory', label: '记忆', icon: 'note', description: '审阅候选记忆，管理当前项目与个人全局记忆。', keywords: ['偏好', '规范', '审阅', '候选', '全局', '习惯'], Content: MemorySettings },
      { id: 'agents', label: '子代理', icon: 'agents', description: '查看内置、项目级与用户级子代理角色。', keywords: ['角色', '覆写', '隔离', '白名单', '黑名单'], Content: AgentProfilesSettings }
    ]
  },
  {
    id: 'system',
    label: '高级与系统',
    items: [
      { id: 'usage', label: '用量', icon: 'chart', description: '查看模型请求、Token、费用预算上限和可估算的费用。', keywords: ['Token', '费用', '成本', '预算', '上限', '额度', '缓存命中', '统计'], Content: UsageSettings },
      { id: 'diagnostics', label: '诊断', icon: 'pulse', description: '检查存储、启动恢复和当前对话的运行记录。', keywords: ['备份', '清理', '恢复', '日志', '脱敏', '兼容', '体检', '存储'], Content: DiagnosticsSettings },
      { id: 'about', label: '关于', icon: 'info', description: '查看本地工作环境和常用快捷键。', keywords: ['快捷键', '工作区', '连接', '环境'], Content: AboutSettings }
    ]
  }
];

const SECTIONS: readonly SettingsSection[] = SECTION_GROUPS.flatMap((group) => group.items);

export function filterSettingsGroups(groups: readonly SettingsGroup[], query: string): SettingsGroup[] {
  const needle = query.trim().toLowerCase();
  if (!needle) return [...groups];
  return groups
    .map((group) => ({
      ...group,
      items: group.items.filter((item) =>
        item.label.toLowerCase().includes(needle)
        || item.description.toLowerCase().includes(needle)
        || item.id.toLowerCase().includes(needle)
        || (item.keywords?.some((keyword) => keyword.toLowerCase().includes(needle)) ?? false)
      )
    }))
    .filter((group) => group.items.length > 0);
}

export function SettingsModal() {
  const selected = useStore(state => state.ui.settingsSection);
  const pendingMemoryDrafts = useStore(state => state.pendingMemoryDrafts);
  const navRef = useRef<HTMLElement>(null);
  const highlightCleanupRef = useRef<(() => void) | null>(null);
  const [navQuery, setNavQuery] = useState('');
  const [activeMatchIndex, setActiveMatchIndex] = useState(0);
  const [systemExpanded, setSystemExpanded] = useState(false);
  const filteredGroups = useMemo(() => filterSettingsGroups(SECTION_GROUPS, navQuery), [navQuery]);
  const controlMatches = useMemo(() => searchSettingsControls(navQuery), [navQuery]);
  const section = SECTIONS.find(item => item.id === selected) ?? SECTIONS[0];
  const { Content } = section;
  const navigate = (id: string) => useStore.getState().setUi({ settingsSection: id });
  const isSystemSectionActive = SECTION_GROUPS.find((group) => group.id === 'system')?.items.some((item) => item.id === section.id) ?? false;
  const showSystemItems = Boolean(navQuery.trim()) || systemExpanded || isSystemSectionActive;
  const navLabel = (item: (typeof SECTIONS)[number]) => {
    if (item.id !== 'memory' || pendingMemoryDrafts <= 0) return item.label;
    return `${item.label} (${pendingMemoryDrafts > 99 ? '99+' : pendingMemoryDrafts})`;
  };
  const filteredItems = useMemo(() => filteredGroups.flatMap((group) => group.items), [filteredGroups]);

  useEffect(() => { setActiveMatchIndex(0); }, [navQuery]);
  useEffect(() => () => { highlightCleanupRef.current?.(); }, []);

  const selectControl = (item: SettingsControlItem) => {
    navigate(item.sectionId);
    highlightCleanupRef.current?.();
    highlightCleanupRef.current = highlightSettingControl(item);
  };

  const handleSearchKeyDown = (event: KeyboardEvent<HTMLInputElement>, focusFirstNav = false) => {
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.key === 'Escape' && navQuery) {
      event.preventDefault();
      event.stopPropagation();
      setNavQuery('');
      return;
    }
    if (navQuery.trim() && controlMatches.length > 0) {
      if (event.key === 'ArrowDown') {
        event.preventDefault();
        setActiveMatchIndex((index) => (index + 1) % controlMatches.length);
        return;
      }
      if (event.key === 'ArrowUp') {
        event.preventDefault();
        setActiveMatchIndex((index) => (index - 1 + controlMatches.length) % controlMatches.length);
        return;
      }
      if (event.key === 'Enter') {
        event.preventDefault();
        selectControl(controlMatches[activeMatchIndex] ?? controlMatches[0]);
        return;
      }
    }
    if (focusFirstNav && event.key === 'ArrowDown') {
      const first = navRef.current?.querySelector<HTMLButtonElement>('.settings-category');
      if (first) { event.preventDefault(); first.focus(); }
      return;
    }
    if (event.key === 'Enter' && navQuery.trim() && filteredItems[0]) {
      event.preventDefault();
      navigate(filteredItems[0].id);
    }
  };
  return (
    <Modal id="settings" title={<><span className="settings-product" aria-hidden="true">Pilot</span>设置</>}
      onClose={() => { setNavQuery(''); useStore.getState().setUi({ settingsOpen: false }); }} wide>
      <div className="settings-layout">
        <nav ref={navRef} className="settings-nav" aria-label="设置分类"
          onKeyDown={(event) => {
            if (!['ArrowUp', 'ArrowDown', 'Home', 'End'].includes(event.key)) return;
            const buttons = [...(navRef.current?.querySelectorAll<HTMLButtonElement>('.settings-category') || [])];
            const index = buttons.findIndex((button) => button === event.target);
            if (!buttons.length || index === -1) return;
            event.preventDefault();
            let next = index;
            if (event.key === 'Home') next = 0;
            else if (event.key === 'End') next = buttons.length - 1;
            else next = (index + (event.key === 'ArrowDown' ? 1 : -1) + buttons.length) % buttons.length;
            buttons[next].focus();
          }}>
          <TextInput id="settings-nav-search" type="search" size="sm" width="100%" label="查找设置" isLabelHidden
            placeholder="查找设置或控件…" autoComplete="off" hasSpellCheck={false} hasClear
            startIcon={<Icon name="search" />} value={navQuery} onChange={setNavQuery}
            onKeyDown={(event) => handleSearchKeyDown(event, true)} />
          {filteredGroups.map((group) => {
            const collapsible = group.id === 'system' && !navQuery.trim();
            const expanded = group.id !== 'system' || showSystemItems;
            return (
              <div key={group.id} className="settings-nav-group" role="group" aria-labelledby={`settings-group-${group.id}`}>
                {collapsible ? (
                  <ActionButton id="settings-system-toggle" variant="ghost" size="xs" className="settings-nav-heading-btn"
                    label={expanded ? `收起${group.label}` : `展开${group.label}`} aria-expanded={expanded}
                    onClick={() => setSystemExpanded((open) => !open)}>
                    <span id={`settings-group-${group.id}`} className="settings-nav-heading-copy">{group.label}</span>
                    <Icon name="chevron" className={`settings-nav-chevron${expanded ? ' is-open' : ''}`} />
                  </ActionButton>
                ) : (
                  <div id={`settings-group-${group.id}`} className="settings-nav-heading">{group.label}</div>
                )}
                {expanded && group.items.map(item => (
                  <ActionButton key={item.id} label={navLabel(item)} icon={<Icon name={item.icon} />}
                    variant="ghost" size="md" className="settings-category"
                    aria-current={section.id === item.id ? 'page' : undefined} aria-controls="settings-page"
                    onClick={() => navigate(item.id)} />
                ))}
              </div>
            );
          })}
          {!filteredGroups.length && !controlMatches.length && (
            <p className="settings-status" role="status">没有匹配的设置项。</p>
          )}
        </nav>
        <div className="settings-mobile-bar">
          <div className="settings-mobile-bar-row">
            <TextInput id="settings-mobile-search" type="search" size="sm" width="100%" label="查找设置" isLabelHidden
              placeholder="查找设置或控件…" autoComplete="off" hasSpellCheck={false} hasClear
              startIcon={<Icon name="search" />} value={navQuery} onChange={setNavQuery}
              onKeyDown={(event) => handleSearchKeyDown(event)} />
            <SelectField
              size="sm"
              wrapperClassName="settings-section-select"
              label="分类"
              hideLabel
              aria-label="设置分类"
              aria-controls="settings-page"
              value={section.id}
              onChange={event => navigate(event.target.value)}
            >
              {SECTION_GROUPS.map((group) => (
                <optgroup key={group.id} label={group.label}>
                  {group.items.map(item => <option key={item.id} value={item.id}>{navLabel(item)}</option>)}
                </optgroup>
              ))}
            </SelectField>
          </div>
          {navQuery.trim() && filteredItems.length > 0 && (
            <div className="settings-mobile-matches" role="region" aria-label="匹配的设置分类">
              {filteredItems.map((item) => (
                <ActionButton key={item.id} size="xs" variant={section.id === item.id ? 'primary' : 'subtle'}
                  label={navLabel(item)} aria-current={section.id === item.id ? 'page' : undefined}
                  onClick={() => navigate(item.id)} />
              ))}
            </div>
          )}
          {navQuery.trim() && !filteredItems.length && !controlMatches.length && (
            <p className="settings-status" role="status">没有匹配的设置项。</p>
          )}
        </div>
        <section className="settings-body" id="settings-page" key={section.id} aria-labelledby="settings-page-title" tabIndex={0}>
          <SettingsControlSearch query={navQuery} matches={controlMatches} activeIndex={activeMatchIndex}
            onActiveIndexChange={setActiveMatchIndex} onSelect={selectControl} onClear={() => setNavQuery('')} />
          <header className="settings-page-heading">
            <h2 id="settings-page-title">{section.label}</h2>
            <p>{section.description}</p>
          </header>
          <Content />
        </section>
      </div>
    </Modal>
  );
}

const THEME_MODES = [{ mode: 'light', label: '浅色' }, { mode: 'dark', label: '深色' }, { mode: 'system', label: '跟随系统' }] as const;
const ACCENTS = [
  { name: 'sky', label: '天蓝' }, { name: 'blue', label: '靛蓝' }, { name: 'violet', label: '紫罗兰' },
  { name: 'green', label: '松绿' }, { name: 'amber', label: '暖橙' }, { name: 'rose', label: '玫红' }
] as const;

function AppearanceSettings() {
  const themeMode = useStore(state => state.ui.themeMode);
  const accent = useStore(state => state.ui.accent);
  const showTurnStats = useStore(state => Boolean(state.ui.showTurnStats));
  const showChecksSummary = useStore(state => Boolean(state.ui.showChecksSummary));
  const showPet = useStore(state => Boolean(state.ui.showPet));
  const showHypotheses = useStore(state => Boolean(state.ui.showHypotheses));
  const nextStepSuggestionMode = useStore(state => state.ui.nextStepSuggestionMode || 'auto');
  const [workbenchLayout, setWorkbenchLayout] = useState<WorkbenchLayout>(readWorkbenchLayout);
  const [petPrefs, setPetPrefs] = useState<PetPreferences>(() => readPetPreferences(safeLocalStorage()));

  useEffect(() => {
    if (typeof window === 'undefined' || typeof window.addEventListener !== 'function') return undefined;
    const syncLayout = () => setWorkbenchLayout(readWorkbenchLayout());
    const syncPetPrefs = (event: Event) => {
      const next = (event as CustomEvent<PetPreferences>).detail;
      if (next) setPetPrefs(next);
    };
    window.addEventListener(WORKBENCH_LAYOUT_EVENT, syncLayout);
    window.addEventListener(PET_PREFS_EVENT, syncPetPrefs);
    return () => {
      window.removeEventListener(WORKBENCH_LAYOUT_EVENT, syncLayout);
      window.removeEventListener(PET_PREFS_EVENT, syncPetPrefs);
    };
  }, []);

  const updatePetPrefs = (patch: Partial<PetPreferences>) => {
    const next = { ...petPrefs, ...patch };
    setPetPrefs(next);
    writePetPreferences(next, safeLocalStorage());
    notifyPetPreferencesChanged(next);
  };

  const chooseLayout = (next: WorkbenchLayout) => {
    setWorkbenchLayout(next);
    writeWorkbenchLayout(next);
  };

  return <>
    <section className="settings-group settings-row">
      <div><h3>主题</h3><p>跟随系统时，Pilot 会随系统切换浅色与深色。</p></div>
      <SegmentedControl id="theme-options" label="主题" value={themeMode} onChange={value => useStore.getState().setTheme(value)}>
        {THEME_MODES.map(item => <SegmentedControlItem key={item.mode} value={item.mode} label={item.label} />)}
      </SegmentedControl>
    </section>
    <section className="settings-group settings-row">
      <div><h3>强调色</h3><p>应用于工作区内的高亮和提示。</p></div>
      <div className="settings-accents" id="accent-options" role="group" aria-label="强调色">
        {ACCENTS.map(item => (
          <IconActionButton key={item.name} label={item.label} variant="ghost" size="md" className="settings-swatch"
            icon={<span className={`settings-color is-${item.name}`} />} aria-pressed={accent === item.name}
            onClick={() => useStore.getState().setAccent(item.name)} />
        ))}
        <p aria-live="polite">当前为 {ACCENTS.find(item => item.name === accent)?.label || '天蓝'}</p>
      </div>
    </section>
    <BackgroundSettings />
    <section className="settings-group settings-knowledge-layout-card" id="settings-workbench-layout">
      <div className="settings-row">
        <div>
          <h3>工作台布局</h3>
          <p>{workbenchLayout === 'knowledge'
            ? '当前：知识工作布局（隐藏 Git/IDE/命令，专注对话、文档与产物）。'
            : '当前：编码工作台（默认），保留完整的代码编辑、Git 变更与命令面板。'}</p>
        </div>
        <SegmentedControl id="workbench-layout-options" label="工作台布局" value={workbenchLayout}
          onChange={value => chooseLayout(value === 'knowledge' ? 'knowledge' : 'coding')}>
          <SegmentedControlItem value="coding" label="编码工作台（默认）" />
          <SegmentedControlItem value="knowledge" label="知识工作布局" />
        </SegmentedControl>
      </div>
    </section>
    <section className="settings-group settings-row">
      <div><h3>每轮用量显示</h3><p>简洁模式下默认淡化每轮耗时与缓存条，悬停或展开时清晰呈现。</p></div>
      <SegmentedControl id="turn-stats-options" label="每轮用量显示" value={showTurnStats ? 'always' : 'quiet'}
        onChange={value => useStore.getState().setShowTurnStats(value === 'always')}>
        <SegmentedControlItem value="quiet" label="简洁" />
        <SegmentedControlItem value="always" label="始终高亮" />
      </SegmentedControl>
    </section>
    <section className="settings-group settings-row">
      <div><h3>检查记录卡</h3><p>控制结果下方的「检查记录 · x/y 项未通过」折叠条；默认隐藏，需要核对命令与退出码时再打开。</p></div>
      <SegmentedControl id="checks-summary-options" label="检查记录卡" value={showChecksSummary ? 'show' : 'hide'}
        onChange={value => useStore.getState().setShowChecksSummary(value === 'show')}>
        <SegmentedControlItem value="hide" label="隐藏" />
        <SegmentedControlItem value="show" label="显示" />
      </SegmentedControl>
    </section>
    <section className="settings-group">
      <div className="settings-row">
        <div><h3>桌面伙伴（Doro）</h3><p>在右下角显示随任务状态变化的交互桌宠；默认关闭以保持编码界面简洁。</p></div>
        <SegmentedControl id="pet-companion-options" label="桌面伙伴（Doro）" value={showPet ? 'show' : 'hide'}
          onChange={value => useStore.getState().setShowPet(value === 'show')}>
          <SegmentedControlItem value="hide" label="关闭" />
          <SegmentedControlItem value="show" label="开启" />
        </SegmentedControl>
      </div>
      {showPet && (
        <>
          <div className="settings-row">
            <div><h4>桌宠尺寸</h4><p>紧凑尺寸更省空间，避免在分屏下遮挡右侧视野。</p></div>
            <SegmentedControl id="pet-size-options" label="桌宠尺寸" value={petPrefs.size}
              onChange={value => updatePetPrefs({ size: value === 'compact' ? 'compact' : 'normal' })}>
              <SegmentedControlItem value="normal" label="标准" />
              <SegmentedControlItem value="compact" label="紧凑" />
            </SegmentedControl>
          </div>
          <div className="settings-row">
            <div><h4>重要状态主动冒泡</h4><p>仅在待审批、完成或报错时自动弹出轻量单行提示，不打扰常规输入。</p></div>
            <SegmentedControl id="pet-autopeek-options" label="重要状态主动冒泡" value={petPrefs.autoPeek ? 'on' : 'off'}
              onChange={value => updatePetPrefs({ autoPeek: value === 'on' })}>
              <SegmentedControlItem value="on" label="开启" />
              <SegmentedControlItem value="off" label="关闭" />
            </SegmentedControl>
          </div>
          <div className="settings-row">
            <div><h4>停靠位置</h4><p>{`已互动摸摸头 ${petPrefs.patCount} 次 · 支持拖拽任意停靠。`}</p></div>
            <ActionButton id="pet-reset-position" size="sm" variant="secondary" label="归位右下角"
              onClick={() => {
                notifyPetPositionReset();
                useStore.getState().showNotice('已将 Doro 归位到右下角');
              }} />
          </div>
        </>
      )}
    </section>
    <section className="settings-group settings-row">
      <div><h3>假设账本条</h3><p>在输入区上方展示代理假设跟踪状态；默认开启，不需要时可关闭。</p></div>
      <SegmentedControl id="hypotheses-options" label="假设账本条" value={showHypotheses ? 'show' : 'hide'}
        onChange={value => useStore.getState().setShowHypotheses(value === 'show')}>
        <SegmentedControlItem value="hide" label="关闭" />
        <SegmentedControlItem value="show" label="开启" />
      </SegmentedControl>
    </section>
    <section className="settings-group settings-row">
      <div><h3>下一步输入建议</h3><p>回复结束后在空输入框给出灰色下一步提示（Tab 或 → 采纳）；「智能」模式下对远程模型与中转站默认开启，仅本机模型自动关闭。</p></div>
      <SegmentedControl id="next-step-suggestion-options" label="下一步输入建议" value={nextStepSuggestionMode}
        onChange={value => useStore.getState().setNextStepSuggestionMode(value === 'on' || value === 'off' ? value : 'auto')}>
        <SegmentedControlItem value="auto" label="智能（推荐）" />
        <SegmentedControlItem value="on" label="开启" />
        <SegmentedControlItem value="off" label="关闭" />
      </SegmentedControl>
    </section>
  </>;
}

const LOCAL_MODEL_TEMPLATES = [
  { label: 'Ollama (免密钥)', endpoint: 'http://127.0.0.1:11434/v1', model: 'qwen2.5-coder:14b' },
  { label: 'LM Studio (免密钥)', endpoint: 'http://127.0.0.1:1234/v1', model: '' },
  { label: 'llama.cpp (免密钥)', endpoint: 'http://127.0.0.1:8080/v1', model: '' },
  { label: 'vLLM (免密钥)', endpoint: 'http://127.0.0.1:8000/v1', model: '' }
] as const;

function ModelSettings() {
  const settings = useStore(state => state.settingsData);
  const { name, endpoint, key, contextTokens, maxOutputTokens, childModel, browserModel, planningModel, executionModel, setName, setEndpoint, setKey, setContextTokens, setMaxOutputTokens, setChildModel, setBrowserModel, setPlanningModel, setExecutionModel, saving, feedback, save, clearKey, resetFromSettings } = useModelForm({ model: settings?.model, endpoint: settings?.modelEndpoint, contextTokens: settings?.contextTokens, maxOutputTokens: settings?.maxOutputTokens, childModel: settings?.childModel, browserModel: settings?.browserModel, planningModel: settings?.planningModel, executionModel: settings?.executionModel });
  const discovery = useModelDiscovery({ endpoint, apiKey: key });
  const [templateHint, setTemplateHint] = useState('');
  const [templateError, setTemplateError] = useState(false);
  const [localServices, setLocalServices] = useState<LocalModelService[] | null>(null);
  const [scanningLocal, setScanningLocal] = useState(false);
  const [profilesRevision, setProfilesRevision] = useState(0);
  const probeStatus = useRef<HTMLParagraphElement>(null);

  useEffect(() => {
    if (!discovery.probing && !discovery.models.length) probeStatus.current?.scrollIntoView({ block: 'nearest' });
  }, [discovery.hint, discovery.models.length, discovery.probing]);

  const capacitySuggestion = recommendModelCapacity(name);
  const lightBrowserSuggestion = recommendLightBrowserModel(name);
  const effectiveContext = Number(String(contextTokens || '').trim()) || 128_000;
  const effectiveOutput = Number(String(maxOutputTokens || '').trim()) || 16_000;
  const showCapacitySuggestion = Boolean(
    capacitySuggestion
    && (
      Math.abs(effectiveContext - capacitySuggestion.contextTokens) > 1024
      || Math.abs(effectiveOutput - capacitySuggestion.maxOutputTokens) > 1024
    )
  );

  const savedEndpoint = settings?.modelEndpoint || '';
  const draftEndpoint = endpoint.trim() || savedEndpoint;
  const local = isLocalEndpoint(draftEndpoint);
  let keyPlaceholder = local ? '本机服务可留空（免密钥）' : '尚未保存密钥，请填写该端点的 API Key';
  if (settings?.modelApiKeySet && sameModelOrigin(savedEndpoint, draftEndpoint)) {
    keyPlaceholder = `已保存 ${settings.modelApiKeyMasked || ''}（不填沿用）`;
  } else if (settings?.modelApiKeySet && !local) {
    keyPlaceholder = '新端点不会沿用已保存的密钥';
  }

  function changeEndpoint(next: string, hint = '') {
    if (key && !sameModelOrigin(draftEndpoint, next.trim() || savedEndpoint)) {
      setKey('');
      hint += '已切换端点，未保存的密钥已清空。';
    }
    setEndpoint(next);
    setTemplateError(false);
    setTemplateHint(hint);
  }

  function applyCloudTemplate(template: CloudModelTemplate) {
    const capacity = template.contextTokens == null ? '窗口与输出沿用服务端默认值' : `窗口 ${template.contextTokens.toLocaleString()}`;
    changeEndpoint(template.endpoint, `已填入 ${template.label} 模板（${template.model}，${capacity}）。${template.hint}`);
    setName(template.model);
    setContextTokens(String(template.contextTokens ?? ''));
    setMaxOutputTokens(String(template.maxOutputTokens ?? ''));
  }

  function applyLocalTemplate(template: (typeof LOCAL_MODEL_TEMPLATES)[number]) {
    setEndpoint(template.endpoint);
    if (template.model && !name.trim()) setName(template.model);
    setKey('');
    setTemplateError(false);
    setTemplateHint(`已填入 ${template.label} 端点（${template.endpoint}），点「探测可用模型」可直接拉取本机已加载模型。`);
  }

  async function scanLocalServices() {
    setScanningLocal(true);
    setLocalServices(null);
    setTemplateError(false);
    try {
      const result = await api.scanLocalModels();
      const services = result?.services ?? [];
      setLocalServices(services);
      setTemplateHint(services.length
        ? `发现 ${services.length} 个在线本机模型服务，可直接填入表单、存为预设或设为备用。`
        : '未发现运行中的本机模型服务（已检测 Ollama 11434、LM Studio 1234、llama.cpp 8080、vLLM 8000）。');
    } catch (error) {
      setTemplateError(true);
      setTemplateHint(`扫描本机服务失败：${errorInfo(error).message || '请稍后重试'}`);
    } finally {
      setScanningLocal(false);
    }
  }

  return <>
    <section className="settings-group">
      <div className="settings-group-heading">
        <h3>聊天服务</h3>
        <p>{settings?.model ? <>当前使用 <strong>{settings.model}</strong>，保存后应用于后续请求。</> : '填写模型名称和服务端点，保存后应用于后续请求。'}</p>
      </div>
      <div className="settings-template-bar" role="group" aria-label="云端模型服务快捷模板">
        <span className="settings-template-label">云端快捷填入：</span>
        {CLOUD_MODEL_TEMPLATES.map(template => (
          <ActionButton key={template.id} id={`settings-model-cloud-${template.id}`} size="sm" variant="subtle" label={template.label} disabled={saving}
            onClick={() => applyCloudTemplate(template)} />
        ))}
      </div>
      <div className="settings-template-bar" role="group" aria-label="本机免密钥快捷模板">
        <span className="settings-template-label">免密钥本机快捷填入：</span>
        <ActionButton id="settings-model-scan-local" size="sm" variant="secondary" label={scanningLocal ? '扫描中…' : '扫描本机模型服务'} disabled={saving || scanningLocal} aria-busy={scanningLocal} onClick={() => void scanLocalServices()} />
        {LOCAL_MODEL_TEMPLATES.map(template => (
          <ActionButton key={template.endpoint} size="sm" variant="subtle" label={template.label} disabled={saving}
            onClick={() => applyLocalTemplate(template)} />
        ))}
      </div>
      {templateHint && <p id="settings-model-template-hint" className="settings-status" role={templateError ? 'alert' : 'status'}>{templateHint}</p>}
      <LocalServicesList
        services={localServices}
        disabled={saving || scanningLocal}
        onFill={(service, model) => {
          setEndpoint(service.endpoint);
          if (model) setName(model);
          setKey('');
          setTemplateError(false);
          setTemplateHint(model ? `已填入 ${service.name} 的 ${model}（免密钥）。` : `已填入 ${service.name} 端点（${service.endpoint}）。`);
        }}
        onProfilesChanged={() => setProfilesRevision(value => value + 1)}
        onHint={(text, isError) => { setTemplateError(Boolean(isError)); setTemplateHint(text); }}
      />
      <form className="settings-form" onSubmit={event => {
        event.preventDefault();
        if (name.trim() && !saving) void save();
      }} onKeyDown={event => {
        if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault();
      }}>
        <div className="settings-field-grid">
          <TextInput id="settings-model-name" label="模型名称" size="lg" width="100%" value={name} onChange={setName}
            isDisabled={saving} hasSpellCheck={false} autoComplete="off" />
          <TextInput id="settings-model-child" label="子代理模型" size="lg" width="100%" value={childModel} onChange={setChildModel}
            isDisabled={saving} hasSpellCheck={false} autoComplete="off" placeholder="留空则子代理使用主模型" />
          <div className="settings-field-wide">
            <TextInput id="settings-model-browser" label="浏览器子代理模型（推荐轻快模型）" size="lg" width="100%" value={browserModel} onChange={setBrowserModel}
              isDisabled={saving} hasSpellCheck={false} autoComplete="off" placeholder="留空沿用子代理模型或主模型（如 gemini-2.5-flash / gpt-4.1-mini）" />
          </div>
          <TextInput id="settings-model-planning" label="规划模型（强推理，支持预设名/ID）" size="lg" width="100%" value={planningModel} onChange={setPlanningModel}
            isDisabled={saving} hasSpellCheck={false} autoComplete="off" placeholder="留空用主模型；支持模型名或跨供应商预设名/ID" />
          <TextInput id="settings-model-execution" label="执行模型（轻快，支持预设名/ID）" size="lg" width="100%" value={executionModel} onChange={setExecutionModel}
            isDisabled={saving} hasSpellCheck={false} autoComplete="off" placeholder="留空用主模型；计划落定后自动切换，支持跨供应商预设" />
          <div className="settings-field-wide">
            <TextInput id="settings-model-endpoint" label="API 端点" size="lg" width="100%" value={endpoint} onChange={value => changeEndpoint(value)}
              isDisabled={saving} inputMode="url" hasSpellCheck={false} autoComplete="off" />
          </div>
          <TextInput id="settings-model-context" label="上下文窗口" size="lg" width="100%" value={contextTokens} onChange={setContextTokens}
            isDisabled={saving} inputMode="numeric" placeholder="留空由服务端按端点和模型确定" />
          <TextInput id="settings-model-output" label="最大输出" size="lg" width="100%" value={maxOutputTokens} onChange={setMaxOutputTokens}
            isDisabled={saving} inputMode="numeric" placeholder="留空使用服务端默认输出预留" />
        </div>
        {lightBrowserSuggestion && browserModel.trim() !== lightBrowserSuggestion && (
          <div className="settings-template-bar" role="status">
            <span className="settings-template-label">
              推荐为浏览器子代理配置轻快模型（加速页面交互并节省主模型配额）：<code>{lightBrowserSuggestion}</code>
            </span>
            <ActionButton
              id="settings-model-apply-browser-light"
              size="xs"
              variant="subtle"
              label={`设为 ${lightBrowserSuggestion}`}
              disabled={saving}
              onClick={() => setBrowserModel(lightBrowserSuggestion)}
            />
          </div>
        )}
        {showCapacitySuggestion && capacitySuggestion && (
          <div className="settings-template-bar" role="status">
            <span className="settings-template-label">
              {capacitySuggestion.family} 推荐窗口：上下文 {capacitySuggestion.contextTokens.toLocaleString()} · 输出 {capacitySuggestion.maxOutputTokens.toLocaleString()}
            </span>
            <ActionButton
              id="settings-model-apply-capacity"
              size="xs"
              variant="subtle"
              label="填入推荐窗口"
              disabled={saving}
              onClick={() => {
                setContextTokens(String(capacitySuggestion.contextTokens));
                setMaxOutputTokens(String(capacitySuggestion.maxOutputTokens));
              }}
            />
          </div>
        )}
        <TextInput id="settings-model-key" label="API Key" size="lg" width="100%" type="password"
          isDisabled={saving} value={key} onChange={setKey} autoComplete="new-password"
          placeholder={keyPlaceholder} />
        <div className="settings-form-actions">
          <ActionButton id="settings-model-clear-key" label="清除 Key" variant="danger" className="settings-danger" disabled={saving || !settings?.modelApiKeySet}
            onClick={() => useStore.getState().askConfirm({
              title: '清除 API Key',
              message: isLocalEndpoint(endpoint)
                ? '清除后将不携带认证头，本机 Ollama / LM Studio 等免密钥服务仍可正常调用。确定清除吗？'
                : '清除后需要鉴权的云端端点会请求失败；本机或免密钥服务仍可调用。确定清除吗？',
              confirmText: '清除',
              danger: true,
              onConfirm: clearKey
            })} />
          <div>
            <ActionButton id="settings-model-fetch" variant="secondary" label="探测可用模型" loadingLabel="探测中…" loading={discovery.probing}
              disabled={saving} onClick={discovery.probe} />
            <ActionButton id="settings-model-save" type="submit" label="保存" loadingLabel="保存中…" loading={saving} variant="primary"
              disabled={!name.trim()} />
          </div>
        </div>
        <ModelSaveFeedback id="settings-model-save-feedback" feedback={feedback} />
        {discovery.hint && <p ref={probeStatus} id="settings-model-hint" className="settings-status" role={discovery.error ? 'alert' : 'status'}>{discovery.hint}</p>}
      </form>
      <ModelOptions models={discovery.models} value={name} onSelect={setName} disabled={saving} discovered={discovery.discovered} />
    </section>
    <ModelProfiles
      draft={{ model: name, endpoint, apiKey: key, contextTokens, maxOutputTokens, childModel }}
      refreshKey={profilesRevision}
      onActivated={profile => resetFromSettings(profile)}
    />
    <VoiceSettings />
    <ModelRuntimeSettings model={settings?.model || ''} endpoint={settings?.modelEndpoint || ''} />
  </>;
}

function AboutSettings() {
  const workspace = useStore((state) => state.workspace);
  const connection = useStore((state) => state.ui.connection);
  const permissionMode = useStore((state) => state.permissionMode);
  return (
    <div id="settings-about">
      <section className="settings-group">
        <h3>Pilot 本地编码工作区</h3>
        <dl className="diag-grid">
          <div><dt>工作区</dt><dd id="settings-about-workspace">{workspace || '未选择'}</dd></div>
          <div><dt>连接</dt><dd id="settings-about-connection">{connection.text}</dd></div>
          <div><dt>权限</dt><dd id="settings-about-permission">{permissionLabel(permissionMode)}</dd></div>
        </dl>
        <div className="settings-row">
          <div><h4>开源仓库</h4><p>github.com/zzl-qz/Pilot · 查看源码、更新动态与反馈问题。</p></div>
          <ActionButton
            id="about-github-link"
            size="sm"
            variant="secondary"
            icon={<Icon name="github" />}
            label="访问 GitHub"
            onClick={() => {
              void openExternalUrl(PILOT_GITHUB_URL).then((result) => {
                if (!result.ok && result.message) useStore.getState().showNotice(result.message);
              });
            }}
          />
        </div>
      </section>
      <section className="settings-group">
        <div className="settings-row">
          <div><h3>常用快捷键</h3><p>完整列表（含审批、选择与模式切换）可在工作台按 {shortcut('/')} 打开。</p></div>
          <ActionButton size="sm" variant="secondary" label="查看全部快捷键"
            onClick={() => useStore.getState().setUi({ settingsOpen: false, shortcutsOpen: true })} />
        </div>
        <dl className="shortcut-list">
          {[
            ['新任务', shortcut('N')],
            ['命令面板', shortcut('K')],
            ['展开侧栏', shortcut('B')],
            ['审阅面板', shortcut('J')],
            ['切换分析/执行模式', 'Shift+Tab'],
            ['快捷键速查表', shortcut('/')]
          ].map(([label, key]) => <div key={label}><dt>{label}</dt><dd><kbd>{key}</kbd></dd></div>)}
        </dl>
      </section>
    </div>
  );
}
