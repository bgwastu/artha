// Artha sync: one Durable Object holding end-to-end encrypted records.
// The web app in public/ is served as static assets and decrypts in the browser.
// Each linked device has its own token; the Worker keeps only token hashes, so a device can be logged out alone.
// The one exception to "never sees plaintext" is MCP, off until a device turns it on: its link carries the
// sync key, which is used to answer that request and is never stored.
import { DurableObject } from "cloudflare:workers";
import wasm from "../public/pkg/artha_wasm_bg.wasm";
import { Client, initSync } from "../public/pkg/artha_wasm.js";
import { answer } from "./mcp.js";

initSync({ module: wasm });

const MAX_BODY_CHARS = 4_000_000;
const MAX_CHANGES = 500;
const MAX_DATA_CHARS = 1_500_000;
const MAX_NAME_CHARS = 60;
const MAX_REPLY_CHARS = 2_000;
const MAX_MCP_CHARS = 100_000;
const PAGE_ROWS = 500;
const PAGE_CHARS = 2_000_000;
const PAIRING_MS = 5 * 60_000;
const KEY = /^[A-Za-z0-9_-]{43}$/;
const PAIRING = /^[A-Za-z0-9_-]{22}$/;
const HASH = /^[0-9a-f]{64}$/;
const DEVICE = /^[0-9a-f]{16}$/;
const NOT_LINKED = "This device isn't linked to this Worker";

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    const hub = env.HUB.get(env.HUB.idFromName("hub"));
    const [, route, id = ""] = pathname.split("/");

    // A new device waits here for its sealed answer; only the device that showed the code can open it.
    if (route === "pair" && request.method === "GET") {
      if (!PAIRING.test(id)) return reply("Not found", 404);
      const answer = await hub.collect(id);
      return answer ? json({ reply: answer }) : new Response(null, { status: 204, headers: NO_STORE });
    }

    if (route === "mcp" && id) return mcp(request, hub, id);

    const token = request.headers.get("authorization")?.replace(/^Bearer /, "") ?? "";
    if (!KEY.test(token)) return reply(NOT_LINKED, 401);
    const me = await sha256(token);
    if (Number(request.headers.get("content-length")) > MAX_BODY_CHARS) return reply("Too large", 413);

    let result;
    if (pathname === "/sync" && request.method === "POST") {
      const body = parse(await request.text());
      if (!body) return reply("Bad request", 400);
      result = await hub.sync(me, body);
    } else if (pathname === "/devices" && request.method === "GET") {
      result = await hub.devices(me);
    } else if (route === "devices" && request.method === "DELETE" && DEVICE.test(id)) {
      result = await hub.logOut(me, id);
    } else if (pathname === "/token" && request.method === "PUT") {
      const hash = replacement(await request.text());
      if (!hash) return reply("Bad request", 400);
      result = await hub.replaceToken(me, hash);
    } else if (pathname === "/mcp" && ["GET", "PUT", "DELETE"].includes(request.method)) {
      result = await hub.mcp(me, request.method);
    } else if (route === "pair" && request.method === "PUT" && PAIRING.test(id)) {
      const body = pairing(await request.text());
      if (!body) return reply("Bad request", 400);
      result = await hub.offer(me, id, body);
    } else {
      return reply("Not found", 404);
    }
    if (!result) return reply(NOT_LINKED, 401);
    return result.error ? reply(result.error, 409) : json(result);
  },
};

/** The MCP endpoint, `/mcp/<token>.<sync key>`. */
async function mcp(request, hub, link) {
  const [token, secret = "", ...rest] = link.split(".");
  if (rest.length || !KEY.test(token) || !KEY.test(secret)) return reply("Not found", 404);
  const origin = request.headers.get("origin");
  if (origin && origin !== new URL(request.url).origin) return reply("Forbidden", 403);
  if (request.method !== "POST") return reply("Method not allowed", 405);
  const body = Number(request.headers.get("content-length")) > MAX_MCP_CHARS ? null : await request.text();
  if (body === null || body.length > MAX_MCP_CHARS) return reply("Too large", 413);
  let message = null;
  try {
    message = JSON.parse(body);
  } catch {}
  const header = (name) => request.headers.get(name);
  const headers = { version: header("mcp-protocol-version"), method: header("mcp-method"), name: header("mcp-name") };
  const answered = await hub.ask(token, secret, message, headers);
  if (!answered) return reply("Not found", 404);
  const [status, result] = answered;
  return result ? Response.json(result, { status, headers: NO_STORE }) : new Response(null, { status, headers: NO_STORE });
}

