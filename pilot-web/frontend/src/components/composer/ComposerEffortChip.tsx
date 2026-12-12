import { useEffect, useState, type RefObject } from 'react';
import { api } from '../../api.js';
import { EFFORT_LABELS, modelRuntimeControls } from '../../lib/model-settings.js';
import type { ModelRuntimeSettingsView } from '../../types/server.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/index.js';

export function useComposerEffort(open: boolean) {
  const model = useStore(state => state.settingsData?.model);
  const endpoint = useStore(state => state.settingsData?.modelEndpoint);
  const reasoningEffort = useStore(state => state.ui.reasoningEffort || '');
  const [runtime, setRuntime] = useState<ModelRuntimeSettingsView | null>();
  useEffect(() => {
    setRuntime(undefined);
    if (!open || !model || !endpoint) return;
    let live = true;
    api.modelRuntime().then(data => {
      if (live) setRuntime(data?.model === model && data.endpoint === endpoint ? data : null);
    }).catch(() => { if (live) setRuntime(null); });
    return () => { live = false; };
  }, [open, model, endpoint]);
  const controls = runtime && runtime.model === model && runtime.endpoint === endpoint ? modelRuntimeControls(runtime) : null;
  const choices = controls?.efforts.filter(item => item.value && (!controls.legacy || item.value !== 'xhigh')) || [];
  const items = [{ value: '', label: '跟随设置' }, ...choices];
  const selected = items.find(item => item.value === reasoningEffort);
  const label = selected?.label || EFFORT_LABELS[reasoningEffort] || reasoningEffort;
  let hint = '正在读取可用档位…';
  if (!model || !endpoint) hint = '请先配置模型。';
  else if (runtime === null) hint = '无法确认当前模型档位，重新打开菜单可重试。';
  else if (controls) {
    hint = [controls.summary && `模型设置 · ${controls.summary}`, !selected && '原请求档位当前不可选。', controls.hint].filter(Boolean).join(' ');
  }
  return { reasoningEffort, items, label, hint };
}

export function modelPhaseLabel(phase: string): string {
  if (phase === 'EXECUTION') return '执行模型';
  if (phase === 'REPLAN') return '回切规划';
  return '规划模型';
}

interface ComposerEffortChipProps {
  effortOpen: boolean;
  running: boolean;
  effortTriggerRef: RefObject<HTMLButtonElement | null>;
  onToggle: () => void;
  onClose: () => void;
}

export function ComposerEffortChip({
  effortOpen,
  running,
  effortTriggerRef,
  onToggle,
  onClose
}: ComposerEffortChipProps) {
  const { reasoningEffort, items, label, hint } = useComposerEffort(effortOpen);
  const modelPhase = useStore((s) => s.modelPhase);

  return (
    <>
      <div className="perm-picker composer-effort-picker">
        <ActionButton
          id="effort-chip"
          ref={effortTriggerRef}
          className={`composer-choice composer-effort${reasoningEffort ? ' is-active' : ''}`}
          size="sm"
          variant="ghost"
          label={`推理力度：${label}`}
          title={reasoningEffort ? `已请求推理力度：${reasoningEffort}（也可使用 /effort 切换）` : '调整推理力度（/effort）'}
          aria-haspopup="menu"
          aria-expanded={effortOpen}
          aria-controls={effortOpen ? 'effort-menu' : undefined}
          endContent={<Icon name="chevron" className="composer-chevron" />}
          onClick={onToggle}
        >
          <span>{label}</span>
        </ActionButton>
        {effortOpen && (
          <div id="effort-menu" className="composer-permissions composer-flyout" role="menu" aria-label="推理力度">
            <p className="composer-popover-label">推理力度 (/effort)</p>
            <p className="composer-popover-label" role="status">{hint}</p>
            {items.map((item) => (
              <ActionButton
                key={item.value || 'default'}
                className="composer-permission-option"
                variant="ghost"
                size="sm"
                width="100%"
                label={item.label}
                role="menuitemradio"
                aria-checked={reasoningEffort === item.value}
                onClick={() => {
                  useStore.getState().setUi({ reasoningEffort: item.value });
                  onClose();
                  effortTriggerRef.current?.focus({ preventScroll: true });
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text"><strong>{item.label}</strong></span>
                  {reasoningEffort === item.value && <Icon name="check" />}
                </span>
              </ActionButton>
            ))}
          </div>
        )}
      </div>
      {running && modelPhase?.toPhase && (
        <span
          className="composer-phase-badge"
          title={`${modelPhase.model || ''} · ${modelPhase.reason || ''}`.trim()}
        >
          {modelPhaseLabel(modelPhase.toPhase)}
        </span>
      )}
    </>
  );
}
