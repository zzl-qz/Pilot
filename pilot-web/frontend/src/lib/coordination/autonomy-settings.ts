import { ApiError, apiJson, jsonBody } from '../../api/client.js';
import type { AutonomySettingsPayload } from '../../types/coordination.js';

type JsonRequester = <T = unknown>(url: string, init?: RequestInit) => Promise<T | null>;

export const WATCHDOG_INTERVAL_MIN_SECONDS = 5;
export const WATCHDOG_INTERVAL_MAX_SECONDS = 300;
export const STALL_TIMEOUT_MIN_SECONDS = 30;
export const STALL_TIMEOUT_MAX_SECONDS = 3600;

export const DEFAULT_AUTONOMY_SETTINGS: AutonomySettingsPayload = {
  autoResumeGoals: true,
  autoWakeMaster: true,
  watchdogEnabled: true,
  watchdogIntervalMs: 30_000,
  stallTimeoutSeconds: 300
};

interface AutonomySettingsLoadResult {
  data: AutonomySettingsPayload | null;
  unavailable: boolean;
  error: string;
}

type NumberValidationResult =
  | { ok: true; value: number }
  | { ok: false; error: string };

function asRecord(value: unknown): Record<string, unknown> | null {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

function isNotFoundError(error: unknown): boolean {
  if (error instanceof ApiError) return error.status === 404;
  return asRecord(error)?.status === 404;
}

function formatReadableError(error: unknown, fallback: string): string {
  if (isNotFoundError(error)) return '服务端尚未启用自治与看门狗设置接口';
  if (error instanceof TypeError) return '网络连接异常，请确认服务端在线后重试';
  if (error instanceof Error && error.message.trim()) return error.message.trim();
  return fallback;
}

function clampInt(value: unknown, min: number, max: number, fallback: number): number {
  if (typeof value !== 'number' || !Number.isFinite(value)) return fallback;
  return Math.min(max, Math.max(min, Math.round(value)));
}

export function normalizeAutonomySettings(payload: unknown): AutonomySettingsPayload | null {
  const row = asRecord(payload);
  if (!row) return null;
  const hasAnyBoolean = typeof row.autoResumeGoals === 'boolean'
    || typeof row.autoWakeMaster === 'boolean'
    || typeof row.watchdogEnabled === 'boolean';
  if (!hasAnyBoolean) return null;
  return {
    autoResumeGoals: row.autoResumeGoals !== false,
    autoWakeMaster: row.autoWakeMaster !== false,
    watchdogEnabled: row.watchdogEnabled !== false,
    watchdogIntervalMs: clampInt(
      row.watchdogIntervalMs,
      WATCHDOG_INTERVAL_MIN_SECONDS * 1000,
      WATCHDOG_INTERVAL_MAX_SECONDS * 1000,
      DEFAULT_AUTONOMY_SETTINGS.watchdogIntervalMs
    ),
    stallTimeoutSeconds: clampInt(
      row.stallTimeoutSeconds,
      STALL_TIMEOUT_MIN_SECONDS,
      STALL_TIMEOUT_MAX_SECONDS,
      DEFAULT_AUTONOMY_SETTINGS.stallTimeoutSeconds
    )
  };
}

function validateIntegerRange(raw: string, min: number, max: number, label: string): NumberValidationResult {
  const trimmed = raw.trim();
  if (!trimmed || !/^\d+$/.test(trimmed)) {
    return { ok: false, error: `${label}必须为 ${min}–${max} 秒之间的整数` };
  }
  const num = Number(trimmed);
  if (!Number.isSafeInteger(num) || num < min || num > max) {
    return { ok: false, error: `${label}超出合法范围（允许 ${min}–${max} 秒）` };
  }
  return { ok: true, value: num };
}

export function validateWatchdogIntervalSeconds(raw: string): NumberValidationResult {
  return validateIntegerRange(
    raw,
    WATCHDOG_INTERVAL_MIN_SECONDS,
    WATCHDOG_INTERVAL_MAX_SECONDS,
    '巡检周期'
  );
}

export function validateStallTimeoutSeconds(raw: string): NumberValidationResult {
  return validateIntegerRange(
    raw,
    STALL_TIMEOUT_MIN_SECONDS,
    STALL_TIMEOUT_MAX_SECONDS,
    '停滞超时'
  );
}

export function watchdogIntervalMsToSeconds(intervalMs: number): number {
  const seconds = Math.round(intervalMs / 1000);
  return Math.min(WATCHDOG_INTERVAL_MAX_SECONDS, Math.max(WATCHDOG_INTERVAL_MIN_SECONDS, seconds));
}

/** 读取自治与看门狗设置；遇到 404 或网络异常时优雅降级返回 unavailable: true。 */
export async function fetchAutonomySettings(
  requester: JsonRequester = apiJson
): Promise<AutonomySettingsLoadResult> {
  try {
    const raw = await requester('/api/settings/autonomy', { method: 'GET' });
    const data = normalizeAutonomySettings(raw);
    if (!data) {
      return { data: null, unavailable: true, error: '自治与看门狗设置响应无法识别' };
    }
    return { data, unavailable: false, error: '' };
  } catch (error) {
    return {
      data: null,
      unavailable: true,
      error: isNotFoundError(error) ? '' : formatReadableError(error, '读取自治与看门狗设置失败')
    };
  }
}

/** 保存自治与看门狗设置并返回服务端规范化后的最新配置。 */
export async function saveAutonomySettings(
  input: AutonomySettingsPayload,
  requester: JsonRequester = apiJson
): Promise<AutonomySettingsPayload> {
  try {
    const raw = await requester('/api/settings/autonomy', jsonBody('PUT', input));
    const saved = normalizeAutonomySettings(raw);
    if (!saved) throw new Error('保存自治与看门狗设置响应无法识别');
    return saved;
  } catch (error) {
    throw new Error(formatReadableError(error, '保存自治与看门狗设置失败'));
  }
}
