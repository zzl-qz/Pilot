import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
const genSchema = fileURLToPath(new URL('../../../scripts/gen-schema.mjs', import.meta.url));
const genResult = spawnSync(process.execPath, [genSchema, '--if-missing'], { cwd: root, stdio: 'inherit' });
if (genResult.error) throw genResult.error;
if (genResult.status !== 0) process.exit(genResult.status ?? 1);
const compiler = fileURLToPath(new URL('../node_modules/typescript/bin/tsc', import.meta.url));
const result = spawnSync(process.execPath, [compiler, '--noEmit', '--project', root], { cwd: root, stdio: 'inherit' });
if (result.error) throw result.error;
if (result.status !== 0) process.exit(result.status ?? 1);
