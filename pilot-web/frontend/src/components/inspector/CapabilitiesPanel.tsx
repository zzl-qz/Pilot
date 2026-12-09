import { useEffect, useMemo } from 'react';
import type * as S from '../../types/server.js';
import { useStore } from '../../store.js';
import { MCP_TRUST_LABELS, mcpSourceLabel } from '../../lib/mcp.js';
import { pluginStatusDetail, pluginStatusLabel, pluginStatusTone, pluginSummary } from '../../lib/plugin-status.js';
import { toolLabel } from '../../lib/tool-meta.js';
import { agentSourceLabel } from '../settings/agent-profiles-state.js';
import { localCapabilitySummary } from '../../lib/local-capability-summary.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { PanelHeader } from '../ui/PanelHeader.js';
import { StatusPill, type StatusPillTone } from '../ui/StatusPill.js';
import './inspector.css';

/* ---------- 能力清单 ---------- */

const NO_TASKS: never[] = [];

const PERMISSION_LABELS: Record<string, string> = {
  AUTO: '完全放行',
  AUTO_EDIT: '自动改文件',
  ASK: '每次确认',
  READ_ONLY: '只读'
};

function mapPluginTone(tone: string): StatusPillTone {
  if (tone === 'ok') return 'ok';
  if (tone === 'warn') return 'warn';
  if (tone === 'error' || tone === 'danger') return 'danger';
  return 'neutral';
}

/** 插件清单里按类型与名字找一项；技能名与目录名一致，MCP 用服务器名。 */
function pluginFor(plugins: readonly S.PluginCompatServiceItem[] | undefined, kind: string, name: string) {
  return (plugins || []).find((item) => item.kind === kind && item.name === name);
}

