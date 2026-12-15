import { useId } from 'react';
import { Field } from '@astryxdesign/core/Field';
import type { ModelProfileView } from '../../types/api.js';
import { SelectField } from '../ui/SelectField.js';
import {
  modelProfileOptions,
  REASONING_EFFORT_OPTIONS,
  type ReasoningEffort
} from './schedule-api.js';

interface ScheduleModelFieldsProps {
  profiles: readonly ModelProfileView[];
  modelProfileId: string;
  reasoningEffort: ReasoningEffort;
  onModelProfileChange: (value: string) => void;
  onReasoningEffortChange: (value: ReasoningEffort) => void;
  disabled: boolean;
}

/** 定时任务与周期计划共用的「模型预设 + 推理力度」选择器。 */
export function ScheduleModelFields({
  profiles,
  modelProfileId,
  reasoningEffort,
  onModelProfileChange,
  onReasoningEffortChange,
  disabled
}: ScheduleModelFieldsProps) {
  const profileFieldId = useId();
  const effortFieldId = useId();
  const options = modelProfileOptions(profiles, modelProfileId);

  return (
    <div className="schedule-model-grid">
      <Field label="模型预设" inputID={profileFieldId} isDisabled={disabled} width="100%">
        <SelectField
          id={profileFieldId}
          size="lg"
          disabled={disabled}
          value={modelProfileId}
          onChange={event => onModelProfileChange(event.target.value)}
        >
          {options.map(([key, text]) => (
            <option key={key} value={key}>{text}</option>
          ))}
        </SelectField>
      </Field>
      <Field label="推理力度" inputID={effortFieldId} isDisabled={disabled} width="100%">
        <SelectField
          id={effortFieldId}
          size="lg"
          disabled={disabled}
          value={reasoningEffort}
          onChange={event => onReasoningEffortChange(event.target.value as ReasoningEffort)}
        >
          {REASONING_EFFORT_OPTIONS.map(([key, text]) => (
            <option key={key} value={key}>{text}</option>
          ))}
        </SelectField>
      </Field>
    </div>
  );
}
