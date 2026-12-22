// 跨平台安全脱敏器：对齐 Pilot SecretScrubber 规则并补齐邮箱、内网口令与用户主目录路径脱敏。
import { homedir } from 'node:os';

const MASK = '***';
const REDACTED_PRIVATE_KEY = '[REDACTED_PRIVATE_KEY]';
const REDACTED_EMAIL = '[REDACTED_EMAIL]';
const HOME_PLACEHOLDER = '<HOME>';

const PEM_PRIVATE_KEY =
  /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g;
const FEISHU_WEBHOOK =
  /(https?:\/\/open\.(?:feishu\.cn|larksuite\.com)\/open-apis\/bot\/v2\/hook\/)([A-Za-z0-9_-]{8,})/gi;
const DINGTALK_WEBHOOK =
  /(https?:\/\/oapi\.dingtalk\.com\/robot\/send\?[^\s"'<>]*?(?:access_token|sign)=)([^\s"'&<>]{8,})/gi;
const WECOM_WEBHOOK =
  /(https?:\/\/qyapi\.weixin\.qq\.com\/cgi-bin\/webhook\/send\?[^\s"'<>]*?key=)([^\s"'&<>]{8,})/gi;
const SLACK_WEBHOOK =
  /(https?:\/\/hooks\.slack\.com\/services\/)[A-Za-z0-9]+\/[A-Za-z0-9]+\/[A-Za-z0-9]{12,}/gi;
const URL_CREDENTIALS =
  /\b((?:https?|socks5?|ftp|postgres(?:ql)?|mysql|mariadb|mongodb(?:\+srv)?|rediss?|amqps?):\/\/)([^:/@\s]+):(?!\*{3}@)([^/@\s]{2,})@/gi;
const JDBC_PASSWORD =
  /\b(jdbc:[a-z0-9+.-]+:\/\/[^\s"'<>]*?(?:password|pwd)=)(?!\*{3}(?:[;\s"'&<>]|$))([^;\s"'&<>]{2,})/gi;
const AUTH_SCHEME = /\b((?:bearer|basic)\s+)([A-Za-z0-9._~+/=-]{6,})/gi;
const JSON_SECRET =
  /("(?:api[_-]?key|apikey|x-api-key|x_api_key|access[_-]?token|refresh[_-]?token|auth[_-]?token|bot[_-]?token|secret|client[_-]?secret|private[_-]?key|password|passwd|pwd|authorization|cookie|set-cookie)"\s*:\s*")([^"]{4,})(")/gi;
const ESCAPED_JSON_SECRET =
  /(\\"(?:api[_-]?key|apikey|secret|token|password|passwd|cookie|set-cookie)\\"\s*:\s*\\")([^\\"]{4,})(\\")/gi;
const QUOTED_SECRET =
  /((?:'|")?(?:api[_-]?key|apikey|secret|token|password|passwd|cookie)(?:'|")?\s*:\s*)(['"])([^'"]{4,})\2/gi;
const CLI_FLAG_SECRET =
  /(?<![A-Za-z0-9_-])(--?(?:password|passwd|token|secret|api[-_]?key|access[-_]?key)[= \t]+)(?!\\?["']?\*{3}\\?["']?(?=[\s"',;&}\]()（）]|$))(\\"[^\\"\r\n]+\\"|"(?!\s*[,}\]])[^"\r\n]+"|'[^'\r\n]+'|[^\s"',;&}\]()（）]+)/gi;
