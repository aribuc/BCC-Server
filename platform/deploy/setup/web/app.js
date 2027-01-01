/* The setup page. One question per page, everything it says to the server is sealed with the code from the screen (channel.js).
   No build step and nothing from the internet: this must also run on an old phone (no "?.", no "??", no gap in flex boxes). */
(function () {
"use strict";

/* ================================================================ small helpers */
/* shapes of lucide.dev (ISC licence), the icons of the BCC websites */
var ICONS = {
  "hard-drive": '<line x1="22" x2="2" y1="12" y2="12"/><path d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"/><line x1="6" x2="6.01" y1="16" y2="16"/><line x1="10" x2="10.01" y1="16" y2="16"/>',
  "usb": '<circle cx="10" cy="7" r="1"/><circle cx="4" cy="20" r="1"/><path d="M4.7 19.3 19 5"/><path d="m21 3-3 1 2 2Z"/><path d="M9.26 7.68 5 12l2 5"/><path d="m10 14 5 2 3.5-3.5"/><path d="m18 12 1-1 1 1-1 1Z"/>',
  "user": '<path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/>',
  "key-round": '<path d="M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z"/><circle cx="16.5" cy="7.5" r=".5" fill="currentColor"/>',
  "lock": '<rect width="18" height="11" x="3" y="11" rx="2" ry="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>',
  "shield-check": '<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/><path d="m9 12 2 2 4-4"/>',
  "moon": '<path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/>',
  "house": '<path d="M15 21v-8a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v8"/><path d="M3 10a2 2 0 0 1 .709-1.528l7-5.999a2 2 0 0 1 2.582 0l7 5.999A2 2 0 0 1 21 10v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>',
  "folder-open": '<path d="m6 14 1.5-2.9A2 2 0 0 1 9.24 10H20a2 2 0 0 1 1.94 2.5l-1.54 6a2 2 0 0 1-1.95 1.5H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h3.9a2 2 0 0 1 1.69.9l.81 1.2a2 2 0 0 0 1.67.9H18a2 2 0 0 1 2 2v2"/>',
  "arrow-left": '<path d="m12 19-7-7 7-7"/><path d="M19 12H5"/>',
  "chevron-down": '<path d="m6 9 6 6 6-6"/>',
  "chevron-right": '<path d="m9 18 6-6-6-6"/>',
  "check": '<path d="M20 6 9 17l-5-5"/>',
  "eye": '<path d="M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0"/><circle cx="12" cy="12" r="3"/>',
  "eye-off": '<path d="M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.747 10.747 0 0 1-1.444 2.49"/><path d="M14.084 14.158a3 3 0 0 1-4.242-4.242"/><path d="M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143"/><path d="m2 2 20 20"/>',
  "copy": '<rect width="14" height="14" x="8" y="8" rx="2" ry="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/>',
  "download": '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" x2="12" y1="15" y2="3"/>',
  "printer": '<path d="M6 18H4a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2h-2"/><path d="M6 9V3a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v6"/><rect x="6" y="14" width="12" height="8" rx="1"/>',
  "refresh-cw": '<path d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/><path d="M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16"/><path d="M8 16H3v5"/>',
  "triangle-alert": '<path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3"/><path d="M12 9v4"/><path d="M12 17h.01"/>',
  "info": '<circle cx="12" cy="12" r="10"/><path d="M12 16v-4"/><path d="M12 8h.01"/>',
  "smartphone": '<rect width="14" height="20" x="5" y="2" rx="2" ry="2"/><path d="M12 18h.01"/>',
  "laptop": '<path d="M20 16V7a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v9m16 0H4m16 0 1.28 2.55a1 1 0 0 1-.9 1.45H3.62a1 1 0 0 1-.9-1.45L4 16"/>',
  "tablet": '<rect width="16" height="20" x="4" y="2" rx="2" ry="2"/><line x1="12" x2="12.01" y1="18" y2="18"/>',
  "server": '<rect width="20" height="8" x="2" y="2" rx="2" ry="2"/><rect width="20" height="8" x="2" y="14" rx="2" ry="2"/><line x1="6" x2="6.01" y1="6" y2="6"/><line x1="6" x2="6.01" y1="18" y2="18"/>',
  "database-backup": '<ellipse cx="12" cy="5" rx="9" ry="3"/><path d="M3 12a9 3 0 0 0 5 2.69"/><path d="M21 9.3V5"/><path d="M3 5v14a9 3 0 0 0 6.47 2.88"/><path d="M12 12v4h4"/><path d="M13 20a5 5 0 0 0 9-3 4.5 4.5 0 0 0-4.5-4.5c-1.33 0-2.54.54-3.41 1.41L12 16"/>',
  "images": '<path d="M18 22H4a2 2 0 0 1-2-2V6"/><path d="m22 13-1.296-1.296a2.41 2.41 0 0 0-3.408 0L11 18"/><circle cx="12" cy="8" r="2"/><rect width="16" height="16" x="6" y="2" rx="2"/>',
  "wifi-off": '<path d="M12 20h.01"/><path d="M8.5 16.429a5 5 0 0 1 7 0"/><path d="M5 12.859a10 10 0 0 1 5.17-2.69"/><path d="M19 12.859a10 10 0 0 0-2.007-1.523"/><path d="M2 8.82a15 15 0 0 1 4.177-2.643"/><path d="M22 8.82a15 15 0 0 0-11.288-3.764"/><path d="m2 2 20 20"/>',
  "external-link": '<path d="M15 3h6v6"/><path d="M10 14 21 3"/><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/>',
  "users": '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
  "life-buoy": '<circle cx="12" cy="12" r="10"/><path d="m4.93 4.93 4.24 4.24"/><path d="m14.83 9.17 4.24-4.24"/><path d="m14.83 14.83 4.24 4.24"/><path d="m9.17 14.83-4.24 4.24"/><circle cx="12" cy="12" r="4"/>',
  "circle-check": '<circle cx="12" cy="12" r="10"/><path d="m9 12 2 2 4-4"/>',
  "archive-restore": '<rect width="20" height="5" x="2" y="3" rx="1"/><path d="M4 8v11a2 2 0 0 0 2 2h2"/><path d="M20 8v11a2 2 0 0 1-2 2h-2"/><path d="m9 15 3-3 3 3"/><path d="M12 12v9"/>',
  "x": '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  "monitor": '<rect width="20" height="14" x="2" y="3" rx="2"/><line x1="8" x2="16" y1="21" y2="21"/><line x1="12" x2="12" y1="17" y2="21"/>',
  "file-text": '<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z"/><path d="M14 2v4a2 2 0 0 0 2 2h4"/><path d="M10 9H8"/><path d="M16 13H8"/><path d="M16 17H8"/>'
};
function icon(name) {
  var s = document.createElement("span");
  s.innerHTML = '<svg class="i" viewBox="0 0 24 24" aria-hidden="true">' + ICONS[name] + "</svg>";
  return s.firstChild;
}
/* h("button.btn", {onclick: ...}, "Next") - text is always text, never HTML */
function h(what, props) {
  var p = what.split("."), el = document.createElement(p[0] || "div"), i, k;
  if (p.length > 1) el.className = p.slice(1).join(" ");
  for (k in props || {}) {
    if (k.slice(0, 2) === "on") el[k] = props[k];
    else if (props[k] === true) el.setAttribute(k, "");
    else if (props[k] !== false && props[k] !== null && props[k] !== undefined) el.setAttribute(k, props[k]);
  }
  for (i = 2; i < arguments.length; i++) add(el, arguments[i]);
  return el;
}
function add(el, x) {
  if (Array.isArray(x)) x.forEach(function (y) { add(el, y); });
  else if (x || x === 0) el.appendChild(x.nodeType ? x : document.createTextNode(String(x)));
}
function swap(el) { el.textContent = ""; for (var i = 1; i < arguments.length; i++) add(el, arguments[i]); }
function $(s) { return document.querySelector(s); }
function later(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
function more(title) {
  var box = h("div.more"); for (var i = 1; i < arguments.length; i++) add(box, typeof arguments[i] === "string" ? h("p", null, arguments[i]) : arguments[i]);
  return h("details", null, h("summary", null, title, icon("chevron-down")), box);
}
function hint(text, kind, name) { return h("div.hint" + (kind ? "." + kind : ""), null, icon(name || (kind === "calm" ? "info" : "triangle-alert")), h("div", null, text)); }
var noteTimer;
function note(text) {
  var n = $("#note"); n.textContent = text; n.className = "on";
  clearTimeout(noteTimer); noteTimer = setTimeout(function () { n.className = ""; }, 3800);
}
function sizeText(n) {
  if (n >= 995e9) return String(Math.round(n / 1e11) / 10) + " TB";
  return n >= 995e6 ? Math.round(n / 1e9) + " GB" : "under 1 GB";
}
/* the server with a face: hello, work, sleep, happy, sad. Behind it the soft shape with nine corners of the BCC websites */
var COOKIE = "M";
for (var turn = 0; turn < 180; turn++) {
  var r = 46.5 + 3.4 * Math.cos(turn / 180 * 18 * Math.PI), at = turn / 90 * Math.PI;
  COOKIE += (r * Math.cos(at)).toFixed(2) + " " + (r * Math.sin(at)).toFixed(2) + (turn < 179 ? "L" : "Z");
}
function face(mood, tiny) {
  var f = h("div.face." + mood + (tiny ? ".tiny" : ""), { "aria-hidden": "true" }), s = document.createElement("span");
  f.innerHTML = '<svg class="cookie" viewBox="-50 -50 100 100"><path d="' + COOKIE + '"/></svg>';
  s.innerHTML = '<svg class="who" viewBox="0 0 100 86"><rect class="box" x="0" y="0" width="100" height="78" rx="24"/><rect class="box" x="18" y="76" width="16" height="10" rx="5"/><rect class="box" x="66" y="76" width="16" height="10" rx="5"/>' +
    '<g class="mood m-open"><ellipse class="eye" cx="33" cy="33" rx="8" ry="9"/><ellipse class="eye" cx="67" cy="33" rx="8" ry="9"/></g>' +
    '<g class="mood m-arc"><path class="line" d="M24 37q9-13 18 0M58 37q9-13 18 0"/></g><g class="mood m-shut"><path class="line" d="M24 34q9 7 18 0M58 34q9 7 18 0"/></g>' +
    '<path class="line mood m-smile" d="M37 53q13 11 26 0"/><path class="line mood m-flat" d="M43 56h14"/><path class="line mood m-sad" d="M38 59q12-10 24 0"/></svg>';
  f.appendChild(s.firstChild); return f;
}

/* ================================================================ talking to the server */
var net = { base: "", code: null, salt: null, keys: null };

function request(url, options, ms) {
  options = options || {};
  var stop = window.AbortController ? new AbortController() : null;
  if (stop) options.signal = stop.signal;
  options.cache = "no-store"; options.credentials = "omit";
  return new Promise(function (ok, bad) {
    var t = setTimeout(function () { if (stop) stop.abort(); bad(new Error("timeout")); }, ms || 12000);
    fetch(url, options).then(function (r) { clearTimeout(t); ok(r); }, function (e) { clearTimeout(t); bad(e); });
  });
}
function join(a, b) { var c = new Uint8Array(a.length + b.length); c.set(a); c.set(b, a.length); return c; }
function useSalt(hex) { net.salt = Channel.unhex(hex); net.keys = Channel.derive(net.code, net.salt); }

/* -> the answer; throws: e.wrong (code), e.wait (seconds), e.say (text for the person), otherwise: no connection */
async function ask(name, data, ms, base) {
  var path = "/api/" + name, to = base === undefined ? net.base : base, i, r, a, e, nonce, plain;
  for (i = 0; i < 3; i++) {
    if (!net.keys) useSalt((await (await request(to + "/hello", {}, 6000)).json()).salt);
    nonce = new Uint8Array(16); crypto.getRandomValues(nonce);
    r = await request(to + path, { method: "POST", keepalive: name === "draft", headers: { "Content-Type": "application/octet-stream" },
      body: join(net.salt.subarray(0, 8), Channel.seal(net.keys, "C", path, Channel.text(JSON.stringify(data || {})), [], nonce)) }, ms);
    if (r.status === 409) { useSalt((await r.json()).salt); continue; }
    if (r.status === 403 || r.status === 429) { a = await r.json(); e = new Error("code"); e.wrong = true; e.wait = a.wait || 0; e.slow = r.status === 429; throw e; }
    if (r.status !== 200) throw new Error("http " + r.status);
    plain = Channel.unseal(net.keys, "S", path, new Uint8Array(await r.arrayBuffer()), nonce);
    if (!plain) throw new Error("answer");
    a = JSON.parse(new TextDecoder().decode(plain));
    if (!a.ok) { e = new Error(a.error); e.say = a.error; throw e; }
    return a;
  }
  throw new Error("salt");
}

/* ================================================================ state */
var S = null;                                  // what the server says
var L = {                                      // what only this page knows
  page: "hello", draft: null, touched: false, secrets: {}, again: {}, sheet: null, saved: false, over: false, error: null, lost: 0, reviewed: null };
var PAGES = {}, shown = { key: null, update: null }, sending = null, timer = null;

function live() { return S && S.mode === "stick" && !S.ready; }
function trail() {                             // the pages of this way, for the dots and the back button
  if (S.mode === "change") return ["hello", "check"];
  return L.draft.kind === "restore" ? ["hello", "key", "disks", "check"] : ["hello", "you", "disks", "extras", "check"];
}
function go(page) { L.page = L.draft.page = page; L.error = null; saveDraft(0); show(); }
function next() { var t = trail(); go(t[Math.min(t.length - 1, t.indexOf(L.page) + 1)]); }
function back() { var t = trail(); go(t[Math.max(0, t.indexOf(L.page) - 1)]); }
function saveDraft(ms) {
  clearTimeout(sending);
  function send() { ask("draft", { draft: L.draft }).catch(function () {}); }
  if (ms === 0) send(); else sending = setTimeout(send, 250);
}
function disk(id) { return (S.disks || []).filter(function (d) { return d.id === id; })[0] || null; }
function free() { return S.disks.filter(function (d) { return !d.role; }); }
function applySuggestion() {
  var kind = L.draft.kind === "restore" ? "restore" : "new", s = (L.draft.raid.length && S.raid[kind]) || S.suggest[kind];
  if (!s) return;
  L.draft.system = s.system; L.draft.data = s.data; L.draft.keep = s.keep; L.draft.backup = s.backup; L.draft.raid = s.raid || [];
}

async function poll() {
  clearTimeout(timer);
  var wait = 1500;
  try {
    var before = S && S.stage;
    S = await ask("state");
    L.lost = 0;
    if (S.stage === "ask") {
      if (!L.draft || before !== "ask") {      // first contact, or back from an error
        L.draft = S.draft; L.page = trail().indexOf(S.draft.page) >= 0 ? S.draft.page : "hello"; L.touched = !!L.draft.data;
      }
      if (!S.scanning) checkDisks();
      wait = S.scanning ? 700 : 3000;
    }
    if (S.stage === "run" && before !== "run") closeSheet();
    if (S.stage === "run") handOver();
    if (S.stage === "finish" && !L.sheet && S.kind !== undefined) L.sheet = await ask("sheet", {}, 30000);
    if (S.stage === "gone" && !L.over) { L.over = true; }
    show();
  } catch (e) {
    if (e.wrong) return PAGES.connect(e);
    if (!L.over) { L.lost = L.lost || Date.now(); show(); search(); }
  }
  if (L.over) return;
  timer = setTimeout(poll, document.hidden ? 5000 : wait);
}
/* a chosen disk that is no longer there: back to the suggestion */
function checkDisks() {
  var d = L.draft, ok = function (id) { return !id || id === "system" || (disk(id) && !disk(id).role); };
  if (S.mode === "change") return;
  var gone = [d.system, d.data, d.backup].concat(d.raid).some(function (id) { return !ok(id); });
  if (!L.touched) { if (!d.data || gone) applySuggestion(); return; }
  if (gone) { applySuggestion(); L.touched = false; if (L.page === "disks") note("A disk is gone. I have chosen again."); }
}
/* after the restart the server has forgotten PIN and keys on purpose: hand them over again, if this page still knows them */
async function handOver() {
  var give = {}, any = false;
  S.run.wants.forEach(function (k) { if (L.secrets[k]) { give[k] = L.secrets[k]; any = true; } });
  if (any) try { await ask("secret", { secrets: give }); } catch (e) { /* next round */ }
}

/* After the restart the router may have given the server another address. The page looks for it in the same home network:
   only the real server can answer a message sealed with our code. */
var searching = false;
async function search() {
  var m = /^http:\/\/(\d+\.\d+\.\d+\.)(\d+)(:\d+)$/.exec(net.base || location.origin), found = null, i;
  if (searching || !m || !S || (S.stage !== "restart" && S.stage !== "run") || Date.now() - L.lost < 80000) return;
  searching = true;
  async function look(n) {
    var base = "http://" + m[1] + n + m[3], old = net.salt, keys = net.keys;
    try {
      var hello = await (await request(base + "/hello", {}, 1800)).json();
      if (found || hello.app !== "bcc-setup") return;
      useSalt(hello.salt); await ask("state", {}, 6000, base); found = base;
    } catch (e) { if (!found) { net.salt = old; net.keys = keys; } }
  }
  for (i = 1; i < 255 && !found; i += 24) {
    var some = []; for (var n = i; n < Math.min(255, i + 24); n++) if (n !== +m[2]) some.push(look(n));
    await Promise.all(some);
  }
  if (found) {
    net.base = found; L.lost = 0;
    note("Found it: the server now has the address " + found.slice(7).split(":")[0] + ".");
    if (!Object.keys(L.secrets).length) location.href = found + "/#" + net.code;
  } else await later(15000);
  searching = false;
}

/* ================================================================ showing pages */
var lastPage = -1;
function show() {
  var name = S.stage === "ask" ? L.page : S.stage === "run" || S.stage === "restart" ? "run" : L.over ? "next" : "finish";
  var key = S.stage + "/" + name + (S.stage === "ask" ? "/" + S.scanning + "/" + S.sources.length + "/" + S.disks.length : "");
  if (shown.key === key) { if (shown.update) shown.update(); return; }
  var same = shown.key && shown.key.split("/").slice(0, 2).join() === key.split("/").slice(0, 2).join();
  if (same && document.activeElement && document.activeElement.tagName === "INPUT" && name !== "disks") { shown.key = key; return; }   // somebody is typing
  var at = S.stage === "ask" ? trail().indexOf(name) : 90, how = same ? "" : at < lastPage ? "backward" : lastPage < 0 ? "" : "forward";
  lastPage = at; shown = { key: key, update: null };
  put(PAGES[name](), how, same);
}
function put(p, how, same) {
  var dots = null, t = S && S.stage === "ask" ? trail() : null, at = t ? t.indexOf(L.page) : -1;
  if (t && at > 0 && t.length > 2) dots = t.slice(1).map(function (x, i) { return h("i" + (i + 1 < at ? ".on" : i + 1 === at ? ".on.now" : "")); });
  var body = h(p.form ? "form.body" : "div.body" + (p.middle ? ".middle" : ""), p.form ? { novalidate: true, autocomplete: "off", onsubmit: function (e) { e.preventDefault(); p.form(); } } : null, p.body);
  var page = h("div.page" + (how ? "." + how : "") + (p.look ? "." + p.look : ""), null,
    h("div.top", null, at > 0 ? h("button.back", { type: "button", "aria-label": "Back", onclick: back }, icon("arrow-left")) : null,
      dots ? h("div.dots", { role: "img", "aria-label": "Step " + at + " of " + (t.length - 1) }, dots) : null), body);
  if (p.bottom) { page.appendChild(h("div.bottom", null, p.bottom)); if (p.form) page.querySelector(".bottom .btn").onclick = p.form; }
  if (p.form) body.appendChild(h("input", { type: "submit", hidden: true }));
  swap($("#app"), page);
  shown.update = p.update || null;
  if (!same) { window.scrollTo(0, 0); var t1 = page.querySelector("h1"); if (t1 && lastPage > 0) { t1.tabIndex = -1; t1.focus({ preventScroll: true }); } }
}
function again() { var y = window.pageYOffset; shown.key = null; show(); window.scrollTo(0, y); }
function button(text, onclick, kind, name) { return h("button.btn" + (kind ? "." + kind : ""), { type: "button", onclick: onclick }, name ? icon(name) : null, text); }
async function busy(b, what) {                 // the button turns until the server has answered
  if (b.disabled) return;
  b.disabled = true; b.classList.add("busy");
  try { return await what(); }
  catch (e) { L.error = e.say || (e.wrong ? "The code is no longer right. Please scan it again from the screen." : "No connection to the server. Are you still on your Wi-Fi at home?"); throw e; }
  finally { b.disabled = false; b.classList.remove("busy"); }
}
/* text field; secret = hidden with an eye. No password field on purpose: browsers would offer to store it for this address and warn about http,
   although everything is sealed. */
function field(o) {
  var hide = o.secret, i = h("input" + (o.code ? ".code" : ""), { type: "text", id: o.id, placeholder: o.placeholder, maxlength: o.max || 200, autocomplete: "off", autocorrect: "off",
    autocapitalize: o.code ? "characters" : "none", spellcheck: "false", enterkeyhint: "next", "aria-describedby": o.id + "-h" });
  if (hide && !(window.CSS && CSS.supports && CSS.supports("-webkit-text-security", "disc"))) { i.type = "password"; i.autocomplete = "new-password"; }
  i.value = o.value || "";
  var small = h("small", { id: o.id + "-h" }, o.hint || ""), box = h("div.in" + (hide ? ".hide.eye" : ""), null, i);
  if (hide) box.appendChild(h("button", { type: "button", "aria-label": "Show", onclick: function () {
    var on = box.classList.toggle("hide"); if (i.type !== "text" || !on) i.type = on && i.autocomplete === "new-password" ? "password" : "text";
    this.setAttribute("aria-label", on ? "Show" : "Hide"); swap(this, icon(on ? "eye" : "eye-off")); i.focus(); } }, icon("eye")));
  i.oninput = function () { if (o.input) o.input(i); bad(null); };
  function bad(text) { small.textContent = text || o.hint || ""; small.className = text ? "bad" : ""; i.setAttribute("aria-invalid", text ? "true" : "false"); }
  var el = h("label.field", { "for": o.id }, h("span", null, o.label), box, small);
  return { el: el, input: i, bad: function (t) { bad(t); if (t) i.focus(); } };
}
/* keeps groups while typing: ABCD-EFGH-... */
function groups(i, size, count) {
  var end = i.selectionStart === i.value.length, raw = i.value.toUpperCase().replace(/[^0-9A-Z]/g, "").slice(0, size * count), out = [];
  for (var n = 0; n < raw.length; n += size) out.push(raw.substr(n, size));
  if (end || raw.length === size * count) i.value = out.join("-");
}

/* ---------------------------------------------------------------- the code from the screen */
PAGES.connect = function (e) {
  var box = field({ id: "code", code: true, label: "Code from the screen", placeholder: "XXXX-XXXX-XXXX-XXXX", max: 24,
    hint: "16 characters, they are next to the QR code.", input: function (i) { groups(i, 4, 4); if (Channel.normalise(i.value)) send(); } }), left = 0;
  shown = { key: "connect", update: null }; lastPage = -1;
  function send() {
    var c = Channel.normalise(box.input.value);
    if (left > 0) return;
    if (!c) return box.bad("These are not 16 characters yet. Have another look at the screen.");
    connect(c);
  }
  put({ form: send, body: [h("div", null, face(e && e.wrong ? "sad" : "hello", true)), h("h1", null, "Connect to the server"),
    h("p.lead", null, "The screen of the server shows a QR code and a code of 16 characters. The quickest way is to scan the QR code with your camera."), box.el],
    bottom: button("Connect", send) }, "", true);
  if (e && e.wrong) {
    left = e.wait || 0;
    (function count() {
      box.bad(left > 0 ? "Too many wrong tries. You can go on in " + left + (left === 1 ? " second." : " seconds.") : "The code does not match. Look at the screen: there may be a new one by now.");
      if (left-- > 0) setTimeout(function () { if (shown.key === "connect") count(); }, 1000);
    })();
  }
};
async function connect(code) {
  net.code = code; net.keys = null; S = null; L.draft = null;
  if (location.hash.slice(1) !== code) history.replaceState(null, "", "#" + code);
  if (!shown.key) swap($("#app"), h("div.page", null, h("div.body.middle", null, face("sleep"), h("p.lead", null, "Connecting to your server …"))));
  try { await ask("state"); } catch (e) {
    if (e.wrong) return PAGES.connect(e);
    if (net.code === code && !S) { swap($("#app"), h("div.page", null, h("div.body.middle", null, face("sleep"), h("h1", null, "I cannot find your server"),
      h("p.lead", null, "Is this device on your Wi-Fi at home (not the guest Wi-Fi)? Is the server on? I keep trying by myself."))));
      await later(2500); if (net.code === code) return connect(code); }
    return;
  }
  shown.key = null; poll();
}

/* ---------------------------------------------------------------- hello */
PAGES.hello = function () {
  if (S.mode === "change") return PAGES.change();
  var src = S.sources[0], body = [face("hello"), h("h1", null, "Hello! I am your new server."),
    h("p.lead", null, "You answer a few short questions, then I set myself up. That takes about a quarter of an hour.")];
  function start(kind) {
    if (L.draft.kind !== kind) L.touched = false;
    L.draft.kind = kind; L.draft.source = kind === "restore" ? src.disk : null; L.draft.version = null;
    if (!S.scanning && !L.touched) applySuggestion();
    next();
  }
  if (src && !S.scanning) body.push(h("div.list", null,
    choice("archive-restore", "Restore from a backup", "I have found a backup disk (" + src.size_text + "). Afterwards everything is back: accounts, photos, files and settings.", function () { start("restore"); }),
    choice("server", "Set up as new", "An empty server, everything from the start.", function () { start("new"); })));
  body.push(more("More about this", "Nothing goes to the internet: everything you save later stays in your home and is encrypted.",
    "Nothing is erased until you say yes to it at the end. Until then you can look at everything in peace.",
    S.scanning || src ? null :
      "You have a backup of another BCC server? Then plug in the backup disk and tap “Search again” here.",
    !S.scanning && !src ? button("Search again", async function () { await busy(this, function () { return ask("scan"); }); poll(); }, "soft", "refresh-cw") : null));
  var b = src ? null : button(S.scanning ? "Having a quick look around …" : "Set up as new", function () { start("new"); });
  if (S.scanning) { b = b || button("Having a quick look around …"); b.disabled = true; b.classList.add("busy"); }
  return { middle: true, body: body, bottom: b };
};
function choice(name, title, text, onclick, on) {
  return h("button.pick" + (on ? ".on" : ""), { type: "button", onclick: onclick }, h("span.blob", null, icon(name)), h("span.grow", null, h("b", null, title), h("small", null, text)), icon(on ? "check" : "chevron-right"));
}

/* ---------------------------------------------------------------- name and PIN, password for the administration */
function nameFrom(s) {
  return s.toLowerCase().replace(/ä/g, "ae").replace(/ö/g, "oe").replace(/ü/g, "ue").replace(/ß/g, "ss").replace(/\s+/g, "-").replace(/[^a-z0-9-]/g, "").slice(0, 31);
}
/* the second field comes when the first one is long enough */
function twice(o) {
  var first = field({ id: o.id, secret: true, label: o.label, hint: o.hint, value: L.secrets[o.key], input: grow });
  var second = field({ id: o.id + "2", secret: true, label: o.label2, value: L.secrets[o.key] ? L.secrets[o.key] : "" }), box = h("div", null, first.el);
  function grow() {
    if (first.input.value.length >= o.min && !second.el.parentNode) { second.el.classList.add("fresh"); second.el.style.marginTop = "18px"; box.appendChild(second.el); }
  }
  grow();
  return { el: box, take: function () {
    var a = first.input.value, b = second.input.value;
    if (a.length < o.min) { first.bad(a ? "That is too short. Use at least " + o.min + " characters." : "Please fill this in."); return false; }
    if (a !== b) { grow(); second.bad(b ? "This is not the same as above. Check it with the eye on the right." : "Please type it once more to be safe."); return false; }
    L.secrets[o.key] = a; return true;
  } };
}
PAGES.you = function () {
  var name = field({ id: "name", label: "Your name", placeholder: "e.g. anna", max: 40, value: L.draft.name, hint: "Lower-case letters and digits, no spaces.",
    input: function (i) { var at = i.selectionStart === i.value.length, v = nameFrom(i.value); if (at && i.value !== v) i.value = v; } });
  var pin = twice({ id: "pin", key: "pin", min: 4, label: "Your PIN", label2: "PIN once more", hint: "At least 4 characters, letters are fine too. Longer is safer." });
  function ok() {
    var n = nameFrom(name.input.value); name.input.value = n;
    if (n.length < 2 || !/^[a-z]/.test(n)) return name.bad(n ? "At least 2 characters, starting with a letter." : "What is your name?");
    if (["root", "nas", "admin", "fbadmin", "bccsysusr", "users", "familie", "trash"].indexOf(n) >= 0) return name.bad("The server needs the name “" + n + "” itself. Please choose another one.");
    L.draft.name = n;
    if (!pin.take()) return;
    if (/^(.)\1*$|^(0123|1234|12345|123456|4321)$/.test(L.secrets.pin) && !L.again.pin) { L.again.pin = true; return note("Anybody can guess this PIN quickly. Better choose another one, or tap “Next” once more."); }
    next();
  }
  return { form: ok, body: [h("h1", null, "Who are you?"), h("p.lead", null, "You sign in with your name and PIN everywhere later: in the apps, on the websites and on the network drive."),
    name.el, pin.el, secretNote()], bottom: button("Next", ok) };
};
function secretNote() {
  return h("p.small", null, "Does the browser say “Not secure”? That is fine here. What you type is encrypted with the code from the screen.");
}

/* ---------------------------------------------------------------- backup key and which night */
function when(t) {
  var d = new Date(typeof t === "number" ? t * 1000 : t), day = new Date(), days = Math.round((new Date(day.getFullYear(), day.getMonth(), day.getDate()) - new Date(d.getFullYear(), d.getMonth(), d.getDate())) / 864e5);
  if (isNaN(d)) return String(t);
  var clock = ("0" + d.getHours()).slice(-2) + ":" + ("0" + d.getMinutes()).slice(-2) + "";
  return (days === 0 ? "today" : days === 1 ? "yesterday" : d.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long", year: day.getFullYear() === d.getFullYear() ? undefined : "numeric" })) + ", " + clock;
}
PAGES.key = function () {
  var v = S.versions && S.versions.disk === L.draft.source ? S.versions : null;
  if (v && (L.secrets.backupkey || S.have.indexOf("backupkey") >= 0)) {
    var list = v.list.slice().sort(function (a, b) { return new Date(typeof b.time === "number" ? b.time * 1000 : b.time) - new Date(typeof a.time === "number" ? a.time * 1000 : a.time); });
    if (!list.some(function (x) { return x.name === L.draft.version; })) { L.draft.version = list[0].name; saveDraft(); }
    var pick = h("select", { "aria-label": "Backup", onchange: function () { L.draft.version = this.value; saveDraft(); again(); } },
      list.map(function (x) { return h("option", { value: x.name, selected: x.name === L.draft.version }, when(x.time)); }));
    var now = list.filter(function (x) { return x.name === L.draft.version; })[0];
    return { body: [h("h1", null, "Your backup is here"), h("p.lead", null, "The key fits. This is the backup I bring back:"),
      h("div.card.disk", null, h("div.card-row", null, h("span.blob", null, icon("archive-restore")), h("div.grow", null, h("span.role", null, now === list[0] ? "Newest backup" : "Older backup"), h("b", null, when(now.time)), now.size ? h("small", null, sizeText(now.size) + " of data") : null))),
      list.length > 1 ? more("Use another backup", "You only need this if the newest backup already contains the mistake you want to get rid of.", h("div.in", null, pick)) : null,
      h("p.small", null, "Anything added after this time is not in the backup.")], bottom: button("Next", next) };
  }
  var key = field({ id: "key", code: true, label: "Backup key", placeholder: "XXXX-XXXX-XXXX-…", max: 60, hint: "8 groups of 4 characters. Upper or lower case does not matter.", value: L.secrets.backupkey, input: function (i) { groups(i, 4, 8); } }), b;
  function ok() {
    if (key.input.value.replace(/[^0-9A-Za-z]/g, "").length < 32) return key.bad("Something is missing: it has 32 characters in 8 groups.");
    var slow = setTimeout(function () { note("Opening the backup. With a lot of data this takes a few minutes."); }, 8000);
    busy(b, async function () {
      var k = key.input.value.trim();
      await ask("key", { what: "backupkey", disk: L.draft.source, key: k }, 920000);
      L.secrets.backupkey = k; S = await ask("state"); again();
    }).catch(function () { key.bad(L.error); }).then(function () { clearTimeout(slow); });
  }
  b = button("Open the backup", ok);
  return { form: ok, body: [h("h1", null, "Your backup key"), h("p.lead", null, "The backup is encrypted. The key is on your emergency sheet."), key.el,
    more("Don’t have the sheet?", "If the old server still runs, you find the key in its administration: Settings → Storage and backup.", "Nobody can open the backup without the key. Then all that is left is to set the server up as new."), secretNote()], bottom: b };
};

/* ---------------------------------------------------------------- disks */
/* the disks that hold the files together, or null */
function members() { var d = L.draft; return d.raid.length && S.mode !== "change" ? [disk(d.data === "system" ? d.system : d.data)].concat(d.raid.map(disk)) : null; }
function raidRoom(all) {
  var small = Math.min.apply(null, all.map(function (x) { return x.size; })) - (L.draft.data === "system" ? S.min.system : 0);
  return "Room for your files: " + sizeText(small * (all.length - 1)) + ". One of the " + all.length + " disks may break and everything goes on running.";
}
function raidSwitch() {
  var d = L.draft, offer = S.raid[d.kind === "restore" ? "restore" : "new"], on = d.raid.length > 0;
  if (!offer && !on) return null;
  function turn(to) { return function () { d.raid = to && offer ? offer.raid : []; applySuggestion(); L.touched = true; L.error = null; saveDraft(); again(); }; }
  return h("div.card", null, h("h2", null, "Several disks of the same size"),
    h("div.choice", null, h("button", { type: "button", "aria-pressed": String(!on), onclick: turn(false) }, d.kind === "restore" ? "Single disk" : "Backup disk"), h("button", { type: "button", "aria-pressed": String(on), onclick: turn(true) }, "RAID")),
    h("p.small", null, on ? "RAID: if one disk breaks, the server simply goes on running. But it is not a backup: what somebody deletes is gone on all disks." :
      d.kind === "restore" ? "Your files go onto one disk, the backup stays on its own." : "Every night a copy goes onto a second disk. It also brings back what somebody deleted by mistake. Right for most people."));
}
var KIND = { ssd: "hard-drive", hdd: "hard-drive", usb: "usb", stick: "usb", card: "usb" };
function diskName(d) { return d.kind_text + ", " + d.size_text; }
function diskCard(role, d, tag, change, extra) {
  return h("div.card.disk", null, h("div.card-row", null, h("span.blob" + (d ? "" : ".off"), null, icon(d ? KIND[d.kind] || "hard-drive" : "x")),
    h("div.grow", null, h("span.role", null, role), h("b", null, d ? diskName(d) : "None"), d ? h("small", null, d.model) : null),
    change ? h("button.link", { type: "button", onclick: change, "aria-label": role + ": choose another disk" }, "Change") : null), tag, extra);
}
function eraseTag(d) { return d.content.what === "empty" ? h("div", null, h("span.tag.ok", null, "The disk is empty")) : h("div", null, h("span.tag.bad", null, "Will be erased: " + d.content.text)); }
function keptTag(d) { return h("div", null, h("span.tag.ok", null, "Stays: " + d.content.text)); }

PAGES.disks = function () {
  if (S.scanning) return { middle: true, body: [face("work"), h("h1", null, "Looking at the disks …"), h("p.lead", null, "This only takes a moment.")] };
  var d = L.draft, sys = disk(d.system), data = disk(d.data), bak = disk(d.backup), restore = d.kind === "restore", cards = [], both = d.data === "system", all = members(), b;
  if (all && all.indexOf(null) >= 0) all = null;
  var body = [h("h1", null, "Which disk for what?"), h("p.lead", null, S.ready && !both ? "This is my suggestion. Tap “Change” if you want it differently." : "My suggestion is almost always right. You can change everything.")];
  if (!free().length && !S.ready) {
    return { body: [face("sad", true), h("h1", null, "I cannot find a disk"), h("p.lead", null, "The server needs at least one SSD or hard disk of 64 GB inside that I can be installed on."),
      hint("Turn the server off, check the cables of the disk and start it again. Some computers need “AHCI” instead of “RAID” in the BIOS.", "calm")].concat(others()), bottom: rescan() };
  }
  if (!S.ready && !free().some(function (x) { return x.starts !== false; })) {
    return { body: [face("sad", true), h("h1", null, "Please start it differently once"), h("p.lead", null, "The way the computer was started just now, it would not find the server on this disk later."),
      h("div.card", null, h("ol.do", null, h("li", null, "Turn the server off and on again."), h("li", null, "Press F12 several times while it starts (on some F11, F8 or Esc)."), h("li", null, "In the list, choose the stick with “UEFI” next to it."))),
      hint("If there is no “UEFI”, switch “UEFI” on in the BIOS and “Legacy” or “CSM” off. Or put in a SATA disk.", "calm")].concat(others()), bottom: rescan() };
  }
  if (L.error) body.push(hint(L.error, "bad"));
  if (!S.ready) cards.push(diskCard(both ? "System, photos and files" : "System", sys, sys ? eraseTag(sys) : null, all ? null : function () { choose("system"); }, all && both ? h("p.small", null, "The files share the other part of this disk with the disk below (RAID).") : null));
  if (all) {
    if (both) all = all.slice(1);
    all.forEach(function (x, i) { cards.push(diskCard(both ? "Photos and files, second copy" : "Photos and files, disk " + (i + 1), x, eraseTag(x), null, i === all.length - 1 ? h("p.small", null, raidRoom(members())) : null)); });
  } else if (!both || S.ready) {
    cards.push(both ? diskCardHere() : diskCard("Photos and files", data, !data ? null : d.keep ? keptTag(data) : eraseTag(data), function () { choose("data"); }, data && data.content.keep ? keepSwitch(data) : null));
  }
  if (restore) cards.push(diskCard("Backup", bak, bak ? keptTag(bak) : null));
  else cards.push(diskCard("Backup", bak, bak ? eraseTag(bak) : null, function () { choose("backup"); }, bak ? null : h("p.small", null, all ? "RAID helps when a disk breaks, but not when something is deleted. You can add a backup disk at any time." : "If the disk breaks one day, your files are gone. You can add a backup disk at any time.")));
  body.push(h("div.list", null, raidSwitch(), cards));
  if (both && !S.ready && sys && !all) body.push(more("Why everything on one disk?", bak ? "This keeps the second disk free for the backup. A backup matters more than separate disks." : "Because there is only one suitable disk. The server makes two separate areas on it."));
  body = body.concat(others()); body.push(h("div", null, rescan(true)));
  async function ok() {
    try {
      await busy(b, async function () {
        if (d.keep && data && data.content.locked && !restore) await checkNasKey(data);
        L.reviewed = await ask("review", { draft: d });
        var e = L.reviewed.errors[0]; if (e) { var x = new Error(e); x.say = e; throw x; }
      });
      next();
    } catch (e) { again(); window.scrollTo(0, 0); }
  }
  b = button("Next", ok);
  return { body: body, bottom: b };
};
function diskCardHere() {
  return h("div.card.disk", null, h("div.card-row", null, h("span.blob", null, icon("hard-drive")), h("div.grow", null, h("span.role", null, "Photos and files"), h("b", null, "On the system disk"), h("small", null, "in an encrypted area of their own")),
    h("button.link", { type: "button", onclick: function () { choose("data"); } }, "Change")));
}
function rescan(quiet) { return button("Search again", async function () { L.touched = false; try { await busy(this, function () { return ask("scan"); }); } catch (e) { note(L.error); } poll(); }, quiet ? "quiet" : "soft", "refresh-cw"); }
function others() {
  var d = L.draft, rest = S.disks.filter(function (x) { return [d.system, d.data, d.backup].concat(d.raid).indexOf(x.id) < 0 || !x.id; }).filter(function (x) { return x.role !== "stick" && (x.role !== "system" || !S.ready); });
  if (!rest.length) return [];
  return [more(rest.length === 1 ? "One other disk is left alone" : rest.length + " other disks are left alone",
    h("div.list", null, rest.map(function (x) { return h("div", null, h("b", null, diskName(x)), h("br"), x.model + " · " + x.content.text, x.why ? h("br") : null, x.why); })))];
}
var nasKey = null;
function keepSwitch(d) {
  var box = h("div.list"), restore = L.draft.kind === "restore";
  box.appendChild(h("div.choice", null, h("button", { type: "button", "aria-pressed": String(L.draft.keep), onclick: function () { L.draft.keep = true; L.touched = true; saveDraft(); again(); } }, "Keep"),
    h("button", { type: "button", "aria-pressed": String(!L.draft.keep), onclick: function () { L.draft.keep = false; L.touched = true; saveDraft(); again(); } }, "Erase")));
  if (L.draft.keep && d.content.locked && !restore) {
    nasKey = field({ id: "naskey", code: true, label: "Key of this disk", placeholder: "XXXXX-XXXXX-…", max: 60, value: L.secrets.naskey, hint: "From the emergency sheet: 8 groups of 5 characters.", input: function (i) { groups(i, 5, 8); L.secrets.naskey = i.value; } });
    box.appendChild(nasKey.el);
  }
  if (L.draft.keep && !restore) box.appendChild(h("p.small", null, "Without the backup only the files of the family folder come back. Everything else is encrypted and belongs to the old accounts."));
  return box;
}
async function checkNasKey(d) {
  var k = (L.secrets.naskey || "").trim();
  if (k.replace(/[^0-9A-Za-z]/g, "").length < 40) { var e = new Error(""); e.say = "The key of the old disk is still missing (40 characters, from the emergency sheet)."; throw e; }
  await ask("key", { what: "naskey", disk: d.id, key: k }, 60000);
}
/* choosing: a disk that already has a job swaps it */
function assign(role, id) {
  if (role === "raid") {                       // a running server: the new disk for its RAID
    L.draft.raid = [id]; if (L.draft.backup === id) L.draft.backup = null;
    saveDraft(); closeSheet(); return again();
  }
  var d = L.draft, old = role === "data" && d.data === "system" ? null : d[role];
  if (role === "system") {
    if (d.data === id) d.data = old || "system"; else if (d.backup === id) d.backup = old;
    d.system = id;
  } else if (role === "data") {
    if (d.backup === id && d.kind !== "restore") d.backup = old;
    d.data = id; var x = disk(id); d.keep = !!(x && x.content.keep);
  } else {
    if (id && d.data === id) { d.data = old || "system"; d.keep = false; }
    d.backup = id;
  }
  L.touched = true; L.error = null; saveDraft(); closeSheet(); again();
}
function choose(role) {
  var d = L.draft, now = role === "data" && d.data === "system" ? "system" : role === "raid" ? d.raid[0] : d[role], list = [], restore = d.kind === "restore";
  free().forEach(function (x) {
    if ((restore && x.id === d.source) || (role !== "system" && x.id === d.system && !S.ready) || (role === "backup" && d.raid.length && [d.data].concat(d.raid).indexOf(x.id) >= 0)) return;
    var dead = role === "system" && x.starts === false, small = dead || role === "system" && x.size < S.min.system || role === "raid" && x.size < S.current.raid.need, busyWith = { system: d.system === x.id, data: d.data === x.id, backup: d.backup === x.id };
    var used = role !== "system" && busyWith.system ? "System" : role !== "data" && busyWith.data ? "Photos and files" : role !== "backup" && busyWith.backup ? "Backup" : "";
    list.push(h("button.pick" + (now === x.id ? ".on" : ""), { type: "button", disabled: small, onclick: function () { assign(role, x.id); } }, h("span.blob" + (small ? ".off" : ""), null, icon(KIND[x.kind] || "hard-drive")),
      h("span.grow", null, h("b", null, diskName(x)), h("small", null, x.model), h("small", null, "On it now: " + x.content.text), dead ? h("small", null, "The computer cannot start from this disk this way. Started with “UEFI” it works.") : small ? h("small", null, role === "raid" ? "Too small: it has to be as big as the other disks." : "Too small: the system needs at least 32 GB.") : used ? h("small", null, "Swaps with: " + used) : null), icon(now === x.id ? "check" : "chevron-right")));
  });
  if (role === "data") list.push(choice("hard-drive", S.ready ? "On the system disk" : "On the system disk as well", "An encrypted area of its own on the same disk.", function () { assign("data", "system"); }, now === "system"));
  if (role === "backup") list.push(choice("x", "No backup", "You can add a disk at any time.", function () { assign("backup", null); }, !now));
  if (!list.length) list.push(h("p.small", null, "There is no other disk. Plug one in, then open this again."));
  sheet({ raid: "New disk for the RAID", system: "Disk for the system", data: "Disk for photos and files", backup: "Disk for the backup" }[role],
    { raid: "It takes the place of the broken one. Filling it takes a few hours, the server goes on running meanwhile.", system: "The server itself runs here. Best is an SSD.", data: "Best is the biggest disk.", backup: "Every night an encrypted backup goes onto it. It should be as big as the disk for your files." }[role], list);
}
var before = null;
function sheet(title, text, list) {
  before = document.activeElement;
  var s = h("div.sheet", { role: "dialog", "aria-modal": "true", "aria-label": title }, h("h2", null, title), h("p", null, text), h("div.list", null, list), button("Cancel", closeSheet, "quiet"));
  swap($("#over"), s); $("#over").onclick = function (e) { if (e.target === this) closeSheet(); };
  var f = s.querySelector("button:not([disabled])"); if (f) f.focus({ preventScroll: true });
}
function closeSheet() { if (!$("#over").firstChild) return; swap($("#over")); if (before && before.focus) before.focus({ preventScroll: true }); }
document.addEventListener("keydown", function (e) { if (e.key === "Escape") closeSheet(); });

/* ---------------------------------------------------------------- extras */
var PARTS = [
  ["vaultwarden", "key-round", "Password manager", "All passwords in one place, for everybody in the family. With the Bitwarden apps."],
  ["homeassistant", "house", "Smart home", "Control lights, heating and sensors, with Home Assistant."],
  ["samba", "folder-open", "Network drive", "The family folder shows up on a PC like a normal disk."],
  ["night", "moon", "Night mode and ad filter", "The server can sleep at night. And on the go with a VPN, ads are filtered out."]];
function switches() {
  return h("div.list", null, PARTS.map(function (p) {
    return h("button.switch", { type: "button", role: "switch", "aria-checked": String(L.draft.parts[p[0]]), onclick: function () {
      L.draft.parts[p[0]] = !L.draft.parts[p[0]]; this.setAttribute("aria-checked", String(L.draft.parts[p[0]])); saveDraft(); if (S.mode === "change") again(); } },
    h("span.blob", null, icon(p[1])), h("span.grow", null, h("b", null, p[2]), h("small", null, p[3] + (p[0] === "homeassistant" && S.ram < 3.5 ?
      " Needs at least 4 GB of memory, this computer only has " + Math.max(1, Math.round(S.ram)) + " GB." : ""))), h("i"));
  }));
}
PAGES.extras = function () {
  return { body: [h("h1", null, "What should it be able to do?"), h("p.lead", null, "Photos, files, calendar and backup are always included. You can turn the rest on and off later as well."), switches(),
    more("More about this", "You set the times of the night mode later in the administration under “Automations”. Until then the server stays on day and night.")], bottom: button("Next", async function () {
      try { await busy(this, async function () { L.reviewed = await ask("review", { draft: L.draft }); }); next(); } catch (e) { note(L.error); } }) };
};

/* ---------------------------------------------------------------- a server that already runs: parts on and off, add a backup disk */
PAGES.change = function () {
  var d = L.draft, c = S.current, changed = PARTS.some(function (p) { return d.parts[p[0]] !== c.parts[p[0]]; }) || !!d.backup || d.raid.length > 0, bak = disk(d.backup), fresh = disk(d.raid[0]), b;
  var body = [h("h1", null, "What should your server be able to do?"), h("p.lead", null, "Turn parts on or off. Turning off erases nothing: when you turn something on again, everything is still there."), switches()];
  function pick(role) { return function () { if (!S.scanning) { ask("scan").catch(function () {}); choose(role); } }; }
  if (c.raid && c.raid.missing) body.push(h("h2", null, "RAID"), fresh ? diskCard("New disk for the RAID", fresh, eraseTag(fresh), pick("raid")) :
    choice("hard-drive", "Replace the broken disk", S.scanning ? "Looking at the disks …" : "One disk of your RAID is missing. Your files are all there, but the next disk must not break. Put in a new one and choose it here.", pick("raid")));
  if (!c.backup) body.push(h("h2", null, "Backup"), bak ? diskCard("New backup disk", bak, eraseTag(bak), function () { choose("backup"); }) :
    choice("database-backup", "Add a backup disk", S.scanning ? "Looking at the disks …" : "Your server has none yet. Plug in a disk, then it backs itself up every night.", pick("backup")));
  b = button("Next", async function () { try { await busy(this, async function () { L.reviewed = await ask("review", { draft: d }); var e = L.reviewed.errors[0]; if (e) { var x = new Error(e); x.say = e; throw x; } }); next(); } catch (e) { note(L.error); } });
  b.disabled = !changed;
  return { body: body, bottom: b };
};

/* ---------------------------------------------------------------- the one confirmation */
PAGES.check = function () {
  var r = L.reviewed, d = L.draft, sys = disk(d.system), data = disk(d.data), bak = disk(d.backup), change = S.mode === "change", b;
  if (!r) {                                    // after a reload
    ask("review", { draft: d }).then(function (x) { L.reviewed = x; again(); }).catch(function (e) { L.error = e.say || ""; setTimeout(function () { if (L.page === "check") again(); }, 2000); });
    return { middle: true, body: [face("work"), h("p.lead", null, "One moment …")] };
  }
  var missing = r.missing.filter(function (k) { return !L.secrets[k]; });
  if (missing.length) {                        // after this page is drawn, or it would cover the one we go to
    setTimeout(function () { if (L.page === "check") { go({ pin: "you", backupkey: "key", naskey: "disks" }[missing[0]]); note("Please type it in again: for safety I do not remember it."); } }, 0);
    return { middle: true, body: [face("work")] };
  }
  var li = function (name, text) { return h("li", null, icon(name), h("div", null, text)); }, lines = [], on = PARTS.filter(function (p) { return d.parts[p[0]]; }).map(function (p) { return p[2]; });
  var name = function (x) { return h("b", null, diskName(x)); }, all = members(), fresh = change && disk(d.raid[0]);
  if (change) {
    PARTS.forEach(function (p) { if (d.parts[p[0]] !== S.current.parts[p[0]]) lines.push(li(p[1], [h("b", null, p[2]), d.parts[p[0]] ? " is turned on." : " is turned off. The data stays."])); });
    if (fresh) lines.push(li("hard-drive", ["A new disk takes the place of the broken one in the RAID: ", name(fresh), "."]));
    if (bak) lines.push(li("database-backup", ["Every night an encrypted backup goes onto the backup disk (", name(bak), ")."]));
  } else {
    if (sys) lines.push(li("server", ["The system goes onto this disk: ", name(sys), "."]));
    lines.push(li("images", d.kind === "restore" ? d.keep ? "Your photos and files stay on the old disk. The rest comes from the backup." : ["Everything from the backup comes back", all ? ", onto " + all.length + " disks together (RAID)" : data ? [": ", name(data)] : "", "."] :
      ["Your photos and files are kept encrypted ", all ? "on " + all.length + " disks together (RAID). One of them may break" : data ? ["on this disk: ", name(data)] : "on the same disk, in an area of their own", "."]));
    lines.push(li("database-backup", bak ? ["Every night an encrypted backup goes onto the backup disk: ", name(bak), "."] : "Without a backup disk there is no backup."));
    if (d.kind === "new") {
      if (on.length) lines.push(li("circle-check", "Also: " + on.join(", ") + "."));
      lines.push(li("user", ["Your account is called ", h("b", null, d.name), "."]));
    }
  }
  var body = [h("h1", null, change ? "What changes" : "What happens now"),
    h("p.lead", null, change ? "This takes a few minutes. Some websites are briefly unavailable meanwhile." : d.kind === "restore" ? "How long it takes depends on how much data you have. There is nothing else to do." : "It takes about a quarter of an hour. There is nothing else to do."),
    h("div.card", null, h("ul.plan", null, lines))];
  r.hints.forEach(function (t) { body.push(hint(t)); });
  var full = r.erase.filter(function (x) { return !x.empty; }), serious = r.erase.filter(function (x) { return x.serious; }), ticks = [];
  function tick(text) {
    var t = h("button.tick", { type: "button", role: "checkbox", "aria-checked": "false", onclick: function () { this.setAttribute("aria-checked", String(this.getAttribute("aria-checked") !== "true")); this.classList.remove("nag"); } }, h("i", null, icon("check")), h("span", null, text));
    ticks.push(t); return t;
  }
  if (full.length) {
    body.push(h("div.card.erase", null, h("h2", null, full.length === 1 ? "This disk will be erased completely" : "These disks will be erased completely"),
      h("ul.plan", null, full.map(function (x) { return li("hard-drive", [h("b", null, x.kind_text + ", " + x.size_text), h("small", null, x.model), h("small", null, "On it now: " + x.text)]); }))));
    body.push(tick(full.length === 1 ? "Yes, everything on this disk may be erased." : "Yes, everything on these disks may be erased."));
  }                                            // empty disks: nothing gets lost, the button is the yes
  serious.forEach(function (x) { body.push(tick("Yes, “" + x.text + "” on the " + x.kind_text + " with " + x.size_text + " will be erased for good as well. I no longer need it.")); });
  if (L.error) body.push(hint(L.error, "bad"));
  b = button(change ? "Apply" : "Set up now", async function () {
    var open = ticks.filter(function (t) { return t.getAttribute("aria-checked") !== "true"; });
    if (open.length) { open.forEach(function (t) { t.classList.remove("nag"); void t.offsetWidth; t.classList.add("nag"); }); open[0].scrollIntoView({ block: "center", behavior: "smooth" }); return note("Please tick the box first."); }
    var ids = function (l) { return l.map(function (x) { return x.id; }); };
    try {
      await busy(b, function () { return ask("start", { draft: d, erase: ids(r.erase), serious: ids(serious), secrets: L.secrets }, 60000); });
      L.reviewed = null; poll();
    } catch (e) { L.reviewed = null; again(); note(L.error); }
  });
  return { body: body, bottom: b };
};

/* ---------------------------------------------------------------- progress */
function leftText(s) { if (s < 75) return "Almost there"; var m = Math.round(s / 60); return m < 90 ? "About " + m + " minutes left" : "About " + Math.round(m / 60) + " hours left"; }
PAGES.run = function () {
  var R = 116, round = 2 * Math.PI * R, ring = document.createElement("span"), look = h("div"), title = h("h1"), percent = h("div.percent"), text = h("p.lead.busy-text", { "aria-live": "polite" }), left = h("p.small"), box = h("div.list"), list = h("ul.steps"), was = "";
  ring.innerHTML = '<svg viewBox="0 0 244 244"><circle class="track" cx="122" cy="122" r="116"/><circle class="value" cx="122" cy="122" r="116"/></svg>'; ring = ring.firstChild;
  var value = ring.querySelector(".value"); value.style.strokeDasharray = round; value.style.strokeDashoffset = round;
  var how = more("What is happening?", list);
  function update() {
    var r = S.run, waiting = r.need.length > 0, lost = L.lost && Date.now() - L.lost > 6000, restart = S.stage === "restart" || r.step === "restart" || (lost && r.step === "to-disk");
    var mood = r.error ? "sad" : restart || lost ? "sleep" : waiting ? "hello" : "work";
    if (look.className !== mood) { look.className = mood; swap(look, h("div.ring", null, ring, face(mood))); }
    var page = document.querySelector(".page"); if (page) page.classList.toggle("halt", !!(r.error || waiting || lost));
    value.style.strokeDashoffset = round * (1 - Math.max(2, r.percent) / 100);
    swap(percent, String(Math.round(r.percent)), h("small", null, "%"));
    title.textContent = r.error ? "Something did not work" : waiting ? "I need you for a moment" : restart ? "The server restarts" : lost ? "Waiting for the server" : r.kind === "restore" ? "Your server is coming back" : r.kind === "change" ? "Changing everything over" : "Your server is being set up";
    text.textContent = r.error ? r.error.text : waiting ? "For safety I do not store this. Please type it in once more, then it goes on." :
      restart ? "This takes one to two minutes. Afterwards this page goes on by itself." + (r.keep_stick ? " The stick may stay plugged in." : "") :
      lost ? "It is not answering at the moment. I keep trying by myself." : r.text;
    left.textContent = r.error || waiting || restart || lost ? "" : leftText(r.left);
    swap(list, r.steps.map(function (x) { return h("li." + x.state, null, h("i", null, icon("check")), x.title); }));
    var kind = r.error ? "error/" + r.error.step + r.error.text : r.wants.filter(function (k) { return !L.secrets[k]; }).length || waiting ? "need/" + r.need.join() + r.wants.join() : lost && Date.now() - L.lost > 150000 ? "lost" : "calm" + r.kind;
    if (kind === was) return;
    was = kind; swap(box);
    if (r.error) box.appendChild(trouble(r));
    else if (kind.indexOf("need") === 0) box.appendChild(needs(r, waiting));
    else if (kind === "lost") box.appendChild(hint("Look at the screen of the server. Does it show another address? Then scan the QR code once more, it goes on exactly there.", "calm"));
    else box.appendChild(h("p.small", null, "You may close this page and put the phone away. The QR code on the screen brings you back."));
  }
  var p = { middle: true, look: "running", body: [look, percent, title, text, left, box, how], update: update };
  setTimeout(update, 0);
  return p;
};
function trouble(r) {
  var log = h("pre.log", null, "One moment …"), first = true;
  var det = more("More about this", "These are the last lines of the log. They help somebody who knows servers. PIN and keys are never in it.", log,
    button("Copy the log", function () { copy(log.textContent); }, "soft", "copy"),
    r.steps.some(function (s) { return s.id === "admin" && s.state === "done"; }) ? null : button("Answer the questions again", async function () { try { await busy(this, function () { return ask("over"); }); L.draft = null; poll(); } catch (e) { note(L.error); } }, "quiet"));
  det.ontoggle = function () { if (det.open && first) { first = false; ask("log").then(function (a) { log.textContent = a.log.join("\n") || "No lines yet."; log.scrollTop = 1e6; }).catch(function () { first = true; }); } };
  return h("div.list", null, button("Try again", async function () {
    ({ disks: ["naskey"], restore: ["backupkey"], admin: ["pin"] }[r.error.step] || []).forEach(function (k) { delete L.secrets[k]; });
    try { await busy(this, function () { return ask("retry"); }); poll(); } catch (e) { note(L.error); } }, "", "refresh-cw"), det);
}
function needs(r, waiting) {
  var open = (waiting ? r.need : r.wants).filter(function (k) { return !L.secrets[k]; }), f = {}, b;
  var T = { pin: ["Your PIN", 4], backupkey: ["Backup key", 32], naskey: ["Key of the old disk", 40] };
  if (!open.length) return h("p.small", null, "One moment …");
  open.forEach(function (k) { f[k] = field({ id: "n-" + k, secret: k === "pin", code: k === "backupkey" || k === "naskey", label: T[k][0], input: function (i) { if (k === "backupkey") groups(i, 4, 8); if (k === "naskey") groups(i, 5, 8); } }); });
  function ok() {
    var give = {};
    for (var i = 0; i < open.length; i++) { var v = f[open[i]].input.value; if (v.length < T[open[i]][1]) return f[open[i]].bad("At least " + T[open[i]][1] + " characters."); give[open[i]] = v; }
    busy(b, async function () { await ask("secret", { secrets: give }); for (var k in give) L.secrets[k] = give[k]; }).then(poll).catch(function () { f[open[0]].bad(L.error); });
  }
  b = button("Next", ok);
  return h("form.card.list", { autocomplete: "off", novalidate: true, onsubmit: function (e) { e.preventDefault(); ok(); } }, waiting ? null : h("p.small", null, "One thing is missing so that I can finish everything. For safety it was not stored."), open.map(function (k) { return f[k].el; }), b);
}

/* ---------------------------------------------------------------- the end: emergency sheet */
function rows(x) {                             // one list for the page, the paper, the file and the clipboard
  var out = [["Server", [["Start page", "https://" + x.ip], ["Administration", "https://" + x.ip + ":8444", x.adminpw ? "Here you create accounts for your family. Name: admin" : "Name: admin, the password is the old one"]]
    .concat(x.adminpw ? [["Administration password", x.adminpw, "", true]] : [], [["Server-Code", x.code, "An app asks for it when you sign in for the first time.", true]])]];
  var keys = [["Backup key", x.backupkey, x.backup ? "It brings the whole server back from the backup." : "You need it as soon as there is a backup disk.", true]];
  if (x.naskey) keys.push(["Key of the data disk", x.naskey, "Opens the encrypted disk on another computer.", true]);
  out.push(["Key", keys]);
  if (x.syspw) out.push(["For emergencies at the server itself (screen and keyboard)", [["User", x.sysuser, "", true], ["Password", x.syspw, "", true]]]);
  return out;
}
function plainText(x) {
  return "EMERGENCY SHEET OF THE BCC SERVER\nDate: " + x.date + "\n\n" + rows(x).map(function (s) { return s[0] + "\n" + s[1].map(function (r) { return "  " + r[0] + ": " + r[1] + (r[2] ? "\n    (" + r[2] + ")" : ""); }).join("\n"); }).join("\n\n") +
    "\n\nWhoever has this sheet can reach the data of the server. Please keep it safe, not next to the server.\n";
}
function copy(text) {
  function old() {                             // navigator.clipboard does not exist on http pages
    var t = h("textarea", { readonly: true }); t.value = text; t.style.position = "fixed"; t.style.opacity = "0"; document.body.appendChild(t);
    t.select(); t.setSelectionRange(0, text.length); var ok = false;
    try { ok = document.execCommand("copy"); } catch (e) { /* not allowed */ }
    document.body.removeChild(t); note(ok ? "Copied." : "Copying does not work here. Use “Save as a file”."); return ok;
  }
  if (navigator.clipboard && window.isSecureContext) navigator.clipboard.writeText(text).then(function () { note("Copied."); }, old); else old();
}
function qrImage(svg, alt) { return h("img", { alt: alt, src: "data:image/svg+xml;base64," + btoa(unescape(encodeURIComponent(svg))) }); }
/* A small PDF, one A4 page: opens on every device and prints well. */
function pdf(x) {
  var y = 780, out = [], esc = function (t) {
    return t.replace(/[^\x20-\xff]/g, function (c) { return { "„": "\x84", "“": "\x93", "”": "\x94", "–": "\x96", "’": "\x92", "…": "\x85" }[c] || "?"; }).replace(/[\\()]/g, "\\$&"); };
  function line(t, font, size, left, gap, grey) { y -= gap; out.push("BT /" + font + " " + size + " Tf " + (grey ? ".38 .36 .44" : "0 0 0") + " rg " + left + " " + y + " Td (" + esc(t) + ") Tj ET"); }
  out.push(".38 .19 .87 rg 50 " + (y - 2) + " 495 4 re f");
  line("Emergency sheet of your BCC server", "F2", 20, 50, 40); line("Date: " + x.date, "F1", 10.5, 50, 18, true);
  rows(x).forEach(function (s) {
    line(s[0], "F2", 13, 50, 38); out.push(".8 .78 .86 rg 50 " + (y - 7) + " 495 .8 re f"); y -= 4;
    s[1].forEach(function (r) { line(r[0], "F1", 10.5, 50, 22, true); out.push("BT /" + (r[3] ? "F3" : "F2") + " 11.500 Tf 0 0 0 rg 195 " + y + " Td (" + esc(r[1]) + ") Tj ET"); if (r[2]) line(r[2], "F1", 9.5, 195, 13, true); });
  });
  line("Whoever has this sheet can reach the data of the server.", "F2", 11, 50, 46); line("Please keep it safe: with your important papers, not next to the server.", "F1", 11, 50, 16);
  if (x.appqr) {
    var m, one = /<rect x="(\d+)" y="(\d+)" width="(\d+)" height="1"/g, u = 3.2, top = y - 26;
    out.push("0 0 0 rg"); while ((m = one.exec(x.appqr))) out.push((50 + m[1] * u).toFixed(1) + " " + (top - (+m[2] + 1) * u).toFixed(1) + " " + (m[3] * u).toFixed(1) + " " + u + " re f");
    line("QR code for the apps", "F2", 11, 165, 40); line("In a BCC app, tap “Scan the QR code of the server”.", "F1", 11, 165, 16);
  }
  var font = function (n) { return "<</Type/Font/Subtype/Type1/BaseFont/" + n + "/Encoding/WinAnsiEncoding>>"; }, s = out.join("\n"), file = "%PDF-1.4\n%\xe2\xe3\xcf\xd3\n", at = [], objects = ["<</Type/Catalog/Pages 2 0 R>>", "<</Type/Pages/Kids[3 0 R]/Count 1>>",
    "<</Type/Page/Parent 2 0 R/MediaBox[0 0 595 842]/Contents 4 0 R/Resources<</Font<</F1 5 0 R/F2 6 0 R/F3 7 0 R>>>>>>", "<</Length " + s.length + ">>\nstream\n" + s + "\nendstream", font("Helvetica"), font("Helvetica-Bold"), font("Courier-Bold")];
  objects.forEach(function (o, i) { at.push(file.length); file += (i + 1) + " 0 obj\n" + o + "\nendobj\n"; });
  var end = file.length;
  file += "xref\n0 " + (at.length + 1) + "\n0000000000 65535 f \n" + at.map(function (n) { return ("0000000000" + n).slice(-10) + " 00000 n \n"; }).join("") + "trailer\n<</Size " + (at.length + 1) + "/Root 1 0 R>>\nstartxref\n" + end + "\n%%EOF\n";
  var b = new Uint8Array(file.length); for (var i = 0; i < file.length; i++) b[i] = file.charCodeAt(i) & 255;
  return b;
}
function save(x) {
  var a = h("a", { href: URL.createObjectURL(new Blob([pdf(x)], { type: "application/pdf" })), download: "BCC-emergency-sheet.pdf" });
  document.body.appendChild(a); a.click(); document.body.removeChild(a); note("Saved: BCC-emergency-sheet.pdf");
}
function print(x) {
  var qr = x.appqr ? qrImage(x.appqr, "") : null, go = function () { window.print(); };
  swap($("#paper"), h("h1", null, "Emergency sheet of your BCC server"), h("p", null, "Date: " + x.date), rows(x).map(function (s) {
    return [h("h2", null, s[0]), h("table", null, s[1].map(function (r) { return h("tr", null, h("td", null, r[0]), h("td" + (r[3] ? ".mono" : ""), null, r[1], r[2] ? h("small", null, h("br"), r[2]) : null)); }))]; }),
    h("p", null, "Whoever has this sheet can reach the data of the server. Please keep it safe: with your important papers, not next to the server."),
    qr ? [h("p", null, h("b", null, "QR code for the apps: "), "In a BCC app, tap “Scan the QR code of the server”."), qr] : null);
  if (qr && qr.decode) qr.decode().then(go, go); else go();
}
PAGES.finish = function () {
  var x = L.sheet, b, t;
  if (!x) return { middle: true, body: [face("happy"), h("p.lead", null, "One moment …")] };
  if (S.kind === "change") {
    b = button("Done", async function () { try { await busy(b, function () { return ask("done", { saved: true }); }); L.over = true; show(); } catch (e) { note(L.error); } });
    return { middle: true, body: [face("happy"), h("h1", null, "Everything is changed"), h("p.lead", null, "Your server runs with the new settings. The assistant now tidies itself away.")], bottom: b };
  }
  t = h("button.tick", { type: "button", role: "checkbox", "aria-checked": String(L.saved), onclick: function () { L.saved = !L.saved; this.setAttribute("aria-checked", String(L.saved)); this.classList.remove("nag"); } }, h("i", null, icon("check")), h("span", null, "I keep it in a safe place."));
  b = button("Next", async function () {
    if (!L.saved) { t.classList.remove("nag"); void t.offsetWidth; t.classList.add("nag"); t.scrollIntoView({ block: "center", behavior: "smooth" }); return note("Save or print the emergency sheet first."); }
    try { await busy(b, function () { return ask("done", { saved: true }, 30000); }); L.over = true; show(); } catch (e) { note(L.error); }
  });
  var notes = (S.notes || []).length ? h("div.card", null, h("h2", null, "Good to know"), h("ul.plan", null, S.notes.map(function (t) { return h("li", null, icon("info"), h("div", null, t)); }))) : null;
  return { body: [face("happy"), h("h1", null, x.kind === "restore" ? "Your server is back!" : "Your server is ready!"),
    h("p.lead", null, "One last thing: this is your emergency sheet. It gets you to your data if something breaks one day. You only see it now."),
    h("div.card", null, rows(x).map(function (s) { return [h("h2", null, s[0]), h("dl.facts", null, s[1].map(function (r) { return [h("dt", null, r[0]), h("dd" + (r[3] ? ".mono" : ""), null, r[1], r[2] ? h("small", null, r[2]) : null)]; }))]; })),
    button("Save as a file", function () { save(x); }, "", "download"),
    h("div.row", null, button("Print", function () { print(x); }, "soft", "printer"), button("Copy", function () { copy(plainText(x)); }, "soft", "copy")),
    hint("Whoever has the sheet can reach your data. Keep it with your important papers or in a password manager, not next to the server.", "calm", "shield-check"), t, notes], bottom: b };
};

/* ---------------------------------------------------------------- the end: this device and all the others */
function system() {
  var u = navigator.userAgent;
  if (/Android/i.test(u)) return "android";
  if (/iPhone|iPad|iPod/i.test(u) || (/Macintosh/.test(u) && navigator.maxTouchPoints > 1)) return "apple";
  return /Windows/i.test(u) ? "windows" : /Macintosh/.test(u) ? "mac" : "linux";
}
PAGES.next = function () {
  var x = L.sheet || { ip: location.hostname, code: "" }, mine = system(), connect = "http://" + x.ip + "/";
  var get = function (text, href, kind) { return h("a.btn" + (kind || ""), { href: href, target: "_blank", rel: "noreferrer" }, icon("download"), text); };
  var app = ["Download the app and open the file. If your phone asks, allow “Install from this source”.", "Tap “Connect the app” here. Then it knows your server.", "Sign in to the app with your name and PIN."];
  function steps(list) { return h("ol.do", null, list.map(function (t) { return h("li", null, t); })); }
  function link(name, title, text, port) { return h("a", { href: "https://" + x.ip + (port ? ":" + port : ""), target: "_blank", rel: "noreferrer" }, icon(name), h("span", null, title, h("small", null, text)), icon("external-link")); }
  if (S && S.kind === "change") return { middle: true, body: [face("happy"), h("h1", null, "Done"), h("p.lead", null, "You can close this page.")] };
  var parts = x.parts || {};
  return { body: [h("h1", null, "What to do next"), h("p.lead", null, "The assistant has said goodbye, your server is running. This page stays open until you close it."),
    mine === "android" ? h("div.card", null, h("h2", null, "1. The BCC app on this phone"), steps(app), get("Download the BCC app", "http://" + x.ip + "/bcc.apk"),
      x.code ? h("a.btn.soft", { href: "bccserver:" + x.ip + "/" + x.code }, icon("smartphone"), "Connect the app") : null,
      h("p.small", null, "The app does not open? Then type into it the address ", h("b.nowrap", null, x.ip), " and the server code from below.")) :
      h("div.card", null, h("h2", null, "1. Introduce the server to this device"), h("p.small", null, "Otherwise the browser warns you about your server. The page guides you step by step and shows a green tick when it has worked."),
        h("a.btn", { href: connect, target: "_blank", rel: "noreferrer" }, icon("shield-check"), "Connect this device")),
    x.code ? h("div.card", null, h("h2", null, "2. Connect more phones and apps"), h("p.small", null, "In any BCC app, tap “Scan the QR code of the server” and scan this code:"),
      x.appqr ? h("div.qr", null, qrImage(x.appqr, "QR code for the apps")) : null, h("p.small", null, "Without a camera: if the app asks for the server code, type it in. Both are also on the emergency sheet and in the administration under Settings → “Connect devices”."),
      h("span.big.mono", null, x.code), button("Copy the code", function () { copy(x.code); }, "soft", "copy")) : null,
    h("div.card", null, h("h2", null, "3. Your server"), h("div.links", null, link("house", "Start page", "All areas, all apps and guides"), link("images", "Photos, files, calendar", "Sign in with your name and PIN", 8443),
      link("shield-check", "Administration", "Create accounts for the family. Name and password are on the sheet", 8444), parts.vaultwarden ? link("key-round", "Password manager", "Guide on the start page", 8445) : null, parts.homeassistant ? link("lightbulb" in ICONS ? "lightbulb" : "house", "Smart home", "Home Assistant, sign in with your name and PIN", 8446) : null),
      mine === "android" ? h("p.small", null, "Do you want to open the server in the browser as well? ", h("a", { href: connect, target: "_blank", rel: "noreferrer" }, "Connect this phone for it"), ". The app does not need it.") : null),
    x.qr ? h("div.card", null, h("h2", null, "4. iPhone, tablet and computer"), h("p.small", null, "On the same Wi-Fi, scan it with the camera or open ", h("b.nowrap", null, connect), " in the browser. The page shows the steps for each device."), h("div.qr", null, qrImage(x.qr, "QR code to connect devices"))) : null,
    h("div.card", null, h("h2", null, "On the go"), h("p.small", null, "Your server cannot be reached from the internet, on purpose. With the VPN of your router (a FRITZ!Box for example) you still get in, the guide for it is short."),
      h("div.links", null, h("a", { href: "https://" + x.ip + "/#unterwegs", target: "_blank", rel: "noreferrer" }, icon("house"), h("span", null, "Reach the server on the go"), icon("external-link"))))] };
};

/* ================================================================ start */
window.addEventListener("beforeunload", function (e) { if (S && S.stage === "finish" && !L.saved && S.kind !== "change") { e.preventDefault(); e.returnValue = ""; } });
window.addEventListener("hashchange", function () { var c = Channel.normalise(location.hash.slice(1)); if (c && c !== net.code) location.reload(); });
document.addEventListener("visibilitychange", function () { if (!document.hidden && S && !L.over) poll(); });
var first = Channel.normalise(location.hash.slice(1));
if (first) connect(first); else PAGES.connect();
})();
