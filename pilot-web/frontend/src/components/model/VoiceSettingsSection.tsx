import { useEffect, useState } from "react";
import { TextInput } from "@astryxdesign/core/TextInput";
import { SegmentedControl, SegmentedControlItem } from "@astryxdesign/core/SegmentedControl";
import type { ApiResults } from "../../types/api.js";
import { api } from "../../api.js";
import { errorInfo } from "../../lib/errors.js";
import { browserSpeechSupported } from "../../lib/voice-input.js";
import { useStore } from "../../store.js";
import { ActionButton } from "../ui/ActionButton.js";

export function VoiceSettings() {
  const [open, setOpen] = useState(false);
  const [value, setValue] = useState<ApiResults['voiceSettings'] | null>(null);
  const [key, setKey] = useState('');
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [status, setStatus] = useState<{ message: string; error?: boolean } | null>(null);
  const [refresh, setRefresh] = useState(0);

  useEffect(() => {
    if (!open || value) return;
    let live = true;
    setLoadError('');
    api.voiceSettings().then(data => {
      if (!data || typeof data.model !== 'string') throw new Error('服务端返回空语音配置。');
      if (live) setValue(data);
    }).catch(error => { if (live) setLoadError(errorInfo(error).message || '读取语音设置失败。'); });
    return () => { live = false; };
  }, [open, refresh, value]);

  async function save(clear = false) {
    if (!value || busy) return;
    setBusy(true);
    setStatus(null);
    try {
      const data = await api.saveVoiceSettings(clear
        ? { clearApiKey: true }
        : { endpoint: value.endpoint, model: value.model, apiKey: key, mode: value.mode || 'auto' });
      if (!data || typeof data.model !== 'string') throw new Error('无法确认语音配置，请重试。');
      setValue(data);
      setKey('');
      setStatus({ message: clear ? '已清除独立语音 Key' : '语音设置已保存' });
    } catch (error) {
      setStatus({ message: errorInfo(error).message || '保存语音设置失败。', error: true });
    } finally {
      setBusy(false);
    }
  }

  const speechAvailable = browserSpeechSupported();
  const voiceMode = value?.mode === 'browser' || value?.mode === 'server' ? value.mode : 'auto';
  let voiceKeyPlaceholder = '独立云端服务请填写对应 Key';
  if (value?.apiKeySet) voiceKeyPlaceholder = '已保存（不填沿用）';
  else if (value?.localEndpoint) voiceKeyPlaceholder = '本机 Whisper 端点无需填写 Key';

  return <details className="settings-group settings-disclosure voice-settings" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>语音输入</summary>
    <div className="settings-form">
      <p className="settings-status">支持免密钥的「浏览器原生语音识别」或「本机 Whisper 服务」（whisper.cpp / faster-whisper），也可沿用 OpenAI 兼容转写端点。</p>
      {loadError && <div className="settings-inline-actions">
        <p className="settings-status" role="alert">读取语音设置失败。{loadError}</p>
        <ActionButton variant="secondary" label="重新加载语音设置" onClick={() => { setLoadError(''); setRefresh(count => count + 1); }} />
      </div>}
      {!value && !loadError && <p className="settings-status" role="status">正在读取语音设置…</p>}
      {value && <>
        <div className="settings-row">
          <div>
            <strong>识别方式</strong>
            <p className="settings-status">
              {speechAvailable
                ? '当前浏览器支持 Web Speech 原生识别（免密钥）。'
                : '当前浏览器/桌面端未暴露 Web Speech 接口，免密钥使用请填下方本机 Whisper 地址。'}
            </p>
          </div>
          <SegmentedControl id="settings-voice-mode" label="语音识别方式" value={voiceMode}
            onChange={mode => setValue({ ...value, mode })}>
            <SegmentedControlItem value="auto" label="自动" />
            <SegmentedControlItem value="browser" label="浏览器免密钥" />
            <SegmentedControlItem value="server" label="转写接口" />
          </SegmentedControl>
        </div>
        <div className="settings-field-grid">
          <TextInput label="语音模型" size="lg" width="100%" placeholder="填写服务支持的转写模型（如 whisper-1）" value={value.model || ''}
            isDisabled={busy} onChange={model => setValue({ ...value, model })} />
          <TextInput label="独立语音端点（可选）" size="lg" width="100%" inputMode="url" placeholder="留空沿用聊天服务；本地可填 http://127.0.0.1:8080/inference" value={value.endpoint || ''}
            isDisabled={busy} onChange={endpoint => setValue({ ...value, endpoint })} />
        </div>
        <div className="settings-inline-actions">
          <ActionButton size="sm" variant="subtle" label="填入本机 whisper.cpp（免密钥）" disabled={busy}
            onClick={() => setValue({ ...value, endpoint: 'http://127.0.0.1:8080/inference', model: value.model || 'whisper-1', mode: 'server' })} />
          <ActionButton size="sm" variant="subtle" label="填入本机 faster-whisper（免密钥）" disabled={busy}
            onClick={() => setValue({ ...value, endpoint: 'http://127.0.0.1:8000/v1', model: 'Systran/faster-whisper-small', mode: 'server' })} />
        </div>
        {value.effectiveEndpoint && <p className="settings-status">
          当前请求端点 {value.effectiveEndpoint}{value.localEndpoint ? '（本机回环端点，可免 Key 使用）' : ''}
        </p>}
        <TextInput label="语音 API Key（可选）" size="lg" width="100%" type="password" value={key} autoComplete="new-password"
          isDisabled={busy} placeholder={voiceKeyPlaceholder} onChange={setKey} />
        <div className="settings-form-actions">
          {value.apiKeySet && <ActionButton label="清除语音 Key" variant="danger" className="settings-danger" disabled={busy}
            onClick={() => useStore.getState().askConfirm({
              title: '清除独立语音 Key', message: '清除后，语音服务会尝试使用聊天服务的 Key。', confirmText: '清除', danger: true,
              onConfirm: () => save(true)
            })} />}
          <ActionButton variant="primary" label={busy ? '正在处理…' : '保存语音设置'} disabled={busy || !value.model?.trim()} onClick={() => void save()} />
        </div>
      </>}
      {status && <p className="settings-status" role={status.error ? 'alert' : 'status'}>{status.message}</p>}
    </div>
  </details>;
}
