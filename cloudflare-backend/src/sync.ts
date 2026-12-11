import { DurableObject } from 'cloudflare:workers';
import type { Bindings, DeviceRecord, FileRecord } from './types';

export interface DbRunResult {
  success: boolean;
}

export interface DbAllResult<T> {
  results: T[];
  success: boolean;
}

export interface DbPreparedStatement {
  sql: string;
  params: unknown[];
  bind(...values: unknown[]): DbPreparedStatement;
  first<T = Record<string, unknown>>(colName?: string): Promise<T | null>;
  all<T = Record<string, unknown>>(): Promise<DbAllResult<T>>;
  run(): Promise<DbRunResult>;
}

export interface DbClient {
  prepare(sql: string): DbPreparedStatement;
  batch(statements: DbPreparedStatement[]): Promise<unknown[]>;
}

const SCHEMA_STATEMENTS = [
  `CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    device_type TEXT NOT NULL DEFAULT 'pc',
    last_seen INTEGER NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1
  )`,
  `CREATE TABLE IF NOT EXISTS files (
    id TEXT PRIMARY KEY,
    r2_key TEXT NOT NULL,
    original_name TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    mime_type TEXT NOT NULL,
    origin_device TEXT NOT NULL,
    note_text TEXT,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    deleted_at INTEGER
  )`,
  `CREATE TABLE IF NOT EXISTS sync_receipts (
    file_id TEXT NOT NULL,
    device_id TEXT NOT NULL,
    synced_at INTEGER NOT NULL,
    PRIMARY KEY (file_id, device_id)
  )`,
  `CREATE INDEX IF NOT EXISTS idx_files_created_at ON files(created_at DESC)`,
  `CREATE INDEX IF NOT EXISTS idx_files_expires_at ON files(expires_at)`,
  `CREATE INDEX IF NOT EXISTS idx_files_deleted_at ON files(deleted_at)`,
  `CREATE INDEX IF NOT EXISTS idx_sync_receipts_device ON sync_receipts(device_id)`,
];

/**
 * Durable Object SQLite database + WebSocket push coordinator.
 * Used automatically whenever a D1 `DB` binding is not attached, mirroring the
 * proven SmartX zero-dependency SQLite DO architecture.
 */
export class VoidDb extends DurableObject<Bindings> {
  constructor(ctx: DurableObjectState, env: Bindings) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      for (const stmt of SCHEMA_STATEMENTS) {
        this.ctx.storage.sql.exec(stmt);
      }
    });
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);

    if (url.pathname === '/ws') {
      if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket') {
        return new Response('Expected WebSocket upgrade', { status: 426 });
      }
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server);
      server.send(JSON.stringify({ type: 'connected', ts: Date.now() }));
      return new Response(null, { status: 101, webSocket: client });
    }

    if (url.pathname === '/broadcast' && request.method === 'POST') {
      const payload = await request.text();
      for (const ws of this.ctx.getWebSockets()) {
        try {
          ws.send(payload);
        } catch {
          try {
            ws.close(1011, 'Send failed');
          } catch {
            // ignore closed socket
          }
        }
      }
      return Response.json({ ok: true, clients: this.ctx.getWebSockets().length });
    }

    if (url.pathname === '/query' && request.method === 'POST') {
      const { sql, params = [], mode = 'all' } = (await request.json()) as {
        sql: string;
        params?: unknown[];
        mode?: 'all' | 'first' | 'run';
      };

      const cursor = this.ctx.storage.sql.exec<Record<string, SqlStorageValue>>(sql, ...params);
      if (mode === 'run') {
        cursor.toArray();
        return Response.json({ success: true });
      }
      const rows = cursor.toArray();
      if (mode === 'first') {
        return Response.json({ row: rows[0] ?? null, success: true });
      }
      return Response.json({ results: rows, success: true });
    }

    if (url.pathname === '/batch' && request.method === 'POST') {
      const { statements } = (await request.json()) as {
        statements: Array<{ sql: string; params?: unknown[] }>;
      };
      this.ctx.storage.transactionSync(() => {
        for (const item of statements) {
          this.ctx.storage.sql.exec(item.sql, ...(item.params || [])).toArray();
        }
      });
      return Response.json({ success: true });
    }

    return new Response('Not Found', { status: 404 });
  }

  webSocketMessage(ws: WebSocket, message: string | ArrayBuffer): void {
    if (typeof message === 'string' && message === 'ping') {
      ws.send(JSON.stringify({ type: 'pong', ts: Date.now() }));
    }
  }

  webSocketClose(ws: WebSocket, code: number, reason: string): void {
    try {
      ws.close(code, reason);
    } catch {
      // already closed
    }
  }
}

class DoPreparedStatement implements DbPreparedStatement {
  readonly sql: string;
  params: unknown[];
  private readonly stub: DurableObjectStub;

  constructor(stub: DurableObjectStub, sql: string, params: unknown[] = []) {
    this.stub = stub;
    this.sql = sql;
    this.params = params;
  }

  bind(...values: unknown[]): DbPreparedStatement {
    return new DoPreparedStatement(this.stub, this.sql, values);
  }

