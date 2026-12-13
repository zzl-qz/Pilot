import type * as S from "../../types/server.js";
import { useCallback, useEffect, useRef, useState } from "react";
import { errorInfo } from "../../lib/errors.js";
import {
  PERMISSION_MODES,
  WORKSPACE_WORKFLOW_PRESETS,
  permissionLabel,
  resolveWorkspaceWorkflowPreset,
  type WorkspaceWorkflowPreset
} from "../../lib/permission.js";
import { useStore } from "../../store.js";
import { api } from "../../api.js";
import { Icon } from "../Icon.jsx";
import { ActionButton } from "../ui/ActionButton.js";

const PLAN_APPROVAL_OPTIONS = [
  {
    enabled: false,
    label: '关闭（默认 · 智能直行）',
    hint: '明确任务直接读取并实施，按需用计划清单跟踪进度；使用 /plan 或在消息里要求「先给方案再改」时仍会先审批。'
  },
  {
    enabled: true,
    label: '开启（每次编码前审批方案）',
    hint: '每次修改代码前强制先分类并提交实施计划与验证方式，等你点击批准后才允许写入文件。'
  }
] as const;

const COMPLETION_GATE_OPTIONS = [
  {
    enabled: false,
    label: '关闭（默认 · 主流对话模式）',
    hint: '模型完成后直接交付，不撤回回复；编辑文件仍保留实时内联诊断，目标推进模式与自定义收尾规则始终生效。'
  },
  {
    enabled: true,
    label: '开启（严格收尾门禁）',
    hint: '普通对话改完代码未跑通测试/规范检查或计划未勾完时，打回继续处理。'
  }
] as const;

export function PermissionSettings() {
  const mode = useStore(state => state.permissionMode);
  const completionChecks = useStore(state => Boolean(state.completionChecks));
  const planApprovalBeforeEdit = useStore(state => Boolean(state.planApprovalBeforeEdit));
  const workspace = useStore(state => state.workspace);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const activePreset = resolveWorkspaceWorkflowPreset({ permissionMode: mode, completionChecks });

  async function applyPreset(preset: WorkspaceWorkflowPreset) {
    if (busy || activePreset === preset.id) return;
    setBusy(true);
    setNotice('');
    try {
      const store = useStore.getState();
      if (preset.permissionMode !== mode) await store.savePermissionMode(preset.permissionMode);
      if (preset.completionChecks !== completionChecks) await store.saveCompletionChecks(preset.completionChecks);
      setNotice(`已切换为「${preset.label}」组合预设`);
    } catch (failure) {
      setNotice(`保存工作模式失败：${errorInfo(failure).message || '请稍后重试'}`);
    } finally { setBusy(false); }
  }

  async function choose(next: string) {
    if (next === mode || busy) return;
    setBusy(true);
    setNotice('');
    try {
      await useStore.getState().savePermissionMode(next);
      setNotice(useStore.getState().ui.notice?.text || '');
    } finally { setBusy(false); }
  }
  return <>
    <section className="settings-group">
      <div className="settings-group-heading">
        <h3>一键工作模式组合</h3>
        <p>
          {activePreset
            ? `当前已匹配组合预设，修改即时生效；如需单独微调权限档位、规则、门禁或沙箱，可展开下方自定义选项。`
            : `当前为自定义组合（${permissionLabel(mode)}${completionChecks ? ' · 严格收尾门禁' : ''}${planApprovalBeforeEdit ? ' · 编码前计划审批' : ''}），可点选下方预设一键复位，或在下方继续微调。`}
        </p>
      </div>
      <div className="settings-choices" id="permission-workflow-presets" role="group" aria-label="一键工作模式组合" aria-busy={busy}>
        {WORKSPACE_WORKFLOW_PRESETS.map(preset => (
          <ActionButton
            key={preset.id}
            id={`settings-preset-${preset.id}`}
            variant="ghost"
            className="settings-choice"
            label={preset.label}
            aria-pressed={activePreset === preset.id}
            disabled={busy}
            onClick={() => void applyPreset(preset)}
          >
            <span className="settings-choice-copy">
              <strong>
                {preset.label}
                {preset.badge && <span className="settings-preset-badge">{preset.badge}</span>}
              </strong>
              <span>{preset.hint}</span>
            </span>
            {activePreset === preset.id && <Icon name="check" />}
          </ActionButton>
        ))}
      </div>
      <p id="settings-permission-hint" className="settings-status">请仅在可信工作区使用「全自动推进 / 完全放行」。</p>
      {notice && <p className="settings-status" role={notice.startsWith('保存') && notice.includes('失败') ? 'alert' : 'status'}>{notice}</p>}
    </section>
    <details className="settings-advanced-disclosure" open={activePreset === null || planApprovalBeforeEdit || undefined}>
      <summary>
        <span>自定义精细选项</span>
        <span className="settings-advanced-summary-hint">权限档位 · 路径与命令规则 · 编码前计划审批 · 严格收尾门禁 · OS 命令沙箱</span>
      </summary>
      <div className="settings-advanced-body">
        <section className="settings-group">
          <div className="settings-group-heading">
            <h3>权限模式</h3>
            <p>当前为 {permissionLabel(mode)}。切换后即时保存。</p>
          </div>
          <div className="settings-choices" id="permission-options" role="group" aria-label="权限模式" aria-busy={busy}>
            {PERMISSION_MODES.map(item => (
              <ActionButton
                key={item.mode}
                variant="ghost"
                className="settings-choice"
                label={item.label}
                aria-pressed={mode === item.mode}
                disabled={busy}
                onClick={() => void choose(item.mode)}
              >
                <span className="settings-choice-copy">
                  <strong>{item.label}</strong>
                  <span>{item.hint}</span>
                </span>
                {mode === item.mode && <Icon name="check" />}
              </ActionButton>
            ))}
          </div>
          <PermissionRuleEditor workspace={workspace} />
        </section>
        <PlanApprovalSection />
        <CompletionGateSection />
        <CommandSandboxSection />
      </div>
    </details>
  </>;
}

