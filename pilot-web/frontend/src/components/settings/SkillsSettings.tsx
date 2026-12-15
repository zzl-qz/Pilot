import type * as S from "../../types/server.js";
import type { SkillDetailResponse, SkillsResponseWithState } from "../../types/api.js";
import { useEffect, useMemo, useRef, useState } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { CheckboxInput } from "@astryxdesign/core/CheckboxInput";
import { QUICK_COMMANDS } from "../../lib/commands.js";
import { errorInfo } from "../../lib/errors.js";
import {
  emptySkillsHint,
  gitUrlProblem,
  isSkillEager,
  isSkillEnabled,
  mergeCommands,
  parseInstallSource,
  partitionSkills,
  summarizeInstallResults,
  toSkillCommands,
  type SkillLike
} from "../../lib/skills.js";
import { useStore } from "../../store.js";
import { api } from "../../api.js";
import { Icon } from "../Icon.jsx";
import { ActionButton } from "../ui/ActionButton.js";

type SkillsTab = "active" | "builtin";

interface SkillDetailState {
  loading: boolean;
  data?: SkillDetailResponse | null;
  error?: string;
}

function skillKey(skill: SkillLike): string {
  return `${skill.source || "skill"}:${skill.name || skill.id || ""}`;
}

function skillCommandLabel(skill: SkillLike): string {
  const bare = (skill.command || skill.name || "").replace(/^\/+/, "");
  return bare ? `/${bare}` : "";
}

function skillSourceBadge(skill: SkillLike): { label: string; className: string } {
  if (skill.source === "project") return { label: "项目级", className: "skill-source is-project" };
  if (skill.source === "builtin") {
    if (!isSkillEnabled(skill)) return { label: "内置", className: "skill-source is-builtin" };
    return isSkillEager(skill)
      ? { label: "内置 · 常驻", className: "skill-source is-eager" }
      : { label: "内置 · 按需", className: "skill-source is-ondemand" };
  }
  return { label: "用户级", className: "skill-source is-user" };
}

export function applySkillsResponse(data: SkillsResponseWithState | null | undefined) {
  if (!data || !Array.isArray(data.available)) {
    void useStore.getState().loadSkills();
    return;
  }
  const list = data.available;
  useStore.setState({
    skills: list,
    skillsMeta: {
      projectRoot: data.projectRoot || "",
      userRoot: data.userRoot || "",
      invalid: Array.isArray(data.invalid) ? data.invalid : []
    },
    quickCommands: mergeCommands(QUICK_COMMANDS, toSkillCommands(list))
  });
}

export interface SkillRowProps {
  skill: SkillLike;
  expanded: boolean;
  detail?: SkillDetailState;
  busy: boolean;
  onTogglePreview: (skill: SkillLike) => void;
  onRetryDetail: (skill: SkillLike) => void;
  onUpdateState: (skill: SkillLike, patch: { enabled?: boolean; eager?: boolean }) => void;
  onRequestUninstall: (skill: SkillLike) => void;
}

