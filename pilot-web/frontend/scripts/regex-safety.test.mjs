import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { register } from 'node:module';
import { dirname, relative, resolve } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const srcDir = resolve(root, 'src');

register(
  'data:text/javascript,export async function load(url,context,nextLoad){if(url.endsWith(".css"))return{shortCircuit:true,format:"module",source:""};return nextLoad(url,context);}'
);

const { buildMcpAppSrcDoc } = await import('../src/components/mcp/McpAppFrame.tsx');
const { buildSandboxDocument, createSandboxWidgetId } = await import('../src/lib/content/sandbox-widget.ts');

function walkSourceFiles(dir, out = []) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = resolve(dir, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === 'generated' || entry.name === 'node_modules') continue;
      walkSourceFiles(full, out);
    } else if (/\.(ts|tsx|js|mjs)$/.test(entry.name) && !entry.name.includes('.test.')) {
      out.push(full);
    }
  }
  return out;
}

function readQuantifier(pattern, index) {
  if (index >= pattern.length) return { kind: 'none', raw: '', next: index };
  const ch = pattern[index];
  if (ch === '*' || ch === '+') {
    let next = index + 1;
    let raw = ch;
    if (next < pattern.length && pattern[next] === '?') {
      raw += '?';
      next += 1;
    }
    return { kind: 'unbounded', raw, next };
  }
  if (ch === '?') {
    let next = index + 1;
    let raw = '?';
    if (next < pattern.length && pattern[next] === '?') {
      raw += '?';
      next += 1;
    }
    return { kind: 'optional', raw, next };
  }
  if (ch === '{') {
    const m = /^\{(\d+)(?:,(\d*))?\}\??/.exec(pattern.slice(index));
    if (m) {
      const min = Number(m[1]);
      const hasComma = m[0].includes(',');
      const maxStr = m[2];
      const unbounded = hasComma && (!maxStr || Number(maxStr) > 50);
      const kind = unbounded ? 'unbounded' : (min === 0 ? 'optional' : 'fixed');
      return { kind, raw: m[0], next: index + m[0].length };
    }
  }
  return { kind: 'none', raw: '', next: index };
}

function skipCharClass(pattern, start) {
  let i = start;
  if (i < pattern.length && pattern[i] === '^') i += 1;
  if (i < pattern.length && pattern[i] === ']') i += 1;
  while (i < pattern.length) {
    if (pattern[i] === '\\') i += 2;
    else if (pattern[i] === ']') return i + 1;
    else i += 1;
  }
  return i;
}

function parseGroupHeader(pattern, openIndex) {
  if (pattern.startsWith('(?:', openIndex)) return { bodyStart: openIndex + 3, isLookaround: false };
  if (pattern.startsWith('(?=', openIndex) || pattern.startsWith('(?!', openIndex)) {
    return { bodyStart: openIndex + 3, isLookaround: true };
  }
  if (pattern.startsWith('(?<=', openIndex) || pattern.startsWith('(?<!', openIndex)) {
    return { bodyStart: openIndex + 4, isLookaround: true };
  }
  if (pattern.startsWith('(?<', openIndex)) {
    const gt = pattern.indexOf('>', openIndex + 3);
    return { bodyStart: gt >= 0 ? gt + 1 : openIndex + 3, isLookaround: false };
  }
  if (pattern.startsWith('(?', openIndex)) {
    const colon = pattern.indexOf(':', openIndex + 2);
    if (colon >= 0) return { bodyStart: colon + 1, isLookaround: false };
  }
  return { bodyStart: openIndex + 1, isLookaround: false };
}

/**
 * 扫描单个 JS 正则源文本，检测重复分组内包含无强制分隔符的无界量词形态
 * （如 `(?:[^>"']+|...)*`、`(a+)+`、`(a{1,})+`、`((a+))+`、`(a+b*)+`、`(a+b?)+`、`(a+a+)+`）。
 */