const SANDBOX_MODES = [
  {
    mode: "READ_ONLY",
    label: "只读",
    hint: "命令只能读；工作区、构建缓存都不可写，适合审查与排查。"
  },
  {
    mode: "WORKSPACE_WRITE",
    label: "工作区可写（默认）",
    hint: "工作区、构建缓存与本次私有临时目录可写，其它位置只读。"
  },
  {
    mode: "DANGER_FULL_ACCESS",
    label: "完全访问",
    hint: "不套 OS 沙箱，命令直接在本机执行；只在明确需要时使用。"
  }
] as const;

interface BooleanChoiceOption {
  readonly enabled: boolean;
  readonly label: string;
  readonly hint: string;
}

interface BooleanChoiceSectionProps {
  title: string;
  description: string;
  groupId: string;
  options: readonly BooleanChoiceOption[];
  enabled: boolean;
  onSave: (next: boolean) => Promise<boolean>;
  fallbackMessage: (ok: boolean, next: boolean) => string;
}

function BooleanChoiceSection({
  title,
  description,
  groupId,
  options,
  enabled,
  onSave,
  fallbackMessage
}: BooleanChoiceSectionProps) {
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<{ message: string; error?: boolean } | null>(null);

  async function choose(next: boolean) {
    if (next === enabled || busy) return;
    setBusy(true);
    setStatus(null);
    try {
      const ok = await onSave(next);
      const message = useStore.getState().ui.notice?.text || fallbackMessage(ok, next);
      setStatus({ message, error: !ok });
    } finally { setBusy(false); }
  }

  return (
    <section className="settings-group">
      <div className="settings-group-heading">
        <h3>{title}</h3>
        <p>{description}</p>
      </div>
      <div className="settings-choices" id={groupId} role="group" aria-label={title} aria-busy={busy}>
        {options.map(item => (
          <ActionButton
            key={String(item.enabled)}
            variant="ghost"
            className="settings-choice"
            label={item.label}
            aria-pressed={enabled === item.enabled}
            disabled={busy}
            onClick={() => void choose(item.enabled)}
          >
            <span className="settings-choice-copy">
              <strong>{item.label}</strong>
              <span>{item.hint}</span>
            </span>
            {enabled === item.enabled && <Icon name="check" />}
          </ActionButton>
        ))}
      </div>
      {status && <p className="settings-status" role={status.error ? 'alert' : 'status'}>{status.message}</p>}
    </section>
  );
}

