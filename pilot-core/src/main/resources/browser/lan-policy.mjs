// 已遵守 Clean Code 规范版本：v1.0
// 受控 RFC1918 私有局域网与 SSRF 红线判定（与 Java 侧 BrowserHostPolicy 保持单一一致语义）。

/**
 * 规范化主机名（小写、去方括号与尾点）。
 *
 * @example
 * normalizeHost('[192.168.1.130].'); // => '192.168.1.130'
 */
export function normalizeHost(raw) {
  let host = String(raw || '').trim().toLowerCase();
  if (host.startsWith('[') && host.endsWith(']') && host.length >= 2) {
    host = host.slice(1, -1);
  }
  return host.replace(/\.+$/, '');
}

function parseStrictOctet(part) {
  if (!part || part.length > 3 || (part.length > 1 && part[0] === '0') || !/^\d+$/.test(part)) {
    return -1;
  }
  const parsed = Number(part);
  return parsed >= 0 && parsed <= 255 ? parsed : -1;
}

/**
 * 严格解析十进制 IPv4（拒绝前导零与越界八位组），非法返回 null。
 *
 * @example
 * parseStrictIpv4('192.168.1.130'); // => [192, 168, 1, 130]
 */
export function parseStrictIpv4(raw) {
  const host = normalizeHost(raw);
  const parts = host ? host.split('.') : [];
  if (parts.length !== 4) return null;
  const octets = [];
  for (const part of parts) {
    const octetValue = parseStrictOctet(part);
    if (octetValue < 0) return null;
    octets.push(octetValue);
  }
  return octets;
}

function toUnsignedIpv4(octets) {
  return (((octets[0] << 24) >>> 0) | (octets[1] << 16) | (octets[2] << 8) | octets[3]) >>> 0;
}

/**
 * 严格识别 RFC1918 私有局域网 IPv4（10/8、172.16/12、192.168/16）。
 *
 * @example
 * isPrivateLanIpv4('192.168.1.130'); // => true
 */
export function isPrivateLanIpv4(rawHost) {
  const octets = parseStrictIpv4(rawHost);
  if (!octets) return false;
  const [firstOctet, secondOctet] = octets;
  return firstOctet === 10 || (firstOctet === 172 && secondOctet >= 16 && secondOctet <= 31)
    || (firstOctet === 192 && secondOctet === 168);
}

function stripZoneId(host) {
  const pctIndex = host.indexOf('%');
  return pctIndex >= 0 ? host.slice(0, pctIndex) : host;
}

function isIpv6LinkLocal(host) {
  const firstColon = host.indexOf(':');
  if (firstColon <= 0 || firstColon > 4) return false;
  const group = host.slice(0, firstColon);
  if (!/^[0-9a-f]{1,4}$/.test(group)) return false;
  const groupValue = parseInt(group, 16);
  return groupValue >= 0xfe80 && groupValue <= 0xfebf;
}

/**
 * 始终硬拦截的云元数据、链路本地、未指定网段及 IPv4 映射 IPv6 地址。
 *
 * @example
 * isLinkLocalOrMetadataHost('169.254.169.254'); // => true
 */
export function isLinkLocalOrMetadataHost(rawHost) {
  const host = stripZoneId(normalizeHost(rawHost));
  if (!host) return false;
  const octets = parseStrictIpv4(host);
  if (octets) return (octets[0] === 169 && octets[1] === 254) || octets[0] === 0;
  if (!host.includes(':')) return false;
  return host === '::' || host.includes(':ffff:') || host.startsWith('64:ff9b:')
    || host.startsWith('0064:ff9b:') || isIpv6LinkLocal(host);
}

function isNumericObfuscatedIp(host) {
  const labels = host.split('.');
  return labels.length > 0 && labels.length <= 4 && labels.every((label) => /^(?:0x[0-9a-f]+|\d+)$/.test(label));
}

