/*
 * BCC NAS: shows and downloads end-to-end encrypted files. The page asks the server for encrypted pieces only;
 * this worker decrypts them here in the browser and hands them out as normal URLs:
 *   /e2e/f/<id>/<name>[?dl=1]   file content (with Range for videos)
 *   /e2e/t/<id>/<size>[?tile]   preview picture (256 / 1024); tile = only makes a tile sharper that already shows the small one
 * The file keys come from the open NAS page (postMessage, raw bytes: Safari may fail to pass a CryptoKey to a worker);
 * they are never stored.
 * It keeps on this device: the previews, still encrypted (without the key nobody can open them; signing out deletes them),
 * and offline.html for the moment when the site is opened and the server does not answer. Nothing else.
 * It also shows the reminders of the calendar when no page is open (last part of this file).
 * Files of the locked folder: never on the disk (Cache-Control: no-store on every answer, the encrypted pieces are
 * fetched with cache: "no-store", its previews are not kept); the page clears this map when it locks the folder.
 */
const CHUNK = 4 * 1024 * 1024;
const TAG = 16;
const INLINE_OK = ["image/png", "image/jpeg", "image/gif", "image/webp", "image/avif", "image/bmp", "application/pdf"];
const TEXTLIKE = ["text/", "application/json", "application/xml", "application/javascript", "image/svg+xml"];
const SANDBOX = "sandbox; default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'";
const files = new Map();      // id -> {key, prefix, chunks, size, mime, name, locked}
const asking = new Map();     // page + id -> Promise of the same lookup (a grid asks for many previews at once)
/** A busy page (iPad decrypting a big library) may answer late: wait this long before giving up. */
const WAIT = 15000;
const enc = new TextEncoder();

/* the page for "server is off"; raise the number when offline.html or offline.js change */
const OFFLINE = "bcc-offline-1";
const OFFLINE_FILES = ["/offline.html", "/offline.js"];
/** The start page is tiny: if it is not there after this time, the server is off or the VPN is missing (the browser itself waits a minute). */
const PAGE_WAIT = 8000;

self.addEventListener("install", (e) => {
  self.skipWaiting();
  // Uploads go straight to the server. Otherwise Chromium hands every piece through this worker, which keeps the whole film in
  // memory. Other browsers do not know this; it must never stop the installation.
  try { e.addRoutes?.({ condition: { requestMethod: "PUT" }, source: "network" })?.catch(() => {}); } catch { /* as before */ }
  // decrypting files matters more: without this page everything else still works, so it must never stop the installation
  e.waitUntil(caches.open(OFFLINE).then((c) => c.addAll(OFFLINE_FILES.map((f) => new Request(f, { cache: "reload" })))).catch(() => {}));
});
self.addEventListener("activate", (e) => e.waitUntil(Promise.all([self.clients.claim(),
  caches.keys().then((all) => Promise.all(all.filter((n) => n.startsWith("bcc-offline-") && n !== OFFLINE).map((n) => caches.delete(n)))).catch(() => {})])));

/** Opening or reloading the site: from the server; if it does not answer, the page that says so and waits for it. */
async function openPage(req) {
  let t;
  try {
    return await Promise.race([fetch(req), new Promise((_, no) => { t = setTimeout(() => no(new Error("no answer")), PAGE_WAIT); })]);
  } catch {
    return (await caches.match("/offline.html").catch(() => null)) ?? Response.error();
  } finally { clearTimeout(t); }
}
/** The site itself, not pictures, files or frames inside of it. */
function isPage(req, path) { return req.mode === "navigate" && req.destination === "document" && !/^\/((api|e2e|updates)\/|licenses\.txt$)/.test(path); }

function info(id, clientId) {
  const known = files.get(id);
  if (known) return Promise.resolve(known);
  // per page: one that was just closed (reload) never answers, the new page must not wait for it
  const who = `${clientId} ${id}`;
  let p = asking.get(who);
  if (!p) {
    p = ask(id, clientId).finally(() => asking.delete(who));
    asking.set(who, p);
  }
  return p;
}

