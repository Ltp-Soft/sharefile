import type { Bindings } from './types';
import { getJwtSecret, signUrlMessage, verifyUrlMessage } from './auth';

const encoder = new TextEncoder();

export interface ParsedByteRange {
  start: number;
  end: number;
  length: number;
}

function toHex(buffer: ArrayBuffer | Uint8Array): string {
  const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
  let hex = '';
  for (let i = 0; i < bytes.length; i += 1) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex;
}

async function sha256Hex(data: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', encoder.encode(data));
  return toHex(digest);
}

async function hmacSha256(key: ArrayBuffer | Uint8Array, data: string): Promise<ArrayBuffer> {
  const cryptoKey = await crypto.subtle.importKey(
    'raw',
    key,
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign']
  );
  return crypto.subtle.sign('HMAC', cryptoKey, encoder.encode(data));
}

function encodeS3Path(key: string): string {
  return key
    .split('/')
    .map((segment) => encodeURIComponent(segment))
    .join('/');
}

function formatAmzDate(date: Date): { amzDate: string; dateStamp: string } {
  const iso = date.toISOString().replace(/[:-]|\.\d{3}/g, '');
  return {
    amzDate: iso,
    dateStamp: iso.slice(0, 8),
  };
}

export function hasS3PresignCredentials(env: Bindings): boolean {
  return Boolean(
    env.R2_ACCESS_KEY_ID &&
      env.R2_SECRET_ACCESS_KEY &&
      env.CF_ACCOUNT_ID &&
      env.R2_BUCKET_NAME
  );
}

/**
 * Generates an AWS Signature Version 4 presigned URL for Cloudflare R2 S3 API
 * when R2_ACCESS_KEY_ID / R2_SECRET_ACCESS_KEY / CF_ACCOUNT_ID are configured.
 */
export async function createS3PresignedUrl(options: {
  accountId: string;
  accessKeyId: string;
  secretAccessKey: string;
  bucketName: string;
  key: string;
  method: 'GET' | 'PUT';
  expiresSeconds: number;
  queryParams?: Record<string, string>;
}): Promise<string> {
  const host = `${options.accountId}.r2.cloudflarestorage.com`;
  const now = new Date();
  const { amzDate, dateStamp } = formatAmzDate(now);
  const region = 'auto';
  const service = 's3';
  const credentialScope = `${dateStamp}/${region}/${service}/aws4_request`;
  const canonicalUri = `/${encodeURIComponent(options.bucketName)}/${encodeS3Path(options.key)}`;

  const params: Record<string, string> = {
    'X-Amz-Algorithm': 'AWS4-HMAC-SHA256',
    'X-Amz-Credential': `${options.accessKeyId}/${credentialScope}`,
    'X-Amz-Date': amzDate,
    'X-Amz-Expires': String(Math.max(1, Math.min(604800, options.expiresSeconds))),
    'X-Amz-SignedHeaders': 'host',
    ...(options.queryParams || {}),
  };

  const canonicalQuery = Object.keys(params)
    .sort()
    .map((k) => `${encodeURIComponent(k)}=${encodeURIComponent(params[k])}`)
    .join('&');

  const canonicalRequest = [
    options.method,
    canonicalUri,
    canonicalQuery,
    `host:${host}\n`,
    'host',
    'UNSIGNED-PAYLOAD',
  ].join('\n');

  const stringToSign = [
    'AWS4-HMAC-SHA256',
    amzDate,
    credentialScope,
    await sha256Hex(canonicalRequest),
  ].join('\n');

  const kDate = await hmacSha256(encoder.encode(`AWS4${options.secretAccessKey}`), dateStamp);
  const kRegion = await hmacSha256(kDate, region);
  const kService = await hmacSha256(kRegion, service);
  const kSigning = await hmacSha256(kService, 'aws4_request');
  const signature = toHex(await hmacSha256(kSigning, stringToSign));

  return `https://${host}${canonicalUri}?${canonicalQuery}&X-Amz-Signature=${signature}`;
}

