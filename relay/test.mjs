import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import test from "node:test";
import { Room } from "./src/worker.js";

function fixture() {
  const secret = randomUUID();
  const tokenHash = createHash("sha256").update(secret).digest("hex");
  const values = new Map();
  const writes = [];
  const storage = {
    get: async key => structuredClone(values.get(key)),
    put: async (key, value) => {
      writes.push(key);
      values.set(key, structuredClone(value));
    },
    delete: async keys => keys.forEach(key => {
      writes.push(key);
      values.delete(key);
    }),
    setAlarm: async at => writes.push(at),
    deleteAll: async () => values.clear(),
  };
  let room = new Room({ storage });
  async function call(path, body, expectedStatus = 200) {
    const response = await room.fetch(new Request("https://local/r/" + tokenHash + "/" + path, {
      headers: { authorization: "Bearer " + secret },
      method: body ? "POST" : "GET",
      body: JSON.stringify(body),
    }));
    assert.equal(response.status, expectedStatus);
    return response.json();
  }
  async function send(body) {
    const response = await room.fetch(new Request("https://local/r/" + tokenHash + "/commands", {
      headers: { authorization: "Bearer " + secret }, method: "POST", body: JSON.stringify(body),
    }));
    return { status: response.status, ...await response.json() };
  }
  return { call, send, values, writes, alarm: () => room.alarm(), tokenHash, restart() { room = new Room({ storage }); } };
}

test("control batches stay intact and FIFO, legacy poll shape remains readable", async () => {
  const { call, tokenHash } = fixture();
  await call("register", { tokenHash });
  for (const names of [["state"], ["screenshot"], ["key"], ["state", "volume", "screenshot"],
                       ["click_xy"], ["media"], ["key"], ["type_text"], ["type_prime_grid"], ["ensure_text"]]) {
    await call("commands", { commands: names.map(cmd => ({ cmd })) });
  }
  const { commands } = await call("poll?wait=0");
  assert.deepEqual(commands.map(c => c.cmd.cmd),
    ["key", "state", "volume", "screenshot", "click_xy", "media", "key", "type_text", "type_prime_grid", "ensure_text",
     "state", "screenshot"]);
  assert.equal(commands[1].batch, commands[3].batch);
  assert.notEqual(commands[0].batch, commands[6].batch);
  assert.ok(commands.every(c => c.cmd.id === c.id && c.ts));
});

test("legacy migration, cold reads, overwrite and opt-in discard", async () => {
  const { call, values, writes, tokenHash, restart } = fixture();
  const ts = Date.now();
  const result = { id: "a", data: { base64: "x".repeat(100000) } };
  values.set("room", { tokenHash, lastSeen: ts, lastActivity: ts,
    queue: [{ ts, id: "b", cmd: { id: "b", cmd: "state" } }], results: { a: { ts, result } } });
  await call("status");
  assert.deepEqual((await call("results?ids=a")).results.a, result);
  assert.deepEqual(writes, []);
  assert.equal((await call("poll?wait=0")).commands[0].id, "b");
  const key = values.get("room").results.a.key;
  assert.deepEqual(values.get(key), result);
  assert.ok(JSON.stringify(values.get("room")).length < 1000);
  restart();
  writes.length = 0;
  await call("status");
  assert.deepEqual((await call("results?ids=a")).results.a, result);
  assert.deepEqual(writes, []);
  await call("commands", { cmd: "key" });
  assert.ok(!writes.includes(key));
  await call("result", { results: [{ id: "a", cmd: "wait" }] });
  assert.ok(!values.has(key));
  assert.equal((await call("results?ids=a")).results.a.cmd, "wait");
  await call("commands", { commands: [{ cmd: "screenshot" }], discardResult: "a" });
  assert.deepEqual((await call("results?ids=a")).pending, ["a"]);
});

test("offline input rejected, stale input expires", async () => {
  const { call, values, writes, tokenHash, restart } = fixture();
  await call("register", { tokenHash });
  writes.length = 0;
  const input = { commands: [{ cmd: "key" }], onlineOnly: true };
  await call("commands", input);
  assert.equal((await call("poll")).commands.length, 1);
  assert.deepEqual(writes.filter(key => key === "room"), ["room", "room"]);
  await call("commands", input);
  await call("commands", { cmd: "state" });
  const data = values.get("room");
  data.lastSeen = 0;
  for (const c of data.queue) c.ts -= 6000;
  restart();
  assert.deepEqual((await call("commands", input)).ids, []);
  assert.deepEqual((await call("poll?wait=0")).commands.map(c => c.cmd.cmd), ["state"]);
});

test("reused ids are refused while queued, in flight and answered", async () => {
  const { call, send, tokenHash, restart } = fixture();
  await call("register", { tokenHash });
  const batch = { commands: [{ id: "a", cmd: "key" }] };
  assert.equal((await send(batch)).status, 200);
  const refused = async body => {
    const answer = await send(body);
    assert.equal(answer.status, 409);
    assert.equal(answer.ok, false);
    assert.equal(answer.duplicate, true);
    assert.deepEqual(answer.duplicateIds, ["a"]);
  };
  await refused(batch); // queued
  assert.equal((await call("poll?wait=0")).commands.length, 1);
  restart();
  await refused(batch); // in flight
  await call("result", { results: [{ id: "a", cmd: "key", ok: true }] });
  await refused(batch); // answered
  await refused({ commands: [{ id: "new", cmd: "key" }, { id: "a", cmd: "key" }] });
  assert.equal((await call("status")).queued, 0);
  assert.equal((await call("results?ids=a")).results.a.ok, true);
  await call("commands", { discardResult: "a", cmd: "state" });
  await refused(batch); // discarded results stay used
  const twice = await send({ commands: [{ id: "x", cmd: "key" }, { id: "x", cmd: "key" }] });
  assert.equal(twice.status, 409);
});

