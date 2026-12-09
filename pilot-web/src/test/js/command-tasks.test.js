import test from 'node:test';
import assert from 'node:assert/strict';
import {
  commandStatusLabel,
  commandTaskTone,
  countCommandTasks,
  filterCommandTasks,
  formatCommandDuration,
  isCommandActive,
  isCommandError,
  mergeCommandLog,
  parseAnsiSegments,
  sliceLineWithMatches,
  splitAnsiLines,
  stripAnsi
} from '../../../frontend/src/lib/command-tasks.js';

const empty = () => ({ text: '', offset: 0, trimmed: 0, truncated: false, eof: false });

test('命令运行中和停止中保持活跃，终态不再可停止', () => {
  assert.equal(isCommandActive('RUNNING'), true);
  assert.equal(isCommandActive(' stopping '), true);
  for (const status of ['COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED', 'OUTPUT_LIMIT', undefined]) {
    assert.equal(isCommandActive(status), false);
  }
  assert.equal(commandStatusLabel('STOPPING'), '停止中');
  assert.equal(commandStatusLabel('INTERRUPTED'), '已中断');
  assert.equal(commandStatusLabel('future-status'), '未知状态');
});

test('连续分片使用服务端码点游标，不用 UTF-16 字符串长度推算', () => {
  const first = mergeCommandLog(empty(), { offset: 0, nextOffset: 2, text: 'A😀', eof: false });
  assert.equal(first.offset, 2);
  const second = mergeCommandLog(first, { offset: 2, nextOffset: 3, text: 'B', eof: true });
  assert.equal(second.text, 'A😀B');
  assert.equal(second.offset, 3);
  assert.equal(second.eof, true);
  assert.equal(first.text, 'A😀', '合并不修改原状态');
});

test('重复和重叠响应按码点去重，包括 emoji', () => {
  const first = mergeCommandLog(empty(), { offset: 0, nextOffset: 3, text: 'A😀B' });
  assert.deepEqual(mergeCommandLog(first, { offset: 0, nextOffset: 3, text: 'A😀B' }), first);
  const overlap = mergeCommandLog(first, { offset: 1, nextOffset: 5, text: '😀BCD' });
  assert.equal(overlap.text, 'A😀BCD');
  assert.equal(overlap.offset, 5);
});

test('晚到的旧响应不回退游标、内容或 EOF，仍保留服务端截断标记', () => {
  const current = { ...empty(), text: 'abc', offset: 3, eof: true };
  const merged = mergeCommandLog(current, { offset: 0, nextOffset: 2, text: 'ab', eof: false, truncated: true });
  assert.equal(merged.text, 'abc');
  assert.equal(merged.offset, 3);
  assert.equal(merged.eof, true);
  assert.equal(merged.truncated, true);
});

test('空的最新响应可标记 EOF，重复响应不能清除 EOF，新数据可以清除', () => {
  const current = { ...empty(), text: 'ab', offset: 2 };
  const ended = mergeCommandLog(current, { offset: 2, nextOffset: 2, text: '', eof: true });
  assert.equal(ended.eof, true);
  assert.equal(mergeCommandLog(ended, { offset: 0, nextOffset: 2, text: 'ab', eof: false }).eof, true);
  const continued = mergeCommandLog(ended, { offset: 2, nextOffset: 3, text: 'c', eof: false });
  assert.equal(continued.text, 'abc');
  assert.equal(continued.eof, false);
});

test('游标出现缺口时不拼接不连续日志，并按码点记录被省略内容', () => {
  const current = { ...empty(), text: 'A😀', offset: 4, trimmed: 2 };
  const merged = mergeCommandLog(current, { offset: 7, nextOffset: 9, text: '后续', eof: false });
  assert.equal(merged.text, '后续');
  assert.equal(merged.offset, 9);
  assert.equal(merged.trimmed, 7);
});

test('UI 长度限制保留末尾且不会留下孤立的低代理项', () => {
  const merged = mergeCommandLog(empty(), { offset: 0, nextOffset: 3, text: 'A😀B', truncated: true }, 2);
  assert.equal(merged.text, 'B');
  assert.equal(merged.trimmed, 2);
  assert.equal(merged.offset, 3);
  assert.equal(merged.truncated, true);
  const fullPair = mergeCommandLog(empty(), { offset: 0, nextOffset: 2, text: 'A😀' }, 2);
  assert.equal(fullPair.text, '😀');
  assert.equal(fullPair.trimmed, 1);
});

