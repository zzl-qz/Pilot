/**
 * 流式 Markdown 测试用的最小 DOM。
 *
 * <p>markdown-render 在模块装载/调用期会访问 document，所以必须先装好全局再动态 import。
 * 这里只实现渲染器实际用到的那一小部分 DOM API；富预览的异步绘制依赖 isConnected，
 * 假节点没有这个属性，正好保证测试里不会真的去跑 mermaid/katex。
 */

export class FakeNode {
  constructor(tag, text = '') {
    this.tag = tag;
    this.nodeName = tag.toUpperCase();
    this.tagName = tag.toUpperCase();
    this.nodeType = tag === '#text' ? 3 : 1;
    this._text = text;
    this.childNodes = [];
    this.parentNode = null;
    this.dataset = {};
    this.attrs = {};
    this.style = {};
    this.className = '';
    this.listeners = {};
    this.classList = {
      add: (...names) => {
        const set = new Set(this.className.split(/\s+/).filter(Boolean));
        names.forEach(n => set.add(n));
        this.className = [...set].join(' ');
      },
      remove: (...names) => {
        const set = new Set(this.className.split(/\s+/).filter(Boolean));
        names.forEach(n => set.delete(n));
        this.className = [...set].join(' ');
      },
      toggle: (name, force) => {
        const set = new Set(this.className.split(/\s+/).filter(Boolean));
        const has = set.has(name);
        const next = force === undefined ? !has : Boolean(force);
        if (next) set.add(name);
        else set.delete(name);
        this.className = [...set].join(' ');
        return next;
      },
      contains: name => this.className.split(/\s+/).includes(name),
    };
  }
  get children() { return this.childNodes.filter(c => c.tag !== '#text'); }
  get firstChild() { return this.childNodes[0] ?? null; }
  get firstElementChild() { return this.children[0] ?? null; }
  get lastChild() { return this.childNodes[this.childNodes.length - 1] ?? null; }
  get lastElementChild() { return this.children[this.children.length - 1] ?? null; }
  get nodeValue() { return this.tag === '#text' ? this._text : null; }
  set nodeValue(value) { if (this.tag === '#text') this._text = String(value ?? ''); }
  get textContent() {
    if (this.tag === '#text') return this._text;
    if (this.childNodes.length === 0) return this._text;
    return this.childNodes.map(c => c.textContent).join('');
  }
  set textContent(value) {
    this._text = String(value ?? '');
    this.childNodes = [];
  }
  get innerHTML() { return this.childNodes.map(c => c.tag === '#text' ? c.textContent : `<${c.tag}>${c.innerHTML}</${c.tag}>`).join(''); }
  append(...nodes) {
    for (const item of nodes) {
      if (item == null) continue;
      if (typeof item === 'string') {
        const tn = new FakeNode('#text', item);
        tn.parentNode = this;
        this.childNodes.push(tn);
      } else if (item.tag === '#fragment') {
        for (const child of [...item.childNodes]) {
          child.parentNode = this;
          this.childNodes.push(child);
        }
        item.childNodes = [];
      } else {
        item.parentNode = this;
        this.childNodes.push(item);
      }
    }
  }
  appendChild(node) { this.append(node); return node; }
  replaceChild(next, old) {
    const idx = this.childNodes.indexOf(old);
    if (idx >= 0) {
      next.parentNode = this;
      old.parentNode = null;
      this.childNodes[idx] = next;
    }
    return old;
  }
  removeChild(old) {
    const idx = this.childNodes.indexOf(old);
    if (idx >= 0) {
      old.parentNode = null;
      this.childNodes.splice(idx, 1);
    }
    return old;
  }
  replaceChildren(...nodes) {
    this.childNodes = [];
    this._text = '';
    this.append(...nodes);
  }
  replaceWith(next) {
    if (!this.parentNode) return;
    const idx = this.parentNode.childNodes.indexOf(this);
    if (idx >= 0) {
      next.parentNode = this.parentNode;
      this.parentNode.childNodes[idx] = next;
    }
  }
  remove() {
    if (!this.parentNode) return;
    const idx = this.parentNode.childNodes.indexOf(this);
    if (idx >= 0) this.parentNode.childNodes.splice(idx, 1);
    this.parentNode = null;
  }
  setAttribute(name, value) { this.attrs[name] = String(value); }
  getAttribute(name) { return this.attrs[name] ?? null; }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  querySelector(selector) {
    const match = node => {
      if (selector.startsWith('.')) return node.classList.contains(selector.slice(1));
      return node.tag === selector.toLowerCase();
    };
    const walk = list => {
      for (const child of list) {
        if (child.tag !== '#text' && match(child)) return child;
        const found = walk(child.childNodes);
        if (found) return found;
      }
      return null;
    };
    return walk(this.childNodes);
  }
  querySelectorAll(selector) {
    const out = [];
    const match = node => selector.startsWith('.')
      ? node.classList.contains(selector.slice(1))
      : node.tag === selector.toLowerCase();
    const walk = list => {
      for (const child of list) {
        if (child.tag !== '#text' && match(child)) out.push(child);
        walk(child.childNodes);
      }
    };
    walk(this.childNodes);
    return out;
  }
}

/** 装好全局 DOM 并返回渲染器模块；每个测试进程调用一次即可。 */
export async function loadMarkdownModules() {
  globalThis.HTMLElement ??= FakeNode;
  globalThis.Node ??= { TEXT_NODE: 3, ELEMENT_NODE: 1 };
  globalThis.document ??= {
    createElement: tag => new FakeNode(tag),
    createDocumentFragment: () => new FakeNode('#fragment'),
    createTextNode: text => new FakeNode('#text', text),
  };
  const render = await import('../src/lib/content/markdown-render.js');
  const stream = await import('../src/lib/content/markdown-stream.js');
  return {
    FakeNode,
    markdownBlockRecords: render.markdownBlockRecords,
    patchMarkdownBlock: render.patchMarkdownBlock,
    createBlockStreamRenderer: stream.createBlockStreamRenderer,
  };
}

/** 一次性解析整篇文本，作为「正确结果」基线。options 与流式帧的 streaming 标志保持一致。 */
export function freshShape(markdownBlockRecords, text, options = {}) {
  const host = new FakeNode('div');
  for (const record of markdownBlockRecords(text.split('\n'), 0, options)) {
    host.append(record.node);
  }
  return shape(host);
}

/** 顶层节点形状：标签 + class + 文本。标签和文本足以发现重复/缺失，class 用来区分 rich/streaming 状态。 */
export function shape(host) {
  return host.children.map(node => `${node.tag}.${node.className}:${node.textContent.replace(/\s+/g, ' ').trim()}`);
}
