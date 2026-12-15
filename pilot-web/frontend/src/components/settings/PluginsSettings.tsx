import "./PluginsSettings.css";
import { useCallback, useEffect, useRef, useState } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { CheckboxInput } from "@astryxdesign/core/CheckboxInput";
import { apiJson } from "../../api.js";
import { errorInfo } from "../../lib/errors.js";
import { useStore } from "../../store.js";
import { Icon } from "../Icon.jsx";
import { ActionButton } from "../ui/ActionButton.js";
import { EmptyState } from "../ui/EmptyState.js";
import { IconActionButton } from "../ui/IconActionButton.js";
import { PanelHeader } from "../ui/PanelHeader.js";
import { StatusPill } from "../ui/StatusPill.js";

interface PluginComponentsPayload {
  skills: number;
  agents: number;
  rules: number;
  mcp: number;
  hooks: number;
  tools: number;
}

interface PluginManifestPayload {
  name: string;
  version: string;
  description: string;
  author: string;
  sourcePath: string;
}

interface PluginBundlePayload {
  id: string;
  scope: string;
  enabled: boolean;
  rootDir: string;
  installedAt: string;
  manifest: PluginManifestPayload;
  components: PluginComponentsPayload;
}

interface PluginsResponsePayload {
  plugins: PluginBundlePayload[];
  workspaceRoot: string;
  userRoot: string;
}

interface ComponentBadge {
  key: string;
  label: string;
  count: number;
}

interface PluginBundleRowProps {
  bundle: PluginBundlePayload;
  busy: boolean;
  onToggleEnabled: (bundle: PluginBundlePayload) => void;
  onRequestUninstall: (bundle: PluginBundlePayload) => void;
}

function buildSessionQuery(sessionId: string | null | undefined, extra?: Record<string, string | undefined>): string {
  const params = new URLSearchParams();
  if (sessionId?.trim()) params.set("sessionId", sessionId.trim());
  if (extra) {
    for (const [key, value] of Object.entries(extra)) {
      if (value?.trim()) params.set(key, value.trim());
    }
  }
  const encoded = params.toString();
  return encoded ? `?${encoded}` : "";
}

export function pluginLocalPathExample(platform?: string): string {
  const nav = globalThis.navigator as (Navigator & { userAgentData?: { platform?: string } }) | undefined;
  const target = platform ?? nav?.userAgentData?.platform ?? nav?.platform ?? nav?.userAgent ?? "";
  return /windows|\bwin(?:32|64)\b/i.test(target) ? "D:\\plugins\\dev-pack" : "/path/to/plugins/dev-pack";
}

export function formatComponentBadges(components?: Partial<PluginComponentsPayload> | null): ComponentBadge[] {
  const safe = components ?? {};
  const badges: ComponentBadge[] = [
    { key: "skills", label: "Skills", count: Number(safe.skills || 0) },
    { key: "agents", label: "Agents", count: Number(safe.agents || 0) },
    { key: "rules", label: "Rules", count: Number(safe.rules || 0) },
    { key: "mcp", label: "MCP", count: Number(safe.mcp || 0) },
    { key: "hooks", label: "Hooks", count: Number(safe.hooks || 0) }
  ];
  const toolCount = Number(safe.tools || 0);
  if (toolCount > 0) badges.push({ key: "tools", label: "Tools", count: toolCount });
  return badges;
}

function scopeLabel(scope: string): string {
  return scope === "workspace" ? "工作区" : "用户级";
}

