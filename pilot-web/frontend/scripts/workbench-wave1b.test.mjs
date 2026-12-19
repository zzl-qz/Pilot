import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import {
  isGenericOrLocalModel,
  readNextStepSuggestionMode,
  shouldFetchNextStepSuggestion,
  writeNextStepSuggestionMode
} from '../src/lib/next-step-suggestion.ts';
import { buildTurnOutputItems } from '../src/components/TurnOutputsStrip.tsx';
import { selectVisiblePrimaryTabs } from '../src/components/Inspector.tsx';
import { extractRewindEntries } from '../src/components/modals/RewindMenuModal.tsx';

function memoryStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem(key) {
      return map.has(key) ? map.get(key) : null;
    },
    setItem(key, value) {
      map.set(key, String(value));
    }
  };
}

test('next-step-suggestion: auto enables remote/relay models and only skips local loopback endpoints', () => {
  assert.equal(isGenericOrLocalModel({ modelProvider: 'generic', modelEndpoint: 'https://tokenmarket.cheap/v1/chat/completions' }), false);
  assert.equal(isGenericOrLocalModel({ modelProvider: 'auto', modelEndpoint: 'https://openrouter.ai/api/v1/chat/completions' }), false);
  assert.equal(isGenericOrLocalModel({ modelProvider: 'openai', modelEndpoint: 'http://127.0.0.1:11434/v1/chat/completions' }), true);
  assert.equal(isGenericOrLocalModel({ modelProvider: 'anthropic', modelEndpoint: 'https://api.anthropic.com/v1/messages' }), false);
  assert.equal(isGenericOrLocalModel({ modelProvider: 'auto', modelEndpoint: 'https://api.openai.com/v1/responses' }), false);

  assert.equal(shouldFetchNextStepSuggestion('auto', { modelProvider: 'generic', modelEndpoint: 'https://tokenmarket.cheap/v1' }), true);
  assert.equal(shouldFetchNextStepSuggestion('auto', { modelProvider: 'generic', modelEndpoint: 'http://127.0.0.1:11434/v1' }), false);
  assert.equal(shouldFetchNextStepSuggestion('auto', { modelProvider: 'openai', modelEndpoint: 'https://api.openai.com/v1/responses' }), true);
  assert.equal(shouldFetchNextStepSuggestion('on', { modelProvider: 'generic', modelEndpoint: 'http://127.0.0.1:11434/v1' }), true);
  assert.equal(shouldFetchNextStepSuggestion('off', { modelProvider: 'openai', modelEndpoint: 'https://api.openai.com/v1/responses' }), false);

  const storage = memoryStorage();
  assert.equal(readNextStepSuggestionMode(storage), 'auto');
  writeNextStepSuggestionMode('on', storage);
  assert.equal(readNextStepSuggestionMode(storage), 'on');
});

test('TurnOutputsStrip hides empty groups and maps non-empty items to Inspector tabs', () => {
  const empty = buildTurnOutputItems({
    agentsTotal: 0,
    agentsRunning: 0,
    planDone: 0,
    planTotal: 0,
    productCount: 0,
    changeCount: 0,
    previewPath: '',
    commandsTotal: 0,
    commandsRunning: 0
  });
  assert.deepEqual(empty, []);

  const populated = buildTurnOutputItems({
    agentsTotal: 2,
    agentsRunning: 1,
    planDone: 1,
    planTotal: 3,
    productCount: 1,
    changeCount: 4,
    previewPath: 'src/App.tsx',
    commandsTotal: 2,
    commandsRunning: 1
  });
  assert.deepEqual(populated.map((item) => item.id), ['agents', 'plan', 'products', 'changes', 'preview', 'commands']);
  assert.equal(populated.find((item) => item.id === 'agents')?.countText, '1/2');
  assert.equal(populated.find((item) => item.id === 'plan')?.countText, '1/3');
  assert.equal(populated.find((item) => item.id === 'preview')?.countText, 'App.tsx');
});

test('Inspector selectVisiblePrimaryTabs hides empty primary tabs while preserving active and fallback tabs', () => {
  const onlyFallback = selectVisiblePrimaryTabs({
    workbenchLayout: 'coding',
    activeTab: 'terminal',
    hasChanges: false,
    hasPreview: false,
    hasBrowser: false,
    hasCommands: false,
    hasProducts: false
  });
  assert.deepEqual(onlyFallback.map((item) => item.id), ['changes', 'browser']);

  const withActivePreview = selectVisiblePrimaryTabs({
    workbenchLayout: 'coding',
    activeTab: 'preview',
    hasChanges: true,
    hasPreview: false,
    hasBrowser: false,
    hasCommands: false,
    hasProducts: false
  });
  assert.deepEqual(withActivePreview.map((item) => item.id), ['changes', 'preview', 'browser']);

  const knowledgeMode = selectVisiblePrimaryTabs({
    workbenchLayout: 'knowledge',
    activeTab: 'products',
    hasChanges: true,
    hasPreview: true,
    hasBrowser: false,
    hasCommands: true,
    hasProducts: true
  });
  assert.deepEqual(knowledgeMode.map((item) => item.id), ['preview', 'products']);
});

test('RewindMenuModal extracts user messages in reverse chronological order without raw button elements', async () => {
  const entries = extractRewindEntries([
    { type: 'user', sequence: 1, text: '第一句话' },
    { type: 'turn', sequence: 2 },
    { type: 'user', sequence: 3, text: '纠正一下', steered: true }
  ]);
  assert.deepEqual(entries, [
    { sequence: 3, text: '纠正一下', steered: true },
    { sequence: 1, text: '第一句话', steered: false }
  ]);

  const modalSrc = await readFile(new URL('../src/components/modals/RewindMenuModal.tsx', import.meta.url), 'utf8');
  assert.equal(/<button\b/.test(modalSrc), false, 'RewindMenuModal must not use bare <button>');
  assert.equal(modalSrc.includes('../ui/index.js'), false, 'RewindMenuModal must import direct ui primitives');
});
