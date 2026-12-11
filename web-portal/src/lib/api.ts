export type DeviceType = 'pc' | 'android' | 'web';

export interface VoidDevice {
  id: string;
  name: string;
  device_type: DeviceType;
  last_seen: number;
  is_active: number;
}

export interface SyncReceipt {
  file_id: string;
  device_id: string;
  synced_at: number;
}

export interface VoidFile {
  id: string;
  r2_key: string;
  original_name: string;
  size_bytes: number;
  mime_type: string;
  origin_device: string;
  note_text: string | null;
  created_at: number;
  expires_at: number;
  deleted_at: number | null;
  stream_url: string;
  receipts: SyncReceipt[];
}

export interface SessionConfig {
  serverUrl: string;
  token: string;
  device: VoidDevice;
}

const STORAGE_KEY = 'void_dropzone_session_v1';

export function loadSession(): SessionConfig | null {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as SessionConfig;
    if (!parsed.token || !parsed.serverUrl || !parsed.device?.id) return null;
    return parsed;
  } catch {
    return null;
  }
}

export function saveSession(session: SessionConfig): void {
  localStorage.setItem(STORAGE_KEY, JSON.stringify(session));
}

export function clearSession(): void {
  localStorage.removeItem(STORAGE_KEY);
}

export function normalizeBaseUrl(url: string): string {
  const trimmed = url.trim().replace(/\/+$/, '');
  return trimmed || window.location.origin;
}

export async function registerDevice(params: {
  serverUrl: string;
  pin: string;
  name: string;
  deviceId?: string;
  deviceType?: DeviceType;
}): Promise<SessionConfig> {
  const base = normalizeBaseUrl(params.serverUrl);
  const res = await fetch(`${base}/api/auth/register-device`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      pin: params.pin,
      name: params.name,
      deviceId: params.deviceId,
      deviceType: params.deviceType || 'web',
    }),
  });
  const data = (await res.json()) as {
    ok: boolean;
    token?: string;
    device?: VoidDevice;
    error?: string;
  };
  if (!res.ok || !data.ok || !data.token || !data.device) {
    throw new Error(data.error || `Auth failed (${res.status})`);
  }
  const session: SessionConfig = { serverUrl: base, token: data.token, device: data.device };
  saveSession(session);
  return session;
}

async function apiFetch<T>(session: SessionConfig, path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(`${session.serverUrl}${path}`, {
    ...init,
    headers: {
      Authorization: `Bearer ${session.token}`,
      ...(init?.headers || {}),
    },
  });
  const data = (await res.json()) as T & { ok?: boolean; error?: string };
  if (!res.ok) {
    throw new Error(data.error || `HTTP ${res.status}`);
  }
  return data;
}

export async function fetchFiles(
  session: SessionConfig
): Promise<{ files: VoidFile[]; activePcs: VoidDevice[] }> {
  return apiFetch(session, '/api/files');
}

export async function fetchDevices(session: SessionConfig): Promise<{ devices: VoidDevice[] }> {
  return apiFetch(session, '/api/devices');
}