/**
 * 判断主机是否为裸 IP 字面量（含 IPv4、IPv6 及八进制/十六进制/整数混淆 IP）。
 *
 * @example
 * isBareIpAddress('93.184.216.34'); // => true
 */
export function isBareIpAddress(rawHost) {
  const host = stripZoneId(normalizeHost(rawHost));
  return Boolean(host) && (Boolean(parseStrictIpv4(host)) || host.includes(':') || isNumericObfuscatedIp(host));
}

function parseIpv4Cidr(pattern) {
  const slash = pattern.indexOf('/');
  if (slash <= 0 || slash !== pattern.lastIndexOf('/')) return null;
  const octets = parseStrictIpv4(pattern.slice(0, slash));
  const prefixText = pattern.slice(slash + 1);
  if (!octets || !/^(?:0|[1-9]\d?)$/.test(prefixText)) return null;
  const prefix = Number(prefixText);
  if (prefix < 0 || prefix > 32) return null;
  const mask = prefix === 0 ? 0 : (0xffffffff << (32 - prefix)) >>> 0;
  const network = (toUnsignedIpv4(octets) & mask) >>> 0;
  return { network, broadcast: (network | (~mask >>> 0)) >>> 0, mask, prefix };
}

function isPrivateLanCidr(pattern) {
  const block = parseIpv4Cidr(pattern);
  if (!block || block.prefix < 8) return false;
  const startFirst = (block.network >>> 24) & 0xff;
  const startSecond = (block.network >>> 16) & 0xff;
  const endFirst = (block.broadcast >>> 24) & 0xff;
  const endSecond = (block.broadcast >>> 16) & 0xff;
  return (startFirst === 10 && endFirst === 10)
    || (startFirst === 172 && endFirst === 172 && startSecond >= 16 && startSecond <= 31
      && endSecond >= 16 && endSecond <= 31)
    || (startFirst === 192 && endFirst === 192 && startSecond === 168 && endSecond === 168);
}

function parseIpv4WildcardPrefix(pattern) {
  if (!pattern.endsWith('.*') || pattern.length <= 2) return null;
  const parts = pattern.slice(0, -2).split('.');
  if (parts.length < 1 || parts.length > 3) return null;
  const prefix = [];
  for (const part of parts) {
    const octetValue = parseStrictOctet(part);
    if (octetValue < 0) return null;
    prefix.push(octetValue);
  }
  return prefix;
}

function isPrivateLanWildcard(pattern) {
  const prefix = parseIpv4WildcardPrefix(pattern);
  if (!prefix) return false;
  return prefix[0] === 10
    || (prefix.length >= 2 && prefix[0] === 172 && prefix[1] >= 16 && prefix[1] <= 31)
    || (prefix.length >= 2 && prefix[0] === 192 && prefix[1] === 168);
}

function matchesIpv4Pattern(pattern, host, allowBroadRange) {
  const octets = parseStrictIpv4(host);
  if (!octets) return false;
  if (pattern.includes('/')) {
    if (!allowBroadRange && !isPrivateLanCidr(pattern)) return false;
    const block = parseIpv4Cidr(pattern);
    return Boolean(block) && ((toUnsignedIpv4(octets) & block.mask) >>> 0) === block.network;
  }
  if (!allowBroadRange && !isPrivateLanWildcard(pattern)) return false;
  const prefix = parseIpv4WildcardPrefix(pattern);
  return Boolean(prefix) && prefix.every((octetValue, index) => octets[index] === octetValue);
}

/**
 * 匹配主机规则（精确主机、*.domain、RFC1918 CIDR 与前缀通配）。
 *
 * @example
 * matchesHostPattern('192.168.1.0/24', '192.168.1.130', { allowWildcardAll: false }); // => true
 */
