import test from 'node:test';
import assert from 'node:assert/strict';
import { access, mkdir, mkdtemp, readFile, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  nativeArtifactNames,
  nativePlatformTriple,
  stageNativeRuntime
} from './build-native.mjs';
import {
  PILOT_JLINK_MODULES,
  TAURI_ICONS_DIR,
  buildJlinkArgs,
  executableName,
  linuxAppRunScript,
  linuxDesktopEntry,
  macInfoPlist,
  macLauncherScript,
  parseArgs,
  stageMobileBridge,
  stageTauriDesktop,
  windowsLauncherCmd,
  windowsNsisScript
} from './package-desktop-release.mjs';
import {
  checkJdkMajor,
  isDirectRun,
  redactPairingCodes,
  resolveJava,
  waitFor
} from './smoke-env.mjs';

test('buildJlinkArgs uses minimal curated module list and compression', () => {
  const args = buildJlinkArgs('/tmp/runtime', ['jdk.charsets', 'java.base']);
  const moduleIndex = args.indexOf('--add-modules');
  assert.ok(moduleIndex >= 0);
  const modules = args[moduleIndex + 1].split(',');
  assert.ok(modules.includes('java.base'));
  assert.ok(modules.includes('java.sql'));
  assert.ok(modules.includes('jdk.crypto.ec'));
  assert.ok(modules.includes('jdk.charsets'));
  assert.equal(modules.filter((m) => m === 'java.base').length, 1);
  assert.ok(!modules.includes('jdk.jlink'));
  assert.ok(args.includes('--strip-debug'));
  assert.ok(args.includes('--no-header-files'));
  assert.ok(args.includes('--no-man-pages'));
  assert.ok(args.includes('--compress=zip-6'));
  assert.ok(PILOT_JLINK_MODULES.length <= 25);
});

test('executableName appends .exe only on win32', () => {
  assert.equal(executableName('java', 'win32'), 'java.exe');
  assert.equal(executableName('jlink', 'darwin'), 'jlink');
  assert.equal(executableName('java', 'linux'), 'java');
});

test('platform launchers bind localhost, enable strict local control, and enable native access cleanly', () => {
  const strictFlag = '--pilot.security.local-control-strict=true';
  const mac = macLauncherScript('arm64');
  assert.ok(mac.includes('runtime/bin/java'));
  assert.ok(mac.includes('--enable-native-access=ALL-UNNAMED'));
  assert.ok(mac.includes('--server.address=127.0.0.1'));
  assert.ok(mac.includes('PILOT_NATIVE_DIR'));
  assert.ok(mac.includes('native/darwin-arm64'));
  assert.equal(mac.split(strictFlag).length - 1, 2);
  assert.ok(macInfoPlist('1.2.3').includes('<string>1.2.3</string>'));
  assert.ok(macInfoPlist('1.2.3').includes('CFBundleIconFile'));
  assert.ok(macInfoPlist('1.2.3').includes('Pilot.icns'));

  const win = windowsLauncherCmd('x64');
  assert.ok(win.includes('\r\n'));
  assert.ok(win.includes('runtime\\bin\\java.exe'));
  assert.ok(win.includes('--server.address=127.0.0.1'));
  assert.ok(win.includes(strictFlag));
  assert.ok(win.includes('PILOT_NATIVE_DIR'));
  assert.ok(win.includes('native\\win32-x64'));
  assert.ok(win.includes('"-XX:SharedArchiveFile=%PILOT_BUNDLE_DIR%app\\pilot-server.jsa"'), '含空格路径下必须为 SharedArchiveFile 参数加引号');
  assert.ok(!win.includes('%PILOT_CDS_OPT%'), '不得通过未加引号变量拼接 -XX:SharedArchiveFile');
  const nsis = windowsNsisScript('x64', '1.2.3');
  assert.ok(nsis.includes('Pilot-Windows-x64-Setup.exe'));
  assert.ok(nsis.includes('Icon "pilot.ico"'));
  assert.ok(nsis.includes('$INSTDIR\\pilot.ico'));

  const linux = linuxAppRunScript('x64');
  assert.ok(linux.includes('usr/lib/pilot/runtime/bin/java'));
  assert.ok(linux.includes('--server.address=127.0.0.1'));
  assert.ok(linux.includes('PILOT_NATIVE_DIR'));
  assert.ok(linux.includes('native/linux-x64'));
  assert.equal(linux.split(strictFlag).length - 1, 2);
  assert.ok(linuxDesktopEntry().includes('Exec=AppRun'));
  assert.ok(linuxDesktopEntry().includes('Icon=pilot'));
  assert.ok(linuxDesktopEntry().includes('StartupWMClass=Pilot'));
});

