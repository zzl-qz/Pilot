import { useState } from 'react';
import { ActionButton } from '../../ui/ActionButton.js';

/** 独立持有审阅反馈输入状态，键入文字时不会触发 4,000 行 diff 重渲染。 */
export function DiffReviewFeedback({ onAdd, onSend, onCancel }: {
  onAdd: (feedback: string) => void;
  onSend: (feedback: string) => void;
  onCancel: () => void;
}) {
  const [feedback, setFeedback] = useState('');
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
      <label>
        对选中代码的意见
        <textarea
          aria-label="审阅意见"
          value={feedback}
          onChange={(event) => setFeedback(event.target.value)}
          placeholder="描述需要调整的地方"
          rows={2}
        />
      </label>
      <ActionButton size="sm" variant="secondary" label="引用到输入框" onClick={() => onAdd(feedback)} />
      <ActionButton size="sm" variant="primary" label="直接发送修改" onClick={() => onSend(feedback)} />
      <ActionButton size="sm" variant="ghost" label="取消选择" onClick={onCancel} />
    </div>
  );
}
