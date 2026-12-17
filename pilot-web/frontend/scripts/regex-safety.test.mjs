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

/**
 * 扫描单个 JS 正则源文本，检测重复分组内直接包含无界量词且无强制分隔符的指数回溯形态
 * （如 `(?:[^>"']+|...)*`、`(a+)+`、`([a-z]*)*`）。
 */
function findNestedUnboundedQuantifiers(pattern) {
  const issues = [];
  const stack = [];
  let i = 0;
  while (i < pattern.length) {
    const ch = pattern[i];
    if (ch === '\\') {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.atoms += 1;
      }
      i += 2;
    } else if (ch === '[') {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.atoms += 1;
      }
      i += 1;
      if (i < pattern.length && pattern[i] === '^') i += 1;
      if (i < pattern.length && pattern[i] === ']') i += 1;
      while (i < pattern.length) {
        if (pattern[i] === '\\') i += 2;
        else if (pattern[i] === ']') {
          i += 1;
          break;
        } else i += 1;
      }
    } else if (ch === '(') {
      let bodyStart = i + 1;
      if (pattern.startsWith('(?:', i) || pattern.startsWith('(?=', i) || pattern.startsWith('(?!', i)) {
        bodyStart = i + 3;
      } else if (pattern.startsWith('(?<=', i) || pattern.startsWith('(?<!', i)) {
        bodyStart = i + 4;
      } else if (pattern.startsWith('(?<', i)) {
        const gt = pattern.indexOf('>', i + 3);
        bodyStart = gt >= 0 ? gt + 1 : i + 3;
      }
      stack.push({ start: bodyStart, branches: [{ atoms: 0, hasUnbounded: false }] });
      i = bodyStart;
    } else if (ch === '|') {
      if (stack.length) {
        stack[stack.length - 1].branches.push({ atoms: 0, hasUnbounded: false });
      }
      i += 1;
    } else if (ch === ')') {
      const frame = stack.pop();
      let qStart = i + 1;
      let unbounded = false;
      let qRaw = '';
      if (qStart < pattern.length && (pattern[qStart] === '*' || pattern[qStart] === '+')) {
        unbounded = true;
        qRaw = pattern[qStart];
        qStart += 1;
        if (qStart < pattern.length && pattern[qStart] === '?') {
          qRaw += '?';
          qStart += 1;
        }
      } else if (qStart < pattern.length && pattern[qStart] === '{') {
        const m = /^\{(\d+),(\d*)\}\??/.exec(pattern.slice(qStart));
        if (m && (!m[2] || Number(m[2]) > 50)) {
          unbounded = true;
          qRaw = m[0];
          qStart += m[0].length;
        }
      }
      if (frame && unbounded) {
        const dangerous = frame.branches.some((branch) => branch.hasUnbounded && branch.atoms <= 1);
        if (dangerous) {
          issues.push(`(${pattern.slice(frame.start, i)})${qRaw}`);
        }
      }
      if (stack.length) {
        const parentBranch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        parentBranch.atoms += 1;
        if (unbounded) parentBranch.hasUnbounded = true;
      }
      i = qStart;
    } else if (ch === '*' || ch === '+') {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.hasUnbounded = true;
      }
      i += 1;
      if (i < pattern.length && pattern[i] === '?') i += 1;
    } else if (ch === '?') {
      i += 1;
    } else {
      if (stack.length) {
        const branch = stack[stack.length - 1].branches[stack[stack.length - 1].branches.length - 1];
        branch.atoms += 1;
      }
      i += 1;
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

function evalStringExpr(expr, constants, depth = 0) {
  if (!expr || depth > 16) return null;
  const node = unwrapExpression(expr);
  if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
    return node.text;
  }
  if (ts.isTemplateExpression(node)) {
    let out = node.head.text;
    for (const span of node.templateSpans) {
      const val = evalStringExpr(span.expression, constants, depth + 1);
      // 无法静态求值的动态插值按中性占位符处理，保证模板其余部分的嵌套量词仍可被完整检查
      out += val ?? 'X';
      out += span.literal.text;
    }
    return out;
  }
  if (ts.isIdentifier(node)) {
    return constants.has(node.text) ? constants.get(node.text) : null;
  }
  if (ts.isPropertyAccessExpression(node) && node.name.text === 'source') {
    const base = unwrapExpression(node.expression);
    if (ts.isRegularExpressionLiteral(base)) {
      return parseRegexLiteralSource(base.text);
    }
    if (ts.isIdentifier(base) && constants.has(base.text)) {
      return constants.get(base.text);
    }
  }
  if (ts.isBinaryExpression(node) && node.operatorToken.kind === ts.SyntaxKind.PlusToken) {
    const left = evalStringExpr(node.left, constants, depth + 1);
    const right = evalStringExpr(node.right, constants, depth + 1);
    if (left === null && right === null) return null;
    return `${left ?? 'X'}${right ?? 'X'}`;
  }
  if (
    ts.isCallExpression(node)
    && ts.isPropertyAccessExpression(node.expression)
    && node.expression.name.text === 'join'
    && ts.isArrayLiteralExpression(unwrapExpression(node.expression.expression))
  ) {
    const arr = unwrapExpression(node.expression.expression);
    const sep = node.arguments.length > 0 ? (evalStringExpr(node.arguments[0], constants, depth + 1) ?? ',') : ',';
    const parts = arr.elements.map((el) => evalStringExpr(el, constants, depth + 1));
    if (parts.every((p) => p !== null)) return parts.join(sep);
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

function extractInlineRegexSources(source, fileName = 'input.tsx') {
  const sf = ts.createSourceFile(fileName, source, ts.ScriptTarget.Latest, true, scriptKindFor(fileName));
  const moduleConstants = new Map();
  const results = [];

  function resolveInit(init, scope) {
    const unwrapped = unwrapExpression(init);
    if (ts.isRegularExpressionLiteral(unwrapped)) {
      return parseRegexLiteralSource(unwrapped.text);
    }
    return evalStringExpr(unwrapped, scope);
  }

  // 第一遍：收集模块顶层静态常量（支持多行拼接、模板字面量、括号与链式引用）
  const topDecls = [];
  for (const stmt of sf.statements) {
    if (ts.isVariableStatement(stmt)) {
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
      const val = resolveInit(decl.initializer, moduleConstants);
      if (val !== null) {
        moduleConstants.set(name, val);
        changed = true;
      }
    }
    if (!changed) break;
  }

  // 第二遍：按词法作用域遍历 AST，支持同名局部常量覆盖，提取正则字面量与 RegExp(...) / new RegExp(...)
  function visit(node, scope) {
    let nextScope = scope;
    if (ts.isBlock(node) || ts.isModuleBlock(node) || ts.isCaseClause(node) || ts.isDefaultClause(node)) {
      nextScope = new Map(scope);
    }
    if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.initializer) {
      const val = resolveInit(node.initializer, nextScope);
      if (val !== null) nextScope.set(node.name.text, val);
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

test('静态扫描：前端源码禁止单分支无界量词嵌套在重复分组内的指数 ReDoS 正则', () => {
  // 自测：确认检测器能准确拦截 `(?:[^>"']+|"[^"]*"|'[^']*')*` 等经典 ReDoS
  assert.ok(findNestedUnboundedQuantifiers('<meta\\b(?:[^>"\']+|"[^"]*"|\'[^\']*\')*>').length > 0);
  assert.ok(findNestedUnboundedQuantifiers('(a+)+').length > 0);
  assert.equal(findNestedUnboundedQuantifiers('<meta\\b[^>"\']*(?:(?:"[^"]*"|\'[^\']*\')[^>"\']*)*>').length, 0);

  // 自测：确认 AST 提取器覆盖多行 new RegExp(...)、含引号字符串、跨行拼接、常量展开、无 new 的 RegExp(...) 及忽略注释
  const synthetic = `
    // 注释中的 /(a+)+/ 不应触发误报
    const PART_A = '(?:[^>"\\']+';
    const PART_B =
      '|"[^"]*"' +
      "|'[^']*')*";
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
    function safeScope() {
      const P = 'ok';
      return P;
    }
    function badScope() {
      const P = '(z+)+';
      return new RegExp(
        P,
        'i'
      );
    }
  `;
  const extracted = extractInlineRegexSources(synthetic, 'synthetic.ts');
  assert.equal(extracted.length, 5, `应提取到全部 5 个动态正则，实际：${extracted.length}`);
  for (const item of extracted) {
    assert.ok(
      findNestedUnboundedQuantifiers(item.pattern).length > 0,
      `第 ${item.line} 行多行/动态 ReDoS 正则未被拦截：${item.pattern}`
    );
  }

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
