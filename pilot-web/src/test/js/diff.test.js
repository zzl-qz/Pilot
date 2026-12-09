import test from 'node:test';
import assert from 'node:assert/strict';

import { hasDiffTruncation, normalizePath, parseDiff } from '../../../frontend/src/lib/diff.js';
import { sumChangeLines } from '../../../frontend/src/lib/changes.js';
import { formatSelectedRangeLabel, statusLetter } from '../../../frontend/src/components/inspector/diff-format.ts';

test('把补丁拆成文件与行，并统计增删', () => {
  const diff = [
    'diff --git a/a.txt b/a.txt',
    'index 111..222 100644',
    '--- a/a.txt',
    '+++ b/a.txt',
    '@@ -1,2 +1,2 @@',
    ' one',
    '-two',
    '+TWO',
    ' end',
    ''
  ].join('\n');

  const files = parseDiff(diff);

  assert.equal(files.length, 1);
  assert.equal(files[0].path, 'a.txt');
  assert.equal(files[0].added, 1);
  assert.equal(files[0].removed, 1);

  const del = files[0].lines.find((line) => line.kind === 'del');
  const add = files[0].lines.find((line) => line.kind === 'add');
  assert.equal(del.text, 'two');
  assert.equal(del.old, 2, '上下文行 one 已占掉第 1 行');
  assert.equal(add.text, 'TWO');
  assert.equal(add.next, 2);
});

test('hunk 里以 --- / +++ 开头的内容仍按代码行处理', () => {
  const diff = [
    'diff --git a/notes.txt b/notes.txt',
    '--- a/notes.txt',
    '+++ b/notes.txt',
    '@@ -1,3 +1,3 @@',
    ' a',
    '--- dash',
    '+++ plus',
    ' b',
    ''
  ].join('\n');

  const file = parseDiff(diff)[0];

  assert.equal(file.added, 1, '整行以 --- 开头的删除行不能被当成文件头');
  assert.equal(file.removed, 1);
  assert.equal(file.lines.filter((line) => line.kind === 'del').length, 1);
  assert.equal(file.lines.filter((line) => line.kind === 'add').length, 1);
  assert.equal(file.lines.find((line) => line.kind === 'del').text, '-- dash');
  assert.equal(file.lines.find((line) => line.kind === 'add').text, '++ plus');
});

test('\\ No newline 是元信息，不占用行号', () => {
  const diff = [
    'diff --git a/a.txt b/a.txt',
    '--- a/a.txt',
    '+++ b/a.txt',
    '@@ -1 +1 @@',
    '-old',
    '\\ No newline at end of file',
    '+new',
    '\\ No newline at end of file',
    ''
  ].join('\n');

  const file = parseDiff(diff)[0];

  assert.equal(file.added, 1);
  assert.equal(file.removed, 1);
  assert.equal(file.lines.find((line) => line.kind === 'del').old, 1);
  assert.equal(file.lines.find((line) => line.kind === 'add').next, 1);
  assert.equal(file.lines.filter((line) => line.kind === 'ctx').length, 0);
});

test('截断提示不占用行号，源码中相同的文本仍正常显示', () => {
  for (const notice of ['… diff 已截断 …', '… 该文件 diff 已截断 …', '… 已省略 600 行 …']) {
    const diff = [
      'diff --git a/a.txt b/a.txt',
      '@@ -4,3 +4,3 @@',
      ` ${notice}`,
      `-${notice}`,
      `+${notice}`,
      notice,
    ].join('\n');
    const [file] = parseDiff(diff);

    assert.deepEqual(file.lines.slice(1), [
      { kind: 'ctx', text: notice, old: 4, next: 4 },
      { kind: 'del', text: notice, old: 5, next: '' },
      { kind: 'add', text: notice, old: '', next: 5 },
    ]);
    assert.equal(hasDiffTruncation(diff), true);
    assert.equal(hasDiffTruncation(`${notice}\r\n`), true);
    assert.equal(hasDiffTruncation(diff.slice(0, -(notice.length + 1))), false);
  }
});

test('多个文件各自计数，末尾换行不会多出一行上下文', () => {
  const diff = [
    'diff --git a/a.txt b/a.txt',
    '--- a/a.txt',
    '+++ b/a.txt',
    '@@ -1 +1 @@',
    '-old',
    '+new',
    'diff --git a/b.txt b/b.txt',
    '--- a/b.txt',
    '+++ b/b.txt',
    '@@ -1 +1 @@',
    '-x',
    '+y',
    ''
  ].join('\n');

  const files = parseDiff(diff);

  assert.deepEqual(files.map((file) => file.path), ['a.txt', 'b.txt']);
  const { added, removed } = sumChangeLines(files);
  assert.deepEqual({ added, removed }, { added: 2, removed: 2 });
});

test('重命名与二进制的文件头都能取到新路径', () => {
  const diff = [
    'diff --git a/old.txt b/new.txt',
    'similarity index 80%',
    'rename from old.txt',
    'rename to new.txt',
    '--- a/old.txt',
    '+++ b/new.txt',
    '@@ -1 +1 @@',
    '-a',
    '+b',
    'diff --git a/image.bin b/image.bin',
    'Binary files a/image.bin and b/image.bin differ',
    ''
  ].join('\n');

  const files = parseDiff(diff);

  assert.equal(files[0].path, 'new.txt');
  assert.equal(files[0].added, 1);
  assert.equal(files[1].path, 'image.bin');
  assert.equal(files[1].added, 0);
  assert.equal(files[1].lines[0].kind, 'meta');
});

test('normalizePath 统一分隔符并去掉 ./', () => {
  assert.equal(normalizePath('src\\main\\App.java'), 'src/main/App.java');
  assert.equal(normalizePath('./a.txt'), 'a.txt');
  assert.equal(normalizePath(null), '');
});

test('statusLetter 与 formatSelectedRangeLabel 格式化单行与多行选区标签', () => {
  assert.equal(statusLetter('??'), 'U');
  assert.equal(statusLetter(' M'), 'M');
  assert.equal(statusLetter('A'), 'A');
  assert.equal(statusLetter(undefined), 'M');

  assert.equal(formatSelectedRangeLabel([]), '已选中代码');
  assert.equal(
    formatSelectedRangeLabel([{ kind: 'add', text: 'x', old: '', next: 42 }]),
    '已选中第 42 行'
  );
  assert.equal(
    formatSelectedRangeLabel([{ kind: 'del', text: 'y', old: 18, next: '' }]),
    '已选中原文件第 18 行'
  );
  assert.equal(
    formatSelectedRangeLabel([
      { kind: 'ctx', text: 'a', old: 10, next: 10 },
      { kind: 'add', text: 'b', old: '', next: 11 },
      { kind: 'add', text: 'c', old: '', next: 12 }
    ]),
    '已选中第 10–12 行（3 行）'
  );
  assert.equal(
    formatSelectedRangeLabel([
      { kind: 'del', text: 'a', old: 5, next: '' },
      { kind: 'add', text: 'b', old: '', next: 5 }
    ]),
    '已选中 2 行（原文件第 5 行 → 第 5 行）'
  );
});
