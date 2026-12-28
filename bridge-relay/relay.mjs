// J2ME Bridge Relay — zero-dependency Node (http). Phone long-polls OUT; page (Perchance) pushes commands.
// Auth model (read before exposing publicly):
//  - Phone binds a room on its FIRST heartbeat by sending {room, pass}; relay stores sha256(pass) only.
//  - If env BRIDGE_PASS is set, the binding pass must match it (recommended for any public tunnel).
//  - Every later request must carry the same pass: header X-Bridge-Pass (preferred), body.pass, or ?pass=.
//    Comparison is constant-time over the SHA-256 digests. Wrong pass -> 403 + per-IP failure rate-limit.
//  - Room names are NOT secrets by themselves, but treat them as private anyway; pass is the real lock.
// Run:  node relay.mjs            (PORT env, default 8787)
//       BRIDGE_PASS=... node relay.mjs   (strongly recommended behind Cloudflare Tunnel)
import http from 'node:http';
import crypto from 'node:crypto';
import { URL } from 'node:url';

const PORT = Number(process.env.PORT || 8787);
const ENV_PASS_HASH = process.env.BRIDGE_PASS ? sha256(process.env.BRIDGE_PASS) : null;
const MAX_BODY = 24 * 1024 * 1024; // screenshots travel as base64
const RESULT_TTL_MS = 5 * 60 * 1000;
const FAIL_LIMIT = 10, FAIL_WINDOW_MS = 60_000, FAIL_BLOCK_MS = 60_000;

function sha256(s) { return crypto.createHash('sha256').update(String(s), 'utf8').digest(); }
function passOk(room, pass) {
  if (!pass) return false;
  const given = sha256(pass);
  const expected = room?.passHash || ENV_PASS_HASH;
  if (!expected) return false;
  return given.length === expected.length && crypto.timingSafeEqual(given, expected);
}

// room -> { passHash, phone:{info,lastSeen}|null, queue:[], results:Map(id->{done,...}), waiters:Set<fn> }
const rooms = new Map();
const fails = new Map(); // ip -> {count, windowStart, blockedUntil}
function noteFail(ip) {
  const now = Date.now(); let f = fails.get(ip);
  if (!f || now - f.windowStart > FAIL_WINDOW_MS) f = { count: 0, windowStart: now, blockedUntil: 0 };
  f.count++; if (f.count >= FAIL_LIMIT) f.blockedUntil = now + FAIL_BLOCK_MS;
  fails.set(ip, f);
}
function isBlocked(ip) { const f = fails.get(ip); return f && Date.now() < f.blockedUntil; }
function noteOk(ip) { fails.delete(ip); }

function roomOf(name) {
  if (!rooms.has(name)) rooms.set(name, { passHash: null, phone: null, queue: [], results: new Map(), waiters: new Set() });
  return rooms.get(name);
}
function gc() {
  const now = Date.now();
  for (const [name, r] of rooms) {
    for (const [id, res] of r.results) if (now - res.at > RESULT_TTL_MS) r.results.delete(id);
    if (!r.phone && r.queue.length === 0 && r.results.size === 0 && now - (r.createdAt || now) > 3600e3) rooms.delete(name);
  }
}
setInterval(gc, 60_000).unref?.();

function sendJson(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': 'Content-Type, X-Bridge-Pass', 'Access-Control-Allow-Methods': 'GET,POST,OPTIONS' });
  res.end(body);
}
function readBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0; const chunks = [];
    req.on('data', c => { size += c.length; if (size > MAX_BODY) { reject(Object.assign(new Error('body too large'), { status: 413 })); req.destroy(); } else chunks.push(c); });
    req.on('end', () => {
      const text = Buffer.concat(chunks).toString('utf8');
      if (!text) return resolve({});
      try { resolve(JSON.parse(text)); } catch { resolve({}); }
    });
    req.on('error', reject);
  });
}
const givenPass = (req, body, url) => req.headers['x-bridge-pass'] || body?.pass || url.searchParams.get('pass') || '';

