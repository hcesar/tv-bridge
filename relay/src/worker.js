// TV Bridge relay — Cloudflare Worker + Durable Object por sala.
//
// A TV (app TV Bridge) gera roomId + token aleatórios e mostra
// https://tvbridge.gamecenter-hc.workers.dev/r/<roomId>#<token> num QR.
// O app registra só o SHA-256 do token aqui e faz consultas curtas de saída
// (a TV está na LAN; ninguém precisa abrir porta). O controlador
// (Pistache, com a URL que Henrique colar) posta comandos JSON com
// Authorization: Bearer <token> e lê os resultados. Comandos e
// resultados são transitórios e expiram; nada de token em log.

import qrcode from "qrcode-generator";

const COMMAND_TTL_MS = 5 * 60 * 1000;
const RESULT_TTL_MS = 10 * 60 * 1000;
// Ids are single-use for as long as a result may be kept.
const ID_TTL_MS = RESULT_TTL_MS;
const MAX_SEEN_IDS = 1000;
const LAST_SEEN_INTERVAL_MS = 15_000;
const POLL_INTERVAL_MS = 3000;
const ROOM_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const MAX_COMMAND_BODY = 256 * 1024;
const MAX_RESULT_BODY = 1536 * 1024;

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store" },
  });
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

// Old queue entries have no boundaries. Keep them together as one FIFO batch.
function prioritized(queue) {
  const batches = [];
  for (const entry of queue) {
    if (!batches.length || batches.at(-1)[0].batch !== entry.batch) batches.push([]);
    batches.at(-1).push(entry);
  }
  const priority = batch => batch.some(({ cmd }) => /^(key|volume|media|type_text|type_prime_grid|ensure_text|click_.*)$/.test(cmd.cmd));
  return batches.sort((a, b) => Number(priority(b)) - Number(priority(a))).flat();
}

export class Room {
  constructor(state) {
    this.state = state;
    this.removed = new Set();
    this.nextEmptyPollAt = 0;
    this.resultWaiters = new Set();
  }

  async load() {
    if (!this.data) {
      this.data = (await this.state.storage.get("room")) || null;
      this.savedLastSeen = this.data?.lastSeen ?? 0;
    }
    return this.data;
  }

  // Keep only a small index in room. Migrate legacy inline results on the
  // next mutation. Issue writes together under the Durable Object storage gate.
  async save() {
    const writes = [];
    for (const [id, entry] of Object.entries(this.data.results)) {
      if (!entry.result) continue;
      const key = "result:" + crypto.randomUUID();
      writes.push(this.state.storage.put(key, entry.result));
      this.data.results[id] = { ts: entry.ts, key };
    }
    const keys = [...this.removed];
    this.removed.clear();
    for (let i = 0; i < keys.length; i += 128) {
      writes.push(this.state.storage.delete(keys.slice(i, i + 128)));
    }
    writes.push(this.state.storage.put("room", this.data));
    // Schedule only actual expirations. Seen ids are pruned lazily on access.
    let next = this.data.lastActivity + ROOM_TTL_MS;
    for (const c of this.data.queue) next = Math.min(next, c.ts + (c.ttl ?? COMMAND_TTL_MS));
    for (const r of Object.values(this.data.results)) next = Math.min(next, r.ts + RESULT_TTL_MS);
    if (next !== this.alarmAt) writes.push(this.state.storage.setAlarm(next));
    const lastSeen = this.data.lastSeen;
    await Promise.all(writes);
    this.alarmAt = next;
    this.savedLastSeen = lastSeen;
  }

  forget(id) {
    const entry = this.data.results[id];
    if (entry?.key) this.removed.add(entry.key);
    delete this.data.results[id];
  }

  prune() {
    const now = Date.now();
    this.data.queue = this.data.queue.filter(c => now - c.ts < (c.ttl ?? COMMAND_TTL_MS));
    this.data.seen = (this.data.seen ?? []).filter(([, ts]) => now - ts < ID_TTL_MS);
    for (const [id, r] of Object.entries(this.data.results)) {
      if (now - r.ts >= RESULT_TTL_MS) this.forget(id);
    }
  }

