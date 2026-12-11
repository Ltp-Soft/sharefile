import { Hono } from 'hono';
import type { Context } from 'hono';
import { cors } from 'hono/cors';
import type {
  Bindings,
  DeviceRecord,
  DeviceTokenPayload,
  DeviceType,
  FileRecord,
  SyncReceiptRecord,
} from './types';
import {
  getJwtSecret,
  signDeviceToken,
  timingSafeEqual,
  verifyDeviceToken,
} from './auth';
import {
  buildContentDisposition,
  createS3PresignedUrl,
  createSignedStreamUrl,
  createSignedWorkerPartUrl,
  hasS3PresignCredentials,
  parseRangeHeader,
  verifySignedStreamUrl,
  verifySignedWorkerPartUrl,
} from './r2';
import {
  VoidDb,
  broadcastEvent,
  checkAndCleanupFile,
  getDb,
  getPrimaryDbStub,
  listActivePcs,
  purgeExpiredFiles,
} from './sync';

export { VoidDb };

const SEVEN_DAYS_MS = 7 * 24 * 60 * 60 * 1000;
const DEFAULT_PART_SIZE = 10 * 1024 * 1024; // 10MB chunks

type Variables = {
  device: DeviceTokenPayload;
};

const app = new Hono<{ Bindings: Bindings; Variables: Variables }>();

function getOriginBase(c: Context<{ Bindings: Bindings; Variables: Variables }>): string {
  const reqUrl = new URL(c.req.url);
  if (reqUrl.hostname === 'localhost' || reqUrl.hostname === '127.0.0.1') {
    return reqUrl.origin;
  }
  const forwardedHost = c.req.header('x-forwarded-host');
  if (forwardedHost) {
    return `${reqUrl.protocol}//${forwardedHost}`;
  }
  if (c.env.PUBLIC_API_BASE) {
    return c.env.PUBLIC_API_BASE.replace(/\/+$/, '');
  }
  return reqUrl.origin;
}

function sanitizeFileName(name: string): string {
  const base = name.split(/[/\\]/).pop() || 'dropzone-file';
  return base.replace(/[\u0000-\u001F\u007F]/g, '').trim() || 'dropzone-file';
}

app.use(
  '/api/*',
  cors({
    origin: (origin, c) => {
      if (!origin) return '*';
      const allowed = (c.env.ALLOWED_ORIGINS || '')
        .split(',')
        .map((s: string) => s.trim())
        .filter(Boolean);
      if (
        allowed.includes(origin) ||
        origin.endsWith('.ltp-soft.com') ||
        origin.endsWith('.pages.dev') ||
        origin.startsWith('http://localhost:') ||
        origin.startsWith('http://127.0.0.1:')
      ) {
        return origin;
      }
      return allowed[0] || '*';
    },
    allowMethods: ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'],
    allowHeaders: ['Content-Type', 'Authorization', 'Range', 'X-Device-Id'],
    exposeHeaders: ['Content-Range', 'Accept-Ranges', 'Content-Length', 'ETag'],
    maxAge: 86400,
  })
);

app.onError((err, c) => {
  console.error(
    JSON.stringify({
      level: 'error',
      path: c.req.path,
      method: c.req.method,
      error: err instanceof Error ? err.message : String(err),
    })
  );
  return c.json({ ok: false, error: 'Internal server error' }, 500);
});

app.get('/api/health', async (c) => {
  return c.json({
    ok: true,
    service: 'void-dropzone-api',
    environment: c.env.ENVIRONMENT || 'production',
    presignMode: hasS3PresignCredentials(c.env) ? 's3' : 'worker',
    ts: Date.now(),
  });
});

interface GitHubReleaseItem {
  tag_name: string;
  name: string;
  published_at: string;
  html_url: string;
  assets: Array<{
    name: string;
    size: number;
    browser_download_url: string;
    updated_at: string;
  }>;
}

