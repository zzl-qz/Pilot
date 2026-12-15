import { useStore } from '../../store.js';
import { classifyApprovalRisk } from '../../lib/attention.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';

export interface ConnectionBannerModel {
  kind: 'unauthorized' | 'error';
  badge: string;
  title: string;
  detail: string;
  actionLabel: string;
  dismissible: boolean;
}

export function resolveConnectionBannerModel(input: {
  unauthorized: string;
  connStatus: string;
  connText: string;
  syncError: string;
  reconnectAttempt: number;
}): ConnectionBannerModel | null {
  const unauthorized = (input.unauthorized || '').trim();
  if (unauthorized) {
    return {
      kind: 'unauthorized',
      badge: '401 未授权',
      title: '访问认证已失效',
      detail: unauthorized,
      actionLabel: '重新认证并刷新',
      dismissible: true
    };
  }
  if (input.connStatus === 'error') {
    const fallbackDetail = input.reconnectAttempt > 0
      ? `第 ${input.reconnectAttempt} 次重连尝试中，恢复后会自动续订事件流。`
      : '实时事件流连接中断，可等待自动重连或手动恢复。';
    return {
      kind: 'error',
      badge: '连接异常',
      title: input.connText || '事件流已断开',
      detail: input.syncError || fallbackDetail,
      actionLabel: '立即重连',
      dismissible: false
    };
  }
  if ((input.syncError || '').trim()) {
    return {
      kind: 'error',
      badge: '同步异常',
      title: '工作台数据同步失败',
      detail: input.syncError.trim(),
      actionLabel: '重试同步',
      dismissible: false
    };
  }
  return null;
}

/** HTTP 401 认证失效 / SSE 断线重连横幅：只订阅标量切片。 */
export function ConnectionBanner() {
  const unauthorized = useStore((state) => state.ui.unauthorized);
  const connStatus = useStore((state) => state.ui.connection.status);
  const connText = useStore((state) => state.ui.connection.text);
  const syncError = useStore((state) => state.ui.syncError);
  const reconnectAttempt = useStore((state) => state._reconnectAttempt || 0);
  const model = resolveConnectionBannerModel({
    unauthorized,
    connStatus,
    connText,
    syncError,
    reconnectAttempt
  });
  if (!model) return null;

  const handlePrimaryAction = () => {
    if (model.kind === 'unauthorized') {
      if (typeof window !== 'undefined' && typeof window.location?.reload === 'function') {
        window.location.reload();
        return;
      }
    }
    void useStore.getState().refreshWorkbench({ full: true, reconnect: true });
  };

  return (
    <section
      id="connection-banner"
      className={`connection-banner is-${model.kind}`}
      role={model.kind === 'unauthorized' ? 'alert' : 'status'}
      aria-live={model.kind === 'unauthorized' ? 'assertive' : 'polite'}
    >
      <div className="connection-banner-copy">
        <StatusPill
          tone={model.kind === 'unauthorized' ? 'danger' : 'warn'}
          size="sm"
          className="connection-banner-badge"
        >
          {model.badge}
        </StatusPill>
        <strong className="connection-banner-title">{model.title}</strong>
        <span className="connection-banner-detail">{model.detail}</span>
      </div>
      <div className="connection-banner-actions">
        <ActionButton
          id="connection-banner-retry"
          size="xs"
          variant={model.kind === 'unauthorized' ? 'danger' : 'secondary'}
          label={model.actionLabel}
          onClick={handlePrimaryAction}
        />
        {model.dismissible && (
          <IconActionButton
            id="connection-banner-dismiss"
            size="xs"
            variant="ghost"
            label="暂不提示"
            icon={<Icon name="close" />}
            onClick={() => useStore.getState().clearUnauthorized()}
          />
        )}
      </div>
    </section>
  );
}

const NOTICE_TONE_ICON: Record<string, string> = {
  success: 'checkCircle',
  warn: 'alertTriangle',
  error: 'alertCircle',
  info: 'info'
};

/** 主区顶部的即时通知条：语义状态图标、悬停/聚焦暂停倒计时，且不顶动主区布局。 */
export function NoticeBanner() {
  const noticeText = useStore((state) => state.ui.notice?.text ?? null);
  const noticeActionLabel = useStore((state) => state.ui.notice?.actionLabel ?? null);
  const noticeTone = useStore((state) => state.ui.notice?.tone ?? 'info');
  if (!noticeText) return null;
  const isError = noticeTone === 'error';
  const iconName = NOTICE_TONE_ICON[noticeTone] || 'info';
  return (
    <div
      id="notice"
      className="notice"
      data-tone={noticeTone}
      role={isError ? 'alert' : 'status'}
      aria-live={isError ? 'assertive' : 'polite'}
      onMouseEnter={() => useStore.getState().pauseNotice()}
      onMouseLeave={() => useStore.getState().resumeNotice()}
      onFocus={() => useStore.getState().pauseNotice()}
      onBlur={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget as Node | null)) {
          useStore.getState().resumeNotice();
        }
      }}
    >
      <span className="notice-icon" aria-hidden="true">
        <Icon name={iconName} />
      </span>
      <span id="notice-text">{noticeText}</span>
      {noticeActionLabel && (
        <ActionButton
          size="xs"
          variant="subtle"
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
