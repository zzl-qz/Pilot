// 已遵守 Clean Code 规范版本：v1.0
import type { PetMood, PetView } from '../lib/pet-companion.js';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';

export const DORO_STRIP: Record<PetMood, string> = {
  idle: '/pet/doro-idle.webp',
  thinking: '/pet/doro-thinking.webp',
  working: '/pet/doro-working.webp',
  waiting: '/pet/doro-waiting.webp',
  error: '/pet/doro-error.webp',
  done: '/pet/doro-done.webp',
  offline: '/pet/doro-offline.webp'
};

function DoroAlertSign() {
  return (
    <svg className="pet-sign pet-sign-alert" viewBox="0 0 20 20">
      <circle cx="10" cy="10" r="8.6" fill="#f2b544" />
      <rect x="8.7" y="4.6" width="2.6" height="6.6" rx="1.3" fill="#3a2600" />
      <circle cx="10" cy="14.6" r="1.5" fill="#3a2600" />
    </svg>
  );
}

function DoroThinkingSign() {
  return (
    <svg className="pet-sign pet-sign-dots" viewBox="0 0 24 16">
      <circle cx="4" cy="11" r="2.4" fill="#c9a8d6" />
      <circle cx="12" cy="7" r="3" fill="#c9a8d6" />
      <circle cx="20" cy="3" r="3.4" fill="#c9a8d6" />
    </svg>
  );
}

function DoroSweatSign() {
  return (
    <svg className="pet-sign pet-sign-sweat" viewBox="0 0 12 16">
      <path
        d="M6 0 C9 6 11 9 11 11.4 C11 14 8.9 16 6 16 C3.1 16 1 14 1 11.4 C1 9 3 6 6 0 Z"
        fill="#9fd0f5"
      />
    </svg>
  );
}

function DoroMoodSign({ mood }: { readonly mood: PetMood }) {
  if (mood === 'waiting') return <DoroAlertSign />;
  if (mood === 'thinking') return <DoroThinkingSign />;
  if (mood === 'working' || mood === 'offline') return <DoroSweatSign />;
  return null;
}

/**
 * 渲染 Doro 桌宠 8 帧横条精灵、最小化角标圆点、状态符号及摸摸头漂浮爱心。
 *
 * @example
 * <DoroArt mood="idle" minimized={false} patBurst={false} />
 */
export function DoroArt({ mood, minimized, patBurst }: {
  readonly mood: PetMood;
  readonly minimized: boolean;
  readonly patBurst: boolean;
}) {
  return (
    <div className="pet-doro" aria-hidden="true">
      <img className="pet-doro-frame" src={DORO_STRIP[mood]} alt="" draggable={false} />
      {minimized && mood !== 'idle' && <span className={`pet-mini-badge is-${mood}`} />}
      {patBurst && <span className="pet-pat-burst"><Icon name="heart" /></span>}
      <DoroMoodSign mood={mood} />
    </div>
  );
}

function peekToastClass(mood: PetMood, bubbleBelow: boolean, bubbleAlignLeft: boolean): string {
  const belowCls = bubbleBelow ? ' is-below' : '';
  const alignCls = bubbleAlignLeft ? ' is-align-left' : '';
  return `pet-peek-toast is-${mood}${belowCls}${alignCls}`;
}

/**
 * 在关键节点主动弹出的非侵入式单行轻提示条。
 *
 * @example
 * <PetPeekToast view={view} bubbleBelow={false} bubbleAlignLeft={false} onExpand={fn} onDismiss={fn} />
 */
export function PetPeekToast(props: {
  readonly view: PetView;
  readonly bubbleBelow: boolean;
  readonly bubbleAlignLeft: boolean;
  readonly onExpand: () => void;
  readonly onDismiss: () => void;
}) {
  const { view, bubbleBelow, bubbleAlignLeft, onExpand, onDismiss } = props;
  return (
    <div className={peekToastClass(view.mood, bubbleBelow, bubbleAlignLeft)} role="status" aria-live="polite">
      <ActionButton size="xs" variant="ghost" className="pet-peek-trigger"
        label={`${view.label}：${view.detail}，点击展开`} onClick={onExpand}>
        <span className="pet-peek-badge">{view.label}</span>
        <span className="pet-peek-text">{view.detail}</span>
      </ActionButton>
      <IconActionButton size="xs" variant="ghost" className="pet-peek-close"
        label="收起提示" icon={<Icon name="close" />} onClick={onDismiss} />
    </div>
  );
}
