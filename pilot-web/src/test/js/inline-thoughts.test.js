import test from 'node:test';
import assert from 'node:assert/strict';

import {
  formatReasoningMarkdown,
  splitInlineThoughts,
  summarizeThoughtPreview
} from '../../../frontend/src/lib/inline-thoughts.js';
import { groupBlocksForDisplay } from '../../../frontend/src/lib/assistant-blocks.js';

test('splitInlineThoughts strips <thinking>/<think>/<thought> outside code fences and unglues bold headers', () => {
  const input = '<thinking>**Implementing bounded body snapshot API****Implementing streaming snapshots**</thinking>';
  const parts = splitInlineThoughts(input);
  assert.equal(parts.length, 1);
  assert.equal(parts[0].kind, 'reasoning');
  assert.equal(
    parts[0].text,
    '**Implementing bounded body snapshot API**\n\n**Implementing streaming snapshots**'
  );
  assert.equal(summarizeThoughtPreview(parts[0].text), 'Implementing bounded body snapshot API');
  assert.equal(summarizeThoughtPreview(parts[0].text, true), 'Implementing streaming snapshots');

  const withCode = '说明 `<thinking>` 与：\n```xml\n<thinking>keep</thinking>\n```\n<thought>real</thought>最终回答';
  const codeParts = splitInlineThoughts(withCode);
  assert.deepEqual(codeParts, [
    { kind: 'text', text: '说明 `<thinking>` 与：\n```xml\n<thinking>keep</thinking>\n```\n' },
    { kind: 'reasoning', text: 'real' },
    { kind: 'text', text: '最终回答' }
  ]);
  assert.equal(formatReasoningMarkdown('**A****B**\n\n****\n\n**C**'), '**A**\n\n**B**\n\n****\n\n**C**');
});

test('groupBlocksForDisplay coalesces tools separated by leaked <thinking> commentary into a single Antigravity-style process group', () => {
  const turn = {
    id: 'turn-1',
    type: 'assistant',
    reply: '',
    tools: [],
    toolIndex: {},
    agents: {},
    blocks: [
      {
        blockId: 'b1',
        ordinal: 1,
        kind: 'tool',
        revision: 1,
        settled: true,
        toolCall: { callId: 'c1', name: 'read_file', args: { path: 'A.java' }, status: 'ok' }
      },
      {
        blockId: 'b2',
        ordinal: 2,
        kind: 'text',
        phase: 'commentary',
        revision: 1,
        settled: true,
        text: '<thinking>**Repairing duplicate method insertion****Inspecting damaged region**</thinking>'
      },
      {
        blockId: 'b3',
        ordinal: 3,
        kind: 'tool',
        revision: 1,
        settled: true,
        toolCall: { callId: 'c2', name: 'edit_file', args: { path: 'A.java' }, status: 'ok' }
      },
      {
        blockId: 'b4',
        ordinal: 4,
        kind: 'text',
        phase: 'final_answer',
        revision: 1,
        settled: true,
        text: '已修复完成。'
      }
    ]
  };

  const segments = groupBlocksForDisplay(turn.blocks, turn);
  assert.equal(segments.length, 2);
  assert.equal(segments[0].kind, 'tools');
  assert.equal(segments[0].tools.length, 2);
  assert.equal(segments[0].steps.length, 3);
  assert.equal(segments[0].steps[1].kind, 'thinking');
  assert.equal(segments[0].steps[1].text, '**Repairing duplicate method insertion**\n\n**Inspecting damaged region**');
  assert.equal(segments[1].kind, 'final');
  assert.equal(segments[1].text, '已修复完成。');
});
