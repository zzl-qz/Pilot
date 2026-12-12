import { useEffect, useState } from 'react';
import { StatusDot } from '@astryxdesign/core/StatusDot';
import type { PendingApproval } from '../../types/thread.js';
import { useStore } from '../../store.js';
import { apiJson } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import {
  classifyApprovalRisk,
  isBatchApprovableApproval,
  parseAllowRuleSpec,
  resolveApprovalSafetyTier,
  suggestAllowRule,
} from '../../lib/attention.js';
import { toolArgsText, toolLabel } from '../../lib/tool-meta.js';
import { altShortcut } from '../../lib/interaction.js';
import { detectCodeLanguage, tokenizeCodeLine } from '../../lib/code-highlight.js';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { ActionButton, StatusPill } from '../ui/index.js';
import {
  DockMetaBadges,
  isAltDockShortcut,
  useExpiryTick,
  useImeEnterGuard,
} from './dock-helpers.js';
type ApprovalTrustScope = 'once' | 'session_domain' | 'always_domain' | 'always_hook';
type TieredPendingApproval = PendingApproval & {
  safetyTier?: string | null;
  reversibilityNote?: string | null;
};
const MEMORABLE_LOCAL_TOOLS = new Set(['run_command', 'edit_file', 'create_file', 'apply_patch']);
function readSafetyTier(item: TieredPendingApproval): string | null {
  if (typeof item.safetyTier === 'string' && item.safetyTier.trim()) return item.safetyTier.trim();
  const fromArgs = item.structuredArgs?.safetyTier;
  return typeof fromArgs === 'string' && fromArgs.trim() ? fromArgs.trim() : null;
}
function readReversibilityNote(item: TieredPendingApproval): string | null {
  if (typeof item.reversibilityNote === 'string' && item.reversibilityNote.trim())
    return item.reversibilityNote.trim();
  const fromArgs = item.structuredArgs?.reversibilityNote;
  return typeof fromArgs === 'string' && fromArgs.trim() ? fromArgs.trim() : null;
}
/** 兼容事件流里的 structuredArgs 与直接透传的对象形 args 字段。 */ function readApprovalArg(
  item: PendingApproval,
  key: string,
): string {
  const structured = item.structuredArgs;
  if (structured && typeof structured[key] === 'string') return structured[key] as string;
  const rawArgs = item.args as unknown;
  if (rawArgs && typeof rawArgs === 'object' && !Array.isArray(rawArgs)) {
    const candidate = (rawArgs as Record<string, unknown>)[key];
    if (typeof candidate === 'string') return candidate;
  }
  return '';
}
/** 底部审批 dock：需要人工批准的工具调用。 */ function formatApprovalArgs(
  name: string,
  raw: unknown,
): string {
  const fromMeta = toolArgsText(name, raw);
  if (fromMeta) return fromMeta;
  if (typeof raw === 'string') return raw;
  if (raw && typeof raw === 'object') {
    try {
      return JSON.stringify(raw, null, 2);
    } catch {
      return '';
    }
  }
  return '';
}
function previewDiffLineClass(line: string): string {
  if (line.startsWith('+') && !line.startsWith('+++')) return 'is-add';
  if (line.startsWith('-') && !line.startsWith('---')) return 'is-del';
  if (line.startsWith('@@') || line.startsWith('---') || line.startsWith('+++')) return 'is-hunk';
  return '';
}
function parseApprovalArgObject(item: PendingApproval): Record<string, unknown> | null {
  if (item.structuredArgs && typeof item.structuredArgs === 'object') return item.structuredArgs;
  if (typeof item.args === 'string' && item.args.trim().startsWith('{')) {
    try {
      const parsed = JSON.parse(item.args) as unknown;
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        return parsed as Record<string, unknown>;
      }
    } catch {
      return null;
    }
  }
  if (item.args && typeof item.args === 'object' && !Array.isArray(item.args)) {
    return item.args as Record<string, unknown>;
  }
  return null;
}
function synthesizeFileDiff(
  toolName: string,
  obj: Record<string, unknown> | null,
  path: string,
): string {
  if (!obj) return '';
  if (toolName === 'apply_patch' && typeof obj.patch === 'string' && obj.patch.trim())
    return obj.patch.trim();
  if (toolName === 'edit_file') {
    const oldText =
      typeof obj.old_string === 'string'
        ? obj.old_string
        : typeof obj.oldString === 'string'
          ? obj.oldString
          : '';
    const newText =
      typeof obj.new_string === 'string'
        ? obj.new_string
        : typeof obj.newString === 'string'
          ? obj.newString
          : '';
    if (oldText || newText) {
      const removed = oldText ? oldText.split('\n').map((line) => `-${line}`) : [];
      const added = newText ? newText.split('\n').map((line) => `+${line}`) : [];
      return [
        `--- a/${path || 'file'}`,
        `+++ b/${path || 'file'}`,
        '@@ -1 +1 @@',
        ...removed,
        ...added,
      ].join('\n');
    }
  }
  if (toolName === 'create_file' && typeof obj.content === 'string') {
    const added = obj.content
      .split('\n')
      .slice(0, 80)
      .map((line) => `+${line}`);
    return [
      `--- /dev/null`,
      `+++ b/${path || 'file'}`,
      `@@ -0,0 +1,${added.length} @@`,
      ...added,
    ].join('\n');
  }
  return '';
}
export function resolveApprovalDiff(
  item: PendingApproval,
  toolName: string,
): {
  diff: string;
  path: string;
} {
  const previewDiff = readApprovalArg(item, 'previewDiff');
  const path = readApprovalArg(item, 'path') || readApprovalArg(item, 'filePath');
  if (previewDiff) return { diff: previewDiff, path };
  if (toolName === 'edit_file' || toolName === 'create_file' || toolName === 'apply_patch') {
    const obj = parseApprovalArgObject(item);
    const resolvedPath =
      path ||
      (typeof obj?.path === 'string' ? obj.path : '') ||
      (typeof obj?.file === 'string' ? obj.file : '');
    return {
      diff: synthesizeFileDiff(toolName, obj, resolvedPath),
      path: resolvedPath,
    };
  }
  return { diff: '', path };
}
export function ApprovalDock({
  pendingApprovals: pendingProp,
  workspace: workspaceProp,
  sessionId: sessionIdProp,
}: {
  pendingApprovals?: Record<string, TieredPendingApproval>;
  workspace?: string;
  sessionId?: string | null;
} = {}) {
  const storePending = useStore((state) => state.pendingApprovals);
  const storeWorkspace = useStore((state) => state.workspace);
  const storeSessionId = useStore((state) => state.sessionId);
  const pending = pendingProp ?? storePending;
  const workspace = workspaceProp ?? storeWorkspace;
  const sessionId = sessionIdProp !== undefined ? sessionIdProp : storeSessionId;
  const resolve = useStore((state) => state.resolveApproval);
  const resolveWithTrust = useStore((state) => state.resolveApprovalWithTrust);
  const resolveWithRule = useStore((state) => state.resolveApprovalWithRule);
  const entries = Object.values(pending || {}) as TieredPendingApproval[];
  useExpiryTick(entries.some((item) => item.expiresAt != null));
  useEffect(() => {
    const first = entries.find((item) => !item.busy);
    if (!first) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (!isAltDockShortcut(event)) return;
      const key = event.key.toLowerCase();
      if (key === 'y' || event.code === 'KeyY') {
        event.preventDefault();
        void resolve(first.callId, true);
      } else if (key === 'n' || event.code === 'KeyN') {
        event.preventDefault();
        void resolve(first.callId, false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [entries, resolve]);
  if (!entries.length) return null;
  const now = Date.now();
  const safeBatch = entries.filter((item) => {
    if (item.busy) return false;
    const toolName = item.name || (item as { tool?: string }).tool || '';
    const safetyTier = readSafetyTier(item);
    return isBatchApprovableApproval(toolName, item.args, item.structuredArgs, safetyTier);
  });
  return (
    <section id="approval-dock" className="approval-dock" aria-label="待审批操作">
      {' '}
      {entries.length > 1 && safeBatch.length >= 2 && (
        <div className="approval-batch-bar">
          {' '}
          <span>
            共 {entries.length}
            项待审批（{safeBatch.length}
            项非高风险）
          </span>{' '}
          <ActionButton
            size="xs"
            variant="secondary"
            label={`批量批准 ${safeBatch.length} 项低风险`}
            onClick={() => {
              for (const entry of safeBatch) {
                void resolve(entry.callId, true);
              }
            }}
          />{' '}
        </div>
      )}
      {entries.map((item, index) => (
        <ApprovalCard
          key={item.callId || item.name || index}
          item={item}
          index={index}
          total={entries.length}
          now={now}
          workspace={workspace}
          sessionId={sessionId}
          resolve={resolve}
          resolveWithTrust={resolveWithTrust}
          resolveWithRule={resolveWithRule}
        />
      ))}
    </section>
  );
}
function ApprovalCard({
  item,
  index,
  total,
  now,
  workspace,
  sessionId,
  resolve,
  resolveWithTrust,
  resolveWithRule,
}: {
  item: TieredPendingApproval;
  index: number;
  total: number;
  now: number;
  workspace: string;
  sessionId: string | null;
  resolve: (
    id: string,
    approved: boolean,
    sessionId?: string,
    reason?: string,
    trustScope?: ApprovalTrustScope,
  ) => Promise<boolean>;
  resolveWithTrust: (
    id: string,
    approved: boolean,
    trust: {
      action: string;
      server: string;
      tool?: string;
      configHash?: string;
      toolHash?: string;
    },
  ) => Promise<void>;
  resolveWithRule: (callId: string, rule: string) => Promise<void>;
}) {
  const [rejectOpen, setRejectOpen] = useState(false);
  const [rejectReason, setRejectReason] = useState('');
  const [sessionSaving, setSessionSaving] = useState(false);
  const ime = useImeEnterGuard();
  // 绑定信息来自审批事件：配置/工具哈希确保用户信任的是卡片上展示的那一版
  const server = readApprovalArg(item, 'server');
  const tool = readApprovalArg(item, 'tool');
  const configHash = readApprovalArg(item, 'configHash');
  const toolHash = readApprovalArg(item, 'toolHash');
  const toolName = item.name || (item as { tool?: string }).tool || '';
  const previewDiffMeta = resolveApprovalDiff(item, toolName);
  const previewDiff = previewDiffMeta.diff;
  const previewPath = previewDiffMeta.path;
  const hookFingerprint = readApprovalArg(item, 'hookFingerprint');
  const isPlanApproval = toolName === 'request_plan_approval';
  const planMarkdown = isPlanApproval ? readApprovalArg(item, 'planMarkdown') : '';
  const hasPlanMarkdown = Boolean(isPlanApproval && planMarkdown.trim());
  const formattedArgs = formatApprovalArgs(toolName, item.args);
  const isMcp = toolName === 'mcp_tools' || toolName === 'mcp_call';
  const browserDomain = readApprovalArg(item, 'browserDomain');
  const isBrowserDomainApproval =
    toolName === 'browser' &&
    Boolean(item.structuredArgs?.browserDomainApproval) &&
    Boolean(browserDomain);
  const isUnsandboxedOnce =
    Boolean(item.structuredArgs?.unsandboxed) ||
    item.structuredArgs?.sandboxMode === 'unsandboxed_once';
  let approveLabel = '批准';
  if (isPlanApproval) approveLabel = '批准并开始编码';
  else if (isUnsandboxedOnce) approveLabel = '允许本次出沙箱执行';
  else if (isBrowserDomainApproval) approveLabel = '仅本次允许';
  else if (previewDiff) approveLabel = '接受';
  const rawSafetyTier = readSafetyTier(item);
  const rawReversibilityNote = readReversibilityNote(item);
  const tierMeta = resolveApprovalSafetyTier(
    toolName,
    item.args,
    item.structuredArgs,
    rawSafetyTier,
    rawReversibilityNote,
  );
  const isIrreversible = !tierMeta.allowsBatchOrAutoAllow;
  const risk = classifyApprovalRisk(toolName, item.args, item.structuredArgs);
  const isHighRisk = risk.highRisk || isIrreversible;
  const allowSuggestion =
    !isPlanApproval &&
    !isMcp &&
    !isBrowserDomainApproval &&
    !isUnsandboxedOnce &&
    !hookFingerprint &&
    !isIrreversible &&
    workspace
      ? suggestAllowRule(toolName, item.args, item.structuredArgs, rawSafetyTier)
      : null;
  const isCommandOrFileRule = Boolean(allowSuggestion && MEMORABLE_LOCAL_TOOLS.has(toolName));
  const sessionRuleSpec =
    isCommandOrFileRule && allowSuggestion ? parseAllowRuleSpec(allowSuggestion.rule) : null;
  const cardBusy = Boolean(item.busy || sessionSaving);
  const approveWithSessionAllow = async () => {
    if (cardBusy || !sessionId || !sessionRuleSpec || !allowSuggestion) return;
    setSessionSaving(true);
    let saved = false;
    let saveError = '';
    try {
      await apiJson('/api/permission-rules/allow-session', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          sessionId,
          tool: sessionRuleSpec.tool,
          pattern: sessionRuleSpec.pattern,
        }),
      });
      saved = true;
    } catch (error) {
      saveError = errorInfo(error).message || '无法连接服务';
    } finally {
      setSessionSaving(false);
    }
    const approved = await resolve(item.callId, true);
    if (!approved) return;
    const notice = saved
      ? `已批准并在本会话临时允许：${allowSuggestion.rule}`
      : `已批准本次操作，但保存会话临时允许失败：${saveError}`;
    useStore.getState().showNotice(notice);
  };
  const submitRejectWithReason = () => {
    if (ime.composingRef.current || cardBusy) return;
    const trimmed = rejectReason.trim();
    void resolve(item.callId, false, undefined, trimmed || undefined);
  };
  return (
    <article
      className={`approval-card${isHighRisk ? ' is-high-risk' : ''}${isPlanApproval ? ' is-plan-approval' : ''}`}
      data-tool-name={toolName}
      data-safety-tier={tierMeta.tier}
      aria-busy={cardBusy}
    >
      {' '}
      <header className="approval-head">
        {' '}
        <h3 className="approval-title">
          <StatusDot variant="warning" label="待审批" aria-hidden="true" />
          需要你批准：{toolLabel(toolName)}
        </h3>{' '}
        <div className="approval-badges">
          {' '}
          {!isPlanApproval && (
            <StatusPill
              tone={tierMeta.tone}
              dot
              size="sm"
              className="approval-tier-badge"
              data-safety-tier={tierMeta.tier}
            >
              {' '}
              {tierMeta.label}
            </StatusPill>
          )}
          <StatusPill
            tone={isPlanApproval ? 'info' : 'neutral'}
            size="sm"
            className="approval-category"
          >
            {risk.category}
          </StatusPill>{' '}
          {isHighRisk && (
            <StatusPill tone="danger" size="sm" className="approval-risk-badge">
              高风险操作
            </StatusPill>
          )}
          <DockMetaBadges index={index} total={total} expiresAt={item.expiresAt} now={now} />{' '}
        </div>{' '}
      </header>{' '}
      {!isPlanApproval && tierMeta.reversibilityNote && (
        <p
          className="approval-reversibility-note"
          data-safety-tier={tierMeta.tier}
          style={{
            margin: 'var(--space-1) 0 0',
            fontSize: 'var(--text-xs)',
            lineHeight: 1.45,
            color: isIrreversible ? 'var(--status-danger-ink)' : 'var(--ink-secondary)',
          }}
        >
          {' '}
          {tierMeta.reversibilityNote}
        </p>
      )}
      {hasPlanMarkdown ? (
        <div className="approval-plan-card" aria-label="实施计划内容">
          {' '}
          {typeof item.args === 'string' && formattedArgs && (
            <p className="approval-plan-summary">{formattedArgs}</p>
          )}
          <div className="approval-plan-body" tabIndex={0}>
            {' '}
            <MarkdownBody text={planMarkdown} />{' '}
          </div>{' '}
        </div>
      ) : previewDiff ? (
        <>
          {' '}
          {(() => {
            const diffLines = previewDiff.split('\n');
            const diffLang = detectCodeLanguage(previewPath);
            return (
              <details className="approval-diff-preview" open>
                {' '}
                <summary>改动差异{previewPath ? `（${previewPath}）` : ''}</summary>{' '}
                <pre className="approval-diff-lines">
                  {' '}
                  {diffLines.map((line, i) => {
                    const cls = previewDiffLineClass(line);
                    const isCode = diffLang && (cls === 'is-add' || cls === 'is-del' || cls === '');
                    const prefix =
                      isCode &&
                      (line.startsWith('+') || line.startsWith('-') || line.startsWith(' '))
                        ? line[0]
                        : '';
                    const codeBody = prefix ? line.slice(1) : line;
                    const tokens = isCode ? tokenizeCodeLine(codeBody, diffLang) : null;
                    return (
                      <span key={i} className={`approval-diff-line ${cls}`}>
                        {' '}
                        {tokens ? (
                          <>
                            {' '}
                            {prefix}
                            {tokens.map((tok, j) =>
                              tok.kind === 'plain' ? (
                                tok.text
                              ) : (
                                <span key={j} className={`tok-${tok.kind}`}>
                                  {tok.text}
                                </span>
                              ),
                            )}
                          </>
                        ) : (
                          line
                        )}
                        {'\n'}
                      </span>
                    );
                  })}
                </pre>{' '}
              </details>
            );
          })()}
          {formattedArgs && (
            <details className="approval-args-details">
              {' '}
              <summary>查看参数详情</summary>{' '}
              <pre className="approval-args" tabIndex={0} aria-label="操作参数">
                {formattedArgs}
              </pre>{' '}
            </details>
          )}
        </>
      ) : (
        formattedArgs && (
          <pre className="approval-args" tabIndex={0} aria-label="操作参数">
            {formattedArgs}
          </pre>
        )
      )}
      {rejectOpen && (
        <form
          className="approval-reason-form"
          onSubmit={(event) => {
            event.preventDefault();
            submitRejectWithReason();
          }}
        >
          {' '}
          <input
            className="question-custom"
            value={rejectReason}
            placeholder={
              isPlanApproval
                ? '说明需要修订的计划步骤、技术方案或验证方式…'
                : '说明拒绝原因或期望做法（如：改用 pnpm，别改此文件）…'
            }
            aria-label={isPlanApproval ? '计划修订意见' : '拒绝原因或改法建议'}
            disabled={cardBusy}
            onChange={(event) => setRejectReason(event.target.value)}
            {...ime.inputProps}
          />{' '}
          <ActionButton
            type="submit"
            size="sm"
            variant="primary"
            label={isPlanApproval ? '提交修订意见' : '提交拒绝'}
            disabled={cardBusy}
          />{' '}
        </form>
      )}
      {item.error && (
        <p className="approval-error" role="alert">
          {item.error}
        </p>
      )}
      <div className="approval-actions">
        {' '}
        <div className="approval-actions-primary">
          {' '}
          {cardBusy && <span role="status">正在确认审批…</span>}
          {isPlanApproval ? (
            <ActionButton
              label={rejectOpen ? '收起修订意见' : '提出修订意见'}
              size="sm"
              variant="secondary"
              disabled={cardBusy}
              onClick={() => setRejectOpen((open) => !open)}
            />
          ) : (
            <ActionButton
              label="拒绝"
              size="sm"
              variant="ghost"
              disabled={cardBusy}
              title={index === 0 ? `拒绝 (${altShortcut('N')})` : undefined}
              aria-keyshortcuts={index === 0 ? 'Alt+N' : undefined}
              onClick={() => resolve(item.callId, false)}
            />
          )}
          <ActionButton
            label={approveLabel}
            size="sm"
            variant="primary"
            disabled={cardBusy}
            title={index === 0 ? `批准 (${altShortcut('Y')})` : undefined}
            aria-keyshortcuts={index === 0 ? 'Alt+Y' : undefined}
            onClick={() =>
              resolve(
                item.callId,
                true,
                undefined,
                undefined,
                isBrowserDomainApproval ? 'once' : undefined,
              )
            }
          />{' '}
        </div>{' '}
        <div className="approval-actions-secondary">
          {' '}
          {isPlanApproval ? (
            <ActionButton
              label="直接驳回"
              size="sm"
              variant="ghost"
              disabled={cardBusy}
              title={index === 0 ? `拒绝 (${altShortcut('N')})` : undefined}
              aria-keyshortcuts={index === 0 ? 'Alt+N' : undefined}
              onClick={() => resolve(item.callId, false)}
            />
          ) : (
            <ActionButton
              label={rejectOpen ? '收起说明' : '拒绝并说明'}
              size="sm"
              variant="ghost"
              disabled={cardBusy}
              onClick={() => setRejectOpen((open) => !open)}
            />
          )}
          {!isIrreversible && hookFingerprint && (
            <ActionButton
              label="批准并始终信任此钩子"
              size="sm"
              variant="subtle"
              disabled={cardBusy}
              title="批准本次执行，并记住此工作区钩子指纹，内容未变更前不再询问"
              onClick={() => resolve(item.callId, true, undefined, undefined, 'always_hook')}
            />
          )}
          {!isIrreversible && isBrowserDomainApproval && (
            <>
              {' '}
              <ActionButton
                label="本次对话允许该域名"
                size="sm"
                variant="subtle"
                disabled={cardBusy}
                title={`批准本次，并在当前对话内放行 ${browserDomain}（新对话后重新询问）`}
                onClick={() => resolve(item.callId, true, undefined, undefined, 'session_domain')}
              />{' '}
              <ActionButton
                label="始终允许"
                size="sm"
                variant="subtle"
                disabled={cardBusy}
                title={`批准本次，并将 ${browserDomain} 加入永久白名单（登录/支付页、上传与敏感下载仍会确认）`}
                onClick={() => resolve(item.callId, true, undefined, undefined, 'always_domain')}
              />{' '}
            </>
          )}
          {!isIrreversible && isCommandOrFileRule && sessionRuleSpec && sessionId && (
            <ActionButton
              label="仅本会话允许"
              size="sm"
              variant="subtle"
              disabled={cardBusy}
              title={`批准本次，并仅在当前会话内临时允许 ${allowSuggestion?.rule ?? sessionRuleSpec.tool}（会话结束自动失效）`}
              onClick={() => void approveWithSessionAllow()}
            />
          )}
          {!isIrreversible && allowSuggestion && (
            <ActionButton
              label={isCommandOrFileRule ? '本工作区始终允许' : allowSuggestion.label}
              size="sm"
              variant="subtle"
              disabled={cardBusy}
              title={`批准本次，并记住这条规则（之后同类操作自动放行）：${allowSuggestion.rule}`}
              onClick={() => resolveWithRule(item.callId, allowSuggestion.rule)}
            />
          )}
          {!isIrreversible && isMcp && server && configHash && (
            <ActionButton
              label="批准并信任服务器"
              size="sm"
              variant="subtle"
              disabled={cardBusy}
              aria-label={`记住 ${server} 当前这条启动命令，之后再启动不再询问`}
              onClick={() =>
                resolveWithTrust(item.callId, true, { action: 'trust', server, configHash })
              }
            />
          )}
          {!isIrreversible && isMcp && server && tool && toolHash && (
            <ActionButton
              label="始终允许此工具"
              size="sm"
              variant="subtle"
              disabled={cardBusy}
              aria-label={`记住 ${server}.${tool}（以当前定义为准），之后自动放行`}
              onClick={() =>
                resolveWithTrust(item.callId, true, {
                  action: 'allow-tool',
                  server,
                  tool,
                  configHash,
                  toolHash,
                })
              }
            />
          )}
        </div>{' '}
      </div>{' '}
    </article>
  );
}
