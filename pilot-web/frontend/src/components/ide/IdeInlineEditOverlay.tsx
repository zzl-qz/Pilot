import type { EditorView } from '@codemirror/view';
import { useCallback, useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';

export interface InlineEditTarget {
  from: number; to: number; startLine: number; endLine: number;
  beforeSelection: string; selection: string; afterSelection: string;
}

export function captureInlineEditTarget(view: EditorView): InlineEditTarget {
  const { from, to } = view.state.selection.main;
  const doc = view.state.doc;
  return {
    from, to, startLine: doc.lineAt(from).number, endLine: doc.lineAt(to).number,
    beforeSelection: doc.sliceString(Math.max(0, from - 3200), from),
    selection: doc.sliceString(from, to),
    afterSelection: doc.sliceString(to, Math.min(doc.length, to + 3200))
  };
}
import { formatShortcutSpec, isMacPlatform } from '../../lib/ide/ide-keymap.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { Icon } from '../Icon.js';
import { apiFetch } from '../../api.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import './IdeInlineEditOverlay.css';

interface IdeInlineEditOverlayProps {
  sessionId: string | null;
  filePath: string;
  language: string;
  startLine: number;
  endLine: number;
  beforeSelection: string;
  selection: string;
  afterSelection: string;
  onAccept: (replacement: string) => void;
  onClose: () => void;
}

interface InlineEditResult {
  replacement: string; unifiedDiff: string; addedLines: number; removedLines: number; model: string; latencyMs: number;
}

interface DiffPreviewLine {
  kind: 'hunk' | 'ctx' | 'add' | 'del'; oldLine: number | null; newLine: number | null; sign: string; text: string;
}

interface PresetChip { id: string; label: string; instruction: string }
type OverlayPhase = 'idle' | 'streaming' | 'ready' | 'error';

const PRESET_CHIPS: readonly PresetChip[] = [
  { id: 'concise', label: '更简洁', instruction: '将选中代码重构得更简洁清晰，消除冗余逻辑，保持原有行为不变' },
  { id: 'guards', label: '补边界校验', instruction: '为选中代码补充空值、非法参数与边界条件校验，提升健壮性' },
  { id: 'comments', label: '加中文注释', instruction: '为选中代码补充简明准确的中文注释，说明关键逻辑与边界条件，不改变原有行为' },
  { id: 'types', label: '修类型/异常', instruction: '修复选中代码中的类型问题与异常处理缺陷，避免静默吞错或类型不安全' }
];
const HUNK_RE = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function readJsonStringField(rawText: string, key: string): string | null {
  try {
    const parsed: unknown = JSON.parse(rawText);
    if (isRecord(parsed) && typeof parsed[key] === 'string') return parsed[key];
  } catch (err) {
    console.debug('[ide-inline-edit] non-JSON payload', err);
  }
  return null;
}

function formatRangeBadge(filePath: string, startLine: number, endLine: number, hasSelection: boolean): string {
  const clean = (filePath || '').trim();
  const name = clean ? (clean.split(/[\\/]/).pop() || clean) : 'untitled';
  const safeStart = Math.max(1, Math.trunc(startLine || 1));
  const safeEnd = Math.max(safeStart, Math.trunc(endLine || safeStart));
  if (!hasSelection) return `${name} · 光标第 ${safeStart} 行插入`;
  return safeStart === safeEnd ? `${name} · L${safeStart}` : `${name} · L${safeStart}-L${safeEnd}`;
}

function buildEndpoints(sessionId: string | null): { streamUrl: string; jsonUrl: string } {
  const trimmed = sessionId?.trim() || '';
  const base = trimmed ? `/api/ide/sessions/${encodeURIComponent(trimmed)}/inline-edit` : '/api/ide/inline-edit';
  return { streamUrl: `${base}/stream`, jsonUrl: base };
}

function normalizeResult(raw: unknown): InlineEditResult {
  if (!isRecord(raw)) throw new Error('服务端返回了无效的改写结果');
  return {
    replacement: typeof raw.replacement === 'string' ? raw.replacement : '',
    unifiedDiff: typeof raw.unifiedDiff === 'string' ? raw.unifiedDiff : '',
    addedLines: typeof raw.addedLines === 'number' && Number.isFinite(raw.addedLines) ? raw.addedLines : 0,
    removedLines: typeof raw.removedLines === 'number' && Number.isFinite(raw.removedLines) ? raw.removedLines : 0,
    model: typeof raw.model === 'string' ? raw.model : '',
    latencyMs: typeof raw.latencyMs === 'number' && Number.isFinite(raw.latencyMs) ? raw.latencyMs : 0
  };
}

async function extractErrorMessage(response: Response): Promise<string> {
  const fallback = `请求失败 (HTTP ${response.status})`;
  try {
    const bodyText = await response.text();
    const msg = (readJsonStringField(bodyText, 'message') || readJsonStringField(bodyText, 'detail') || '').trim();
    if (msg) return msg;
  } catch (err) {
    console.debug('[ide-inline-edit] read error body failed', err);
  }
  return fallback;
}

function parseSseBlock(block: string): { event: string; data: string } | null {
  let eventName = 'message';
  const dataParts: string[] = [];
  for (const rawLine of block.split('\n')) {
    if (!rawLine || rawLine.startsWith(':')) continue;
    const colon = rawLine.indexOf(':');
    const field = colon >= 0 ? rawLine.slice(0, colon).trim() : rawLine.trim();
    let value = colon >= 0 ? rawLine.slice(colon + 1) : '';
    if (value.startsWith(' ')) value = value.slice(1);
    if (field === 'event') eventName = value || 'message';
    else if (field === 'data') dataParts.push(value);
  }
  return dataParts.length > 0 ? { event: eventName, data: dataParts.join('\n') } : null;
}

function parseUnifiedDiffLines(unifiedDiff: string, selection: string, replacement: string, startLine: number): DiffPreviewLine[] {
  const safeStart = Math.max(1, Math.trunc(startLine || 1));
  if (unifiedDiff.trim()) {
    const parsed: DiffPreviewLine[] = [];
    let oldNo = safeStart;
    let newNo = safeStart;
    let inHunk = false;
    let hunkCount = 0;
    for (const line of unifiedDiff.replace(/\r\n/g, '\n').split('\n')) {
      if (line.startsWith('diff --git ') || line.startsWith('--- ') || line.startsWith('+++ ')) continue;
      if (line.startsWith('@@')) {
        const match = HUNK_RE.exec(line);
        if (match) { oldNo = Number(match[1]); newNo = Number(match[2]); }
        inHunk = true;
        hunkCount += 1;
        if (hunkCount > 1) parsed.push({ kind: 'hunk', oldLine: null, newLine: null, sign: '@', text: line });
        continue;
      }
      if (!inHunk) continue;
      if (line.startsWith('+')) parsed.push({ kind: 'add', oldLine: null, newLine: newNo++, sign: '+', text: line.slice(1) });
      else if (line.startsWith('-')) parsed.push({ kind: 'del', oldLine: oldNo++, newLine: null, sign: '-', text: line.slice(1) });
      else if (line.startsWith(' ')) parsed.push({ kind: 'ctx', oldLine: oldNo++, newLine: newNo++, sign: ' ', text: line.slice(1) });
    }
    if (parsed.length > 0) return parsed;
  }
  if (replacement === selection) return [];
  const delLines: DiffPreviewLine[] = selection
    ? selection.replace(/\r\n/g, '\n').split('\n').map((text, i) => ({ kind: 'del', oldLine: safeStart + i, newLine: null, sign: '-', text }))
    : [];
  const addLines: DiffPreviewLine[] = replacement
    ? replacement.replace(/\r\n/g, '\n').split('\n').map((text, i) => ({ kind: 'add', oldLine: null, newLine: safeStart + i, sign: '+', text }))
    : [];
  return [...delLines, ...addLines];
}

function postInlineEdit(url: string, body: string, accept: string, signal: AbortSignal): Promise<Response> {
  // 走 apiFetch：令牌轮换后 403 会自动刷新并重放，行内编辑不会因一次过期令牌而静默失败。
  return apiFetch(url, { method: 'POST', credentials: 'same-origin', headers: { 'Content-Type': 'application/json', Accept: accept }, body, signal });
}

async function consumeInlineEditSse(body: ReadableStream<Uint8Array>, onDelta: (chunk: string) => void): Promise<InlineEditResult> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let finalResult: InlineEditResult | null = null;

  const processBlock = (rawBlock: string) => {
    const parsed = parseSseBlock(rawBlock);
    if (!parsed) return;
    if (parsed.event === 'delta') {
      const chunk = readJsonStringField(parsed.data, 'text') ?? parsed.data;
      if (chunk) onDelta(chunk);
      return;
    }
    if (parsed.event === 'done') {
      finalResult = normalizeResult(JSON.parse(parsed.data));
      return;
    }
    if (parsed.event === 'error') {
      const errMsg = (readJsonStringField(parsed.data, 'message') || parsed.data || '').trim() || '行内改写失败，请重试';
      throw new Error(errMsg);
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (value) {
      buffer += decoder.decode(value, { stream: !done }).replace(/\r\n/g, '\n');
      let sep = buffer.indexOf('\n\n');
      while (sep >= 0) {
        processBlock(buffer.slice(0, sep));
        buffer = buffer.slice(sep + 2);
        sep = buffer.indexOf('\n\n');
      }
    }
    if (done) {
      const tail = (buffer + decoder.decode()).trim();
      if (tail) processBlock(tail);
      break;
    }
  }
  if (!finalResult) throw new Error('模型流提前结束，未返回完整改写结果');
  return finalResult;
}

function isModPrimary(event: ReactKeyboardEvent<HTMLElement>): boolean {
  return isMacPlatform() ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey;
}

/** IDE 行内自然语言代码改写浮层（Cmd/Ctrl+K）：流式生成预览、行级 Diff 审阅与一键接受/重试/放弃。 */
export function IdeInlineEditOverlay({
  sessionId, filePath, language, startLine, endLine,
  beforeSelection, selection, afterSelection, onAccept, onClose
}: IdeInlineEditOverlayProps) {
  const [instruction, setInstruction] = useState('');
  const [phase, setPhase] = useState<OverlayPhase>('idle');
  const [streamText, setStreamText] = useState('');
  const [result, setResult] = useState<InlineEditResult | null>(null);
  const [errorMessage, setErrorMessage] = useState('');
  const [stoppedHint, setStoppedHint] = useState('');

  const inputRef = useRef<HTMLInputElement | null>(null);
  const previewRef = useRef<HTMLPreElement | null>(null);
  const abortRef = useRef<AbortController | null>(null);
  const requestSeqRef = useRef(0);

  const hasSelection = selection.length > 0;
  const rangeLabel = useMemo(() => formatRangeBadge(filePath, startLine, endLine, hasSelection), [filePath, startLine, endLine, hasSelection]);
  const modKHint = useMemo(() => formatShortcutSpec('Mod+K'), []);
  const acceptHint = useMemo(() => formatShortcutSpec('Mod+Enter'), []);
  const diffLines = useMemo(
    () => (result ? parseUnifiedDiffLines(result.unifiedDiff, selection, result.replacement, startLine) : []),
    [result, selection, startLine]
  );

  useEffect(() => {
    const raf = typeof requestAnimationFrame === 'function' ? requestAnimationFrame(() => { inputRef.current?.focus(); }) : 0;
    return () => {
      if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf);
      abortRef.current?.abort();
      abortRef.current = null;
    };
  }, []);

  useEffect(() => {
    if (phase === 'streaming' && previewRef.current) previewRef.current.scrollTop = previewRef.current.scrollHeight;
  }, [phase, streamText]);

  const cancelInFlight = useCallback(() => {
    requestSeqRef.current += 1;
    abortRef.current?.abort();
    abortRef.current = null;
  }, []);

  const handleClose = useCallback(() => { cancelInFlight(); onClose(); }, [cancelInFlight, onClose]);

  const handleStop = useCallback(() => {
    cancelInFlight();
    setPhase('idle');
    setStoppedHint('已停止生成，可调整指令后重新生成');
    inputRef.current?.focus();
  }, [cancelInFlight]);

  const runInlineEdit = useCallback(async (rawInstruction: string) => {
    const trimmed = rawInstruction.trim();
    if (!trimmed) { setErrorMessage('请输入自然语言改写指令'); setPhase('error'); inputRef.current?.focus(); return; }
    cancelInFlight();
    const seq = requestSeqRef.current;
    const controller = new AbortController();
    abortRef.current = controller;
    setPhase('streaming');
    setStreamText('');
    setResult(null);
    setErrorMessage('');
    setStoppedHint('');

    const { streamUrl, jsonUrl } = buildEndpoints(sessionId);
    const payload = JSON.stringify({ path: filePath, language, instruction: trimmed, beforeSelection, selection, afterSelection, startLine, endLine });
    const fetchJsonFallback = async (): Promise<InlineEditResult> => {
      const res = await postInlineEdit(jsonUrl, payload, 'application/json', controller.signal);
      if (!res.ok) throw new Error(await extractErrorMessage(res));
      return normalizeResult(await res.json());
    };

    try {
      const response = await postInlineEdit(streamUrl, payload, 'text/event-stream, application/json', controller.signal);
      let resolved: InlineEditResult;
      if (response.status === 404 || response.status === 405 || response.status === 501) {
        resolved = await fetchJsonFallback();
      } else if (!response.ok) {
        throw new Error(await extractErrorMessage(response));
      } else if ((response.headers.get('content-type') || '').toLowerCase().includes('application/json')) {
        resolved = normalizeResult(await response.json());
      } else if (!response.body || typeof response.body.getReader !== 'function') {
        resolved = await fetchJsonFallback();
      } else {
        resolved = await consumeInlineEditSse(response.body, (chunk) => {
          if (requestSeqRef.current === seq) setStreamText((prev) => prev + chunk);
        });
      }
      if (requestSeqRef.current !== seq) return;
      setResult(resolved);
      setPhase('ready');
    } catch (error) {
      if (requestSeqRef.current !== seq || (error instanceof Error && error.name === 'AbortError')) return;
      setErrorMessage(error instanceof Error && error.message ? error.message : '行内改写请求失败，请重试');
      setPhase('error');
    } finally {
      if (abortRef.current === controller) abortRef.current = null;
    }
  }, [afterSelection, beforeSelection, cancelInFlight, endLine, filePath, language, selection, sessionId, startLine]);

  const handleAccept = useCallback(() => {
    if (!result) return;
    cancelInFlight();
    onAccept(result.replacement);
  }, [cancelInFlight, onAccept, result]);

  const handleDialogKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); handleClose(); return; }
    if (event.key === 'Enter' && isModPrimary(event) && !event.altKey && !event.shiftKey) {
      event.preventDefault();
      event.stopPropagation();
      if (phase === 'ready' && result) handleAccept();
      else if (phase !== 'streaming' && instruction.trim()) void runInlineEdit(instruction);
    }
  };

  const handleInputKeyDown = (event: ReactKeyboardEvent<HTMLInputElement>) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Enter' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault();
      event.stopPropagation();
      if (phase !== 'streaming') void runInlineEdit(instruction);
    }
  };

  const placeholderText = hasSelection
    ? '描述希望如何改写选中代码（Enter 生成，Esc 关闭）…'
    : '描述希望在光标处生成的代码（Enter 生成，Esc 关闭）…';

  return (
    <div className="ide-inline-edit-overlay" role="dialog" aria-label="行内 AI 改写" onKeyDown={handleDialogKeyDown}>
      <div className="ide-ie-header">
        <div className="ide-ie-title-group">
          <span className="ide-ie-title"><IdeIcon name="sparkle" colored /><span>行内 AI 改写</span></span>
          <StatusPill tone="info" mono size="sm" className="ide-ie-range-pill" title={filePath}>{rangeLabel}</StatusPill>
        </div>
        <div className="ide-ie-header-meta">
          <kbd className="ide-kbd">{modKHint}</kbd>
          <IconActionButton size="xs" variant="ghost" label="关闭行内 AI 改写" icon={<Icon name="close" />} onClick={handleClose} />
        </div>
      </div>

      <div className="ide-ie-input-row">
        <input
          ref={inputRef} type="text" className="ide-ie-input" value={instruction}
          placeholder={placeholderText} aria-label="输入自然语言代码改写指令"
          onChange={(e) => { setInstruction(e.target.value); if (errorMessage) setErrorMessage(''); if (stoppedHint) setStoppedHint(''); }}
          onKeyDown={handleInputKeyDown}
        />
        {phase === 'streaming' ? (
          <ActionButton size="xs" variant="danger" icon={<IdeIcon name="stop" />} onClick={handleStop}>停止生成</ActionButton>
        ) : (
          <ActionButton size="xs" variant="primary" disabled={!instruction.trim()} onClick={() => { void runInlineEdit(instruction); }}>生成</ActionButton>
        )}
      </div>

      <div className="ide-ie-presets" role="group" aria-label="快捷改写预设">
        {PRESET_CHIPS.map((chip) => (
          <ActionButton
            key={chip.id} size="xs" variant="subtle" className="ide-ie-chip" title={chip.instruction}
            onClick={() => { setInstruction(chip.instruction); void runInlineEdit(chip.instruction); }}
          >{chip.label}</ActionButton>
        ))}
      </div>

      {stoppedHint && phase === 'idle' && <div className="ide-ie-notice">{stoppedHint}</div>}

      {phase === 'error' && errorMessage && (
        <div className="ide-ie-error" role="alert">
          <span className="ide-ie-error-text">{errorMessage}</span>
          <ActionButton size="xs" variant="secondary" icon={<Icon name="refresh" />} disabled={!instruction.trim()} onClick={() => { void runInlineEdit(instruction); }}>重试</ActionButton>
        </div>
      )}

      {phase === 'streaming' && (
        <div className="ide-ie-body">
          <div className="ide-ie-status-bar">
            <StatusPill tone="info" pulse size="sm">正在流式生成…</StatusPill>
            <span className="ide-ie-meta">{streamText.length} 字符</span>
          </div>
          <pre ref={previewRef} className="ide-ie-stream-preview"><code>{streamText || '等待模型返回改写片段…'}</code></pre>
        </div>
      )}

      {phase === 'ready' && result && (
        <div className="ide-ie-body">
          <div className="ide-ie-status-bar">
            <div className="ide-ie-diff-stats" aria-label={`新增 ${result.addedLines} 行，删除 ${result.removedLines} 行`}>
              <span className="ide-ie-stat-add">+{result.addedLines}</span>
              <span className="ide-ie-stat-del">-{result.removedLines}</span>
            </div>
            <span className="ide-ie-meta">{result.model ? `${result.model} · ` : ''}{result.latencyMs}ms</span>
          </div>
          {diffLines.length === 0 ? (
            <div className="ide-ie-empty-diff">模型返回的代码与当前内容完全一致，无需应用改动。</div>
          ) : (
            <div className="ide-ie-diff-scroll" role="region" aria-label="行内改写 Diff 预览">
              {diffLines.map((line, idx) => (
                <div key={`${line.kind}-${idx}`} className={`ide-ie-diff-line is-${line.kind}`}>
                  <span className="ide-ie-ln">{line.oldLine ?? ''}</span>
                  <span className="ide-ie-ln">{line.newLine ?? ''}</span>
                  <span className="ide-ie-sign" aria-hidden="true">{line.sign}</span>
                  <code className="ide-ie-code">{line.text}</code>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {(phase === 'ready' || phase === 'streaming') && (
        <div className="ide-ie-footer">
          <span className="ide-ie-footer-hint">
            {phase === 'ready' ? '确认预览无误后应用，不会自动落盘保存' : '可随时停止或修改指令重新生成'}
          </span>
          <div className="ide-ie-footer-actions">
            <ActionButton size="xs" variant="ghost" onClick={handleClose}>放弃 (Esc)</ActionButton>
            {phase === 'ready' && (
              <>
                <ActionButton size="xs" variant="secondary" icon={<Icon name="refresh" />} disabled={!instruction.trim()} onClick={() => { void runInlineEdit(instruction); }}>重新生成</ActionButton>
                <ActionButton size="xs" variant="primary" icon={<Icon name="check" />} disabled={!result} onClick={handleAccept}>接受改动 ({acceptHint})</ActionButton>
              </>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
