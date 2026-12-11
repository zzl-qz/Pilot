export type CodeTokenKind = 'plain' | 'kw' | 'str' | 'num' | 'com' | 'type' | 'fn' | 'tag' | 'attr';
export interface CodeToken { kind: CodeTokenKind; text: string }
export interface HighlightedDiffSpan { kind: CodeTokenKind; text: string; changed: boolean }

const EXT_LANG: Record<string, string> = {
  java: 'java', kt: 'java', kts: 'java', cs: 'java', scala: 'java', groovy: 'java', gradle: 'java', swift: 'java', dart: 'java',
  ts: 'ts', tsx: 'ts', js: 'ts', jsx: 'ts', mjs: 'ts', cjs: 'ts', mts: 'ts', cts: 'ts',
  vue: 'xml', svelte: 'xml', astro: 'xml', xsd: 'xml', xsl: 'xml', plist: 'xml',
  py: 'py', pyi: 'py', rb: 'py',
  go: 'go', rs: 'rust',
  c: 'c', h: 'c', cpp: 'c', cc: 'c', cxx: 'c', hpp: 'c', hh: 'c', php: 'ts', proto: 'ts', prisma: 'ts',
  json: 'json', jsonc: 'json', jsonl: 'json', ndjson: 'json', geojson: 'json', ipynb: 'json',
  yml: 'yaml', yaml: 'yaml', toml: 'yaml', ini: 'yaml', conf: 'yaml', cfg: 'yaml', properties: 'yaml', env: 'yaml',
  xml: 'xml', html: 'xml', htm: 'xml', svg: 'xml', xhtml: 'xml',
  css: 'css', scss: 'css', less: 'css', sql: 'sql', graphql: 'sql', gql: 'sql',
  sh: 'sh', bash: 'sh', zsh: 'sh', ps1: 'sh', cmd: 'sh', bat: 'sh', dockerfile: 'sh',
  md: 'md', markdown: 'md', mdx: 'md'
};

const KEYWORDS: Record<string, Set<string>> = {
  java: new Set(['package', 'import', 'public', 'private', 'protected', 'class', 'interface', 'enum', 'record', 'extends', 'implements', 'static', 'final', 'void', 'return', 'if', 'else', 'for', 'while', 'do', 'switch', 'case', 'default', 'break', 'continue', 'new', 'try', 'catch', 'finally', 'throw', 'throws', 'this', 'super', 'boolean', 'int', 'long', 'double', 'float', 'byte', 'char', 'short', 'var', 'true', 'false', 'null', 'sealed', 'permits', 'yield', 'synchronized', 'volatile', 'abstract', 'instanceof']),
  ts: new Set(['import', 'export', 'from', 'default', 'function', 'const', 'let', 'var', 'return', 'if', 'else', 'for', 'while', 'do', 'switch', 'case', 'break', 'continue', 'new', 'try', 'catch', 'finally', 'throw', 'async', 'await', 'class', 'extends', 'implements', 'interface', 'type', 'enum', 'readonly', 'private', 'public', 'protected', 'typeof', 'keyof', 'as', 'in', 'of', 'true', 'false', 'null', 'undefined', 'void', 'satisfies', 'declare', 'namespace']),
  py: new Set(['def', 'class', 'import', 'from', 'as', 'return', 'if', 'elif', 'else', 'for', 'while', 'break', 'continue', 'try', 'except', 'finally', 'raise', 'with', 'yield', 'lambda', 'pass', 'and', 'or', 'not', 'in', 'is', 'async', 'await', 'True', 'False', 'None', 'match', 'case']),
  go: new Set(['package', 'import', 'func', 'type', 'struct', 'interface', 'return', 'if', 'else', 'for', 'range', 'switch', 'case', 'default', 'break', 'continue', 'go', 'defer', 'select', 'chan', 'map', 'var', 'const', 'true', 'false', 'nil']),
  rust: new Set(['fn', 'let', 'mut', 'const', 'pub', 'struct', 'enum', 'impl', 'trait', 'for', 'in', 'while', 'loop', 'if', 'else', 'match', 'return', 'use', 'mod', 'crate', 'where', 'async', 'await', 'move', 'ref', 'self', 'Self', 'true', 'false', 'type', 'unsafe']),
  c: new Set(['include', 'define', 'struct', 'enum', 'typedef', 'const', 'static', 'void', 'int', 'long', 'char', 'float', 'double', 'bool', 'return', 'if', 'else', 'for', 'while', 'switch', 'case', 'break', 'continue', 'true', 'false', 'nullptr', 'NULL', 'namespace', 'template', 'typename', 'auto', 'class', 'public', 'private']),
  css: new Set(['import', 'media', 'supports', 'keyframes', 'from', 'to', 'important', 'layer', 'container', 'not', 'and', 'or', 'none', 'auto', 'inherit', 'initial', 'unset', 'flex', 'grid', 'block', 'inline', 'relative', 'absolute', 'fixed', 'sticky']),
  sql: new Set(['SELECT', 'FROM', 'WHERE', 'INSERT', 'INTO', 'VALUES', 'UPDATE', 'SET', 'DELETE', 'CREATE', 'TABLE', 'INDEX', 'ALTER', 'DROP', 'JOIN', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'ON', 'AND', 'OR', 'NOT', 'NULL', 'AS', 'ORDER', 'BY', 'GROUP', 'LIMIT', 'HAVING', 'DISTINCT', 'PRIMARY', 'KEY', 'FOREIGN', 'REFERENCES', 'DEFAULT', 'CASE', 'WHEN', 'THEN', 'ELSE', 'END']),
  sh: new Set(['if', 'then', 'else', 'elif', 'fi', 'for', 'do', 'done', 'while', 'case', 'esac', 'in', 'function', 'return', 'export', 'local', 'exit', 'echo', 'set', 'true', 'false']),
  json: new Set(['true', 'false', 'null']),
  yaml: new Set(['true', 'false', 'null', 'yes', 'no'])
};

