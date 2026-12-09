import assert from 'node:assert/strict';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import { loadMarkdownModules, freshShape, shape } from './markdown-test-dom.mjs';

/**
 * 流式 Markdown 的结构不变量。
 *
 * <p>核心断言只有一句：**任意前缀、任意分片下，增量渲染出来的 DOM 必须等于把这段前缀
 * 一次性解析出来的 DOM**。这条不成立时，界面就会出现半截标题、重复段落一类残影。
 * 另外要求 repairs 恒为 0：一旦触发了兜底重建，说明增量路径已经算错，测试必须失败，
 * 不能因为「兜底修好了」就把 bug 放过去。
 */

const { FakeNode, markdownBlockRecords, patchMarkdownBlock, createBlockStreamRenderer } = await loadMarkdownModules();
const here = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(here, '../../..');
const MAX_CORPUS_FILES = 25;

function compareAscii(a, b) {
  return a < b ? -1 : a > b ? 1 : 0;
}

function collectMarkdownFiles(dir, out = []) {
  if (!existsSync(dir)) return out;
  const entries = readdirSync(dir, { withFileTypes: true }).sort((a, b) => compareAscii(a.name, b.name));
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) collectMarkdownFiles(full, out);
    else if (entry.isFile() && entry.name.endsWith('.md')) out.push(full);
  }
  return out;
}

/** 从仓库真实文档、技能与提示词中均衡抽样，覆盖表格、列表、代码围栏、frontmatter 与中英文正文。 */
function discoverCorpusFiles(limit = MAX_CORPUS_FILES) {
  const docsDir = existsSync(path.join(repoRoot, 'docs'))
    ? path.join(repoRoot, 'docs')
    : path.join(repoRoot, 'docs-public');
  const buckets = [
    ['README.md', 'AGENTS.md'].map((name) => path.join(repoRoot, name)).filter((file) => existsSync(file)),
    collectMarkdownFiles(docsDir),
    collectMarkdownFiles(path.join(repoRoot, 'pilot-core', 'src', 'main', 'resources', 'skills')),
    collectMarkdownFiles(path.join(repoRoot, 'pilot-core', 'src', 'main', 'resources', 'prompts')),
  ];
  const seen = new Set();
  const picked = [];
  for (let index = 0; picked.length < limit; index += 1) {
    let added = false;
    for (const bucket of buckets) {
      if (index >= bucket.length) continue;
      added = true;
      const file = bucket[index];
      if (!seen.has(file)) {
        seen.add(file);
        picked.push(file);
        if (picked.length >= limit) break;
      }
    }
    if (!added) break;
  }
  return picked;
}

function rendererFor(parse = (lines, offset, options) => markdownBlockRecords(lines, offset, options)) {
  const host = new FakeNode('div');
  return { host, renderer: createBlockStreamRenderer(host, { parse, patch: patchMarkdownBlock }) };
}

/** 块区间必须有限、非空、按解析顺序不重叠。 */
function sound(blocks) {
  let previousEnd = -Infinity;
  for (const block of blocks) {
    if (!Number.isFinite(block.start) || !Number.isFinite(block.end)) return false;
    if (!(block.end > block.start) || block.start < previousEnd) return false;
    previousEnd = block.end;
  }
  return true;
}

/** 带种子的伪随机数，失败可复现，不受机器/时序影响。 */
function rng(seed) {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6D2B79F5) >>> 0;
    let value = state;
    value = Math.imul(value ^ (value >>> 15), 1 | value);
    value = (value + Math.imul(value ^ (value >>> 7), 61 | value)) ^ value;
    return ((value ^ (value >>> 14)) >>> 0) / 4294967296;
  };
}

function pick(rand, list) {
  return list[Math.floor(rand() * list.length)];
}

const WORDS = ['指纹', '账本', '验证', '结论', '证据', '回归', '断言', '复现', '区块', '渲染', '流式', '标题', '结论卡'];

function phrase(rand, count = 3 + Math.floor(rand() * 5)) {
  return Array.from({ length: count }, () => pick(rand, WORDS)).join('');
}