async function fetchGitHubReleases(): Promise<GitHubReleaseItem[]> {
  const res = await fetch(
    'https://api.github.com/repos/Ltp-Soft/sharefile/releases?per_page=15',
    {
      headers: {
        'User-Agent': 'VoidDropzone-Worker/1.0',
        Accept: 'application/vnd.github+json',
      },
      cf: { cacheTtl: 60, cacheEverything: true },
    }
  );
  if (!res.ok) {
    throw new Error(`GitHub Releases API returned HTTP ${res.status}`);
  }
  const data = (await res.json()) as GitHubReleaseItem[];
  return Array.isArray(data) ? data : [];
}

function findLatestReleaseAsset(releases: GitHubReleaseItem[], ext: string) {
  for (const rel of releases) {
    const asset = (rel.assets || []).find((a) => a.name.toLowerCase().endsWith(ext));
    if (asset) {
      return {
        tagName: rel.tag_name,
        releaseName: rel.name,
        publishedAt: rel.published_at,
        htmlUrl: rel.html_url,
        asset,
      };
    }
  }
  return null;
}

/**
 * Public release metadata endpoint (same-origin so client browsers avoid GitHub API rate limits).
 */
app.get('/api/releases/latest', async (c) => {
  try {
    const releases = await fetchGitHubReleases();
    const apk = findLatestReleaseAsset(releases, '.apk');
    const exe = findLatestReleaseAsset(releases, '.exe');
    return c.json({
      ok: true,
      apk: apk
        ? {
            tagName: apk.tagName,
            name: apk.asset.name,
            size: apk.asset.size,
            publishedAt: apk.publishedAt,
            downloadUrl: '/api/releases/VoidDrop.apk',
            githubUrl: apk.asset.browser_download_url,
          }
        : null,
      exe: exe
        ? {
            tagName: exe.tagName,
            name: exe.asset.name,
            size: exe.asset.size,
            publishedAt: exe.publishedAt,
            downloadUrl: '/api/releases/VoidSync-Setup.exe',
            githubUrl: exe.asset.browser_download_url,
          }
        : null,
    });
  } catch (err) {
    return c.json(
      { ok: false, error: err instanceof Error ? err.message : 'Failed to query releases' },
      502
    );
  }
});

async function streamReleaseBinary(
  ext: '.apk' | '.exe',
  contentType: string,
  downloadName: string
): Promise<Response> {
  const releases = await fetchGitHubReleases();
  const match = findLatestReleaseAsset(releases, ext);
  if (!match) {
    return Response.json({ ok: false, error: `No ${ext} asset published yet` }, { status: 404 });
  }

  const upstream = await fetch(match.asset.browser_download_url, {
    redirect: 'follow',
    headers: { 'User-Agent': 'VoidDropzone-Worker/1.0' },
  });
  if (!upstream.ok || !upstream.body) {
    return Response.json(
      { ok: false, error: `Upstream asset fetch failed (${upstream.status})` },
      { status: 502 }
    );
  }

  const headers = new Headers();
  headers.set('Content-Type', contentType);
  headers.set('Content-Disposition', `attachment; filename="${downloadName}"`);
  headers.set('X-Content-Type-Options', 'nosniff');
  headers.set('Cache-Control', 'public, max-age=300');
  headers.set('Access-Control-Allow-Origin', '*');
  const len = upstream.headers.get('Content-Length') || String(match.asset.size);
  if (len) headers.set('Content-Length', len);

  return new Response(upstream.body, { status: 200, headers });
}

/**
 * Same-origin Android APK installer stream with proper `application/vnd.android.package-archive` MIME type.
 */
app.get('/api/releases/VoidDrop.apk', async () =>
  streamReleaseBinary('.apk', 'application/vnd.android.package-archive', 'VoidDrop.apk')
);

/**
 * Same-origin Windows installer stream.
 */
app.get('/api/releases/VoidSync-Setup.exe', async () =>
  streamReleaseBinary('.exe', 'application/vnd.microsoft.portable-executable', 'VoidSync-Setup.exe')
);

/**
 * POST /api/auth/register-device
 * Validates ACCESS_SECRET PIN, registers/updates a PC, Android, or Web device,
 * and returns a device-specific HS256 JWT.
 */
