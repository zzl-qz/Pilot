/**
 * 轻量纯 TypeScript XML 解析器（零外部依赖，浏览器与 Node 单元测试行为完全一致）。
 *
 * <p>安全跳过含内部子集 {@code [...]} 的 DOCTYPE/ENTITY 声明（免疫 XXE 攻击），
 * 强制最大嵌套深度 {@link MAX_XML_DEPTH} 防止栈溢出，并提供去命名空间前缀的 {@code local}
 * 与属性查找辅助函数，便于解析 OOXML（Word/Excel/PowerPoint）。
 */
export interface XmlNode {
  tag: string;
  local: string;
  attrs: Record<string, string>;
  children: XmlNode[];
  text: string;
}

export const MAX_XML_DEPTH = 256;
export const MAX_XML_NODES = 500_000;

const ENTITY_MAP: Record<string, string> = {
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
};

function decodeCodePoint(code: number, fallback: string): string {
  if (!Number.isFinite(code) || code < 0 || code > 0x10ffff) return fallback;
  // XML 1.0 禁止 NUL 与未配对代理项（U+D800..U+DFFF），剔除以防实体绕过下游净化器
  if (code === 0 || (code >= 0xd800 && code <= 0xdfff)) return '';
  return String.fromCodePoint(code);
}

export function decodeXmlEntities(raw: string): string {
  if (!raw || !raw.includes('&')) return raw;
  return raw.replace(/&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);/g, (full, entity: string) => {
    if (entity.startsWith('#x') || entity.startsWith('#X')) {
      return decodeCodePoint(Number.parseInt(entity.slice(2), 16), full);
    }
    if (entity.startsWith('#')) {
      return decodeCodePoint(Number.parseInt(entity.slice(1), 10), full);
    }
    return ENTITY_MAP[entity] ?? full;
  });
}

function stripPrefix(name: string): string {
  const idx = name.indexOf(':');
  return idx >= 0 ? name.slice(idx + 1) : name;
}

function parseAttributes(raw: string): Record<string, string> {
  const attrs: Record<string, string> = {};
  if (!raw) return attrs;
  const re = /([^\s=/>]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
  let match: RegExpExecArray | null;
  while ((match = re.exec(raw)) !== null) {
    const key = match[1];
    const value = decodeXmlEntities(match[2] ?? match[3] ?? '');
    attrs[key] = value;
    const local = stripPrefix(key);
    if (local !== key && !(local in attrs)) {
      attrs[local] = value;
    }
  }
  return attrs;
}

/** 跳过可能含内部子集 [...] 与注释的 <!DOCTYPE ... [<!ENTITY ...>]> 声明。 */
function findDeclarationEnd(xml: string, start: number): number {
  let quote = '';
  let bracketDepth = 0;
  let angleDepth = 1;
  for (let i = start; i < xml.length; i++) {
    const ch = xml[i];
    if (quote) {
      if (ch === quote) quote = '';
      continue;
    }
    if (ch === '<' && xml.startsWith('<!--', i)) {
      const commentEnd = xml.indexOf('-->', i + 4);
      if (commentEnd < 0) return xml.length;
      i = commentEnd + 2;
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '[') {
      bracketDepth += 1;
    } else if (ch === ']' && bracketDepth > 0) {
      bracketDepth -= 1;
    } else if (ch === '<' && bracketDepth > 0) {
      angleDepth += 1;
    } else if (ch === '>') {
      angleDepth -= 1;
      if (angleDepth <= 0 && bracketDepth === 0) return i + 1;
    }
  }
  return xml.length;
}

function findTagEnd(xml: string, start: number): number {
  let quote = '';
  for (let i = start; i < xml.length; i++) {
    const ch = xml[i];
    if (quote) {
      if (ch === quote) quote = '';
    } else if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '>') {
      return i;
    }
  }
  return -1;
}