test('parseArgs parses flags and rejects unknown flags', () => {
  const parsed = parseArgs(['--platform', 'linux', '--arch', 'x64', '--native-dir', '/tmp/native', '--skip-dmg', '--verify']);
  assert.equal(parsed.platform, 'linux');
  assert.equal(parsed.arch, 'x64');
  assert.equal(parsed.nativeDir, '/tmp/native');
  assert.equal(parsed.skipDmg, true);
  assert.equal(parsed.verify, true);
  assert.throws(() => parseArgs(['--bogus']), /未知参数/);
});

test('verify uses the desktop launch property and Tauri icon assets exist', async () => {
  const script = await readFile(new URL('./package-desktop-release.mjs', import.meta.url), 'utf8');
  assert.match(script, /--pilot\.desktop\.launch=false/);
  assert.doesNotMatch(script, /--pilot\.desktop\.open-browser=false/);
  assert.match(script, /bin\/pilot-sandbox\.exe/);
  assert.ok(!windowsLauncherCmd().includes('PILOT_WINDOWS_SANDBOX_RUNNER'), '发行包靠自动发现，不靠环境变量');
  assert.match(script, /pilot-mobile\/bridge\/build\/install\/bridge\/lib/);
  await access(path.join(TAURI_ICONS_DIR, 'icon.icns'));
  await access(path.join(TAURI_ICONS_DIR, 'icon.ico'));
  await access(path.join(TAURI_ICONS_DIR, 'icon.png'));
  const appYaml = await readFile(new URL('../pilot-server/src/main/resources/application.yaml', import.meta.url), 'utf8');
  assert.doesNotMatch(appYaml, /local-control-strict\s*:\s*true/);
});

test('stageMobileBridge copies bridge libraries when present and skips cleanly when absent', async () => {
  const stage = await mkdtemp(path.join(tmpdir(), 'pilot-desktop-pkg-test-'));
  try {
    const fakeRoot = path.join(stage, 'repo');
    const targetDir = path.join(stage, 'out');
    await mkdir(targetDir, { recursive: true });
    const absent = await stageMobileBridge(targetDir, { root: fakeRoot });
    assert.equal(absent.bundled, false);

    const bridgeLib = path.join(fakeRoot, 'pilot-mobile', 'bridge', 'build', 'install', 'bridge', 'lib');
    await mkdir(bridgeLib, { recursive: true });
    await writeFile(path.join(bridgeLib, 'bridge.jar'), 'jar');
    const present = await stageMobileBridge(targetDir, { root: fakeRoot });
    assert.equal(present.bundled, true);
    await access(path.join(targetDir, 'mobile-bridge', 'lib', 'bridge.jar'));
  } finally {
    await rm(stage, { recursive: true, force: true });
  }
});

test('smoke-env helpers handle cross-platform Java, direct-run, waitFor, and pairing redaction', async () => {
  assert.equal(resolveJava('/opt/jdk', 'linux'), '/opt/jdk/bin/java');
  assert.match(resolveJava('C:\\jdk', 'win32'), /java\.exe$/);
  assert.equal(resolveJava('', 'linux'), 'java');
  assert.equal(checkJdkMajor('openjdk version "25.0.1" 2025-10-21', 25, 'test'), 25);
  assert.throws(() => checkJdkMajor('openjdk version "17.0.9"', 21, 'test'), /JDK 21\+/);
  assert.throws(() => checkJdkMajor('not java output', 25, 'test'), /无法识别/);
  assert.equal(isDirectRun(import.meta.url, ''), false);
  assert.equal(redactPairingCodes('open pilot://pair/abcDEF_123-456 now'), 'open [配对码已隐藏] now');
  let ticks = 0;
  const val = await waitFor(() => (++ticks >= 2 ? 'ok' : null), { timeoutMs: 500, intervalMs: 5 });
  assert.equal(val, 'ok');
});

