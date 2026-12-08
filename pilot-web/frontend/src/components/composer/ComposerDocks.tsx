import { ApprovalDock } from './ApprovalDock.js';
import { BrowserControlDock, BrowserHandoffDock } from './BrowserHandoffDock.js';
import { ComposerChangesStrip } from './ChangesStripDock.js';
import { QuestionDock } from './QuestionDock.js';
import { AgentDock, ResumeBar } from './ResumeAndAgentDock.js';

export {
  AgentDock,
  ApprovalDock,
  BrowserControlDock,
  BrowserHandoffDock,
  ComposerChangesStrip,
  QuestionDock,
  ResumeBar
};

export function ComposerTopDocks() {
  return (
    <>
      <ApprovalDock />
      <QuestionDock />
      <BrowserControlDock />
      <BrowserHandoffDock />
      <ResumeBar />
    </>
  );
}
