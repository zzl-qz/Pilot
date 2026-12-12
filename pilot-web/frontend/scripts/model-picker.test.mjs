import assert from 'node:assert/strict';
import test from 'node:test';
import { modelProfileChipLabels } from '../src/components/model/model-picker-state.js';
import * as settings from '../src/lib/model-settings.js';
const { CLOUD_MODEL_TEMPLATES, recommendModelCapacity } = settings;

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
  assert.deepEqual(ids, ['openai', 'anthropic', 'gemini', 'deepseek', 'glm', 'zai', 'openrouter']);
  assert.equal(CLOUD_MODEL_TEMPLATES.find(item => item.id === 'glm').endpoint, 'https://open.bigmodel.cn/api/paas/v4/chat/completions');
  assert.equal(CLOUD_MODEL_TEMPLATES.find(item => item.id === 'zai').endpoint, 'https://api.z.ai/api/paas/v4/chat/completions');
  for (const item of CLOUD_MODEL_TEMPLATES) {
    assert.match(item.endpoint, /^https:\/\//);
    assert.ok(item.model.length > 0);
    if (['glm', 'zai'].includes(item.id)) {
      assert.equal(item.contextTokens, null, '由服务端按官方端点和模型确定窗口');
      assert.equal(item.maxOutputTokens, null, '官方输出上限不能覆盖默认预留');
      const update = settings.buildModelUpdate(item);
      assert.equal(update.contextTokens, 0, '覆盖旧端点遗留的窗口，恢复自动');
      assert.equal(update.maxOutputTokens, 0);
      continue;
    }
    assert.ok(item.contextTokens >= 128000);
    assert.ok(item.maxOutputTokens >= 8192);
  }
});

test('模型目录来自服务端，可添加新厂商，老服务端保留原有列表', () => {
  const directory = { auto: '自动识别', pi: 'Pi 新厂商' };
  const current = settings.modelRuntimeControls({
    providerOptions: directory, effective: { provider: 'pi' }, effectiveProtocol: 'chat-completions'
  });
  assert.deepEqual(current.providers, directory);
  assert.match(current.summary, /Pi 新厂商.*Chat Completions/);
  const legacy = settings.modelRuntimeControls({ effective: { provider: 'generic' } });
  assert.deepEqual(Object.keys(legacy.providers), ['auto','generic','openai','deepseek','anthropic','anthropic-compatible','gemini']);
  assert.deepEqual(legacy.protocols.map(([id]) => id), ['openai-responses','anthropic-messages','gemini-generate-content']);
  assert.deepEqual(legacy.efforts.map(item=>item.value), ['', 'off', 'low', 'medium', 'high', 'xhigh', 'max']);
  assert.ok(settings.modelRuntimeControls({effectiveProtocol:'chat-completions'}).providers.glm);
});

test('只在协议、主机与有效端口一致时沿用模型密钥', () => {
  const old = 'https://API.Z.AI:443/api/paas/v4/chat/completions';
  assert.equal(settings.sameModelOrigin(old, 'https://api.z.ai/api/anthropic'), true);
  for (const next of ['https://open.bigmodel.cn', 'https://api.z.ai.example', 'http://api.z.ai',
    'https://api.z.ai:8443', 'https://api.z.ai@other.example', '', 'not a URL']) {
    assert.equal(settings.sameModelOrigin(old, next), false, next);
  }
});

test('GLM 强制思考时只列实际可用档位，并显示已降级字段与生效协议', () => {
  const caps = { model: 'glm-5.4', effective: { provider: 'glm' }, supportedReasoningEfforts: ['low', 'high', 'max'],
    effectiveReasoningEffort: 'low', effectiveProtocol: 'anthropic-messages', rejectedParameters: ['thinking.clear_thinking'] };
  const controls = settings.modelRuntimeControls(caps);
  assert.deepEqual(controls.efforts.map(item => item.value), ['', 'low', 'high', 'max']);
  assert.match(controls.summary, /Anthropic Messages.*低/);
  assert.match(controls.hint, /无法关闭/);
  assert.match(controls.hint, /thinking\.clear_thinking/);
  const toggle = settings.modelRuntimeControls({ ...caps, model: 'glm-4.7', supportedReasoningEfforts: ['off', 'high'], effectiveReasoningEffort: 'enabled' });
  assert.deepEqual(toggle.efforts.map(item => item.label), ['自动', '关闭', '开启']);
  assert.match(toggle.summary, /开启/);
});