export function parseXml(xml: string): XmlNode | null {
  if (!xml) return null;
  const root: XmlNode = { tag: '#root', local: '#root', attrs: {}, children: [], text: '' };
  const stack: XmlNode[] = [root];
  const len = xml.length;
  let pos = 0;
  let nodeCount = 0;

  while (pos < len) {
    const lt = xml.indexOf('<', pos);
    if (lt < 0) {
      const tail = xml.slice(pos);
      if (tail) stack[stack.length - 1].text += decodeXmlEntities(tail);
      break;
    }
    if (lt > pos) {
      stack[stack.length - 1].text += decodeXmlEntities(xml.slice(pos, lt));
    }

    if (xml.startsWith('<!--', lt)) {
      const end = xml.indexOf('-->', lt + 4);
      pos = end >= 0 ? end + 3 : len;
      continue;
    }
    if (xml.startsWith('<![CDATA[', lt)) {
      const end = xml.indexOf(']]>', lt + 9);
      const data = end >= 0 ? xml.slice(lt + 9, end) : xml.slice(lt + 9);
      stack[stack.length - 1].text += data;
      pos = end >= 0 ? end + 3 : len;
      continue;
    }
    if (xml.startsWith('<?', lt)) {
      const end = xml.indexOf('?>', lt + 2);
      pos = end >= 0 ? end + 2 : len;
      continue;
    }
    if (xml.startsWith('<!', lt)) {
      pos = findDeclarationEnd(xml, lt + 2);
      continue;
    }

    const gt = findTagEnd(xml, lt + 1);
    if (gt < 0) break;
    const body = xml.slice(lt + 1, gt).trim();
    pos = gt + 1;
    if (!body) continue;

    if (body.startsWith('/')) {
      const closeLocal = stripPrefix(body.slice(1).trim());
      for (let i = stack.length - 1; i >= 1; i--) {
        if (stack[i].local === closeLocal) {
          stack.length = i;
          break;
        }
      }
      continue;
    }

    nodeCount += 1;
    if (nodeCount > MAX_XML_NODES) {
      throw new Error(`XML 节点数超过安全上限（${MAX_XML_NODES}），已中止解析。`);
    }

    const selfClosing = body.endsWith('/');
    const clean = selfClosing ? body.slice(0, -1).trim() : body;
    const spaceIdx = clean.search(/\s/);
    const tag = spaceIdx >= 0 ? clean.slice(0, spaceIdx) : clean;
    const attrRaw = spaceIdx >= 0 ? clean.slice(spaceIdx + 1) : '';
    const node: XmlNode = {
      tag,
      local: stripPrefix(tag),
      attrs: parseAttributes(attrRaw),
      children: [],
      text: '',
    };
    stack[stack.length - 1].children.push(node);
    if (!selfClosing) {
      if (stack.length >= MAX_XML_DEPTH + 1) {
        throw new Error(`XML 嵌套深度超过安全上限（${MAX_XML_DEPTH}），已中止解析。`);
      }
      stack.push(node);
    }
  }

  return root.children[0] ?? null;
}

export function child(node: XmlNode | null | undefined, localName: string): XmlNode | undefined {
  return node?.children.find((item) => item.local === localName);
}

export function children(node: XmlNode | null | undefined, localName?: string): XmlNode[] {
  if (!node) return [];
  return localName ? node.children.filter((item) => item.local === localName) : node.children;
}

export function attr(node: XmlNode | null | undefined, name: string): string | undefined {
  return node?.attrs[name];
}

export function numAttr(node: XmlNode | null | undefined, name: string): number | undefined {
  const raw = attr(node, name);
  if (raw === undefined || raw === '') return undefined;
  const parsed = Number(raw);
  return Number.isFinite(parsed) ? parsed : undefined;
}

export function textContent(node: XmlNode | null | undefined): string {
  if (!node) return '';
  if (!node.children.length) return node.text;
  let out = node.text;
  for (const item of node.children) {
    out += textContent(item);
  }
  return out;
}

export function findDescendants(node: XmlNode | null | undefined, localName: string, out: XmlNode[] = []): XmlNode[] {
  if (!node) return out;
  for (const item of node.children) {
    if (item.local === localName) out.push(item);
    findDescendants(item, localName, out);
  }
  return out;
}