/** 随机拼一份覆盖所有块类型的 Markdown；标题/分隔线刻意高频出现，正是残影最容易发生的地方。 */
function generateDoc(rand) {
  const parts = [];
  const blocks = 6 + Math.floor(rand() * 10);
  for (let index = 0; index < blocks; index += 1) {
    switch (Math.floor(rand() * 10)) {
      case 0: parts.push(`## ${phrase(rand)}`); break;
      case 1: parts.push(`### ${phrase(rand, 2)}`); break;
      case 2: parts.push('---'); break;
      case 3: parts.push(`- ${phrase(rand)}\n- ${phrase(rand)}`); break;
      case 4: parts.push(`1. ${phrase(rand)}\n2. ${phrase(rand)}`); break;
      case 5: parts.push(`> ${phrase(rand)}`); break;
      case 6: parts.push('```ts\nconst value = ' + Math.floor(rand() * 99) + ';\n```'); break;
      case 7: parts.push(`| 列 | 值 |\n| --- | --- |\n| ${phrase(rand, 2)} | ${Math.floor(rand() * 99)} |`); break;
      case 8: parts.push(`段落 \`${phrase(rand, 2)}\` 与 **${phrase(rand, 2)}**：${phrase(rand)}`); break;
      default: parts.push(`${phrase(rand)}\n${phrase(rand)}`);
    }
    if (rand() < 0.8) {
      parts.push('');
    }
  }
  return parts.join('\n');
}

function chunkPlan(text, sizes, rand) {
  const plan = [];
  let end = 0;
  while (end < text.length) {
    end = Math.min(text.length, end + pick(rand, sizes));
    plan.push(end);
  }
  return plan;
}

test('随机语料：每一帧都必须等于同一前缀的一次性解析结果', () => {
  for (let seed = 1; seed <= 12; seed += 1) {
    const rand = rng(seed);
    const text = generateDoc(rand);
    const { host, renderer } = rendererFor();
    for (const end of chunkPlan(text, [1, 2, 3, 4, 7, 11], rand)) {
      const prefix = text.slice(0, end);
      renderer.update(prefix, { streaming: true });
      assert.equal(renderer.repairs, 0, `seed=${seed} 第 ${end} 个字符处触发了兜底重建`);
      assert.ok(sound(renderer.blocks), `seed=${seed} 第 ${end} 个字符处块区间不合法`);
      assert.deepEqual(shape(host), freshShape(markdownBlockRecords, prefix, { streaming: true }),
        `seed=${seed} 第 ${end} 个字符处渲染结果与整篇解析不一致`);
    }
    renderer.update(text, { streaming: false });
    assert.equal(renderer.repairs, 0, `seed=${seed} 收尾触发了兜底重建`);
    assert.deepEqual(shape(host), freshShape(markdownBlockRecords, text, { streaming: false }),
      `seed=${seed} 收尾渲染结果与整篇解析不一致`);
  }
});

test('文本回退（预览作废、重连回退）时同样必须等于一次性解析结果', () => {
  for (let seed = 21; seed <= 26; seed += 1) {
    const rand = rng(seed);
    const text = generateDoc(rand);
    const { host, renderer } = rendererFor();
    const frontier = [];
    let end = 0;
    while (end < text.length) {
      end = Math.min(text.length, end + pick(rand, [1, 3, 5, 9]));
      frontier.push(end);
    }
    const plan = [];
    // 先长到一半，回退几次，再一路长到底：模拟「预览被丢弃后从已落库正文重新长」。
    for (const step of frontier.slice(0, Math.ceil(frontier.length / 2))) plan.push(step);
    for (let index = 0; index < 4; index += 1) {
      plan.push(Math.max(1, Math.floor(plan[Math.floor(rand() * plan.length)] * (0.3 + rand() * 0.6))));
    }
    for (const step of frontier) plan.push(step);

    for (const step of plan) {
      const prefix = text.slice(0, step);
      renderer.update(prefix, { streaming: true });
      assert.equal(renderer.repairs, 0, `seed=${seed} 第 ${step} 个字符处触发了兜底重建`);
      assert.ok(sound(renderer.blocks), `seed=${seed} 第 ${step} 个字符处块区间不合法`);
      assert.deepEqual(shape(host), freshShape(markdownBlockRecords, prefix, { streaming: true }),
        `seed=${seed} 回退到第 ${step} 个字符时渲染结果与整篇解析不一致`);
    }
    renderer.update(text, { streaming: false });
    assert.deepEqual(shape(host), freshShape(markdownBlockRecords, text),
      `seed=${seed} 收尾渲染结果与整篇解析不一致`);
  }
});

