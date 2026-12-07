import test from 'node:test';
import assert from 'node:assert/strict';
import { detectCodeLanguage, mergeTokensWithWordDiff, tokenizeCodeLine, tokenizeCodeLines } from '../src/lib/code-highlight.ts';

test('detectCodeLanguage maps common source extensions and returns null for plain text', () => {
  assert.equal(detectCodeLanguage('src/App.tsx'), 'ts');
  assert.equal(detectCodeLanguage('Service.java'), 'java');
  assert.equal(detectCodeLanguage('script.py'), 'py');
  assert.equal(detectCodeLanguage('query.sql'), 'sql');
  assert.equal(detectCodeLanguage('README.md'), 'md');
  assert.equal(detectCodeLanguage('Dockerfile'), 'sh');
  assert.equal(detectCodeLanguage('notes.txt'), null);
});

test('tokenizeCodeLine highlights keywords, types, strings, numbers, functions and comments', () => {
  const tokens = tokenizeCodeLine('public final int count = parse("ok", 42); // note', 'java');
  assert.ok(tokens.some(t => t.kind === 'kw' && t.text === 'public'));
  assert.ok(tokens.some(t => t.kind === 'fn' && t.text === 'parse'));
  assert.ok(tokens.some(t => t.kind === 'str' && t.text === '"ok"'));
  assert.ok(tokens.some(t => t.kind === 'num' && t.text === '42'));
  assert.ok(tokens.some(t => t.kind === 'com' && t.text === '// note'));
  assert.equal(tokens.map(t => t.text).join(''), 'public final int count = parse("ok", 42); // note');
});

test('tokenizeCodeLines tracks multi-line block comments, annotations, JSON keys and XML tags', () => {
  const javaLines = [
    '@Override',
    '/* start comment',
    '   still comment */',
    'return Helper.run(10);'
  ];
  const javaTokens = tokenizeCodeLines(javaLines, 'java');
  assert.equal(javaTokens[0][0].kind, 'type');
  assert.equal(javaTokens[0][0].text, '@Override');
  assert.equal(javaTokens[1][0].kind, 'com');
  assert.equal(javaTokens[2][0].kind, 'com');
  assert.ok(javaTokens[3].some(t => t.kind === 'kw' && t.text === 'return'));
  assert.ok(javaTokens[3].some(t => t.kind === 'type' && t.text === 'Helper'));
  assert.ok(javaTokens[3].some(t => t.kind === 'fn' && t.text === 'run'));

  const jsonTokens = tokenizeCodeLine('  "model": "gemini-2.5-pro"', 'json');
  assert.ok(jsonTokens.some(t => t.kind === 'attr' && t.text === '"model"'));
  assert.ok(jsonTokens.some(t => t.kind === 'str' && t.text === '"gemini-2.5-pro"'));

  const xmlTokens = tokenizeCodeLines(['<!-- multi', 'line --><div class="box">ok</div>'], 'xml');
  assert.equal(xmlTokens[0][0].kind, 'com');
  assert.ok(xmlTokens[1].some(t => t.kind === 'com' && t.text === 'line -->'));
  assert.ok(xmlTokens[1].some(t => t.kind === 'tag' && t.text === '<div'));
  assert.ok(xmlTokens[1].some(t => t.kind === 'attr' && t.text === 'class'));
  assert.ok(xmlTokens[1].some(t => t.kind === 'str' && t.text === '"box"'));
});

test('mergeTokensWithWordDiff preserves exact text while keeping both syntax kinds and word-diff marks', () => {
  const line = 'const count = 42;';
  const tokens = tokenizeCodeLine(line, 'ts');
  const wordDiff = [
    { text: 'const ', changed: false },
    { text: 'count', changed: true },
    { text: ' = ', changed: false },
    { text: '42', changed: true },
    { text: ';', changed: false }
  ];
  const merged = mergeTokensWithWordDiff(tokens, wordDiff);
  assert.equal(merged.map(s => s.text).join(''), line);
  assert.ok(merged.some(s => s.kind === 'kw' && s.text === 'const' && !s.changed));
  assert.ok(merged.some(s => s.kind === 'plain' && s.text === 'count' && s.changed));
  assert.ok(merged.some(s => s.kind === 'num' && s.text === '42' && s.changed));
});