export async function createSignedWorkerPartUrl(
  env: Bindings,
  originBase: string,
  params: {
    key: string;
    uploadId: string;
    partNumber: number;
    expiresAtSec: number;
  }
): Promise<string> {
  const msg = `part:${params.key}:${params.uploadId}:${params.partNumber}:${params.expiresAtSec}`;
  const sig = await signUrlMessage(msg, getJwtSecret(env));
  const url = new URL('/api/upload/multipart/part', originBase);
  url.searchParams.set('key', params.key);
  url.searchParams.set('uploadId', params.uploadId);
  url.searchParams.set('partNumber', String(params.partNumber));
  url.searchParams.set('exp', String(params.expiresAtSec));
  url.searchParams.set('sig', sig);
  return url.toString();
}

export async function verifySignedWorkerPartUrl(
  env: Bindings,
  params: {
    key: string;
    uploadId: string;
    partNumber: number;
    expiresAtSec: number;
    sig: string;
  }
): Promise<boolean> {
  const nowSec = Math.floor(Date.now() / 1000);
  if (!Number.isFinite(params.expiresAtSec) || params.expiresAtSec < nowSec) {
    return false;
  }
  const msg = `part:${params.key}:${params.uploadId}:${params.partNumber}:${params.expiresAtSec}`;
  return verifyUrlMessage(msg, params.sig, getJwtSecret(env));
}

export async function createSignedStreamUrl(
  env: Bindings,
  originBase: string,
  fileId: string,
  ttlSeconds = 3600,
  download = false
): Promise<{ url: string; expiresAt: number }> {
  const expiresAtSec = Math.floor(Date.now() / 1000) + ttlSeconds;
  const msg = `raw:${fileId}:${expiresAtSec}`;
  const sig = await signUrlMessage(msg, getJwtSecret(env));
  const url = new URL(`/api/files/${encodeURIComponent(fileId)}/raw`, originBase);
  url.searchParams.set('exp', String(expiresAtSec));
  url.searchParams.set('sig', sig);
  if (download) {
    url.searchParams.set('dl', '1');
  }
  return { url: url.toString(), expiresAt: expiresAtSec * 1000 };
}

export async function verifySignedStreamUrl(
  env: Bindings,
  fileId: string,
  expiresAtSec: number,
  sig: string
): Promise<boolean> {
  const nowSec = Math.floor(Date.now() / 1000);
  if (!Number.isFinite(expiresAtSec) || expiresAtSec < nowSec) {
    return false;
  }
  const msg = `raw:${fileId}:${expiresAtSec}`;
  return verifyUrlMessage(msg, sig, getJwtSecret(env));
}

/**
 * Parses an HTTP Range header (e.g. `bytes=0-1023`, `bytes=1024-`, `bytes=-512`).
 */
export function parseRangeHeader(
  rangeHeader: string | null,
  totalSize: number
): ParsedByteRange | 'unsatisfiable' | null {
  if (!rangeHeader || !rangeHeader.startsWith('bytes=')) {
    return null;
  }
  if (totalSize <= 0) {
    return 'unsatisfiable';
  }
  const spec = rangeHeader.slice('bytes='.length).split(',')[0].trim();
  const dashIdx = spec.indexOf('-');
  if (dashIdx === -1) {
    return 'unsatisfiable';
  }

  const startStr = spec.slice(0, dashIdx).trim();
  const endStr = spec.slice(dashIdx + 1).trim();

  if (startStr === '' && endStr === '') {
    return 'unsatisfiable';
  }

  let start: number;
  let end: number;

  if (startStr === '') {
    const suffix = Number(endStr);
    if (!Number.isInteger(suffix) || suffix <= 0) {
      return 'unsatisfiable';
    }
    start = Math.max(0, totalSize - suffix);
    end = totalSize - 1;
  } else {
    start = Number(startStr);
    end = endStr === '' ? totalSize - 1 : Number(endStr);
    if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || start > end) {
      return 'unsatisfiable';
    }
    if (start >= totalSize) {
      return 'unsatisfiable';
    }
    end = Math.min(end, totalSize - 1);
  }

  return {
    start,
    end,
    length: end - start + 1,
  };
}

export function buildContentDisposition(fileName: string, asAttachment: boolean): string {
  const safeAscii = fileName.replace(/[^\x20-\x7E]/g, '_').replace(/["\\]/g, '_');
  const encoded = encodeURIComponent(fileName);
  const mode = asAttachment ? 'attachment' : 'inline';
  return `${mode}; filename="${safeAscii}"; filename*=UTF-8''${encoded}`;
}
