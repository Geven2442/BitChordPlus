// Runs the real thing under `wrangler dev` and talks to it as a phone and as guests.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, before, test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";

const PORT = 8797;
const base = `http://127.0.0.1:${PORT}`;
const state = mkdtempSync(join(tmpdir(), "songroom-"));
let server;
let key;

async function start(...extra) {
  server = spawn("npx", ["wrangler", "dev", "--port", String(PORT), "--ip", "127.0.0.1", "--persist-to", state, "--show-interactive-dev-session=false", ...extra], {
    stdio: "ignore",
    detached: true,
    env: { ...process.env, WRANGLER_SEND_METRICS: "false", CI: "1" },
  });
  for (let i = 0; i < 120; i++) {
    if ((await fetch(`${base}/healthz`).catch(() => null))?.ok) return;
    await sleep(500);
  }
  throw new Error("wrangler dev did not start");
}

async function stop() {
  const gone = new Promise((resolve) => server.once("exit", resolve));
  process.kill(-server.pid, "SIGTERM");
  await gone;
  await sleep(500);
}

const call = async (path, options) => {
  const response = await fetch(base + path, options);
  const text = await response.text();
  return { status: response.status, text, headers: response.headers };
};
const post = (path, body = "{}", headers = {}) => call(path, { method: "POST", body, headers });
const claim = () => post("/claim", "", { "X-Claim": "1" });

/** Opens a room that answers every call with what it was asked. */
async function phone(code, given = key) {
  const ws = new WebSocket(`${base.replace("http", "ws")}/host`, { headers: { Authorization: `Bearer ${given}` } });
  const closed = new Promise((resolve) => {
    ws.addEventListener("close", (e) => resolve(e.code), { once: true });
    ws.addEventListener("error", () => resolve(0), { once: true }); // turned away before it opened
  });
  const ready = new Promise((resolve) =>
    ws.addEventListener("message", ({ data }) => {
      const ask = JSON.parse(data);
      if (ask.ready) return resolve(true);
      if (ask.query?.q === "silent") return;
      if (ask.query?.q === "odd") return ws.send(JSON.stringify({ id: ask.id, status: 200, body: "<b>" }));
      ws.send(JSON.stringify({ id: ask.id, status: 200, body: JSON.stringify({ ...ask, id: undefined }) }));
    }),
  );
  ws.addEventListener("open", () => ws.send(JSON.stringify({ code, page: `<title>${code}</title>` })));
  const ok = await Promise.race([ready, closed.then(() => false)]);
  return { ws, closed, ok };
}

async function eventually(check) {
  for (let i = 0; i < 60; i++) {
    if (await check()) return;
    await sleep(50);
  }
  assert.fail("never happened");
}

before(() => start());
after(() => stop());

test("nobody can open a room before it has an owner, and only the first gets the key", async () => {
  assert.equal((await phone("roomaaaa", "anything-at-all-anything")).ok, false);
  assert.match((await call("/setup")).text, /claimed=false.*/);
  assert.match((await call("/setup")).text, /<svg/);
  assert.equal((await post("/claim")).status, 405); // what another website's form could send
  const both = await Promise.all([claim(), claim(), claim()]);
  assert.deepEqual(both.map((a) => a.status).sort(), [200, 409, 409]);
  key = JSON.parse(both.find((a) => a.status === 200).text).key;
  assert.match(key, /^[0-9a-f]{48}$/);
  const page = await call("/setup");
  assert.match(page.text, /claimed=true/);
  assert.ok(!page.text.includes(key));
  assert.equal((await phone("roomaaaa", `${key}x`)).ok, false);
});

