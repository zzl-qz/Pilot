// 已遵守 Clean Code 规范版本：v1.0
import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  checkFileHeader,
  checkFileLineLimit,
  checkForbiddenIdentifiers,
  checkLineWidthLimit,
  checkPublicDocExamples,
  checkSwallowedCatches
} from './clean-code-rules.mjs';
import { checkJavaMethodLengths, checkJsFunctionLengths } from './clean-code-functions.mjs';

const REPO_ROOT = path.resolve(fileURLToPath(new URL('..', import.meta.url)));
const JS_EXTENSIONS = new Set(['.ts', '.tsx', '.js', '.mjs', '.cjs']);
const CODE_EXTENSIONS = new Set(['.java', '.ts', '.tsx', '.js', '.mjs', '.cjs', '.css', '.py', '.kt']);

function loadTypeScriptCompiler() {
  const manifestPath = path.join(REPO_ROOT, 'pilot-web', 'frontend', 'package.json');
  if (!existsSync(manifestPath)) {
    throw new Error(`Missing manifest "${manifestPath}": expected pilot-web/frontend/package.json`);
  }
  const localRequire = createRequire(manifestPath);
  return localRequire('typescript');
}

function validateTargetPath(rawFilePath) {
  if (typeof rawFilePath !== 'string' || rawFilePath.trim().length === 0) {
    throw new Error(`Invalid target path "${String(rawFilePath)}": expected non-empty file path string`);
  }
  const absolutePath = path.isAbsolute(rawFilePath) ? rawFilePath : path.resolve(REPO_ROOT, rawFilePath);
  if (!existsSync(absolutePath)) {
    throw new Error(`Target file not found "${rawFilePath}": expected existing file under "${REPO_ROOT}"`);
  }
  return absolutePath;
}

function collectLanguageViolations(fileContext, tsApi) {
  const { displayPath, extension, sourceText, lines } = fileContext;
  const found = [];
  if (extension === '.java') found.push(...checkJavaMethodLengths(displayPath, lines));
  if (JS_EXTENSIONS.has(extension)) found.push(...checkJsFunctionLengths(displayPath, sourceText, lines, tsApi));
  if (extension === '.java' || JS_EXTENSIONS.has(extension)) {
    found.push(...checkPublicDocExamples(displayPath, lines, extension));
  }
  return found;
}

function inspectSingleFile(rawFilePath, tsApi) {
  const absolutePath = validateTargetPath(rawFilePath);
  const extension = path.extname(absolutePath).toLowerCase();
  if (!CODE_EXTENSIONS.has(extension)) return [];
  const sourceText = readFileSync(absolutePath, 'utf8');
  const lines = sourceText.split(/\r?\n/);
  const displayPath = path.relative(REPO_ROOT, absolutePath).replace(/\\/g, '/');
  return [
    ...checkFileHeader(displayPath, lines),
    ...checkFileLineLimit(displayPath, lines),
    ...checkLineWidthLimit(displayPath, lines),
    ...checkSwallowedCatches(displayPath, sourceText),
    ...checkForbiddenIdentifiers(displayPath, lines),
    ...collectLanguageViolations({ displayPath, extension, sourceText, lines }, tsApi)
  ];
}

/**
 * 批量校验指定源码文件是否满足 CODE_STANDARDS.md v1.0 全部机器可检规则。
 *
 * @example
 * const violations = inspectSourceFiles(['scripts/clean-code-check.mjs']);
 * // => []
 */
export function inspectSourceFiles(filePaths) {
  if (!Array.isArray(filePaths) || filePaths.length === 0) {
    throw new Error(`Invalid filePaths "${JSON.stringify(filePaths)}": expected non-empty array of source paths`);
  }
  const tsApi = loadTypeScriptCompiler();
  const allViolations = [];
  for (const filePath of filePaths) {
    allViolations.push(...inspectSingleFile(filePath, tsApi));
  }
  return allViolations;
}

function formatViolationLine(violation) {
  return `${violation.filePath}:${violation.lineNumber} [${violation.ruleId}] ${violation.message}`;
}

function runCliEntry(argv) {
  if (argv.length === 0) {
    console.error('Usage: node scripts/clean-code-check.mjs <file1> [file2 ...]');
    process.exit(2);
  }
  const violations = inspectSourceFiles(argv);
  for (const violation of violations) {
    console.error(formatViolationLine(violation));
  }
  if (violations.length > 0) {
    console.error(`[clean-code-check] Found ${violations.length} violation(s).`);
    process.exit(1);
  }
  console.log(`[clean-code-check] PASS (${argv.length} file(s), 0 violations).`);
}

if (process.argv[1] && path.resolve(process.argv[1]).toLowerCase() === fileURLToPath(import.meta.url).toLowerCase()) {
  runCliEntry(process.argv.slice(2));
}
