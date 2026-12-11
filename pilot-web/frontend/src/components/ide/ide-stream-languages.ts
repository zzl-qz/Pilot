import { StreamLanguage, type StreamParser } from '@codemirror/language';
import type { Extension } from '@codemirror/state';

function buildWordSet(words: string[]): Set<string> {
  return new Set(words);
}

const SHELL_KEYWORDS = buildWordSet([
  'if', 'then', 'else', 'elif', 'fi', 'for', 'in', 'do', 'done', 'while', 'until',
  'case', 'esac', 'function', 'return', 'export', 'local', 'readonly', 'declare',
  'set', 'unset', 'shift', 'exit', 'echo', 'printf', 'cd', 'pwd', 'source', 'eval',
  'true', 'false', 'param', 'begin', 'process', 'end', 'try', 'catch', 'finally', 'throw'
]);

const DOCKER_KEYWORDS = buildWordSet([
  'FROM', 'AS', 'RUN', 'CMD', 'LABEL', 'MAINTAINER', 'EXPOSE', 'ENV', 'ADD', 'COPY',
  'ENTRYPOINT', 'VOLUME', 'USER', 'WORKDIR', 'ARG', 'ONBUILD', 'STOPSIGNAL', 'HEALTHCHECK', 'SHELL'
]);

const GENERAL_KEYWORDS: Record<string, Set<string>> = {
  kotlin: buildWordSet([
    'package', 'import', 'class', 'interface', 'object', 'data', 'sealed', 'enum', 'annotation',
    'fun', 'val', 'var', 'typealias', 'return', 'if', 'else', 'when', 'for', 'while', 'do',
    'try', 'catch', 'finally', 'throw', 'public', 'private', 'protected', 'internal', 'open',
    'abstract', 'override', 'suspend', 'inline', 'companion', 'init', 'this', 'super', 'is', 'as',
    'in', 'out', 'true', 'false', 'null'
  ]),
  csharp: buildWordSet([
    'using', 'namespace', 'class', 'struct', 'interface', 'record', 'enum', 'delegate',
    'public', 'private', 'protected', 'internal', 'static', 'readonly', 'const', 'async', 'await',
    'var', 'void', 'return', 'if', 'else', 'switch', 'case', 'default', 'for', 'foreach',
    'while', 'do', 'break', 'continue', 'try', 'catch', 'finally', 'throw', 'new', 'this', 'base',
    'get', 'set', 'init', 'true', 'false', 'null', 'string', 'int', 'long', 'bool', 'decimal'
  ]),
  swift: buildWordSet([
    'import', 'class', 'struct', 'enum', 'protocol', 'extension', 'actor', 'func', 'let', 'var',
    'typealias', 'return', 'if', 'else', 'guard', 'switch', 'case', 'default', 'for', 'in',
    'while', 'repeat', 'break', 'continue', 'try', 'catch', 'throw', 'throws', 'async', 'await',
    'public', 'private', 'internal', 'fileprivate', 'open', 'static', 'self', 'Self', 'nil', 'true', 'false'
  ]),
  dart: buildWordSet([
    'import', 'export', 'part', 'library', 'class', 'mixin', 'enum', 'extension', 'typedef',
    'final', 'const', 'var', 'late', 'void', 'return', 'if', 'else', 'switch', 'case', 'default',
    'for', 'in', 'while', 'do', 'break', 'continue', 'try', 'on', 'catch', 'finally', 'throw',
    'async', 'await', 'sync', 'yield', 'extends', 'implements', 'with', 'this', 'super', 'true', 'false', 'null'
  ]),
  ruby: buildWordSet([
    'def', 'end', 'class', 'module', 'include', 'extend', 'require', 'require_relative',
    'if', 'elsif', 'else', 'unless', 'case', 'when', 'while', 'until', 'for', 'in', 'do',
    'begin', 'rescue', 'ensure', 'raise', 'return', 'yield', 'self', 'super', 'true', 'false', 'nil',
    'attr_reader', 'attr_writer', 'attr_accessor', 'private', 'protected', 'public'
  ]),
  php: buildWordSet([
    'namespace', 'use', 'class', 'interface', 'trait', 'enum', 'function', 'fn', 'const',
    'public', 'private', 'protected', 'static', 'readonly', 'abstract', 'final', 'extends', 'implements',
    'return', 'if', 'elseif', 'else', 'switch', 'case', 'default', 'match', 'for', 'foreach', 'as',
    'while', 'do', 'try', 'catch', 'finally', 'throw', 'new', 'echo', 'true', 'false', 'null'
  ]),
  protobuf: buildWordSet([
    'syntax', 'edition', 'package', 'import', 'public', 'weak', 'option', 'message', 'enum',
    'service', 'rpc', 'returns', 'stream', 'oneof', 'map', 'repeated', 'optional', 'required',
    'reserved', 'to', 'max', 'extend', 'extensions', 'true', 'false'
  ]),
  graphql: buildWordSet([
    'query', 'mutation', 'subscription', 'fragment', 'on', 'type', 'interface', 'union', 'enum',
    'input', 'scalar', 'schema', 'directive', 'extend', 'implements', 'repeatable', 'true', 'false', 'null'
  ]),
  prisma: buildWordSet([
    'datasource', 'generator', 'model', 'enum', 'type', 'view', 'true', 'false', 'null'
  ]),
  hcl: buildWordSet([
    'resource', 'data', 'variable', 'output', 'locals', 'module', 'provider', 'terraform',
    'backend', 'required_providers', 'for_each', 'count', 'for', 'in', 'if', 'true', 'false', 'null'
  ]),
  lua: buildWordSet([
    'local', 'function', 'end', 'if', 'then', 'elseif', 'else', 'for', 'in', 'while', 'do',
    'repeat', 'until', 'return', 'break', 'and', 'or', 'not', 'true', 'false', 'nil'
  ]),
  mermaid: buildWordSet([
    'flowchart', 'graph', 'sequenceDiagram', 'classDiagram', 'stateDiagram', 'stateDiagram-v2',
    'erDiagram', 'gantt', 'pie', 'journey', 'gitGraph', 'mindmap', 'timeline', 'subgraph', 'end',
    'participant', 'actor', 'Note', 'loop', 'alt', 'else', 'opt', 'par', 'and', 'classDef', 'style', 'click'
  ])
};