export function matchesHostPattern(rawPattern, rawHost, { allowWildcardAll = true } = {}) {
  const pattern = String(rawPattern || '').trim().toLowerCase();
  const host = normalizeHost(rawHost);
  if (!pattern || !host) return false;
  if (pattern === '*') return allowWildcardAll;
  if (pattern.startsWith('*.')) {
    const base = normalizeHost(pattern.slice(2));
    return Boolean(base) && (host === base || host.endsWith('.' + base));
  }
  if (pattern.includes('/') || pattern.endsWith('.*')) {
    return matchesIpv4Pattern(pattern, host, allowWildcardAll);
  }
  return normalizeHost(pattern) === host;
}

function extractRawAuthorityHost(rawUrl) {
  const match = /^https?:\/\/([^/?#]+)/i.exec(String(rawUrl || '').trim());
  if (!match) return '';
  let authority = match[1];
  const atIndex = authority.lastIndexOf('@');
  if (atIndex >= 0) authority = authority.slice(atIndex + 1);
  if (authority.startsWith('[')) {
    const closeIndex = authority.indexOf(']');
    return closeIndex > 0 ? authority.slice(0, closeIndex + 1).toLowerCase() : authority.toLowerCase();
  }
  const colonIndex = authority.indexOf(':');
  return (colonIndex >= 0 ? authority.slice(0, colonIndex) : authority).toLowerCase();
}

function isExplicitlyAllowlistedLan(host, allowList) {
  return allowList.some((pattern) => {
    const trimmed = String(pattern || '').trim().toLowerCase();
    if (!trimmed || trimmed === '*') return false;
    if (trimmed.includes('/') && !isPrivateLanCidr(trimmed)) return false;
    if (trimmed.endsWith('.*') && !isPrivateLanWildcard(trimmed)) return false;
    return matchesHostPattern(trimmed, host, { allowWildcardAll: false });
  });
}

function isApprovedLanHost(host, approvedHost, approvedHosts) {
  if (normalizeHost(approvedHost) === host) return true;
  if (!approvedHosts) return false;
  for (const candidate of approvedHosts) {
    if (normalizeHost(candidate) === host) return true;
  }
  return false;
}

/**
 * 判断 URL 是否为受控放行的 RFC1918 私有局域网 HTTP/HTTPS 地址。
 *
 * @example
 * privateLanUrlAllowed('http://192.168.1.130:8008/', { allow: ['192.168.1.130'], deny: [] }); // => true
 */
export function privateLanUrlAllowed(value, hosts = null, { approvedHost = '', approvedHosts = null } = {}) {
  let parsedUrl;
  try {
    parsedUrl = new URL(String(value || ''));
  } catch {
    return false;
  }
  if ((parsedUrl.protocol !== 'http:' && parsedUrl.protocol !== 'https:') || parsedUrl.username || parsedUrl.password) {
    return false;
  }
  const host = normalizeHost(parsedUrl.hostname);
  if (!host || normalizeHost(extractRawAuthorityHost(value)) !== host || isLinkLocalOrMetadataHost(host)
    || !isPrivateLanIpv4(host)) {
    return false;
  }
  const denyList = Array.isArray(hosts?.deny) ? hosts.deny : [];
  if (denyList.some((pattern) => matchesHostPattern(pattern, host, { allowWildcardAll: true }))) return false;
  const allowList = Array.isArray(hosts?.allow) ? hosts.allow : [];
  return isExplicitlyAllowlistedLan(host, allowList) || isApprovedLanHost(host, approvedHost, approvedHosts);
}

/**
 * 若 URL 属于受控放行的私有局域网地址则返回规范化 origin，否则返回 null。
 *
 * @example
 * privateLanOrigin('http://192.168.1.130:8008/app', { allow: ['192.168.1.130'], deny: [] }); // => 'http://192.168.1.130:8008'
 */
export function privateLanOrigin(value, hosts = null, options = {}) {
  if (!privateLanUrlAllowed(value, hosts, options)) return null;
  try {
    return new URL(String(value)).origin;
  } catch {
    return null;
  }
}