test('stageNativeRuntime bundles matching target binaries and blocks cross-arch host leakage', async () => {
  assert.equal(nativePlatformTriple('darwin', 'aarch64'), 'darwin-arm64');
  assert.equal(nativePlatformTriple('linux', 'amd64'), 'linux-x64');
  assert.equal(nativePlatformTriple('win32', 'x64'), 'win32-x64');
  assert.deepEqual(nativeArtifactNames('darwin'), { lib: 'libpilot_core_native.dylib', exec: 'pilot-exec' });
  assert.deepEqual(nativeArtifactNames('linux'), { lib: 'libpilot_core_native.so', exec: 'pilot-exec' });
  assert.deepEqual(nativeArtifactNames('win32'), { lib: 'pilot_core_native.dll', exec: 'pilot-exec.exe' });

  const stage = await mkdtemp(path.join(tmpdir(), 'pilot-native-stage-test-'));
  try {
    const fakeRoot = path.join(stage, 'repo');
    const hostRelease = path.join(fakeRoot, 'pilot-native', 'target', 'release');
    await mkdir(hostRelease, { recursive: true });
    await writeFile(path.join(hostRelease, 'libpilot_core_native.dylib'), 'mac-dylib');
    await writeFile(path.join(hostRelease, 'pilot-exec'), '#!/bin/sh\nexit 0\n');

    // 1. 同平台同架构：自动从 pilot-native/target/release 打包进 Resources/native/darwin-arm64/
    const macAppDir = path.join(stage, 'Pilot.app', 'Contents', 'Resources', 'app');
    await mkdir(macAppDir, { recursive: true });
    const macRes = await stageNativeRuntime(macAppDir, {
      platform: 'darwin',
      arch: 'arm64',
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(macRes.bundled, true);
    assert.equal(macRes.triple, 'darwin-arm64');
    assert.deepEqual(macRes.files, ['libpilot_core_native.dylib', 'pilot-exec']);
    assert.deepEqual(macRes.missing, []);
    await access(path.join(stage, 'Pilot.app', 'Contents', 'Resources', 'native', 'darwin-arm64', 'libpilot_core_native.dylib'));
    await access(path.join(stage, 'Pilot.app', 'Contents', 'Resources', 'native', 'darwin-arm64', 'pilot-exec'));

    // 2. 跨平台/跨架构防泄漏：宿主机是 darwin-arm64，打包 darwin-x64 时不得误用 target/release
    const x64AppDir = path.join(stage, 'x64-app', 'app');
    await mkdir(x64AppDir, { recursive: true });
    const crossRes = await stageNativeRuntime(x64AppDir, {
      platform: 'darwin',
      arch: 'x64',
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(crossRes.bundled, false);
    assert.deepEqual(crossRes.files, []);
    await assert.rejects(access(path.join(stage, 'x64-app', 'native')));

    // 3. Windows 显式 --native-dir 打包进 bundle/native/win32-x64/
    const winExplicit = path.join(stage, 'prebuilt-win', 'win32-x64');
    await mkdir(winExplicit, { recursive: true });
    await writeFile(path.join(winExplicit, 'pilot_core_native.dll'), 'win-dll');
    await writeFile(path.join(winExplicit, 'pilot-exec.exe'), 'win-exe');
    const winAppDir = path.join(stage, 'win-bundle', 'app');
    await mkdir(winAppDir, { recursive: true });
    const winRes = await stageNativeRuntime(winAppDir, {
      platform: 'win32',
      arch: 'x64',
      nativeDir: path.join(stage, 'prebuilt-win'),
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(winRes.bundled, true);
    assert.deepEqual(winRes.files, ['pilot_core_native.dll', 'pilot-exec.exe']);
    await access(path.join(stage, 'win-bundle', 'native', 'win32-x64', 'pilot_core_native.dll'));
    await access(path.join(stage, 'win-bundle', 'native', 'win32-x64', 'pilot-exec.exe'));

    // 4. Linux .pilot/native/linux-x64/ 预置目录打包进 usr/lib/pilot/native/linux-x64/
    const linuxStaged = path.join(fakeRoot, '.pilot', 'native', 'linux-x64');
    await mkdir(linuxStaged, { recursive: true });
    await writeFile(path.join(linuxStaged, 'libpilot_core_native.so'), 'linux-so');
    await writeFile(path.join(linuxStaged, 'pilot-exec'), 'linux-exec');
    const linuxAppDir = path.join(stage, 'Pilot.AppDir', 'usr', 'lib', 'pilot', 'app');
    await mkdir(linuxAppDir, { recursive: true });
    const linuxRes = await stageNativeRuntime(linuxAppDir, {
      platform: 'linux',
      arch: 'x64',
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(linuxRes.bundled, true);
    assert.deepEqual(linuxRes.files, ['libpilot_core_native.so', 'pilot-exec']);
    await access(path.join(stage, 'Pilot.AppDir', 'usr', 'lib', 'pilot', 'native', 'linux-x64', 'libpilot_core_native.so'));
  } finally {
    await rm(stage, { recursive: true, force: true });
  }
});

test('stageTauriDesktop optionally bundles matching Tauri binary, skips gracefully when absent, and blocks cross-arch leakage', async () => {
  const stage = await mkdtemp(path.join(tmpdir(), 'pilot-tauri-stage-test-'));
  try {
    const fakeRoot = path.join(stage, 'repo');
    const emptyApp = path.join(stage, 'empty-app');
    await mkdir(emptyApp, { recursive: true });
    const skipped = await stageTauriDesktop(emptyApp, {
      platform: 'darwin',
      arch: 'arm64',
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(skipped.bundled, false);

    const releaseDir = path.join(fakeRoot, 'pilot-desktop-tauri', 'src-tauri', 'target', 'release');
    await mkdir(releaseDir, { recursive: true });
    await writeFile(path.join(releaseDir, 'pilot-desktop-tauri'), '#!/bin/sh\nexit 0\n');

    // 同平台同架构：自动打包到 appDir/pilot-desktop-tauri/pilot-desktop-tauri
    const macApp = path.join(stage, 'mac-app');
    await mkdir(macApp, { recursive: true });
    const bundled = await stageTauriDesktop(macApp, {
      platform: 'darwin',
      arch: 'arm64',
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(bundled.bundled, true);
    assert.equal(bundled.file, 'pilot-desktop-tauri');
    await access(path.join(macApp, 'pilot-desktop-tauri', 'pilot-desktop-tauri'));

    // 跨架构防泄漏
    const crossApp = path.join(stage, 'cross-app');
    await mkdir(crossApp, { recursive: true });
    const cross = await stageTauriDesktop(crossApp, {
      platform: 'darwin',
      arch: 'x64',
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(cross.bundled, false);

    // 显式 --tauri-bin 支持 Windows 产物打包
    const winBin = path.join(stage, 'prebuilt', 'pilot-desktop-tauri.exe');
    await mkdir(path.dirname(winBin), { recursive: true });
    await writeFile(winBin, 'MZ-tauri');
    const winApp = path.join(stage, 'win-app');
    await mkdir(winApp, { recursive: true });
    const winBundled = await stageTauriDesktop(winApp, {
      platform: 'win32',
      arch: 'x64',
      tauriBin: winBin,
      root: fakeRoot,
      hostPlatform: 'darwin',
      hostArch: 'arm64'
    });
    assert.equal(winBundled.bundled, true);
    assert.equal(winBundled.file, 'pilot-desktop-tauri.exe');
    await access(path.join(winApp, 'pilot-desktop-tauri', 'pilot-desktop-tauri.exe'));
  } finally {
    await rm(stage, { recursive: true, force: true });
  }
});
