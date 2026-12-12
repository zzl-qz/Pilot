import type { RefObject } from 'react';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/index.js';

export const EFFORT_ITEMS = [
  { value: '', label: '默认', hint: '跟随模型运行时设置' },
  { value: 'low', label: '低 (Low)', hint: '快速响应，减少思考耗时' },
  { value: 'medium', label: '中 (Medium)', hint: '日常开发均衡档位' },
  { value: 'high', label: '高 (High)', hint: '复杂排查与架构推理' },
  { value: 'max', label: '最高 (Max)', hint: '极限深度推理与多步验证' },
  { value: 'off', label: '关闭', hint: '禁用扩展思考，直出结果' }
] as const;

export function effortChipLabel(effort: string): string {
  switch (effort) {
    case 'low': return '低';
    case 'medium': return '中';
    case 'high': return '高';
    case 'max': return '最高';
    case 'off': return '关';
    default: return '力度';
  }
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
  const reasoningEffort = useStore((s) => s.ui.reasoningEffort || '');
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
          label={`推理力度：${effortChipLabel(reasoningEffort)}`}
          title={reasoningEffort ? `本轮推理力度覆盖：${reasoningEffort}（也可使用 /effort 切换）` : '调整本轮推理力度（/effort）'}
          aria-haspopup="menu"
          aria-expanded={effortOpen}
          aria-controls={effortOpen ? 'effort-menu' : undefined}
          endContent={<Icon name="chevron" className="composer-chevron" />}
          onClick={onToggle}
        >
          <span>{effortChipLabel(reasoningEffort)}</span>
        </ActionButton>
        {effortOpen && (
          <div id="effort-menu" className="composer-permissions composer-flyout" role="menu" aria-label="推理力度">
            <p className="composer-popover-label" aria-hidden="true">本轮推理力度 (/effort)</p>
            {EFFORT_ITEMS.map((item) => (
              <ActionButton
                key={item.value || 'default'}
                className="composer-permission-option"
                variant="ghost"
                size="sm"
                width="100%"
                label={`${item.label} · ${item.hint}`}
                role="menuitemradio"
                aria-checked={reasoningEffort === item.value}
                onClick={() => {
                  useStore.getState().setUi({ reasoningEffort: item.value });
                  onClose();
                  effortTriggerRef.current?.focus({ preventScroll: true });
                }}
              >
                <span className="composer-permission-content">
                  <span className="composer-permission-text"><strong>{item.label}</strong><span>{item.hint}</span></span>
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