const KEY_VALUE_SECRET =
  /((?:api[_-]?key|apikey|x-api-key|x_api_key|access[_-]?token|refresh[_-]?token|auth[_-]?token|bot[_-]?token|token|secret|client[_-]?secret|private[_-]?key|password|passwd|db[_-]?password|database[_-]?password|redis[_-]?password|authorization|cookie|set-cookie|aws_secret_access_key)\s*[=:]\s*)(["']?)([^\s"',;&}()（）]{4,})/gi;
const ENV_SECRET_ASSIGNMENT =
  /(?<![A-Za-z0-9_])((?:[A-Z][A-Z0-9_]*_)?(?:API_KEY|ACCESS_KEY_SECRET|SECRET_KEY|SECRET_ACCESS_KEY|CLIENT_SECRET|PRIVATE_KEY|ACCESS_TOKEN|REFRESH_TOKEN|AUTH_TOKEN|BOT_TOKEN|DB_PASSWORD|DATABASE_PASSWORD|REDIS_PASSWORD|PASSWORD|PASSWD|APP_SECRET)\s*=\s*)(["']?)([^\s"',;&}()（）]{4,})\2/gm;
const AZURE_ACCOUNT_KEY =
  /(?<![A-Za-z0-9_])(accountkey\s*[=:]\s*)(["']?)([^\s"',;&}]{8,})/gi;
const SAS_SIGNATURE =
  /(?<![A-Za-z0-9_])(sig\s*=\s*)(["']?)([A-Za-z0-9%+/_=-]{16,})/gi;
const JWT_TOKEN =
  /eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g;
const KNOWN_PROVIDER_PREFIX =
  /(?<![A-Za-z0-9_-])(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|github_pat_[A-Za-z0-9_]{8,}|(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Za-z0-9_-])|LTAI(?=[A-Za-z0-9]{12,26}(?![A-Za-z0-9_-]))(?=[A-Za-z]*[0-9])[A-Za-z0-9]{12,26}|AKID(?=[A-Za-z0-9]{16,40}(?![A-Za-z0-9_-]))(?=[A-Za-z]*[0-9])[A-Za-z0-9]{16,40}|AKLT(?=[A-Za-z0-9_-]{16,}(?![A-Za-z0-9_-]))(?=[A-Za-z_-]*[0-9])[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|xapp-[A-Za-z0-9-]{10,}|glpat-[A-Za-z0-9_-]{10,}|hf_[A-Za-z0-9]{12,}|npm_[A-Za-z0-9]{12,}|pypi-[A-Za-z0-9_-]{16,}|(?:rk|sk)_(?:live|test)_[A-Za-z0-9]{12,}|whsec_[A-Za-z0-9]{12,}|xai-[A-Za-z0-9_-]{16,}|gsk_[A-Za-z0-9]{16,}|pplx-[A-Za-z0-9]{16,})/g;
const EMAIL_ADDRESS = /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g;

const UNMASKED_AUTH_SCHEME = /\b(?:bearer|basic)\s+(?!\*{3}\b)[A-Za-z0-9._~+/=-]{8,}/gi;

const POSIX_HOME_PATH = /(?:\/Users|\/home)\/[^/\s"'`<>|:,;)\]]+/g;
const WINDOWS_HOME_PATH = /[A-Za-z]:(?:\\\\|\\|\/)Users(?:\\\\|\\|\/)[^\\/\s"'`<>|:,;)\]]+/gi;
const SLUG_HOME_PATH = /\b(?:Users|home)-([A-Za-z0-9._-]+)-/g;

function escapeRegExp(literal) {
  return literal.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function replaceLoop(text, pattern, replacement) {
  let current = text;
  for (let i = 0; i < 4; i += 1) {
    const next = current.replace(pattern, replacement);
    if (next === current) break;
    current = next;
  }
  return current;
}

function redactHomeDirectoryPaths(input, homeDir) {
  let result = input;
  const resolvedHome = homeDir || homedir();
  if (resolvedHome && resolvedHome.length >= 3) {
    const normalizedPosix = resolvedHome.replace(/\\/g, '/').replace(/\/+$/, '');
    const normalizedWin = resolvedHome.replace(/\//g, '\\').replace(/\\+$/, '');
    const variants = new Set([
      normalizedPosix,
      normalizedWin,
      normalizedWin.replace(/\\/g, '\\\\'),
    ]);
    for (const variant of variants) {
      if (!variant) continue;
      const pattern = new RegExp(escapeRegExp(variant), 'gi');
      result = result.replace(pattern, HOME_PLACEHOLDER);
    }
  }
  result = result.replace(POSIX_HOME_PATH, HOME_PLACEHOLDER);
  result = result.replace(WINDOWS_HOME_PATH, HOME_PLACEHOLDER);
  result = result.replace(SLUG_HOME_PATH, `${HOME_PLACEHOLDER}-`);
  return result;
}

/**
 * 对任意文本执行密钥、凭据、邮箱与用户主目录路径脱敏。
 *
 * @example
 * redactText('Authorization: Bearer sk-1234567890abcdef');
 * // => 'Authorization: Bearer ***'
 */
export function redactText(value, options = {}) {
  if (value === null || value === undefined) return '';
  const input = String(value);
  if (!input) return '';

  let result = input.replace(PEM_PRIVATE_KEY, REDACTED_PRIVATE_KEY);
  result = result.replace(FEISHU_WEBHOOK, `$1${MASK}`);
  result = replaceLoop(result, DINGTALK_WEBHOOK, `$1${MASK}`);
  result = replaceLoop(result, WECOM_WEBHOOK, `$1${MASK}`);
  result = result.replace(SLACK_WEBHOOK, `$1${MASK}`);
  result = result.replace(URL_CREDENTIALS, `$1$2:${MASK}@`);
  result = replaceLoop(result, JDBC_PASSWORD, `$1${MASK}`);
  result = result.replace(AUTH_SCHEME, `$1${MASK}`);
  result = result.replace(JSON_SECRET, `$1${MASK}$3`);
  result = result.replace(ESCAPED_JSON_SECRET, `$1${MASK}$3`);
  result = result.replace(QUOTED_SECRET, `$1$2${MASK}$2`);
  result = result.replace(CLI_FLAG_SECRET, `$1${MASK}`);
  result = result.replace(ENV_SECRET_ASSIGNMENT, `$1$2${MASK}$2`);
  result = result.replace(KEY_VALUE_SECRET, `$1$2${MASK}`);
  result = result.replace(AZURE_ACCOUNT_KEY, `$1$2${MASK}`);
  result = result.replace(SAS_SIGNATURE, `$1$2${MASK}`);
  result = result.replace(JWT_TOKEN, MASK);
  result = result.replace(KNOWN_PROVIDER_PREFIX, MASK);
  result = result.replace(EMAIL_ADDRESS, REDACTED_EMAIL);
  result = redactHomeDirectoryPaths(result, options.homeDir);
  return result;
}

/**
 * 脱敏文件路径并统一使用 POSIX 斜杠展示。
 *
 * @example
 * redactPath('/Users/alice/workspace/app');
 * // => '<HOME>/workspace/app'
 */
export function redactPath(filePath, options = {}) {
  if (!filePath) return '';
  return redactText(String(filePath), options).replace(/\\/g, '/');
}

/**
 * 递归脱敏任意 JSON 可序列化对象中的所有字符串字段。
 *
 * @example
 * redactObject({ email: 'dev@example.com' });
 * // => { email: '[REDACTED_EMAIL]' }
 */
export function redactObject(value, options = {}) {
  if (typeof value === 'string') return redactText(value, options);
  if (Array.isArray(value)) return value.map((item) => redactObject(item, options));
  if (value && typeof value === 'object') {
    const sanitized = {};
    for (const [key, nested] of Object.entries(value)) {
      sanitized[key] = redactObject(nested, options);
    }
    return sanitized;
  }
  return value;
}

/**
 * 检测文本中是否仍残留高置信密钥、凭据、邮箱或绝对用户主目录路径（用于导出门禁自检）。
 *
 * @example
 * containsSensitiveData('sk-1234567890abcdef');
 * // => true
 */
export function containsSensitiveData(value, options = {}) {
  if (!value) return false;
  const text = String(value);
  const checks = [
    PEM_PRIVATE_KEY,
    FEISHU_WEBHOOK,
    DINGTALK_WEBHOOK,
    WECOM_WEBHOOK,
    SLACK_WEBHOOK,
    URL_CREDENTIALS,
    JDBC_PASSWORD,
    UNMASKED_AUTH_SCHEME,
    JWT_TOKEN,
    KNOWN_PROVIDER_PREFIX,
    EMAIL_ADDRESS,
    POSIX_HOME_PATH,
    WINDOWS_HOME_PATH,
  ];
  for (const pattern of checks) {
    pattern.lastIndex = 0;
    if (pattern.test(text)) return true;
  }
  const resolvedHome = options.homeDir || homedir();
  if (resolvedHome && resolvedHome.length >= 3) {
    const lowerText = text.toLowerCase();
    const posixHome = resolvedHome.replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase();
    const winHome = resolvedHome.replace(/\//g, '\\').replace(/\\+$/, '').toLowerCase();
    if (lowerText.includes(posixHome) || lowerText.includes(winHome)) return true;
  }
  return false;
}
