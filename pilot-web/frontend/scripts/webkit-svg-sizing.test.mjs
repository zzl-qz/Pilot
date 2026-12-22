import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const ts = require('typescript');

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const SRC_DIR = resolve(ROOT, 'src');

/**
 * 具备明确 CSS 尺寸规则的受管 SVG className 白名单。
 * 任一新增白名单项都必须由下方 CSS 核验用例确认真实存在显式 width 声明，防止类名失效导致 WKWebView 折叠为 0×0px。
 */
const MANAGED_SIZED_SVG_CLASSES = new Set([
  'ui-icon',
  'context-ring',
  'pet-sign',
  'ide-file-icon',
  'ide-sym-badge',
  'ide-run-kind-icon',
  'pipeline-step-svg',
  'upv-checker-svg',
  'browser-replay-icon',
  'process-kind-icon',
  'process-chevron-svg'
]);

function walkFiles(dir, ext) {
  const out = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) out.push(...walkFiles(full, ext));
    else if (entry.isFile() && full.endsWith(ext)) out.push(full);
  }
  return out.sort();
}

function extractExprTokens(expr, tokens) {
  if (!expr) return;
  if (ts.isStringLiteral(expr) || ts.isNoSubstitutionTemplateLiteral(expr)) {
    tokens.push(...expr.text.split(/\s+/).filter(Boolean));
  } else if (ts.isTemplateExpression(expr)) {
    tokens.push(...expr.head.text.split(/\s+/).filter(Boolean));
    for (const span of expr.templateSpans) {
      tokens.push(...span.literal.text.split(/\s+/).filter(Boolean));
    }
  } else if (ts.isCallExpression(expr) && ts.isPropertyAccessExpression(expr.expression) && expr.expression.name.text === 'trim') {
    extractExprTokens(expr.expression.expression, tokens);
  }
}

function extractClassTokens(attrNode) {
  const tokens = [];
  const init = attrNode.initializer;
  if (!init) return tokens;
  if (ts.isStringLiteral(init)) {
    tokens.push(...init.text.split(/\s+/).filter(Boolean));
  } else if (ts.isJsxExpression(init)) {
    extractExprTokens(init.expression, tokens);
  }
  return tokens;
}