test('截断后继续追加仍按服务端游标去重并累加省略数量', () => {
  const first = mergeCommandLog(empty(), { offset: 0, nextOffset: 6, text: 'abcdef' }, 4);
  const second = mergeCommandLog(first, { offset: 4, nextOffset: 8, text: 'efgh' }, 4);
  assert.equal(second.text, 'efgh');
  assert.equal(second.trimmed, 4);
  assert.equal(second.offset, 8);
  assert.equal(mergeCommandLog(second, { offset: 8, nextOffset: 8, text: '', eof: true }, 0).text, '');
});

test('缺失或无效游标不破坏已显示内容', () => {
  const current = { ...empty(), text: 'abc', offset: 3 };
  assert.deepEqual(mergeCommandLog(current, null), current);
  assert.deepEqual(mergeCommandLog(current, { offset: 4, nextOffset: 2, text: 'x' }), current);
});

test('终端颜色与光标序列在展示前被剥掉，正文和换行保留', () => {
  assert.equal(stripAnsi('\u001b[32mgreen\u001b[0m text'), 'green text');
  assert.equal(stripAnsi('\u001b[2K\u001b[1Gdownloading 10%'), 'downloading 10%');
  assert.equal(stripAnsi('\u001b]0;title\u0007line'), 'line');
  assert.equal(stripAnsi('\u001b]8;;https://example.com\u0007link\u001b]8;;\u0007'), 'link');
  assert.equal(stripAnsi('a\rb\nc'), 'ab\nc', '进度条回车去掉，真正的换行保留');
  assert.equal(stripAnsi('a\r\nb'), 'a\r\nb');
  assert.equal(stripAnsi(null), '');
});

test('parseAnsiSegments 解析标准与复合 SGR、局部重置及扩展色，并安全剥离异常控制序列', () => {
  assert.deepEqual(parseAnsiSegments(''), []);
  assert.deepEqual(parseAnsiSegments(null), []);
  assert.deepEqual(parseAnsiSegments('plain text'), [{ text: 'plain text', classes: [] }]);

  assert.deepEqual(
    parseAnsiSegments('\u001b[1;31mFAIL\u001b[0m \u001b[32mPASS\u001b[m \u001b[96minfo\u001b[39m'),
    [
      { text: 'FAIL', classes: ['ansi-bold', 'ansi-red'] },
      { text: ' ', classes: [] },
      { text: 'PASS', classes: ['ansi-green'] },
      { text: ' ', classes: [] },
      { text: 'info', classes: ['ansi-cyan'] }
    ]
  );

  // 嵌套修饰与局部重置：22 仅清除 bold/dim，保留前景色；39 仅重置前景色，保留修饰
  assert.deepEqual(
    parseAnsiSegments('\u001b[2;33mwarn \u001b[22msteady\u001b[39m clear\u001b[0m'),
    [
      { text: 'warn ', classes: ['ansi-dim', 'ansi-yellow'] },
      { text: 'steady', classes: ['ansi-yellow'] },
      { text: ' clear', classes: [] }
    ]
  );

  // 30-37 与 90-97 完整映射
  assert.deepEqual(
    parseAnsiSegments('\u001b[34mB\u001b[35mM\u001b[90mG\u001b[97mW\u001b[0m'),
    [
      { text: 'B', classes: ['ansi-blue'] },
      { text: 'M', classes: ['ansi-magenta'] },
      { text: 'G', classes: ['ansi-gray'] },
      { text: 'W', classes: ['ansi-white'] }
    ]
  );

  // 256 色与 24-bit TrueColor 不得把 2/5 参数误判为 dim/blink
  const extended = parseAnsiSegments('\u001b[38;2;255;120;0mrgb\u001b[38;5;9mhiRed\u001b[38:2::10:20:30mcolon\u001b[0m');
  assert.deepEqual(extended, [
    { text: 'rgb', classes: [] },
    { text: 'hiRed', classes: ['ansi-red'] },
    { text: 'colon', classes: [] }
  ]);

  // 非 SGR CSI、OSC、私有光标序列与未闭合 ESC 安全清除且与 stripAnsi 一致
  const dirty = '\u001b]0;win\u0007\u001b[?25l\u001b[2K\u001b[36mok\u001b[0m\u001b[?25h\u001b[999';
  const parsed = parseAnsiSegments(dirty);
  assert.deepEqual(parsed, [{ text: 'ok', classes: ['ansi-cyan'] }]);
  assert.equal(parsed.map((seg) => seg.text).join(''), stripAnsi(dirty));
});

