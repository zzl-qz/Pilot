import type { VoiceState } from '../types/input.js';
import { useLayoutEffect, useRef, useState, type RefObject } from 'react';
import { createPortal } from 'react-dom';
import { Button } from '@astryxdesign/core/Button';
import { IconButton } from '@astryxdesign/core/IconButton';
import { Spinner } from '@astryxdesign/core/Spinner';
import { StatusDot } from '@astryxdesign/core/StatusDot';
import { api } from '../api.js';
import {
  buildVoiceDictationContext,
  createVoiceInput,
  hasVoiceDictationContext,
  readActiveCursorText,
  type VoiceDictationContext
} from '../lib/voice-input.js';
import { useStore } from '../store.js';
import { Icon } from './Icon.jsx';

const clock = (ms: number) => Math.floor(ms / 60000) + ':' + String(Math.floor(ms / 1000) % 60).padStart(2, '0');

function collectDictationContext(): VoiceDictationContext {
  const snap = useStore.getState();
  const fallbackDraft = snap.composerApi?.getText?.() || '';
  const cursorText = readActiveCursorText(typeof document !== 'undefined' ? document : null, fallbackDraft);
  return buildVoiceDictationContext({
    workspace: snap.workspace,
    changedFiles: snap.changedFiles,
    fileIndexItems: snap.fileIndex?.items,
    threadRows: snap.thread?.rows,
    cursorText
  });
}

export interface VoiceInputHandle {
  toggle: () => void;
  start: () => void;
  stop: () => void;
  cancel: () => void;
}

interface VoiceInputProps {
  ownerKey: string;
  disabled?: boolean;
  hideTrigger?: boolean;
  controllerRef?: RefObject<VoiceInputHandle | null>;
  feedbackRef: RefObject<HTMLDivElement | null>;
  onBusy: (busy: boolean) => void;
  onText: (text: string) => void;
  onStateChange?: (info: { phase: VoiceState['phase']; active: boolean; recording: boolean; waiting: boolean }) => void;
}

