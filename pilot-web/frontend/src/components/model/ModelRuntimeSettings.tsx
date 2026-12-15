import type * as S from '../../types/server.js';
import type { Update } from '../../types/api.js';
type RateKey = 'input' | 'cachedInput' | 'cacheWrite' | 'output';
type PricingForm = Omit<S.ModelPricing, RateKey> & Record<RateKey, number | string | null>;
type RuntimeOptions = Omit<S.ModelRuntimeSettingsOptions, 'pricing' | 'timeoutSeconds' | 'idleTimeoutSeconds'> & {
  pricing: PricingForm; timeoutSeconds: number | string | null; idleTimeoutSeconds: number | string | null;
};
type RuntimeView = S.ModelRuntimeSettingsView & { form: RuntimeOptions };
import { errorInfo } from '../../lib/errors.js';
import { EFFORT_LABELS, modelRuntimeControls, requestTimeoutOptions } from '../../lib/model-settings.js';
import React, { useEffect, useRef, useState } from 'react';
import { api } from '../../api.js';
import { ActionButton } from '../ui/ActionButton.js';
import { SelectField } from '../ui/SelectField.js';
import { SkeletonLines } from '../ui/Skeleton.js';
import '../request-usage.css';

function withPricing(data: S.ModelRuntimeSettingsView): RuntimeView {
  const pricing = data.options.pricing || { currency: 'USD', source: '', input: null, cachedInput: null, cacheWrite: null, output: null };
  const form = { ...data.options, pricing, timeoutSeconds: data.options.timeoutSeconds ?? null, idleTimeoutSeconds: data.options.idleTimeoutSeconds ?? null };
  if (form.reasoningEffort === 'auto') form.reasoningEffort = '';
  if (form.reasoningEffort === 'none') form.reasoningEffort = 'off';
  return { ...data, form };
}