function findNestedUnboundedQuantifiers(pattern) {
  const issues = [];
  const stack = [];
  let i = 0;

  function recordAtom(atomKind, quant) {
    if (!stack.length || atomKind === 'assertion') return;
    const branches = stack[stack.length - 1].branches;
    const branch = branches[branches.length - 1];
    if (quant.kind === 'unbounded' || atomKind === 'unseparated-unbounded') {
      branch.hasUnbounded = true;
    } else if (quant.kind !== 'optional' && atomKind !== 'nullable') {
      branch.mandatorySeparators += 1;
    }
  }

  while (i < pattern.length) {
    const ch = pattern[i];
    if (ch === '\\') {
      const esc = pattern[i + 1] || '';
      const isAssertion = esc === 'b' || esc === 'B';
      i += 2;
      const q = readQuantifier(pattern, i);
      i = q.next;
      recordAtom(isAssertion ? 'assertion' : 'consuming', q);
    } else if (ch === '[') {
      i = skipCharClass(pattern, i + 1);
      const q = readQuantifier(pattern, i);
      i = q.next;
      recordAtom('consuming', q);
    } else if (ch === '(') {
      const { bodyStart, isLookaround } = parseGroupHeader(pattern, i);
      stack.push({ start: bodyStart, isLookaround, branches: [{ mandatorySeparators: 0, hasUnbounded: false }] });
      i = bodyStart;
    } else if (ch === '|') {
      if (stack.length) stack[stack.length - 1].branches.push({ mandatorySeparators: 0, hasUnbounded: false });
      i += 1;
    } else if (ch === ')') {
      const frame = stack.pop();
      const q = readQuantifier(pattern, i + 1);
      const closeIdx = i;
      i = q.next;
      if (!frame) continue;
      const hasUnseparatedUnbounded = frame.branches.some((b) => b.hasUnbounded && b.mandatorySeparators === 0);
      const isNullableGroup = frame.branches.some((b) => b.mandatorySeparators === 0 && !b.hasUnbounded);
      if (!frame.isLookaround && q.kind === 'unbounded' && hasUnseparatedUnbounded) {
        issues.push(`(${pattern.slice(frame.start, closeIdx)})${q.raw}`);
      }
      if (frame.isLookaround) recordAtom('assertion', q);
      else if (hasUnseparatedUnbounded) recordAtom('unseparated-unbounded', q);
      else if (isNullableGroup) recordAtom('nullable', q);
      else recordAtom('consuming', q);
    } else if (ch === '^' || ch === '$') {
      i += 1;
      recordAtom('assertion', { kind: 'none' });
    } else {
      i += 1;
      const q = readQuantifier(pattern, i);
      i = q.next;
      recordAtom('consuming', q);
    }
  }
  return issues;
}

function scriptKindFor(fileName) {
  if (fileName.endsWith('.tsx')) return ts.ScriptKind.TSX;
  if (fileName.endsWith('.ts')) return ts.ScriptKind.TS;
  if (fileName.endsWith('.jsx')) return ts.ScriptKind.JSX;
  return ts.ScriptKind.JS;
}

function unwrapExpression(expr) {
  let current = expr;
  while (current) {
    if (ts.isParenthesizedExpression(current) || ts.isAsExpression(current) || ts.isSatisfiesExpression(current) || ts.isNonNullExpression(current)) {
      current = current.expression;
    } else {
      break;
    }
  }
  return current;
}

function isStringRawTag(expr) {
  const tag = unwrapExpression(expr);
  return ts.isPropertyAccessExpression(tag)
    && tag.name.text === 'raw'
    && ts.isIdentifier(unwrapExpression(tag.expression))
    && unwrapExpression(tag.expression).text === 'String';
}

function evalTemplateNode(template, constants, depth, raw) {
  if (ts.isNoSubstitutionTemplateLiteral(template)) {
    return raw ? (template.rawText ?? template.text) : template.text;
  }
  if (!ts.isTemplateExpression(template)) return null;
  let out = raw ? (template.head.rawText ?? template.head.text) : template.head.text;
  for (const span of template.templateSpans) {
    const val = evalStringExpr(span.expression, constants, depth + 1);
    // 无法静态求值的动态插值按中性占位符处理，保证模板其余部分的嵌套量词仍可被完整检查
    out += val ?? 'X';
    out += raw ? (span.literal.rawText ?? span.literal.text) : span.literal.text;
  }
  return out;
}

function evalStringArrayExpr(expr, constants, depth) {
  const node = unwrapExpression(expr);
  if (ts.isIdentifier(node)) {
    const val = constants.get(node.text);
    return Array.isArray(val) ? val : null;
  }
  if (!ts.isArrayLiteralExpression(node)) return null;
  const parts = node.elements.map((el) => evalStringExpr(el, constants, depth + 1));
  return parts.every((p) => typeof p === 'string') ? parts : null;
}

