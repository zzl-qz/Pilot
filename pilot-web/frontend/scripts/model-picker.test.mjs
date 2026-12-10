import assert from 'node:assert/strict';
import test from 'node:test';
import { modelProfileChipLabels } from '../src/components/model/model-picker-state.js';
import { CLOUD_MODEL_TEMPLATES, recommendModelCapacity } from '../src/lib/model-settings.js';

const profile = {
  id: 'local', name: '本机', endpoint: 'http://127.0.0.1:11434/v1', model: 'local-model',
  apiKeySet: false, apiKeyMasked: '', contextTokens: null, maxOutputTokens: null,
  childModel: '', active: false, fallback: true
};

test('备用免密钥预设同时展示两个状态，并在提示中说明端点和状态', () => {
  const labels = modelProfileChipLabels(profile);
  assert.equal(labels.fallback, '备用');
  assert.equal(labels.keyless, '免密钥');
  assert.equal(labels.title, 'local-model · http://127.0.0.1:11434/v1 · 故障转移备用 · 免密钥');
});

test('已配置密钥且非备用的预设不显示误导性状态标签', () => {
  const labels = modelProfileChipLabels({ ...profile, apiKeySet: true, fallback: false });
  assert.equal(labels.fallback, '');
  assert.equal(labels.keyless, '');
  assert.match(labels.title, /已配置 API Key$/);
});

test('已配置脱敏密钥时在提示中展示掩码', () => {
  const labels = modelProfileChipLabels({ ...profile, apiKeySet: true, apiKeyMasked: 'sk-***99', fallback: true });
  assert.equal(labels.fallback, '备用');
  assert.equal(labels.keyless, '');
  assert.match(labels.title, /已配置 API Key（sk-\*\*\*99）$/);
});

test('云端模型一键模板覆盖主流厂商并给出标准端点与推荐窗口', () => {
  const ids = CLOUD_MODEL_TEMPLATES.map(item => item.id);
  assert.deepEqual(ids, ['openai', 'anthropic', 'gemini', 'deepseek', 'openrouter']);
  for (const item of CLOUD_MODEL_TEMPLATES) {
    assert.match(item.endpoint, /^https:\/\//);
    assert.ok(item.model.length > 0);
    assert.ok(item.contextTokens >= 128000);
    assert.ok(item.maxOutputTokens >= 8192);
  }
});

test('常见模型家族给出上下文与输出窗口建议，未知模型返回 null', () => {
  assert.deepEqual(recommendModelCapacity('claude-sonnet-4-5'), { contextTokens: 200000, maxOutputTokens: 16000, family: 'Claude' });
  assert.deepEqual(recommendModelCapacity('gemini-2.5-pro'), { contextTokens: 1000000, maxOutputTokens: 32000, family: 'Gemini' });
  assert.deepEqual(recommendModelCapacity('gpt-5.2-codex'), { contextTokens: 256000, maxOutputTokens: 32000, family: 'OpenAI 推理/编程' });
  assert.deepEqual(recommendModelCapacity('deepseek-reasoner'), { contextTokens: 128000, maxOutputTokens: 8192, family: 'DeepSeek' });
  assert.equal(recommendModelCapacity('my-custom-finetune-v1'), null);
});