app.post('/api/auth/register-device', async (c) => {
  if (!c.env.ACCESS_SECRET) {
    return c.json({ ok: false, error: 'ACCESS_SECRET is not configured on Worker' }, 500);
  }

  let body: {
    pin?: string;
    accessSecret?: string;
    deviceId?: string;
    name?: string;
    deviceType?: DeviceType;
  };
  try {
    body = await c.req.json();
  } catch {
    return c.json({ ok: false, error: 'Invalid JSON body' }, 400);
  }

  const providedPin = String(body.pin ?? body.accessSecret ?? '');
  const pinValid = await timingSafeEqual(providedPin, c.env.ACCESS_SECRET);
  if (!pinValid) {
    return c.json({ ok: false, error: 'Invalid ACCESS_SECRET PIN' }, 401);
  }

  const deviceType: DeviceType =
    body.deviceType === 'pc' || body.deviceType === 'android' || body.deviceType === 'web'
      ? body.deviceType
      : 'pc';
  const name = (body.name || `${deviceType.toUpperCase()}-DEVICE`).trim().slice(0, 64);
  const deviceId =
    (body.deviceId || '').trim().replace(/[^a-zA-Z0-9._-]/g, '').slice(0, 64) ||
    `${deviceType}-${crypto.randomUUID().slice(0, 8)}`;

  const now = Date.now();
  const db = getDb(c.env);
  await db
    .prepare(
      `INSERT INTO devices (id, name, device_type, last_seen, is_active)
       VALUES (?, ?, ?, ?, 1)
       ON CONFLICT(id) DO UPDATE SET
         name = excluded.name,
         device_type = excluded.device_type,
         last_seen = excluded.last_seen,
         is_active = 1`
    )
    .bind(deviceId, name, deviceType, now)
    .run();

  const token = await signDeviceToken(deviceId, name, deviceType, getJwtSecret(c.env));
  c.executionCtx.waitUntil(broadcastEvent(c.env, { type: 'device_updated', deviceId }));

  return c.json({
    ok: true,
    token,
    device: {
      id: deviceId,
      name,
      device_type: deviceType,
      last_seen: now,
      is_active: 1,
    },
  });
});

/**
 * Signed Worker Multipart Part Upload (no Authorization header needed because
 * the query parameters carry a short-lived HMAC-SHA256 signature).
 */
app.put('/api/upload/multipart/part', async (c) => {
  const key = c.req.query('key') || '';
  const uploadId = c.req.query('uploadId') || '';
  const partNumber = Number(c.req.query('partNumber'));
  const exp = Number(c.req.query('exp'));
  const sig = c.req.query('sig') || '';

  if (!key || !uploadId || !Number.isInteger(partNumber) || partNumber < 1 || !sig) {
    return c.json({ ok: false, error: 'Missing signed multipart parameters' }, 400);
  }

  const valid = await verifySignedWorkerPartUrl(c.env, {
    key,
    uploadId,
    partNumber,
    expiresAtSec: exp,
    sig,
  });
  if (!valid) {
    return c.json({ ok: false, error: 'Invalid or expired upload signature' }, 403);
  }

  if (!c.req.raw.body) {
    return c.json({ ok: false, error: 'Empty part body' }, 400);
  }

  const multipart = c.env.VOID_BUCKET.resumeMultipartUpload(key, uploadId);
  const uploadedPart = await multipart.uploadPart(partNumber, c.req.raw.body);

  return c.json(
    {
      ok: true,
      partNumber: uploadedPart.partNumber,
      etag: uploadedPart.etag,
    },
    200,
    { ETag: uploadedPart.etag }
  );
});

/**
 * Signed GET stream/download endpoint supporting HTTP Range (206 Partial Content).
 */