function evalStringCallExpr(node, constants, depth) {
  if (!ts.isPropertyAccessExpression(node.expression)) return null;
  const method = node.expression.name.text;
  if (method === 'join') {
    const parts = evalStringArrayExpr(node.expression.expression, constants, depth + 1);
    if (!parts) return null;
    const sep = node.arguments.length > 0 ? (evalStringExpr(node.arguments[0], constants, depth + 1) ?? ',') : ',';
    return parts.join(sep);
  }
  if (method === 'concat') {
    const receiver = evalStringExpr(node.expression.expression, constants, depth + 1);
    const args = node.arguments.map((arg) => evalStringExpr(arg, constants, depth + 1));
    if (receiver === null && args.every((arg) => arg === null)) return null;
    return [receiver ?? 'X', ...args.map((arg) => arg ?? 'X')].join('');
  }
  return null;
}

function evalStringExpr(expr, constants, depth = 0) {
  if (!expr || depth > 16) return null;
  const node = unwrapExpression(expr);
  if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
    return node.text;
  }
  if (ts.isTemplateExpression(node)) {
    return evalTemplateNode(node, constants, depth, false);
  }
  if (ts.isTaggedTemplateExpression(node) && isStringRawTag(node.tag)) {
    return evalTemplateNode(node.template, constants, depth, true);
  }
  if (ts.isIdentifier(node)) {
    const val = constants.get(node.text);
    return typeof val === 'string' ? val : null;
  }
  if (ts.isPropertyAccessExpression(node) && node.name.text === 'source') {
    const base = unwrapExpression(node.expression);
    if (ts.isRegularExpressionLiteral(base)) return parseRegexLiteralSource(base.text);
    if (ts.isIdentifier(base)) {
      const val = constants.get(base.text);
      return typeof val === 'string' ? val : null;
    }
  }
  if (ts.isBinaryExpression(node) && node.operatorToken.kind === ts.SyntaxKind.PlusToken) {
    const left = evalStringExpr(node.left, constants, depth + 1);
    const right = evalStringExpr(node.right, constants, depth + 1);
    if (left === null && right === null) return null;
    return `${left ?? 'X'}${right ?? 'X'}`;
  }
  if (ts.isCallExpression(node)) {
    return evalStringCallExpr(node, constants, depth);
  }
  return null;
}

function parseRegexLiteralSource(rawText) {
  const lastSlash = rawText.lastIndexOf('/');
  if (!rawText.startsWith('/') || lastSlash <= 0) return '';
  return rawText.slice(1, lastSlash);
}

function isRegExpCallee(expr) {
  const node = unwrapExpression(expr);
  if (ts.isIdentifier(node)) return node.text === 'RegExp';
  if (ts.isPropertyAccessExpression(node) && node.name.text === 'RegExp') {
    const base = unwrapExpression(node.expression);
    return ts.isIdentifier(base) && (base.text === 'globalThis' || base.text === 'window');
  }
  return false;
}

function deleteBindingNames(binding, scope) {
  if (!binding) return;
  if (ts.isIdentifier(binding)) {
    scope.delete(binding.text);
  } else if (ts.isObjectBindingPattern(binding) || ts.isArrayBindingPattern(binding)) {
    for (const el of binding.elements) {
      if (ts.isBindingElement(el)) deleteBindingNames(el.name, scope);
    }
  }
}

function isScopeBoundary(node) {
  return ts.isBlock(node)
    || ts.isModuleBlock(node)
    || ts.isCaseClause(node)
    || ts.isDefaultClause(node)
    || ts.isFunctionLike(node)
    || ts.isCatchClause(node)
    || ts.isForStatement(node)
    || ts.isForInStatement(node)
    || ts.isForOfStatement(node);
}

function resolveBindingInit(init, scope) {
  const unwrapped = unwrapExpression(init);
  if (ts.isRegularExpressionLiteral(unwrapped)) {
    return parseRegexLiteralSource(unwrapped.text);
  }
  if (
    (ts.isNewExpression(unwrapped) || ts.isCallExpression(unwrapped))
    && isRegExpCallee(unwrapped.expression)
    && unwrapped.arguments
    && unwrapped.arguments.length > 0
  ) {
    return evalStringExpr(unwrapped.arguments[0], scope);
  }
  if (ts.isArrayLiteralExpression(unwrapped)) {
    return evalStringArrayExpr(unwrapped, scope, 0);
  }
  return evalStringExpr(unwrapped, scope);
}

