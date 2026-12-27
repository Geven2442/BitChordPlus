// The 點歌房 relay on Cloudflare: the same thing ../relay.go does, for people
// without a machine, a domain or a router to forward a port on. The phone that
// plays connects out to it; guests open the room's page here and their few
// requests go down that one connection. It plays nothing and never talks to YouTube.
import { DurableObject } from "cloudflare:workers";
import qrcode from "qrcode-generator";
import closedPage from "./closed.html";
import setupPage from "./setup.html";

const MAX_ROOMS = 5;
const MAX_BODY = 8 * 1024; // what a guest may send
const MAX_PAGE = 256 * 1024; // the page a phone brings
const MAX_PENDING = 64; // guests' requests one phone may have open at once
const ANSWER_IN = 14_000; // the page itself gives up after 15 s
const KEEP_AWAY = 10 * 60_000; // how long a phone that dropped off keeps its room

const CODE = /^[a-z0-9]{8}$/;
const TOKEN = /^[a-z0-9]{8,64}$/;
const DEVICE = /^[a-z0-9]{16,40}$/;
const CALLS = { join: "POST", state: "GET", search: "GET", add: "POST", remove: "POST" };

export default {
  async fetch(request, env) {
    const { pathname, origin } = new URL(request.url);
    if (pathname === "/healthz") return json(200, { ok: true });
    if (pathname === "/") return Response.redirect(`${origin}/setup`, 302);
    if (!/^\/(host|setup|claim|r\/.+)$/.test(pathname)) return fail(404, "gone");
    return env.RELAY.get(env.RELAY.idFromName("relay")).fetch(request);
  },
};