test("ids expire, offline rejection does not use them", async () => {
  const { call, send, values, tokenHash, restart } = fixture();
  await call("register", { tokenHash });
  await send({ cmd: "key", id: "a" });
  await call("poll?wait=0");
  const data = values.get("room");
  data.seen = data.seen.map(([id, ts]) => [id, ts - 11 * 60 * 1000]);
  data.lastSeen = 0;
  restart();
  const input = { commands: [{ id: "a", cmd: "key" }], onlineOnly: true };
  assert.deepEqual((await send(input)).ids, []);
  await call("poll?wait=0");
  assert.deepEqual((await send(input)).ids, ["a"]);
});

test("legacy tombstone replaces the result without queueing or refusing", async () => {
  const { call, tokenHash } = fixture();
  await call("register", { tokenHash });
  await call("commands", { id: "shot", cmd: "screenshot" });
  await call("poll?wait=0");
  await call("result", { results: [{ id: "shot", data: { base64: "x".repeat(1000) } }] });
  await call("commands", { commands: [{ id: "shot", cmd: "wait", ms: 0 }, { id: "s", cmd: "state" }] });
  assert.deepEqual((await call("poll?wait=0")).commands.map(c => c.id), ["s"]);
  assert.equal((await call("results?ids=shot")).results.shot.data.base64, undefined);
});

test("skipped results answer the long poll; a duplicate never replaces the original", async () => {
  const { call, tokenHash } = fixture();
  await call("register", { tokenHash });
  await call("commands", { commands: ["a", "b", "c"].map(id => ({ id, cmd: "key" })) });
  await call("poll?wait=0");
  const waiting = call("results?ids=a,b,c&wait=5");
  await new Promise(resolve => setTimeout(resolve, 20));
  await call("result", { results: [{ id: "a", ok: false, error: "x" },
    { id: "b", ok: false, skipped: true }, { id: "c", ok: false, skipped: true }] });
  const done = await waiting;
  assert.deepEqual(done.pending, []);
  assert.equal(done.results.c.skipped, true);
  await call("result", { results: [{ id: "a", ok: false, duplicate: true }] });
  assert.equal((await call("results?ids=a")).results.a.error, "x");
});

test("idle polls keep presence in memory and throttle writes across restarts", async t => {
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  const { call, tokenHash, restart, writes, values } = fixture();
  await call("register", { tokenHash });
  writes.length = 0;
  for (let i = 1; i <= 10; i++) {
    now += 3000;
    if (i === 9) restart();
    assert.equal((await call("poll?wait=0")).retryAfterMs, 3000);
    const status = await call("status");
    assert.equal(status.lastSeen, now);
    assert.equal(status.deviceOnline, true);
    assert.equal(writes.filter(key => key === "room").length, Math.floor(i / 5));
    if (i < 5) assert.deepEqual(writes, []);
  }
  assert.equal(values.get("room").lastSeen, now);
  restart();
  now += 39999;
  assert.equal((await call("status")).deviceOnline, true);
  now++;
  assert.equal((await call("status")).deviceOnline, false);
});

test("alarms follow command, result and room expiration", async t => {
  const start = Date.now();
  let now = start;
  t.mock.method(Date, "now", () => now);
  const { call, tokenHash, alarm, values, writes } = fixture();
  await call("register", { tokenHash });
  const expiry = start + 30 * 86400000;
  assert.equal(writes.at(-1), expiry);
  await call("result", { id: "a" });
  assert.equal(writes.at(-1), start + 600000);
  await call("commands", { cmd: "state" });
  assert.equal(writes.at(-1), start + 300000);
  now += 300000;
  await alarm();
  assert.equal(values.get("room").queue.length, 0);
  assert.equal(writes.at(-1), start + 600000);
  now += 300000;
  await alarm();
  assert.equal(values.size, 1);
  assert.equal(writes.at(-1), expiry);
  now = expiry;
  writes.length = 0;
  await alarm();
  assert.equal(values.size, 0);
  assert.deepEqual(writes, []);
});

test("legacy poll returns immediately, throttles only empty repeats and delivers queued input", async t => {
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  t.mock.method(Room.prototype, "waitFor", () => assert.fail("poll must not wait"));
  const { call, tokenHash, writes } = fixture();
  await call("register", { tokenHash });
  writes.length = 0;
  const path = "poll?wait=25";
  assert.deepEqual(await call(path), { ok: true, commands: [], retryAfterMs: 3000 });
  now += 100;
  assert.equal((await call(path, undefined, 429)).retryAfterMs, 2900);
  assert.deepEqual(writes, []);
  await call("commands", { commands: [{ id: "a", cmd: "key" }], onlineOnly: true });
  assert.deepEqual((await call(path)).commands.map(c => c.id), ["a"]);
  assert.deepEqual((await call("poll?wait=0")).commands, []);
});

test("results return pending IDs after at most 10 seconds", async t => {
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  t.mock.method(Room.prototype, "waitFor", async (_, ms) => { now += ms; });
  const { call, tokenHash } = fixture();
  await call("register", { tokenHash });
  const start = now;
  assert.deepEqual((await call("results?ids=missing&wait=55")).pending, ["missing"]);
  assert.equal(now - start, 10000);
});