function objectLiteralHasWidthAndHeight(expr) {
  if (!expr || !ts.isObjectLiteralExpression(expr)) return false;
  let hasWidth = false;
  let hasHeight = false;
  for (const prop of expr.properties) {
    if (ts.isPropertyAssignment(prop) || ts.isShorthandPropertyAssignment(prop)) {
      const name = prop.name && ts.isIdentifier(prop.name)
        ? prop.name.text
        : prop.name && ts.isStringLiteral(prop.name)
          ? prop.name.text
          : '';
      if (name === 'width') hasWidth = true;
      if (name === 'height') hasHeight = true;
    } else if (ts.isSpreadAssignment(prop)) {
      // 允许如 ...boxStyle(box) 这类明确返回位置与宽高的布局辅助函数
      const spreadText = prop.expression.getText();
      if (/boxStyle\s*\(/.test(spreadText)) return true;
    }
  }
  return hasWidth && hasHeight;
}

function resolveSpreadObject(node, identifierName) {
  let cursor = node.parent;
  while (cursor) {
    if (ts.isBlock(cursor) || ts.isSourceFile(cursor)) {
      for (const stmt of cursor.statements) {
        if (!ts.isVariableStatement(stmt)) continue;
        for (const decl of stmt.declarationList.declarations) {
          if (ts.isIdentifier(decl.name) && decl.name.text === identifierName && decl.initializer) {
            return decl.initializer;
          }
        }
      }
    }
    cursor = cursor.parent;
  }
  return null;
}

function inspectSvgElement(node, sourceFile) {
  let hasWidth = false;
  let hasHeight = false;
  let hasManagedClass = false;
  let hasSizedStyle = false;
  let hasSizedSpread = false;

  for (const prop of node.attributes.properties) {
    if (ts.isJsxAttribute(prop)) {
      const name = prop.name.getText(sourceFile);
      if (name === 'width' && prop.initializer) hasWidth = true;
      if (name === 'height' && prop.initializer) hasHeight = true;
      if (name === 'className') {
        const tokens = extractClassTokens(prop);
        if (tokens.some((token) => MANAGED_SIZED_SVG_CLASSES.has(token))) hasManagedClass = true;
      }
      if (name === 'style' && prop.initializer && ts.isJsxExpression(prop.initializer)) {
        if (objectLiteralHasWidthAndHeight(prop.initializer.expression)) hasSizedStyle = true;
      }
    } else if (ts.isJsxSpreadAttribute(prop) && ts.isIdentifier(prop.expression)) {
      const init = resolveSpreadObject(node, prop.expression.text);
      if (objectLiteralHasWidthAndHeight(init)) hasSizedSpread = true;
    }
  }

  return {
    ok: (hasWidth && hasHeight) || hasManagedClass || hasSizedStyle || hasSizedSpread,
    hasWidth,
    hasHeight,
    hasManagedClass,
    hasSizedStyle,
    hasSizedSpread
  };
}

test('全仓 TSX 内联 <svg> 均具备显式宽高或受管 CSS 尺寸类名，防止 macOS WKWebView/Safari 折叠为 0×0px', () => {
  const tsxFiles = walkFiles(SRC_DIR, '.tsx');
  assert.ok(tsxFiles.length > 0, '应扫描到 TSX 源码文件');

  let svgCount = 0;
  const violations = [];

  for (const filePath of tsxFiles) {
    const content = readFileSync(filePath, 'utf8');
    if (!content.includes('<svg')) continue;
    const sourceFile = ts.createSourceFile(filePath, content, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
    const rel = relative(ROOT, filePath).replace(/\\/g, '/');

    const visit = (node) => {
      if ((ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node))
        && node.tagName.getText(sourceFile) === 'svg') {
        svgCount += 1;
        const result = inspectSvgElement(node, sourceFile);
        if (!result.ok) {
          const { line } = sourceFile.getLineAndCharacterOfPosition(node.getStart(sourceFile));
          const snippet = node.getText(sourceFile).replace(/\s+/g, ' ').slice(0, 140);
          violations.push(`${rel}:${line + 1} 缺少显式 width/height 或受管尺寸类名 -> ${snippet}`);
        }
      }
      ts.forEachChild(node, visit);
    };
    visit(sourceFile);
  }

  assert.ok(svgCount >= 50, `预期扫描到至少 50 个内联 <svg>，实际仅 ${svgCount}`);
  assert.deepEqual(
    violations,
    [],
    `发现未显式设定尺寸的内联 <svg>（在 macOS WKWebView/Safari flex 按钮内会折叠为 0×0px）：\n${violations.join('\n')}`
  );
});

test('受管 SVG 尺寸白名单类名在 CSS 中均有显式 width 声明', () => {
  const cssCorpus = walkFiles(SRC_DIR, '.css')
    .map((filePath) => readFileSync(filePath, 'utf8'))
    .join('\n');

  const missing = [];
  for (const className of MANAGED_SIZED_SVG_CLASSES) {
    // 允许直接为 .className 或修饰变体 .className-* 声明 width（例如 .pet-sign-alert { width: 26% }）
    const rulePattern = new RegExp(`\\.${className}(?:-[\\w-]+)?[^{]*\\{[^}]*\\bwidth\\s*:`, 's');
    if (!rulePattern.test(cssCorpus)) missing.push(className);
  }

  assert.deepEqual(missing, [], `以下受管 SVG 类名缺少 CSS width 声明：${missing.join(', ')}`);
});

test('ComposerToolbar 与 WorkbenchTopbar 关键按钮内联 SVG 均显式声明 16×16 与受管类名', () => {
  const composerPath = resolve(SRC_DIR, 'components/composer/ComposerToolbar.tsx');
  const composerSrc = readFileSync(composerPath, 'utf8');
  const composerSf = ts.createSourceFile(composerPath, composerSrc, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const composerSvgs = [];
  const visitComposer = (node) => {
    if ((ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node))
      && node.tagName.getText(composerSf) === 'svg') {
      composerSvgs.push(node.getText(composerSf).replace(/\s+/g, ' '));
    }
    ts.forEachChild(node, visitComposer);
  };
  visitComposer(composerSf);

  assert.equal(composerSvgs.length, 3, 'ComposerToolbar 应包含 context-ring、COMPOSER_STOP_ICON 与 COMPOSER_SEND_ICON 共 3 个内联 SVG');
  for (const tag of composerSvgs) {
    assert.match(tag, /\bwidth="16"/, `ComposerToolbar SVG 必须显式 width="16"：${tag}`);
    assert.match(tag, /\bheight="16"/, `ComposerToolbar SVG 必须显式 height="16"：${tag}`);
    assert.match(tag, /\bclassName="(?:ui-icon|context-ring)"/, `ComposerToolbar SVG 必须携带 ui-icon 或 context-ring：${tag}`);
  }
  assert.match(composerSrc, /id="stop-run"[\s\S]*?icon=\{COMPOSER_STOP_ICON\}/, '#stop-run 应使用带显式尺寸的 COMPOSER_STOP_ICON');
  assert.match(composerSrc, /id="send"[\s\S]*?icon=\{COMPOSER_SEND_ICON\}/, '#send 排队态应使用带显式尺寸的 COMPOSER_SEND_ICON');
  assert.match(composerSrc, /icon=\{sendAction\.stop \? COMPOSER_STOP_ICON : COMPOSER_SEND_ICON\}/, '#send 主按钮应复用 COMPOSER_STOP_ICON / COMPOSER_SEND_ICON');

  const topbarPath = resolve(SRC_DIR, 'components/shell/WorkbenchTopbar.tsx');
  const topbarSrc = readFileSync(topbarPath, 'utf8');
  assert.match(
    topbarSrc,
    /REVIEW_PANE_ICON\s*=\s*\(\s*<svg\s+[^>]*className="ui-icon"[^>]*width="16"[^>]*height="16"[^>]*viewBox="0 0 16 16"/s,
    'WorkbenchTopbar 的 REVIEW_PANE_ICON 必须显式声明 className="ui-icon" width="16" height="16"'
  );
});