/** The whole server: one object, since a handful of rooms is all it ever holds. */
export class Relay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    // Never the same number twice, also after this object was put to sleep: a
    // late answer must not reach somebody else's request.
    this.next = Date.now() * 1000;
    this.pending = new Map();
    this.all = new Limiter(200, 40);
    this.wrong = new Limiter(20, 0.1);
    this.joined = new Limiter(50, 0.2);
    ctx.blockConcurrencyWhile(() => this.resetIfAsked());
  }

  /** RESET, set to something new in the dashboard, makes the server ownerless again. */
  async resetIfAsked() {
    const asked = this.env.RESET || "";
    if (!asked || asked === (await this.ctx.storage.get("reset"))) return;
    await this.ctx.storage.put("reset", asked);
    await this.ctx.storage.delete("key");
    for (const ws of this.ctx.getWebSockets()) ws.close(1000, "reset");
  }

  async fetch(request) {
    const url = new URL(request.url);
    const from = addressOf(request);
    if (!this.all.allow(from)) return fail(429, "slow");
    if (url.pathname === "/host") return this.host(request, from);
    if (url.pathname === "/setup") return this.setup(request, url);
    if (url.pathname === "/claim") return this.claim(request);
    return this.guest(request, url, from);
  }

  // ---- Whose server this is --------------------------------------------------

  async setup(request, url) {
    if (request.method !== "GET") return fail(405, "bad");
    const claimed = Boolean(await this.ctx.storage.get("key"));
    const code = qrcode(0, "M");
    code.addData(`${url.origin}/setup`);
    code.make();
    return page(200, setupPage.replace("__CLAIMED__", String(claimed)).replace("__QR__", () => code.createSvgTag({ cellSize: 6, margin: 24, scalable: true })));
  }

  /** The first phone to ask gets the key, once; afterwards nobody can. */
  async claim(request) {
    // The header is one another website's page can't add without asking first.
    if (request.method !== "POST" || request.headers.get("X-Claim") !== "1") return fail(405, "bad");
    const key = [...crypto.getRandomValues(new Uint8Array(24))].map((b) => b.toString(16).padStart(2, "0")).join("");
    const kept = await sha256(key);
    return this.ctx.blockConcurrencyWhile(async () => {
      if (await this.ctx.storage.get("key")) return fail(409, "claimed");
      await this.ctx.storage.put("key", kept);
      return json(200, { key });
    });
  }

  // ---- The phone that plays --------------------------------------------------

  async host(request, from) {
    const given = await sha256((request.headers.get("Authorization") || "").replace(/^Bearer /, ""));
    const key = await this.ctx.storage.get("key");
    if (!key || given !== key) return this.wrong.allow(from) ? fail(401, "key") : fail(429, "slow");
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") return fail(426, "bad");
    const { 0: phone, 1: here } = new WebSocketPair();
    this.ctx.acceptWebSocket(here);
    return new Response(null, { status: 101, webSocket: phone });
  }

  async webSocketMessage(ws, text) {
    let said;
    try {
      said = JSON.parse(text);
    } catch {
      return ws.close(1003, "bad");
    }
    const line = ws.deserializeAttachment();
    if (!line) return this.arrive(ws, said);
    if (said.bye) {
      if (this.lineOf(line.code)?.id === line.id) await this.ctx.storage.delete(`room:${line.code}`);
      this.drop(line.id);
      return ws.close(1000, "bye");
    }
    const waiting = this.pending.get(said.id);
    if (waiting?.line === line.id) waiting.answer(said);
  }

  /** The first thing a phone says is its room: a code and the page guests get. */
  async arrive(ws, { code, page: html }) {
    if (typeof code !== "string" || !CODE.test(code) || typeof html !== "string" || !html || html.length > MAX_PAGE) return ws.close(1003, "bad");
    const rooms = await this.ctx.storage.list({ prefix: "room:" });
    const waiting = []; // rooms whose phone is away, the longest first
    for (const [name, room] of rooms) {
      if (name === `room:${code}` || this.lineOf(name.slice(5))) continue;
      if (Date.now() - room.left > KEEP_AWAY) {
        await this.ctx.storage.delete(name);
        rooms.delete(name);
      } else waiting.push([room.left, name]);
    }
    if (!rooms.has(`room:${code}`) && rooms.size >= MAX_ROOMS) {
      waiting.sort((a, b) => a[0] - b[0]);
      if (!waiting.length) return ws.close(4001, "full");
      await this.ctx.storage.delete(waiting[0][1]);
    }
    // The same phone, back before its old connection was noticed to be dead.
    const old = this.lineOf(code);
    ws.serializeAttachment({ code, id: crypto.randomUUID(), at: Date.now() });
    if (old) {
      this.drop(old.id);
      old.ws.close(1000, "replaced");
    }
    await this.ctx.storage.put(`room:${code}`, { page: html, left: Date.now() });
    ws.send(JSON.stringify({ ready: true }));
  }

  async webSocketClose(ws) {
    await this.left(ws);
  }

  async webSocketError(ws) {
    await this.left(ws);
  }

  async left(ws) {
    const line = ws.deserializeAttachment();
    if (!line) return;
    this.drop(line.id);
    const now = this.lineOf(line.code);
    if (now && now.id !== line.id) return;
    const room = await this.ctx.storage.get(`room:${line.code}`);
    if (room) await this.ctx.storage.put(`room:${line.code}`, { ...room, left: Date.now() });
  }

  /** The connection a room's phone is on, the newest if an old one still lingers. */
  lineOf(code) {
    let found;
    for (const ws of this.ctx.getWebSockets()) {
      if (ws.readyState !== WebSocket.OPEN) continue;
      const line = ws.deserializeAttachment();
      if (line?.code === code && (!found || line.at >= found.at)) found = { ...line, ws };
    }
    return found;
  }

  /** Whoever is waiting for an answer on this connection won't get one. */
  drop(id) {
    for (const waiting of this.pending.values()) if (waiting.line === id) waiting.answer(null);
  }

  ask(line, message) {
    const id = ++this.next;
    return new Promise((resolve) => {
      const late = setTimeout(() => answer(null), ANSWER_IN);
      const answer = (said) => {
        clearTimeout(late);
        this.pending.delete(id);
        resolve(said);
      };
      this.pending.set(id, { line: line.id, answer });
      try {
        line.ws.send(JSON.stringify({ id, ...message }));
      } catch {
        answer(null);
      }
    });
  }

  // ---- Guests ----------------------------------------------------------------

  async guest(request, url, from) {
    const [code, ...rest] = url.pathname.slice(3).split("/");
    const call = rest.join("/");
    const line = CODE.test(code) ? this.lineOf(code) : undefined;
    const room = CODE.test(code) && (!line || !call) ? await this.ctx.storage.get(`room:${code}`) : undefined;
    if (!line && !(room && Date.now() - room.left <= KEEP_AWAY)) {
      if (!this.wrong.allow(from)) return fail(429, "slow");
      // Somebody opening the link should read words.
      return call || request.method !== "GET" ? fail(404, "gone") : page(404, closedPage.replace("__AWAY__", "false"));
    }
    if (!call) return request.method !== "GET" ? fail(405, "bad") : room ? page(200, room.page) : page(503, closedPage.replace("__AWAY__", "true"));
    if (!Object.hasOwn(CALLS, call)) return fail(404, "bad");
    if (request.method !== CALLS[call]) return fail(405, "bad");
    if (call === "join" && !this.joined.allow(from)) return fail(429, "slow");
    if (!line) return fail(503, "away");

    const message = { call, from };
    // Everyone in one house comes from one address, so a device says which it is.
    const device = request.headers.get("X-Room-Device") || "";
    if (DEVICE.test(device)) message.from = `d:${device}`;
    const token = request.headers.get("X-Room-Token") || "";
    if (TOKEN.test(token)) message.token = token;
    for (const name of ["q", "v", "e"]) {
      const value = url.searchParams.get(name);
      if (value && value.length <= 600) (message.query ??= {})[name] = value;
    }
    if (request.method === "POST") {
      const length = Number(request.headers.get("Content-Length") || NaN);
      if (!(length >= 0 && length <= MAX_BODY)) return fail(400, "bad");
      message.body = await request.text();
    }
    if (this.pending.size >= MAX_PENDING) return fail(429, "slow");
    const said = await this.ask(line, message);
    if (!said) return fail(503, "away");
    if (!(said.status >= 200 && said.status <= 599) || !isJson(said.body)) return fail(502, "failed");
    return new Response(said.body, { status: said.status, headers: HEADERS });
  }
}