function CommandSandboxSection() {
  const mode = useStore(state => state.sandboxMode || 'WORKSPACE_WRITE');
  const sandboxStatus = useStore(state => state.sandboxStatus);
  const sessionId = useStore(state => state.sessionId);
  const sessionMode = useStore(state => state.sessionSandboxMode || 'WORKSPACE_WRITE');
  const sessionSource = useStore(state => state.sessionSandboxSource || 'GLOBAL');
  const [busy, setBusy] = useState(false);
  const [sessionBusy, setSessionBusy] = useState(false);
  const statusSuffix = sandboxStatus ? ` 平台状态：${sandboxStatus}。` : '';
  const current = SANDBOX_MODES.find(item => item.mode === mode) || SANDBOX_MODES[1];
  const sessionLabel = (SANDBOX_MODES.find(item => item.mode === sessionMode) || SANDBOX_MODES[1]).label;
  const sourceLabel = sessionSource === 'SESSION' ? '当前会话覆盖'
    : sessionSource === 'PROJECT' ? '项目预设' : '全局默认';
  useEffect(() => {
    void useStore.getState().loadSessionSandboxMode();
  }, [sessionId]);
  async function choose(next: string) {
    if (next === mode || busy) return;
    setBusy(true);
    try {
      await useStore.getState().saveSandboxMode(next);
    } finally {
      setBusy(false);
    }
  }
  async function chooseSession(next: string | null) {
    if (sessionBusy) return;
    setSessionBusy(true);
    try {
      await useStore.getState().saveSessionSandboxMode(next);
    } finally {
      setSessionBusy(false);
    }
  }
  return (
    <section className="settings-group">
      <div className="settings-group-heading">
        <h3>命令沙箱</h3>
        <p>当前为「{current.label}」。{statusSuffix}只读与工作区可写都通过 OS 沙箱执行；完全访问不套沙箱。</p>
      </div>
      <div className="settings-choices" id="sandbox-options" role="group" aria-label="命令沙箱" aria-busy={busy}>
        {SANDBOX_MODES.map(item => (
          <ActionButton
            key={item.mode}
            variant="ghost"
            className="settings-choice"
            label={item.label}
            aria-pressed={mode === item.mode}
            disabled={busy}
            onClick={() => void choose(item.mode)}
          >
            <span className="settings-choice-copy">
              <strong>{item.label}</strong>
              <span>{item.hint}</span>
            </span>
            {mode === item.mode && <Icon name="check" />}
          </ActionButton>
        ))}
      </div>
      {sessionId ? (
        <div className="settings-group" style={{ marginTop: 'var(--space-3)' }}>
          <div className="settings-group-heading">
            <h3>当前会话</h3>
            <p>生效「{sessionLabel}」（来源：{sourceLabel}）。会话覆盖优先于项目预设与全局默认。</p>
          </div>
          <div className="settings-choices" role="group" aria-label="当前会话命令沙箱" aria-busy={sessionBusy}>
            <ActionButton
              variant="ghost"
              className="settings-choice"
              label="继承项目/全局"
              aria-pressed={sessionSource !== 'SESSION'}
              disabled={sessionBusy}
              onClick={() => void chooseSession(null)}
            >
              <span className="settings-choice-copy">
                <strong>继承项目/全局</strong>
                <span>清除本会话覆盖，按项目预设或全局默认执行。</span>
              </span>
              {sessionSource !== 'SESSION' && <Icon name="check" />}
            </ActionButton>
            {SANDBOX_MODES.map(item => (
              <ActionButton
                key={item.mode}
                variant="ghost"
                className="settings-choice"
                label={item.label}
                aria-pressed={sessionSource === 'SESSION' && sessionMode === item.mode}
                disabled={sessionBusy}
                onClick={() => void chooseSession(item.mode)}
              >
                <span className="settings-choice-copy">
                  <strong>{item.label}</strong>
                  <span>{item.hint}</span>
                </span>
                {sessionSource === 'SESSION' && sessionMode === item.mode && <Icon name="check" />}
              </ActionButton>
            ))}
          </div>
        </div>
      ) : (
        <p className="settings-group-hint">打开一个对话后，可以在这里设置会话级沙箱模式。</p>
      )}
    </section>
  );
}

function PlanApprovalSection() {
  const enabled = useStore(state => Boolean(state.planApprovalBeforeEdit));
  return (
    <BooleanChoiceSection
      title="编码前计划审批"
      description={`当前为${enabled ? '开启（每次编码前审批方案）' : '关闭（默认 · 智能直行）'}。切换后即时保存，对后续对话生效。`}
      groupId="plan-approval-options"
      options={PLAN_APPROVAL_OPTIONS}
      enabled={enabled}
      onSave={next => useStore.getState().savePlanApproval(next)}
      fallbackMessage={(ok, next) => {
        if (!ok) return '保存编码前计划审批失败';
        return next ? '编码前计划审批已开启，修改代码前将先提交方案审批' : '编码前计划审批已关闭，恢复默认智能直行模式';
      }}
    />
  );
}

function CompletionGateSection() {
  const enabled = useStore(state => state.completionChecks);
  return (
    <BooleanChoiceSection
      title="严格收尾门禁"
      description={`当前为${enabled ? '开启（严格收尾门禁）' : '关闭（默认 · 主流对话模式）'}。切换后即时保存，对后续对话生效。`}
      groupId="completion-gate-options"
      options={COMPLETION_GATE_OPTIONS}
      enabled={enabled}
      onSave={next => useStore.getState().saveCompletionChecks(next)}
      fallbackMessage={(ok, next) => {
        if (!ok) return '保存严格收尾门禁失败';
        return next ? '严格收尾门禁已开启，对后续对话立即生效' : '严格收尾门禁已关闭，恢复默认对话模式';
      }}
    />
  );
}