app.get('/api/files/:id/raw', async (c) => {
  const fileId = c.req.param('id');
  const exp = Number(c.req.query('exp'));
  const sig = c.req.query('sig') || '';
  const asDownload = c.req.query('dl') === '1';

  const valid = await verifySignedStreamUrl(c.env, fileId, exp, sig);
  if (!valid) {
    return c.json({ ok: false, error: 'Invalid or expired stream signature' }, 403);
  }

  const db = getDb(c.env);
  const fileRow = await db
    .prepare('SELECT * FROM files WHERE id = ? AND deleted_at IS NULL')
    .bind(fileId)
    .first<FileRecord>();
  if (!fileRow) {
    return c.json({ ok: false, error: 'File not found or already purged' }, 404);
  }

  const rangeHeader = c.req.header('Range') ?? null;
  const parsedRange = parseRangeHeader(rangeHeader, fileRow.size_bytes);
  if (parsedRange === 'unsatisfiable') {
    return new Response(null, {
      status: 416,
      headers: {
        'Content-Range': `bytes */${fileRow.size_bytes}`,
        'Accept-Ranges': 'bytes',
      },
    });
  }

  const r2Object = parsedRange
    ? await c.env.VOID_BUCKET.get(fileRow.r2_key, {
        range: { offset: parsedRange.start, length: parsedRange.length },
      })
    : await c.env.VOID_BUCKET.get(fileRow.r2_key);

  if (!r2Object) {
    return c.json({ ok: false, error: 'R2 object missing' }, 404);
  }

  const headers = new Headers();
  r2Object.writeHttpMetadata(headers);
  if (!headers.get('Content-Type')) {
    headers.set('Content-Type', fileRow.mime_type || 'application/octet-stream');
  }
  headers.set('Accept-Ranges', 'bytes');
  headers.set('ETag', r2Object.httpEtag);
  headers.set('Cache-Control', 'private, max-age=300');
  headers.set('Content-Disposition', buildContentDisposition(fileRow.original_name, asDownload));

  if (parsedRange) {
    headers.set(
      'Content-Range',
      `bytes ${parsedRange.start}-${parsedRange.end}/${fileRow.size_bytes}`
    );
    headers.set('Content-Length', String(parsedRange.length));
    return new Response(r2Object.body, { status: 206, headers });
  }

  headers.set('Content-Length', String(r2Object.size));
  return new Response(r2Object.body, { status: 200, headers });
});

/**
 * WebSocket real-time event feed. Accepts JWT via `?token=...` or Authorization header.
 */
app.get('/api/events', async (c) => {
  const token =
    c.req.query('token') ||
    c.req.header('Authorization')?.replace(/^Bearer\s+/i, '') ||
    '';
  const payload = await verifyDeviceToken(token, getJwtSecret(c.env));
  if (!payload) {
    return c.json({ ok: false, error: 'Unauthorized' }, 401);
  }
  const stub = getPrimaryDbStub(c.env);
  const internalUrl = new URL('https://db.internal/ws');
  return stub.fetch(new Request(internalUrl.toString(), c.req.raw));
});

/**
 * JWT Authentication middleware for all remaining /api/* endpoints.
 */
app.use('/api/*', async (c, next) => {
  const authHeader = c.req.header('Authorization') || '';
  const match = authHeader.match(/^Bearer\s+(.+)$/i);
  const token = match?.[1]?.trim() || c.req.query('token') || '';
  if (!token) {
    return c.json({ ok: false, error: 'Missing Authorization Bearer token' }, 401);
  }
  const payload = await verifyDeviceToken(token, getJwtSecret(c.env));
  if (!payload) {
    return c.json({ ok: false, error: 'Invalid or expired device token' }, 401);
  }
  c.set('device', payload);
  await next();
});

app.get('/api/devices', async (c) => {
  const db = getDb(c.env);
  const rows = await db
    .prepare('SELECT id, name, device_type, last_seen, is_active FROM devices ORDER BY last_seen DESC')
    .all<DeviceRecord>();
  return c.json({ ok: true, devices: rows.results });
});

app.patch('/api/devices/:id', async (c) => {
  const id = c.req.param('id');
  const body = (await c.req.json()) as { is_active?: boolean | number; name?: string };
  const db = getDb(c.env);
  const existing = await db
    .prepare('SELECT * FROM devices WHERE id = ?')
    .bind(id)
    .first<DeviceRecord>();
  if (!existing) {
    return c.json({ ok: false, error: 'Device not found' }, 404);
  }

  const nextActive =
    body.is_active !== undefined ? (body.is_active ? 1 : 0) : existing.is_active;
  const nextName = body.name ? body.name.trim().slice(0, 64) : existing.name;
  await db
    .prepare('UPDATE devices SET is_active = ?, name = ? WHERE id = ?')
    .bind(nextActive, nextName, id)
    .run();

  c.executionCtx.waitUntil(broadcastEvent(c.env, { type: 'device_updated', deviceId: id }));
  return c.json({ ok: true });
});