export function SkillRow({
  skill,
  expanded,
  detail,
  busy,
  onTogglePreview,
  onRetryDetail,
  onUpdateState,
  onRequestUninstall
}: SkillRowProps) {
  const cmd = skillCommandLabel(skill);
  const bareCmd = cmd.replace(/^\/+/, "");
  const enabled = isSkillEnabled(skill);
  const eager = isSkillEager(skill);
  const badge = skillSourceBadge(skill);
  const isBuiltin = skill.source === "builtin";
  const isRemovable = skill.source === "project" || skill.source === "user";

  return <li className={`skill-item${enabled ? "" : " is-disabled"}${expanded ? " is-expanded" : ""}`}>
    <div className="skill-item-head">
      <div className="skill-item-identity">
        <b className="skill-cmd">{cmd}</b>
        {skill.name && skill.name !== bareCmd && <span className="skill-name">{skill.name}</span>}
        <span className={badge.className}>{badge.label}</span>
        {!enabled && <span className="skill-source is-off">已禁用</span>}
      </div>
      <div className="skill-item-actions">
        <ActionButton
          size="xs"
          variant="ghost"
          label={expanded ? "收起预览" : "预览"}
          aria-expanded={expanded}
          onClick={() => onTogglePreview(skill)}
        />
        {isBuiltin ? <>
          <ActionButton
            size="xs"
            variant={eager ? "secondary" : "ghost"}
            label={eager ? "取消常驻" : "常驻"}
            aria-pressed={eager}
            disabled={busy || !enabled}
            title={!enabled ? "先启用该技能，再设为常驻" : eager ? "取消常驻，改为按需加载" : "设为常驻，固定注入系统提示词与默认 / 菜单"}
            onClick={() => onUpdateState(skill, { eager: !eager })}
          />
          <ActionButton
            size="xs"
            variant="ghost"
            label={enabled ? "禁用" : "启用"}
            disabled={busy}
            onClick={() => onUpdateState(skill, { enabled: !enabled })}
          />
        </> : <>
          <ActionButton
            size="xs"
            variant="ghost"
            label={enabled ? "禁用" : "启用"}
            disabled={busy}
            onClick={() => onUpdateState(skill, { enabled: !enabled })}
          />
          {isRemovable && <ActionButton
            size="xs"
            variant="danger"
            className="settings-danger"
            label="卸载"
            disabled={busy}
            onClick={() => onRequestUninstall(skill)}
          />}
        </>}
      </div>
    </div>
    {skill.description && <p className="skill-desc">{skill.description}</p>}
    {expanded && <div className="skill-detail">
      {detail?.loading && <p className="settings-status" role="status">正在读取 SKILL.md…</p>}
      {!detail?.loading && detail?.error && <div className="settings-inline-actions">
        <p className="settings-status" role="alert">{detail.error}</p>
        <ActionButton size="xs" variant="secondary" label="重试" onClick={() => onRetryDetail(skill)} />
      </div>}
      {!detail?.loading && detail?.data && <>
        <div className="skill-detail-meta">
          {detail.data.directory && <span>目录：<code>{detail.data.directory}</code></span>}
          {!!detail.data.files?.length && <div className="skill-detail-files">
            <span>附带文件（{detail.data.files.length}）：</span>
            {detail.data.files.map(file => <code key={file} className="skill-detail-file">{file}</code>)}
          </div>}
        </div>
        <pre className="skill-detail-body">{detail.data.body || "（SKILL.md 正文为空）"}</pre>
      </>}
    </div>}
  </li>;
}

function stateChangeNotice(name: string, patch: { enabled?: boolean; eager?: boolean }): string {
  if (patch.eager === true) return `已将「${name}」设为常驻，将注入系统提示词与默认 / 菜单。`;
  if (patch.eager === false) return `已取消「${name}」常驻，恢复为按需加载。`;
  if (patch.enabled === false) return `已禁用技能「${name}」。`;
  return `已启用技能「${name}」。`;
}