  async alarm() {
    this.alarmAt = 0;
    const data = await this.load();
    if (!data) return;
    if (Date.now() - data.lastActivity >= ROOM_TTL_MS) {
      await this.state.storage.deleteAll();
      this.data = null;
      return;
    }
    this.prune();
    await this.save();
  }

  wake(set) {
    for (const resolve of set) resolve();
    set.clear();
  }

  waitFor(set, ms) {
    if (ms <= 0) return Promise.resolve();
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        set.delete(done);
        resolve();
      }, ms);
      const done = () => {
        clearTimeout(timer);
        resolve();
      };
      set.add(done);
    });
  }

  async authorized(request) {
    const data = await this.load();
    if (!data) return { error: json({ ok: false, error: "sala não registrada" }, 404) };
    const auth = request.headers.get("authorization") || "";
    const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
    if (!token || !timingSafeEqual(await sha256Hex(token), data.tokenHash)) {
      return { error: json({ ok: false, error: "token inválido" }, 401) };
    }
    return { data };
  }

  async fetch(request) {
    const url = new URL(request.url);
    const parts = url.pathname.split("/").filter(Boolean); // r, roomId, action
    const action = parts[2] || "";

    if (action === "register" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      const tokenHash = body && typeof body.tokenHash === "string" ? body.tokenHash : "";
      if (!/^[0-9a-f]{64}$/.test(tokenHash)) {
        return json({ ok: false, error: "tokenHash inválido" }, 400);
      }
      let data = await this.load();
      if (data && !timingSafeEqual(tokenHash, data.tokenHash)) {
        return json({ ok: false, error: "sala já registrada com outro token" }, 409);
      }
      if (!data) {
        data = this.data = {
          tokenHash,
          queue: [],
          results: {},
          lastSeen: 0,
          lastActivity: Date.now(),
          createdAt: Date.now(),
        };
      }
      data.lastSeen = Date.now();
      data.lastActivity = Date.now();
      await this.save();
      return json({ ok: true, registered: true });
    }

    const { data, error } = await this.authorized(request);
    if (error) return error;
    this.prune();
    data.lastActivity = Date.now();

    if (action === "poll" && request.method === "GET") {
      // Ignore wait even for legacy TVs. A 429 triggers their 3 s error backoff.
      const now = data.lastSeen = Date.now();
      if (!data.queue.length) {
        if (now < this.nextEmptyPollAt) {
          return json({ ok: false, retryAfterMs: this.nextEmptyPollAt - now }, 429);
        }
        this.nextEmptyPollAt = now + POLL_INTERVAL_MS;
        if (now - this.savedLastSeen >= LAST_SEEN_INTERVAL_MS) await this.save();
        return json({ ok: true, commands: [], retryAfterMs: POLL_INTERVAL_MS });
      }
      // After dispatch the TV immediately polls again, even within the interval.
      this.nextEmptyPollAt = 0;
      const commands = prioritized(data.queue.splice(0));
      for (const entry of commands) entry.relayQueueMs = now - entry.ts;
      await this.save();
      return json({ ok: true, commands });
    }

    if (action === "result" && request.method === "POST") {
      const text = await request.text();
      if (text.length > MAX_RESULT_BODY) return json({ ok: false, error: "resultado grande demais" }, 413);
      let body;
      try { body = JSON.parse(text); } catch { return json({ ok: false, error: "JSON inválido" }, 400); }
      const results = Array.isArray(body.results) ? body.results : [body];
      for (const r of results) {
        if (r && typeof r.id === "string") {
          // "Already executed" from the TV must not replace the original result.
          if (r.duplicate === true && Object.hasOwn(data.results, r.id)) continue;
          this.forget(r.id);
          Object.defineProperty(data.results, r.id, {
            value: { ts: Date.now(), result: r }, enumerable: true, configurable: true, writable: true,
          });
        }
      }
      data.lastSeen = Date.now();
      await this.save();
      this.wake(this.resultWaiters);
      return json({ ok: true, stored: results.length });
    }

    if (action === "commands" && request.method === "POST") {
      const text = await request.text();
      if (text.length > MAX_COMMAND_BODY) return json({ ok: false, error: "comando grande demais" }, 413);
      let body;
      try { body = JSON.parse(text); } catch { return json({ ok: false, error: "JSON inválido" }, 400); }
      const list = Array.isArray(body.commands) ? body.commands : [body];
      if (list.length === 0 || list.length > 50) {
        return json({ ok: false, error: "commands deve ter de 1 a 50 itens" }, 400);
      }
      const ids = [];
      const batch = crypto.randomUUID();
      const ts = Date.now();
      const entries = [];
      for (const cmd of list) {
        if (!cmd || typeof cmd !== "object" || typeof cmd.cmd !== "string") {
          return json({ ok: false, error: "cada comando precisa de {cmd: string}" }, 400);
        }
        const id = typeof cmd.id === "string" && cmd.id ? cmd.id : crypto.randomUUID();
        cmd.id = id;
        ids.push(id);
        entries.push({ id, cmd, ts, batch });
      }
      // A reused id would make GET /results hand out the old result as if it were
      // new. Refuse the whole batch: running only part of a sequence is worse.
      const known = new Set([...data.seen.map(([id]) => id),
        ...data.queue.map(c => c.id), ...Object.keys(data.results)]);
      // TV Remote before 1.3 reuses the id of a read screenshot on a no-op to
      // shrink its stored result. Answer that here instead of refusing it.
      const tombstone = e => known.has(e.id) && e.cmd.cmd === "wait" && e.cmd.ms === 0;
      const inBatch = new Set();
      const duplicateIds = new Set();
      for (const e of entries) {
        if (inBatch.has(e.id) || (known.has(e.id) && !tombstone(e))) duplicateIds.add(e.id);
        inBatch.add(e.id);
      }
      if (duplicateIds.size) {
        return json({
          ok: false,
          duplicate: true,
          duplicateIds: [...duplicateIds],
          error: "duplicate command id, nothing was queued: use new ids, "
            + "or GET /results for the earlier ones",
        }, 409);
      }
      const fresh = entries.filter(e => !tombstone(e));
      if (body.onlineOnly && ts - data.lastSeen >= 40000) {
        return json({ ok: true, ids: [], deviceOnline: false });
      }
      if (body.onlineOnly) {
        for (const entry of fresh) entry.ttl = 5000;
      }
      for (const { id } of entries.filter(tombstone)) {
        if (!Object.hasOwn(data.results, id)) continue;
        this.forget(id);
        Object.defineProperty(data.results, id, {
          value: { ts, result: { id, cmd: "wait", ok: true, duplicate: true, data: { waitedMs: 0 } } },
          enumerable: true, configurable: true, writable: true,
        });
      }
      if (typeof body.discardResult === "string") this.forget(body.discardResult);
      data.queue.push(...fresh);
      data.seen = [...data.seen, ...fresh.map(e => [e.id, ts])].slice(-MAX_SEEN_IDS);
      await this.save();
      return json({
        ok: true,
        canDiscard: true,
        ids,
        deviceOnline: Date.now() - data.lastSeen < 40000,
        lastSeen: data.lastSeen || null,
      });
    }

    if (action === "results" && request.method === "GET") {
      const ids = (url.searchParams.get("ids") || "").split(",").filter(Boolean);
      const wait = Math.min(10, Math.max(0, parseInt(url.searchParams.get("wait") || "0", 10) || 0));
      const deadline = Date.now() + wait * 1000;
      for (;;) {
        await this.load();
        this.prune();
        const pending = ids.filter((id) => !Object.hasOwn(this.data.results, id));
        if (pending.length === 0 || Date.now() >= deadline) {
          const results = Object.create(null);
          await Promise.all(ids.map(async id => {
            if (!Object.hasOwn(data.results, id)) return;
            const entry = data.results[id];
            results[id] = entry.result ?? await this.state.storage.get(entry.key);
          }));
          return json({
            ok: true,
            results,
            pending,
            deviceOnline: Date.now() - this.data.lastSeen < 40000,
            lastSeen: this.data.lastSeen || null,
          });
        }
        await this.waitFor(this.resultWaiters, Math.min(5000, deadline - Date.now()));
      }
    }

    if (action === "status" && request.method === "GET") {
      return json({
        ok: true,
        deviceOnline: Date.now() - data.lastSeen < 40000,
        lastSeen: data.lastSeen || null,
        queued: data.queue.length,
        createdAt: data.createdAt,
      });
    }

    return json({ ok: false, error: "rota desconhecida" }, 404);
  }
}