app.delete('/api/devices/:id', async (c) => {
  const id = c.req.param('id');
  const db = getDb(c.env);
  await db.prepare('DELETE FROM sync_receipts WHERE device_id = ?').bind(id).run();
  await db.prepare('DELETE FROM devices WHERE id = ?').bind(id).run();
  c.executionCtx.waitUntil(broadcastEvent(c.env, { type: 'device_updated', deviceId: id }));
  return c.json({ ok: true });
});

/**
 * POST /api/upload/multipart/init
 * Creates an R2 multipart upload and returns signed 10MB chunk URLs
 * (AWS SigV4 R2 S3 Presigned URLs when S3 creds are set, or signed Worker streaming URLs).
 */
app.post('/api/upload/multipart/init', async (c) => {
  const device = c.get('device');
  const body = (await c.req.json()) as {
    fileName?: string;
    sizeBytes?: number;
    mimeType?: string;
    partSize?: number;
    partCount?: number;
  };

  const fileName = sanitizeFileName(body.fileName || 'dropzone-file');
  const sizeBytes = Math.max(0, Number(body.sizeBytes ?? 0));
  const mimeType = (body.mimeType || 'application/octet-stream').trim();
  const partSize = Math.max(
    5 * 1024 * 1024,
    Math.min(100 * 1024 * 1024, Number(body.partSize || DEFAULT_PART_SIZE))
  );
  const totalParts = Math.max(
    1,
    Number(body.partCount || Math.ceil(Math.max(1, sizeBytes) / partSize))
  );

  if (totalParts > 10000) {
    return c.json({ ok: false, error: 'Too many parts (max 10,000)' }, 400);
  }

  const fileId = crypto.randomUUID();
  const r2Key = `void/${new Date().toISOString().slice(0, 10)}/${fileId}/${fileName}`;
  const multipart = await c.env.VOID_BUCKET.createMultipartUpload(r2Key, {
    httpMetadata: { contentType: mimeType },
    customMetadata: {
      fileId,
      originDevice: device.sub,
    },
  });

  const originBase = getOriginBase(c);
  const useS3 = hasS3PresignCredentials(c.env);
  const expiresAtSec = Math.floor(Date.now() / 1000) + 3600 * 6; // 6h for large multi-GB uploads
  const parts: Array<{ partNumber: number; url: string }> = [];

  for (let partNumber = 1; partNumber <= totalParts; partNumber += 1) {
    if (useS3) {
      const url = await createS3PresignedUrl({
        accountId: c.env.CF_ACCOUNT_ID!,
        accessKeyId: c.env.R2_ACCESS_KEY_ID!,
        secretAccessKey: c.env.R2_SECRET_ACCESS_KEY!,
        bucketName: c.env.R2_BUCKET_NAME || 'void-dropzone-files',
        key: r2Key,
        method: 'PUT',
        expiresSeconds: 3600 * 6,
        queryParams: {
          partNumber: String(partNumber),
          uploadId: multipart.uploadId,
        },
      });
      parts.push({ partNumber, url });
    } else {
      const url = await createSignedWorkerPartUrl(c.env, originBase, {
        key: r2Key,
        uploadId: multipart.uploadId,
        partNumber,
        expiresAtSec,
      });
      parts.push({ partNumber, url });
    }
  }

  return c.json({
    ok: true,
    fileId,
    r2Key,
    uploadId: multipart.uploadId,
    partSize,
    totalParts,
    mode: useS3 ? 's3' : 'worker',
    parts,
  });
});

/**
 * POST /api/upload/multipart/complete
 * Finalizes the R2 multipart object and inserts metadata into D1/SQLite `files`.
 */
