// P0 度量尺子与三条棘轮规则测试
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  collectMetrics,
  countLines,
  findDuplicateBlocks,
  findOrphanTypes,
  findUnreachableTsTypes,
  isGeneratedPath
} from './loc-report.mjs';

test('countLines 与 wc -l 口径一致（统计换行符数）', () => {
  assert.equal(countLines(''), 0);
  assert.equal(countLines('a\nb\nc\n'), 3);
  assert.equal(countLines('a\nb'), 1);
});

test('isGeneratedPath 正确识别生成物路径', () => {
  assert.equal(isGeneratedPath('pilot-web/frontend/src/types/generated/api.ts'), true);
  assert.equal(isGeneratedPath('pilot-web/frontend/src/types/server.generated.ts'), true);
  assert.equal(isGeneratedPath('pilot-web/frontend/src/types/server.ts'), false);
  assert.equal(isGeneratedPath('pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java'), false);
});

test('findDuplicateBlocks 检测 8 行连续规范化重复块并忽略注释/空行/import', () => {
  const repeated = [
    'const a = stepOne(input);',
    'const b = stepTwo(a);',
    'const c = stepThree(b);',
    'const d = stepFour(c);',
    'const e = stepFive(d);',
    'const f = stepSix(e);',
    'const g = stepSeven(f);',
    'return finalize(g);'
  ].join('\n');
  const entries = [
    { path: 'a.ts', text: `import x from 'y';\n// comment\n${repeated}\n` },
    { path: 'b.ts', text: `/* block */\n\n${repeated}\n` }
  ];
  const report = findDuplicateBlocks(entries, 8);
  assert.equal(report.blockCount, 1);
  assert.equal(report.blocks[0].count, 2);
});

test('findOrphanTypes 区分入口类、被引用类与零引用类', () => {
  const entries = [
    { path: 'A.java', text: 'package p;\npublic class ActiveHelper {}\n' },
    { path: 'B.java', text: 'package p;\npublic class Consumer { ActiveHelper h; }\n' },
    { path: 'C.java', text: 'package p;\n@RestController\npublic class MyController {}\n' },
    { path: 'D.java', text: 'package p;\npublic class DeadHelper {}\n' }
  ];
  const orphans = findOrphanTypes(entries);
  const byName = new Map(orphans.map((item) => [item.name, item]));
  assert.equal(byName.has('ActiveHelper'), false);
  assert.equal(byName.get('MyController')?.entryPoint, true);
  assert.equal(byName.get('DeadHelper')?.entryPoint, false);
});

test('findUnreachableTsTypes 区分间接可达嵌套类型与真正死类型', () => {
  const serverEntry = {
    path: 'types/server.ts',
    text: [
      'export interface OuterDto { inner: InnerDto; }',
      'export interface InnerDto { value: string; }',
      'export interface TrulyDeadDto { unused: number; }'
    ].join('\n')
  };
  const consumer = { path: 'api.ts', text: 'import type { OuterDto } from "./types/server.js";\nlet x: OuterDto;' };
  const result = findUnreachableTsTypes([serverEntry, consumer], serverEntry);
  assert.deepEqual(result.externallyUnreferenced.map((d) => d.name), ['InnerDto', 'TrulyDeadDto']);
  assert.deepEqual(result.trulyUnreachable.map((d) => d.name), ['TrulyDeadDto']);
});

test('collectMetrics 产出完整模块统计与合理基线数量级', () => {
  const m = collectMetrics();
  assert.ok(m.summary.lHandLines > 100000);
  assert.ok(m.summary.testLines > 50000);
  assert.equal(m.byModule.length, 5);
  assert.equal(m.summary.generatedLines, 0);
});