export async function updateDeviceActive(
  session: SessionConfig,
  deviceId: string,
  isActive: boolean
): Promise<void> {
  await apiFetch(session, `/api/devices/${encodeURIComponent(deviceId)}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ is_active: isActive }),
  });
}

export async function removeDevice(session: SessionConfig, deviceId: string): Promise<void> {
  await apiFetch(session, `/api/devices/${encodeURIComponent(deviceId)}`, {
    method: 'DELETE',
  });
}

export async function deleteFile(session: SessionConfig, fileId: string): Promise<void> {
  await apiFetch(session, `/api/files/${encodeURIComponent(fileId)}`, {
    method: 'DELETE',
  });
}

export async function fetchStreamUrl(
  session: SessionConfig,
  fileId: string,
  download = false
): Promise<{ url: string; expiresInSeconds: number }> {
  return apiFetch(
    session,
    `/api/files/${encodeURIComponent(fileId)}/stream${download ? '?download=1' : ''}`
  );
}

export async function uploadQuickText(
  session: SessionConfig,
  fileName: string,
  text: string
): Promise<VoidFile> {
  const data = await apiFetch<{ ok: boolean; file: VoidFile }>(session, '/api/upload/quick', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ fileName, mimeType: 'text/plain; charset=utf-8', text }),
  });
  return data.file;
}

export interface UploadProgress {
  loadedBytes: number;
  totalBytes: number;
  partIndex: number;
  totalParts: number;
  speedBytesPerSec: number;
}

const DEFAULT_CHUNK_SIZE = 10 * 1024 * 1024; // 10MB chunks

export async function uploadFileMultipart(
  session: SessionConfig,
  file: File,
  onProgress?: (progress: UploadProgress) => void,
  signal?: AbortSignal
): Promise<VoidFile> {
  const mimeType = file.type || 'application/octet-stream';
  const partSize = DEFAULT_CHUNK_SIZE;
  const partCount = Math.max(1, Math.ceil(Math.max(1, file.size) / partSize));

  const initRes = await apiFetch<{
    ok: boolean;
    fileId: string;
    r2Key: string;
    uploadId: string;
    partSize: number;
    parts: Array<{ partNumber: number; url: string }>;
  }>(session, '/api/upload/multipart/init', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      fileName: file.name,
      sizeBytes: file.size,
      mimeType,
      partSize,
      partCount,
    }),
    signal,
  });

  const startedAt = performance.now();
  let uploadedBytes = 0;
  const completedParts: Array<{ partNumber: number; etag: string }> = [];

  try {
    // Upload up to 3 chunks concurrently for fast throughput
    const concurrency = Math.min(3, initRes.parts.length);
    let cursor = 0;

    const worker = async () => {
      while (cursor < initRes.parts.length) {
        const idx = cursor;
        cursor += 1;
        const part = initRes.parts[idx];
        const start = (part.partNumber - 1) * initRes.partSize;
        const end = Math.min(file.size, start + initRes.partSize);
        const blob = file.slice(start, end);

        const putRes = await fetch(part.url, {
          method: 'PUT',
          body: blob,
          signal,
        });
        if (!putRes.ok) {
          throw new Error(`Chunk ${part.partNumber} failed (${putRes.status})`);
        }
        let etag = putRes.headers.get('ETag') || '';
        if (!etag) {
          try {
            const json = (await putRes.json()) as { etag?: string };
            etag = json.etag || '';
          } catch {
            // ignore
          }
        }
        etag = etag.replace(/^"|"$/g, '');
        if (!etag) {
          throw new Error(`Missing ETag for part ${part.partNumber}`);
        }
        completedParts.push({ partNumber: part.partNumber, etag });

        uploadedBytes += blob.size;
        const elapsedSec = Math.max(0.05, (performance.now() - startedAt) / 1000);
        onProgress?.({
          loadedBytes: uploadedBytes,
          totalBytes: file.size,
          partIndex: completedParts.length,
          totalParts: initRes.parts.length,
          speedBytesPerSec: uploadedBytes / elapsedSec,
        });
      }
    };

    await Promise.all(Array.from({ length: concurrency }, () => worker()));

    const completeRes = await apiFetch<{ ok: boolean; file: VoidFile }>(
      session,
      '/api/upload/multipart/complete',
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          fileId: initRes.fileId,
          r2Key: initRes.r2Key,
          uploadId: initRes.uploadId,
          fileName: file.name,
          sizeBytes: file.size,
          mimeType,
          parts: completedParts,
        }),
        signal,
      }
    );
    return completeRes.file;
  } catch (err) {
    try {
      await apiFetch(session, '/api/upload/multipart/abort', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ r2Key: initRes.r2Key, uploadId: initRes.uploadId }),
      });
    } catch {
      // ignore abort failure
    }
    throw err;
  }
}

export function formatBytes(bytes: number): string {
  if (bytes === 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const idx = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
  const val = bytes / Math.pow(1024, idx);
  return `${val >= 100 || idx === 0 ? val.toFixed(0) : val.toFixed(1)} ${units[idx]}`;
}
