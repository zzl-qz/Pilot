import { lookup } from 'node:dns/promises';
import { isIP } from 'node:net';
import { tmpdir } from 'node:os';
import { extname, join } from 'node:path';
import {
  isBareIpAddress, isLinkLocalOrMetadataHost, isPrivateLanIpv4, matchesHostPattern,
  normalizeHost, parseStrictIpv4, privateLanOrigin, privateLanUrlAllowed
} from './lan-policy.mjs';

export {
  isBareIpAddress, isLinkLocalOrMetadataHost, isPrivateLanIpv4, matchesHostPattern,
  normalizeHost, parseStrictIpv4, privateLanOrigin, privateLanUrlAllowed
};

export function publicAddress(address) {
  const ip = address.toLowerCase();
  if (isIP(ip) === 6) {
    const canonical = new URL(`http://[${ip}]`).hostname.slice(1, -1);
    // 仅接受全局单播空间；展开形式的回环、映射地址和转换前缀也拒绝。
    return /^[23]/.test(canonical) && !/^(2001:(db8|0):|2002:)/.test(canonical);
  }
  if (isIP(ip) !== 4) return false;
  const [a, b] = ip.split('.').map(Number);
  return a !== 0 && a !== 10 && a !== 127 && a < 224 && !(a === 169 && b === 254)
    && !(a === 172 && b >= 16 && b <= 31) && !(a === 192 && b === 168)
    && !(a === 100 && b >= 64 && b <= 127) && !(a === 198 && (b === 18 || b === 19));
}

/** 主机清单：逗号或空白分隔，`*.example.com` 覆盖自身与所有子域，`*` 表示任意主机。 */
export function parseHosts(value) {
  if (Array.isArray(value)) return value.flatMap(item => parseHosts(item));
  if (value == null) return [];
  return String(value).split(/[\s,]+/).map(item => item.trim().toLowerCase().replace(/\.$/, '')).filter(Boolean);
}

function hostMatches(pattern, host) {
  return matchesHostPattern(pattern, host, { allowWildcardAll: true });
}

/**
 * 主机三态判定：`deny` 明确拒绝、`blocked` 不在放行清单、`allow` 通过。
 *
 * <p>放行清单为空表示不额外收紧，沿用原来「公开 HTTPS 即可」的规则；
 * 一旦写了清单，清单外一律拦下。deny 始终优先，所以写错 allow 不会放过被拒的主机。
 */
export function hostDecision(host, { allow = [], deny = [] } = {}) {
  const name = String(host || '').toLowerCase().replace(/\.$/, '');
  if (!name) return 'deny';
  if (deny.some(pattern => hostMatches(pattern, name))) return 'deny';
  if (!allow.length) return 'allow';
  return allow.some(pattern => hostMatches(pattern, name)) ? 'allow' : 'blocked';
}

/** 从 sidecar 环境变量读主机清单，由 Java 侧的配置项写入。 */
export function hostRulesFromEnv(env = process.env) {
  return { allow: parseHosts(env.PILOT_BROWSER_ALLOW_HOSTS), deny: parseHosts(env.PILOT_BROWSER_DENY_HOSTS) };
}

const DNS_CACHE_TTL_MS = 5 * 60 * 1000;
const DNS_CACHE_MAX_ENTRIES = 500;
const dnsCache = new Map();
const dnsInflight = new Map();

async function cachedLookup(host) {
  const now = Date.now();
  const hit = dnsCache.get(host);
  if (hit && hit.expiresAt > now) {
    return hit.addresses;
  }
  const inflight = dnsInflight.get(host);
  if (inflight) {
    return inflight;
  }
  const pending = lookup(host, { all: true, verbatim: true }).then((addresses) => {
    if (dnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
      const oldest = dnsCache.keys().next().value;
      if (oldest !== undefined) dnsCache.delete(oldest);
    }
    dnsCache.set(host, { addresses, expiresAt: Date.now() + DNS_CACHE_TTL_MS });
    return addresses;
  }).finally(() => {
    dnsInflight.delete(host);
  });
  dnsInflight.set(host, pending);
  return pending;
}

