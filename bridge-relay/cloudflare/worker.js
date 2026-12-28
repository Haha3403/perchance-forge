// J2ME Bridge Relay — Cloudflare Worker + Durable Object edition.
// Protocol-identical to ../relay.mjs (Node): /heartbeat, /poll, /cmd, /result, /status.
// Auth: phone binds a room on FIRST heartbeat with {room, pass} (min 8 chars);
// relay stores only sha256(pass). Every later request carries the pass via
// header X-Bridge-Pass (preferred), body.pass, or ?pass=. Room bindings persist
// in DO storage; queues/results live in memory (lost on DO eviction, phone rebinds).
// One global DO instance holds all rooms, so poll/cmd/result always agree.

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "Content-Type, X-Bridge-Pass, X-Bridge-Room, Authorization",
  "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
  "Access-Control-Allow-Private-Network": "true",
  "Access-Control-Max-Age": "86400",
};

const RESULT_TTL_MS = 5 * 60 * 1000;

// GET /help -> this JSON guide (unauthenticated; contains no secrets).
// Any page/session can fetch it to learn the protocol without probing.
const HELP = {
  name: "J2ME Bridge Relay",
  version: 1,
  how: "Phone binds a room on its first POST /heartbeat {room, pass} (pass >= 8 chars, then locked to it). Page sends commands; the phone long-polls GET /poll, executes, and posts to POST /result. Pair code format: J2MEBRIDGE1|<relayUrl>|<room>|<pass>",
  auth: "Send the pass as header X-Bridge-Pass (preferred), or body.pass, or ?pass=. Wrong pass -> 403. Unbound room -> 409.",
  endpoints: {
    "POST /heartbeat": "body {room, pass, info} -> {ok:true}; first call binds the room pass",
    "GET /poll?room=&wait=25": "long-poll, wait max 30s -> {cmd:{id,type,...}|null}",
    "POST /cmd": "body {room, cmd:{id?,type,...}} + pass -> {id}",
    "POST /result": "body {room, id, ok, result?, error?} -> {ok:true}",
    "GET /result?room=&id=": "-> {pending:true} or {pending:false, ok, result, error}",
    "GET /status?room=": "-> {online, lastSeen, info, pendingCmds}",
    "GET /help": "this JSON guide",
  },
  commands: [
    { type: "ping", desc: "alias of status", fields: {}, result: "statusInfo" },
    { type: "status", desc: "phone + running game info", fields: {}, result: "{emuDir, running, runningGame, games[], sdk}" },
    { type: "screenshot", desc: "capture the running game screen", fields: { quality: "optional 10-95, default 80" }, result: "{mime, dataBase64, dataUrl} - show dataUrl directly as an image" },
    { type: "tap", desc: "tap on the game screen", fields: { x: "0..1 fraction of width, or px", y: "0..1 fraction of height, or px" }, result: "{tapped:true}" },
    { type: "swipe", desc: "swipe gesture on the game screen", fields: { x1: "start x", y1: "start y", x2: "end x", y2: "end y", durationMs: "optional 50-3000" }, result: "{swiped:true}" },
    { type: "key", desc: "send a keypad key to the game", fields: { key: "UP DOWN LEFT RIGHT OK SELECT FIRE ENTER BACK MENU VOL_UP VOL_DOWN CLEAR DEL SOFT_LEFT SOFT_RIGHT or 0-9 * #" }, result: "{key, keycode}" },
    { type: "list", desc: "list files in the emulator dir", fields: { path: "optional, default root" }, result: "{path, entries:[{name, dir, size, modified}]}" },
    { type: "read", desc: "read a file inside the emulator dir", fields: { path: "required", encoding: "text (default) or base64" }, result: "{path, size, encoding, content}" },
    { type: "write", desc: "write a file (whitelist dirs only; running game's dex is locked)", fields: { path: "required", content: "required", encoding: "text (default) or base64" }, result: "{path, size}" },
    { type: "delete", desc: "delete a file (whitelist dirs only)", fields: { path: "required" }, result: "{path, deleted}" },
    { type: "launch", desc: "launch a converted game", fields: { game: "folder name under converted/" }, result: "{launched}" },
    { type: "stop", desc: "stop the running game", fields: {}, result: "{stopped:true}" },
    { type: "term", desc: "run a shell command inside the emulator workspace; full:true uses the installed Termux userland (bash/apt/python)", fields: { cmd: "shell command, e.g. 'ls' or 'apt install python -y'", full: "optional boolean, use full Termux bash" }, result: "{ok, cmd, cwd, stdout, stderr, exitCode, truncated}" },
  ],
  errors: "Unknown command type -> ok:false, error 'unknown cmd type: X'.",
};
const FAIL_LIMIT = 10, FAIL_WINDOW_MS = 60_000, FAIL_BLOCK_MS = 60_000;
const MAX_BODY = 24 * 1024 * 1024;