/** 三类规则的展示顺序：拒绝先于询问，询问先于放行，和判定顺序一致。 */
const RULE_FIELDS = [
  { key: 'deny', label: '拒绝', hint: '命中即拦下，优先于询问和放行' },
  { key: 'ask', label: '每次询问', hint: '命中后弹出批准，由你决定这一次' },
  { key: 'allow', label: '放行', hint: '命中后不再弹批准' }
] as const;

type RuleKey = typeof RULE_FIELDS[number]['key'];
type RuleDraft = Record<RuleKey, string>;

function ruleText(rules: readonly string[] | undefined) {
  return (rules || []).join('\n');
}

function toDraft(rules: S.PermissionRuleSet | null | undefined): RuleDraft {
  return { allow: ruleText(rules?.allow), deny: ruleText(rules?.deny), ask: ruleText(rules?.ask) };
}

/** 一行一条规则；空行忽略，避免手写时多敲的回车变成一条空规则。 */
function splitRules(text: string) {
  return text.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
}

function PermissionRuleEditor({ workspace }: { workspace: string }) {
  const [view, setView] = useState<S.PermissionRulesControllerRulesResponse | null>(null);
  const [draft, setDraft] = useState<RuleDraft | null>(null);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<{ message: string; error?: boolean } | null>(null);
  const sequence = useRef(0);

  const load = useCallback(async () => {
    const request = ++sequence.current;
    if (!workspace) { setView(null); setDraft(null); return; }
    try {
      const data = await api.permissionRules(workspace);
      if (request !== sequence.current) return;
      setView(data);
      setDraft(data ? toDraft(data) : null);
    } catch (failure) {
      if (request === sequence.current) setStatus({ message: errorInfo(failure).message || '无法读取权限规则。', error: true });
    }
  }, [workspace]);
  useEffect(() => { void load(); return () => { sequence.current++; }; }, [load]);

  function update(key: RuleKey, value: string) {
    setDraft(current => (current ? { ...current, [key]: value } : current));
  }

  async function save() {
    if (!workspace || !draft || busy) return;
    setBusy(true);
    setStatus(null);
    try {
      const data = await api.savePermissionRules({
        workspace, allow: splitRules(draft.allow), deny: splitRules(draft.deny), ask: splitRules(draft.ask)
      });
      setView(data);
      setDraft(toDraft(data));
      setStatus({ message: '已写入 ' + (data?.file || workspace) + '，对后续工具调用立即生效。' });
    } catch (failure) {
      setStatus({ message: '保存规则失败：' + (errorInfo(failure).message || '无法连接服务'), error: true });
    } finally { setBusy(false); }
  }

  const inherited = view?.inherited;
  const inheritedCount = inherited ? inherited.allow.length + inherited.deny.length + inherited.ask.length : 0;
  return <div className="permission-rules">
    <div className="settings-group-heading">
      <h3>命令与路径规则</h3>
      <p>每行一条，规则同时命中时按「拒绝 → 询问 → 放行」判定；三类都空着就只看上面的权限模式。</p>
    </div>
    {!workspace && <p className="settings-status">先选定工作区目录，拒绝/询问规则会写进 .pilot/settings.json，放行规则会保存在用户侧受信任配置。</p>}
    {view && <p className="settings-status">拒绝/询问规则文件 {view.file}{view.allowFile ? `；放行规则安全存放于 ${view.allowFile}` : ''}</p>}
    {!!view?.loadIssues.length && <p className="settings-status" role="alert">规则未生效：{view.loadIssues.join('；')}</p>}
    {draft && <div className="permission-rule-grid">
      {RULE_FIELDS.map(field => <label key={field.key} className="permission-rule-field">
        <span className="mcp-env-label">{field.label}</span>
        <textarea className="permission-rule-input" value={draft[field.key]} spellCheck={false} disabled={busy}
          aria-label={field.label + '规则'} placeholder={field.hint}
          onChange={event => update(field.key, event.target.value)} />
      </label>)}
    </div>}
    <div className="settings-form-actions">
      <ActionButton variant="ghost" label="重新读取" disabled={busy || !workspace} onClick={() => void load()} />
      <ActionButton variant="primary" label={busy ? '正在保存…' : '保存规则'} disabled={busy || !draft} onClick={() => void save()} />
    </div>
    {inheritedCount > 0 && inherited && <div className="permission-inherited">
      <p className="mcp-env-label">用户级 ~/.pilot/settings.json 另有 {inheritedCount} 条规则同样生效（只读）</p>
      <ul className="permission-inherited-list">
        {RULE_FIELDS.filter(field => inherited[field.key].length > 0).map(field => <li key={field.key}>
          <b>{field.label}</b>{inherited[field.key].join('、')}
        </li>)}
      </ul>
    </div>}
    {status && <p className="settings-status" role={status.error ? 'alert' : 'status'}>{status.message}</p>}
  </div>;
}