app.post('/api/upload/multipart/complete', async (c) => {
  const device = c.get('device');
  const body = (await c.req.json()) as {
    fileId: string;
    r2Key: string;
    uploadId: string;
    fileName?: string;
    sizeBytes?: number;
    mimeType?: string;
    noteText?: string | null;
    parts: Array<{ partNumber: number; etag: string }>;
  };

  if (!body.fileId || !body.r2Key || !body.uploadId || !Array.isArray(body.parts) || body.parts.length === 0) {
    return c.json({ ok: false, error: 'Missing required multipart completion fields' }, 400);
  }

  const sortedParts = [...body.parts]
    .sort((a, b) => a.partNumber - b.partNumber)
    .map((p) => ({
      partNumber: Number(p.partNumber),
      etag: String(p.etag).replace(/^"|"$/g, ''),
    }));

  const multipart = c.env.VOID_BUCKET.resumeMultipartUpload(body.r2Key, body.uploadId);
  const completedObj = await multipart.complete(sortedParts);

  const now = Date.now();
  const expiresAt = now + SEVEN_DAYS_MS;
  const fileName = sanitizeFileName(body.fileName || 'dropzone-file');
  const sizeBytes = Number(completedObj.size || body.sizeBytes || 0);
  const mimeType = (body.mimeType || 'application/octet-stream').trim();

  const db = getDb(c.env);
  await db
    .prepare(
      `INSERT INTO files (id, r2_key, original_name, size_bytes, mime_type, origin_device, note_text, created_at, expires_at, deleted_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)`
    )
    .bind(
      body.fileId,
      body.r2Key,
      fileName,
      sizeBytes,
      mimeType,
      device.sub,
      body.noteText ?? null,
      now,
      expiresAt
    )
    .run();

  // Origin PC already possesses the file locally; auto-record its receipt.
  if (device.deviceType === 'pc') {
    await db
      .prepare(
        `INSERT OR IGNORE INTO sync_receipts (file_id, device_id, synced_at)
         VALUES (?, ?, ?)`
      )
      .bind(body.fileId, device.sub, now)
      .run();
  }

  await db
    .prepare('UPDATE devices SET last_seen = ? WHERE id = ?')
    .bind(now, device.sub)
    .run();

  c.executionCtx.waitUntil(
    broadcastEvent(c.env, { type: 'file_created', fileId: body.fileId, deviceId: device.sub })
  );

  return c.json({
    ok: true,
    file: {
      id: body.fileId,
      r2_key: body.r2Key,
      original_name: fileName,
      size_bytes: sizeBytes,
      mime_type: mimeType,
      origin_device: device.sub,
      note_text: body.noteText ?? null,
      created_at: now,
      expires_at: expiresAt,
      deleted_at: null,
    },
  });
});

app.post('/api/upload/multipart/abort', async (c) => {
  const body = (await c.req.json()) as { r2Key?: string; uploadId?: string };
  if (!body.r2Key || !body.uploadId) {
    return c.json({ ok: false, error: 'Missing r2Key or uploadId' }, 400);
  }
  const multipart = c.env.VOID_BUCKET.resumeMultipartUpload(body.r2Key, body.uploadId);
  await multipart.abort();
  return c.json({ ok: true });
});

/**
 * POST /api/upload/quick
 * Convenience single-request upload for small screenshots (<10MB) and intercepted chat links/notes.
 */