export class RelayDO {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.rooms = new Map(); // name -> {passHash(array)|null, phone, queue[], results Map, waiters Set}
    this.fails = new Map(); // ip -> {count, windowStart, blockedUntil}
  }

  json(obj, status = 200) {
    return new Response(JSON.stringify(obj), {
      status,
      headers: { ...CORS, "Content-Type": "application/json; charset=utf-8" },
    });
  }

  async roomOf(name) {
    let r = this.rooms.get(name);
    if (r) return r;
    let passHash = null;
    try { passHash = await this.state.storage.get("pass:" + name); } catch (e) { /* fresh room */ }
    r = { passHash: passHash || null, phone: null, queue: [], results: new Map(), waiters: new Set(), createdAt: Date.now() };
    this.rooms.set(name, r);
    return r;
  }

  async sha(s) {
    const b = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(String(s)));
    return new Uint8Array(b);
  }

  async passOk(room, pass) {
    if (!pass || !room || !room.passHash) return false;
    const given = await this.sha(pass);
    const exp = room.passHash instanceof Uint8Array ? room.passHash : new Uint8Array(room.passHash);
    if (given.length !== exp.length) return false;
    let diff = 0;
    for (let i = 0; i < given.length; i++) diff |= given[i] ^ exp[i];
    return diff === 0;
  }

  noteFail(ip) {
    const now = Date.now(); let f = this.fails.get(ip);
    if (!f || now - f.windowStart > FAIL_WINDOW_MS) f = { count: 0, windowStart: now, blockedUntil: 0 };
    f.count++; if (f.count >= FAIL_LIMIT) f.blockedUntil = now + FAIL_BLOCK_MS;
    this.fails.set(ip, f);
  }
  isBlocked(ip) { const f = this.fails.get(ip); return !!(f && Date.now() < f.blockedUntil); }
  noteOk(ip) { this.fails.delete(ip); }

  prune(room) {
    const now = Date.now();
    for (const [id, res] of room.results) if (now - res.at > RESULT_TTL_MS) room.results.delete(id);
  }

  async requireAuth(room, pass, ip) {
    if (this.isBlocked(ip)) return this.json({ error: "too many failed auth attempts, retry later" }, 429);
    if (!room || !room.passHash) return this.json({ error: "room not bound yet: phone must heartbeat first with its pass" }, 409);
    if (!(await this.passOk(room, pass))) {
      this.noteFail(ip);
      return this.json({ error: "bad bridge password" }, 403);
    }
    this.noteOk(ip);
    return null;
  }

  async fetch(request) {
    const url = new URL(request.url);
    const route = url.pathname;
    const ip = request.headers.get("CF-Connecting-IP") || "";
    try {
      if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
      if (route === "/help" && request.method === "GET") return this.json(HELP);
      if (route === "/" && request.method === "GET") {
        return new Response(
          "J2ME Bridge Relay OK (Cloudflare). Phone long-polls /poll; Perchance page calls /cmd, /status, /result.\n",
          { status: 200, headers: { ...CORS, "Content-Type": "text/plain; charset=utf-8" } });
      }

      let body = {};
      if (request.method === "POST") {
        const text = await request.text();
        if (text.length > MAX_BODY) return this.json({ error: "body too large" }, 413);
        if (text) { try { body = JSON.parse(text); } catch (e) { body = {}; } }
      }
      const givenPass = String(request.headers.get("X-Bridge-Pass") || body.pass || url.searchParams.get("pass") || "");

      if (route === "/heartbeat" && request.method === "POST") {
        const roomName = String(body.room || "");
        if (!roomName || roomName.length > 80) return this.json({ error: "room required" }, 400);
        if (!givenPass || givenPass.length < 8) return this.json({ error: "pass required (min 8 chars) in bridge.json" }, 400);
        const room = await this.roomOf(roomName);
        this.prune(room);
        if (!room.passHash) { // first contact binds the room
          room.passHash = Array.from(await this.sha(givenPass));
          room.createdAt = Date.now();
          try { await this.state.storage.put("pass:" + roomName, room.passHash); } catch (e) { /* memory-only fallback */ }
        } else if (!(await this.passOk(room, givenPass))) {
          this.noteFail(ip);
          return this.json({ error: "bad bridge password (room already bound to a different pass)" }, 403);
        }
        this.noteOk(ip);
        room.phone = { info: body.info || {}, lastSeen: Date.now() };
        return this.json({ ok: true });
      }

      const roomLabel = String(url.searchParams.get("room") || body.room || "");
      if (!roomLabel) return this.json({ error: "room required" }, 400);
      const room = await this.roomOf(roomLabel);
      this.prune(room);
      const authErr = await this.requireAuth(room, givenPass, ip);
      if (authErr) return authErr;

      if (route === "/poll" && request.method === "GET") {
        const wait = Math.min(30, Math.max(0, Number(url.searchParams.get("wait") || 25)));
        if (room.queue.length) return this.json({ cmd: room.queue.shift() });
        const cmd = await new Promise((resolve) => {
          const wake = () => resolve(room.queue.length ? room.queue.shift() : null);
          room.waiters.add(wake);
          setTimeout(() => {
            room.waiters.delete(wake);
            resolve(room.queue.length ? room.queue.shift() : null);
          }, wait * 1000);
        });
        return this.json({ cmd });
      }

      if (route === "/cmd" && request.method === "POST") {
        const cmd = body.cmd;
        if (!cmd || typeof cmd !== "object" || !cmd.type) return this.json({ error: "cmd:{id?,type,...} required" }, 400);
        if (!cmd.id) cmd.id = crypto.randomUUID();
        room.queue.push(cmd);
        for (const w of [...room.waiters]) { room.waiters.delete(w); try { w(); } catch (e) { /* dead waiter */ } }
        return this.json({ id: cmd.id });
      }

      if (route === "/result" && request.method === "POST") {
        const { id, ok, result, error } = body;
        if (!id) return this.json({ error: "result id required" }, 400);
        room.results.set(String(id), { done: true, ok: !!ok, result: result ?? null, error: error ?? null, at: Date.now() });
        return this.json({ ok: true });
      }

      if (route === "/result" && request.method === "GET") {
        const id = String(url.searchParams.get("id") || "");
        const found = room.results.get(id);
        if (!found) return this.json({ pending: true });
        return this.json({ pending: false, ok: found.ok, result: found.result, error: found.error });
      }

      if (route === "/status" && request.method === "GET") {
        return this.json({
          online: !!room.phone && (Date.now() - room.phone.lastSeen < 40000),
          lastSeen: room.phone ? room.phone.lastSeen : null,
          info: room.phone ? room.phone.info : null,
          pendingCmds: room.queue.length,
        });
      }

      return this.json({ error: "unknown route" }, 404);
    } catch (e) {
      return this.json({ error: String((e && e.message) || e) }, 500);
    }
  }
}

export default {
  async fetch(req, env) {
    try {
      const id = env.RELAY.idFromName("global");
      return await env.RELAY.get(id).fetch(req);
    } catch (e) {
      return new Response(JSON.stringify({ error: String((e && e.message) || e) }), {
        status: 500, headers: { ...CORS, "Content-Type": "application/json" },
      });
    }
  },
};