export function PluginBundleRow({ bundle, busy, onToggleEnabled, onRequestUninstall }: PluginBundleRowProps) {
  const badges = formatComponentBadges(bundle.components);
  const title = bundle.manifest?.name || bundle.id;
  const version = bundle.manifest?.version || "0.1.0";

  return (
    <li className={`plugin-card${bundle.enabled ? "" : " plugin-card--disabled"}`} data-plugin-id={bundle.id}>
      <div className="plugin-card__head">
        <div className="plugin-card__identity">
          <span className="plugin-card__name">{title}</span>
          <code className="plugin-card__id">{bundle.id}</code>
          <span className="plugin-card__version">v{version}</span>
          <StatusPill tone={bundle.scope === "workspace" ? "info" : "neutral"} size="sm">{scopeLabel(bundle.scope)}</StatusPill>
          <StatusPill tone={bundle.enabled ? "ok" : "neutral"} size="sm" dot>{bundle.enabled ? "已启用" : "已禁用"}</StatusPill>
        </div>
        <div className="plugin-card__actions">
          <ActionButton size="xs" variant={bundle.enabled ? "ghost" : "secondary"} label={bundle.enabled ? "禁用" : "启用"}
            disabled={busy} onClick={() => onToggleEnabled(bundle)} />
          <ActionButton size="xs" variant="danger" label="卸载" disabled={busy} onClick={() => onRequestUninstall(bundle)} />
        </div>
      </div>

      {bundle.manifest?.description && <p className="plugin-card__desc">{bundle.manifest.description}</p>}

      <div className="plugin-card__badges" aria-label="插件包含的组件">
        {badges.map(badge => (
          <StatusPill key={badge.key} tone={badge.count > 0 ? "info" : "neutral"} size="sm" mono
            className={badge.count > 0 ? "" : "plugin-card__badge--empty"} data-component={badge.key}>
            {badge.label} · {badge.count}
          </StatusPill>
        ))}
      </div>

      <div className="plugin-card__meta">
        {bundle.manifest?.author && <span>作者：{bundle.manifest.author}</span>}
        {bundle.rootDir && <span className="plugin-card__path">目录：{bundle.rootDir}</span>}
      </div>
    </li>
  );
}