const INTRANET_HOST_SUFFIXES = ['.localhost', '.local', '.internal', '.lan', '.home', '.arpa', '.localdomain'];

/** Clash / Mihomo / Surge / Sing-Box 等透明代理 TUN Fake-IP 网段（RFC 2544 198.18.0.0/15）。 */
export function isFakeIpAddress(address) {
  if (isIP(address) !== 4) return false;
  const [a, b] = address.split('.').map(Number);
  return a === 198 && (b === 18 || b === 19);
}

function isPublicHostname(host) {
  if (!host || !host.includes('.') || isIP(host) || host.includes(':')) return false;
  return !INTRANET_HOST_SUFFIXES.some((suffix) => host === suffix.slice(1) || host.endsWith(suffix));
}

export async function publicHttps(value, resolve = lookup, hosts = null) {
  try {
    const url = new URL(value);
    if (url.protocol !== 'https:' || url.username || url.password || (url.port && url.port !== '443')) return false;
    const host = url.hostname.toLowerCase().replace(/\.$/, '');
    if (!isPublicHostname(host)) return false;
    if (hosts && hostDecision(host, hosts) !== 'allow') return false;
    const addresses = resolve === lookup
      ? await cachedLookup(host)
      : await resolve(host, { all: true, verbatim: true });
    if (addresses.length === 0) return false;
    const allowFakeIp = String(process.env.PILOT_BROWSER_ALLOW_FAKE_IP || 'true').toLowerCase() !== 'false';
    return addresses.every(item => publicAddress(item.address) || (allowFakeIp && isFakeIpAddress(item.address)));
  } catch { return false; }
}

const MULTI_LABEL_SUFFIXES = new Set([
  'co.uk', 'org.uk', 'ac.uk', 'gov.uk', 'com.cn', 'net.cn', 'org.cn', 'gov.cn',
  'com.au', 'net.au', 'org.au', 'co.jp', 'ne.jp', 'or.jp', 'com.hk', 'com.tw', 'co.kr', 'com.sg'
]);

/** 提取近似可注册站点域（如 api.example.com -> example.com），用于受控跨子域 API/OAuth 判定。 */
export function registrableSite(hostname) {
  const host = String(hostname || '').toLowerCase().replace(/\.$/, '');
  if (!host || isIP(host)) return host;
  const labels = host.split('.').filter(Boolean);
  if (labels.length <= 2) return host;
  const lastTwo = labels.slice(-2).join('.');
  if (MULTI_LABEL_SUFFIXES.has(lastTwo) && labels.length >= 3) {
    return labels.slice(-3).join('.');
  }
  return lastTwo;
}

export function sameSiteHost(hostA, hostB) {
  const a = registrableSite(hostA);
  const b = registrableSite(hostB);
  return Boolean(a) && a === b;
}

/** 允许的外部目标：公开 HTTPS 域名，或显式白名单/显式审批下的 RFC1918 私有局域网 HTTP/HTTPS。 */
export async function allowedExternalUrl(value, resolve = lookup, hosts = null, lanOpts = {}) {
  if (await publicHttps(value, resolve, hosts)) return true;
  return privateLanUrlAllowed(value, hosts, lanOpts);
}

