// Artha sync: one Durable Object holding end-to-end encrypted records. It never sees a sync key or plaintext.
import { DurableObject } from "cloudflare:workers";

const MAX_BODY_CHARS = 4_000_000;
const MAX_CHANGES = 500;
const MAX_DATA_CHARS = 1_500_000;
const PAGE_ROWS = 500;
const PAGE_CHARS = 2_000_000;
const KEY = /^[A-Za-z0-9_-]{43}$/;

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    if (pathname === "/" && request.method === "GET") return new Response("Artha sync is running.\n");
    if (pathname !== "/sync" || request.method !== "POST") return new Response("Not found", { status: 404 });
    const token = request.headers.get("authorization")?.replace(/^Bearer /, "") ?? "";
    if (!KEY.test(token)) return new Response("Missing sync key", { status: 401 });
    if (Number(request.headers.get("content-length")) > MAX_BODY_CHARS) return new Response("Too large", { status: 413 });
    const text = await request.text();
    if (text.length > MAX_BODY_CHARS) return new Response("Too large", { status: 413 });
    const body = parse(text);
    if (!body) return new Response("Bad request", { status: 400 });
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(token));
    const keyHash = [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
    const result = await env.HUB.get(env.HUB.idFromName("hub")).sync(keyHash, body);
    return result ? Response.json(result) : new Response("This hub belongs to another sync key", { status: 401 });
  },
};

function parse(text) {
  const integer = (n) => Number.isSafeInteger(n) && n >= 0;
  try {
    const { epoch = null, since, changes } = JSON.parse(text);
    const valid =
      (epoch === null || typeof epoch === "string") &&
      integer(since) &&
      Array.isArray(changes) &&
      changes.length <= MAX_CHANGES &&
      changes.every((c) => KEY.test(c?.id) && integer(c.ts) && typeof c.data === "string" && c.data.length <= MAX_DATA_CHARS);
    return valid ? { epoch, since, changes } : null;
  } catch {
    return null;
  }
}

export class Hub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec("CREATE TABLE IF NOT EXISTS hub (id INTEGER PRIMARY KEY, key_hash TEXT NOT NULL, epoch TEXT NOT NULL)");
    this.sql.exec(
      "CREATE TABLE IF NOT EXISTS records (id TEXT PRIMARY KEY, ts INTEGER NOT NULL, seq INTEGER NOT NULL UNIQUE, data TEXT NOT NULL) WITHOUT ROWID",
    );
  }

  /** Stores the newer of each pushed record and returns what changed after `since`. No awaits, so it is atomic. */
  sync(keyHash, { epoch, since, changes }) {
    let hub = this.sql.exec("SELECT key_hash, epoch FROM hub").toArray()[0];
    if (!hub) {
      // The first device to connect claims the hub.
      hub = { key_hash: keyHash, epoch: crypto.randomUUID() };
      this.sql.exec("INSERT INTO hub (id, key_hash, epoch) VALUES (1, ?, ?)", hub.key_hash, hub.epoch);
    }
    if (hub.key_hash !== keyHash) return null;
    // A device that remembers other storage must start over before it writes anything.
    if (epoch && epoch !== hub.epoch) return { epoch: hub.epoch, reset: true };

    const before = this.sql.exec("SELECT COALESCE(MAX(seq), 0) AS seq FROM records").one().seq;
    let head = before;
    const rejected = [];
    for (const { id, ts, data } of changes) {
      const old = this.sql.exec("SELECT ts, data FROM records WHERE id = ?", id).toArray()[0];
      if (old && old.ts >= ts) {
        rejected.push({ id, ts: old.ts, data: old.data });
        continue;
      }
      this.sql.exec(
        "INSERT INTO records (id, ts, seq, data) VALUES (?, ?, ?, ?) ON CONFLICT (id) DO UPDATE SET ts = excluded.ts, seq = excluded.seq, data = excluded.data",
        id, ts, ++head, data,
      );
    }

    // Records written by this request are past `before`, so a device is not sent its own changes back.
    const page = [];
    let size = 0;
    let cursor = since;
    let more = false;
    const rows = this.sql.exec(
      "SELECT id, ts, seq, data FROM records WHERE seq > ? AND seq <= ? ORDER BY seq LIMIT ?",
      since, before, PAGE_ROWS + 1,
    );
    for (const { id, ts, seq, data } of rows) {
      if (page.length === PAGE_ROWS || (page.length > 0 && size + data.length > PAGE_CHARS)) {
        more = true;
        break;
      }
      page.push({ id, ts, data });
      size += data.length;
      cursor = seq;
    }
    return { epoch: hub.epoch, cursor: more ? cursor : head, more, changes: page, rejected };
  }
}
