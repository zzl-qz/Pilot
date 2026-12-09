import { useEffect, useRef, useState } from 'react';
import { shortcut } from '../../../lib/interaction.js';
import { ActionButton } from '../../ui/ActionButton.js';

/** 独立持有审阅反馈输入状态，键入文字时不会触发 4,000 行 diff 重渲染。 */
export function DiffReviewFeedback({ selectionLabel, onAdd, onSend, onCancel }: {
  selectionLabel: string;
  onAdd: (feedback: string) => void;
  onSend: (feedback: string) => void;
  onCancel: () => void;
}) {
  const [feedback, setFeedback] = useState('');
  const inputRef = useRef<HTMLTextAreaElement>(null);

  useEffect(() => {
    inputRef.current?.focus();
  }, []);

  return (
    <div
      className="review-feedback"
      onKeyDown={(event) => {
        if (!event.nativeEvent?.isComposing && event.keyCode !== 229 && event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          onCancel();
        }
      }}
    >
      <div className="review-feedback-head">
        <span className="review-feedback-range">{selectionLabel} · 添加审阅意见</span>
        <ActionButton size="xs" variant="ghost" label="取消选择" onClick={onCancel} />
      </div>
      <textarea
        ref={inputRef}
        aria-label="审阅意见"
        value={feedback}
        onChange={(event) => setFeedback(event.target.value)}
        onKeyDown={(event) => {
          if (!event.nativeEvent?.isComposing && event.keyCode !== 229 && (event.metaKey || event.ctrlKey) && event.key === 'Enter') {
            event.preventDefault();
            onSend(feedback);
          }
        }}
        placeholder={`描述需要调整的逻辑或命名（${shortcut('Enter')} 直接发送）…`}
        rows={2}
      />
      <div className="review-feedback-actions">
        <ActionButton size="xs" variant="secondary" label="引用到输入框" onClick={() => onAdd(feedback)} />
        <ActionButton size="xs" variant="primary" label="直接发送修改" onClick={() => onSend(feedback)} />
      </div>
    </div>
  );
}
