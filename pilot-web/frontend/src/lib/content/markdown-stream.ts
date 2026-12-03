import type { MarkdownBlock, HistoryRange } from '../../types/content.js';
/**
 * 流式 Markdown 的块级增量渲染。
 *
 * <p>朴素的写法是「每一帧把累积全文重新解析 + replaceChildren」，
 * 一次 <code>O(n)</code> 解析再加一次 <code>O(n)</code> 的 DOM 全量拆建，
 * 每帧都做、且 n 一直在长——这就是长回答越到后面越卡的根因。
 *
 * <p>成熟实现（markstream / Streamdown / ChatGPT 的 block reconciler）的做法：
 * 把回复切成「已经稳定的块 + 正在长的最后一块」，每次只重新计算受影响的尾部。
 * 本模块只负责「哪些要重画」，具体块的解析由调用方给的 <code>parse</code> 提供，
 * 因此可以在 node 里直接单测。
 *
 * <p>正确性契约（scripts/markdown-stream-invariants.test.mjs 钉死）：
 * 任意前缀、任意分片下，渲染出来的 DOM 必须等于「把这段前缀一次性解析」的结果。
 * 每次更新都会自检「复用区没有越过 resume」「块区间非空且不重叠」「容器与块一一对应」，
 * 任何一条不成立就整篇重建（repairs 计数）；解析器本身抛错时退化成纯文本。
 * 也就是说将来的实现错误最多让这一帧慢一点、少点格式，不会在界面上留下半截或重复的块。
 */

/**
 * 第一个不同的位置。
 *
 * @returns {number} -1 表示两行完全一致；否则返回首个不同下标（可能是上一份的长度，
 *                    也就是「新文本只是在尾部多了内容」）
 */
export function firstDifferenceIndex(previous: readonly unknown[] | null | undefined, next: readonly unknown[] | null | undefined) {
  const prev = Array.isArray(previous) ? previous : [];
  const list = Array.isArray(next) ? next : [];
  const shared = Math.min(prev.length, list.length);
  for (let index = 0; index < shared; index += 1) {
    if (prev[index] !== list[index]) {
      return index;
    }
  }
  return prev.length === list.length ? -1 : shared;
}

/**
 * 从第 {@code lineIndex} 行发生变化时，应该从第几行重新开始解析。
 *
 * <p>块的解析只向前看，不回头，所以回到「变化所在块的起点」一定是安全的：
 * 更早的块输入没变，它们的 DOM 可以直接留着复用。
 *
 * @param {Array<{start: number, end: number}>} blocks 已渲染块的绝对行区间
 */
export function resumeLineIndex(blocks: readonly HistoryRange[] | null | undefined, lineIndex: number) {
  if (!Array.isArray(blocks) || !Number.isFinite(lineIndex)) {
    return 0;
  }
  for (const block of blocks) {
    if (!block) {
      continue;
    }
    const start = Number(block.start);
    const end = Number(block.end);
    if (!Number.isFinite(start) || !Number.isFinite(end)) {
      continue;
    }
    if (lineIndex >= start && lineIndex < end) {
      return start;
    }
  }
  return Math.max(0, lineIndex);
}

/** 两个块是否可以复用同一个 DOM 节点：区间、原文与是否已落定（如未闭合富预览升级）都要一致。 */
export function sameBlock(
  left: Pick<MarkdownBlock, 'start' | 'end' | 'source' | 'settled'> | null | undefined,
  right: Pick<MarkdownBlock, 'start' | 'end' | 'source' | 'settled'> | null | undefined
) {
  if (!left || !right) {
    return false;
  }
  return left.start === right.start
    && left.end === right.end
    && left.source === right.source
    && (left.settled ?? true) === (right.settled ?? true);
}

/** 新旧块序列从头开始能原样保留多少个。 */
export function sharedBlockPrefix(previous: readonly MarkdownBlock[] | null | undefined, next: readonly MarkdownBlock[] | null | undefined) {
  const prev = Array.isArray(previous) ? previous : [];
  const list = Array.isArray(next) ? next : [];
  const shared = Math.min(prev.length, list.length);
  let index = 0;
  while (index < shared && sameBlock(prev[index], list[index])) {
    index += 1;
  }
  return index;
}

