import { memo, useCallback, useEffect, useState } from 'react';
import { apiJson } from '../../../api.js';
import { errorInfo } from '../../../lib/errors.js';
import { useStore } from '../../../store.js';
import { Icon } from '../../Icon.jsx';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import type { GitFeedbackBanner, ReviewReport } from './shared.jsx';
interface BranchFileDiff {
  path: string;
  status: string;
  additions: number;
  deletions: number;
  patch: string;
}
interface BranchDiffReport {
  gitRepository: boolean;
  branch: string;
  baseRef: string;
  mergeBase: string;
  commitCount: number;
  files: BranchFileDiff[];
  truncated: boolean;
  error: string | null;
}
interface PushCommitSummary {
  sha: string;
  subject: string;
}
interface PushPreview {
  gitRepository: boolean;
  branch: string;
  remote: string;
  upstream: string;
  ahead: number;
  behind: number;
  headSubject: string;
  headSha: string;
  hasUpstream: boolean;
  requiresForce: boolean;
  protectedBranch: boolean;
  commits: PushCommitSummary[];
  error: string | null;
}
interface AmendResult {
  sha: string;
  subject: string;
  branch: string;
}
interface PushResult {
  ok: boolean;
  remote: string;
  branch: string;
  output: string;
}
interface CreatePrResult {
  created: boolean;
  url: string | null;
  output: string;
  compareUrl: string;
  fallbackReason: string | null;
  title: string;
  body: string;
}
type ActionKind = 'amend' | 'push' | 'pr';
interface ActionFormState {
  amendText: string;
  allowPushed: boolean;
  pushForce: boolean;
  forceConfirmed: boolean;
  prTitle: string;
  prBody: string;
  prBase: string;
  prDraft: boolean;
  confirmed: boolean;
}
const EMPTY_FORM: ActionFormState = {
  amendText: '',
  allowPushed: false,
  pushForce: false,
  forceConfirmed: false,
  prTitle: '',
  prBody: '',
  prBase: '',
  prDraft: false,
  confirmed: false,
};
const postJson = <T,>(url: string, body: unknown) =>
  apiJson<T>(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
function toBranchReviewReport(data: BranchDiffReport): ReviewReport {
  return {
    gitRepository: data.gitRepository,
    truncated: data.truncated,
    snapshot: true,
    files: (data.files || []).map((file) => ({
      path: file.path,
      status: file.status,
      added: file.additions,
      removed: file.deletions,
      diff: file.patch,
      countsKnown: true,
    })),
  };
}
/** 拉取「当前分支」相对 merge-base 的整体差异，供 ChangesPanel 第三视图直接复用 DiffView/MultiFileDiffView。 */ export function useBranchReview(
  sessionId: string | null,
  active: boolean,
  refreshTick: number,
) {
  const [branchMeta, setBranchMeta] = useState<BranchDiffReport | null>(null);
  const [branchReport, setBranchReport] = useState<ReviewReport | null>(null);
  const [branchLoading, setBranchLoading] = useState(false);
  const [branchError, setBranchError] = useState('');
  useEffect(() => {
    setBranchMeta(null);
    setBranchReport(null);
    setBranchError('');
  }, [sessionId]);
  useEffect(() => {
    if (!active || !sessionId) return;
    let alive = true;
    const controller = new AbortController();
    setBranchLoading(true);
    setBranchError('');
    apiJson<BranchDiffReport>(`/api/sessions/${encodeURIComponent(sessionId)}/changes/branch`, {
      signal: controller.signal,
    })
      .then((data) => {
        if (!alive) return;
        if (!data) {
          setBranchError('当前分支差异返回空响应');
          setBranchReport(null);
          return;
        }
        setBranchMeta(data);
        setBranchError(data.error || '');
        setBranchReport(toBranchReviewReport(data));
      })
      .catch((error) => {
        if (!alive || controller.signal.aborted) return;
        setBranchError(errorInfo(error).message || '读取当前分支改动失败，请刷新重试。');
        setBranchReport(null);
      })
      .finally(() => {
        if (alive) setBranchLoading(false);
      });
    return () => {
      alive = false;
      controller.abort();
    };
  }, [active, sessionId, refreshTick]);
  return { branchMeta, branchReport, branchLoading, branchError };
}
const PANEL_TITLES: Record<ActionKind, string> = {
  amend: '修改上次提交',
  push: '推送到远端',
  pr: '创建 Pull Request',
};

/** 底部按需抽屉版 Git 进阶操作（Amend / Push 预检 / Create PR）：不占用顶部扩散条空间。 */
export const GitActionsBar = memo(function GitActionsBar({
  sessionId,
  panel,
  running,
  onFeedback,
  onClose,
  onGitMutated,
}: {
  sessionId: string;
  panel: ActionKind;
  running: boolean;
  onFeedback?: (feedback: GitFeedbackBanner) => void;
  onClose: () => void;
  onGitMutated: () => void;
}) {
  const [preview, setPreview] = useState<PushPreview | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewAttempt, setPreviewAttempt] = useState(0);
  const [compareUrl, setCompareUrl] = useState('');
  const [busy, setBusy] = useState(false);
  const [localError, setLocalError] = useState('');
  const [form, setForm] = useState<ActionFormState>(EMPTY_FORM);
  const patchForm = useCallback(
    (patch: Partial<ActionFormState>) => {
      if ('prTitle' in patch || 'prBody' in patch || 'prBase' in patch) setCompareUrl('');
      setForm((prev) => ({ ...prev, ...patch }));
    },
    [],
  );

  useEffect(() => {
    setForm(EMPTY_FORM);
  }, [sessionId, panel]);

  useEffect(() => {
    if (!sessionId) return;
    let alive = true;
    setPreview(null);
    setCompareUrl('');
    setLocalError('');
    setPreviewLoading(true);
    apiJson<PushPreview>(
      `/api/sessions/${encodeURIComponent(sessionId)}/changes/push-preview`,
    )
      .then((data) => {
        if (!alive) return;
        if (data?.error || !data?.gitRepository) throw new Error(data?.error || '未读取到 Git 仓库信息');
        if (!data.headSha) throw new Error('当前仓库尚无提交，请先提交改动后重新预检。');
        if (panel !== 'amend' && (!data.branch || data.branch === 'HEAD')) {
          throw new Error('当前处于游离 HEAD，请切换到具名分支后重新预检。');
        }
        setPreview(data);
        setForm((prev) => ({
          ...prev,
          confirmed: false,
          forceConfirmed: false,
          allowPushed: false,
          prTitle: panel === 'pr' && data.headSubject && !prev.prTitle ? data.headSubject : prev.prTitle,
        }));
      })
      .catch((error) => {
        if (alive) setLocalError(errorInfo(error).message || '读取推送预检失败');
      })
      .finally(() => {
        if (alive) setPreviewLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [sessionId, panel, previewAttempt]);

  const baseUrl = `/api/sessions/${encodeURIComponent(sessionId)}/changes`;
  const alreadyPushed = Boolean(preview?.hasUpstream && preview.ahead === 0);
  const canSubmit = Boolean(preview && !previewLoading && !busy && !running && form.confirmed);

  const runAmend = async () => {
    if (!canSubmit || (alreadyPushed && !form.allowPushed)) return;
    setBusy(true);
    setLocalError('');
    try {
      const res = await postJson<AmendResult>(`${baseUrl}/amend`, {
        message: form.amendText.trim() || undefined,
        confirmed: true,
        allowPushed: form.allowPushed,
      });
      setForm(EMPTY_FORM);
      const shortSha = (res?.sha || '').slice(0, 7);
      onFeedback?.({ text: `已修改上次提交 ${shortSha}：${res?.subject || ''}` });
      useStore.getState().showNotice(`已 Amend 提交 ${shortSha}`);
      onGitMutated();
      onClose();
    } catch (error) {
      setLocalError(errorInfo(error).message || '修改上次提交失败');
    } finally {
      setBusy(false);
    }
  };

  const runPush = async () => {
    if (!canSubmit || (form.pushForce && !form.forceConfirmed)) return;
    setBusy(true);
    setLocalError('');
    try {
      const res = await postJson<PushResult>(`${baseUrl}/push`, {
        remote: preview?.remote || undefined,
        branch: preview?.branch || undefined,
        force: form.pushForce,
        confirmed: true,
        forceConfirmed: form.pushForce ? form.forceConfirmed : false,
      });
      if (!res?.ok) {
        setLocalError(res?.output || '推送失败，请检查远端权限或先拉取最新提交');
        return;
      }
      setForm(EMPTY_FORM);
      onFeedback?.({ text: `已推送 ${res.branch} → ${res.remote}` });
      useStore.getState().showNotice(`Git 推送成功（${res.remote}/${res.branch}）`);
      onGitMutated();
      onClose();
    } catch (error) {
      setLocalError(errorInfo(error).message || '推送失败');
    } finally {
      setBusy(false);
    }
  };

  const runCreatePr = async () => {
    if (!canSubmit || !form.prTitle.trim()) return;
    setBusy(true);
    setLocalError('');
    setCompareUrl('');
    try {
      const res = await postJson<CreatePrResult>(`${baseUrl}/pr`, {
        title: form.prTitle.trim(),
        body: form.prBody.trim(),
        base: form.prBase.trim() || undefined,
        draft: form.prDraft,
        confirmed: true,
      });
      if (!res?.created) {
        setLocalError(res?.fallbackReason || res?.output || '未能确认 PR 已创建，请先核对远端状态。');
        if (res?.compareUrl && /^https?:\/\//i.test(res.compareUrl)) setCompareUrl(res.compareUrl);
        patchForm({ confirmed: false });
        return;
      }
      setForm(EMPTY_FORM);
      onFeedback?.({ text: `PR 已创建：${res.title}`, linkUrl: res.url || undefined, linkLabel: '打开 PR' });
      useStore.getState().showNotice('Pull Request 创建成功');
      onClose();
    } catch (error) {
      setLocalError(errorInfo(error).message || '创建 PR 失败');
    } finally {
      setBusy(false);
    }
  };

  const pushSubmitLabel = busy ? '推送中…' : '确认推送';
  const effectivePushLabel = !busy && form.pushForce ? '确认安全强推' : pushSubmitLabel;
  const commits = Array.isArray(preview?.commits) ? preview.commits : [];

  return (
    <div
      id="git-actions-bar"
      className="review-drawer-sheet-body"
      role="region"
      aria-label="Git 进阶操作确认"
      onKeyDown={(event) => {
        if (!event.nativeEvent.isComposing && event.keyCode !== 229 && event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          if (!busy) onClose();
        }
      }}
    >
      <div className="review-drawer-sheet-head">
        <span className="review-drawer-sheet-title">{PANEL_TITLES[panel]}</span>
        <IconActionButton
          size="xs"
          variant="ghost"
          label={`关闭${PANEL_TITLES[panel]}`}
          icon={<Icon name="close" />}
          disabled={busy}
          onClick={onClose}
        />
      </div>
      <div className="git-commit-drawer">
        {previewLoading && !preview && (
          <p className="git-commit-feedback">正在读取分支与推送预检…</p>
        )}
        {localError && (
          <>
            <p className="git-commit-feedback is-error" role="alert">{localError}</p>
            <div className="git-commit-foot">
              {compareUrl && (
                <a href={compareUrl} target="_blank" rel="noopener noreferrer">打开对比页创建 PR</a>
              )}
              <ActionButton size="xs" variant="secondary" label="重新预检" disabled={previewLoading || busy}
                onClick={() => setPreviewAttempt(value => value + 1)} />
            </div>
          </>
        )}
        {preview && (
          <div className="git-commit-summary">
            <StatusPill size="sm" mono>
              {preview.branch || '游离 HEAD'}
            </StatusPill>
            <StatusPill size="sm" mono>
              {preview.upstream || `${preview.remote || 'origin'}（未设上游）`}
            </StatusPill>
            <StatusPill size="sm" mono tone={preview.ahead > 0 ? 'info' : 'neutral'}>
              {`领先 ${preview.ahead}`}
            </StatusPill>
            {preview.behind > 0 && (
              <StatusPill size="sm" mono tone="warn">
                {`落后 ${preview.behind}`}
              </StatusPill>
            )}
            {preview.protectedBranch && (
              <StatusPill size="sm" tone="danger">
                受保护分支
              </StatusPill>
            )}
          </div>
        )}
        {panel === 'amend' && (
          <>
            {preview?.headSubject && (
              <span className="git-commit-feedback">
                {`当前 HEAD：${preview.headSha.slice(0, 7)} · ${preview.headSubject}`}
              </span>
            )}
            <textarea
              className="git-commit-input"
              rows={2}
              aria-label="Amend 新提交说明"
              placeholder="可选：输入新的提交说明（留空则保留原说明 --no-edit）"
              disabled={busy}
              value={form.amendText}
              onChange={(e) => patchForm({ amendText: e.target.value })}
            />
            {alreadyPushed && (
              <label className="git-commit-feedback is-error">
                <input
                  type="checkbox"
                  checked={form.allowPushed}
                  disabled={busy}
                  onChange={(e) => patchForm({ allowPushed: e.target.checked })}
                />
                警告：该提交已推送至远端，我确认允许改写共享历史（后续需安全强推）
              </label>
            )}
            <label className="git-commit-feedback">
              <input
                type="checkbox"
                checked={form.confirmed}
                disabled={busy}
                onChange={(e) => patchForm({ confirmed: e.target.checked })}
              />
              我确认修改上次提交（git commit --amend）
            </label>
            <div className="git-commit-foot">
              <ActionButton size="xs" variant="ghost" label="取消" disabled={busy} onClick={onClose} />
              <ActionButton
                size="xs"
                variant="primary"
                label={busy ? '执行中…' : '确认修改上次提交'}
                isLoading={busy}
                disabled={!canSubmit || (alreadyPushed && !form.allowPushed)}
                onClick={() => void runAmend()}
              />
            </div>
          </>
        )}
        {panel === 'push' && (
          <>
            {commits.length > 0 && (
              <ul className="git-history-list">
                {commits.slice(0, 8).map((item) => (
                  <li key={item.sha} className="git-history-item">
                    <code className="git-history-hash">{item.sha}</code>
                    <span className="git-history-subject">{item.subject}</span>
                  </li>
                ))}
              </ul>
            )}
            <label className="git-commit-feedback">
              <input
                type="checkbox"
                checked={form.pushForce}
                disabled={busy}
                onChange={(e) =>
                  patchForm({
                    pushForce: e.target.checked,
                    forceConfirmed: e.target.checked ? form.forceConfirmed : false,
                  })
                }
              />
              {`启用安全强推（--force-with-lease${preview?.requiresForce ? '，检测到分支已分叉' : ''}）`}
            </label>
            {form.pushForce && (
              <label className="git-commit-feedback is-error">
                <input
                  type="checkbox"
                  checked={form.forceConfirmed}
                  disabled={busy}
                  onChange={(e) => patchForm({ forceConfirmed: e.target.checked })}
                />
                我二次确认以 --force-with-lease 覆盖远端分支历史
              </label>
            )}
            <label className="git-commit-feedback">
              <input
                type="checkbox"
                checked={form.confirmed}
                disabled={busy}
                onChange={(e) => patchForm({ confirmed: e.target.checked })}
              />
              {`我确认将当前分支推送至远端 ${preview?.remote || 'origin'}/${preview?.branch || ''}`}
            </label>
            <div className="git-commit-foot">
              <ActionButton size="xs" variant="ghost" label="取消" disabled={busy} onClick={onClose} />
              <ActionButton
                size="xs"
                variant={form.pushForce ? 'danger' : 'primary'}
                label={effectivePushLabel}
                isLoading={busy}
                disabled={!canSubmit || (form.pushForce && !form.forceConfirmed)}
                onClick={() => void runPush()}
              />
            </div>
          </>
        )}
        {panel === 'pr' && (
          <>
            <input
              className="git-commit-input"
              aria-label="PR 标题"
              placeholder="输入 Pull Request 标题（必填）"
              disabled={busy}
              value={form.prTitle}
              onChange={(e) => patchForm({ prTitle: e.target.value })}
            />
            <input
              className="git-commit-input"
              aria-label="目标基线分支"
              placeholder="可选：目标基线分支（留空自动检测 main/master）"
              disabled={busy}
              value={form.prBase}
              onChange={(e) => patchForm({ prBase: e.target.value })}
            />
            <textarea
              className="git-commit-input"
              rows={3}
              aria-label="PR 描述"
              placeholder="可选：填写变更摘要与测试说明"
              disabled={busy}
              value={form.prBody}
              onChange={(e) => patchForm({ prBody: e.target.value })}
            />
            <label className="git-commit-feedback">
              <input
                type="checkbox"
                checked={form.prDraft}
                disabled={busy}
                onChange={(e) => patchForm({ prDraft: e.target.checked })}
              />
              创建为草稿 PR（Draft）
            </label>
            <label className="git-commit-feedback">
              <input
                type="checkbox"
                checked={form.confirmed}
                disabled={busy}
                onChange={(e) => patchForm({ confirmed: e.target.checked })}
              />
              我确认基于当前分支创建 Pull Request
            </label>
            <div className="git-commit-foot">
              <ActionButton size="xs" variant="ghost" label="取消" disabled={busy} onClick={onClose} />
              <ActionButton
                size="xs"
                variant="primary"
                label={busy ? '创建中…' : '确认创建 PR'}
                isLoading={busy}
                disabled={!canSubmit || !form.prTitle.trim()}
                onClick={() => void runCreatePr()}
              />
            </div>
          </>
        )}
      </div>
    </div>
  );
});
