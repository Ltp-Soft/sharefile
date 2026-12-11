export type DeviceType = 'pc' | 'android' | 'web';

export interface Bindings {
  VOID_BUCKET: R2Bucket;
  VOID_DB: DurableObjectNamespace;
  DB?: D1Database;
  ENVIRONMENT: string;
  ALLOWED_ORIGINS: string;
  PUBLIC_API_BASE: string;
  R2_BUCKET_NAME: string;
  ACCESS_SECRET: string;
  JWT_SECRET?: string;
  R2_ACCESS_KEY_ID?: string;
  R2_SECRET_ACCESS_KEY?: string;
  CF_ACCOUNT_ID?: string;
}

export interface DeviceRecord {
  id: string;
  name: string;
  device_type: DeviceType;
  last_seen: number;
  is_active: number;
}

export interface FileRecord {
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
}

export interface SyncReceiptRecord {
  file_id: string;
  device_id: string;
  synced_at: number;
}

export interface DeviceTokenPayload {
  sub: string;
  name: string;
  deviceType: DeviceType;
  iat: number;
  exp: number;
}