type LexState = 'normal' | 'block-comment' | 'xml-comment' | 'template' | 'py-double' | 'py-single';

export function detectCodeLanguage(path: string): string | null {
  const clean = (path || '').trim();
  const base = clean.split(/[\\/]/).pop() || '';
  if (/^dockerfile(\..+)?$/i.test(base) || /^makefile$/i.test(base)) return 'sh';
  const dot = base.lastIndexOf('.');
  if (dot < 0) return null;
  return EXT_LANG[base.slice(dot + 1).toLowerCase()] || null;
}

const SLASH_BLOCK_LANGS = new Set(['java', 'ts', 'go', 'rust', 'c', 'css', 'sql', 'json']);
const SLASH_LINE_LANGS = new Set(['java', 'ts', 'go', 'rust', 'c', 'css', 'json']);
const HASH_COMMENT_LANGS = new Set(['py', 'sh', 'yaml']);

function pushToken(tokens: CodeToken[], kind: CodeTokenKind, text: string) {
  if (!text) return;
  const prev = tokens[tokens.length - 1];
  if (prev && prev.kind === kind) {
    prev.text += text;
  } else {
    tokens.push({ kind, text });
  }
}

function tokenizeXmlLine(line: string, state: LexState): { tokens: CodeToken[]; state: LexState } {
  const tokens: CodeToken[] = [];
  let i = 0;
  let curState = state;
  while (i < line.length) {
    if (curState === 'xml-comment') {
      const end = line.indexOf('-->', i);
      if (end < 0) {
        pushToken(tokens, 'com', line.slice(i));
        return { tokens, state: 'xml-comment' };
      }
      pushToken(tokens, 'com', line.slice(i, end + 3));
      i = end + 3;
      curState = 'normal';
      continue;
    }
    if (line.startsWith('<!--', i)) {
      const end = line.indexOf('-->', i + 4);
      if (end < 0) {
        pushToken(tokens, 'com', line.slice(i));
        return { tokens, state: 'xml-comment' };
      }
      pushToken(tokens, 'com', line.slice(i, end + 3));
      i = end + 3;
      continue;
    }
    if (line[i] === '<') {
      const tagMatch = /^<\/?[A-Za-z_][A-Za-z0-9:._-]*/.exec(line.slice(i));
      if (tagMatch) {
        pushToken(tokens, 'tag', tagMatch[0]);
        i += tagMatch[0].length;
        while (i < line.length && line[i] !== '>') {
          if (line[i] === '/' && line[i + 1] === '>') {
            pushToken(tokens, 'tag', '/>');
            i += 2;
            break;
          }
          const ws = /^\s+/.exec(line.slice(i));
          if (ws) { pushToken(tokens, 'plain', ws[0]); i += ws[0].length; continue; }
          const str = /^(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')/.exec(line.slice(i));
          if (str) { pushToken(tokens, 'str', str[0]); i += str[0].length; continue; }
          const attr = /^[A-Za-z_:][A-Za-z0-9:._-]*/.exec(line.slice(i));
          if (attr) { pushToken(tokens, 'attr', attr[0]); i += attr[0].length; continue; }
          pushToken(tokens, 'plain', line[i]);
          i += 1;
        }
        if (i < line.length && line[i] === '>') {
          pushToken(tokens, 'tag', '>');
          i += 1;
        }
        continue;
      }
    }
    const nextLt = line.indexOf('<', i + 1);
    const stop = nextLt < 0 ? line.length : nextLt;
    pushToken(tokens, 'plain', line.slice(i, stop));
    i = stop;
  }
  return { tokens, state: curState };
}

function tokenizeMarkdownLine(line: string): CodeToken[] {
  if (/^\s*#{1,6}\s/.test(line)) return [{ kind: 'kw', text: line }];
  if (/^\s*```/.test(line)) return [{ kind: 'com', text: line }];
  if (/^\s*>\s?/.test(line)) return [{ kind: 'com', text: line }];
  const tokens: CodeToken[] = [];
  let cursor = 0;
  const re = /(`[^`]+`|\*\*[^*]+\*\*|\[[^\]]+\]\([^)]+\))/g;
  let m: RegExpExecArray | null;
  while ((m = re.exec(line)) !== null) {
    if (m.index > cursor) pushToken(tokens, 'plain', line.slice(cursor, m.index));
    const text = m[0];
    pushToken(tokens, text.startsWith('`') ? 'str' : text.startsWith('**') ? 'kw' : 'fn', text);
    cursor = m.index + text.length;
  }
  if (cursor < line.length) pushToken(tokens, 'plain', line.slice(cursor));
  return tokens.length ? tokens : [{ kind: 'plain', text: line }];
}

const STICKY_COLON_RE = /\s*:/y;
const STICKY_AT_RE = /@[A-Za-z_-][A-Za-z0-9_-]*/y;
const STICKY_NUM_RE = /(?:0x[0-9a-fA-F_]+|\d[\d_]*(?:\.[\d_]+)?(?:[eE][+-]?\d+)?(?:px|rem|em|%|ms|s|fr|vh|vw)?)/y;
const STICKY_HEX_RE = /#[0-9a-fA-F]{3,8}\b/y;
const STICKY_WORD_HYPHEN_RE = /[A-Za-z_][A-Za-z0-9_-]*/y;
const STICKY_WORD_RE = /[A-Za-z_][A-Za-z0-9_]*/y;

function matchAt(re: RegExp, text: string, index: number): RegExpExecArray | null {
  re.lastIndex = index;
  return re.exec(text);
}

function hasColonAt(text: string, index: number): boolean {
  STICKY_COLON_RE.lastIndex = index;
  return STICKY_COLON_RE.test(text);
}

function tokenizeCodeLineStateful(line: string, lang: string, state: LexState): { tokens: CodeToken[]; state: LexState } {
  if (!line) return { tokens: [{ kind: 'plain', text: '' }], state };
  if (lang === 'xml') return tokenizeXmlLine(line, state);
  if (lang === 'md') return { tokens: tokenizeMarkdownLine(line), state: 'normal' };

  const keywords = KEYWORDS[lang];
  const allowSlashBlock = SLASH_BLOCK_LANGS.has(lang);
  const allowSlashLine = SLASH_LINE_LANGS.has(lang);
  const allowHash = HASH_COMMENT_LANGS.has(lang);
  const allowDash = lang === 'sql';
  const allowTemplate = lang === 'ts' || lang === 'go';
  const allowTripleQuote = lang === 'py' || lang === 'java';
  const tokens: CodeToken[] = [];
  let i = 0;
  let curState = state;

  while (i < line.length) {
    if (curState === 'block-comment') {
      const end = line.indexOf('*/', i);
      if (end < 0) {
        pushToken(tokens, 'com', line.slice(i));
        return { tokens, state: 'block-comment' };
      }
      pushToken(tokens, 'com', line.slice(i, end + 2));
      i = end + 2;
      curState = 'normal';
      continue;
    }
    if (curState === 'template') {
      let j = i;
      while (j < line.length) {
        if (line[j] === '\\' && j + 1 < line.length) { j += 2; continue; }
        if (line[j] === '`') {
          pushToken(tokens, 'str', line.slice(i, j + 1));
          i = j + 1;
          curState = 'normal';
          break;
        }
        j += 1;
      }
      if (curState === 'template') {
        pushToken(tokens, 'str', line.slice(i));
        return { tokens, state: 'template' };
      }
      continue;
    }
    if (curState === 'py-double' || curState === 'py-single') {
      const delim = curState === 'py-double' ? '"""' : '\'\'\'';
      const end = line.indexOf(delim, i);
      if (end < 0) {
        pushToken(tokens, 'str', line.slice(i));
        return { tokens, state: curState };
      }
      pushToken(tokens, 'str', line.slice(i, end + 3));
      i = end + 3;
      curState = 'normal';
      continue;
    }

    const ch = line[i];
    const next = line[i + 1];

    if (allowSlashBlock && ch === '/' && next === '*') {
      const end = line.indexOf('*/', i + 2);
      if (end < 0) {
        pushToken(tokens, 'com', line.slice(i));
        return { tokens, state: 'block-comment' };
      }
      pushToken(tokens, 'com', line.slice(i, end + 2));
      i = end + 2;
      continue;
    }
    if (allowSlashLine && ch === '/' && next === '/') {
      pushToken(tokens, 'com', line.slice(i));
      return { tokens, state: 'normal' };
    }
    if (allowHash && ch === '#') {
      pushToken(tokens, 'com', line.slice(i));
      return { tokens, state: 'normal' };
    }
    if (allowDash && ch === '-' && next === '-' && (i + 2 === line.length || /\s/.test(line[i + 2]))) {
      pushToken(tokens, 'com', line.slice(i));
      return { tokens, state: 'normal' };
    }
    if (allowTripleQuote && ((ch === '"' && line.startsWith('"""', i)) || (lang === 'py' && ch === '\'' && line.startsWith('\'\'\'', i)))) {
      const delim = ch === '"' ? '"""' : '\'\'\'';
      const end = line.indexOf(delim, i + 3);
      if (end < 0) {
        pushToken(tokens, 'str', line.slice(i));
        return { tokens, state: ch === '"' ? 'py-double' : 'py-single' };
      }
      pushToken(tokens, 'str', line.slice(i, end + 3));
      i = end + 3;
      continue;
    }
    if (ch === '"' || ch === '\'' || (ch === '`' && allowTemplate)) {
      let j = i + 1;
      let closed = false;
      while (j < line.length) {
        if (line[j] === '\\' && j + 1 < line.length) { j += 2; continue; }
        if (line[j] === ch) { closed = true; j += 1; break; }
        j += 1;
      }
      const slice = line.slice(i, j);
      const isJsonKey = lang === 'json' && ch === '"' && closed && hasColonAt(line, j);
      pushToken(tokens, isJsonKey ? 'attr' : 'str', slice);
      i = j;
      if (!closed && ch === '`' && allowTemplate) {
        return { tokens, state: 'template' };
      }
      continue;
    }
    if ((lang === 'java' || lang === 'ts' || lang === 'py' || lang === 'css') && ch === '@' && /[A-Za-z_-]/.test(next || '')) {
      const m = matchAt(STICKY_AT_RE, line, i);
      if (m) {
        pushToken(tokens, lang === 'css' ? 'kw' : 'type', m[0]);
        i += m[0].length;
        continue;
      }
    }
    if (ch >= '0' && ch <= '9' && (i === 0 || !/[A-Za-z0-9_]/.test(line[i - 1]))) {
      const m = matchAt(STICKY_NUM_RE, line, i);
      if (m) {
        pushToken(tokens, 'num', m[0]);
        i += m[0].length;
        continue;
      }
    }
    if (lang === 'css' && ch === '#') {
      const m = matchAt(STICKY_HEX_RE, line, i);
      if (m) { pushToken(tokens, 'num', m[0]); i += m[0].length; continue; }
    }
    if (/[A-Za-z_]/.test(ch)) {
      const m = matchAt(lang === 'css' || lang === 'yaml' ? STICKY_WORD_HYPHEN_RE : STICKY_WORD_RE, line, i);
      if (m) {
        const word = m[0];
        const end = i + word.length;
        let kind: CodeTokenKind = 'plain';
        if (lang === 'yaml' && hasColonAt(line, end) && !/^\s*:\s*$/.test(word)) {
          kind = 'attr';
        } else if (lang === 'css' && hasColonAt(line, end)) {
          kind = 'attr';
        } else if (keywords && (keywords.has(word) || (lang === 'sql' && keywords.has(word.toUpperCase())))) {
          kind = 'kw';
        } else if (word[0] >= 'A' && word[0] <= 'Z' && /[a-z]/.test(word)) {
          kind = 'type';
        } else if (line[end] === '(') {
          kind = 'fn';
        }
        pushToken(tokens, kind, word);
        i = end;
        continue;
      }
    }
    pushToken(tokens, 'plain', ch);
    i += 1;
  }

  return { tokens, state: curState };
}

export function tokenizeCodeLine(line: string, lang: string | null): CodeToken[] {
  if (!line || !lang) return [{ kind: 'plain', text: line }];
  return tokenizeCodeLineStateful(line, lang, 'normal').tokens;
}

/** 多行状态化词法高亮：正确延续跨行块注释、HTML 注释、模板字符串与三引号字符串。 */
export function tokenizeCodeLines(lines: readonly string[], lang: string | null): CodeToken[][] {
  if (!lang) return lines.map((line) => [{ kind: 'plain', text: line }]);
  let state: LexState = 'normal';
  return lines.map((line) => {
    const result = tokenizeCodeLineStateful(line, lang, state);
    state = result.state;
    return result.tokens;
  });
}

/** 将语法 token 与词级 diff 区间精确交叉切片，同时保留语法高亮和增删词级标记。 */
export function mergeTokensWithWordDiff(
  tokens: readonly CodeToken[],
  wordSegments: readonly { text: string; changed: boolean }[] | undefined
): HighlightedDiffSpan[] {
  if (!wordSegments || !wordSegments.length) {
    return tokens.map((tok) => ({ kind: tok.kind, text: tok.text, changed: false }));
  }
  const out: HighlightedDiffSpan[] = [];
  let ti = 0;
  let to = 0;
  let wi = 0;
  let wo = 0;
  while (ti < tokens.length && wi < wordSegments.length) {
    const tok = tokens[ti];
    const seg = wordSegments[wi];
    const tokRem = tok.text.length - to;
    const segRem = seg.text.length - wo;
    if (tokRem <= 0) { ti += 1; to = 0; continue; }
    if (segRem <= 0) { wi += 1; wo = 0; continue; }
    const take = Math.min(tokRem, segRem);
    const slice = tok.text.slice(to, to + take);
    const prev = out[out.length - 1];
    if (prev && prev.kind === tok.kind && prev.changed === seg.changed) {
      prev.text += slice;
    } else {
      out.push({ kind: tok.kind, text: slice, changed: seg.changed });
    }
    to += take;
    wo += take;
  }
  while (ti < tokens.length) {
    const slice = tokens[ti].text.slice(to);
    if (slice) out.push({ kind: tokens[ti].kind, text: slice, changed: false });
    ti += 1;
    to = 0;
  }
  return out;
}
