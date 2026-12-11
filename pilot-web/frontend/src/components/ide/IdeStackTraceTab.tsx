import { useEffect, useMemo, useState } from 'react';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, EmptyState, StatusPill } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import {
  analyzeStacktraceRich,
  buildStacktraceFallbackPrompt,
  type RichStacktraceAnalysis,
  type RichStacktraceFrame
} from './ide-helpers.js';

interface IdeStackTraceTabProps {
  sessionId: string | null;
  workspace: string;
  seededText?: string;
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

/** 复刻 JetBrains「Analyze Stack Trace」：粘贴外部/生产异常堆栈，拆分项目帧与外部框架帧，支持直跳源码与带上下文 AI 根因诊断。 */
export function IdeStackTraceTab({
  sessionId,
  workspace,
  seededText,
  onSendToChat
}: IdeStackTraceTabProps) {
  const storeAnalysis = useIdeStore((s) => s.stacktraceAnalysis);

  const [rawText, setRawText] = useState(seededText || '');
  const [richAnalysis, setRichAnalysis] = useState<RichStacktraceAnalysis | null>(null);
  const [analyzing, setAnalyzing] = useState(false);
  const [sendingAi, setSendingAi] = useState(false);
  const [error, setError] = useState('');
  const [showExternal, setShowExternal] = useState(false);

  useEffect(() => {
    setRichAnalysis(null);
    setError('');
  }, [sessionId]);

  useEffect(() => {
    if (seededText && seededText.trim()) {
      setRawText(seededText);
    }
  }, [seededText]);

  // 合并本地富解析结果与 ideStore 中缓存的堆栈结果
  const effectiveAnalysis = useMemo<RichStacktraceAnalysis | null>(() => {
    if (richAnalysis) return richAnalysis;
    if (!storeAnalysis) return null;
    const frames: RichStacktraceFrame[] = storeAnalysis.frames.map((frame) => ({
      raw: frame.raw,
      path: frame.path,
      line: frame.line,
      column: frame.column,
      symbol: frame.symbol,
      inWorkspace: frame.inWorkspace,
      rootCause: false
    }));
    const summary = storeAnalysis.summary || '';
    return {
      language: 'unknown',
      summary,
      causes: summary ? [summary] : [],
      frames,
      inProjectCount: frames.filter((f) => f.inWorkspace).length,
      snippets: [],
      aiPrompt: buildStacktraceFallbackPrompt(summary, frames, rawText)
    };
  }, [richAnalysis, storeAnalysis, rawText]);

  const { projectFrames, externalFrames } = useMemo(() => {
    const project: RichStacktraceFrame[] = [];
    const external: RichStacktraceFrame[] = [];
    for (const frame of effectiveAnalysis?.frames ?? []) {
      if (frame.inWorkspace && frame.path) project.push(frame);
      else external.push(frame);
    }
    return { projectFrames: project, externalFrames: external };
  }, [effectiveAnalysis]);

  const handleAnalyze = async (sourceText?: string) => {
    const text = (sourceText ?? rawText).trim();
    if (!sessionId) {
      setError('当前尚无活跃会话，请先建立会话绑定工作区。');
      return;
    }
    if (!text) {
      setError('请先粘贴需要解析的异常堆栈文本。');
      return;
    }
    setAnalyzing(true);
    setError('');
    try {
      const result = await analyzeStacktraceRich(sessionId, text);
      setRichAnalysis(result);
      setShowExternal(result.inProjectCount === 0);
    } catch (err) {
      setError(errorInfo(err).message || '解析堆栈失败，请稍后重试');
    } finally {
      setAnalyzing(false);
    }
  };

  const handlePasteFromClipboard = async () => {
    if (typeof navigator === 'undefined' || !navigator.clipboard?.readText) {
      setError('当前浏览器环境不支持自动读取剪贴板，请直接在下方文本框按 Ctrl/⌘+V 粘贴。');
      return;
    }
    try {
      const clip = await navigator.clipboard.readText();
      if (!clip.trim()) {
        setError('剪贴板中没有可解析的文本内容。');
        return;
      }
      setError('');
      setRawText(clip);
      if (sessionId) await handleAnalyze(clip);
    } catch (err) {
      setError(`读取剪贴板被拒绝（${errorInfo(err).message || '无权限'}），请直接在下方文本框手动粘贴。`);
    }
  };

  const handleJumpToFrame = (frame: RichStacktraceFrame) => {
    if (!frame.path) return;
    void useIdeStore.getState().openFile(sessionId, workspace, frame.path, {
      line: frame.line ?? 1,
      column: frame.column
    });
  };

  const handleSendAi = async () => {
    if (!effectiveAnalysis || !onSendToChat || sendingAi) return;
    setSendingAi(true);
    try {
      const prompt = effectiveAnalysis.aiPrompt || buildStacktraceFallbackPrompt(
        effectiveAnalysis.summary,
        effectiveAnalysis.frames,
        rawText
      );
      await onSendToChat(prompt);
    } finally {
      setSendingAi(false);
    }
  };

  return (
    <div className="ide-stacktrace-tab" aria-label="堆栈分析面板">
      <div className="ide-stacktrace-input-col">
        <div className="ide-stacktrace-head">
          <span>粘贴外部 / 生产环境报错堆栈</span>
          <div className="ide-stacktrace-head-actions">
            <ActionButton size="xs" variant="ghost" onClick={() => { void handlePasteFromClipboard(); }}>
              粘贴剪贴板
            </ActionButton>
            <ActionButton
              size="xs"
              variant="ghost"
              disabled={!rawText && !effectiveAnalysis}
              onClick={() => {
                setRawText('');
                setRichAnalysis(null);
                setError('');
                useIdeStore.setState({ stacktraceAnalysis: null });
              }}
            >
              清空
            </ActionButton>
            <ActionButton
              id="ide-stacktrace-analyze-btn"
              size="xs"
              variant="primary"
              disabled={!sessionId || !rawText.trim() || analyzing}
              onClick={() => { void handleAnalyze(); }}
            >
              {analyzing ? '解析中…' : '解析堆栈'}
            </ActionButton>
          </div>
        </div>
        <textarea
          id="ide-stacktrace-textarea"
          className="ide-stacktrace-textarea"
          value={rawText}
          placeholder="支持 Java、Node.js/TypeScript/Vite、Python、Go、Rust、Maven 与 tsc 报错日志；按 Cmd/Ctrl+Enter 快速解析…"
          aria-label="异常堆栈文本输入框"
          onChange={(e) => setRawText(e.target.value)}
          onKeyDown={(event) => {
            if (isImeComposing(event)) return;
            if ((event.metaKey || event.ctrlKey) && event.key === 'Enter' && rawText.trim()) {
              event.preventDefault();
              void handleAnalyze();
            }
          }}
        />
        {error && <div className="ide-inline-error" role="alert">{error}</div>}
      </div>

      <div className="ide-stacktrace-result-col">
        {!effectiveAnalysis ? (
          <EmptyState
            title="JetBrains 风格智能堆栈分析"
            description="在左侧粘贴线上或终端异常堆栈，系统将自动映射项目源码帧（高亮可点击直跳）、折叠框架帧，并提取核心源码交由 Pilot Agent 定位根因。"
          />
        ) : (
          <div className="ide-stacktrace-result-scroll">
            <div className="ide-stacktrace-summary">
              <div className="ide-stacktrace-summary-head">
                <div className="ide-stacktrace-summary-badges">
                  {effectiveAnalysis.language && effectiveAnalysis.language !== 'unknown' && (
                    <StatusPill tone="info" mono size="sm">{effectiveAnalysis.language}</StatusPill>
                  )}
                  <StatusPill tone="ok" mono size="sm">项目帧 {projectFrames.length}</StatusPill>
                  <StatusPill tone="neutral" mono size="sm">外部帧 {externalFrames.length}</StatusPill>
                </div>
                <ActionButton
                  id="ide-stacktrace-ai-fix"
                  size="xs"
                  variant="primary"
                  disabled={sendingAi}
                  icon={<IdeIcon name="sparkle" />}
                  title="连同解析出的项目源码上下文直接交由 Pilot Agent 定位根因并给出修复方案"
                  onClick={() => { void handleSendAi(); }}
                >
                  {sendingAi ? '发送中…' : '带源码上下文交由 AI 定位修复'}
                </ActionButton>
              </div>
              {effectiveAnalysis.summary && (
                <div className="ide-stacktrace-headline">{effectiveAnalysis.summary}</div>
              )}
              {effectiveAnalysis.causes.length > 1 && (
                <ul className="ide-stacktrace-causes">
                  {effectiveAnalysis.causes.map((cause, idx) => (
                    <li key={`${idx}:${cause.slice(0, 24)}`}>{cause}</li>
                  ))}
                </ul>
              )}
            </div>

            <div className="ide-stacktrace-section">
              <div className="ide-debug-sublabel">项目源码帧（点击直跳源码行）</div>
              {projectFrames.length === 0 ? (
                <div className="ide-debug-note">未匹配到当前工作区源码帧，可展开下方外部帧或直接交由 AI 诊断。</div>
              ) : (
                <div className="ide-stacktrace-frames">
                  {projectFrames.map((frame, idx) => (
                    <ActionButton
                      key={`proj:${frame.path}:${frame.line ?? 0}:${idx}`}
                      size="xs"
                      variant="ghost"
                      className={`ide-st-frame is-project${frame.rootCause ? ' is-root-cause' : ''}`}
                      title={`打开 ${frame.path}:${frame.line ?? 1}`}
                      onClick={() => handleJumpToFrame(frame)}
                    >
                      <span className="ide-st-frame-main">
                        {frame.rootCause && <StatusPill tone="danger" size="sm">根因</StatusPill>}
                        <span className="ide-st-frame-sym">{frame.symbol || frame.raw}</span>
                      </span>
                      <span className="ide-st-frame-loc">
                        {frame.path}{frame.line ? `:${frame.line}` : ''}
                      </span>
                    </ActionButton>
                  ))}
                </div>
              )}
            </div>

            {externalFrames.length > 0 && (
              <div className="ide-stacktrace-section">
                <ActionButton
                  size="xs"
                  variant="ghost"
                  className="ide-st-ext-toggle"
                  icon={<Icon name="chevron" className={`ide-tree-caret${showExternal ? ' is-open' : ''}`} />}
                  onClick={() => setShowExternal((prev) => !prev)}
                >
                  {showExternal ? '收起' : '展开'}外部框架帧 ({externalFrames.length})
                </ActionButton>
                {showExternal && (
                  <div className="ide-stacktrace-ext-list">
                    {externalFrames.map((frame, idx) => (
                      <div key={`ext:${idx}`} className="ide-st-ext-line">
                        {frame.raw}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}