app.post('/api/upload/quick', async (c) => {
  const device = c.get('device');
  const contentType = c.req.header('Content-Type') || '';
  const now = Date.now();
  const fileId = crypto.randomUUID();
  let fileName = sanitizeFileName(c.req.query('fileName') || `drop-${now}.bin`);
  let mimeType = c.req.query('mimeType') || 'application/octet-stream';
  let noteText: string | null = null;
  let bodyStream: ReadableStream | ArrayBuffer | string;
  let sizeBytes = 0;

  if (contentType.includes('application/json')) {
    const json = (await c.req.json()) as {
      fileName?: string;
      mimeType?: string;
      text?: string;
      noteText?: string;
    };
    const text = json.text ?? json.noteText ?? '';
    fileName = sanitizeFileName(json.fileName || `link-${now}.txt`);
    mimeType = json.mimeType || 'text/plain; charset=utf-8';
    noteText = text;
    const encoded = new TextEncoder().encode(text);
    sizeBytes = encoded.byteLength;
    bodyStream = encoded.buffer as ArrayBuffer;
  } else {
    if (!c.req.raw.body) {
      return c.json({ ok: false, error: 'Empty request body' }, 400);
    }
    const buf = await c.req.raw.arrayBuffer();
    sizeBytes = buf.byteLength;
    bodyStream = buf;
    mimeType = contentType || mimeType;
  }

  const r2Key = `void/${new Date().toISOString().slice(0, 10)}/${fileId}/${fileName}`;
  await c.env.VOID_BUCKET.put(r2Key, bodyStream, {
    httpMetadata: { contentType: mimeType },
    customMetadata: { fileId, originDevice: device.sub },
  });

  const expiresAt = now + SEVEN_DAYS_MS;
  const db = getDb(c.env);
  await db
    .prepare(
      `INSERT INTO files (id, r2_key, original_name, size_bytes, mime_type, origin_device, note_text, created_at, expires_at, deleted_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)`
    )
    .bind(fileId, r2Key, fileName, sizeBytes, mimeType, device.sub, noteText, now, expiresAt)
    .run();

  if (device.deviceType === 'pc') {
    await db
      .prepare('INSERT OR IGNORE INTO sync_receipts (file_id, device_id, synced_at) VALUES (?, ?, ?)')
      .bind(fileId, device.sub, now)
      .run();
  }

  c.executionCtx.waitUntil(
    broadcastEvent(c.env, { type: 'file_created', fileId, deviceId: device.sub })
  );

  return c.json({
    ok: true,
    file: {
      id: fileId,
      r2_key: r2Key,
      original_name: fileName,
      size_bytes: sizeBytes,
      mime_type: mimeType,
      origin_device: device.sub,
      note_text: noteText,
      created_at: now,
      expires_at: expiresAt,
      deleted_at: null,
    },
  });
});

app.get('/api/files', async (c) => {
  const db = getDb(c.env);
  const [filesRes, receiptsRes, activePcs] = await Promise.all([
    db
      .prepare(
        'SELECT * FROM files WHERE deleted_at IS NULL AND expires_at > ? ORDER BY created_at DESC LIMIT 200'
      )
      .bind(Date.now())
      .all<FileRecord>(),
    db.prepare('SELECT file_id, device_id, synced_at FROM sync_receipts').all<SyncReceiptRecord>(),
    listActivePcs(db),
  ]);

  const receiptMap = new Map<string, SyncReceiptRecord[]>();
  for (const r of receiptsRes.results) {
    const arr = receiptMap.get(r.file_id) || [];
    arr.push(r);
    receiptMap.set(r.file_id, arr);
  }

  const originBase = getOriginBase(c);
  const files = await Promise.all(
    filesRes.results.map(async (f) => {
      const signed = await createSignedStreamUrl(c.env, originBase, f.id, 3600, false);
      return {
        ...f,
        stream_url: signed.url,
        receipts: receiptMap.get(f.id) || [],
      };
    })
  );

  return c.json({
    ok: true,
    files,
    activePcs,
  });
});

app.delete('/api/files/:id', async (c) => {
  const fileId = c.req.param('id');
  const db = getDb(c.env);
  const fileRow = await db
    .prepare('SELECT id, r2_key, deleted_at FROM files WHERE id = ?')
    .bind(fileId)
    .first<Pick<FileRecord, 'id' | 'r2_key' | 'deleted_at'>>();
  if (!fileRow) {
    return c.json({ ok: false, error: 'File not found' }, 404);
  }
  if (fileRow.deleted_at === null) {
    await c.env.VOID_BUCKET.delete(fileRow.r2_key);
    await db
      .prepare('UPDATE files SET deleted_at = ? WHERE id = ?')
      .bind(Date.now(), fileId)
      .run();
  }
  c.executionCtx.waitUntil(broadcastEvent(c.env, { type: 'file_purged', fileId }));
  return c.json({ ok: true });
});

/**
 * GET /api/sync/pending
 * Called by PC `.exe` daemons; returns files where `file_id` is NOT in `sync_receipts`
 * for the requesting `device_id`.
 */
