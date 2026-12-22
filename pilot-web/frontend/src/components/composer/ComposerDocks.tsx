import { latestRunResult } from '../../lib/events.js';
import { isInspectorTabVisible } from '../../lib/navigation.js';
import { useStore } from '../../store.js';
import { ApprovalDock } from './ApprovalDock.js';
import { BrowserControlDock, BrowserHandoffDock } from './BrowserHandoffDock.js';
import { ComposerChangesStrip } from './ChangesStripDock.js';
import { QuestionDock } from './QuestionDock.js';
import { AgentDock, ResumeBar } from './ResumeAndAgentDock.js';

export type BlockingDockKind = 'approval' | 'question' | 'handoff' | 'resume';

export {
  AgentDock,
  ApprovalDock,
  BrowserControlDock,
  BrowserHandoffDock,
  ComposerChangesStrip,
  QuestionDock,
  ResumeBar
};

export function ComposerTopDocks({ activeKind }: { activeKind?: BlockingDockKind | null }) {
  const priorityKind = useStore((state): BlockingDockKind | null => {
    if (Object.keys(state.pendingApprovals || {}).length > 0) return 'approval';
    if (Object.keys(state.pendingQuestions || {}).length > 0) return 'question';
    const browserOpen = isInspectorTabVisible(state.ui, 'browser');
    if (!browserOpen && (state.ui.mirror.handoffs?.length || 0) > 0) return 'handoff';
    if (!state.running) {
      if (state.lastOutcome === 'NEED_INPUT') return 'resume';
      const latest = latestRunResult(state.thread?.rows);
      if (latest?.resumable && !latest.continued) return 'resume';
    }
    return null;
  });

  const shown = activeKind ?? priorityKind;
  if (shown === 'approval') return <ApprovalDock />;
  if (shown === 'question') return <QuestionDock />;
  if (shown === 'handoff') return <BrowserHandoffDock />;
  if (shown === 'resume') return <ResumeBar />;
  return null;
}