const RATE_FIELDS = [['input', '普通输入'], ['cachedInput', '缓存读取'], ['cacheWrite', '缓存写入'], ['output', '输出']] as const;
export function ModelRuntimeSettings({ model, endpoint }: { model: string; endpoint: string }) {
  const [value, setValue] = useState<RuntimeView | null>(null);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const generation = useRef(0);
  const feedback = useRef<HTMLParagraphElement>(null);
  useEffect(() => { feedback.current?.scrollIntoView({ block: 'nearest' }); }, [error, notice]);
  useEffect(() => {
    generation.current++; let live = true; setValue(null); setError(''); setNotice(''); setBusy(false);
    api.modelRuntime().then(data => {
      if (!data?.options || !data.model || !data.endpoint) throw new Error('端点未提供完整的缓存与计价配置，请刷新或升级服务端。');
      if (live) setValue(withPricing(data));
    }).catch(e => { if (live) setError(errorInfo(e).message || '操作失败'); });
    return () => { live = false; generation.current++; };
  }, [model, endpoint, refresh]);
  useEffect(() => {
    const report = value?.capabilityDiscovery;
    if (!report || !value?.model) return;
    const revision = generation.current;
    let live = true;
    const delay = report.state === 'checking' ? 1000 : Math.max(1000, Math.min(60000, report.expiresAt - Date.now()));
    let timer: ReturnType<typeof setTimeout> | undefined;
    async function poll() {
      let updated = false;
      try {
        const next = await api.modelRuntime();
        if (!live || !next?.options || !value || revision !== generation.current || next.model !== value.model || next.endpoint !== value.endpoint) return;
        // 后台状态刷新只合并检测结果，不覆盖用户正在编辑的报价和兼容选项。
        setValue(current => current && ({ ...next, form: current.form }));
        updated = true;
      } catch { /* 保留当前表单并继续自动重试。 */ }
      finally { if (live && !updated) timer = setTimeout(poll, 3000); }
    }
    timer = setTimeout(poll, delay);
    return () => { live = false; clearTimeout(timer); };
  }, [value?.capabilityDiscovery, value?.model, value?.endpoint]);
  const update = (changes: Partial<RuntimeOptions>) => {
    setNotice('');
    setValue(current => current && ({ ...current, form: { ...current.form, ...changes } }));
  };
  const price = (key: keyof PricingForm, next: string) => { if (value) update({ pricing: { ...value.form.pricing, [key]: next } }); };
  async function save(event: React.FormEvent) {
    event.preventDefault();
    if (!value || busy) return;
    const revision = generation.current;
    setBusy(true); setError(''); setNotice('');
    try {
      const pricing: Update<S.ModelPricing> = { currency: value.form.pricing.currency, source: value.form.pricing.source };
      for (const [key] of RATE_FIELDS) {
        const raw = value.form.pricing[key];
        pricing[key] = raw == null || String(raw).trim() === '' ? null : Number(raw);
        if (pricing[key] != null && (!Number.isFinite(pricing[key]) || pricing[key] < 0)) throw new Error('单价必须是非负数字，未知时请留空。');
      }
      const saved = await api.saveModelRuntime({ model: value.model, endpoint: value.endpoint, options: { ...value.form, pricing, ...requestTimeoutOptions(value.form) } });
      if (!saved?.options || !saved.model || !saved.endpoint) throw new Error('服务端返回空模型配置，请重新加载后重试');
      if (revision === generation.current) { setValue(withPricing(saved)); setNotice('已保存，仅对该端点与模型的后续请求生效。'); }
    } catch (e) { if (revision === generation.current) setError(errorInfo(e).message || '操作失败'); }
    finally { if (revision === generation.current) setBusy(false); }
  }
  const controls = value && modelRuntimeControls(value);
  const provider = value?.form.provider || 'auto';
  const searchMode = value?.form.webSearchMode || 'auto';
  const changingEndpoint = provider !== (value?.options.provider || 'auto') || searchMode !== (value?.options.webSearchMode || 'auto');
  const mode = value?.form.thinkingMode || 'auto';
  const effort = value?.form.reasoningEffort || (mode === 'off' ? 'off' : '');
  const localSupported = value?.supportedCompactionModes?.includes('local');
  const compaction = value?.form.compactionMode || (localSupported ? 'auto' : 'short');
  const local = compaction === 'local' || (compaction === 'auto' && !changingEndpoint && value?.effective.compactionMode === 'local');
  const gemini = value?.effectiveProtocol === 'gemini-generate-content';
  const messagesMode = value?.effectiveProtocol === 'anthropic-messages' && value.supportedReasoningEfforts?.length !== 0
    && !['glm', 'deepseek'].includes(value.effective?.provider);
  return <details className="request-runtime-settings settings-group settings-disclosure" open>
    <summary>模型协议与请求设置</summary>
    {!value && !error && <SkeletonLines lines={3} compact label="正在读取模型配置…" />}
    {!value && error && <div className="settings-inline-actions">
      <p className="settings-status" role="alert">{error}</p>
      <ActionButton size="sm" variant="secondary" label="重试" onClick={() => setRefresh(count => count + 1)} />
    </div>}
    {value && controls && <form onSubmit={save} onInvalidCapture={event => {
      const group = (event.target as HTMLElement).closest('details');
      if (group) group.open = true;
    }} onKeyDown={event => {
      if (event.key === 'Enter' && (event.nativeEvent.isComposing || event.keyCode === 229)) event.preventDefault();
    }}>
      <fieldset className="settings-runtime-form settings-form" disabled={busy} aria-busy={busy}>
        <p className="settings-status" role="status">已生效 · <strong>{value.model}</strong>{controls.summary && ` · ${controls.summary}`}</p>
        <div className="settings-field-grid">
          <SelectField label="模型供应商" size="lg" value={provider} onChange={e => update({ provider: e.target.value })}>
            {!Object.hasOwn(controls.providers, provider) && <option disabled value={provider}>{provider}（不可用）</option>}
            {Object.entries(controls.providers).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
          </SelectField>
          <SelectField label="协议与网页搜索" size="lg" value={searchMode} onChange={e => update({ webSearchMode: e.target.value })}>
            <option value="auto">自动识别协议与搜索能力</option>
            <option value="local">始终使用 Pilot 本地搜索</option>
            {controls.protocols.map(([id, name]) => <option key={id} value={id}>{name}</option>)}
          </SelectField>
          {!gemini && <SelectField label="推理力度" size="lg" value={effort}
            disabled={changingEndpoint || (controls.efforts.length === 1 && !effort)}
            onChange={e => {
              const next = e.target.value;
              if (controls.legacy) return update({ reasoningEffort: next });
              const thinkingMode = next === 'off' ? 'off' : 'adaptive';
              update({ reasoningEffort: next, thinkingMode: messagesMode && next ? thinkingMode : 'auto' });
            }}>
            {!controls.efforts.some(item => item.value === effort) &&
              <option disabled value={effort}>{EFFORT_LABELS[effort] || effort}（原选择，当前不可用）</option>}
            {controls.efforts.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}
          </SelectField>}
          {(controls.legacy || gemini || messagesMode) && <SelectField label="思考模式" size="lg" value={mode} disabled={changingEndpoint}
            onChange={e => {
              const thinkingMode = e.target.value;
              if (controls.legacy) return update({ thinkingMode });
              update({ thinkingMode, reasoningEffort: thinkingMode === 'adaptive' && effort !== 'off' ? effort : '' });
            }}>
            <option value="auto">自动</option>
            {(!gemini || mode === 'adaptive') && <option value="adaptive">自适应思考</option>}
            <option value="enabled">{gemini ? '请求思考内容' : '开启（固定预算）'}</option>
            <option value="off">关闭</option>
          </SelectField>}
        </div>
        {changingEndpoint && <p className="settings-status">保存供应商和协议后，按新配置刷新推理选项。</p>}
        {controls.hint && <p className="settings-status">{controls.hint}</p>}
        <p className="settings-status">{value.webSearchSource || '使用 Pilot 本地搜索'}。原生能力 {value.nativeCapabilities?.join('、') || '未确认'}。</p>
        {value.capabilityDiscovery && <p className="settings-status" role="status">
          {value.capabilityDiscovery.state === 'checking' ? '正在自动验证，无需手动配置。' : `本轮能力验证请求：${value.capabilityDiscovery.probeRequests || 0} 次。`}
          自动验证可能产生少量服务商调用费用，不发送会话内容或附件。
        </p>}
        <details className="settings-disclosure">
          <summary>等待时限与计价</summary>
          <div className="settings-form">
            {value.timeoutDefaults && value.timeouts && <>
              <p className="settings-status">等待时限仅用于当前端点与模型。长推理可以增加时限，较短时限能更早发现无响应；模型提前完成会立即返回。</p>
              <div className="settings-field-grid">
                <label className="settings-native-field">单次请求总时限（秒）<input type="number" min="1" max="86400" step="1"
                  value={value.form.timeoutSeconds ?? ''} placeholder={`默认 ${value.timeoutDefaults.totalSeconds}`}
                  onChange={e => update({ timeoutSeconds: e.target.value })} /></label>
                <label className="settings-native-field">无数据等待时限（秒）<input type="number" min="0" max="86400" step="1"
                  value={value.form.idleTimeoutSeconds ?? ''} placeholder={value.timeoutDefaults.idleSeconds === 0 ? '默认跟随总时限' : `默认 ${value.timeoutDefaults.idleSeconds}`}
                  onChange={e => update({ idleTimeoutSeconds: e.target.value })} /></label>
              </div>
              <p className="settings-status">留空继承服务端默认值；无数据等待填 0 表示跟随总时限，实际不超过总时限。已保存的有效时限：总计 {value.timeouts.totalSeconds} 秒，无数据 {value.timeouts.idleSeconds} 秒。保存后对后续请求生效。</p>
            </>}
            <p className="settings-status">单价单位为每百万 Token，留空表示未知，0 表示免费。</p>
            <div className="settings-field-grid">
              <SelectField label="币种" size="lg" value={value.form.pricing.currency || 'USD'} onChange={e => price('currency', e.target.value)}>
                {['USD', 'CNY', 'EUR', 'GBP'].map(currency => <option key={currency}>{currency}</option>)}
              </SelectField>
              <label className="settings-native-field">报价来源<input maxLength={300} value={value.form.pricing.source || ''} placeholder="例如：网关报价，2026-11" onChange={e => price('source', e.target.value)} /></label>
              {RATE_FIELDS.map(([key, label]) => <label key={key} className="settings-native-field">{label}<input type="number" min="0" max="1000000" step="any"
                aria-label={`${label}每百万 token 单价`} value={value.form.pricing[key] ?? ''} placeholder="未知" onChange={e => price(key, e.target.value)} /></label>)}
            </div>
            <p className="settings-status">缓存写入无额外计费时，填写与普通输入相同的单价。估算不包含税费、订阅优惠或服务商额外收费。</p>
          </div>
        </details>
        <details className="settings-disclosure">
          <summary>缓存、兼容与压缩</summary>
          <div className="settings-form">
            <div className="settings-field-grid">
              <SelectField label="缓存策略" size="lg" value={value.form.cacheMode || 'auto'} onChange={e => update({ cacheMode: e.target.value })}>
                <option value="auto">按端点能力自动选择</option><option value="explicit">显式缓存标记</option><option value="none">不附加缓存参数</option>
              </SelectField>
              <SelectField label="显式缓存有效期" size="lg" value={value.form.cacheTtl || ''} onChange={e => update({ cacheTtl: e.target.value })}>
                <option value="">端点默认</option><option value="5m">5 分钟</option><option value="1h">1 小时</option>
              </SelectField>
            </div>
            <div className="settings-field-grid">
              {([['instructionMessages', '支持对话中的系统提示词更新'], ['streamUsage', '流式请求启用精确用量统计']] as const).map(([key, label]) =>
                <SelectField key={key} label={label} size="lg" value={value.form[key] == null ? 'auto' : String(value.form[key])}
                  onChange={e => update({ [key]: e.target.value === 'auto' ? null : e.target.value === 'true' })}>
                  <option value="auto">按端点能力</option><option value="true">已确认支持</option><option value="false">不支持</option>
                </SelectField>)}
              <SelectField label="上下文压缩" size="lg" value={compaction} onChange={e => update({ compactionMode: e.target.value })}>
                {localSupported && <option value="auto">自动{compaction === 'auto' && local ? ' · 本地提取' : ''}</option>}
                {localSupported && <option value="local">本地提取，不请求模型</option>}
                <option value="short">模型摘要 · 短摘录</option><option value="prefix">模型摘要 · 优先复用前缀</option>
              </SelectField>
            </div>
            {local && <p className="settings-status">本地压缩保留任务要求、文件线索和验证记录。后续对话仍将精简后的上下文发给当前模型。</p>}
            <p className="settings-status">端点的自动缓存不受“不附加缓存参数”选项控制。自定义能力需与网关协议一致。</p>
          </div>
        </details>
        <div className="settings-form-actions">
          {(provider !== 'auto' || searchMode !== 'auto' || effort || mode !== 'auto' || (localSupported && compaction !== 'auto')) &&
            <ActionButton size="md" variant="secondary" label="恢复自动" type="button" onClick={() => update({ provider: 'auto', webSearchMode: 'auto', thinkingMode: 'auto', reasoningEffort: '',
              ...(localSupported && { compactionMode: 'auto' }) })} />}
          <ActionButton size="md" variant="primary" label="保存请求设置" loadingLabel="正在保存…" loading={busy} type="submit" />
        </div>
      </fieldset>
      {(error || notice) && <p ref={feedback} className="settings-status runtime-feedback" role={error ? 'alert' : 'status'}>{error || notice}</p>}
    </form>}
  </details>;
}