export async function externalRequestAllowed({
  url, method, navigation, origin, allowedOrigins = null, actionApproved, hosts,
  allowCrossSubdomain = true, allowedRedirectHosts = [],
  allowSameSiteApi = true, approvedPrivateLanHosts = null
}, resolve = lookup) {
  const candidates = [];
  if (origin) candidates.push(origin);
  if (allowedOrigins) {
    for (const item of allowedOrigins) {
      if (item && item !== origin) candidates.push(item);
    }
  }
  const lanApproved = new Set();
  if (approvedPrivateLanHosts) {
    for (const host of approvedPrivateLanHosts) {
      if (host) lanApproved.add(normalizeHost(host));
    }
  }
  for (const candidate of candidates) {
    try {
      const originHost = normalizeHost(new URL(candidate).hostname);
      if (isPrivateLanIpv4(originHost)) lanApproved.add(originHost);
    } catch {
      continue;
    }
  }
  if (!await allowedExternalUrl(url, resolve, hosts, { approvedHosts: lanApproved })) return false;
  const target = new URL(url);
  let exactOrigin = false;
  let sameSite = false;
  for (const candidate of candidates) {
    try {
      const originUrl = new URL(candidate);
      if (target.origin === originUrl.origin) exactOrigin = true;
      if (allowCrossSubdomain && sameSiteHost(target.hostname, originUrl.hostname)) sameSite = true;
      if (exactOrigin) break;
    } catch {
      continue;
    }
  }
  const explicitRedirect = Array.isArray(allowedRedirectHosts) && allowedRedirectHosts.length > 0
    && hostDecision(target.hostname, { allow: allowedRedirectHosts, deny: hosts?.deny || [] }) === 'allow';
  const trustedTarget = exactOrigin || sameSite || explicitRedirect;
  // 禁止公网页面跨网段探测私有局域网地址（即便是 GET 子资源也不允许）。
  if (isPrivateLanIpv4(target.hostname) && !trustedTarget) return false;
  if (navigation && !trustedTarget) return false;
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method.toUpperCase())) {
    if (!trustedTarget) return false;
    return Boolean(actionApproved) || (!navigation && Boolean(allowSameSiteApi));
  }
  return true;
}

/** 根据平台与运行环境能力决定 Chromium 启动参数；仅在确实受限于 root/容器/无 userns 或显式配置时才加 --no-sandbox。 */
export function buildChromiumLaunchArgs({
  env = process.env,
  platform = process.platform,
  isRoot = typeof process.getuid === 'function' ? process.getuid() === 0 : false,
  inContainer = false,
  usernsDisabled = false,
  forceNoSandbox = false
} = {}) {
  const extra = String(env.PILOT_BROWSER_ARGS || '').split(/\s+/).filter(Boolean);
  const args = ['--disable-dev-shm-usage', '--no-first-run', '--no-default-browser-check'];
  if (!extra.includes('--disable-blink-features=AutomationControlled')) {
    args.push('--disable-blink-features=AutomationControlled');
  }
  const explicit = String(env.PILOT_BROWSER_NO_SANDBOX || 'auto').trim().toLowerCase();
  const needNoSandbox = forceNoSandbox
    || explicit === 'true'
    || explicit === '1'
    || (explicit !== 'false' && explicit !== '0' && platform === 'linux' && (isRoot || inContainer || usernsDisabled));
  if (needNoSandbox && !extra.includes('--no-sandbox')) {
    args.push('--no-sandbox');
  }
  return [...args, ...extra];
}

/**
 * 判断是否启用持久浏览器档案目录：仅主本地会话生效，排除外部 CDP、桌面壳、外网隔离上下文及子代理会话。
 */
export function resolvePersistentProfileDir(sessionId, {
  env = process.env,
  external = false,
  desktop = false,
  externalSession = false
} = {}) {
  if (external || desktop || externalSession) return null;
  if (String(env.PILOT_BROWSER_PERSISTENT_PROFILE || '').trim().toLowerCase() !== 'true') return null;
  const dir = String(env.PILOT_BROWSER_PROFILE_DIR || '').trim();
  if (!dir) return null;
  if (String(sessionId || '').includes('::browser::')) return null;
  return dir;
}

/** 解析 sidecar 持久化数据目录：优先 PILOT_BROWSER_HOME，回退 PILOT_DATA_DIR/browser，绝不污染只读 process.cwd()。 */
export function resolveBrowserDataDir(subDir = '', env = process.env) {
  const browserHome = String(env?.PILOT_BROWSER_HOME || '').trim();
  const dataDir = String(env?.PILOT_DATA_DIR || '').trim();
  let base;
  if (browserHome) {
    base = browserHome;
  } else if (dataDir) {
    base = join(dataDir, 'browser');
  } else {
    base = join(tmpdir(), 'pilot-browser');
  }
  return subDir ? join(base, subDir) : base;
}

