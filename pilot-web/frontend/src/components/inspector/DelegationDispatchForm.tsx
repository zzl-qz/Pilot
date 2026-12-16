import { useState, type FormEvent } from 'react';
import type {
  CoordinationSessionView,
  DispatchSessionDelegationInput
} from '../../types/coordination.js';
import { ActionButton } from '../ui/ActionButton.js';
import { SelectField } from '../ui/SelectField.js';

interface DelegationDispatchFormProps {
  currentSessionId: string | null;
  availableSessions: readonly CoordinationSessionView[];
  disabled?: boolean;
  submitting?: boolean;
  error?: string;
  onSubmit: (input: DispatchSessionDelegationInput) => Promise<boolean> | boolean;
  onClose: () => void;
}

interface DelegationDispatchDraft {
  title: string;
  objective: string;
  acceptanceCriteria: string;
  workerSessionId: string;
  isolatedWorktree: boolean;
  autoRetry: boolean;
}

export function buildDispatchDelegationInput(draft: DelegationDispatchDraft): DispatchSessionDelegationInput | null {
  const title = draft.title.trim();
  const objective = draft.objective.trim();
  if (!title || !objective) return null;
  const acceptanceCriteria = draft.acceptanceCriteria.trim();
  const workerSessionId = draft.workerSessionId.trim();
  return {
    title,
    objective,
    ...(acceptanceCriteria ? { acceptanceCriteria } : {}),
    ...(workerSessionId ? { workerSessionId } : {}),
    isolatedWorktree: draft.isolatedWorktree,
    autoRetry: draft.autoRetry
  };
}

/**
 * 派发子会话任务的可折叠表单：支持新建可见子会话或复用同工作区已有会话，并配置 Worktree 隔离与崩溃自动重试。
 */
export function DelegationDispatchForm({
  currentSessionId,
  availableSessions,
  disabled = false,
  submitting = false,
  error = '',
  onSubmit,
  onClose
}: DelegationDispatchFormProps) {
  const [title, setTitle] = useState('');
  const [objective, setObjective] = useState('');
  const [acceptanceCriteria, setAcceptanceCriteria] = useState('');
  const [workerSessionId, setWorkerSessionId] = useState('');
  const [isolatedWorktree, setIsolatedWorktree] = useState(false);
  const [autoRetry, setAutoRetry] = useState(true);
  const [localError, setLocalError] = useState('');

  const peerOptions = availableSessions
    .filter((item) => item.sessionId && item.sessionId !== currentSessionId && !item.archived)
    .map((item) => ({
      value: item.sessionId,
      label: item.title || item.sessionId
    }));

  const targetOptions = [
    { value: '', label: '自动新建可见子会话' },
    ...peerOptions
  ];

  const handleSubmit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (disabled || submitting) return;
    const payload = buildDispatchDelegationInput({
      title,
      objective,
      acceptanceCriteria,
      workerSessionId,
      isolatedWorktree,
      autoRetry
    });
    if (!payload) {
      setLocalError('请填写任务标题和目标说明');
      return;
    }
    setLocalError('');
    const ok = await onSubmit(payload);
    if (ok) {
      setTitle('');
      setObjective('');
      setAcceptanceCriteria('');
      setWorkerSessionId('');
      setIsolatedWorktree(false);
      setAutoRetry(true);
    }
  };

  const shownError = localError || error;
  const canSubmit = !disabled && !submitting && Boolean(title.trim()) && Boolean(objective.trim());

  return (
    <form
      className="delegation-dispatch-form"
      data-testid="delegation-dispatch-form"
      onSubmit={(event) => void handleSubmit(event)}
      onKeyDown={(event) => {
        if (event.key !== 'Escape') return;
        event.stopPropagation();
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        event.preventDefault();
        onClose();
      }}
    >
      <div className="delegation-dispatch-head">
        <h4>派发子会话任务</h4>
        <ActionButton size="xs" variant="ghost" label="收起" disabled={submitting} onClick={onClose} />
      </div>

      <label className="delegation-field">
        <span className="delegation-field-label">任务标题</span>
        <input
          className="overview-input"
          name="title"
          aria-label="任务标题"
          value={title}
          disabled={disabled || submitting}
          onChange={(event) => {
            setTitle(event.target.value);
            if (localError) setLocalError('');
          }}
          placeholder="例如：补齐支付模块单元测试"
        />
      </label>

      <label className="delegation-field">
        <span className="delegation-field-label">目标说明</span>
        <textarea
          className="overview-input delegation-textarea"
          name="objective"
          aria-label="目标说明"
          rows={3}
          value={objective}
          disabled={disabled || submitting}
          onChange={(event) => {
            setObjective(event.target.value);
            if (localError) setLocalError('');
          }}
          placeholder="清晰描述需要子会话完成的目标、边界与交付物"
        />
      </label>

      <label className="delegation-field">
        <span className="delegation-field-label">验收标准（可选）</span>
        <input
          className="overview-input"
          name="acceptanceCriteria"
          aria-label="验收标准"
          value={acceptanceCriteria}
          disabled={disabled || submitting}
          onChange={(event) => setAcceptanceCriteria(event.target.value)}
          placeholder="例如：单测全绿且无新增质量门禁违例"
        />
      </label>

      <SelectField
        id="delegation-target-session"
        label="目标会话"
        size="sm"
        value={workerSessionId}
        disabled={disabled || submitting}
        options={targetOptions}
        onChange={(event) => setWorkerSessionId(event.target.value)}
      />

      <div className="delegation-dispatch-checkboxes">
        <label className="delegation-checkbox-label">
          <input
            type="checkbox"
            checked={isolatedWorktree}
            disabled={disabled || submitting}
            onChange={(event) => setIsolatedWorktree(event.target.checked)}
          />
          <span>独立 Worktree 分支隔离</span>
        </label>
        <label className="delegation-checkbox-label">
          <input
            type="checkbox"
            checked={autoRetry}
            disabled={disabled || submitting}
            onChange={(event) => setAutoRetry(event.target.checked)}
          />
          <span>崩溃自动重试</span>
        </label>
      </div>

      {shownError && (
        <p className="overview-error" role="alert">{shownError}</p>
      )}

      <div className="overview-form-actions">
        <ActionButton size="xs" variant="ghost" label="取消" disabled={submitting} onClick={onClose} />
        <ActionButton
          type="submit"
          size="xs"
          variant="primary"
          label="派发任务"
          loading={submitting}
          loadingLabel="派发中…"
          disabled={!canSubmit}
        />
      </div>
    </form>
  );
}