function collectModuleConstants(sf) {
  const moduleConstants = new Map();
  const topDecls = [];
  for (const stmt of sf.statements) {
    if (ts.isVariableStatement(stmt) && (stmt.declarationList.flags & ts.NodeFlags.Const) !== 0) {
      for (const decl of stmt.declarationList.declarations) {
        if (ts.isIdentifier(decl.name) && decl.initializer) topDecls.push(decl);
      }
    }
  }
  for (let pass = 0; pass < 4; pass += 1) {
    let changed = false;
    for (const decl of topDecls) {
      const name = decl.name.text;
      if (moduleConstants.has(name)) continue;
      const val = resolveBindingInit(decl.initializer, moduleConstants);
      if (val !== null) {
        moduleConstants.set(name, val);
        changed = true;
      }
    }
    if (!changed) break;
  }
  return moduleConstants;
}

function extractInlineRegexSources(source, fileName = 'input.tsx') {
  const sf = ts.createSourceFile(fileName, source, ts.ScriptTarget.Latest, true, scriptKindFor(fileName));
  const moduleConstants = collectModuleConstants(sf);
  const results = [];

  // 按词法作用域遍历 AST，支持块级/形参遮蔽、String.raw、常量数组 join 与 RegExp.source 展开
  function visit(node, scope) {
    let nextScope = scope;
    if (isScopeBoundary(node)) {
      nextScope = new Map(scope);
      if (ts.isFunctionLike(node) && node.parameters) {
        for (const param of node.parameters) deleteBindingNames(param.name, nextScope);
      }
      if (ts.isCatchClause(node) && node.variableDeclaration) {
        deleteBindingNames(node.variableDeclaration.name, nextScope);
      }
    }
    if (ts.isVariableDeclaration(node)) {
      if (ts.isIdentifier(node.name)) {
        const val = node.initializer ? resolveBindingInit(node.initializer, nextScope) : null;
        if (val !== null) nextScope.set(node.name.text, val);
        else nextScope.delete(node.name.text);
      } else {
        deleteBindingNames(node.name, nextScope);
      }
    }
    if (ts.isRegularExpressionLiteral(node)) {
      const pattern = parseRegexLiteralSource(node.text);
      if (pattern) {
        const { line } = sf.getLineAndCharacterOfPosition(node.getStart(sf));
        results.push({ line: line + 1, pattern });
      }
    } else if (
      (ts.isNewExpression(node) || ts.isCallExpression(node))
      && isRegExpCallee(node.expression)
      && node.arguments
      && node.arguments.length > 0
    ) {
      const pattern = evalStringExpr(node.arguments[0], nextScope);
      if (pattern) {
        const { line } = sf.getLineAndCharacterOfPosition(node.getStart(sf));
        results.push({ line: line + 1, pattern });
      }
    }
    ts.forEachChild(node, (child) => visit(child, nextScope));
  }
  visit(sf, new Map(moduleConstants));
  return results;
}

test('前端 HTML 消毒正则对 50KB 未闭合标签与注释保持严格线性 O(n) 性能，且不误删普通 meta', () => {
  const widgetId = createSandboxWidgetId();
  const payloads = [
    '<meta ' + 'a'.repeat(50_000),
    '<base ' + 'b'.repeat(50_000),
    '<!doctype html ' + 'c'.repeat(50_000),
    '<html ' + 'd'.repeat(50_000),
    '<head ' + 'e'.repeat(50_000),
    '<meta data-x="' + 'f'.repeat(50_000),
    ' '.repeat(25_000) + '<!-- ' + 'g'.repeat(25_000)
  ];

  const started = performance.now();
  for (const payload of payloads) {
    const mcp = buildMcpAppSrcDoc(payload, 'text/html');
    assert.ok(mcp.includes('Content-Security-Policy'));
    const sbx = buildSandboxDocument(payload, { widgetId, theme: 'dark' });
    assert.ok(sbx.includes('Content-Security-Policy'));
  }
  const elapsedMs = performance.now() - started;
  assert.ok(elapsedMs < 1500, `50KB 对抗输入消毒耗时过长：${elapsedMs.toFixed(1)}ms`);

  // 含 "http-equiv" 文本但属性名并非 http-equiv 的普通 meta 不应被误删
  const benign = '<!doctype html><html><head><meta name="description" content="about http-equiv header"></head><body>ok</body></html>';
  const mcpBenign = buildMcpAppSrcDoc(benign, 'text/html');
  const sbxBenign = buildSandboxDocument(benign, { widgetId, theme: 'light' });
  assert.ok(mcpBenign.includes('name="description"'), 'McpAppFrame 不应误删普通 meta description');
  assert.ok(sbxBenign.includes('name="description"'), 'sandbox-widget 不应误删普通 meta description');
});