export function SkillsSettings() {
  const sessionId = useStore(state => state.sessionId);
  const skills = useStore(state => state.skills);
  const meta = useStore(state => state.skillsMeta);
  const [installing, setInstalling] = useState(false);
  const [loading, setLoading] = useState(true);
  const [refresh, setRefresh] = useState(0);
  const [tab, setTab] = useState<SkillsTab>("active");
  const [query, setQuery] = useState("");
  const [previewKey, setPreviewKey] = useState("");
  const [details, setDetails] = useState<Record<string, SkillDetailState>>({});
  const [mutatingKey, setMutatingKey] = useState("");
  const [actionError, setActionError] = useState("");
  const detailAbortRef = useRef<AbortController | null>(null);
  const tabListRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    let live = true;
    setLoading(true);
    void useStore.getState().loadSkills().finally(() => {
      if (live) setLoading(false);
    });
    return () => { live = false; };
  }, [sessionId, refresh]);

  useEffect(() => {
    detailAbortRef.current?.abort();
    detailAbortRef.current = null;
    setPreviewKey("");
    setDetails({});
    setActionError("");
    return () => {
      detailAbortRef.current?.abort();
      detailAbortRef.current = null;
    };
  }, [sessionId]);

  const stats = useMemo(() => {
    let eagerCount = 0;
    let onDemandBuiltinCount = 0;
    let disabledCount = 0;
    for (const skill of skills) {
      if (!isSkillEnabled(skill)) {
        disabledCount += 1;
      } else if (isSkillEager(skill)) {
        eagerCount += 1;
      } else if (skill.source === "builtin") {
        onDemandBuiltinCount += 1;
      }
    }
    return { eagerCount, onDemandBuiltinCount, disabledCount };
  }, [skills]);

  const unfiltered = useMemo(() => partitionSkills(skills, ""), [skills]);
  const filtered = useMemo(() => partitionSkills(skills, query), [skills, query]);
  const visibleSkills = tab === "active" ? filtered.active : filtered.builtinLibrary;
  const trimmedQuery = query.trim();

  async function fetchDetail(skill: SkillLike, force = false) {
    const key = skillKey(skill);
    if (!skill.name) return;
    if (!force && details[key]?.data && !details[key]?.error) return;
    detailAbortRef.current?.abort();
    const controller = new AbortController();
    detailAbortRef.current = controller;
    setDetails(current => ({ ...current, [key]: { loading: true } }));
    try {
      const data = await api.skillDetail(skill.name, sessionId || undefined, controller.signal);
      if (controller.signal.aborted) return;
      setDetails(current => ({ ...current, [key]: { loading: false, data } }));
    } catch (error) {
      if (controller.signal.aborted) return;
      setDetails(current => ({
        ...current,
        [key]: { loading: false, error: errorInfo(error).message || "读取技能详情失败" }
      }));
    }
  }

  function togglePreview(skill: SkillLike) {
    const key = skillKey(skill);
    if (previewKey === key) {
      detailAbortRef.current?.abort();
      detailAbortRef.current = null;
      setPreviewKey("");
      return;
    }
    setPreviewKey(key);
    void fetchDetail(skill);
  }

  async function updateSkillState(skill: SkillLike, patch: { enabled?: boolean; eager?: boolean }) {
    const key = skillKey(skill);
    if (!skill.name || mutatingKey) return;
    setMutatingKey(key);
    setActionError("");
    try {
      const updated = await api.skillSetState({
        name: skill.name,
        ...patch,
        sessionId: sessionId || undefined
      });
      applySkillsResponse(updated);
      setDetails(current => {
        const entry = current[key];
        if (!entry?.data) return current;
        return {
          ...current,
          [key]: {
            ...entry,
            data: {
              ...entry.data,
              ...(patch.enabled !== undefined ? { enabled: patch.enabled } : null),
              ...(patch.eager !== undefined ? { eager: patch.eager } : null)
            }
          }
        };
      });
      useStore.getState().showNotice(stateChangeNotice(skill.name, patch));
    } catch (error) {
      const message = `更新技能「${skill.name}」状态失败：${errorInfo(error).message}`;
      setActionError(message);
      useStore.getState().showNotice(message);
    } finally {
      setMutatingKey("");
    }
  }

  async function uninstallConfirmed(skill: SkillLike) {
    const key = skillKey(skill);
    if (!skill.name || (skill.source !== "project" && skill.source !== "user") || mutatingKey) return;
    setMutatingKey(key);
    setActionError("");
    try {
      await api.skillUninstall(skill.name, skill.source, sessionId || undefined);
      if (previewKey === key) setPreviewKey("");
      setDetails(current => {
        if (!(key in current)) return current;
        const next = { ...current };
        delete next[key];
        return next;
      });
      await useStore.getState().loadSkills();
      useStore.getState().showNotice(`已卸载技能「${skill.name}」。`);
    } catch (error) {
      const message = `卸载技能「${skill.name}」失败：${errorInfo(error).message}`;
      setActionError(message);
      useStore.getState().showNotice(message);
    } finally {
      setMutatingKey("");
    }
  }

  function requestUninstall(skill: SkillLike) {
    if (!skill.name || (skill.source !== "project" && skill.source !== "user")) return;
    const scopeText = skill.source === "project" ? "项目" : "用户";
    useStore.getState().askConfirm({
      title: `卸载技能「${skill.name}」`,
      message: `卸载会删除${scopeText}目录里的技能文件（${skill.directory || skill.name}），无法自动撤销。确定卸载吗？`,
      confirmText: "卸载",
      danger: true,
      onConfirm: () => uninstallConfirmed(skill)
    });
  }

  function onTabKeyDown(event: React.KeyboardEvent<HTMLDivElement>) {
    if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
    event.preventDefault();
    const nextTab: SkillsTab = event.key === "Home"
      ? "active"
      : event.key === "End"
        ? "builtin"
        : tab === "active"
          ? "builtin"
          : "active";
    setTab(nextTab);
    const target = tabListRef.current?.querySelector<HTMLElement>(`[data-skills-tab="${nextTab}"]`);
    target?.focus();
  }

  return <section className="settings-group">
    <div className="settings-group-heading skills-header">
      <div className="skills-header-title">
        <h3>技能管理</h3>
        <span className="skills-stats" aria-label="技能统计">
          常驻 {stats.eagerCount} · 按需内置 {stats.onDemandBuiltinCount}
          {stats.disabledCount > 0 ? ` · 已禁用 ${stats.disabledCount}` : ""}
        </span>
      </div>
      <ActionButton
        id="skills-install-open"
        variant="primary"
        size="sm"
        label={installing ? "收起安装" : "安装技能…"}
        aria-expanded={installing}
        aria-controls={installing ? "skills-install" : undefined}
        onClick={() => setInstalling(open => !open)}
      />
    </div>

    {installing && <SkillsInstall onDone={() => { void useStore.getState().loadSkills(); }} />}

    <div className="skills-toolbar">
      <div
        ref={tabListRef}
        className="skills-tabs"
        role="tablist"
        aria-label="技能视图"
        onKeyDown={onTabKeyDown}
      >
        <ActionButton
          role="tab"
          size="xs"
          variant="ghost"
          className={`skills-tab${tab === "active" ? " is-active" : ""}`}
          aria-selected={tab === "active"}
          aria-controls="settings-skills-list"
          tabIndex={tab === "active" ? 0 : -1}
          data-skills-tab="active"
          label={`常驻与个人 (${trimmedQuery ? filtered.active.length : unfiltered.active.length})`}
          onClick={() => setTab("active")}
        />
        <ActionButton
          role="tab"
          size="xs"
          variant="ghost"
          className={`skills-tab${tab === "builtin" ? " is-active" : ""}`}
          aria-selected={tab === "builtin"}
          aria-controls="settings-skills-list"
          tabIndex={tab === "builtin" ? 0 : -1}
          data-skills-tab="builtin"
          label={`内置技能库 (${trimmedQuery ? filtered.builtinLibrary.length : unfiltered.builtinLibrary.length})`}
          onClick={() => setTab("builtin")}
        />
      </div>
      <div className="skills-search">
        <TextInput
          id="skills-search"
          type="search"
          label="搜索技能"
          isLabelHidden
          width="100%"
          startIcon={<Icon name="search" />}
          placeholder="搜索技能名、快捷命令或描述"
          value={query}
          hasSpellCheck={false}
          onChange={setQuery}
        />
        {trimmedQuery && (
          <ActionButton size="xs" variant="ghost" label="清空" onClick={() => setQuery("")} />
        )}
      </div>
    </div>

    {tab === "builtin" && (
      <p className="skills-library-note" role="note">
        内置技能默认按需加载，不占用每轮系统提示词 Token；开启「常驻」后才会固定注入系统提示词和默认 / 菜单。
      </p>
    )}

    {loading && !skills.length && <p className="settings-status" role="status">正在读取技能…</p>}
    {!loading && !meta && <div className="settings-inline-actions">
      <p className="settings-status" role="alert">暂时无法读取技能清单。</p>
      <ActionButton variant="secondary" size="sm" label="重新加载技能" onClick={() => setRefresh(count => count + 1)} />
    </div>}
    {!!actionError && <p className="settings-status" role="alert">{actionError}</p>}

    <ul className="skills-list" id="settings-skills-list" role="tabpanel" aria-label={tab === "active" ? "常驻与个人技能" : "内置技能库"}>
      {visibleSkills.map(skill => {
        const key = skillKey(skill);
        return <SkillRow
          key={key}
          skill={skill}
          expanded={previewKey === key}
          detail={details[key]}
          busy={mutatingKey === key}
          onTogglePreview={togglePreview}
          onRetryDetail={target => { void fetchDetail(target, true); }}
          onUpdateState={(target, patch) => { void updateSkillState(target, patch); }}
          onRequestUninstall={requestUninstall}
        />;
      })}

      {meta && !loading && !visibleSkills.length && <li className="panel-empty skills-empty">
        {tab === "active" ? (
          trimmedQuery ? <>
            <span>未在「常驻与个人」中找到匹配「{trimmedQuery}」的技能。</span>
            <div className="settings-inline-actions">
              {filtered.builtinLibrary.length > 0 && (
                <ActionButton
                  size="xs"
                  variant="secondary"
                  label={`查看内置技能库匹配项 (${filtered.builtinLibrary.length})`}
                  onClick={() => setTab("builtin")}
                />
              )}
              <ActionButton size="xs" variant="ghost" label="清空搜索" onClick={() => setQuery("")} />
            </div>
          </> : <>
            <span>{emptySkillsHint(meta.projectRoot)}也可以从 git 仓库或本机目录安装。</span>
            {unfiltered.builtinLibrary.length > 0 && (
              <ActionButton
                size="xs"
                variant="secondary"
                label={`浏览内置技能库 (${unfiltered.builtinLibrary.length})`}
                onClick={() => setTab("builtin")}
              />
            )}
          </>
        ) : (
          trimmedQuery ? <>
            <span>内置技能库中没有匹配「{trimmedQuery}」的技能。</span>
            <ActionButton size="xs" variant="ghost" label="清空搜索" onClick={() => setQuery("")} />
          </> : <span>当前没有可用的内置技能。</span>
        )}
      </li>}
    </ul>

    {!!meta?.invalid?.length && <p className="settings-status">有 {meta.invalid.length} 个目录缺少 SKILL.md 或名称不合法，已跳过。</p>}
    {meta?.projectRoot && <p className="settings-status">项目级目录 {meta.projectRoot}</p>}
    {meta?.userRoot && <p className="settings-status">用户级目录 {meta.userRoot}</p>}
  </section>;
}