export function VoiceInput({ ownerKey, disabled, hideTrigger = false, controllerRef, feedbackRef, onBusy, onText, onStateChange }: VoiceInputProps) {
  const [state, setState] = useState<VoiceState>({ phase: 'idle' });
  const [contextActive, setContextActive] = useState(false);
  const callbacks = useRef({ onBusy, onText, onStateChange });
  callbacks.current = { onBusy, onText, onStateChange };
  const voice = useRef<ReturnType<typeof createVoiceInput> | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);

  // 在会话切换的提交阶段取消录音，旧权限请求或转写结果就不会进入新草稿。
  useLayoutEffect(() => {
    const input = createVoiceInput({
      loadLimits: async signal => (await api.settings(signal))?.voiceLimits,
      loadMode: async () => {
        try {
          const settings = await api.voiceSettings();
          const mode = settings?.mode;
          return mode === 'browser' || mode === 'server' || mode === 'auto' ? mode : 'auto';
        } catch {
          return 'auto';
        }
      },
      getContext: () => {
        const ctx = collectDictationContext();
        setContextActive(hasVoiceDictationContext(ctx));
        return ctx;
      },
      transcribe: (audio, signal, context) => api.transcribeVoice(audio, signal, context),
      correctText: (payload, signal) => api.correctVoiceText(payload, signal),
      onState: next => {
        setState(next);
        if (next.phase === 'idle') setContextActive(false);
        callbacks.current.onBusy(next.phase !== 'idle' && next.phase !== 'error');
      },
      onText: text => callbacks.current.onText(text)
    });
    voice.current = input;
    return () => { input.cancel(); voice.current = null; };
  }, [ownerKey]);

  const active = state.phase !== 'idle';
  const recording = state.phase === 'recording';
  const failed = state.phase === 'error';
  const waiting = active && !recording && !failed;

  function focusFallbackTrigger() {
    const target = trigger.current || document.getElementById('composer-plus-chip') || document.getElementById('input-flow');
    target?.focus({ preventScroll: true });
  }

  function dismiss() {
    const restoreFocus = feedbackRef.current?.contains(document.activeElement);
    voice.current?.cancel();
    if (restoreFocus) focusFallbackTrigger();
  }

  useLayoutEffect(() => {
    callbacks.current.onStateChange?.({ phase: state.phase, active, recording, waiting });
  }, [state.phase, active, recording, waiting]);

  if (controllerRef) {
    controllerRef.current = {
      toggle: () => {
        if (recording) voice.current?.stop();
        else if (!waiting) void voice.current?.start();
      },
      start: () => {
        if (!recording && !waiting) void voice.current?.start();
      },
      stop: () => {
        voice.current?.stop();
      },
      cancel: () => dismiss(),
    };
  }

  useLayoutEffect(() => {
    if (!active) return;
    const escape = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || event.isComposing || event.keyCode === 229 || event.defaultPrevented) return;
      if (document.querySelector('#composer [aria-expanded="true"], .composer-suggestions')) return;
      const dialog = document.querySelector('dialog[open], [aria-modal="true"]');
      if (dialog?.contains(document.activeElement)) return;
      event.preventDefault();
      event.stopImmediatePropagation();
      dismiss();
    };
    document.addEventListener('keydown', escape, true);
    return () => document.removeEventListener('keydown', escape, true);
  }, [active, feedbackRef]);

  const elapsed = state.elapsed || 0;
  const status = {
    idle: '',
    loading: '正在读取录音限额…',
    requesting: '正在请求麦克风权限…',
    recording: '正在录音',
    finishing: '正在收尾…',
    transcribing: '正在转为文字…',
    error: state.error || '语音输入失败，请重试。'
  }[state.phase];
  const label = recording ? '完成录音' : '语音输入';
  let recordingHint = `最长 ${clock((state.maxSeconds ?? 0) * 1000)} · 转写后可编辑再发送`;
  if (state.engine === 'browser') {
    recordingHint = state.interim
      ? `实时识别：${state.interim}`
      : '浏览器原生免密钥识别中 · 说完点「完成并转写」';
  }
  if (contextActive) {
    recordingHint += ' · 已载入项目术语与近期对话纠偏';
  }

  return <>
    {!hideTrigger && (
      <span title={recording ? '完成录音并转为文字' : '录音将发送到已配置的语音服务，转为草稿'}>
        <IconButton ref={trigger} className="composer-icon voice-button" variant="ghost" label={label}
          icon={<Icon name={recording ? 'check' : 'mic'} />} isDisabled={disabled}
          aria-disabled={disabled || waiting || undefined} aria-controls={active ? 'composer-voice-panel' : undefined}
          onClick={() => {
            if (recording) voice.current?.stop();
            else if (!waiting) void voice.current?.start();
          }} />
      </span>
    )}
    {active && feedbackRef.current && createPortal(
      <section id="composer-voice-panel" className={'voice-panel composer-voice-panel is-' + state.phase} aria-label="语音输入状态">
        <div className="composer-voice-body">
          <div className="voice-head">
            {waiting && <Spinner size="sm" shade="subtle" aria-hidden="true" />}
            {recording && <StatusDot variant="error" label="正在录音" aria-hidden="true" />}
            {failed && <Icon name="info" />}
            <span className="voice-status" role={failed ? 'alert' : 'status'}>{status}</span>
            {recording && <span className="voice-timer" aria-hidden="true">{clock(elapsed)}</span>}
          </div>
          {recording && <p className="voice-hint">{recordingHint}</p>}
          {state.phase === 'transcribing' && contextActive && (
            <p className="voice-hint">已载入项目术语与近期对话纠偏</p>
          )}
        </div>
        <div className="voice-panel-actions">
          {recording && <Button size="sm" label="完成并转写" onClick={() => {
            focusFallbackTrigger();
            voice.current?.stop();
          }} />}
          {state.retry && <Button size="sm" label="重试转写" onClick={() => {
            focusFallbackTrigger();
            voice.current?.retry();
          }} />}
          {failed && state.browserFallback && <Button size="sm" label="改用浏览器免密钥识别" onClick={() => {
            focusFallbackTrigger();
            voice.current?.startBrowserFallback();
          }} />}
          <Button size="sm" variant="ghost" label={failed ? '关闭' : '取消'} onClick={dismiss} />
        </div>
      </section>,
      feedbackRef.current
    )}
  </>;
}