function requireAuth(req, res, room, pass) {
  if (isBlocked(req.socket.remoteAddress || '')) { sendJson(res, 429, { error: 'too many failed auth attempts, retry later' }); return false; }
  if (!room?.passHash) { sendJson(res, 409, { error: 'room not bound yet: phone must heartbeat first with its pass' }); return false; }
  if (!passOk(room, pass)) { noteFail(req.socket.remoteAddress || ''); sendJson(res, 403, { error: 'bad bridge password' }); return false; }
  noteOk(req.socket.remoteAddress || '');
  return true;
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://relay.local');
  const route = url.pathname;
  try {
    if (req.method === 'OPTIONS') { sendJson(res, 204, {}); return; }
    if (route === '/' && req.method === 'GET') {
      res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('J2ME Bridge Relay OK. Phone long-polls /poll; Perchance page calls /cmd, /status, /result.\n'); return;
    }

    if (route === '/heartbeat' && req.method === 'POST') {
      const body = await readBody(req);
      const roomName = String(body.room || '');
      if (!roomName || roomName.length > 80) return sendJson(res, 400, { error: 'room required' });
      const pass = givenPass(req, body, url);
      if (!pass || pass.length < 8) return sendJson(res, 400, { error: 'pass required (min 8 chars) in bridge.json' });
      const room = roomOf(roomName);
      if (!room.passHash) { // first contact binds the room
        if (ENV_PASS_HASH && !passOk(null, pass)) { noteFail(req.socket.remoteAddress || ''); return sendJson(res, 403, { error: 'pass does not match relay BRIDGE_PASS' }); }
        room.passHash = sha256(pass); room.createdAt = Date.now();
      } else if (!passOk(room, pass)) {
        noteFail(req.socket.remoteAddress || ''); return sendJson(res, 403, { error: 'bad bridge password (room already bound to a different pass)' });
      }
      noteOk(req.socket.remoteAddress || '');
      room.phone = { info: body.info || {}, lastSeen: Date.now() };
      return sendJson(res, 200, { ok: true });
    }

    const roomName = String(url.searchParams.get('room') || '');
    // Body is needed for /cmd and /result before we know the body.pass.
    let body = {};
    if (req.method === 'POST') body = await readBody(req);
    const room = roomName ? rooms.get(roomName) : (body.room ? rooms.get(String(body.room)) : null);
    const effectiveRoomName = roomName || String(body.room || '');
    if (!effectiveRoomName) return sendJson(res, 400, { error: 'room required' });
    const pass = givenPass(req, body, url);
    if (!requireAuth(req, res, room, pass)) return;

    if (route === '/poll' && req.method === 'GET') {
      const wait = Math.min(30, Math.max(0, Number(url.searchParams.get('wait') || 25)));
      const take = () => room.queue.length ? room.queue.shift() : null;
      const immediate = take();
      if (immediate) return sendJson(res, 200, { cmd: immediate });
      const deadline = Date.now() + wait * 1000;
      const waiter = () => { const c = take(); if (c || Date.now() >= deadline) { cleanup(); sendJson(res, 200, { cmd: c }); } };
      const cleanup = () => { room.waiters.delete(waiter); clearTimeout(timer); };
      const timer = setTimeout(waiter, wait * 1000); timer.unref?.();
      room.waiters.add(waiter);
      req.on('close', cleanup);
      return;
    }

    if (route === '/cmd' && req.method === 'POST') {
      const cmd = body.cmd;
      if (!cmd || typeof cmd !== 'object' || !cmd.type) return sendJson(res, 400, { error: 'cmd:{id?,type,...} required' });
      if (!cmd.id) cmd.id = crypto.randomUUID();
      room.queue.push(cmd);
      for (const w of [...room.waiters]) w();
      return sendJson(res, 200, { id: cmd.id });
    }

    if (route === '/result' && req.method === 'POST') {
      const { id, ok, result, error } = body;
      if (!id) return sendJson(res, 400, { error: 'result id required' });
      room.results.set(String(id), { done: true, ok: !!ok, result: result ?? null, error: error ?? null, at: Date.now() });
      return sendJson(res, 200, { ok: true });
    }

    if (route === '/result' && req.method === 'GET') {
      const id = String(url.searchParams.get('id') || '');
      const found = room.results.get(id);
      if (!found) return sendJson(res, 200, { pending: true });
      return sendJson(res, 200, { pending: false, ok: found.ok, result: found.result, error: found.error });
    }

    if (route === '/status' && req.method === 'GET') {
      return sendJson(res, 200, {
        online: !!room.phone && (Date.now() - room.phone.lastSeen < 40_000),
        lastSeen: room.phone?.lastSeen || null,
        info: room.phone?.info || null,
        pendingCmds: room.queue.length,
      });
    }

    return sendJson(res, 404, { error: 'unknown route' });
  } catch (e) {
    if (!res.headersSent) sendJson(res, e.status || 500, { error: String(e.message || e) });
  }
});
server.listen(PORT, () => console.log(`J2ME Bridge Relay on :${PORT} (BRIDGE_PASS ${ENV_PASS_HASH ? 'set' : 'NOT set — room binding trusts first phone heartbeat'})`));
