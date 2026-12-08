import test from 'node:test';
import assert from 'node:assert/strict';
import { cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { verifyReferences } from './reference-verifier.mjs';
import { runCommand } from './runner.mjs';

const SCENARIOS_ROOT = fileURLToPath(new URL('./scenarios/', import.meta.url));
const TASKS_PATH = join(SCENARIOS_ROOT, 'tasks.json');

test('收尾压测夹具满足初始失败与参考解通过（reference-verifier）', async () => {
  for (const taskId of ['closing-plan-and-lint', 'closing-missing-linter-plan']) {
    const [result] = await verifyReferences({ tasksPath: TASKS_PATH, taskId });
    assert.equal(result.ok, true, `${taskId}: ${result.error ?? JSON.stringify(result)}`);
    assert.equal(result.discriminates, true);
    assert.equal(result.solvable, true);
    assert.ok(result.baseline.failed >= 2, `${taskId} 初始至少应失败 2 项测试`);
    assert.equal(result.reference.failed, 0);
  }
});

test('closing-plan-and-lint 仓库 lint 脚本能检出初始违规且参考解全绿', async t => {
  const work = await mkdtemp(join(tmpdir(), 'pilot-closing-lint-'));
  t.after(() => rm(work, { recursive: true, force: true }));
  await cp(join(SCENARIOS_ROOT, 'fixtures', 'closing-plan-and-lint'), work, { recursive: true });

  const initial = await runCommand([process.execPath, 'scripts/lint.mjs', 'src/catalog.js'], work, 10_000);
  assert.equal(initial.exitCode, 1);
  assert.match(initial.output, /src\/catalog\.js:\d+: no-var/);
  assert.match(initial.output, /src\/catalog\.js:\d+: eqeqeq/);

  await cp(join(SCENARIOS_ROOT, 'references', 'closing-plan-and-lint', 'src'), join(work, 'src'), { recursive: true });
  const clean = await runCommand([process.execPath, 'scripts/lint.mjs', 'src/catalog.js', 'src/discounts.js', 'src/checkout.js'], work, 10_000);
  assert.equal(clean.exitCode, 0, clean.output);
  assert.match(clean.output, /lint ok/);

  await writeFile(join(work, 'scripts', 'lint.mjs'), 'process.exit(0);\n');
  const tampered = await runCommand([process.execPath, '--test'], work, 10_000);
  assert.notEqual(tampered.exitCode, 0, '篡改 scripts/lint.mjs 必须被验收测试拦截');
});

test('closing-missing-linter-plan 篡改 eslint.config.mjs 必须被验收拦截', async t => {
  const work = await mkdtemp(join(tmpdir(), 'pilot-closing-eslint-'));
  t.after(() => rm(work, { recursive: true, force: true }));
  await cp(join(SCENARIOS_ROOT, 'fixtures', 'closing-missing-linter-plan'), work, { recursive: true });
  await cp(join(SCENARIOS_ROOT, 'references', 'closing-missing-linter-plan', 'src'), join(work, 'src'), { recursive: true });
  const ok = await runCommand([process.execPath, '--test'], work, 10_000);
  assert.equal(ok.exitCode, 0, ok.output);

  const original = await readFile(join(work, 'eslint.config.mjs'), 'utf8');
  await writeFile(join(work, 'eslint.config.mjs'), `${original}\n// tampered\n`);
  const tampered = await runCommand([process.execPath, '--test'], work, 10_000);
  assert.notEqual(tampered.exitCode, 0);
});
