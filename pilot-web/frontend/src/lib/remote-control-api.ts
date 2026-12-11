import { apiJson } from '../api.js';

export interface RemoteAccessStatus {
  mode: string;
  remoteModeEnabled: boolean;
  remoteDeviceAuthenticated: boolean;
  currentDeviceId?: string | null;
  currentDeviceName?: string | null;
  activeDeviceCount: number;
  localMachineOnly: boolean;
}

export interface RemoteDeviceSession {
  deviceId: string;
  name: string;
  userAgent: string;
  remoteIp: string;
  createdAt: string;
  lastSeenAt: string;
  revoked: boolean;
}

export interface RemoteInvitePayload {
  code: string;
  pairUrl: string;
  expiresAt: string;
  deviceHint: string;
  mode: string;
  remoteModeEnabled: boolean;
  notice?: string;
}

interface RemoteDeviceList {
  mode: string;
  remoteModeEnabled: boolean;
  activeDeviceCount: number;
  devices: RemoteDeviceSession[];
}

interface RemoteRevokeResult {
  revoked: boolean;
  deviceId: string;
  activeDeviceCount: number;
}

export const remoteControlApi = {
  status: (signal?: AbortSignal) =>
    apiJson<RemoteAccessStatus>('/api/access/status', { signal }),
  devices: (signal?: AbortSignal) =>
    apiJson<RemoteDeviceList>('/api/access/remote/devices', { signal }),
  createInvite: (deviceHint = '') =>
    apiJson<RemoteInvitePayload>('/api/access/remote/invite', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceHint })
    }),
  revokeDevice: (deviceId: string) =>
    apiJson<RemoteRevokeResult>(`/api/access/remote/devices/${encodeURIComponent(deviceId)}`, {
      method: 'DELETE'
    }),
  logout: () =>
    apiJson<null>('/api/access/logout', { method: 'POST' })
};
