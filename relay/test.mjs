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
    setAlarm: async () => writes.push("alarm"),
  };
  let room = new Room({ storage });
  async function call(path, body) {
    const response = await room.fetch(new Request("https://local/r/" + tokenHash + "/" + path, {
      headers: { authorization: "Bearer " + secret },
      method: body ? "POST" : "GET",
      body: JSON.stringify(body),
    }));
    assert.equal(response.status, 200);
    return response.json();
  }
  async function send(body) {
    const response = await room.fetch(new Request("https://local/r/" + tokenHash + "/commands", {
      headers: { authorization: "Bearer " + secret }, method: "POST", body: JSON.stringify(body),
    }));
    return { status: response.status, ...await response.json() };
  }
  return { call, send, values, writes, tokenHash, restart() { room = new Room({ storage }); } };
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

test("long poll writes once, offline input rejected, stale input expires", async () => {
  const { call, values, writes, tokenHash, restart } = fixture();
  await call("register", { tokenHash });
  writes.length = 0;
  const poll = call("poll?wait=2");
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(writes, []);
  const input = { commands: [{ cmd: "key" }], onlineOnly: true };
  await call("commands", input);
  assert.equal((await poll).commands.length, 1);
  assert.deepEqual(writes, ["room", "room"]);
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
