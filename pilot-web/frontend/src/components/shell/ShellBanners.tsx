import { useStore } from '../../store.js';
import { classifyApprovalRisk } from '../../lib/attention.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';

/** 主区顶部的即时通知条：使用纯标量订阅隔离 store 变化。 */
export function NoticeBanner() {
  const noticeText = useStore((state) => state.ui.notice?.text ?? null);
  const noticeActionLabel = useStore((state) => state.ui.notice?.actionLabel ?? null);
  if (!noticeText) return null;
  return (
    <div id="notice" className="notice" role="status">
      <span id="notice-text">{noticeText}</span>
      {noticeActionLabel && (
        <ActionButton
          size="xs"
          variant="ghost"
          className="notice-action"
          label={noticeActionLabel}
          onClick={() => useStore.getState().runNoticeAction()}
        />
      )}
      <IconActionButton
        id="notice-close"
        size="xs"
        variant="ghost"
        className="notice-close"
        label="关闭通知"
        icon={<Icon name="close" />}
        onClick={() => useStore.getState().hideNotice()}
      />
    </div>
  );
}

/** 其他后台会话的待批准 / 待选择提醒条。 */
export function BackgroundAttentionBar() {
  const activeSessionId = useStore((state) => state.sessionId);
  const approvals = useStore((state) => state.globalPendingApprovals);
  const questions = useStore((state) => state.globalPendingQuestions);
  const otherApprovals = (approvals || []).filter((item) => item.sessionId && item.sessionId !== activeSessionId);
  const otherQuestions = (questions || []).filter((item) => item.sessionId && item.sessionId !== activeSessionId);
  if (!otherApprovals.length && !otherQuestions.length) return null;

  const items = [
    ...otherApprovals.map((item) => {
      const risk = classifyApprovalRisk(item.toolName, item.argsSummary, item.structuredArgs);
      return {
        kind: 'approval' as const,
        callId: item.callId,
        sessionId: item.sessionId,
        sessionTitle: item.sessionTitle || '其他会话',
        summary: risk.summary || item.argsSummary || risk.category,
        label: `待批准 · ${risk.category}`,
        highRisk: risk.highRisk
      };
    }),
    ...otherQuestions.map((item) => ({
      kind: 'question' as const,
      callId: item.callId,
      sessionId: item.sessionId,
      sessionTitle: item.sessionTitle || '其他会话',
      summary: item.question,
      label: '等待选择',
      highRisk: false
    }))
  ];
  const first = items[0];

  return (
    <section
      id="bg-attention-bar"
      className={`bg-attention-bar${first.highRisk ? ' is-high-risk' : ''}`}
      role="region"
      aria-label="其他会话等待处理"
    >
      <div className="bg-attention-info">
        <StatusPill
          tone={first.highRisk ? 'danger' : 'info'}
          size="sm"
          className="bg-attention-tag tabular-nums"
        >
          {first.label}{items.length > 1 ? ` · 共 ${items.length} 项` : ''}
        </StatusPill>
        <span className="bg-attention-title">{first.sessionTitle}：</span>
        <span className="bg-attention-summary">{first.summary}</span>
      </div>
      <div className="bg-attention-actions">
        {first.kind === 'approval' && (
          <>
            <ActionButton
              size="xs"
              variant="ghost"
              label="拒绝"
              onClick={() => void useStore.getState().resolveApproval(first.callId, false, first.sessionId)}
            />
            <ActionButton
              size="xs"
              variant="primary"
              label="批准"
              onClick={() => void useStore.getState().resolveApproval(first.callId, true, first.sessionId)}
            />
          </>
        )}
        <ActionButton
          size="xs"
          variant="ghost"
          label="前往处理"
          onClick={() => void useStore.getState().activate(first.sessionId)}
        />
      </div>
    </section>
  );
}