// ---------- QR em PNG (matriz da lib qrcode-generator, PNG mínimo) ----------

const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();

function crc32(bytes) {
  let c = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) c = CRC_TABLE[(c ^ bytes[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
  const out = new Uint8Array(12 + data.length);
  const view = new DataView(out.buffer);
  view.setUint32(0, data.length);
  out.set(new TextEncoder().encode(type), 4);
  out.set(data, 8);
  view.setUint32(8 + data.length, crc32(out.subarray(4, 8 + data.length)));
  return out;
}

async function qrPng(text) {
  const qr = qrcode(0, "M"); // typeNumber 0 = menor que cabe
  qr.addData(text);
  qr.make();
  const modules = qr.getModuleCount();
  const scale = 12;
  const margin = 4;
  const size = (modules + margin * 2) * scale;
  // scanlines RGB, filtro 0
  const raw = new Uint8Array(size * (1 + size * 3));
  let p = 0;
  for (let y = 0; y < size; y++) {
    raw[p++] = 0;
    const my = Math.floor(y / scale) - margin;
    for (let x = 0; x < size; x++) {
      const mx = Math.floor(x / scale) - margin;
      const dark =
        mx >= 0 && my >= 0 && mx < modules && my < modules && qr.isDark(my, mx);
      const v = dark ? 0 : 255;
      raw[p++] = v; raw[p++] = v; raw[p++] = v;
    }
  }
  const compressed = new Uint8Array(
    await new Response(
      new Blob([raw]).stream().pipeThrough(new CompressionStream("deflate"))
    ).arrayBuffer()
  );
  const ihdr = new Uint8Array(13);
  const ihdrView = new DataView(ihdr.buffer);
  ihdrView.setUint32(0, size);
  ihdrView.setUint32(4, size);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 2; // color type RGB
  const parts = [
    new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]),
    pngChunk("IHDR", ihdr),
    pngChunk("IDAT", compressed),
    pngChunk("IEND", new Uint8Array(0)),
  ];
  const png = new Uint8Array(parts.reduce((n, part) => n + part.length, 0));
  let offset = 0;
  for (const part of parts) { png.set(part, offset); offset += part.length; }
  return png;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const parts = url.pathname.split("/").filter(Boolean);

    if (url.pathname === "/" || url.pathname === "/health") {
      return json({ ok: true, service: "tvbridge-relay", version: 1 });
    }

    if (url.pathname === "/qr" && request.method === "GET") {
      const text = url.searchParams.get("text") || "";
      // Só QR de URL de sala deste relay (não vira gerador público de QR).
      if (!text.startsWith(url.origin + "/r/") || text.length > 300) {
        return json({ ok: false, error: "text deve ser uma URL /r/ deste relay" }, 400);
      }
      try {
        const png = await qrPng(text);
        return new Response(png, {
          headers: { "content-type": "image/png", "cache-control": "no-store" },
        });
      } catch (e) {
        return json({ ok: false, error: "falha ao gerar QR: " + e.message }, 500);
      }
    }

    if (parts[0] === "r" && parts.length === 3) {
      const roomId = parts[1];
      if (!/^[A-Za-z0-9_-]{16,64}$/.test(roomId)) {
        return json({ ok: false, error: "roomId inválido" }, 400);
      }
      const id = env.ROOMS.idFromName(roomId);
      return env.ROOMS.get(id).fetch(request);
    }

    return json({ ok: false, error: "rota desconhecida" }, 404);
  },
};