const NO_STORE = { "cache-control": "no-store" };
const json = (body) => Response.json(body, { headers: NO_STORE });
const reply = (text, status) => new Response(text, { status, headers: NO_STORE });

async function sha256(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/** 32 random bytes as base64url, the shape of every token and key here. */
function randomKey() {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replace("=", "");
}

const name = (n) => typeof n === "string" && n.trim().length > 0 && n.length <= MAX_NAME_CHARS;

function parse(text) {
  if (text.length > MAX_BODY_CHARS) return null;
  const integer = (n) => Number.isSafeInteger(n) && n >= 0;
  try {
    const { epoch = null, since, changes, device = null } = JSON.parse(text);
    const valid =
      (epoch === null || typeof epoch === "string") &&
      (device === null || name(device)) &&
      integer(since) &&
      Array.isArray(changes) &&
      changes.length <= MAX_CHANGES &&
      changes.every((c) => KEY.test(c?.id) && integer(c.ts) && typeof c.data === "string" && c.data.length <= MAX_DATA_CHARS);
    return valid ? { epoch, since, changes, device: device?.trim() ?? null } : null;
  } catch {
    return null;
  }
}

function replacement(text) {
  try {
    const { hash } = JSON.parse(text);
    return HASH.test(hash) ? hash : null;
  } catch {
    return null;
  }
}

function pairing(text) {
  if (text.length > MAX_REPLY_CHARS * 2) return null;
  try {
    const { hash, name: device, reply: answer } = JSON.parse(text);
    const valid = HASH.test(hash) && name(device) && typeof answer === "string" && answer.length <= MAX_REPLY_CHARS;
    return valid ? { hash, name: device.trim(), reply: answer } : null;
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
    const upgrading = this.sql.exec("SELECT 1 FROM sqlite_master WHERE name = 'devices'").toArray().length === 0;
    this.sql.exec(
      "CREATE TABLE IF NOT EXISTS devices (hash TEXT PRIMARY KEY, name TEXT NOT NULL, added INTEGER NOT NULL, seen INTEGER) WITHOUT ROWID",
    );
    this.sql.exec("CREATE TABLE IF NOT EXISTS mcp (id INTEGER PRIMARY KEY, token TEXT NOT NULL)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS pairings (id TEXT PRIMARY KEY, reply TEXT NOT NULL, expires INTEGER NOT NULL) WITHOUT ROWID");
    // Before linked devices, every device shared the hub's one token; it stays valid as the first device.
    const hub = this.sql.exec("SELECT key_hash FROM hub").toArray()[0];
    if (upgrading && hub) this.sql.exec("INSERT INTO devices (hash, name, added, seen) VALUES (?1, 'Phone', ?2, ?2)", hub.key_hash, Date.now());
  }

  /** The device with this token hash, marked as seen now, or nothing. */
  device(hash, name = null) {
    const now = Date.now();
    return this.sql
      .exec("UPDATE devices SET seen = ?, name = COALESCE(?, name) WHERE hash = ? RETURNING hash", now, name, hash)
      .toArray()[0];
  }

  /** Writes each record that is newer than the stored one. Returns the newest seq before and after, and the newer stored ones. */
  keep(changes) {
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
    return { before, head, rejected };
  }

  /** Stores the newer of each pushed record and returns what changed after `since`. No awaits, so it is atomic. */
  sync(me, { epoch, since, changes, device }) {
    let hub = this.sql.exec("SELECT epoch FROM hub").toArray()[0];
    if (!hub) {
      // The first device to connect claims the hub; later ones are linked by a QR code.
      hub = { epoch: crypto.randomUUID() };
      this.sql.exec("INSERT INTO hub (id, key_hash, epoch) VALUES (1, ?, ?)", me, hub.epoch);
      this.sql.exec("INSERT INTO devices (hash, name, added) VALUES (?, ?, ?)", me, device ?? "Phone", Date.now());
    }
    if (!this.device(me, device)) return null;
    // A device that remembers other storage must start over before it writes anything.
    if (epoch && epoch !== hub.epoch) return { epoch: hub.epoch, reset: true };

    const { before, head, rejected } = this.keep(changes);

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

  devices(me) {
    if (!this.device(me)) return null;
    this.expire();
    const devices = this.sql
      .exec("SELECT hash, name, added, seen FROM devices ORDER BY added")
      .toArray()
      .map(({ hash, name, added, seen }) => ({ id: hash.slice(0, 16), name, added, seen, you: hash === me }));
    return { devices };
  }

  logOut(me, id) {
    if (!this.device(me)) return null;
    const count = this.sql.exec("SELECT COUNT(*) AS n FROM devices").one().n;
    const target = this.sql.exec("SELECT hash FROM devices WHERE substr(hash, 1, 16) = ?", id).toArray()[0];
    if (target && count === 1) return { error: "This is the only linked device. Turn off sync on it instead" };
    if (target) this.sql.exec("DELETE FROM devices WHERE hash = ?", target.hash);
    return { devices: this.devices(me)?.devices ?? [] };
  }

  /**
   * Moves a device to a token of its own. Phones from before linked devices use one derived from the sync key,
   * which every device can work out, so logging out another device would not lock it out.
   */
  replaceToken(me, hash) {
    if (!this.device(me)) return null;
    if (hash !== me && this.sql.exec("SELECT 1 FROM devices WHERE hash = ?", hash).toArray().length) return { error: "This token is taken" };
    this.sql.exec("UPDATE devices SET hash = ? WHERE hash = ?", hash, me);
    return { replaced: true };
  }

  /** Whether MCP is on, and the token in its link. "PUT" turns it on, "DELETE" off, ending the old link. */
  mcp(me, method) {
    if (!this.device(me)) return null;
    if (method === "DELETE") this.sql.exec("DELETE FROM mcp");
    if (method === "PUT") this.sql.exec("INSERT INTO mcp (id, token) VALUES (1, ?) ON CONFLICT (id) DO NOTHING", randomKey());
    const row = this.sql.exec("SELECT token FROM mcp").toArray()[0];
    return { enabled: Boolean(row), token: row?.token };
  }

  /** Answers one MCP message from a holder of the link, opening the data with its key for this request only. */
  ask(token, secret, message, headers) {
    if (!this.sql.exec("SELECT 1 FROM mcp WHERE token = ?", token).toArray().length) return null;
    let client;
    const receive = (changes) => client.receive(200, JSON.stringify({ epoch: "", cursor: 0, more: false, changes, rejected: [] }));
    const read = () => JSON.parse(client.records(Date.now()));
    // Each edit is [field, payment key or category name, value]. They reach the phone like any device's edits.
    const save = (edits) => {
      for (const [field, key, value] of edits) {
        const iv = crypto.getRandomValues(new Uint8Array(12));
        this.keep(JSON.parse(client.editRequest(field, key, value, Date.now(), iv)).changes);
        receive([]);
      }
      return read().records;
    };
    try {
      return answer(message, headers, () => {
        client = new Client(secret, "");
        receive(this.sql.exec("SELECT id, ts, data FROM records ORDER BY seq").toArray());
        const { records, categories, knowledge } = read();
        return { records, categories, knowledge, month: (month, type) => JSON.parse(client.month(month, type)), save };
      });
    } finally {
      client?.free();
    }
  }

  /** A linked device answers a QR code: it adds the new device's token hash and leaves the sealed key to collect. */
  offer(me, id, { hash, name, reply }) {
    if (!this.device(me)) return null;
    this.expire();
    if (this.sql.exec("SELECT 1 FROM pairings WHERE id = ?", id).toArray().length) return { error: "This code was already used" };
    if (this.sql.exec("SELECT 1 FROM devices WHERE hash = ?", hash).toArray().length) return { error: "This device is already linked" };
    const now = Date.now();
    this.sql.exec("INSERT INTO devices (hash, name, added) VALUES (?, ?, ?)", hash, name, now);
    this.sql.exec("INSERT INTO pairings (id, reply, expires) VALUES (?, ?, ?)", id, reply, now + PAIRING_MS);
    return { linked: true };
  }

  /** Hands the sealed answer over once. */
  collect(id) {
    this.expire();
    const row = this.sql.exec("DELETE FROM pairings WHERE id = ? RETURNING reply", id).toArray()[0];
    return row?.reply ?? null;
  }

  /** Drops answers nobody collected, and devices that were linked but never synced. */
  expire() {
    const now = Date.now();
    this.sql.exec("DELETE FROM pairings WHERE expires < ?", now);
    this.sql.exec("DELETE FROM devices WHERE seen IS NULL AND added < ?", now - PAIRING_MS);
  }
}