export function CapabilitiesPanel() {
  const sessionId = useStore((state) => state.sessionId);
  const data = useStore((state) => state.capabilities);
  const state = useStore((state) => state.capabilitiesState);
  const skills = useStore((state) => state.skills || NO_TASKS);
  const agentProfiles = useStore((state) => state.agentProfiles);

  useEffect(() => {
    if (sessionId) useStore.getState().loadAgentProfiles();
  }, [sessionId]);

  useEffect(() => {
    if (sessionId) useStore.getState().loadCapabilities();
  }, [sessionId]);

  // 可用的排前面：不可用的一多，最该看到的东西会被挤到列表底部
  const tools = useMemo(() => (Array.isArray(data?.tools) ? [...data.tools] : [])
    .sort((a, b) => Number(b.available) - Number(a.available) || String(a.name).localeCompare(String(b.name))), [data]);
  const servers = Array.isArray(data?.mcpServers) ? data.mcpServers : [];
  const localSummary = useMemo(() => localCapabilitySummary(Array.isArray(data?.localCapabilities) ? data.localCapabilities : []), [data?.localCapabilities]);
  const localCapabilities = localSummary.items;
  const plugins = Array.isArray(data?.plugins) ? data.plugins : [];
  const hooks = plugins.filter((item) => item.kind === 'hook');
  const available = tools.filter((tool) => tool.available).length;

  if (!sessionId) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="尚无会话能力清单" description="开始一个任务后，这里会列出当前可用的工具、技能与 MCP 服务器。" />
      </div>
    );
  }

  return (
    <div id="panel-capabilities" className="panel">
      <PanelHeader
        compact
        headingAs="div"
        title={<span className="commands-state">{state === 'loading' ? '读取中…' : `${available} / ${tools.length} 个工具可用`}</span>}
        actions={
          <ActionButton
            size="sm"
            variant="ghost"
            label="刷新"
            onClick={() => {
              void useStore.getState().loadCapabilities();
              void useStore.getState().loadAgentProfiles();
            }}
          />
        }
      />
      <div className="cap-scroll">
        <section className="cap-section">
          <h3>接入总览</h3>
          <p className="cap-desc" data-plugin-summary={data?.pluginCounts?.broken ? 'broken' : 'ok'}>
            {pluginSummary(data?.pluginCounts)}
          </p>
          {(data?.pluginCounts?.broken ?? 0) > 0 && (
            <p className="cap-desc">
              <ActionButton
                size="xs"
                variant="ghost"
                label="发现异常项，可在设置 → 诊断查看详情"
                onClick={() => useStore.getState().setUi({ settingsOpen: true, settingsSection: 'diagnostics' })}
              >
                发现异常项，可在设置 → 诊断查看详情
              </ActionButton>
            </p>
          )}
        </section>
        <section className="cap-section">
          <h3>运行环境</h3>
          <dl className="cap-kv">
            <div><dt>模型</dt><dd>{data?.model || '—'}</dd></div>
            <div><dt>权限</dt><dd>{PERMISSION_LABELS[data?.permissionMode || ''] || data?.permissionMode || '—'}</dd></div>
            <div><dt>工作区</dt><dd className="cap-path" title={data?.workspace || ''}>{data?.workspace || '—'}</dd></div>
          </dl>
        </section>
        <section className="cap-section">
          <h3>工具<span className="cap-count">{tools.length}</span></h3>
          {tools.length ? (
            <ul className="cap-list">
              {tools.map((tool) => (
                <li key={tool.name} className={`cap-item${tool.available ? '' : ' is-off'}`}>
                  <div className="cap-item-head">
                    <code className="cap-name" title={tool.name}>{toolLabel(tool.name)}</code>
                    <StatusPill size="sm" tone={tool.readOnly ? 'neutral' : 'info'} className={`cap-tag${tool.readOnly ? ' is-readonly' : ''}`}>
                      {tool.readOnly ? '只读' : '可写'}
                    </StatusPill>
                    {!tool.available && <StatusPill size="sm" tone="danger" className="cap-tag is-off">不可用</StatusPill>}
                  </div>
                  {tool.description && <p className="cap-desc" title={tool.description}>{tool.description}</p>}
                  {!tool.available && tool.reason && <p className="cap-reason">{tool.reason}</p>}
                </li>
              ))}
            </ul>
          ) : <EmptyState borderless title="没有注册任何工具" />}
        </section>
        <section className="cap-section">
          <h3>本机资源<span className="cap-count">{localSummary.available} / {localCapabilities.length}</span></h3>
          <p className="cap-desc">只检查已存在的程序，不会启动、下载或安装。需要补充环境时，先确认任务是否有可用替代方案。</p>
          {localCapabilities.length ? (
            <ul className="cap-list">
              {localCapabilities.map((item) => (
                <li key={item.id} className={`cap-item${item.available ? '' : ' is-off'}`}>
                  <div className="cap-item-head">
                    <span className="cap-name">{item.name}</span>
                    <StatusPill size="sm" tone={item.available ? 'ok' : 'neutral'} className={`cap-tag${item.available ? ' is-on' : ' is-off'}`}>
                      {item.available ? '已发现' : '未发现'}
                    </StatusPill>
                  </div>
                  <p className="cap-desc">{item.purpose}</p>
                  {item.available ? (
                    <p className="cap-desc cap-mono" title={item.executable}>{item.executable}</p>
                  ) : (
                    <p className="cap-reason">{item.preparationAdvice}</p>
                  )}
                </li>
              ))}
            </ul>
          ) : <EmptyState borderless title="本机资源清单尚未加载" />}
        </section>
        <section className="cap-section">
          <h3>MCP 服务器<span className="cap-count">{servers.length}</span></h3>
          {servers.length ? (
            <ul className="cap-list">
              {servers.map((server) => (
                <li key={server.name} className="cap-item">
                  <div className="cap-item-head">
                    <code className="cap-name">{server.name}</code>
                    <StatusPill size="sm" tone="neutral" className="cap-tag">{mcpSourceLabel(server.source)}</StatusPill>
                    <StatusPill size="sm" tone={server.running ? 'ok' : server.usable ? 'neutral' : 'danger'} dot={server.running} className={`cap-tag${server.running ? ' is-on' : ''}`}>
                      {server.running ? '运行中' : (server.usable ? '未启动' : '不可用')}
                    </StatusPill>
                    {server.running && <StatusPill size="sm" mono tone="neutral" className="cap-tag is-readonly">{server.tools?.length || 0} 个工具</StatusPill>}
                    {server.usable && server.trustState !== 'UNTRUSTED' && (
                      <StatusPill size="sm" tone={server.trustState === 'STALE' ? 'warn' : 'ok'} className={`cap-tag${server.trustState === 'STALE' ? ' is-stale' : ' is-readonly'}`}>
                        {MCP_TRUST_LABELS[server.trustState] || server.trustState}
                      </StatusPill>
                    )}
                  </div>
                  {server.command && <p className="cap-desc cap-mono">{server.command}</p>}
                  {server.unsupported && <p className="cap-reason">{server.unsupported}</p>}
                  {server.failure && <p className="cap-reason">上次启动失败：{server.failure}</p>}
                </li>
              ))}
            </ul>
          ) : (
            <EmptyState borderless title="没有配置 MCP 服务器" description="在设置 → MCP 里可以添加，或在项目根放一个 .mcp.json。" />
          )}
        </section>
        <section className="cap-section">
          <h3>技能<span className="cap-count">{skills.length}</span></h3>
          {skills.length ? (
            <ul className="cap-list">
              {skills.map((skill) => {
                const plugin = pluginFor(plugins, 'skill', skill.name);
                return (
                  <li key={skill.name} className="cap-item">
                    <div className="cap-item-head">
                      <code className="cap-name">/{skill.command || skill.name}</code>
                      {skill.source && <StatusPill size="sm" tone="neutral" className="cap-tag">{skill.source === 'project' ? '项目级' : skill.source === 'builtin' ? '内置' : '用户级'}</StatusPill>}
                      {plugin && (
                        <StatusPill size="sm" tone={mapPluginTone(pluginStatusTone(plugin.status))} className="cap-tag">
                          {pluginStatusLabel(plugin.status)}
                        </StatusPill>
                      )}
                    </div>
                    {skill.description && <p className="cap-desc" title={skill.description}>{skill.description}</p>}
                    {plugin?.status !== 'ok' && (
                      <p className="cap-reason">{pluginStatusDetail(plugin)}</p>
                    )}
                    {!!plugin?.contracts?.length && (
                      <p className="cap-desc cap-mono">契约：{plugin.contracts.join('、')}</p>
                    )}
                  </li>
                );
              })}
            </ul>
          ) : <EmptyState borderless title="还没有安装技能" description="在设置 → 技能里可以从 git 仓库安装。" />}
        </section>
        <section className="cap-section">
          <h3>子代理角色<span className="cap-count">{agentProfiles.length}</span></h3>
          {agentProfiles.length ? (
            <ul className="cap-list">
              {agentProfiles.map((profile) => (
                <li key={profile.name} className="cap-item">
                  <div className="cap-item-head">
                    <code className="cap-name">{profile.name}</code>
                    <StatusPill size="sm" tone="neutral" className="cap-tag">{agentSourceLabel(profile.source)}</StatusPill>
                    <StatusPill size="sm" tone={profile.writable ? 'info' : 'neutral'} className={`cap-tag${profile.writable ? '' : ' is-readonly'}`}>
                      {profile.writable ? '可写' : '只读'}
                    </StatusPill>
                  </div>
                  <p className="cap-desc">{profile.description}</p>
                  {!!profile.tools.length && <p className="cap-desc cap-mono">工具：{profile.tools.join('、')}</p>}
                  {!!profile.files.length && <p className="cap-desc cap-mono">文件白名单：{profile.files.join('、')}</p>}
                  {!!profile.denyFiles.length && <p className="cap-desc cap-mono">文件黑名单：{profile.denyFiles.join('、')}</p>}
                  {!!profile.commands.length && <p className="cap-desc cap-mono">命令白名单：{profile.commands.join('、')}</p>}
                  {!!profile.denyCommands.length && <p className="cap-desc cap-mono">命令黑名单：{profile.denyCommands.join('、')}</p>}
                </li>
              ))}
            </ul>
          ) : <EmptyState borderless title="没有可用子代理角色" />}
        </section>
        <section className="cap-section">
          <h3>钩子<span className="cap-count">{hooks.length}</span></h3>
          <p className="cap-desc">来自工作区与用户级 settings.json，编辑后自动重新读取。钩子失效时不会报错，只会什么都不做。</p>
          {hooks.length ? (
            <ul className="cap-list">
              {hooks.map((hook) => (
                <li key={`hook:${hook.name}`} className="cap-item" data-tone={pluginStatusTone(hook.status)}>
                  <div className="cap-item-head">
                    <code className="cap-name">{hook.name}</code>
                    <StatusPill size="sm" tone={mapPluginTone(pluginStatusTone(hook.status))} className="cap-tag">
                      {pluginStatusLabel(hook.status)}
                    </StatusPill>
                  </div>
                  <p className="cap-desc">{pluginStatusDetail(hook)}</p>
                  {!!hook.details.length && <p className="cap-reason">{hook.details.join('；')}</p>}
                  {!!hook.contracts?.length && <p className="cap-desc cap-mono">契约：{hook.contracts.join('、')}</p>}
                </li>
              ))}
            </ul>
          ) : <EmptyState borderless title="没有配置钩子" description="需要「编辑后自动格式化」一类确定性动作时再加。" />}
        </section>
        {state === 'error' && <p className="panel-empty">读取能力清单失败，右上角「刷新」再试一次。</p>}
      </div>
    </div>
  );
}