test('整段文本被整体替换（重放历史、同一实例换消息）时也必须等于一次性解析结果', () => {
  const rand = rng(99);
  const first = generateDoc(rand);
  const second = generateDoc(rand);
  const { host, renderer } = rendererFor();
  for (let end = 1; end <= first.length; end += 23) {
    renderer.update(first.slice(0, end), { streaming: true });
  }
  for (let end = 1; end <= second.length; end += 17) {
    const prefix = second.slice(0, end);
    renderer.update(prefix, { streaming: true });
    assert.equal(renderer.repairs, 0, `替换到第 ${end} 个字符处触发了兜底重建`);
    assert.deepEqual(shape(host), freshShape(markdownBlockRecords, prefix, { streaming: true }),
      `替换到第 ${end} 个字符时渲染结果与整篇解析不一致`);
  }
});

test('仓库真实 Markdown 语料：分片流式从不触发兜底，块区间与最终渲染都和整篇解析一致', () => {
  const files = discoverCorpusFiles();
  assert.ok(files.length >= 10, '仓库 Markdown 语料过少，覆盖不到真实构造');
  for (const file of files) {
    const label = path.relative(repoRoot, file).replace(/\\/g, '/');
    const text = readFileSync(file, 'utf8').replace(/\r\n/g, '\n');
    const expectedRanges = markdownBlockRecords(text.split('\n')).map(({ start, end }) => [start, end]);
    for (const chunk of [29, 211]) {
      const { host, renderer } = rendererFor();
      for (let end = 1; end <= text.length; end += chunk) {
        renderer.update(text.slice(0, end), { streaming: true });
      }
      renderer.update(text, { streaming: false });
      assert.equal(renderer.repairs, 0, `${label} chunk=${chunk} 触发了兜底重建`);
      assert.deepEqual(renderer.blocks.map(({ start, end }) => [start, end]), expectedRanges,
        `${label} chunk=${chunk} 块区间与整篇解析不一致`);
      assert.deepEqual(shape(host), freshShape(markdownBlockRecords, text),
        `${label} chunk=${chunk} 最终渲染与整篇解析不一致`);
    }
  }
});

test('解析器一旦返回非法区间，渲染器必须整体重建而不是把残影留在界面上', () => {
  const brokenParse = (lines, offset, options) => markdownBlockRecords(lines, offset, options)
    .map((record) => (offset > 0 ? { ...record, end: record.start } : record));
  const { host, renderer } = rendererFor(brokenParse);
  const text = '开头\n\n## 标题一\n\n正文\n\n## 标题二\n\n---\n\n结尾';
  for (let end = 1; end <= text.length; end += 1) {
    renderer.update(text.slice(0, end), { streaming: true });
  }
  renderer.update(text, { streaming: false });
  assert.ok(renderer.repairs > 0, '非法区间必须触发兜底');
  assert.deepEqual(shape(host), freshShape(markdownBlockRecords, text), '兜底重建后必须与整篇解析一致');
});

test('解析器抛错时退化为纯文本，不抛出也不留下半截块', () => {
  const throwingParse = (lines, offset) => {
    if (offset > 0) throw new Error('模拟解析器在切片解析时崩溃');
    return markdownBlockRecords(lines, offset, {});
  };
  const { host, renderer } = rendererFor(throwingParse);
  const first = '开头\n\n## 标题';
  renderer.update(first, { streaming: true });
  assert.equal(renderer.repairs, 0, '整篇解析（offset 0）不该触发兜底');
  assert.equal(host.children.length, 2);

  const broken = `${first}\n\n结尾`;
  assert.doesNotThrow(() => renderer.update(broken, { streaming: true }));
  assert.ok(renderer.repairs > 0, '解析器抛错必须走兜底');
  assert.equal(host.children.length, 1, '兜底帧只能有一个纯文本节点');
  assert.equal(host.children[0].tag, 'p');
  assert.equal(host.children[0].textContent, broken, '兜底帧的文本必须完整');

  // 解析器恢复后必须自动回到正常 Markdown 渲染，不能一直停在降级状态
  renderer.update(`${broken}\n\n补充段落`, { streaming: true });
  assert.equal(host.children.length, 4, '恢复后应重新按 Markdown 分块');
  assert.equal(host.children[1].tag, 'h2');
  assert.equal(host.children[3].textContent, '补充段落');
});