export function PluginsSettings() {
  const sessionId = useStore(state => state.sessionId);
  const [bundles, setBundles] = useState<PluginBundlePayload[]>([]);
  const [workspaceRoot, setWorkspaceRoot] = useState("");
  const [userRoot, setUserRoot] = useState("");
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState("");
  const [installing, setInstalling] = useState(false);
  const [sourcePath, setSourcePath] = useState("");
  const [scope, setScope] = useState<"workspace" | "user">("workspace");
  const [overwrite, setOverwrite] = useState(false);
  const [busyId, setBusyId] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [banner, setBanner] = useState<{ text: string; tone: "ok" | "error" | "info" } | null>(null);
  const seqRef = useRef(0);

  const loadBundles = useCallback(async () => {
    const seq = ++seqRef.current;
    setLoading(true);
    setLoadError("");
    try {
      const data = await apiJson<PluginsResponsePayload>(`/api/plugins${buildSessionQuery(sessionId)}`);
      if (seq !== seqRef.current) return;
      setBundles(Array.isArray(data?.plugins) ? data.plugins : []);
      setWorkspaceRoot(data?.workspaceRoot || "");
      setUserRoot(data?.userRoot || "");
    } catch (error) {
      if (seq !== seqRef.current) return;
      setLoadError(errorInfo(error).message || "无法读取插件包列表。");
    } finally {
      if (seq === seqRef.current) setLoading(false);
    }
  }, [sessionId]);

  useEffect(() => {
    void loadBundles();
    return () => { seqRef.current += 1; };
  }, [loadBundles]);

  async function handleInstall() {
    const trimmed = sourcePath.trim();
    if (!trimmed) {
      setBanner({ text: `请输入本地插件包目录的绝对路径（如 ${pluginLocalPathExample()}）。`, tone: "error" });
      return;
    }
    if (submitting) return;
    setSubmitting(true);
    setBanner({ text: "正在校验并安装插件包…", tone: "info" });
    try {
      const installed = await apiJson<PluginBundlePayload>("/api/plugins/install", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ sourcePath: trimmed, scope, overwrite, sessionId: sessionId || undefined })
      });
      setSourcePath("");
      setOverwrite(false);
      setInstalling(false);
      const label = installed?.manifest?.name || installed?.id || trimmed;
      setBanner({ text: `已安装插件包「${label}」。`, tone: "ok" });
      useStore.getState().showNotice(`已安装插件包「${label}」。`);
      await loadBundles();
    } catch (error) {
      setBanner({ text: errorInfo(error).message || "安装插件包失败。", tone: "error" });
    } finally {
      setSubmitting(false);
    }
  }

  async function toggleBundle(bundle: PluginBundlePayload) {
    if (busyId) return;
    setBusyId(bundle.id);
    const action = bundle.enabled ? "disable" : "enable";
    try {
      await apiJson<PluginBundlePayload>(
        `/api/plugins/${encodeURIComponent(bundle.id)}/${action}${buildSessionQuery(sessionId)}`,
        { method: "POST" }
      );
      const label = bundle.manifest?.name || bundle.id;
      const msg = `${bundle.enabled ? "已禁用" : "已启用"}插件包「${label}」。`;
      setBanner({ text: msg, tone: "ok" });
      useStore.getState().showNotice(msg);
      await loadBundles();
    } catch (error) {
      setBanner({ text: `更新插件「${bundle.id}」状态失败：${errorInfo(error).message}`, tone: "error" });
    } finally {
      setBusyId("");
    }
  }

  async function uninstallConfirmed(bundle: PluginBundlePayload) {
    if (busyId) return;
    setBusyId(bundle.id);
    try {
      const query = buildSessionQuery(sessionId, { scope: bundle.scope });
      await apiJson(`/api/plugins/${encodeURIComponent(bundle.id)}${query}`, { method: "DELETE" });
      const msg = `已卸载插件包「${bundle.manifest?.name || bundle.id}」。`;
      setBanner({ text: msg, tone: "ok" });
      useStore.getState().showNotice(msg);
      await loadBundles();
    } catch (error) {
      setBanner({ text: `卸载插件「${bundle.id}」失败：${errorInfo(error).message}`, tone: "error" });
    } finally {
      setBusyId("");
    }
  }

  function requestUninstall(bundle: PluginBundlePayload) {
    const label = bundle.manifest?.name || bundle.id;
    useStore.getState().askConfirm({
      title: `卸载插件包「${label}」`,
      message: `卸载会删除${scopeLabel(bundle.scope)}目录里的插件包文件（${bundle.rootDir}），并停止向 Skills、Agents、Rules、MCP 与 Hooks 暴露其组件。确定卸载吗？`,
      confirmText: "卸载",
      danger: true,
      onConfirm: () => { void uninstallConfirmed(bundle); }
    });
  }

  const activeCount = bundles.filter(item => item.enabled).length;
  let bannerClass = "plugins-panel__banner";
  if (banner?.tone === "error") bannerClass += " plugins-panel__banner--error";
  else if (banner?.tone === "ok") bannerClass += " plugins-panel__banner--ok";

  return (
    <section className="settings-group plugins-panel" aria-label="插件包管理">
      <PanelHeader
        className="plugins-panel__header"
        title="插件包（五件套）"
        subtitle="将 Skills、Agents、Rules、MCP 与 Hooks 打包为可安装目录单元，按需启停与卸载。"
        count={`${activeCount}/${bundles.length}`}
        compact
        actions={
          <div className="plugins-panel__header-actions">
            <IconActionButton label="刷新插件包列表" size="sm" variant="ghost"
              disabled={loading || Boolean(busyId)} icon={<Icon name="refresh" />} onClick={() => { void loadBundles(); }} />
            <ActionButton id="plugins-install-toggle" variant="primary" size="sm"
              label={installing ? "收起安装" : "安装本地插件包…"} aria-expanded={installing}
              aria-controls={installing ? "plugins-install-form" : undefined} onClick={() => setInstalling(open => !open)} />
          </div>
        }
      />

      {installing && (
        <div className="plugins-install-card" id="plugins-install-form">
          <h4 className="plugins-install-card__title">从本地目录安装插件包</h4>
          <div className="plugins-install-card__source-row">
            <div className="plugins-install-card__input">
              <TextInput id="plugins-install-path" label="本地插件包目录（包含 plugin.json）" width="100%"
                placeholder={pluginLocalPathExample()} value={sourcePath} isDisabled={submitting} hasSpellCheck={false}
                onChange={setSourcePath} onEnter={() => { void handleInstall(); }} />
            </div>
            <ActionButton variant="secondary" size="sm" label="浏览…" disabled={submitting}
              onClick={() => useStore.getState().setUi({ picker: { title: "选择插件包目录", onPick: setSourcePath } })} />
          </div>

          <div className="plugins-install-card__options">
            <fieldset className="plugins-install-card__scope" disabled={submitting}>
              <legend>安装位置</legend>
              <label className="plugins-install-card__radio" title={workspaceRoot}>
                <input type="radio" name="plugins-scope" checked={scope === "workspace"} onChange={() => setScope("workspace")} />
                <span>工作区（.pilot/plugins）</span>
              </label>
              <label className="plugins-install-card__radio" title={userRoot}>
                <input type="radio" name="plugins-scope" checked={scope === "user"} onChange={() => setScope("user")} />
                <span>用户级（~/.pilot/plugins）</span>
              </label>
            </fieldset>
            <CheckboxInput label="同名时覆盖安装" value={overwrite} isDisabled={submitting} onChange={setOverwrite} />
          </div>

          <div className="plugins-install-card__actions">
            <ActionButton id="plugins-install-submit" variant="primary" size="sm"
              label="安装插件包" loading={submitting} loadingLabel="安装中" disabled={!sourcePath.trim()}
              onClick={() => { void handleInstall(); }} />
            <ActionButton variant="ghost" size="sm" label="取消" disabled={submitting} onClick={() => setInstalling(false)} />
          </div>
        </div>
      )}

      {banner && <p className={bannerClass} role={banner.tone === "error" ? "alert" : "status"}>{banner.text}</p>}
      {loading && !bundles.length && <p className="plugins-panel__banner" role="status">正在读取已安装的插件包…</p>}
      {!loading && loadError && (
        <div className="settings-inline-actions">
          <p className="plugins-panel__banner plugins-panel__banner--error" role="alert">{loadError}</p>
          <ActionButton variant="secondary" size="sm" label="重试" onClick={() => { void loadBundles(); }} />
        </div>
      )}

      {!loading && !loadError && bundles.length === 0 && (
        <EmptyState id="plugins-empty-state" title="尚未安装插件包"
          description="准备包含 plugin.json 与 skills/、agents/、rules/、mcp.json、hooks.json 的本地目录，点击下方按钮一键安装。"
          action={<ActionButton size="sm" variant="secondary" label="安装本地插件包…" onClick={() => setInstalling(true)} />} />
      )}

      {bundles.length > 0 && (
        <ul className="plugins-list" id="settings-plugins-list" aria-label="已安装插件包列表">
          {bundles.map(bundle => (
            <PluginBundleRow key={`${bundle.scope}:${bundle.id}`} bundle={bundle} busy={busyId === bundle.id}
              onToggleEnabled={target => { void toggleBundle(target); }} onRequestUninstall={requestUninstall} />
          ))}
        </ul>
      )}

      {(workspaceRoot || userRoot) && (
        <div className="plugins-roots">
          {workspaceRoot && <p className="plugins-roots__line"><span>工作区插件目录</span><code className="plugins-roots__code">{workspaceRoot}</code></p>}
          {userRoot && <p className="plugins-roots__line"><span>用户级插件目录</span><code className="plugins-roots__code">{userRoot}</code></p>}
        </div>
      )}
    </section>
  );
}
