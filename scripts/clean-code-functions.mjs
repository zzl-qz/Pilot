// 已遵守 Clean Code 规范版本：v1.0
import path from 'node:path';

export const MAX_FUNCTION_LINES = 20;
export const MAX_FUNCTION_PARAMS = 4;

const JAVA_NON_METHOD_KEYWORDS = new Set([
  'if', 'for', 'while', 'switch', 'catch', 'try', 'synchronized', 'else', 'new', 'return'
]);

function isCommentOrBlankLine(rawLine) {
  const trimmed = rawLine.trim();
  if (trimmed.length === 0) return true;
  return trimmed.startsWith('//') || trimmed.startsWith('/*') || trimmed.startsWith('*') || trimmed.startsWith('*/');
}

function countEffectiveLines(lines, startLineIndex, endLineIndex) {
  let effectiveCount = 0;
  for (let i = startLineIndex; i <= endLineIndex; i++) {
    if (!isCommentOrBlankLine(lines[i])) effectiveCount++;
  }
  return effectiveCount;
}

function countHeaderParameters(headerSlice) {
  const openIndex = headerSlice.indexOf('(');
  const closeIndex = headerSlice.lastIndexOf(')');
  if (openIndex < 0 || closeIndex <= openIndex) return 0;
  const rawParams = headerSlice.slice(openIndex + 1, closeIndex).trim();
  if (!rawParams) return 0;
  let angleDepth = 0;
  let count = 1;
  for (let i = 0; i < rawParams.length; i++) {
    if (rawParams[i] === '<') angleDepth++;
    else if (rawParams[i] === '>') angleDepth--;
    else if (rawParams[i] === ',' && angleDepth === 0) count++;
  }
  return count;
}

function buildJavaHeaderSlice(lines, lineIndex) {
  const parts = [];
  for (let i = lineIndex; i >= Math.max(0, lineIndex - 3); i--) {
    const trimmed = lines[i].trim();
    if (i < lineIndex && (isCommentOrBlankLine(trimmed) || trimmed.endsWith('}') || trimmed.endsWith(';'))) {
      break;
    }
    parts.unshift(trimmed);
    if (trimmed.includes('(')) break;
  }
  return parts.join(' ');
}

function detectJavaMethodHeader(lines, lineIndex) {
  const line = lines[lineIndex];
  if (!/\)\s*(?:throws\s+[\w.,\s]+)?\{\s*$/.test(line)) return null;
  const headerSlice = buildJavaHeaderSlice(lines, lineIndex);
  const matched = headerSlice.match(/\b([a-z][a-zA-Z0-9_]*)\s*\(/);
  if (!matched || JAVA_NON_METHOD_KEYWORDS.has(matched[1])) return null;
  return { methodName: matched[1], paramCount: countHeaderParameters(headerSlice), startIndex: lineIndex };
}

function buildViolation(filePath, lineNumber, ruleId, message) {
  return { filePath, lineNumber, ruleId, message };
}

function measureBraceDelta(lineText) {
  const stripped = lineText.replace(/'(?:\\.|[^'\\])'|"(?:\\.|[^"\\])*"/g, '');
  const opens = (stripped.match(/\{/g) ?? []).length;
  const closes = (stripped.match(/\}/g) ?? []).length;
  return opens - closes;
}

function evaluateJavaMethodClosure(filePath, lines, activeMethod, endIndex) {
  const count = countEffectiveLines(lines, activeMethod.startIndex, endIndex);
  if (count <= MAX_FUNCTION_LINES) return null;
  const detail = `Method "${activeMethod.methodName}" has ${count} effective lines: expected <= ${MAX_FUNCTION_LINES}`;
  return buildViolation(filePath, activeMethod.startIndex + 1, 'function-too-long', detail);
}

function evaluateJavaMethodParams(filePath, activeMethod, lineNumber) {
  if (!activeMethod || activeMethod.paramCount <= MAX_FUNCTION_PARAMS) return null;
  const detail = `Method "${activeMethod.methodName}" has ${activeMethod.paramCount} params: ` +
    `expected <= ${MAX_FUNCTION_PARAMS}`;
  return buildViolation(filePath, lineNumber, 'too-many-parameters', detail);
}

/**
 * 校验 Java 源码中每个类方法的有效代码行数不超过 20 行且参数个数不超过 4 个。
 *
 * @example
 * const violations = checkJavaMethodLengths('Demo.java', ['class Demo {', '  void run() {}', '}']);
 * // => []
 */