function readQuoted(stream: { next: () => string | void | null; eol: () => boolean }, quote: string): void {
  let escaped = false;
  while (!stream.eol()) {
    const ch = stream.next();
    if (escaped) escaped = false;
    else if (ch === '\\') escaped = true;
    else if (ch === quote) break;
  }
}

const shellParser: StreamParser<{ inComment?: boolean }> = {
  startState: () => ({}),
  token(stream) {
    if (stream.eatSpace()) return null;
    if (stream.peek() === '#') { stream.skipToEnd(); return 'comment'; }
    const ch = stream.next();
    if (ch === '"' || ch === '\'') { readQuoted(stream, ch); return 'string'; }
    if (ch === '$') { stream.eatWhile(/[A-Za-z0-9_{}]/); return 'variableName'; }
    if (ch && /[0-9]/.test(ch)) { stream.eatWhile(/[0-9._]/); return 'number'; }
    if (ch && /[A-Za-z_]/.test(ch)) {
      stream.eatWhile(/[A-Za-z0-9_-]/);
      const word = stream.current();
      if (SHELL_KEYWORDS.has(word)) return 'keyword';
      if (stream.peek() === '=') return 'propertyName';
      return 'variableName';
    }
    return 'operator';
  }
};

const dockerfileParser: StreamParser<Record<string, never>> = {
  startState: () => ({}),
  token(stream) {
    if (stream.eatSpace()) return null;
    if (stream.peek() === '#') { stream.skipToEnd(); return 'comment'; }
    const ch = stream.next();
    if (ch === '"' || ch === '\'') { readQuoted(stream, ch); return 'string'; }
    if (ch === '$') { stream.eatWhile(/[A-Za-z0-9_{}]/); return 'variableName'; }
    if (ch && /[A-Za-z_]/.test(ch)) {
      stream.eatWhile(/[A-Za-z0-9_-]/);
      const word = stream.current().toUpperCase();
      if (DOCKER_KEYWORDS.has(word)) return 'keyword';
      return 'variableName';
    }
    return null;
  }
};

const configParser: StreamParser<Record<string, never>> = {
  startState: () => ({}),
  token(stream) {
    if (stream.eatSpace()) return null;
    const peek = stream.peek();
    if (peek === '#' || peek === ';') { stream.skipToEnd(); return 'comment'; }
    if (stream.sol() && peek === '[') { stream.skipToEnd(); return 'heading'; }
    const ch = stream.next();
    if (ch === '"' || ch === '\'') { readQuoted(stream, ch); return 'string'; }
    if (ch && /[0-9]/.test(ch)) { stream.eatWhile(/[0-9.:_-]/); return 'number'; }
    if (ch && /[A-Za-z_.-]/.test(ch)) {
      stream.eatWhile(/[A-Za-z0-9_.-]/);
      const word = stream.current();
      if (word === 'true' || word === 'false') return 'bool';
      if (stream.match(/^\s*[=:]/, false)) return 'propertyName';
      return 'variableName';
    }
    return 'operator';
  }
};