test('静态扫描：前端源码禁止无强制分隔符的无界量词嵌套在重复分组内的指数 ReDoS 正则', () => {
  // 自测：确认检测器能准确拦截各类经典 ReDoS 形态且不误报线性互斥分组
  const mustReject = [
    '<meta\\b(?:[^>"\']+|"[^"]*"|\'[^\']*\')*>',
    '(a+)+',
    '(a{1,})+',
    '(a{2,})+',
    '(a{0,100})+',
    '((a+))+',
    '((?:a+))+',
    '((a+){2})+',
    '(a+b*)+',
    '(a+b?)+',
    '(a+a+)+',
    '(?:\\s*a+)+',
    '(?:\\ba+)+',
  ];
  for (const bad of mustReject) {
    assert.ok(findNestedUnboundedQuantifiers(bad).length > 0, `检测器漏报 ReDoS 形态：${bad}`);
  }
  assert.equal(findNestedUnboundedQuantifiers('<meta\\b[^>"\']*(?:(?:"[^"]*"|\'[^\']*\')[^>"\']*)*>').length, 0);
  assert.equal(findNestedUnboundedQuantifiers('^\\s*(?:<!--[\\s\\S]*?-->\\s*)*').length, 0);

  // 自测：确认 AST 提取器覆盖多行 new RegExp(...)、String.raw、具名数组 join、RegExp.source、concat 及形参遮蔽
  const synthetic = `
    // 注释中的 /(a+)+/ 不应触发误报
    const PART_A = '(?:[^>"\\']+';
    const PART_B =
      '|"[^"]*"' +
      "|'[^']*')*";
    const PARTS_ARR = ['(w{1,}', ')+'];
    const BASE_RE = new RegExp('(v+)');
    const SHADOWED = '(q+)+';
    const r1 = new RegExp(
      '<meta\\\\b' +
      (PART_A + PART_B) +
      '>',
      'gi'
    );
    const r2 = new RegExp(
      \`<base\\\\b\${PART_A}\${PART_B}>\`,
      'i'
    );
    const r3 = RegExp(
      [
        '(x+',
        ')+'
      ].join(''),
      'g'
    );
    const r4 = new RegExp('<tag\\\\b(?:[^>"\\']+|"[^"]*")*>', 'i');
    const r5 = new RegExp(String.raw\`<link\\b(?:[^>"']+|"[^"]*")*>\`, 'gi');
    const r6 = new RegExp(PARTS_ARR.join(''), 'g');
    const r7 = new RegExp(BASE_RE.source + '+', 'g');
    const r8 = new RegExp('(y+'.concat(')+'), 'g');
    function safeScope() {
      const P = 'ok';
      return P;
    }
    function shadowedParam(SHADOWED: string) {
      return new RegExp(SHADOWED);
    }
    function badScope() {
      const P = '((z+))+';
      return new RegExp(
        P,
        'i'
      );
    }
  `;
  const extracted = extractInlineRegexSources(synthetic, 'synthetic.ts');
  // 应提取到 BASE_RE + r1..r8 + badScope 共 10 个正则；shadowedParam(SHADOWED) 因形参遮蔽不应泄漏外层常量
  assert.equal(extracted.length, 10, `应提取到 10 个正则（不含被形参遮蔽的动态参数），实际：${extracted.length}`);
  const dangerousHits = extracted.filter((item) => findNestedUnboundedQuantifiers(item.pattern).length > 0);
  assert.equal(dangerousHits.length, 9, `应拦截全部 9 个动态 ReDoS 正则，实际：${dangerousHits.length}`);

  const violations = [];
  for (const file of walkSourceFiles(srcDir)) {
    const src = readFileSync(file, 'utf8');
    for (const { line, pattern } of extractInlineRegexSources(src, file)) {
      const issues = findNestedUnboundedQuantifiers(pattern);
      if (issues.length > 0) {
        violations.push(`${relative(root, file)}:${line} -> ${issues.join(' | ')}`);
      }
    }
  }
  assert.deepEqual(violations, [], `检测到前端指数回溯风险正则：\n${violations.join('\n')}`);
});
