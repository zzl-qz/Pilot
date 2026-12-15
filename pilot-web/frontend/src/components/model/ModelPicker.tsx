import React, { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { Button } from '@astryxdesign/core/Button';
import type { ModelProfileView } from '../../types/api.js';
import { api } from '../../api.js';
import { errorInfo } from '../../lib/errors.js';
import { useStore } from '../../store.js';
import { buildModelUpdate, normalizeModelNames } from '../../lib/model-settings.js';
import { useModelDiscovery } from './ModelDiscovery.jsx';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { SkeletonLines } from '../ui/Skeleton.js';
import { modelProfileChipLabels } from './model-picker-state.js';
import './model-picker.css';

/** 输入区只负责快速切换；连接配置和手动填写统一进入模型设置。 */
export function ModelPicker({ onClose, models, initialModel = '', initialEndpoint = '' }: { onClose: () => void; models: string[]; initialModel?: string; initialEndpoint?: string }) {
  const feedback = useStore(state => state.modelSave);
  const discovery = useModelDiscovery({ endpoint: initialEndpoint, initialModels: models, initialEndpoint });
  const [query, setQuery] = useState('');
  const [active, setActive] = useState(initialModel);
  const [pending, setPending] = useState('');
  const [profiles, setProfiles] = useState<ModelProfileView[]>([]);
  const [activatingProfile, setActivatingProfile] = useState('');
  const [profileError, setProfileError] = useState('');
  const [position, setPosition] = useState<React.CSSProperties | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const mounted = useRef(false);
  const cached = useRef<string[] | null>(null);
  const probe = useRef(discovery.probe);
  probe.current = discovery.probe;
  const listId = useId();

  useEffect(() => {
    mounted.current = true;
    const controller = new AbortController();
    useStore.getState().resetModelFeedback();
    void probe.current();
    api.modelProfiles(controller.signal).then(res => {
      if (mounted.current && Array.isArray(res?.profiles)) setProfiles(res.profiles);
    }).catch(() => { /* 预设读取失败不影响单模型切换 */ });
    return () => { mounted.current = false; controller.abort(); };
  }, []);

  // 定位前弹层不可见，此时 focus 会被浏览器忽略；等首次定位完成再交给搜索框。
  const positioned = position !== null;
  useEffect(() => {
    if (positioned) input.current?.focus({ preventScroll: true });
  }, [positioned]);

  useEffect(() => {
    if (discovery.discovered) cached.current = discovery.models;
  }, [discovery.discovered, discovery.models]);

  // 固定在视口内：窄屏、短窗口、滚动及移动端软键盘都使用同一套坐标。
  useLayoutEffect(() => {
    const trigger = document.getElementById('model-chip');
    if (!trigger) return;
    const place = () => {
      const rect = trigger.getBoundingClientRect();
      const composerRect = trigger.closest('.composer')?.getBoundingClientRect();
      const anchorTop = composerRect ? Math.min(rect.top, composerRect.top) : rect.top;
      const viewport = window.visualViewport;
      const x = viewport?.offsetLeft || 0, y = viewport?.offsetTop || 0;
      const width = viewport?.width || window.innerWidth, height = viewport?.height || window.innerHeight;
      const menuWidth = Math.max(0, Math.min(360, width - 24));
      const usableHeight = Math.max(0, height - 24);
      const above = Math.min(height, anchorTop - y) - 20;
      const below = Math.min(height, y + height - rect.bottom) - 20;
      const upward = above >= 280 || above >= below;
      const fitsBesideTrigger = rect.bottom > y && anchorTop < y + height && Math.max(above, below) >= Math.min(280, usableHeight);
      const besideTrigger = upward ? { bottom: window.innerHeight - anchorTop + 8 } : { top: rect.bottom + 8 };
      setPosition({
        left: Math.max(x + 12, Math.min(rect.left, x + width - menuWidth - 12)),
        width: menuWidth,
        maxHeight: fitsBesideTrigger ? (upward ? above : below) : usableHeight,
        ...(fitsBesideTrigger ? besideTrigger : { top: y + 12 })
      });
    };
    place();
    const observer = typeof ResizeObserver === 'function' ? new ResizeObserver(place) : null;
    observer?.observe(trigger);
    window.addEventListener('resize', place);
    window.addEventListener('scroll', place, true);
    window.visualViewport?.addEventListener('resize', place);
    window.visualViewport?.addEventListener('scroll', place);
    return () => {
      observer?.disconnect();
      window.removeEventListener('resize', place);
      window.removeEventListener('scroll', place, true);
      window.visualViewport?.removeEventListener('resize', place);
      window.visualViewport?.removeEventListener('scroll', place);
    };
  }, []);

  const candidates = discovery.discovered ? discovery.models : cached.current ?? models;
  const available = normalizeModelNames([initialModel, ...candidates]);
  const terms = query.trim().toLowerCase().split(/\s+/);
  const shown = available.filter(model => terms.every(term => model.toLowerCase().includes(term)));
  const focused = shown.includes(active) ? active : shown[0];
  const activeIndex = shown.indexOf(focused);
  useEffect(() => {
    menu.current?.querySelector('[data-active="true"]')?.scrollIntoView({ block: 'nearest' });
  }, [focused, query]);

  async function selectProfile(profile: ModelProfileView) {
    if (activatingProfile || useStore.getState().modelSave.busy) return;
    if (profile.active) { onClose(); return; }
    setActivatingProfile(profile.id);
    setProfileError('');
    try {
      await api.activateModelProfile(profile.id);
      await useStore.getState().loadSettings();
      if (!mounted.current) return;
      useStore.getState().showNotice(`已切换模型预设：${profile.name}（${profile.model}）`);
      onClose();
    } catch (error) {
      if (mounted.current) setProfileError(errorInfo(error).message || '切换预设失败');
    } finally {
      if (mounted.current) setActivatingProfile('');
    }
  }

  async function select(model: string) {
    if (!model || useStore.getState().modelSave.busy) return;
    if (model === initialModel) { onClose(); return; }
    setPending(model);
    // 留空沿用已保存的连接参数，不把打开菜单时的旧端点写回。
    const success = await useStore.getState().saveModel(buildModelUpdate({ model }));
    if (!mounted.current) return;
    setPending('');
    if (success) onClose();
    else input.current?.focus({ preventScroll: true });
  }

  function navigate(event: React.KeyboardEvent<HTMLElement>) {
    if (event.nativeEvent.isComposing || event.keyCode === 229 || feedback.busy) return;
    if (event.key === 'Escape' && query) {
      event.preventDefault();
      event.stopPropagation();
      setQuery('');
      return;
    }
    if (event.key === 'Enter') {
      event.preventDefault();
      void select(focused);
    } else if (['ArrowDown', 'ArrowUp'].includes(event.key) && shown.length) {
      event.preventDefault();
      const next = (activeIndex + (event.key === 'ArrowDown' ? 1 : -1) + shown.length) % shown.length;
      setActive(shown[next]);
      input.current?.focus({ preventScroll: true });
    }
  }

  const panel = <div ref={menu} id="model-menu" className="model-picker-menu pilot-model-picker" role="dialog" aria-label="切换模型"
    style={position || { visibility: 'hidden' }}>
    <div className="model-picker-head">
      <strong>切换模型</strong>
      <IconActionButton label="刷新模型列表" title="刷新可用模型列表" variant="ghost" size="sm" icon={<Icon name="refresh" />}
        loading={discovery.probing} disabled={feedback.busy} onClick={() => probe.current()} />
    </div>
    {profiles.length > 0 && <div className="model-picker-profiles" role="group" aria-label="已保存预设">
      <div className="model-picker-caption">
        <span>模型预设</span>
        <span>{profiles.length}</span>
      </div>
      <div className="model-picker-profile-chips">
        {profiles.map(profile => {
          const labels = modelProfileChipLabels(profile);
          const chipLabel = [
            profile.name,
            labels.fallback,
            labels.keyless,
            activatingProfile === profile.id ? '切换中…' : ''
          ].filter(Boolean).join(' ');
          return <ActionButton
            key={profile.id}
            variant="subtle"
            size="sm"
            active={profile.active}
            className="model-picker-profile-chip"
            label={chipLabel}
            disabled={feedback.busy || Boolean(activatingProfile)}
            title={labels.title}
            onClick={() => void selectProfile(profile)}
          >
            <span className="model-picker-profile-name">{profile.name}</span>
            {labels.fallback && <small className="is-fallback">{labels.fallback}</small>}
            {labels.keyless && <small className="is-keyless">{labels.keyless}</small>}
            {activatingProfile === profile.id ? <small>切换中…</small> : profile.active && <Icon name="check" />}
          </ActionButton>;
        })}
      </div>
      {profileError && <p className="model-picker-message" role="alert">{profileError}</p>}
    </div>}
    <div className="model-picker-search">
      <Icon name="search" />
      <input ref={input} role="combobox" aria-label="搜索模型" aria-autocomplete="list" aria-expanded="true" aria-controls={listId}
        aria-activedescendant={activeIndex >= 0 ? `${listId}-${activeIndex}` : undefined} autoComplete="off" spellCheck="false"
        placeholder="搜索模型…" value={query} readOnly={feedback.busy} onChange={event => setQuery(event.target.value)} onKeyDown={navigate} />
      {query && !feedback.busy && (
        <IconActionButton
          variant="ghost"
          size="xs"
          className="model-picker-search-clear"
          label="清空搜索"
          title="清空搜索 (Esc)"
          icon={<Icon name="close" />}
          onMouseDown={event => event.preventDefault()}
          onClick={() => {
            setQuery('');
            input.current?.focus({ preventScroll: true });
          }}
        />
      )}
    </div>
    <div className="model-picker-caption" role="status">
      <span>{discovery.probing ? '正在获取可用模型…' : discovery.discovered ? '可用模型' : cached.current ? '上次获取的模型' : '已配置模型'}</span>
      <span>{query.trim() ? `${shown.length} / ${available.length}` : available.length}</span>
    </div>
    <div className="model-picker-list" id={listId} role="listbox" aria-label="模型列表" aria-busy={discovery.probing}>
      {shown.map((model, index) => <ActionButton
        key={model}
        id={`${listId}-${index}`}
        variant="ghost"
        size="sm"
        width="100%"
        role="option"
        label={model}
        aria-selected={model === initialModel}
        disabled={feedback.busy}
        tabIndex={-1}
        data-active={model === focused ? 'true' : 'false'}
        className="model-picker-option"
        title={model}
        onMouseDown={event => event.preventDefault()}
        onClick={() => select(model)}
        onKeyDown={navigate}
      >
        <span className="model-picker-name">{model}</span>
        {pending === model ? <span className="model-picker-current">切换中…</span> : model === initialModel && <span className="model-picker-current">当前 <Icon name="check" /></span>}
      </ActionButton>)}
      {!shown.length && (!query.trim() && discovery.probing
        ? <SkeletonLines lines={4} compact label="正在加载模型列表…" className="model-picker-skeleton" />
        : <p className="model-picker-empty">{query.trim() ? '没有匹配的模型，试试其他关键词。' : '暂无可选模型，可在模型设置中手动填写。'}</p>)}
    </div>
    {discovery.error && <p className="model-picker-message" role="alert">{discovery.hint}。可重试刷新，或打开模型设置。</p>}
    {discovery.discovered && !discovery.models.length && initialModel && <p className="model-picker-message" role="status">服务未返回模型列表，仍保留当前配置。可在模型设置中手动填写。</p>}
    {feedback.message && (feedback.busy || feedback.error) && <p className="model-picker-message" role={feedback.error ? 'alert' : 'status'}>{feedback.message}</p>}
    <div className="model-picker-footer">
      <p>对所有会话生效 · 下次请求使用</p>
      <Button label="模型设置" variant="ghost" endContent={<Icon name="chevron" />} isDisabled={feedback.busy}
        onClick={() => { onClose(); useStore.getState().setUi({ settingsOpen: true, settingsSection: 'model' }); }} />
    </div>
  </div>;
  // 挂在 body 下，避免 .composer 的 container-type 成为 position: fixed 的包含块导致弹层按输入框局部坐标漂移。
  return typeof document === 'undefined' ? panel : createPortal(panel, document.body);
}