async function ask(id, clientId) {
  const all = await self.clients.matchAll({ type: "window" });
  const order = all.sort((a, b) => (b.id === clientId) - (a.id === clientId));
  for (const cl of order) {
    const got = await new Promise((resolve) => {
      const ch = new MessageChannel();
      const t = setTimeout(() => resolve(null), WAIT);
      ch.port1.onmessage = (m) => { clearTimeout(t); resolve(m.data); };
      cl.postMessage({ type: "bcc-e2e-need", id }, [ch.port2]);
    });
    if (got) {
      if (!got.key && got.raw) {
        try { got.key = await crypto.subtle.importKey("raw", got.raw, "AES-GCM", false, ["decrypt"]); } catch { continue; }
        delete got.raw;
      }
      if (!got.key) continue;
      files.set(id, got);
      if (files.size > 5000) files.delete(files.keys().next().value);
      return got;
    }
  }
  return null;
}

function nonce(prefix, n) {
  const b = new Uint8Array(12);
  b.set(prefix, 0);
  new DataView(b.buffer).setUint32(8, n);
  return b;
}

async function chunk(id, f, n) {
  // locked folder: the pieces stay out of the browser's HTTP cache too
  const r = await fetch(`/api/store/nodes/${id}/chunks/${n}`, { credentials: "same-origin", cache: f.locked ? "no-store" : "default" });
  if (!r.ok) throw new Error(`chunk ${n}: ${r.status}`);
  const pt = await crypto.subtle.decrypt(
    { name: "AES-GCM", iv: nonce(f.prefix, n), additionalData: enc.encode(`chunk:${f.src || id}:${n}:${n === f.chunks - 1 ? 1 : 0}`) },
    f.key, await r.arrayBuffer());
  return new Uint8Array(pt);
}