function continuesList(block: MarkdownBlock | undefined, line: string | undefined) {
  if (!block || !line) return false;
  if (block.node.nodeName === 'OL') return /^\s{0,3}(?:\d+[.)]\s+.*|\d+[.)]?)\s*$/.test(line);
  if (block.node.nodeName === 'UL') return /^\s{0,3}(?:[-*+]\s+.*|[-*+])\s*$/.test(line);
  return false;
}

/**
 * 创建一块容器上的流式 Markdown 渲染器。
 *
 * @param {HTMLElement} container 目标容器（助手消息的 .bubble）
 * @param {Object} options
 * @param {(lines: string[], offset: number) => Array<{node: Node, start: number, end: number}>} options.parse
 *        把行切片解析成块节点；start/end 是相对于整段文本的绝对行号。
 */
export interface BlockStreamOptions {
  parse?: (lines: string[], offset: number, options?: { streaming?: boolean }) => MarkdownBlock[];
  /** 尝试对已有块节点做就地更新（保持选区、横向滚动条与滚动锚点），返回 true 表示复用原节点。 */
  patch?: (existing: Node, next: MarkdownBlock, previous?: MarkdownBlock) => boolean;
}

export function createBlockStreamRenderer(container: HTMLElement, { parse, patch }: BlockStreamOptions = {}) {
  if (!container || typeof parse !== 'function') {
    throw new Error('createBlockStreamRenderer: 需要容器与 parse 函数');
  }

  const parseBlocks = parse;
  const patchBlock = typeof patch === 'function' ? patch : null;
  let lines: string[] = [];
  let blocks: MarkdownBlock[] = [];
  let lastStreaming = false;
  let repairs = 0;

  function normalize(text: unknown) {
    return String(text == null ? '' : text).replace(/\r\n/g, '\n').split('\n');
  }

  function reset() {
    lines = [];
    blocks = [];
    lastStreaming = false;
    container.replaceChildren();
  }

  function sliceText(source: readonly string[], start: number, end: number) {
    return source.slice(Number(start) || 0, Number(end) || 0).join('\n');
  }

  /** 解析记录补上绝对行区间与原文，后面判断「块是否没变」全靠这两个字段。 */
  function toRecords(records: MarkdownBlock[], source: readonly string[]): MarkdownBlock[] {
    return records.map(record => ({
      ...record,
      node: record.node,
      start: Number(record.start),
      end: Number(record.end),
      source: record.source ?? sliceText(source, record.start, record.end)
    }));
  }

  /**
   * 复用区必须严格在 resume 之前：head 里一旦混进「从 resume 开始」的块，同一行会被
   * 旧块和重新解析出的新块各渲染一次，界面上就是半截标题 + 完整标题并排。
   */
  function resumeIsSound(head: readonly MarkdownBlock[], parsed: readonly MarkdownBlock[], resume: number) {
    if (!head.every(block => Number(block.start) < resume && Number(block.end) <= resume)) {
      return false;
    }
    return parsed.length === 0 || Number(parsed[0].start) >= resume;
  }

  /** 块区间必须有限、非空、且按解析顺序不重叠；零长度区间正是增量复用错位的源头。 */
  function blocksAreSound(list: readonly MarkdownBlock[]) {
    let previousEnd = -Infinity;
    for (const block of list) {
      const start = Number(block.start);
      const end = Number(block.end);
      if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start || start < previousEnd) {
        return false;
      }
      previousEnd = end;
    }
    return true;
  }

  /** 容器节点必须与 blocks 一一对应，否则按下标 patch 会落到错误/不存在的块上。 */
  function domMatches(list: readonly MarkdownBlock[]) {
    if (container.childNodes.length !== list.length) {
      return false;
    }
    for (let index = 0; index < list.length; index += 1) {
      if (container.childNodes[index] !== list[index].node) {
        return false;
      }
    }
    return true;
  }

  /**
   * 自检失败时的兜底：整篇重新解析并整体替换。
   *
   * <p>宁可慢一帧，也不能把半截块留在界面上。repairs 只增不减，测试会断言它为 0；
   * 一旦某个未来的改动把区间算错，这里会把「画错」降级成「重画」。
   */
  function rebuild(sourceLines: string[], streaming: boolean) {
    repairs += 1;
    const records = toRecords(parseBlocks(sourceLines.slice(0), 0, { streaming }) || [], sourceLines);
    container.replaceChildren();
    for (const record of records) {
      container.append(record.node);
    }
    lines = sourceLines;
    blocks = records;
    lastStreaming = streaming;
    return true;
  }

  /**
   * 最后一道兜底：解析器本身抛错时，这一帧退化成纯文本。
   *
   * <p>格式丢失总比留下半截/重复的 DOM 好，而且下一帧还会再试一次 Markdown。
   * 正常路径永远不该走到这里，repairs 会让测试立刻发现异常。
   */
  function plainText(sourceLines: string[], streaming: boolean) {
    repairs += 1;
    const node = document.createElement('p');
    node.textContent = sourceLines.join('\n');
    container.replaceChildren(node);
    lines = sourceLines;
    blocks = [{ node, start: 0, end: Math.max(1, sourceLines.length), source: sourceLines.join('\n') }];
    lastStreaming = streaming;
    return true;
  }

  /**
   * 把当前文本增量落到容器上。
   *
   * @returns {boolean} 是否真的动过 DOM；没动可以用来跳过滚动写入。
   */
  function update(text: unknown, options: { streaming?: boolean } = {}) {
    const streaming = Boolean(options.streaming);
    const nextLines = normalize(text);
    try {
      return applyUpdate(nextLines, streaming);
    } catch {
      return plainText(nextLines, streaming);
    }
  }

  function applyUpdate(nextLines: string[], streaming: boolean) {
    let changedAt = firstDifferenceIndex(lines, nextLines);
    const settlingUnfinished = lastStreaming && !streaming && blocks.some(block => block.settled === false);
    if (changedAt < 0 && !settlingUnfinished) {
      lastStreaming = streaming;
      return false;
    }
    if (changedAt < 0 && settlingUnfinished) {
      const firstUnsettled = blocks.find(block => block.settled === false);
      changedAt = firstUnsettled ? firstUnsettled.start : 0;
    }
    let resume = resumeLineIndex(blocks, changedAt);
    const precedingBlock = blocks.find((block) => Number(block.end) === changedAt);
    if (continuesList(precedingBlock, nextLines[changedAt])) {
      resume = Math.min(resume, precedingBlock!.start);
    }
    const lastBlock = blocks.at(-1);
    // An unfinished list/table/paragraph can absorb newly appended lines, even when
    // the new line starts exactly at the previous block's exclusive end.
    if (lastBlock && changedAt >= lastBlock.end) {
      resume = Math.min(resume, lastBlock.start);
    }
    const head = blocks.filter((block) => Number(block.end) <= resume);
    const parsed = parseBlocks(nextLines.slice(resume), resume, { streaming }) || [];
    if (!resumeIsSound(head, parsed, resume)) {
      return rebuild(nextLines, streaming);
    }
    const next: MarkdownBlock[] = toRecords(head.concat(parsed), nextLines);
    if (!blocksAreSound(next)) {
      return rebuild(nextLines, streaming);
    }

    const shared = sharedBlockPrefix(blocks, next);
    // 复用的前缀块必须继续持有容器里那个节点：重新解析会造出等价但不同引用的节点，
    // 若把新引用留在 blocks 里，后续按下标的 patch/identity 检查就会全部错位。
    for (let index = 0; index < shared; index += 1) {
      next[index] = blocks[index];
    }
    // 先砍掉尾部多出来的旧节点，再按下标依次对齐。
    let removed = false;
    while (container.childNodes.length > next.length) {
      container.lastChild!.remove();
      removed = true;
    }
    for (let index = shared; index < next.length; index += 1) {
      const record = next[index];
      const node = record.node;
      const existing = container.childNodes[index];
      if (existing === node) {
        continue;
      }
      if (existing) {
        if (patchBlock && patchBlock(existing, record, blocks[index])) {
          record.node = existing;
          continue;
        }
        container.replaceChild(node, existing);
      } else {
        container.append(node);
      }
    }
    if (!domMatches(next)) {
      return rebuild(nextLines, streaming);
    }
    const touched = removed || shared < next.length;
    lines = nextLines;
    blocks = next;
    lastStreaming = streaming;
    return touched;
  }

  return {
    update,
    reset,
    get blocks() {
      return blocks;
    },
    get lineCount() {
      return lines.length;
    },
    /** 触发过多少次「自检失败 → 全量重建」；正常应为 0。 */
    get repairs() {
      return repairs;
    }
  };
}