test('通用网关同名模型不能套用官方能力，区分未知档位和明确不支持', () => {
  const caps = { model: 'glm-5.4', effective: { provider: 'generic' }, effectiveProtocol: 'chat-completions', supportedReasoningEfforts: null };
  const unknown = settings.modelRuntimeControls(caps);
  assert.deepEqual(unknown.efforts.map(item => item.value), ['', 'off', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max']);
  assert.doesNotMatch(unknown.hint, /无法关闭/);
  const unsupported = settings.modelRuntimeControls({ ...caps, supportedReasoningEfforts: [] });
  assert.deepEqual(unsupported.efforts.map(item => item.value), ['']);
  assert.match(unsupported.hint, /不支持/);
});

test('Chat 仅有思考开关的模型不显示高档，真实力度与 Codex 档位由服务端确定', () => {
  const options = { effectiveProtocol: 'chat-completions', supportedReasoningEfforts: ['off', 'high'], effectiveReasoningEffort: 'high' };
  for (const provider of ['qwen', 'kimi', 'groq', 'minimax']) {
    const toggle = settings.modelRuntimeControls({ ...options, effective: { provider } });
    assert.deepEqual(toggle.efforts.map(item => item.label), ['自动', '关闭', '开启']);
    assert.match(toggle.summary, /推理开启/);
  }
  const mistral = settings.modelRuntimeControls({ ...options, effective: { provider: 'mistral' } });
  assert.equal(mistral.efforts.at(-1).label, '高');
  const codex = settings.modelRuntimeControls({ model:'gpt-5.3-codex', effective:{provider:'openai'}, effectiveProtocol:'openai-responses',
    supportedReasoningEfforts:['low','medium','high','xhigh'], effectiveReasoningEffort:'xhigh' });
  assert.deepEqual(codex.efforts.map(item=>item.value), ['', 'low', 'medium', 'high', 'xhigh']);
  assert.match(codex.summary, /OpenAI Responses.*推理极高/);
  assert.match(codex.hint, /无法关闭/);
  const sol = settings.modelRuntimeControls({ ...options, effective:{provider:'openai'}, supportedReasoningEfforts:['off'], effectiveReasoningEffort:'off' });
  assert.deepEqual(sol.efforts.map(item=>item.value), ['', 'off']);
  assert.match(sol.hint, /工具.*Responses/);
});

test('常见模型家族给出上下文与输出窗口建议，未知模型返回 null', () => {
  assert.deepEqual(recommendModelCapacity('claude-sonnet-4-5'), { contextTokens: 200000, maxOutputTokens: 16000, family: 'Claude' });
  assert.deepEqual(recommendModelCapacity('gemini-2.5-pro'), { contextTokens: 1000000, maxOutputTokens: 32000, family: 'Gemini' });
  for (const model of ['gpt-5.2-codex', 'codex-mini-latest', 'glm-4.7-flash', 'glm-5.4', 'deepseek-v4-pro', 'deepseek-flash',
    'qwen4-max', 'kimi-k3']) {
    assert.equal(recommendModelCapacity(model), null, `${model} 应使用服务端能力，不使用旧窗口和输出预留`);
  }
  assert.deepEqual(recommendModelCapacity('deepseek-reasoner'), { contextTokens: 128000, maxOutputTokens: 8192, family: 'DeepSeek' });
  assert.equal(recommendModelCapacity('my-custom-finetune-v1'), null);
});
