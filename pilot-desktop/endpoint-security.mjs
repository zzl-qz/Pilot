// 已遵守 Clean Code 规范版本：v1.0
import { execFile } from 'node:child_process';
import { userInfo } from 'node:os';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

function logDefaultDiagnostic(kind, detail) {
  process.stderr.write(`[pilot-desktop][${kind}] ${detail}\n`);
}

/**
 * 判断是否允许开启 Electron CDP 远程调试口：默认关闭以防止本机未鉴权进程读取工作台 Cookie，
 * 仅在显式设置 PILOT_DESKTOP_ENABLE_CDP=1 或指定端口且未显式禁用时开启。
 *
 * @example
 * const canDebug = canEnableRemoteDebugging({ PILOT_DESKTOP_ENABLE_CDP: '1' });
 * // => true
 */
export function canEnableRemoteDebugging(environment = process.env) {
  if (!environment || typeof environment !== 'object') {
    throw new TypeError(`Invalid environment "${String(environment)}": expected plain key-value object`);
  }
  if (environment.PILOT_DESKTOP_DISABLE_CDP === '1') return false;
  return environment.PILOT_DESKTOP_ENABLE_CDP === '1' || Boolean(environment.PILOT_DESKTOP_CDP_PORT);
}

function resolveWindowsPrincipal(explicitPrincipal, environment) {
  if (typeof explicitPrincipal === 'string' && explicitPrincipal.trim().length > 0) {
    return explicitPrincipal.trim();
  }
  const userName = userInfo().username;
  if (!userName) {
    throw new Error('Empty Windows username: expected non-empty OS account name for ACL hardening');
  }
  const domain = environment?.USERDOMAIN;
  return domain ? `${domain}\\${userName}` : userName;
}

/**
 * 在 Windows 上为桌面端点密钥文件施加仅当前用户完全控制 ACL（POSIX 已由 0o600 保护）。
 * 必须授予 F（含 Delete / WriteDAC）而非 (R,W)，否则后续原子 rename 替换与退出删除会触发 EPERM。
 *
 * @example
 * await restrictEndpointPermissions('C:/Users/demo/desktop-browser.json', { platform: 'win32' });
 */
export async function restrictEndpointPermissions(filePath, options = {}) {
  if (typeof filePath !== 'string' || filePath.trim().length === 0) {
    throw new TypeError(`Invalid filePath "${String(filePath)}": expected non-empty endpoint file path`);
  }
  const { platform = process.platform, runCommand = execFileAsync, onDiagnostic = logDefaultDiagnostic } = options;
  if (platform !== 'win32') return false;
  try {
    const account = resolveWindowsPrincipal(options.principal, options.environment ?? process.env);
    await runCommand('icacls.exe', [filePath, '/inheritance:r', '/grant:r', `${account}:F`], { windowsHide: true });
    return true;
  } catch (aclError) {
    onDiagnostic('endpoint-acl-failed', aclError instanceof Error ? aclError.message : String(aclError));
    return false;
  }
}

/**
 * 原子写入端点文件并收紧仅当前用户可访问的 ACL；
 * 若 Windows 残留旧版 (R,W) 无删改权限文件导致 rename 报 EPERM/EACCES，先修复目标 ACL 再重试一次。
 *
 * @example
 * await writeSecuredEndpointFile(endpointFile, payload, { writeAtomic: writeFileAtomic });
 */
export async function writeSecuredEndpointFile(filePath, payload, options = {}) {
  const { writeAtomic, platform = process.platform, ...aclOptions } = options;
  if (typeof writeAtomic !== 'function') {
    throw new TypeError(`Invalid writeAtomic "${typeof writeAtomic}": expected async atomic write function`);
  }
  const writeOptions = { mode: 0o600, dirMode: 0o700 };
  try {
    await writeAtomic(filePath, payload, writeOptions);
  } catch (writeError) {
    const isAclBlocked = platform === 'win32' && (writeError?.code === 'EPERM' || writeError?.code === 'EACCES');
    if (!isAclBlocked || !(await restrictEndpointPermissions(filePath, { platform, ...aclOptions }))) throw writeError;
    await writeAtomic(filePath, payload, writeOptions);
  }
  await restrictEndpointPermissions(filePath, { platform, ...aclOptions });
}