export function checkJavaMethodLengths(filePath, lines) {
  const violations = [];
  let braceDepth = 0;
  let activeMethod = null;
  for (let i = 0; i < lines.length; i++) {
    const delta = measureBraceDelta(lines[i]);
    if (!activeMethod && braceDepth === 1 && delta > 0) {
      activeMethod = detectJavaMethodHeader(lines, i);
      const paramViolation = evaluateJavaMethodParams(filePath, activeMethod, i + 1);
      if (paramViolation) violations.push(paramViolation);
    } else if (activeMethod && braceDepth + delta <= 1) {
      const lengthViolation = evaluateJavaMethodClosure(filePath, lines, activeMethod, i);
      if (lengthViolation) violations.push(lengthViolation);
      activeMethod = null;
    }
    braceDepth += delta;
  }
  return violations;
}

function isFunctionNode(tsApi, node) {
  return (
    tsApi.isFunctionDeclaration(node) ||
    tsApi.isMethodDeclaration(node) ||
    tsApi.isFunctionExpression(node) ||
    tsApi.isArrowFunction(node)
  );
}

function resolveFunctionName(tsApi, node) {
  if (node.name && tsApi.isIdentifier(node.name)) return node.name.text;
  if (node.parent && tsApi.isVariableDeclaration(node.parent) && tsApi.isIdentifier(node.parent.name)) {
    return node.parent.name.text;
  }
  return '<anonymous>';
}

function resolveScriptKind(tsApi, filePath) {
  const extension = path.extname(filePath).toLowerCase();
  if (extension === '.tsx') return tsApi.ScriptKind.TSX;
  if (extension === '.ts') return tsApi.ScriptKind.TS;
  return tsApi.ScriptKind.JS;
}

function collectJsFunctionViolations(context, node) {
  const { filePath, sourceFile, lines, tsApi } = context;
  const found = [];
  const startLine = sourceFile.getLineAndCharacterOfPosition(node.getStart(sourceFile)).line;
  const endLine = sourceFile.getLineAndCharacterOfPosition(node.body.getEnd()).line;
  const count = countEffectiveLines(lines, startLine, endLine);
  const functionName = resolveFunctionName(tsApi, node);
  if (count > MAX_FUNCTION_LINES) {
    const detail = `Function "${functionName}" has ${count} effective lines: expected <= ${MAX_FUNCTION_LINES}`;
    found.push(buildViolation(filePath, startLine + 1, 'function-too-long', detail));
  }
  if (node.parameters && node.parameters.length > MAX_FUNCTION_PARAMS) {
    const paramDetail = `Function "${functionName}" has ${node.parameters.length} params: ` +
      `expected <= ${MAX_FUNCTION_PARAMS}`;
    found.push(buildViolation(filePath, startLine + 1, 'too-many-parameters', paramDetail));
  }
  return found;
}

function checkNestedTernaryNode(context, node) {
  const { filePath, sourceFile, tsApi } = context;
  if (!tsApi.isConditionalExpression(node)) return null;
  if (!node.parent || !tsApi.isConditionalExpression(node.parent)) return null;
  const lineNumber = sourceFile.getLineAndCharacterOfPosition(node.getStart(sourceFile)).line + 1;
  return buildViolation(filePath, lineNumber, 'nested-ternary', 'Nested ternary found: expected guard clause');
}

/**
 * 使用 TypeScript AST 校验 TS/TSX/JS/MJS 中所有函数有效行数 <= 20、参数 <= 4 且无嵌套三元。
 *
 * @example
 * // checkJsFunctionLengths('demo.ts', 'export function greet() { return 1; }', lines, ts);
 * // => []
 */
export function checkJsFunctionLengths(filePath, sourceText, lines, tsApi) {
  const scriptKind = resolveScriptKind(tsApi, filePath);
  const sourceFile = tsApi.createSourceFile(filePath, sourceText, tsApi.ScriptTarget.Latest, true, scriptKind);
  const context = { filePath, sourceFile, lines, tsApi };
  const violations = [];
  const visitNode = (node) => {
    if (isFunctionNode(tsApi, node) && node.body && tsApi.isBlock(node.body)) {
      violations.push(...collectJsFunctionViolations(context, node));
    }
    const ternaryViolation = checkNestedTernaryNode(context, node);
    if (ternaryViolation) violations.push(ternaryViolation);
    tsApi.forEachChild(node, visitNode);
  };
  visitNode(sourceFile);
  return violations;
}
