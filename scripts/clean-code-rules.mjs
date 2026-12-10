// 已遵守 Clean Code 规范版本：v1.0
export const REQUIRED_HEADER = '已遵守 Clean Code 规范版本：v1.0';
export const MAX_FILE_LINES = 300;
export const MAX_LINE_COLUMNS = 120;

export const FORBIDDEN_ABBREVIATIONS = new Set([
  'svc', 'mgr', 'hdl', 'ctx', 'cfg', 'req', 'res', 'msg', 'btn', 'err', 'tmp',
  'val', 'idx', 'len', 'str', 'obj', 'arr', 'fn', 'cb', 'el', 'doc', 'win',
  'nav', 'pos', 'seq', 'sb', 'opts', 'ws', 'dl', 'disp', 'perm', 'repl',
  'col', 'num', 'buf'
]);

const SWALLOWED_CATCH_PATTERNS = [
  { name: 'empty-catch', regex: /\bcatch\s*(?:\([^)]*\))?\s*\{\s*(?:\/\*[\s\S]*?\*\/\s*|\/\/[^\r\n]*\s*)*\}/g },
  { name: 'promise-swallow', regex: /\.catch\s*\(\s*\([^)]*\)\s*=>\s*(?:\{\s*\}|null|undefined|false|\[\s*\])\s*\)/g },
  { name: 'bare-except', regex: /^\s*except\s*:\s*(?:#[^\r\n]*)?$/gm }
];

const DECL_IDENTIFIER_PATTERN =
  /\b(?:const|let|var|final|int|long|double|float|boolean|String|Path|Object|List|Map|Set)\s+([a-zA-Z_]\w*)\b/g;
const CATCH_SINGLE_LETTER_PATTERN = /\bcatch\s*\(\s*(?:[\w.<>| ]+\s+)?([a-zA-Z_])\s*\)/g;
const JAVA_PUBLIC_FN_PATTERN = new RegExp(
  '^\\s*public\\s+(?:static\\s+|final\\s+|synchronized\\s+)*' +
  '(?!class\\b|interface\\b|record\\b|enum\\b)[\\w<>\\[\\], ?]+\\s+[a-z]\\w*\\s*\\('
);

function createViolation(filePath, lineNumber, ruleId, message) {
  return { filePath, lineNumber, ruleId, message };
}

function maskStringLiterals(sourceText) {
  // 保留换行符以保持行号一致，仅把字符串与 Java 文本块内部字符替换为空格避免测试夹具误报。
  const pattern = /"""[\s\S]*?"""|"(?:\\.|[^"\\\r\n])*"|'(?:\\.|[^'\\\r\n])*'|`(?:\\.|[^`\\])*`/g;
  return sourceText.replace(pattern, (literal) => literal.replace(/[^\r\n]/g, ' '));
}

function isCommentOrBlankLine(rawLine) {
  const trimmed = rawLine.trim();
  if (trimmed.length === 0) return true;
  return trimmed.startsWith('//') || trimmed.startsWith('/*') || trimmed.startsWith('*') || trimmed.startsWith('*/');
}

/**
 * 校验文件顶部是否包含 Clean Code v1.0 规范声明（兼容首行 shebang）。
 *
 * @example
 * const violations = checkFileHeader('demo.ts', ['// 已遵守 Clean Code 规范版本：v1.0']);
 * // => []
 */
export function checkFileHeader(filePath, lines) {
  const firstLine = lines[0] ?? '';
  const headerLine = firstLine.startsWith('#!') ? (lines[1] ?? '') : firstLine;
  if (headerLine.includes(REQUIRED_HEADER)) return [];
  const detail = `Header "${headerLine.trim()}": expected "${REQUIRED_HEADER}"`;
  return [createViolation(filePath, 1, 'missing-standard-header', detail)];
}

/**
 * 校验单文件物理总行数不超过 300 行红线。
 *
 * @example
 * const violations = checkFileLineLimit('demo.ts', ['line 1']);
 * // => []
 */
export function checkFileLineLimit(filePath, lines) {
  if (lines.length <= MAX_FILE_LINES) return [];
  const detail = `File has ${lines.length} lines: expected <= ${MAX_FILE_LINES}`;
  return [createViolation(filePath, MAX_FILE_LINES + 1, 'file-too-large', detail)];
}

/**
 * 校验单行宽度不超过 120 列（排除纯 URL/导入路径注释行）。
 *
 * @example
 * const violations = checkLineWidthLimit('demo.ts', ['const price = 10;']);
 * // => []
 */
export function checkLineWidthLimit(filePath, lines) {
  const violations = [];
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].length <= MAX_LINE_COLUMNS) continue;
    if (lines[i].includes('http://') || lines[i].includes('https://')) continue;
    const detail = `Line has ${lines[i].length} columns: expected <= ${MAX_LINE_COLUMNS}`;
    violations.push(createViolation(filePath, i + 1, 'line-too-long', detail));
  }
  return violations;
}

function collectPatternMatches(filePath, maskedSource, matcher) {
  const violations = [];
  matcher.regex.lastIndex = 0;
  let match = matcher.regex.exec(maskedSource);
  while (match !== null) {
    const lineNumber = maskedSource.slice(0, match.index).split('\n').length;
    const snippet = match[0].slice(0, 48).replace(/\s+/g, ' ');
    const detail = `Swallowed catch "${snippet}": expected logging or rethrow`;
    violations.push(createViolation(filePath, lineNumber, matcher.name, detail));
    match = matcher.regex.exec(maskedSource);
  }
  return violations;
}