test('splitAnsiLines 与 sliceLineWithMatches 保留跨行样式并支持跨片段关键词高亮', () => {
  const lines = splitAnsiLines(parseAnsiSegments('\u001b[31merr line 1\nerr line 2\u001b[0m\nnormal\n'));
  assert.equal(lines.length, 3);
  assert.deepEqual(lines[0], [{ text: 'err line 1', classes: ['ansi-red'] }]);
  assert.deepEqual(lines[1], [{ text: 'err line 2', classes: ['ansi-red'] }]);
  assert.deepEqual(lines[2], [{ text: 'normal', classes: [] }]);

  // 搜索词跨越两个 ANSI 颜色片段（err + or）仍能完整命中并保留各自颜色类
  const cross = parseAnsiSegments('\u001b[31merr\u001b[0mor happened');
  const highlighted = sliceLineWithMatches(cross, 'ERROR');
  assert.equal(highlighted.matchCount, 1);
  assert.deepEqual(highlighted.parts, [
    { text: 'err', classes: ['ansi-red'], match: true },
    { text: 'or', classes: [], match: true },
    { text: ' happened', classes: [], match: false }
  ]);
});

test('命令筛选统计、状态语义色调与耗时格式化 helper 对齐契约', () => {
  const tasks = [
    { taskId: 't1', command: 'npm test', status: 'COMPLETED', exitCode: 0, startedAt: '2026-12-09T00:00:00.000Z', finishedAt: '2026-12-09T00:00:00.063Z' },
    { taskId: 't2', command: 'lsof -i :5185', status: 'FAILED', exitCode: 1, startedAt: '2026-12-09T00:00:00.000Z', finishedAt: '2026-12-09T00:00:00.124Z' },
    { taskId: 't3', command: 'python3 -m http.server', status: 'CANCELLED', exitCode: 143, startedAt: '2026-12-09T00:00:00.000Z', finishedAt: '2026-12-09T00:01:35.000Z' },
    { taskId: 't4', command: 'vite build --watch', status: 'RUNNING', exitCode: null, startedAt: '2026-12-09T00:00:00.000Z' }
  ];

  assert.equal(commandTaskTone(tasks[0]), 'ok');
  assert.equal(commandTaskTone(tasks[1]), 'danger');
  assert.equal(commandTaskTone(tasks[2]), 'cancelled');
  assert.equal(commandTaskTone(tasks[3]), 'running');
  assert.equal(commandTaskTone({ status: 'COMPLETED', exitCode: 2 }), 'danger');
  assert.equal(commandTaskTone({ status: 'TIMED_OUT', exitCode: null }), 'danger');

  assert.equal(isCommandError(tasks[0]), false);
  assert.equal(isCommandError(tasks[1]), true);
  assert.equal(isCommandError(tasks[2]), true);
  assert.equal(isCommandError(tasks[3]), false);

  assert.deepEqual(countCommandTasks(tasks), { all: 4, running: 1, error: 2 });
  assert.deepEqual(filterCommandTasks(tasks, 'all').map((t) => t.taskId), ['t1', 't2', 't3', 't4']);
  assert.deepEqual(filterCommandTasks(tasks, 'running').map((t) => t.taskId), ['t4']);
  assert.deepEqual(filterCommandTasks(tasks, 'error').map((t) => t.taskId), ['t2', 't3']);

  assert.equal(formatCommandDuration(tasks[0], false), '63ms');
  assert.equal(formatCommandDuration(tasks[1], false), '124ms');
  assert.equal(formatCommandDuration(tasks[2], false), '1m 35s');
  assert.equal(formatCommandDuration(tasks[3], true, Date.parse('2026-12-09T00:00:04.200Z')), '4.2s');
  assert.equal(
    formatCommandDuration({ startedAt: 1000, finishedAt: 120900 }, false),
    '1m 59s',
    '边界毫秒不得四舍五入出 1m 60s'
  );
});