app.get('/api/sync/pending', async (c) => {
  const device = c.get('device');
  const deviceId = c.req.query('device_id') || device.sub;
  const now = Date.now();
  const db = getDb(c.env);

  await db
    .prepare('UPDATE devices SET last_seen = ? WHERE id = ?')
    .bind(now, deviceId)
    .run();

  const pendingRes = await db
    .prepare(
      `SELECT f.*
       FROM files f
       WHERE f.deleted_at IS NULL
         AND f.expires_at > ?
         AND NOT EXISTS (
           SELECT 1 FROM sync_receipts sr
           WHERE sr.file_id = f.id AND sr.device_id = ?
         )
       ORDER BY f.created_at ASC
       LIMIT 100`
    )
    .bind(now, deviceId)
    .all<FileRecord>();

  const originBase = getOriginBase(c);
  const pending = await Promise.all(
    pendingRes.results.map(async (f) => {
      const signed = await createSignedStreamUrl(c.env, originBase, f.id, 3600, true);
      return {
        ...f,
        download_url: signed.url,
        expires_in_seconds: 3600,
      };
    })
  );

  return c.json({
    ok: true,
    deviceId,
    pending,
  });
});

/**
 * POST /api/sync/ack
 * Marks a file as downloaded for the requesting PC and triggers immediate R2
 * deletion if all active PCs have synced it.
 */
app.post('/api/sync/ack', async (c) => {
  const device = c.get('device');
  const body = (await c.req.json()) as { fileId?: string; file_id?: string; deviceId?: string; device_id?: string };
  const fileId = body.fileId || body.file_id;
  const deviceId = body.deviceId || body.device_id || device.sub;
  if (!fileId) {
    return c.json({ ok: false, error: 'Missing fileId' }, 400);
  }

  const now = Date.now();
  const db = getDb(c.env);
  await db
    .prepare(
      `INSERT OR IGNORE INTO sync_receipts (file_id, device_id, synced_at)
       VALUES (?, ?, ?)`
    )
    .bind(fileId, deviceId, now)
    .run();

  await db
    .prepare('UPDATE devices SET last_seen = ? WHERE id = ?')
    .bind(now, deviceId)
    .run();

  const outcome = await checkAndCleanupFile(c.env, db, fileId);
  c.executionCtx.waitUntil(
    broadcastEvent(c.env, {
      type: outcome.purgedFromR2 ? 'file_purged' : 'file_synced',
      fileId,
      deviceId,
    })
  );

  return c.json({
    ok: true,
    acked: true,
    fileId,
    deviceId,
    ...outcome,
  });
});

/**
 * GET /api/files/:id/stream
 * Generates a 1-hour Signed GET URL supporting HTTP Range headers for zero-download playback.
 */
app.get('/api/files/:id/stream', async (c) => {
  const fileId = c.req.param('id');
  const asDownload = c.req.query('download') === '1';
  const db = getDb(c.env);
  const fileRow = await db
    .prepare('SELECT * FROM files WHERE id = ? AND deleted_at IS NULL')
    .bind(fileId)
    .first<FileRecord>();
  if (!fileRow) {
    return c.json({ ok: false, error: 'File not found or purged' }, 404);
  }

  if (hasS3PresignCredentials(c.env)) {
    const url = await createS3PresignedUrl({
      accountId: c.env.CF_ACCOUNT_ID!,
      accessKeyId: c.env.R2_ACCESS_KEY_ID!,
      secretAccessKey: c.env.R2_SECRET_ACCESS_KEY!,
      bucketName: c.env.R2_BUCKET_NAME || 'void-dropzone-files',
      key: fileRow.r2_key,
      method: 'GET',
      expiresSeconds: 3600,
    });
    return c.json({
      ok: true,
      url,
      mode: 's3',
      expiresInSeconds: 3600,
      file: fileRow,
    });
  }

  const originBase = getOriginBase(c);
  const signed = await createSignedStreamUrl(c.env, originBase, fileId, 3600, asDownload);
  return c.json({
    ok: true,
    url: signed.url,
    mode: 'worker',
    expiresInSeconds: 3600,
    expiresAt: signed.expiresAt,
    file: fileRow,
  });
});

export default {
  fetch: app.fetch,
  async scheduled(_event: ScheduledEvent, env: Bindings, _ctx: ExecutionContext): Promise<void> {
    const db = getDb(env);
    const purged = await purgeExpiredFiles(env, db);
    console.log(JSON.stringify({ level: 'info', event: 'cron_purge_completed', purged }));
  },
};