test("guests reach their room and nothing else", async () => {
  const a = await phone("roomaaaa");
  const b = await phone("roombbbb");
  assert.ok(a.ok && b.ok);
  const page = await call("/r/roomaaaa");
  assert.equal(page.text, "<title>roomaaaa</title>");
  assert.match(page.headers.get("content-security-policy"), /default-src 'none'/);
  const asked = await call("/r/roomaaaa/search?q=" + encodeURIComponent("怪獸 & x") + "&x=1", {
    headers: { "X-Room-Token": "abcdefgh1234", "X-Room-Device": "0123456789abcdef" },
  });
  assert.deepEqual(JSON.parse(asked.text), { call: "search", from: "d:0123456789abcdef", token: "abcdefgh1234", query: { q: "怪獸 & x" } });
  const joined = JSON.parse((await post("/r/roomaaaa/join", '{"name":"小明"}', { "X-Room-Token": '"}{', "X-Room-Device": "no" })).text);
  assert.equal(joined.body, '{"name":"小明"}');
  assert.equal(joined.token, undefined);

  assert.equal((await post("/r/roomaaaa/add", "x".repeat(8193))).status, 400);
  assert.equal((await call("/r/roomaaaa/add")).status, 405);
  assert.equal((await call("/r/roomaaaa/constructor")).status, 404);
  assert.equal((await call("/r/roomaaaa/search?q=odd")).status, 502);
  assert.equal((await call("/r/nosuchrm/state")).text, '{"error":"gone"}');
  assert.match((await call("/r/nosuchrm")).text, /away=false/);
  assert.equal((await call("/elsewhere")).status, 404);
  assert.equal((await call("/", { redirect: "manual" })).status, 302);
  a.ws.close();
  b.ws.close();
});

test("a phone that drops off keeps its room, and a goodbye ends it at once", async () => {
  const first = await phone("roomcccc");
  first.ws.close();
  await eventually(async () => (await call("/r/roomcccc/state")).status === 503);
  assert.equal((await call("/r/roomcccc")).text, "<title>roomcccc</title>");
  const second = await phone("roomcccc");
  const third = await phone("roomcccc"); // back before the old one was noticed
  assert.equal(await second.closed, 1000);
  assert.equal((await call("/r/roomcccc/state")).status, 200);
  third.ws.send('{"bye":true}');
  await eventually(async () => (await call("/r/roomcccc/state")).status === 404);
});

test("a phone that doesn't answer holds nobody else up", async () => {
  const p = await phone("roomdddd");
  const silent = call("/r/roomdddd/search?q=silent");
  assert.equal((await call("/r/roomdddd/state")).status, 200);
  await sleep(200);
  p.ws.close();
  assert.equal((await silent).status, 503);
});

test("five rooms at most, and one whose phone left makes way", async () => {
  const open = [];
  for (let i = 0; i < 5; i++) open.push(await phone(`fullrm0${i}`));
  assert.ok(open.every((p) => p.ok));
  const sixth = await phone("fullrm09");
  assert.equal(sixth.ok, false);
  assert.equal(await sixth.closed, 4001);
  open[0].ws.close();
  await eventually(async () => (await call("/r/fullrm00/state")).status === 503);
  const seventh = await phone("fullrm09");
  assert.ok(seventh.ok);
  for (const p of [...open, seventh]) p.ws.close();
});

test("a restart keeps the owner; RESET makes room for a new one, once", async () => {
  await stop();
  await start();
  assert.equal((await claim()).status, 409);
  const p = await phone("roomeeee");
  assert.ok(p.ok);
  await stop();
  await start("--var", "RESET:1");
  assert.equal((await phone("roomeeee")).ok, false);
  const again = await claim();
  assert.equal(again.status, 200);
  await stop();
  await start("--var", "RESET:1");
  assert.equal((await claim()).status, 409);
  key = JSON.parse(again.text).key;
  assert.ok((await phone("roomeeee")).ok);
});

test("one address cannot flood it with names", async () => {
  await phone("roomffff");
  const answers = await Promise.all(Array.from({ length: 80 }, () => post("/r/roomffff/join")));
  assert.ok(answers.filter((a) => a.status === 429).length >= 25);
});