test('每一种块类型都产出非零、不重叠的行区间', () => {
  const text = [
    '# 一级标题',
    '',
    '## 二级标题',
    '',
    '---',
    '',
    '- 列表项一',
    '- 列表项二',
    '',
    '1. 有序一',
    '2. 有序二',
    '',
    '> 引用一行',
    '> 引用两行',
    '',
    '```ts',
    'const value = 1;',
    '```',
    '',
    '| 列 | 值 |',
    '| --- | --- |',
    '| 甲 | 1 |',
    '',
    '$$',
    'x^2',
    '$$',
    '',
    '普通段落。',
  ].join('\n');
  const records = markdownBlockRecords(text.split('\n'));
  assert.ok(records.length >= 9, `块数量不对：${records.length}`);
  for (const record of records) {
    assert.ok(record.end > record.start, `块 ${record.start}-${record.end} 是零长度区间`);
  }
  assert.ok(sound(records), '块区间必须按解析顺序不重叠');
  assert.equal(records[0].start, 0);
  assert.equal(records[records.length - 1].end, text.split('\n').length);
});

test('GFM 表格按规范处理单元格内转义管道符 \\|、双反斜杠 \\\\| 与 Windows 路径', () => {
  const tableMd = [
    '| 检查项 | 规则 | 结果 |',
    '| --- | --- | --- |',
    '| 暗色纯中性 | `\\|B - R\\| <= 4` | 通过 |',
    '| 混合转义 | a \\| b \\\\\\| c | C:\\Users\\pilot |',
    '| 偶反斜杠分列 | left \\\\| right |',
    '| 末尾转义管道 | end \\|',
    '',
    '紧随段落不应被吞进表格：\\|not-a-table\\|'
  ].join('\n');

  const records = markdownBlockRecords(tableMd.split('\n'));
  assert.equal(records.length, 2, '表格与后续段落必须拆成 2 个块');
  const tableEl = records[0].node;
  assert.equal(tableEl.tag, 'div');
  const tableNode = tableEl.children[0];
  assert.equal(tableNode.tag, 'table');
  const bodyRows = tableNode.children[1].children;
  assert.equal(bodyRows.length, 4);

  // 第 1 行：`\|B - R\| <= 4` 保留在单个单元格内且去掉转义反斜杠
  const row0Cells = bodyRows[0].children.map((td) => td.textContent);
  assert.deepEqual(row0Cells, ['暗色纯中性', '|B - R| <= 4', '通过']);

  // 第 2 行：单个 \| 与三个 \\\| 不分列，Windows 路径反斜杠保持原样
  const row1Cells = bodyRows[1].children.map((td) => td.textContent);
  assert.deepEqual(row1Cells, ['混合转义', 'a | b \\\\| c', 'C:\\Users\\pilot']);

  // 第 3 行：偶数个反斜杠后的 | 正常分列
  const row2Cells = bodyRows[2].children.map((td) => td.textContent);
  assert.deepEqual(row2Cells, ['偶反斜杠分列', 'left \\\\', 'right']);

  // 第 4 行：行尾转义 \| 不应被当作尾随边框剥除
  const row3Cells = bodyRows[3].children.map((td) => td.textContent);
  assert.deepEqual(row3Cells, ['末尾转义管道', 'end |', '']);

  // 流式逐字渲染同样满足严格结构不变量且零兜底重建
  const { host, renderer } = rendererFor();
  for (let i = 1; i <= tableMd.length; i += 3) {
    const prefix = tableMd.slice(0, i);
    renderer.update(prefix, { streaming: true });
    assert.equal(renderer.repairs, 0);
    assert.deepEqual(shape(host), freshShape(markdownBlockRecords, prefix, { streaming: true }));
  }
  renderer.update(tableMd, { streaming: false });
  assert.equal(renderer.repairs, 0);
  assert.deepEqual(shape(host), freshShape(markdownBlockRecords, tableMd, { streaming: false }));
});