const diffParser: StreamParser<Record<string, never>> = {
  startState: () => ({}),
  token(stream) {
    if (stream.sol()) {
      if (stream.match('@@')) { stream.skipToEnd(); return 'heading'; }
      if (stream.match('+++') || stream.match('---') || stream.match('diff ')) { stream.skipToEnd(); return 'keyword'; }
      if (stream.peek() === '+') { stream.skipToEnd(); return 'inserted'; }
      if (stream.peek() === '-') { stream.skipToEnd(); return 'deleted'; }
    }
    stream.skipToEnd();
    return null;
  }
};

const logParser: StreamParser<Record<string, never>> = {
  startState: () => ({}),
  token(stream) {
    if (stream.eatSpace()) return null;
    if (stream.match(/^\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}:\d{2}(?:[.,]\d+)?Z?/)) return 'number';
    if (stream.match(/\b(?:ERROR|FATAL|SEVERE|EXCEPTION|FAILED)\b/i)) return 'deleted';
    if (stream.match(/\b(?:WARN|WARNING)\b/i)) return 'changed';
    if (stream.match(/\b(?:INFO|DEBUG|TRACE|OK|PASS)\b/i)) return 'keyword';
    const ch = stream.next();
    if (ch === '"' || ch === '\'') { readQuoted(stream, ch); return 'string'; }
    return null;
  }
};

function createCLikeParser(keywordLang: string, hashComment = false): StreamParser<{ blockComment: boolean }> {
  const keywords = GENERAL_KEYWORDS[keywordLang] || new Set<string>();
  return {
    startState: () => ({ blockComment: false }),
    token(stream, state) {
      if (state.blockComment) {
        if (stream.match('*/')) { state.blockComment = false; return 'comment'; }
        stream.next();
        return 'comment';
      }
      if (stream.eatSpace()) return null;
      if (stream.match('/*')) { state.blockComment = true; return 'comment'; }
      if (stream.match('//') || (hashComment && stream.peek() === '#')) { stream.skipToEnd(); return 'comment'; }
      const ch = stream.next();
      if (ch === '"' || ch === '\'' || ch === '`') { readQuoted(stream, ch); return 'string'; }
      if (ch === '@' && stream.eatWhile(/[A-Za-z0-9_]/)) return 'typeName';
      if (ch && /[0-9]/.test(ch)) { stream.eatWhile(/[0-9a-fA-FxXoObB._]/); return 'number'; }
      if (ch && /[A-Za-z_]/.test(ch)) {
        stream.eatWhile(/[A-Za-z0-9_-]/);
        const word = stream.current();
        if (keywords.has(word)) return 'keyword';
        if (word[0] >= 'A' && word[0] <= 'Z') return 'typeName';
        if (stream.peek() === '(') return 'function';
        return 'variableName';
      }
      return 'operator';
    }
  };
}

export type StreamLanguageKey =
  | 'shell' | 'dockerfile' | 'toml' | 'diff' | 'log'
  | 'kotlin' | 'csharp' | 'swift' | 'dart' | 'ruby' | 'php'
  | 'protobuf' | 'graphql' | 'prisma' | 'hcl' | 'lua' | 'mermaid';

export function buildStreamLanguageExtension(key: StreamLanguageKey): Extension {
  switch (key) {
    case 'shell': return StreamLanguage.define(shellParser);
    case 'dockerfile': return StreamLanguage.define(dockerfileParser);
    case 'toml': return StreamLanguage.define(configParser);
    case 'diff': return StreamLanguage.define(diffParser);
    case 'log': return StreamLanguage.define(logParser);
    case 'ruby': return StreamLanguage.define(createCLikeParser('ruby', true));
    case 'hcl': return StreamLanguage.define(createCLikeParser('hcl', true));
    case 'graphql': return StreamLanguage.define(createCLikeParser('graphql', true));
    case 'mermaid': return StreamLanguage.define(createCLikeParser('mermaid', false));
    default: return StreamLanguage.define(createCLikeParser(key, false));
  }
}