/** 判断主机名是否为本机回环地址（localhost / *.localhost / 127.0.0.0/8 / ::1）。 */
export function isLoopbackHost(hostname) {
  const host = String(hostname || '').toLowerCase().replace(/^\[|\]$/g, '');
  return host === 'localhost' || host.endsWith('.localhost') || host === '::1'
    || host === '127.0.0.1' || /^127\.\d+\.\d+\.\d+$/.test(host);
}

/** 返回规范化的本机回环 origin（含端口），非回环地址返回 null。 */
export function loopbackOrigin(value) {
  if (value == null) return null;
  const text = String(value).trim();
  if (!text) return null;
  try {
    const url = new URL(text);
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
    return isLoopbackHost(url.hostname) ? url.origin : null;
  } catch {
    return null;
  }
}

/**
 * 外部 CDP 端点只接受本机回环地址：连到网络对端等于把真实浏览器的控制权交出去。
 *
 * <p>返回规范化后的 origin，写错协议或主机一律 null。
 */
export function cdpEndpoint(value) {
  return loopbackOrigin(value);
}

/**
 * 外部 CDP 会话碰的是用户真实浏览器和登录态：
 * 1. deny 清单始终最优先拦截；
 * 2. 本机回环地址直接放行（方便本地开发调试，不被空放行清单误伤）；
 * 3. 非本机外网地址必须命中显式 allow 清单，空清单表示不碰用户真实外网站点。
 */
export function externalAgentHostAllowed(value, hosts) {
  let parsed;
  try {
    parsed = new URL(String(value));
  } catch { return false; }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return false;
  if (parsed.username || parsed.password) return false;
  const rawHost = parsed.hostname.toLowerCase();
  const bareHost = normalizeHost(rawHost);
  if (!bareHost || isLinkLocalOrMetadataHost(bareHost)) return false;
  const deny = Array.isArray(hosts?.deny) ? hosts.deny : [];
  if (deny.length > 0 && (hostDecision(rawHost, { allow: [], deny }) === 'deny'
    || (bareHost !== rawHost && hostDecision(bareHost, { allow: [], deny }) === 'deny'))) {
    return false;
  }
  if (isLoopbackHost(parsed.hostname)) return true;
  if (isPrivateLanIpv4(bareHost)) {
    return privateLanUrlAllowed(value, hosts);
  }
  if (isBareIpAddress(bareHost)) return false;
  const allow = Array.isArray(hosts?.allow) ? hosts.allow : [];
  return allow.length > 0 && hostDecision(rawHost, hosts) === 'allow';
}

const SENSITIVE_QUERY_NAMES = 'access[_-]?token|refresh[_-]?token|id[_-]?token|oauth[_-]?token|token|secret|password|passwd|authorization|auth|credential|session|sessionid|sid|cookie|api[_-]?key|client[_-]?secret|code|otp|state|jwt|sig|signature|key';
const SENSITIVE_QUERY_KEY = new RegExp(`^(?:${SENSITIVE_QUERY_NAMES})$`, 'i');
const SENSITIVE_QUERY_PARAM = new RegExp(`([?&#](?:${SENSITIVE_QUERY_NAMES})=)(?!\\[已遮挡\\])[^&#\\s"'<>)}\\]\\\\,]*`, 'gi');