/** Gives each address a burst of requests, refilled as time passes. */
class Limiter {
  constructor(burst, perSecond) {
    this.burst = burst;
    this.perSecond = perSecond;
    this.known = new Map();
  }

  allow(address) {
    const now = Date.now();
    if (this.known.size >= 5_000) this.known.clear();
    const a = this.known.get(address) ?? { left: this.burst, at: now };
    a.left = Math.min(this.burst, a.left + ((now - a.at) / 1000) * this.perSecond);
    a.at = now;
    this.known.set(address, a);
    if (a.left < 1) return false;
    a.left -= 1;
    return true;
  }
}

// ---- Plumbing ----------------------------------------------------------------

const COMMON = {
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
  "Referrer-Policy": "no-referrer",
  "X-Robots-Tag": "noindex",
};
const HEADERS = { ...COMMON, "Content-Type": "application/json; charset=utf-8" };

const json = (status, value) => new Response(JSON.stringify(value), { status, headers: HEADERS });
const fail = (status, error) => json(status, { error });

const page = (status, html) =>
  new Response(html, {
    status,
    headers: {
      ...COMMON,
      "Content-Type": "text/html; charset=utf-8",
      "Content-Security-Policy":
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src https: data:; " +
        "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
    },
  });

function addressOf(request) {
  const ip = request.headers.get("CF-Connecting-IP") || "";
  // One IPv6 customer has a whole /64 to come from.
  if (!ip.includes(":")) return ip;
  const [head, tail] = ip.split("::");
  const parts = head ? head.split(":") : [];
  if (tail !== undefined) while (parts.length < 8 - (tail ? tail.split(":").length : 0)) parts.push("0");
  return parts.slice(0, 4).map((part) => part.replace(/^0+(?=.)/, "")).join(":") + "::/64";
}

async function sha256(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function isJson(text) {
  if (typeof text !== "string") return false;
  try {
    JSON.parse(text);
    return true;
  } catch {
    return false;
  }
}