export function skillLocalPathExample(platform?: string): string {
  const nav = globalThis.navigator as (Navigator & { userAgentData?: { platform?: string } }) | undefined;
  const target = platform ?? nav?.userAgentData?.platform ?? nav?.platform ?? nav?.userAgent ?? '';
  return /windows|\bwin(?:32|64)\b/i.test(target) ? 'D:\\skills\\review' : '/path/to/skills/review';
}

/** 预览生成的令牌只用于当时的来源；编辑地址后须重新预览。 */
function SkillsInstall({ onDone }: { onDone: () => void }) {
  const sessionId = useStore(state => state.sessionId);
  const meta = useStore(state => state.skillsMeta);
  const [source, setSource] = useState("");
  const [token, setToken] = useState("");
  const [candidates, setCandidates] = useState<S.SkillsControllerCandidatePayload[]>([]);
  const [picked, setPicked] = useState(() => new Set<string>());
  const [target, setTarget] = useState("project");
  const [busy, setBusy] = useState("");
  const [hint, setHint] = useState("填写 git 地址或本机目录，先查看内容。");
  const [hasError, setHasError] = useState(false);
  const [conflicts, setConflicts] = useState<string[]>([]);
  const candidateList = useRef<HTMLDivElement>(null);
  useEffect(() => { candidateList.current?.firstElementChild?.scrollIntoView({ block: "nearest" }); }, [candidates]);

  function resetPreview() {
    setToken("");
    setCandidates([]);
    setPicked(new Set());
    setConflicts([]);
  }
  function changeSource(value: string) {
    setSource(value);
    resetPreview();
    setHasError(false);
    setHint("选择来源后，先查看内容。");
  }
  async function preview() {
    if (busy) return;
    resetPreview();
    const parsed = parseInstallSource(source);
    const problem = parsed?.type === "git" ? gitUrlProblem(parsed.value) : "";
    if (!parsed || problem) {
      setHasError(true);
      setHint(problem || `请输入 http(s):// 开头的 git 地址，或本机技能目录的绝对路径（如 ${skillLocalPathExample()}）。`);
      return;
    }
    setBusy("preview");
    setHasError(false);
    setHint(parsed.type === "git" ? "正在下载并识别技能，最长约两分钟…" : "正在读取目录…");
    try {
      const data = await api.skillsPreview({ source: parsed.value, sessionId: sessionId || undefined });
      const list = Array.isArray(data?.candidates) ? data.candidates : [];
      if (list.some(item => item.valid) && !data?.token) throw new Error("预览凭证缺失，请重试。");
      setToken(data?.token || "");
      setCandidates(list);
      setPicked(new Set(list.filter(item => item.valid).map(item => item.name)));
      setHint(list.length ? `找到 ${list.length} 个技能，勾选后安装。` : (data?.message || "来源里没有找到可安装的技能。"));
    } catch (error) {
      setHasError(true);
      setHint("查看内容失败。" + errorInfo(error).message);
    } finally {
      setBusy("");
    }
  }

  async function install(names: string[], overwrite = false) {
    if (!token || !names.length || busy) return;
    setBusy(overwrite ? "overwrite" : "install");
    setHasError(false);
    setHint(overwrite ? "正在覆盖安装…" : "正在安装…");
    try {
      const data = await api.skillsInstall({ token, skills: names, target, sessionId: sessionId || undefined, ...(overwrite ? { overwrite: true } : {}) });
      const { installed, conflicts: conflicted, errors: failed } = summarizeInstallResults(data?.results || []);
      setConflicts(conflicted);
      const parts = [];
      if (installed.length) {
        parts.push(`已安装 ${installed.join("、")}`);
        setPicked(current => new Set([...current].filter(name => !installed.includes(name))));
        onDone();
      }
      if (conflicted.length) parts.push(`发现同名技能 ${conflicted.join("、")}`);
      if (failed.length) parts.push(`安装失败 ${failed.map(item => `${item.name}（${item.reason}）`).join("、")}`);
      setHasError(Boolean(failed.length));
      setHint(parts.length ? parts.join("。") + "。" : "没有执行任何安装。");
    } catch (error) {
      setHasError(true);
      setHint("安装失败。" + errorInfo(error).message);
    } finally {
      setBusy("");
    }
  }

  return <div className="skills-install settings-form" id="skills-install">
    <div className="settings-source-row">
      <TextInput id="skills-install-source" label="来源（技能链接、仓库或本机目录）" size="lg" width="100%" value={source}
        placeholder={`https://github.com/… 或 ${skillLocalPathExample()}`} isDisabled={Boolean(busy)} hasSpellCheck={false}
        onChange={changeSource} onEnter={() => void preview()} />
      <ActionButton variant="secondary" label="浏览…" disabled={Boolean(busy)} onClick={() => useStore.getState().setUi({
        picker: { title: "选择技能目录", onPick: changeSource }
      })} />
      <ActionButton id="skills-install-preview" variant="secondary" label="查看内容" loading={busy === "preview"} loadingLabel="读取中" disabled={Boolean(busy)} onClick={preview} />
    </div>
    {!!candidates.length && <div ref={candidateList} className="skills-install-candidates" id="skills-install-candidates">
      {candidates.map(item => <CheckboxInput key={item.name} label={item.command ? `${item.name} · /${item.command}` : item.name}
        description={item.valid ? item.description || undefined : `无效（${item.reason || "校验未通过"}）`}
        isDisabled={!item.valid || Boolean(busy)} value={picked.has(item.name)}
        onChange={checked => setPicked(current => {
          const next = new Set(current);
          if (checked) next.add(item.name);
          else next.delete(item.name);
          return next;
        })} />)}
    </div>}
    <fieldset className="skills-install-target" id="skills-install-target" disabled={Boolean(busy)}>
      <legend>安装位置</legend>
      {[["project", "装到项目", meta?.projectRoot], ["user", "装到用户目录", meta?.userRoot]].map(([value, label, root]) => (
        <label key={value} title={root || ""}>
          <input type="radio" name="skills-target" checked={target === value} onChange={() => { setTarget(value); setConflicts([]); }} />
          {label}
        </label>
      ))}
    </fieldset>
    <div className="skills-install-actions">
      <ActionButton id="skills-install-confirm" variant="primary" label={`安装选中的 ${picked.size} 个`}
        disabled={!token || !picked.size || Boolean(busy)} onClick={() => install([...picked])} />
      {!!conflicts.length && <ActionButton id="skills-install-overwrite" variant="danger" className="settings-danger" label="覆盖安装冲突项"
        disabled={Boolean(busy)} onClick={() => useStore.getState().askConfirm({
          title: "覆盖安装冲突技能", message: `覆盖会替换目标目录里的 ${conflicts.join("、")}。`, confirmText: "覆盖安装", danger: true,
          onConfirm: () => install(conflicts, true)
        })} />}
    </div>
    <p id="skills-install-hint" className="settings-status" role={hasError ? "alert" : "status"}>{hint}</p>
  </div>;
}