  async first<T = Record<string, unknown>>(colName?: string): Promise<T | null> {
    const res = await this.stub.fetch('https://db.internal/query', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sql: this.sql, params: this.params, mode: 'first' }),
    });
    const data = (await res.json()) as { row: Record<string, unknown> | null };
    if (!data.row) return null;
    if (colName) return (data.row[colName] as T) ?? null;
    return data.row as T;
  }

  async all<T = Record<string, unknown>>(): Promise<DbAllResult<T>> {
    const res = await this.stub.fetch('https://db.internal/query', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sql: this.sql, params: this.params, mode: 'all' }),
    });
    const data = (await res.json()) as { results: T[]; success: boolean };
    return { results: data.results || [], success: Boolean(data.success) };
  }

  async run(): Promise<DbRunResult> {
    const res = await this.stub.fetch('https://db.internal/query', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ sql: this.sql, params: this.params, mode: 'run' }),
    });
    const data = (await res.json()) as { success: boolean };
    return { success: Boolean(data.success) };
  }
}

export function getPrimaryDbStub(env: Bindings): DurableObjectStub {
  return env.VOID_DB.getByName('primary');
}

export function getDb(env: Bindings): DbClient {
  if (env.DB) {
    return env.DB as unknown as DbClient;
  }
  const stub = getPrimaryDbStub(env);
  return {
    prepare(sql: string) {
      return new DoPreparedStatement(stub, sql);
    },
    async batch(statements: DbPreparedStatement[]) {
      const payload = statements.map((s) => ({ sql: s.sql, params: s.params }));
      await stub.fetch('https://db.internal/batch', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ statements: payload }),
      });
      return statements.map(() => ({ success: true }));
    },
  };
}

export async function broadcastEvent(
  env: Bindings,
  event: { type: string; fileId?: string; deviceId?: string; ts?: number }
): Promise<void> {
  const stub = getPrimaryDbStub(env);
  await stub.fetch('https://db.internal/broadcast', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ ...event, ts: event.ts ?? Date.now() }),
  });
}

export interface CleanupOutcome {
  purgedFromR2: boolean;
  syncedPcCount: number;
  activePcCount: number;
}

/**
 * Smart Cleanup Rule:
 * Deletes a file from R2 immediately ONLY when every active PC device
 * (`device_type = 'pc' AND is_active = 1`) has recorded a sync_receipt.
 */
export async function checkAndCleanupFile(
  env: Bindings,
  db: DbClient,
  fileId: string
): Promise<CleanupOutcome> {
  const activePcRow = await db
    .prepare("SELECT COUNT(*) as c FROM devices WHERE device_type = 'pc' AND is_active = 1")
    .first<{ c: number }>();
  const activePcCount = Number(activePcRow?.c ?? 0);

  const syncedRow = await db
    .prepare(
      `SELECT COUNT(DISTINCT sr.device_id) as c
       FROM sync_receipts sr
       INNER JOIN devices d ON d.id = sr.device_id
       WHERE sr.file_id = ? AND d.device_type = 'pc' AND d.is_active = 1`
    )
    .bind(fileId)
    .first<{ c: number }>();
  const syncedPcCount = Number(syncedRow?.c ?? 0);

  if (activePcCount > 0 && syncedPcCount >= activePcCount) {
    const fileRow = await db
      .prepare('SELECT id, r2_key, deleted_at FROM files WHERE id = ?')
      .bind(fileId)
      .first<Pick<FileRecord, 'id' | 'r2_key' | 'deleted_at'>>();

    if (fileRow && fileRow.deleted_at === null) {
      await env.VOID_BUCKET.delete(fileRow.r2_key);
      await db
        .prepare('UPDATE files SET deleted_at = ? WHERE id = ?')
        .bind(Date.now(), fileId)
        .run();
      return { purgedFromR2: true, syncedPcCount, activePcCount };
    }
  }

  return { purgedFromR2: false, syncedPcCount, activePcCount };
}

export async function purgeExpiredFiles(env: Bindings, db: DbClient): Promise<number> {
  const now = Date.now();
  const expired = await db
    .prepare('SELECT id, r2_key FROM files WHERE expires_at <= ? AND deleted_at IS NULL LIMIT 100')
    .bind(now)
    .all<Pick<FileRecord, 'id' | 'r2_key'>>();

  let purged = 0;
  for (const row of expired.results) {
    try {
      await env.VOID_BUCKET.delete(row.r2_key);
      await db
        .prepare('UPDATE files SET deleted_at = ? WHERE id = ?')
        .bind(now, row.id)
        .run();
      purged += 1;
    } catch (err) {
      console.error(JSON.stringify({ level: 'error', msg: 'purgeExpiredFiles_item_failed', fileId: row.id, err: String(err) }));
    }
  }
  return purged;
}

export async function listActivePcs(db: DbClient): Promise<DeviceRecord[]> {
  const rows = await db
    .prepare("SELECT id, name, device_type, last_seen, is_active FROM devices WHERE device_type = 'pc' AND is_active = 1 ORDER BY name ASC")
    .all<DeviceRecord>();
  return rows.results;
}