/** Remove credential-like values before browser diagnostics are retained or returned to the model. */
export function sanitizeDiagnosticText(value) {
  return String(value ?? '')
    .replace(/-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g, '[已遮挡私钥]')
    .replace(/\b(Bearer|Basic)\s+[A-Za-z0-9._~+/-]{6,}={0,2}/gi, '$1 [已遮挡]')
    .replace(/\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}(?:\.[A-Za-z0-9_-]{8,})?/g, '[已遮挡令牌]')
    .replace(/(?<![A-Za-z0-9_-])(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|github_pat_[A-Za-z0-9_]{16,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|glpat-[A-Za-z0-9_-]{10,}|hf_[A-Za-z0-9]{12,})/g, '[已遮挡密钥]')
    .replace(SENSITIVE_QUERY_PARAM, '$1[已遮挡]')
    .replace(/((?:api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|passwd|authorization|secret|token)\s*[=:]\s*)(["']?)(?!\[已遮挡\])[^\s"',;&}\])>]{4,}/gi, '$1$2[已遮挡]');
}

/** Remove URL userinfo and credential-like query/fragment values while preserving useful diagnostics. */
export function sanitizeDiagnosticUrl(value) {
  try {
    const url = new URL(String(value));
    url.username = '';
    url.password = '';
    for (const key of [...url.searchParams.keys()]) {
      if (SENSITIVE_QUERY_KEY.test(key)) url.searchParams.set(key, '[已遮挡]');
    }
    if (url.hash && url.hash.length > 1) {
      const rawHash = url.hash.slice(1);
      const parts = rawHash.split('&').map((part) => {
        const eq = part.indexOf('=');
        if (eq < 0) return SENSITIVE_QUERY_KEY.test(part) ? '[已遮挡]' : part;
        const key = part.slice(0, eq);
        return SENSITIVE_QUERY_KEY.test(key) ? `${key}=[已遮挡]` : part;
      });
      url.hash = '#' + parts.join('&');
    }
    return sanitizeDiagnosticText(url.toString());
  } catch {
    return sanitizeDiagnosticText(value);
  }
}

const KNOWN_PAYMENT_HOSTS = ['checkout.stripe.com', 'paypal.com', 'www.paypal.com'];
const KNOWN_AUTH_HOSTS = ['accounts.google.com', 'login.microsoftonline.com', 'login.live.com',
  'appleid.apple.com', 'idmsa.apple.com'];

/** 从环境变量读取敏感主机补充与例外清单（例外仅对非支付页生效）。 */
export function sensitiveRulesFromEnv(env = process.env) {
  return {
    extra: parseHosts(env.PILOT_BROWSER_SENSITIVE_HOSTS),
    allow: parseHosts(env.PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS)
  };
}

/**
 * 识别敏感支付页（payment）或认证/登录页（auth）；普通页面返回 null。
 * 支付页始终优先拦截，不受 sensitiveAllow 例外放行。
 */
export function classifySensitivePage(value, rules = null) {
  try {
    const url = new URL(String(value));
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
    const host = url.hostname.toLowerCase();
    if (KNOWN_PAYMENT_HOSTS.includes(host)
      || /(^|\.)(?:checkout|payments?)\./.test(host)
      || /\/(?:checkout|payment|billing)(?:\/|$)/i.test(url.pathname)) {
      return 'payment';
    }
    const allow = Array.isArray(rules?.allow) ? rules.allow : [];
    if (allow.some((pattern) => hostMatches(pattern, host))) return null;
    const extra = Array.isArray(rules?.extra) ? rules.extra : [];
    if (KNOWN_AUTH_HOSTS.includes(host)
      || /(^|\.)(?:accounts?|auth|identity|login|signin)\./.test(host)
      || /\/(?:login|log-in|sign-?in|oauth|authorize)(?:\/|$)/i.test(url.pathname)
      || extra.some((pattern) => hostMatches(pattern, host))) {
      return 'auth';
    }
    return null;
  } catch {
    return null;
  }
}

/** Identity, payment, and authentication pages are withheld from model-readable page output. */
export function sensitivePageUrl(value, rules = null) {
  return classifySensitivePage(value, rules) !== null;
}

export const DEFAULT_MAX_DOWNLOAD_BYTES = 50 * 1024 * 1024;

export function maxDownloadBytesFromEnv(env = process.env) {
  const parsed = Number(env.PILOT_BROWSER_MAX_DOWNLOAD_BYTES);
  return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : DEFAULT_MAX_DOWNLOAD_BYTES;
}

export const DANGEROUS_DOWNLOAD_EXTENSIONS = new Set([
  '.apk', '.app', '.appimage', '.applescript', '.appx', '.bash', '.bat', '.cmd', '.com', '.command',
  '.cpl', '.deb', '.desktop', '.dll', '.dmg', '.exe', '.gadget', '.hta', '.img', '.iso',
  '.jar', '.js', '.jse', '.lnk', '.msc', '.msi', '.msp', '.pif', '.pkg', '.ps1',
  '.psm1', '.reg', '.rpm', '.run', '.scf', '.scpt', '.scr', '.sh', '.sys', '.url',
  '.vb', '.vbe', '.vbs', '.webloc', '.workflow', '.wsf', '.wsh', '.zsh'
]);

const WINDOWS_RESERVED_NAME = /^(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\s*\..*)?$/i;

function truncateDownloadFilename(cleaned, maxLength, fallback) {
  if (cleaned.length <= maxLength) return cleaned;
  const dot = cleaned.lastIndexOf('.');
  if (dot > 0 && cleaned.length - dot <= 16) {
    const ext = cleaned.slice(dot);
    const stem = cleaned.slice(0, maxLength - ext.length).replace(/[. ]+$/, '') || '_';
    return stem + ext;
  }
  return cleaned.slice(0, maxLength).replace(/[. ]+$/, '') || fallback;
}

/** 清理下载文件名：剔除路径穿越、控制字符与非法符号，保护 Windows 保留设备名，截断时保留扩展名。 */
export function sanitizeDownloadFilename(raw, fallback = 'download.bin') {
  const leaf = String(raw || '')
    .replace(/\\/g, '/')
    .split('/')
    .filter(Boolean)
    .pop() || '';
  let cleaned = leaf
    .replace(/[\x00-\x1f<>:"|?*]/g, '_')
    .trim()
    .replace(/^\.+/, '')
    .replace(/[. ]+$/, '')
    .trim();
  if (!cleaned || cleaned === '.' || cleaned === '..') return fallback;
  cleaned = truncateDownloadFilename(cleaned, 120, fallback);
  if (WINDOWS_RESERVED_NAME.test(cleaned)) {
    cleaned = truncateDownloadFilename(`_${cleaned}`, 120, fallback);
  }
  return cleaned;
}

/** 识别危险可执行或脚本扩展名（忽略末尾空格与点号，防止绕过）。 */
export function isDangerousDownloadExtension(filename) {
  const clean = String(filename || '').replace(/[\s.]+$/, '').toLowerCase();
  const dot = clean.lastIndexOf('.');
  return dot >= 0 && DANGEROUS_DOWNLOAD_EXTENSIONS.has(clean.slice(dot));
}

const DANGEROUS_DOWNLOAD_MIMES = new Set([
  'application/x-msdownload', 'application/x-executable', 'application/x-mach-binary',
  'application/x-sh', 'application/x-bat', 'application/x-csh', 'application/java-archive',
  'application/vnd.microsoft.portable-executable', 'application/x-dosexec', 'application/x-msi',
  'application/x-apple-diskimage', 'text/javascript', 'application/javascript',
  'application/x-javascript', 'text/vbscript'
]);

function detectBinarySignature(headBytes) {
  if (!headBytes || headBytes.length < 2) return '';
  const b = headBytes instanceof Uint8Array ? headBytes : Uint8Array.from(headBytes);
  if (b[0] === 0x4d && b[1] === 0x5a) return 'PE executable (MZ)';
  if (b[0] === 0x23 && b[1] === 0x21) return 'Shell/script shebang (#!)';
  if (b.length >= 4) {
    if (b[0] === 0x7f && b[1] === 0x45 && b[2] === 0x4c && b[3] === 0x46) return 'ELF executable';
    const isMachO = (b[0] === 0xfe && b[1] === 0xed && b[2] === 0xfa && (b[3] === 0xce || b[3] === 0xcf))
      || ((b[0] === 0xce || b[0] === 0xcf) && b[1] === 0xfa && b[2] === 0xed && b[3] === 0xfe)
      || (b[0] === 0xca && b[1] === 0xfe && b[2] === 0xba && b[3] === 0xbe);
    if (isMachO) return 'Mach-O executable';
  }
  if (b.length >= 8 && b[0] === 0x4c && b[1] === 0x00 && b[2] === 0x00 && b[3] === 0x00
    && b[4] === 0x01 && b[5] === 0x14 && b[6] === 0x02 && b[7] === 0x00) {
    return 'Windows shortcut (.lnk)';
  }
  return '';
}

/**
 * 综合审查下载文件安全性：文件大小上限、扩展名、响应 MIME 与文件头魔数/内容签名。
 */
export function inspectDownloadSafety({
  filename = '',
  mimeType = '',
  headBytes = null,
  sizeBytes = null,
  maxBytes = DEFAULT_MAX_DOWNLOAD_BYTES
} = {}) {
  const cleanName = String(filename || 'download');
  const trimmedName = cleanName.replace(/[\s.]+$/, '');
  const dot = trimmedName.lastIndexOf('.');
  const extension = (extname(trimmedName) || (dot >= 0 ? trimmedName.slice(dot) : '')).toLowerCase();
  const normalizedMime = String(mimeType || '').split(';')[0].trim().toLowerCase();
  const signature = detectBinarySignature(headBytes);
  const basis = `扩展名=${extension || '无'}，MIME=${normalizedMime || '未知'}，内容签名=${signature || '未命中危险魔数'}`;

  if (Number.isFinite(sizeBytes) && maxBytes > 0 && sizeBytes > maxBytes) {
    return {
      allowed: false,
      extension,
      mimeType: normalizedMime,
      signature,
      basis,
      reason: `下载文件超过大小上限（${sizeBytes} 字节 > ${maxBytes} 字节）：${cleanName}`
    };
  }
  if (isDangerousDownloadExtension(cleanName)) {
    return {
      allowed: false,
      extension,
      mimeType: normalizedMime,
      signature,
      basis,
      reason: `已阻止下载危险文件类型：${cleanName}（${extension}）。请由用户在浏览器中自行检查并下载。`
    };
  }
  if (normalizedMime && DANGEROUS_DOWNLOAD_MIMES.has(normalizedMime)) {
    return {
      allowed: false,
      extension,
      mimeType: normalizedMime,
      signature,
      basis,
      reason: `已阻止下载危险 MIME 类型：${cleanName}（${normalizedMime}）。请由用户在浏览器中自行检查并下载。`
    };
  }
  if (signature) {
    return {
      allowed: false,
      extension,
      mimeType: normalizedMime,
      signature,
      basis,
      reason: `已阻止下载伪装或可执行内容：${cleanName}（命中内容签名 ${signature}）。请由用户在浏览器中自行检查并下载。`
    };
  }
  return { allowed: true, extension, mimeType: normalizedMime, signature, basis, reason: '' };
}

export const externalMutations = new Set(['click', 'dblclick', 'right_click', 'fill', 'fill_form', 'type', 'press',
  'paste', 'select', 'check', 'uncheck', 'drag', 'dialog', 'batch', 'script', 'upload', 'download', 'evaluate',
  'reload', 'back', 'forward']);

function stripUrlHash(raw) {
  try {
    const parsed = new URL(String(raw || ''));
    parsed.hash = '';
    return parsed.toString();
  } catch {
    return String(raw || '');
  }
}

export function requireExternalApproval(request, currentUrl) {
  if (!request.approvedExternal || stripUrlHash(request.expected_url) !== stripUrlHash(currentUrl)) {
    throw new Error('外网页面操作需要本次即时确认，且 expected_url 必须与当前页面一致；请重新观察后申请。');
  }
}
