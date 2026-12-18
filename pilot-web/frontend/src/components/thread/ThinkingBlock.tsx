import { memo, useEffect, useState } from 'react';
import type { Thinking } from '../../types/thread.js';
import { formatReasoningMarkdown, summarizeThoughtPreview } from '../../lib/inline-thoughts.js';
import { useStore } from '../../store.js';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { ProcessChevron, elapsedSeconds, useSecondTick } from './process-helpers.js';
import { ProcessScrollViewport } from './ProcessScrollViewport.js';

/** 思考块：实时思考时附带 1-2 行清爽标题预览与克制流光；完成后自动收起为单行耗时摘要，展开呈 Markdown 排版正文。 */
export const ThinkingBlock = memo(function ThinkingBlock({ thinking }: { thinking: Thinking }) {
  const threadDensity = useStore((state) => state.ui.threadDensity || 'normal');
  const [open, setOpen] = useState(() => threadDensity !== 'normal');
  useEffect(() => {
    setOpen(threadDensity !== 'normal');
  }, [threadDensity]);
  const live = Boolean(thinking.live);
  useSecondTick(live);
  const formattedText = formatReasoningMarkdown(thinking.text);
  if (!live && !formattedText.trim()) return null;
  const seconds = elapsedSeconds(thinking.startedAt, thinking.finishedAt);
  const hasDuration = thinking.startedAt != null && (live || thinking.finishedAt != null) && seconds >= 1;
  const duration = hasDuration ? ` ${seconds}s` : '';
  const action = thinking.action ? ` · ${thinking.action}` : '';
  const liveSnippet = live && !open ? summarizeThoughtPreview(formattedText, true) : '';
  return (
    <div className="process-live-shell">
      <details
        className={`think-block${live ? ' is-live' : ''}`}
        open={open}
        onToggle={(event) => setOpen(event.currentTarget.open)}
      >
        <summary aria-expanded={open}>
          <span className={`think-state-dot${live ? ' is-live' : ''}`} aria-hidden="true" />
          <span className={`think-summary-text tabular-nums${live ? ' pilot-shimmer process-live-shimmer' : ''}`}>
            {live ? `思考中${duration}${action}` : `已思考${duration}`}
          </span>
          <span className="process-chevron" aria-hidden="true"><ProcessChevron /></span>
        </summary>
        {/* 思考正文只在展开后挂载，收起的历史回合不留正文节点。 */}
        {open && (
          <ProcessScrollViewport
            active
            className="think-body"
            autoFollow={live}
            followKey={formattedText.length}
            tabIndex={0}
          >
            <MarkdownBody text={formattedText} streaming={live} />
          </ProcessScrollViewport>
        )}
      </details>
      {liveSnippet && (
        <p className="think-live-snippet" aria-hidden="true">{liveSnippet}</p>
      )}
    </div>
  );
}, (prev, next) => prev.thinking === next.thinking
  || (prev.thinking.text === next.thinking.text
    && Boolean(prev.thinking.live) === Boolean(next.thinking.live)
    && prev.thinking.action === next.thinking.action
    && prev.thinking.startedAt === next.thinking.startedAt
    && prev.thinking.finishedAt === next.thinking.finishedAt));
