#!/usr/bin/env node
/**
 * 启动延迟实测探针（P7）：对 Spring Boot 产物进行冷启动与 Spring Boot 解包 + AppCDS 启动对比实测，
 * 记录每次到 /api/health 返回 200 的真实端到端耗时与中位数，写入 evaluation/refactor-p7/startup-metrics.json。
 */
import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { locateJavaBinary } from './pilot-launch.mjs';
import { waitFor } from './smoke-env.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const JAR = path.join(ROOT, 'pilot-server/target/pilot-server-0.0.1-SNAPSHOT.jar');
const OUT = path.join(ROOT, 'evaluation/refactor-p7/startup-metrics.json');

function median(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length % 2 === 1 ? sorted[mid] : Math.round((sorted[mid - 1] + sorted[mid]) / 2);
}

const ISOLATED_BOOT_FLAGS = [
  '--server.address=127.0.0.1',
  '--server.port=0',
  '--pilot.desktop.launch=false',
  '--pilot.runtime.provision=false',
  '--pilot.browser.enabled=false',
  '--pilot.web-search.local-enabled=false',
];

async function measureBoot(javaBin, jvmArgs, jarPath, dataDir) {
  const start = performance.now();
  const child = spawn(javaBin, [
    '--enable-native-access=ALL-UNNAMED',
    ...jvmArgs,
    '-jar', jarPath,
    ...ISOLATED_BOOT_FLAGS,
  ], {
    env: { ...process.env, PILOT_DATA_DIR: dataDir },
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  });

  let logs = '';
  try {
    const port = await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`启动超时：\n${logs.slice(-800)}`)), 45_000);
      const onChunk = chunk => {
        logs += chunk.toString('utf8');
        const m = logs.match(/Tomcat started on port (\d+)/);
        if (m) {
          clearTimeout(timer);
          resolve(Number(m[1]));
        }
      };
      child.stdout.on('data', onChunk);
      child.stderr.on('data', onChunk);
      child.once('exit', code => {
        clearTimeout(timer);
        reject(new Error(`提前退出 (${code})：\n${logs.slice(-800)}`));
      });
    });

    await waitFor(async () => {
      try {
        const res = await fetch(`http://127.0.0.1:${port}/api/health`);
        return res.ok ? true : null;
      } catch {
        return null;
      }
    }, { timeoutMs: 10_000, intervalMs: 25, message: '/api/health 未就绪' });

    return Math.round(performance.now() - start);
  } finally {
    if (child.exitCode === null && child.signalCode === null) {
      child.kill('SIGTERM');
      await new Promise(resolve => {
        const force = setTimeout(() => { try { child.kill('SIGKILL'); } catch {} resolve(); }, 3000);
        child.once('exit', () => { clearTimeout(force); resolve(); });
      });
    }
  }
}

async function main() {
  if (!fs.existsSync(JAR)) {
    throw new Error(`找不到 ${JAR}，请先运行 mvn -pl pilot-server package -DskipTests`);
  }
  const javaBin = locateJavaBinary();
  const runs = Number(process.argv[2] || 3);
  const workDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-startup-bench-'));
  try {
    // 1. 原始 fat JAR 冷启动基线
    const fatJarMs = [];
    for (let i = 0; i < runs; i++) {
      const dataDir = path.join(workDir, `fat-${i}`);
      fs.mkdirSync(dataDir, { recursive: true });
      const ms = await measureBoot(javaBin, [], JAR, dataDir);
      console.error(`[bench] fatJar #${i + 1}: ${ms} ms`);
      fatJarMs.push(ms);
    }

    // 2. Spring Boot tools extract + AppCDS 归档训练与启动
    const extractedDir = path.join(workDir, 'extracted');
    execFileSync(javaBin, ['-Djarmode=tools', '-jar', JAR, 'extract', '--destination', extractedDir], {
      stdio: 'pipe',
      windowsHide: true,
    });
    const extractedJar = path.join(extractedDir, path.basename(JAR));
    const cdsFile = path.join(extractedDir, 'pilot-server.jsa');
    const trainDataDir = path.join(workDir, 'cds-train');
    fs.mkdirSync(trainDataDir, { recursive: true });
    const cdsTrainStart = performance.now();
    execFileSync(javaBin, [
      '--enable-native-access=ALL-UNNAMED',
      `-XX:ArchiveClassesAtExit=${cdsFile}`,
      '-Dspring.context.exit=onRefresh',
      '-jar', extractedJar,
      ...ISOLATED_BOOT_FLAGS,
    ], {
      env: { ...process.env, PILOT_DATA_DIR: trainDataDir },
      stdio: 'pipe',
      windowsHide: true,
      timeout: 60_000,
    });
    const cdsTrainMs = Math.round(performance.now() - cdsTrainStart);
    const cdsSizeBytes = fs.existsSync(cdsFile) ? fs.statSync(cdsFile).size : 0;
    console.error(`[bench] AppCDS archive built in ${cdsTrainMs} ms (${Math.round(cdsSizeBytes / 1024 / 1024)} MiB)`);

    const appCdsMs = [];
    for (let i = 0; i < runs; i++) {
      const dataDir = path.join(workDir, `cds-${i}`);
      fs.mkdirSync(dataDir, { recursive: true });
      const ms = await measureBoot(javaBin, [`-XX:SharedArchiveFile=${cdsFile}`], extractedJar, dataDir);
      console.error(`[bench] appCds #${i + 1}: ${ms} ms`);
      appCdsMs.push(ms);
    }

    const fatMedian = median(fatJarMs);
    const cdsMedian = median(appCdsMs);
    const deltaPct = fatMedian > 0 ? Number((((cdsMedian - fatMedian) / fatMedian) * 100).toFixed(1)) : 0;
    const report = {
      collectedAt: new Date().toISOString(),
      platform: `${process.platform}-${process.arch}`,
      javaBin,
      runsPerMode: runs,
      fatJar: { runsMs: fatJarMs, medianMs: fatMedian },
      extractedAppCds: {
        trainMs: cdsTrainMs,
        archiveBytes: cdsSizeBytes,
        runsMs: appCdsMs,
        medianMs: cdsMedian,
      },
      deltaMs: cdsMedian - fatMedian,
      deltaPct,
    };

    fs.mkdirSync(path.dirname(OUT), { recursive: true });
    fs.writeFileSync(OUT, JSON.stringify(report, null, 2) + '\n', 'utf8');
    console.log(JSON.stringify(report, null, 2));
  } finally {
    fs.rmSync(workDir, { recursive: true, force: true });
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