/**
 * 扫描空 catch、纯注释 catch、裸 except 与 Promise 静默吞异常写法。
 *
 * @example
 * const violations = checkSwallowedCatches('demo.ts', 'try {} catch (error) { throw error; }');
 * // => []
 */
export function checkSwallowedCatches(filePath, sourceText) {
  const maskedSource = maskStringLiterals(sourceText);
  const violations = [];
  for (const matcher of SWALLOWED_CATCH_PATTERNS) {
    violations.push(...collectPatternMatches(filePath, maskedSource, matcher));
  }
  return violations;
}

function checkIdentifierToken(filePath, lineText, lineNumber, identifier) {
  if (FORBIDDEN_ABBREVIATIONS.has(identifier)) {
    const detail = `Identifier "${identifier}": expected full word`;
    return createViolation(filePath, lineNumber, 'forbidden-abbreviation', detail);
  }
  if (identifier.length !== 1) return null;
  if (identifier === 'i' && /\bfor\s*\(\s*(?:let|var|int)\s+i\b/.test(lineText)) return null;
  const detail = `Identifier "${identifier}": expected descriptive name`;
  return createViolation(filePath, lineNumber, 'single-letter-variable', detail);
}

function inspectLineDeclarations(filePath, lineText, lineNumber) {
  const violations = [];
  DECL_IDENTIFIER_PATTERN.lastIndex = 0;
  let match = DECL_IDENTIFIER_PATTERN.exec(lineText);
  while (match !== null) {
    const violation = checkIdentifierToken(filePath, lineText, lineNumber, match[1]);
    if (violation) violations.push(violation);
    match = DECL_IDENTIFIER_PATTERN.exec(lineText);
  }
  CATCH_SINGLE_LETTER_PATTERN.lastIndex = 0;
  let catchMatch = CATCH_SINGLE_LETTER_PATTERN.exec(lineText);
  while (catchMatch !== null) {
    const detail = `Catch parameter "${catchMatch[1]}": expected descriptive error name`;
    violations.push(createViolation(filePath, lineNumber, 'single-letter-variable', detail));
    catchMatch = CATCH_SINGLE_LETTER_PATTERN.exec(lineText);
  }
  return violations;
}

/**
 * 扫描变量与 catch 声明中的禁用缩写及非循环单字母变量。
 *
 * @example
 * const violations = checkForbiddenIdentifiers('demo.ts', ['const totalPrice = 10;']);
 * // => []
 */
export function checkForbiddenIdentifiers(filePath, lines) {
  const maskedLines = maskStringLiterals(lines.join('\n')).split('\n');
  const violations = [];
  for (let i = 0; i < maskedLines.length; i++) {
    if (isCommentOrBlankLine(maskedLines[i])) continue;
    violations.push(...inspectLineDeclarations(filePath, maskedLines[i], i + 1));
  }
  return violations;
}

function hasPrecedingDocWithExample(lines, declarationIndex) {
  let cursor = declarationIndex - 1;
  while (cursor >= 0 && (lines[cursor].trim().startsWith('@') || lines[cursor].trim() === '')) cursor--;
  if (cursor < 0 || !lines[cursor].trim().endsWith('*/')) return false;
  let blockStart = cursor;
  while (blockStart >= 0 && !lines[blockStart].trim().startsWith('/**')) blockStart--;
  if (blockStart < 0) return false;
  const commentText = lines.slice(blockStart, cursor + 1).join('\n');
  return commentText.includes('@example') || commentText.includes('{@code') || commentText.includes('示例');
}

function isExportedFunctionLine(lineText, extension) {
  if (extension === '.java') return JAVA_PUBLIC_FN_PATTERN.test(lineText);
  return /^\s*export\s+(?:async\s+)?function\s+[a-z][a-zA-Z0-9_]*\s*\(/.test(lineText);
}

function hasOverrideAnnotation(lines, declarationIndex) {
  let cursor = declarationIndex - 1;
  while (cursor >= 0 && lines[cursor].trim() === '') cursor--;
  return cursor >= 0 && lines[cursor].trim().startsWith('@Override');
}

/**
 * 校验公开/导出函数是否具备文档说明及至少一个调用示例（Java 的 @Override 方法继承接口文档）。
 *
 * @example
 * const violations = checkPublicDocExamples('demo.ts', ['/** ok @example f() *\/', 'export function f() {}'], '.ts');
 * // => []
 */
export function checkPublicDocExamples(filePath, lines, extension) {
  const maskedLines = maskStringLiterals(lines.join('\n')).split('\n');
  const violations = [];
  for (let i = 0; i < lines.length; i++) {
    if (!isExportedFunctionLine(maskedLines[i], extension)) continue;
    if (extension === '.java' && hasOverrideAnnotation(lines, i)) continue;
    if (hasPrecedingDocWithExample(lines, i)) continue;
    const detail = `Public function "${lines[i].trim().slice(0, 60)}": expected doc example`;
    violations.push(createViolation(filePath, i + 1, 'missing-public-example', detail));
  }
  return violations;
}