const fail = (status, text) => new Response(text, { status, headers: { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" } });

/** Pictures for viewing go out in one piece (like previews): Safari on iPad shows a broken picture for a streamed one. */
const WHOLE_MAX = 64 * 1024 * 1024;
function wholeFile(mime, range, dl, size) {
  return !dl && !range && mime.startsWith("image/") && size > 0 && size <= WHOLE_MAX;
}

async function serveFile(req, id, dl, clientId) {
  const f = await info(id, clientId);
  if (!f) return fail(404, "The file is not available. Please reload the page.");
  const mime = f.mime || "application/octet-stream";
  const headers = { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff", "Accept-Ranges": "bytes" };
  let inline = !dl;
  let media = mime;
  if (inline && (INLINE_OK.includes(mime) || mime.startsWith("video/") || mime.startsWith("audio/"))) media = mime;
  else if (inline && TEXTLIKE.some((p) => mime.startsWith(p))) media = "text/plain; charset=utf-8";
  else { inline = false; if (TEXTLIKE.some((p) => mime.startsWith(p)) || mime.includes("html")) media = "application/octet-stream"; }
  if (mime !== "application/pdf") headers["Content-Security-Policy"] = SANDBOX;
  headers["Content-Disposition"] = `${inline ? "inline" : "attachment"}; filename*=UTF-8''${encodeURIComponent(f.name)}`;
  headers["Content-Type"] = media;

  let from = 0, to = f.size - 1, status = 200;
  const range = req.headers.get("range");
  const m = range && /^bytes=(\d*)-(\d*)$/.exec(range.trim());
  if (m && f.size > 0) {
    if (m[1] === "") { from = Math.max(0, f.size - Number(m[2])); }
    else { from = Number(m[1]); if (m[2] !== "") to = Math.min(Number(m[2]), f.size - 1); }
    if (from > to || from >= f.size) return new Response(null, { status: 416, headers: { "Content-Range": `bytes */${f.size}`, "Cache-Control": "no-store" } });
    status = 206;
    headers["Content-Range"] = `bytes ${from}-${to}/${f.size}`;
  }
  headers["Content-Length"] = String(f.size ? to - from + 1 : 0);
  if (wholeFile(mime, range, dl, f.size)) {
    try {
      const parts = [];
      for (let n = 0; n < f.chunks; n++) parts.push(await chunk(id, f, n));
      return new Response(new Blob(parts, { type: media }), { status: 200, headers });
    } catch { return fail(502, "The photo could not be loaded."); }
  }
  let pos = from;
  const body = f.size === 0 ? null : new ReadableStream({
    async pull(ctl) {
      if (pos > to) { ctl.close(); return; }
      const n = Math.floor(pos / CHUNK);
      try {
        const b = await chunk(id, f, n);
        const off = pos - n * CHUNK;
        const len = Math.min(b.length - off, to - pos + 1);
        ctl.enqueue(b.subarray(off, off + len));
        pos += len;
        if (pos > to) ctl.close();
      } catch (e) { ctl.error(e); }
    },
  }, { highWaterMark: 1 });
  return new Response(body, { status, headers });
}

/*
 * Previews. A grid wants a hundred at once, but the server accepts 40 requests per second and blocks an address that keeps
 * going over that. So the ones wanted within a few milliseconds share one request, and each is handed out as soon as its
 * bytes have arrived. A browser does not keep the answers of such a request, so the worker does (see above).
 */
const GATHER = 12;                             // ms: a whole row of tiles asks at the same moment
const TOGETHER = { 256: 48, 1024: 8 };         // previews in one request (about 0.7 and 1 MB)
const AT_ONCE = 3;                             // requests running at the same time
const BURST = 60, RATE = 25;                   // requests at once and per second, well below what the server allows
const SILENT = 15000;                          // ms without a single byte: give up, the page asks again
const KEEP = { 256: 6000, 1024: 600 };         // previews on this device (about 90 and 70 MB)
const wanted = new Map();                      // size + id -> {id, size, rank, bytes: Promise, give, begun, gone}
const giveWay = new Set();                     // the running requests for tiles getting sharper: how to stop them
let running = 0, waking = 0, tokens = BURST, counted = Date.now();

/** The encrypted preview: Uint8Array, or the number of the error (404 = there is none). */
function fetchThumb(id, size, tile) {
  const k = `${size} ${id}`, rank = size === "256" ? 0 : tile ? 2 : 1;      // empty tiles, an opened photo, tiles getting sharper
  let w = wanted.get(k);
  if (w) {
    w.gone = false;
    // opened while its tile was getting sharper: not at the end of a request for eight, but now
    if (rank < w.rank) { w.rank = rank; if (w.begun) giveWay.forEach((stop) => stop()); next(); }
    return w.bytes;
  }
  w = { id, size, rank, begun: false };
  w.bytes = new Promise((give) => { w.give = give; });
  wanted.set(k, w);
  w.bytes.then(() => wanted.delete(k));
  next();
  return w.bytes;
}
/** The tile that wanted to get sharper is out of view. */
function gone(id) {
  const w = wanted.get(`1024 ${id}`);
  if (w?.rank !== 2) return;
  if (w.begun) w.gone = true; else w.give(503);
}

/**
 * The ones for the next request, all of the same kind, in the order they were asked for. Tiles get sharper only while
 * nothing else is on its way: on a slow line they would take most of it.
 */
function choose() {
  const open = [...wanted.values()].filter((w) => !w.begun), rank = Math.min(...open.map((w) => w.rank));
  if (rank === 2 && (running > giveWay.size || giveWay.size === 2)) return [];
  return open.filter((w) => w.rank === rank).slice(0, TOGETHER[rank ? 1024 : 256]);
}
/** Sends the next request when it is time for it. */
function next() {
  if (waking || running >= AT_ONCE || !choose().length) return;
  tokens = Math.min(BURST, tokens + ((Date.now() - counted) / 1000) * RATE);
  counted = Date.now();
  waking = setTimeout(() => {
    waking = 0;
    const part = choose();
    if (!part.length) return;
    for (const w of part) w.begun = true;
    // an opened photo or a new screen full of tiles; a few small ones get through beside them
    if (part[0].rank === 1 || (part[0].rank === 0 && part.length > 6)) giveWay.forEach((stop) => stop());
    tokens--; running++;
    request(part).finally(() => { running--; next(); });
    next();
  }, Math.max(GATHER, ((1 - tokens) / RATE) * 1000));
}

async function request(part) {
  const stop = new AbortController();
  let t, again = false;
  const makeRoom = () => { again = true; stop.abort(); };     // what has arrived stays, the rest is asked for again
  if (part[0].rank === 2) giveWay.add(makeRoom);
  const alive = () => { clearTimeout(t); t = setTimeout(() => stop.abort(), SILENT); };
  try {
    alive();
    const r = await fetch("/api/store/thumbs", { method: "POST", credentials: "same-origin", cache: "no-store", signal: stop.signal,
      headers: { "Content-Type": "application/json", "X-BCC-Request": "1" }, body: JSON.stringify({ size: part[0].size, ids: part.map((w) => w.id) }) });
    if (!r.ok) { for (const w of part) w.give(r.status); return; }
    // each: 4 bytes length, then the bytes; length 0 = there is none
    const from = r.body.getReader();
    let have = new Uint8Array(0);
    const take = async (n) => {
      while (have.length < n) {
        const { done, value } = await from.read();
        if (done) throw new Error("answer too short");
        alive();
        const more = new Uint8Array(have.length + value.length);
        more.set(have); more.set(value, have.length);
        have = more;
      }
      const out = have.slice(0, n);
      have = have.subarray(n);
      return out;
    };
    for (const w of part) {
      const len = new DataView((await take(4)).buffer).getUint32(0);
      w.give(len ? await take(len) : 404);
    }
  } catch {                                              // those already handed out stay as they are
    for (const w of part) if (again && !w.gone) w.begun = false; else w.give(502);
  } finally { clearTimeout(t); giveWay.delete(makeRoom); }
}

let boxes = {};
const box = (size) => (boxes[size] ??= caches.open(`bcc-previews-${size}`).catch(() => { delete boxes[size]; return null; }));
async function kept(id, size) {
  try {
    const r = await (await box(size)).match(`/e2e/t/${id}/${size}`);
    return r ? new Uint8Array(await r.arrayBuffer()) : null;
  } catch { return null; }
}
const added = { 256: 0, 1024: 0 };
async function keep(id, size, raw) {
  try {
    const b = await box(size);
    await b.put(`/e2e/t/${id}/${size}`, new Response(raw));
    if (++added[size] % 500 !== 50) return;                // now and then: the oldest go when there are too many
    const all = await b.keys();
    await Promise.all(all.slice(0, Math.max(0, all.length - KEEP[size])).map((k) => b.delete(k)));
  } catch { /* disk full or a private window: then it is asked for again next time */ }
}

/**
 * A JPEG of one single pixel: until December 2026 this site stored that for videos the browser could not show. It counts as
 * "there is none", so that the tile has its icon and somebody makes a real one.
 */
function onePixel(jpeg) {
  const b = new Uint8Array(jpeg);
  for (let i = 2; i + 8 < b.length && b[i] === 0xff; i += 2 + b[i + 2] * 256 + b[i + 3]) {
    const mark = b[i + 1];                                 // the part with the size: C0 to CF, but not C4, C8 and CC
    if (mark === 0xc0 || (mark > 0xc0 && mark <= 0xcf && mark % 4)) return b[i + 5] + b[i + 7] === 0 && b[i + 6] === 1 && b[i + 8] === 1;
  }
  return false;
}
async function serveThumb(id, size, tile, clientId, later) {
  const open = async (f, raw) => {
    if (raw.length <= 12 + TAG) return null;
    const pt = await crypto.subtle.decrypt({ name: "AES-GCM", iv: raw.subarray(0, 12), additionalData: enc.encode(`thumb:${f.src || id}:${size}`) },
      f.key, raw.subarray(12)).catch(() => null);
    return pt && !onePixel(pt) ? pt : null;
  };
  // at the same time: the page (it knows the key) may be busy
  const bytes = kept(id, size).then(async (old) => ({ old, raw: old ?? (await fetchThumb(id, size, tile)) }));
  const f = await info(id, clientId);
  if (!f) return fail(404, "");
  let { old, raw } = await bytes;
  let pt = typeof raw === "number" ? null : await open(f, raw);
  if (!pt && old) { raw = await fetchThumb(id, size, tile); old = null; pt = typeof raw === "number" ? null : await open(f, raw); }
  if (!pt) return fail(typeof raw === "number" ? raw : 404, "");
  if (!old && !f.locked) later(keep(id, size, raw));
  return new Response(pt, { headers: { "Content-Type": "image/jpeg", "Cache-Control": f.locked ? "no-store" : "private, max-age=3600",
    "X-Content-Type-Options": "nosniff", "Content-Security-Policy": SANDBOX } });
}

self.addEventListener("message", (e) => {
  if (e.data?.type === "bcc-e2e-bundles") { e.ports[0]?.postMessage(true); return; }
  if (e.data?.type === "bcc-e2e-gone") { gone(e.data.id); return; }
  if (e.data?.type === "bcc-push-try") { e.waitUntil(tryRing(e)); return; }
  if (e.data?.type === "bcc-e2e-redo") {                   // there is or will be a better one: ask the server again
    e.waitUntil(Promise.all(Object.keys(KEEP).map(async (size) => (await box(size))?.delete(`/e2e/t/${e.data.id}/${size}`))).catch(() => {})
      .then(() => e.ports[0]?.postMessage(true)));
    return;
  }
  if (e.data?.type !== "bcc-e2e-forget") return;
  files.clear();
  if (e.data.previews) { boxes = {}; e.waitUntil(Promise.all(Object.keys(KEEP).map((size) => caches.delete(`bcc-previews-${size}`))).catch(() => {})); }
});

self.addEventListener("fetch", (e) => {
  const u = new URL(e.request.url);
  if (u.origin !== self.location.origin || e.request.method !== "GET") return;
  let m = /^\/e2e\/f\/([A-Za-z0-9_-]{16,64})(\/|$)/.exec(u.pathname);
  if (m) { e.respondWith(serveFile(e.request, m[1], u.searchParams.has("dl"), e.clientId || e.resultingClientId)); return; }
  m = /^\/e2e\/t\/([A-Za-z0-9_-]{16,64})\/(256|1024)$/.exec(u.pathname);
  if (m) { e.respondWith(serveThumb(m[1], m[2], u.search.startsWith("?tile"), e.clientId, (p) => e.waitUntil(p))); return; }
  if (isPage(e.request, u.pathname)) { e.respondWith(openPage(e.request)); return; }
  // the kept one first: without VPN a request for it would hang for a minute
  if (u.pathname === "/offline.js") e.respondWith(caches.match("/offline.js").catch(() => null).then((kept) => kept ?? fetch(e.request)));
});

/* ----------------------------------------------------------------------------------------------------------------------------------
 * Reminders of the calendar (Web Push). Our server sends them at their time over the push service of the browser maker, also when no
 * page is open. Each is sealed for this device (cal/remind.ts); what is needed to open it was put into IndexedDB when the reminders
 * were switched on (cal/push.ts): {id, name, card, server, key}. A message must always show something, or the browser stops them.
 */
const RINGING = "push", RING_WISH = "push-open";         // entries in the small store of e2e/idb.ts
const EC = { name: "ECDH", namedCurve: "P-256" };
const unb64 = (s) => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/")), (ch) => ch.charCodeAt(0));

function kv(mode, run) {
  return new Promise((ok, no) => {
    const r = indexedDB.open("bcc-e2e", 1);
    r.onupgradeneeded = () => r.result.createObjectStore("kv");
    r.onerror = () => no(r.error);
    r.onsuccess = () => {
      const t = r.result.transaction("kv", mode), q = run(t.objectStore("kv"));
      t.oncomplete = () => { r.result.close(); ok(q.result); };
      t.onerror = t.onabort = () => { r.result.close(); no(t.error); };
    };
  });
}
const ringing = () => kv("readonly", (s) => s.get(RINGING)).catch(() => undefined);

/** Opens a box sealed for this device: ephemeral key (65) || nonce (12) || AES-GCM, as in e2e/crypto.ts eciesUnwrap. */
async function openRing(own, id, sealed) {
  const { subtle } = crypto, raw = unb64(sealed);
  const mine = own.key.kty ? await subtle.importKey("jwk", own.key, EC, false, ["deriveBits"]) : own.key;
  const secret = await subtle.deriveBits({ name: "ECDH", public: await subtle.importKey("raw", raw.subarray(0, 65), EC, false, []) }, mine, 256);
  const kek = await subtle.deriveKey({ name: "HKDF", hash: "SHA-256", salt: new Uint8Array(32), info: enc.encode("bcc-cal-push-v1") },
    await subtle.importKey("raw", secret, "HKDF", false, ["deriveKey"]), { name: "AES-GCM", length: 256 }, false, ["decrypt"]);
  return JSON.parse(new TextDecoder().decode(await subtle.decrypt(
    { name: "AES-GCM", iv: raw.subarray(65, 77), additionalData: enc.encode(`push:${own.id}:${id}`) }, kek, raw.subarray(77))));
}

/** "Today, 14:00 – 15:00 · Praxis" in the time zone of this device (the same words as in the calendar app, Reminders.text). */
function ringText(r, now, zone) {
  const parts = (ms) => Object.fromEntries(new Intl.DateTimeFormat("en-US", { timeZone: zone, hourCycle: "h23", year: "numeric", month: "numeric",
    day: "numeric", hour: "2-digit", minute: "2-digit" }).formatToParts(ms).map((p) => [p.type, p.value]));
  const dayOf = (p) => Math.floor(Date.UTC(p.year, p.month - 1, p.day) / 864e5), clock = (p) => `${p.hour}:${p.minute}`;
  const today = dayOf(parts(now)), from = r.allDay ? null : parts(r.start), day = r.allDay ? r.start : dayOf(from);
  const date = day === today ? "Today" : day === today + 1 ? "Tomorrow"
    : new Intl.DateTimeFormat("en-GB", { timeZone: "UTC", weekday: "short", day: "numeric", month: "short" }).format(day * 864e5).replace(",", "");
  return `${date}, ${r.allDay ? "all day" : `${clock(from)} – ${clock(parts(r.end))}`}${r.loc?.trim() ? ` · ${r.loc.trim()}` : ""}`;
}

async function ring(message) {
  let title = "BCC Calendar", body = "Reminder of an event", tag = "bcc", data = {};
  try {
    const m = message.json();
    if (m.renew) { body = "Open the calendar once so that you keep being reminded of everything."; tag = "renew"; }
    else {
      tag = m.id;
      const own = await ringing(), r = own && (await openRing(own, m.id, m.box));
      if (r) { title = r.title.trim() || "(No title)"; body = ringText(r, Date.now()); data = { ev: r.ev, day: r.day }; }
    }
  } catch { /* cannot be opened (signed out, damaged): then it says only that there is something */ }
  // the same reminder once more (the server was cut off while sending) takes the place of the first one, without a sound
  await self.registration.showNotification(title, { body, tag, data, lang: "en", icon: "/app/icon-192.png", badge: "/app/badge-96.png" });
  for (const page of await self.clients.matchAll({ type: "window" })) page.postMessage({ type: "bcc-push-shown", id: tag });
}
self.addEventListener("push", (e) => e.waitUntil(ring(e.data)));

/** A tap on a reminder: the site comes to the front and shows the event; opened anew if it is closed. */
async function openEvent({ ev, day }) {
  const pages = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
  const page = pages.find((p) => p.focused) ?? pages.find((p) => new URL(p.url).pathname === "/kalender") ?? pages[0];
  if (page) {
    page.postMessage({ type: "bcc-cal-show", ev, day });
    await page.focus().catch(() => {});
    return;
  }
  const url = `/kalender${ev ? `?termin=${encodeURIComponent(ev)}&tag=${day}` : ""}`;
  // an app on the home screen may start with its own start page instead: it looks here for what was wanted
  await kv("readwrite", (s) => s.put({ url, at: Date.now() }, RING_WISH)).catch(() => {});
  await self.clients.openWindow(url);
}
self.addEventListener("notificationclick", (e) => { e.notification.close(); e.waitUntil(openEvent(e.notification.data ?? {})); });

/** The push service gave this browser a new address: tell our server. If it is off now, the site does it when it is opened (cal/push.ts). */
self.addEventListener("pushsubscriptionchange", (e) => e.waitUntil((async () => {
  const own = await ringing();
  if (!own) return;
  const sub = e.newSubscription ?? (await self.registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: unb64(own.server) }));
  const { endpoint, keys } = sub.toJSON();
  await fetch(`/api/calendar/push/${own.id}`, { method: "PUT", credentials: "same-origin", headers: { "Content-Type": "application/json", "X-BCC-Request": "1" },
    body: JSON.stringify({ name: own.name, endpoint, ...keys, card: own.card }) });
})().catch(() => {})));

/** The page asks whether a box for this device can be opened here (Safari may keep keys from its workers). */
const tryRing = ({ data: { id, box }, ports: [page] }) => ringing().then((own) => openRing(own, id, box)).then(() => true, () => false).then((ok) => page.postMessage(ok));
