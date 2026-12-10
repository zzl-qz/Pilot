// 已遵守 Clean Code 规范版本：v1.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  checkFileHeader,
  checkFileLineLimit,
  checkForbiddenIdentifiers,
  checkLineWidthLimit,
  checkPublicDocExamples,
  checkSwallowedCatches
} from './clean-code-rules.mjs';
import { checkJavaMethodLengths } from './clean-code-functions.mjs';
import { inspectSourceFiles } from './clean-code-check.mjs';

test('clean-code checker passes on its own implementation files', () => {
  const violations = inspectSourceFiles([
    'scripts/clean-code-rules.mjs',
    'scripts/clean-code-functions.mjs',
    'scripts/clean-code-check.mjs',
    'scripts/clean-code-check.test.mjs'
  ]);
  assert.deepEqual(violations, []);
});

test('checkFileHeader rejects missing header and allows shebang before header', () => {
  assert.equal(checkFileHeader('a.ts', ['export const value = 1;']).length, 1);
  assert.equal(checkFileHeader('a.mjs', ['#!/usr/bin/env node', '// 已遵守 Clean Code 规范版本：v1.0']).length, 0);
});

test('checkFileLineLimit and checkLineWidthLimit enforce 300-line and 120-column bounds', () => {
  const exactLines = Array.from({ length: 300 }, () => 'const value = 1;');
  assert.equal(checkFileLineLimit('ok.ts', exactLines).length, 0);
  assert.equal(checkFileLineLimit('big.ts', [...exactLines, 'const extra = 2;']).length, 1);
  assert.equal(checkLineWidthLimit('wide.ts', ['a'.repeat(121)]).length, 1);
});

test('checkSwallowedCatches detects empty catch, promise swallow, and bare except', () => {
  const sample = [
    'try { run(); } catch (ignored) { /* ignore */ }',
    'load().catch(() => null);',
    'except:'
  ].join('\n');
  assert.equal(checkSwallowedCatches('bad.ts', sample).length, 3);
});

test('checkForbiddenIdentifiers flags abbreviations, catch single-letter, and non-loop single-letter', () => {
  const lines = [
    'for (let i = 0; i < 3; i++) {}',
    'const svc = createService();',
    'const x = 1;',
    'try { run(); } catch (e) { throw e; }'
  ];
  const violations = checkForbiddenIdentifiers('names.ts', lines);
  assert.equal(violations.length, 3);
  assert.equal(violations[0].ruleId, 'forbidden-abbreviation');
  assert.equal(violations[1].ruleId, 'single-letter-variable');
  assert.equal(violations[2].ruleId, 'single-letter-variable');
});

test('checkJavaMethodLengths flags Java methods over 20 effective lines', () => {
  const body = Array.from({ length: 22 }, (unusedItem, index) => `    int count${index} = ${index};`);
  const lines = ['class Sample {', '  void runTask() {', ...body, '  }', '}'];
  const violations = checkJavaMethodLengths('Sample.java', lines);
  assert.equal(violations.length, 1);
  assert.equal(violations[0].ruleId, 'function-too-long');
});

test('checkJavaMethodLengths enforces 4-parameter limit while ignoring generic commas', () => {
  const validLines = [
    'class Sample {',
    '  /** Example: ok(map, 2, 3, 4) */',
    '  void ok(Map<String, Integer> map, int two, int three, int four) {',
    '  }',
    '}'
  ];
  assert.equal(checkJavaMethodLengths('Sample.java', validLines).length, 0);
  const badLines = [
    'class Sample {',
    '  void tooMany(int one, int two, int three, int four, int five) {',
    '  }',
    '}'
  ];
  const violations = checkJavaMethodLengths('Sample.java', badLines);
  assert.equal(violations.length, 1);
  assert.equal(violations[0].ruleId, 'too-many-parameters');
});

test('checkPublicDocExamples flags exported functions lacking doc example', () => {
  assert.equal(checkPublicDocExamples('api.ts', ['export function loadSession() {}'], '.ts').length, 1);
  const documented = ['/** Loads session. @example loadSession() */', 'export function loadSession() {}'];
  assert.equal(checkPublicDocExamples('api.ts', documented, '.ts').length, 0);
});
