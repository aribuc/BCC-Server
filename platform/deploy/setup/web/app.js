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
/* h("button.btn", {onclick: ...}, "Weiter") - text is always text, never HTML */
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
  if (n >= 995e9) return String(Math.round(n / 1e11) / 10).replace(".", ",") + " TB";
  return n >= 995e6 ? Math.round(n / 1e9) + " GB" : "unter 1 GB";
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
  var s = L.draft.kind === "restore" ? S.suggest.restore : S.suggest["new"];
  if (!s) return;
  L.draft.system = s.system; L.draft.data = s.data; L.draft.keep = s.keep; L.draft.backup = s.backup;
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
  if (!L.touched) { if (!d.data || !ok(d.system) || !ok(d.data) || !ok(d.backup)) applySuggestion(); return; }
  if (!ok(d.system) || !ok(d.data) || !ok(d.backup)) { applySuggestion(); L.touched = false; if (L.page === "disks") note("Eine Platte ist nicht mehr da. Ich habe neu gewählt."); }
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
    note("Gefunden: Der Server hat jetzt die Adresse " + found.slice(7).split(":")[0] + ".");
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
    h("div.top", null, at > 0 ? h("button.back", { type: "button", "aria-label": "Zurück", onclick: back }, icon("arrow-left")) : null,
      dots ? h("div.dots", { role: "img", "aria-label": "Schritt " + at + " von " + (t.length - 1) }, dots) : null), body);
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
  catch (e) { L.error = e.say || (e.wrong ? "Der Code stimmt nicht mehr. Scanne ihn bitte noch einmal vom Bildschirm." : "Keine Verbindung zum Server. Bist du noch im WLAN zu Hause?"); throw e; }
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
  if (hide) box.appendChild(h("button", { type: "button", "aria-label": "Anzeigen", onclick: function () {
    var on = box.classList.toggle("hide"); if (i.type !== "text" || !on) i.type = on && i.autocomplete === "new-password" ? "password" : "text";
    this.setAttribute("aria-label", on ? "Anzeigen" : "Verbergen"); swap(this, icon(on ? "eye" : "eye-off")); i.focus(); } }, icon("eye")));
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
  var box = field({ id: "code", code: true, label: "Code vom Bildschirm", placeholder: "XXXX-XXXX-XXXX-XXXX", max: 24,
    hint: "16 Zeichen, sie stehen neben dem QR-Code.", input: function (i) { groups(i, 4, 4); if (Channel.normalise(i.value)) send(); } }), left = 0;
  shown = { key: "connect", update: null }; lastPage = -1;
  function send() {
    var c = Channel.normalise(box.input.value);
    if (left > 0) return;
    if (!c) return box.bad("Das sind noch keine 16 Zeichen. Schau noch einmal auf den Bildschirm.");
    connect(c);
  }
  put({ form: send, body: [h("div", null, face(e && e.wrong ? "sad" : "hello", true)), h("h1", null, "Mit dem Server verbinden"),
    h("p.lead", null, "Auf dem Bildschirm am Server stehen ein QR-Code und ein Code mit 16 Zeichen. Am schnellsten geht es, wenn du den QR-Code mit der Kamera scannst."), box.el],
    bottom: button("Verbinden", send) }, "", true);
  if (e && e.wrong) {
    left = e.wait || 0;
    (function count() {
      box.bad(left > 0 ? "Zu viele falsche Versuche. Weiter geht es in " + left + (left === 1 ? " Sekunde." : " Sekunden.") : "Der Code passt nicht. Schau auf den Bildschirm: Vielleicht steht dort jetzt ein neuer.");
      if (left-- > 0) setTimeout(function () { if (shown.key === "connect") count(); }, 1000);
    })();
  }
};
async function connect(code) {
  net.code = code; net.keys = null; S = null; L.draft = null;
  if (location.hash.slice(1) !== code) history.replaceState(null, "", "#" + code);
  if (!shown.key) swap($("#app"), h("div.page", null, h("div.body.middle", null, face("sleep"), h("p.lead", null, "Ich verbinde mich mit deinem Server …"))));
  try { await ask("state"); } catch (e) {
    if (e.wrong) return PAGES.connect(e);
    if (net.code === code && !S) { swap($("#app"), h("div.page", null, h("div.body.middle", null, face("sleep"), h("h1", null, "Ich finde deinen Server nicht"),
      h("p.lead", null, "Ist dieses Gerät im WLAN zu Hause (nicht im Gast-WLAN)? Ist der Server an? Ich versuche es von selbst weiter."))));
      await later(2500); if (net.code === code) return connect(code); }
    return;
  }
  shown.key = null; poll();
}

/* ---------------------------------------------------------------- hello */
PAGES.hello = function () {
  if (S.mode === "change") return PAGES.change();
  var src = S.sources[0], body = [face("hello"), h("h1", null, "Hallo! Ich bin dein neuer Server."),
    h("p.lead", null, "Du beantwortest ein paar kurze Fragen, danach richte ich mich von selbst ein. Das dauert ungefähr eine Viertelstunde.")];
  function start(kind) {
    if (L.draft.kind !== kind) L.touched = false;
    L.draft.kind = kind; L.draft.source = kind === "restore" ? src.disk : null; L.draft.version = null;
    if (!S.scanning && !L.touched) applySuggestion();
    next();
  }
  if (src && !S.scanning) body.push(h("div.list", null,
    choice("archive-restore", "Aus Backup wiederherstellen", "Ich habe eine Backup-Platte gefunden (" + src.size_text + "). Danach ist alles wieder da: Konten, Fotos, Dateien und Einstellungen.", function () { start("restore"); }),
    choice("server", "Neu einrichten", "Ein leerer Server, alles von vorn.", function () { start("new"); })));
  body.push(more("Mehr dazu", "Nichts geht ins Internet: Alles, was du später speicherst, bleibt bei dir zu Hause und wird verschlüsselt.",
    "Gelöscht wird erst etwas, wenn du es am Ende ausdrücklich bestätigst. Bis dahin kannst du alles in Ruhe anschauen.",
    S.scanning || src ? null :
      "Du hast ein Backup von einem anderen BCC-Server? Dann steck die Backup-Platte an und tippe hier auf „Noch einmal suchen“.",
    !S.scanning && !src ? button("Noch einmal suchen", async function () { await busy(this, function () { return ask("scan"); }); poll(); }, "soft", "refresh-cw") : null));
  var b = src ? null : button(S.scanning ? "Ich schaue mich kurz um …" : "Neu einrichten", function () { start("new"); });
  if (S.scanning) { b = b || button("Ich schaue mich kurz um …"); b.disabled = true; b.classList.add("busy"); }
  return { middle: true, body: body, bottom: b };
};
function choice(name, title, text, onclick, on) {
  return h("button.pick" + (on ? ".on" : ""), { type: "button", onclick: onclick }, h("span.blob", null, icon(name)), h("span.grow", null, h("b", null, title), h("small", null, text)), icon(on ? "check" : "chevron-right"));
}

/* ---------------------------------------------------------------- name and PIN, password for the Verwaltung */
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
    if (a.length < o.min) { first.bad(a ? "Das ist zu kurz. Nimm mindestens " + o.min + " Zeichen." : "Bitte ausfüllen."); return false; }
    if (a !== b) { grow(); second.bad(b ? "Das ist nicht dasselbe wie oben. Schau mit dem Auge rechts nach." : "Bitte zur Sicherheit noch einmal eingeben."); return false; }
    L.secrets[o.key] = a; return true;
  } };
}
PAGES.you = function () {
  var name = field({ id: "name", label: "Dein Name", placeholder: "z. B. anna", max: 40, value: L.draft.name, hint: "Kleinbuchstaben und Ziffern, ohne Leerzeichen.",
    input: function (i) { var at = i.selectionStart === i.value.length, v = nameFrom(i.value); if (at && i.value !== v) i.value = v; } });
  var pin = twice({ id: "pin", key: "pin", min: 4, label: "Deine PIN", label2: "PIN noch einmal", hint: "Mindestens 4 Zeichen, auch Buchstaben gehen. Länger ist sicherer." });
  function ok() {
    var n = nameFrom(name.input.value); name.input.value = n;
    if (n.length < 2 || !/^[a-z]/.test(n)) return name.bad(n ? "Mindestens 2 Zeichen, am Anfang ein Buchstabe." : "Wie heißt du?");
    if (["root", "nas", "admin", "fbadmin", "bccsysusr", "users", "familie", "trash"].indexOf(n) >= 0) return name.bad("Den Namen „" + n + "“ braucht der Server selbst. Nimm bitte einen anderen.");
    L.draft.name = n;
    if (!pin.take()) return;
    if (/^(.)\1*$|^(0123|1234|12345|123456|4321)$/.test(L.secrets.pin) && !L.again.pin) { L.again.pin = true; return note("Diese PIN errät jeder schnell. Nimm lieber eine andere, oder tippe noch einmal auf „Weiter“."); }
    next();
  }
  return { form: ok, body: [h("h1", null, "Wer bist du?"), h("p.lead", null, "Mit Name und PIN meldest du dich später überall an: in den Apps, auf den Webseiten und am Netzlaufwerk."),
    name.el, pin.el, secretNote()], bottom: button("Weiter", ok) };
};
function secretNote() {
  return h("p.small", null, "Zeigt der Browser „Nicht sicher“ an? Das ist hier in Ordnung. Was du eintippst, wird mit dem Code vom Bildschirm verschlüsselt.");
}

/* ---------------------------------------------------------------- backup key and which night */
function when(t) {
  var d = new Date(typeof t === "number" ? t * 1000 : t), day = new Date(), days = Math.round((new Date(day.getFullYear(), day.getMonth(), day.getDate()) - new Date(d.getFullYear(), d.getMonth(), d.getDate())) / 864e5);
  if (isNaN(d)) return String(t);
  var clock = ("0" + d.getHours()).slice(-2) + ":" + ("0" + d.getMinutes()).slice(-2) + " Uhr";
  return (days === 0 ? "heute" : days === 1 ? "gestern" : d.toLocaleDateString("de-DE", { weekday: "long", day: "numeric", month: "long", year: day.getFullYear() === d.getFullYear() ? undefined : "numeric" })) + ", " + clock;
}
PAGES.key = function () {
  var v = S.versions && S.versions.disk === L.draft.source ? S.versions : null;
  if (v && (L.secrets.backupkey || S.have.indexOf("backupkey") >= 0)) {
    var list = v.list.slice().sort(function (a, b) { return new Date(typeof b.time === "number" ? b.time * 1000 : b.time) - new Date(typeof a.time === "number" ? a.time * 1000 : a.time); });
    if (!list.some(function (x) { return x.name === L.draft.version; })) { L.draft.version = list[0].name; saveDraft(); }
    var pick = h("select", { "aria-label": "Stand", onchange: function () { L.draft.version = this.value; saveDraft(); again(); } },
      list.map(function (x) { return h("option", { value: x.name, selected: x.name === L.draft.version }, when(x.time)); }));
    var now = list.filter(function (x) { return x.name === L.draft.version; })[0];
    return { body: [h("h1", null, "Dein Backup ist da"), h("p.lead", null, "Der Schlüssel passt. Ich hole diesen Stand zurück:"),
      h("div.card.disk", null, h("div.card-row", null, h("span.blob", null, icon("archive-restore")), h("div.grow", null, h("span.role", null, now === list[0] ? "Neuestes Backup" : "Älteres Backup"), h("b", null, when(now.time)), now.size ? h("small", null, sizeText(now.size) + " Daten") : null))),
      list.length > 1 ? more("Einen anderen Stand nehmen", "Das ist nur nötig, wenn das neueste Backup schon den Fehler enthält, den du loswerden willst.", h("div.in", null, pick)) : null,
      h("p.small", null, "Alles, was nach diesem Zeitpunkt dazugekommen ist, ist nicht im Backup.")], bottom: button("Weiter", next) };
  }
  var key = field({ id: "key", code: true, label: "Backup-Schlüssel", placeholder: "XXXX-XXXX-XXXX-…", max: 60, hint: "8 Gruppen mit je 4 Zeichen. Groß oder klein ist egal.", value: L.secrets.backupkey, input: function (i) { groups(i, 4, 8); } }), b;
  function ok() {
    if (key.input.value.replace(/[^0-9A-Za-z]/g, "").length < 32) return key.bad("Da fehlt noch etwas: Es sind 32 Zeichen in 8 Gruppen.");
    var slow = setTimeout(function () { note("Das Backup wird geöffnet. Bei vielen Daten dauert das ein paar Minuten."); }, 8000);
    busy(b, async function () {
      var k = key.input.value.trim();
      await ask("key", { what: "backupkey", disk: L.draft.source, key: k }, 920000);
      L.secrets.backupkey = k; S = await ask("state"); again();
    }).catch(function () { key.bad(L.error); }).then(function () { clearTimeout(slow); });
  }
  b = button("Backup öffnen", ok);
  return { form: ok, body: [h("h1", null, "Dein Backup-Schlüssel"), h("p.lead", null, "Das Backup ist verschlüsselt. Der Schlüssel steht auf deinem Notfall-Zettel."), key.el,
    more("Zettel nicht zur Hand?", "Läuft der alte Server noch, findest du den Schlüssel in seiner Verwaltung: Einstellungen → Speicher und Backup.", "Ohne den Schlüssel kann niemand das Backup öffnen. Dann bleibt nur, den Server neu einzurichten."), secretNote()], bottom: b };
};

/* ---------------------------------------------------------------- disks */
var KIND = { ssd: "hard-drive", hdd: "hard-drive", usb: "usb", stick: "usb", card: "usb" };
function diskName(d) { return d.kind_text + ", " + d.size_text; }
function diskCard(role, d, tag, change, extra) {
  return h("div.card.disk", null, h("div.card-row", null, h("span.blob" + (d ? "" : ".off"), null, icon(d ? KIND[d.kind] || "hard-drive" : "x")),
    h("div.grow", null, h("span.role", null, role), h("b", null, d ? diskName(d) : "Keine"), d ? h("small", null, d.model) : null),
    change ? h("button.link", { type: "button", onclick: change, "aria-label": role + ": andere Platte wählen" }, "Ändern") : null), tag, extra);
}
function eraseTag(d) { return d.content.what === "empty" ? h("div", null, h("span.tag.ok", null, "Die Platte ist leer")) : h("div", null, h("span.tag.bad", null, "Wird gelöscht: " + d.content.text)); }
function keptTag(d) { return h("div", null, h("span.tag.ok", null, "Bleibt erhalten: " + d.content.text)); }

PAGES.disks = function () {
  if (S.scanning) return { middle: true, body: [face("work"), h("h1", null, "Ich schaue mir die Platten an …"), h("p.lead", null, "Das dauert nur einen Moment.")] };
  var d = L.draft, sys = disk(d.system), data = disk(d.data), bak = disk(d.backup), restore = d.kind === "restore", cards = [], both = d.data === "system", b;
  var body = [h("h1", null, "Welche Platte wofür?"), h("p.lead", null, S.ready && !both ? "Das ist mein Vorschlag. Tippe auf „Ändern“, wenn du es anders möchtest." : "Mein Vorschlag passt fast immer. Du kannst alles ändern.")];
  if (!free().length && !S.ready) {
    return { body: [face("sad", true), h("h1", null, "Ich finde keine Platte"), h("p.lead", null, "Im Server muss mindestens eine SSD oder Festplatte mit 64 GB stecken, auf die ich mich einrichten kann."),
      hint("Schalte den Server aus, prüfe die Kabel der Platte und starte ihn wieder. In manchen Geräten muss im BIOS „AHCI“ statt „RAID“ eingestellt sein.", "calm")].concat(others()), bottom: rescan() };
  }
  if (!S.ready && !free().some(function (x) { return x.starts !== false; })) {
    return { body: [face("sad", true), h("h1", null, "Bitte einmal anders starten"), h("p.lead", null, "So, wie der Computer gerade gestartet ist, würde er den Server auf dieser Platte später nicht finden."),
      h("div.card", null, h("ol.do", null, h("li", null, "Schalte den Server aus und wieder ein."), h("li", null, "Drücke dabei mehrmals F12 (bei manchen F11, F8 oder Esc)."), h("li", null, "Wähle in der Liste den Stick mit dem Zusatz „UEFI“."))),
      hint("Steht dort kein „UEFI“, schalte im BIOS „UEFI“ ein und „Legacy“ oder „CSM“ aus. Oder bau eine SATA-Platte ein.", "calm")].concat(others()), bottom: rescan() };
  }
  if (L.error) body.push(hint(L.error, "bad"));
  if (!S.ready) cards.push(diskCard(both ? "System, Fotos und Dateien" : "System", sys, sys ? eraseTag(sys) : null, function () { choose("system"); }));
  if (!both || S.ready) {
    cards.push(both ? diskCardHere() : diskCard("Fotos und Dateien", data, !data ? null : d.keep ? keptTag(data) : eraseTag(data), function () { choose("data"); }, data && data.content.keep ? keepSwitch(data) : null));
  }
  if (restore) cards.push(diskCard("Backup", bak, bak ? keptTag(bak) : null));
  else cards.push(diskCard("Backup", bak, bak ? eraseTag(bak) : null, function () { choose("backup"); }, bak ? null : h("p.small", null, "Geht die Platte einmal kaputt, sind deine Dateien weg. Du kannst später jederzeit eine Backup-Platte dazustecken.")));
  body.push(h("div.list", null, cards));
  if (both && !S.ready && sys) body.push(more("Warum alles auf einer Platte?", bak ? "So bleibt die zweite Platte für das Backup frei. Ein Backup ist wichtiger als getrennte Platten." : "Weil nur eine geeignete Platte da ist. Der Server richtet darauf zwei getrennte Bereiche ein."));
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
  b = button("Weiter", ok);
  return { body: body, bottom: b };
};
function diskCardHere() {
  return h("div.card.disk", null, h("div.card-row", null, h("span.blob", null, icon("hard-drive")), h("div.grow", null, h("span.role", null, "Fotos und Dateien"), h("b", null, "Auf der Systemplatte"), h("small", null, "in einem eigenen, verschlüsselten Bereich")),
    h("button.link", { type: "button", onclick: function () { choose("data"); } }, "Ändern")));
}
function rescan(quiet) { return button("Noch einmal suchen", async function () { L.touched = false; try { await busy(this, function () { return ask("scan"); }); } catch (e) { note(L.error); } poll(); }, quiet ? "quiet" : "soft", "refresh-cw"); }
function others() {
  var d = L.draft, rest = S.disks.filter(function (x) { return [d.system, d.data, d.backup].indexOf(x.id) < 0 || !x.id; }).filter(function (x) { return x.role !== "stick" && (x.role !== "system" || !S.ready); });
  if (!rest.length) return [];
  return [more(rest.length === 1 ? "Eine weitere Platte bleibt unberührt" : rest.length + " weitere Platten bleiben unberührt",
    h("div.list", null, rest.map(function (x) { return h("div", null, h("b", null, diskName(x)), h("br"), x.model + " · " + x.content.text, x.why ? h("br") : null, x.why); })))];
}
var nasKey = null;
function keepSwitch(d) {
  var box = h("div.list"), restore = L.draft.kind === "restore";
  box.appendChild(h("div.choice", null, h("button", { type: "button", "aria-pressed": String(L.draft.keep), onclick: function () { L.draft.keep = true; L.touched = true; saveDraft(); again(); } }, "Behalten"),
    h("button", { type: "button", "aria-pressed": String(!L.draft.keep), onclick: function () { L.draft.keep = false; L.touched = true; saveDraft(); again(); } }, "Löschen")));
  if (L.draft.keep && d.content.locked && !restore) {
    nasKey = field({ id: "naskey", code: true, label: "Schlüssel dieser Platte", placeholder: "XXXXX-XXXXX-…", max: 60, value: L.secrets.naskey, hint: "Vom Notfall-Zettel: 8 Gruppen mit je 5 Zeichen.", input: function (i) { groups(i, 5, 8); L.secrets.naskey = i.value; } });
    box.appendChild(nasKey.el);
  }
  if (L.draft.keep && !restore) box.appendChild(h("p.small", null, "Ohne das Backup sind danach nur die Dateien im Familienordner wieder da. Alles andere ist verschlüsselt und gehört zu den alten Konten."));
  return box;
}
async function checkNasKey(d) {
  var k = (L.secrets.naskey || "").trim();
  if (k.replace(/[^0-9A-Za-z]/g, "").length < 40) { var e = new Error(""); e.say = "Es fehlt noch der Schlüssel der alten Platte (40 Zeichen, vom Notfall-Zettel)."; throw e; }
  await ask("key", { what: "naskey", disk: d.id, key: k }, 60000);
}
/* choosing: a disk that already has a job swaps it */
function assign(role, id) {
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
  var d = L.draft, now = role === "data" && d.data === "system" ? "system" : d[role], list = [], restore = d.kind === "restore";
  free().forEach(function (x) {
    if ((restore && x.id === d.source) || (role !== "system" && x.id === d.system && !S.ready)) return;
    var dead = role === "system" && x.starts === false, small = dead || role === "system" && x.size < S.min.system, busyWith = { system: d.system === x.id, data: d.data === x.id, backup: d.backup === x.id };
    var used = role !== "system" && busyWith.system ? "System" : role !== "data" && busyWith.data ? "Fotos und Dateien" : role !== "backup" && busyWith.backup ? "Backup" : "";
    list.push(h("button.pick" + (now === x.id ? ".on" : ""), { type: "button", disabled: small, onclick: function () { assign(role, x.id); } }, h("span.blob" + (small ? ".off" : ""), null, icon(KIND[x.kind] || "hard-drive")),
      h("span.grow", null, h("b", null, diskName(x)), h("small", null, x.model), h("small", null, "Jetzt darauf: " + x.content.text), dead ? h("small", null, "Von dieser Platte kann der Computer so nicht starten. Mit „UEFI“ gestartet geht es.") : small ? h("small", null, "Zu klein: Das System braucht mindestens 32 GB.") : used ? h("small", null, "Tauscht dann mit: " + used) : null), icon(now === x.id ? "check" : "chevron-right")));
  });
  if (role === "data") list.push(choice("hard-drive", S.ready ? "Auf der Systemplatte" : "Mit auf die System-Platte", "Ein eigener, verschlüsselter Bereich auf derselben Platte.", function () { assign("data", "system"); }, now === "system"));
  if (role === "backup") list.push(choice("x", "Kein Backup", "Du kannst später jederzeit eine Platte dazustecken.", function () { assign("backup", null); }, !now));
  sheet({ system: "Platte für das System", data: "Platte für Fotos und Dateien", backup: "Platte für das Backup" }[role],
    { system: "Hier läuft der Server selbst. Am besten eine SSD.", data: "Am besten die größte Platte.", backup: "Jede Nacht kommt eine verschlüsselte Sicherung darauf. Sie sollte so groß sein wie die Platte für deine Dateien." }[role], list);
}
var before = null;
function sheet(title, text, list) {
  before = document.activeElement;
  var s = h("div.sheet", { role: "dialog", "aria-modal": "true", "aria-label": title }, h("h2", null, title), h("p", null, text), h("div.list", null, list), button("Abbrechen", closeSheet, "quiet"));
  swap($("#over"), s); $("#over").onclick = function (e) { if (e.target === this) closeSheet(); };
  var f = s.querySelector("button:not([disabled])"); if (f) f.focus({ preventScroll: true });
}
function closeSheet() { if (!$("#over").firstChild) return; swap($("#over")); if (before && before.focus) before.focus({ preventScroll: true }); }
document.addEventListener("keydown", function (e) { if (e.key === "Escape") closeSheet(); });

/* ---------------------------------------------------------------- extras */
var PARTS = [
  ["vaultwarden", "key-round", "Passwort-Manager", "Alle Passwörter an einem Ort, für jeden in der Familie. Mit den Bitwarden-Apps."],
  ["homeassistant", "house", "Smart Home", "Lampen, Heizung und Sensoren steuern, mit Home Assistant."],
  ["samba", "folder-open", "Netzlaufwerk", "Der Familienordner erscheint am PC wie eine normale Festplatte."],
  ["night", "moon", "Nachtmodus und Werbefilter", "Der Server kann nachts schlafen. Und unterwegs mit VPN wird Werbung ausgefiltert."]];
function switches() {
  return h("div.list", null, PARTS.map(function (p) {
    return h("button.switch", { type: "button", role: "switch", "aria-checked": String(L.draft.parts[p[0]]), onclick: function () {
      L.draft.parts[p[0]] = !L.draft.parts[p[0]]; this.setAttribute("aria-checked", String(L.draft.parts[p[0]])); saveDraft(); if (S.mode === "change") again(); } },
    h("span.blob", null, icon(p[1])), h("span.grow", null, h("b", null, p[2]), h("small", null, p[3] + (p[0] === "homeassistant" && S.ram < 3.5 ?
      " Braucht mindestens 4 GB Arbeitsspeicher, dieser Computer hat nur " + Math.max(1, Math.round(S.ram)) + " GB." : ""))), h("i"));
  }));
}
PAGES.extras = function () {
  return { body: [h("h1", null, "Was soll er alles können?"), h("p.lead", null, "Fotos, Dateien, Kalender und Backup sind immer dabei. Den Rest kannst du auch später noch an- und ausschalten."), switches(),
    more("Mehr dazu", "Die Zeiten für den Nachtmodus stellst du später in der Verwaltung unter „Automationen“ ein. Bis dahin bleibt der Server Tag und Nacht an.")], bottom: button("Weiter", async function () {
      try { await busy(this, async function () { L.reviewed = await ask("review", { draft: L.draft }); }); next(); } catch (e) { note(L.error); } }) };
};

/* ---------------------------------------------------------------- a server that already runs: parts on and off, add a backup disk */
PAGES.change = function () {
  var d = L.draft, c = S.current, changed = PARTS.some(function (p) { return d.parts[p[0]] !== c.parts[p[0]]; }) || !!d.backup, bak = disk(d.backup), b;
  var body = [h("h1", null, "Was soll dein Server können?"), h("p.lead", null, "Schalte Teile an oder aus. Ausschalten löscht nichts: Schaltest du etwas wieder ein, ist alles noch da."), switches()];
  if (!c.backup) body.push(h("h2", null, "Backup"), bak ? diskCard("Neue Backup-Platte", bak, eraseTag(bak), function () { choose("backup"); }) :
    choice("database-backup", "Backup-Platte hinzufügen", S.scanning ? "Ich schaue mir die Platten an …" : "Dein Server hat noch keine. Steck eine Platte an, dann sichert er sich jede Nacht.", function () { if (!S.scanning) { ask("scan").catch(function () {}); choose("backup"); } }));
  b = button("Weiter", async function () { try { await busy(this, async function () { L.reviewed = await ask("review", { draft: d }); var e = L.reviewed.errors[0]; if (e) { var x = new Error(e); x.say = e; throw x; } }); next(); } catch (e) { note(L.error); } });
  b.disabled = !changed;
  return { body: body, bottom: b };
};

/* ---------------------------------------------------------------- the one confirmation */
PAGES.check = function () {
  var r = L.reviewed, d = L.draft, sys = disk(d.system), data = disk(d.data), bak = disk(d.backup), change = S.mode === "change", b;
  if (!r) {                                    // after a reload
    ask("review", { draft: d }).then(function (x) { L.reviewed = x; again(); }).catch(function (e) { L.error = e.say || ""; setTimeout(function () { if (L.page === "check") again(); }, 2000); });
    return { middle: true, body: [face("work"), h("p.lead", null, "Einen Moment …")] };
  }
  var missing = r.missing.filter(function (k) { return !L.secrets[k]; });
  if (missing.length) {                        // after this page is drawn, or it would cover the one we go to
    setTimeout(function () { if (L.page === "check") { go({ pin: "you", backupkey: "key", naskey: "disks" }[missing[0]]); note("Bitte noch einmal eingeben: Aus Sicherheit merke ich mir das nicht."); } }, 0);
    return { middle: true, body: [face("work")] };
  }
  var li = function (name, text) { return h("li", null, icon(name), h("div", null, text)); }, lines = [], on = PARTS.filter(function (p) { return d.parts[p[0]]; }).map(function (p) { return p[2]; });
  var name = function (x) { return h("b", null, diskName(x)); };
  if (change) {
    PARTS.forEach(function (p) { if (d.parts[p[0]] !== S.current.parts[p[0]]) lines.push(li(p[1], [h("b", null, p[2]), d.parts[p[0]] ? " wird eingeschaltet." : " wird ausgeschaltet. Die Daten bleiben."])); });
    if (bak) lines.push(li("database-backup", ["Jede Nacht kommt eine verschlüsselte Sicherung auf die Backup-Platte (", name(bak), ")."]));
  } else {
    if (sys) lines.push(li("server", ["Das System kommt auf diese Platte: ", name(sys), "."]));
    lines.push(li("images", d.kind === "restore" ? d.keep ? "Deine Fotos und Dateien bleiben auf der alten Platte. Der Rest kommt aus dem Backup." : ["Alles aus dem Backup kommt zurück", data ? [": ", name(data)] : "", "."] :
      ["Deine Fotos und Dateien liegen verschlüsselt ", data ? ["auf dieser Platte: ", name(data)] : "auf derselben Platte, in einem eigenen Bereich", "."]));
    lines.push(li("database-backup", bak ? ["Jede Nacht kommt eine verschlüsselte Sicherung auf die Backup-Platte: ", name(bak), "."] : "Ohne Backup-Platte gibt es keine Sicherung."));
    if (d.kind === "new") {
      if (on.length) lines.push(li("circle-check", "Dazu: " + on.join(", ") + "."));
      lines.push(li("user", ["Dein Konto heißt ", h("b", null, d.name), "."]));
    }
  }
  var body = [h("h1", null, change ? "Das ändert sich" : "Das passiert jetzt"),
    h("p.lead", null, change ? "Das dauert ein paar Minuten. Einzelne Webseiten sind dabei kurz nicht erreichbar." : d.kind === "restore" ? "Wie lange es dauert, hängt von der Menge deiner Daten ab. Du musst nichts weiter tun." : "Es dauert ungefähr eine Viertelstunde. Du musst nichts weiter tun."),
    h("div.card", null, h("ul.plan", null, lines))];
  r.hints.forEach(function (t) { body.push(hint(t)); });
  var full = r.erase.filter(function (x) { return !x.empty; }), serious = r.erase.filter(function (x) { return x.serious; }), ticks = [];
  function tick(text) {
    var t = h("button.tick", { type: "button", role: "checkbox", "aria-checked": "false", onclick: function () { this.setAttribute("aria-checked", String(this.getAttribute("aria-checked") !== "true")); this.classList.remove("nag"); } }, h("i", null, icon("check")), h("span", null, text));
    ticks.push(t); return t;
  }
  if (full.length) {
    body.push(h("div.card.erase", null, h("h2", null, full.length === 1 ? "Diese Platte wird komplett gelöscht" : "Diese Platten werden komplett gelöscht"),
      h("ul.plan", null, full.map(function (x) { return li("hard-drive", [h("b", null, x.kind_text + ", " + x.size_text), h("small", null, x.model), h("small", null, "Jetzt darauf: " + x.text)]); }))));
    body.push(tick(full.length === 1 ? "Ja, alles auf dieser Platte darf gelöscht werden." : "Ja, alles auf diesen Platten darf gelöscht werden."));
  }                                            // empty disks: nothing gets lost, the button is the yes
  serious.forEach(function (x) { body.push(tick("Ja, auch „" + x.text + "“ auf der " + x.kind_text + " mit " + x.size_text + " wird für immer gelöscht. Ich brauche es nicht mehr.")); });
  if (L.error) body.push(hint(L.error, "bad"));
  b = button(change ? "Übernehmen" : "Jetzt einrichten", async function () {
    var open = ticks.filter(function (t) { return t.getAttribute("aria-checked") !== "true"; });
    if (open.length) { open.forEach(function (t) { t.classList.remove("nag"); void t.offsetWidth; t.classList.add("nag"); }); open[0].scrollIntoView({ block: "center", behavior: "smooth" }); return note("Setz bitte erst den Haken."); }
    var ids = function (l) { return l.map(function (x) { return x.id; }); };
    try {
      await busy(b, function () { return ask("start", { draft: d, erase: ids(r.erase), serious: ids(serious), secrets: L.secrets }, 60000); });
      L.reviewed = null; poll();
    } catch (e) { L.reviewed = null; again(); note(L.error); }
  });
  return { body: body, bottom: b };
};

/* ---------------------------------------------------------------- progress */
function leftText(s) { if (s < 75) return "Gleich geschafft"; var m = Math.round(s / 60); return m < 90 ? "Noch etwa " + m + " Minuten" : "Noch etwa " + Math.round(m / 60) + " Stunden"; }
PAGES.run = function () {
  var R = 116, round = 2 * Math.PI * R, ring = document.createElement("span"), look = h("div"), title = h("h1"), percent = h("div.percent"), text = h("p.lead.busy-text", { "aria-live": "polite" }), left = h("p.small"), box = h("div.list"), list = h("ul.steps"), was = "";
  ring.innerHTML = '<svg viewBox="0 0 244 244"><circle class="track" cx="122" cy="122" r="116"/><circle class="value" cx="122" cy="122" r="116"/></svg>'; ring = ring.firstChild;
  var value = ring.querySelector(".value"); value.style.strokeDasharray = round; value.style.strokeDashoffset = round;
  var how = more("Was passiert gerade?", list);
  function update() {
    var r = S.run, waiting = r.need.length > 0, lost = L.lost && Date.now() - L.lost > 6000, restart = S.stage === "restart" || r.step === "restart" || (lost && r.step === "to-disk");
    var mood = r.error ? "sad" : restart || lost ? "sleep" : waiting ? "hello" : "work";
    if (look.className !== mood) { look.className = mood; swap(look, h("div.ring", null, ring, face(mood))); }
    var page = document.querySelector(".page"); if (page) page.classList.toggle("halt", !!(r.error || waiting || lost));
    value.style.strokeDashoffset = round * (1 - Math.max(2, r.percent) / 100);
    swap(percent, String(Math.round(r.percent)), h("small", null, "%"));
    title.textContent = r.error ? "Da hat etwas nicht geklappt" : waiting ? "Ich brauche dich kurz" : restart ? "Der Server startet neu" : lost ? "Ich warte auf den Server" : r.kind === "restore" ? "Dein Server kommt zurück" : r.kind === "change" ? "Ich stelle alles um" : "Dein Server richtet sich ein";
    text.textContent = r.error ? r.error.text : waiting ? "Aus Sicherheit speichere ich das nicht. Gib es bitte noch einmal ein, dann geht es weiter." :
      restart ? "Das dauert ein bis zwei Minuten. Diese Seite macht danach von selbst weiter." + (r.keep_stick ? " Der Stick darf stecken bleiben." : "") :
      lost ? "Gerade antwortet er nicht. Ich versuche es von selbst weiter." : r.text;
    left.textContent = r.error || waiting || restart || lost ? "" : leftText(r.left);
    swap(list, r.steps.map(function (x) { return h("li." + x.state, null, h("i", null, icon("check")), x.title); }));
    var kind = r.error ? "error/" + r.error.step + r.error.text : r.wants.filter(function (k) { return !L.secrets[k]; }).length || waiting ? "need/" + r.need.join() + r.wants.join() : lost && Date.now() - L.lost > 150000 ? "lost" : "calm" + r.kind;
    if (kind === was) return;
    was = kind; swap(box);
    if (r.error) box.appendChild(trouble(r));
    else if (kind.indexOf("need") === 0) box.appendChild(needs(r, waiting));
    else if (kind === "lost") box.appendChild(hint("Schau auf den Bildschirm am Server. Steht dort eine andere Adresse? Dann scanne den QR-Code noch einmal, es geht genau dort weiter.", "calm"));
    else box.appendChild(h("p.small", null, "Du darfst diese Seite schließen und das Handy weglegen. Zurück kommst du mit dem QR-Code am Bildschirm."));
  }
  var p = { middle: true, look: "running", body: [look, percent, title, text, left, box, how], update: update };
  setTimeout(update, 0);
  return p;
};
function trouble(r) {
  var log = h("pre.log", null, "Einen Moment …"), first = true;
  var det = more("Mehr dazu", "Das sind die letzten Zeilen aus dem Protokoll. Sie helfen jemandem, der sich mit Servern auskennt. PIN und Schlüssel stehen nie darin.", log,
    button("Protokoll kopieren", function () { copy(log.textContent); }, "soft", "copy"),
    r.steps.some(function (s) { return s.id === "admin" && s.state === "done"; }) ? null : button("Fragen noch einmal beantworten", async function () { try { await busy(this, function () { return ask("over"); }); L.draft = null; poll(); } catch (e) { note(L.error); } }, "quiet"));
  det.ontoggle = function () { if (det.open && first) { first = false; ask("log").then(function (a) { log.textContent = a.log.join("\n") || "Noch keine Zeilen."; log.scrollTop = 1e6; }).catch(function () { first = true; }); } };
  return h("div.list", null, button("Noch einmal versuchen", async function () {
    ({ disks: ["naskey"], restore: ["backupkey"], admin: ["pin"] }[r.error.step] || []).forEach(function (k) { delete L.secrets[k]; });
    try { await busy(this, function () { return ask("retry"); }); poll(); } catch (e) { note(L.error); } }, "", "refresh-cw"), det);
}
function needs(r, waiting) {
  var open = (waiting ? r.need : r.wants).filter(function (k) { return !L.secrets[k]; }), f = {}, b;
  var T = { pin: ["Deine PIN", 4], backupkey: ["Backup-Schlüssel", 32], naskey: ["Schlüssel der alten Platte", 40] };
  if (!open.length) return h("p.small", null, "Einen Moment …");
  open.forEach(function (k) { f[k] = field({ id: "n-" + k, secret: k === "pin", code: k === "backupkey" || k === "naskey", label: T[k][0], input: function (i) { if (k === "backupkey") groups(i, 4, 8); if (k === "naskey") groups(i, 5, 8); } }); });
  function ok() {
    var give = {};
    for (var i = 0; i < open.length; i++) { var v = f[open[i]].input.value; if (v.length < T[open[i]][1]) return f[open[i]].bad("Mindestens " + T[open[i]][1] + " Zeichen."); give[open[i]] = v; }
    busy(b, async function () { await ask("secret", { secrets: give }); for (var k in give) L.secrets[k] = give[k]; }).then(poll).catch(function () { f[open[0]].bad(L.error); });
  }
  b = button("Weiter", ok);
  return h("form.card.list", { autocomplete: "off", novalidate: true, onsubmit: function (e) { e.preventDefault(); ok(); } }, waiting ? null : h("p.small", null, "Damit ich gleich alles fertig machen kann, fehlt noch etwas. Aus Sicherheit wurde es nicht gespeichert."), open.map(function (k) { return f[k].el; }), b);
}

/* ---------------------------------------------------------------- the end: emergency sheet */
function rows(x) {                             // one list for the page, the paper, the file and the clipboard
  var out = [["Server", [["Startseite", "https://" + x.ip], ["Verwaltung", "https://" + x.ip + ":8444", x.adminpw ? "Hier legst du Konten für deine Familie an. Name: admin" : "Name: admin, das Passwort ist das alte"]]
    .concat(x.adminpw ? [["Passwort der Verwaltung", x.adminpw, "", true]] : [], [["Server-Code", x.code, "Danach fragt eine App beim ersten Anmelden.", true]])]];
  var keys = [["Backup-Schlüssel", x.backupkey, x.backup ? "Damit lässt sich der ganze Server aus dem Backup zurückholen." : "Du brauchst ihn, sobald eine Backup-Platte dazukommt.", true]];
  if (x.naskey) keys.push(["Schlüssel der Daten-Platte", x.naskey, "Öffnet die verschlüsselte Platte an einem anderen Computer.", true]);
  out.push(["Schlüssel", keys]);
  if (x.syspw) out.push(["Für Notfälle direkt am Server (Bildschirm und Tastatur)", [["Benutzer", x.sysuser, "", true], ["Passwort", x.syspw, "", true]]]);
  return out;
}
function plainText(x) {
  return "NOTFALL-ZETTEL FÜR DEN BCC-SERVER\nStand: " + x.date + "\n\n" + rows(x).map(function (s) { return s[0] + "\n" + s[1].map(function (r) { return "  " + r[0] + ": " + r[1] + (r[2] ? "\n    (" + r[2] + ")" : ""); }).join("\n"); }).join("\n\n") +
    "\n\nWer diesen Zettel hat, kommt an die Daten des Servers. Bitte sicher aufheben, nicht neben dem Server.\n";
}
function copy(text) {
  function old() {                             // navigator.clipboard does not exist on http pages
    var t = h("textarea", { readonly: true }); t.value = text; t.style.position = "fixed"; t.style.opacity = "0"; document.body.appendChild(t);
    t.select(); t.setSelectionRange(0, text.length); var ok = false;
    try { ok = document.execCommand("copy"); } catch (e) { /* not allowed */ }
    document.body.removeChild(t); note(ok ? "Kopiert." : "Kopieren geht hier nicht. Nimm „Als Datei speichern“."); return ok;
  }
  if (navigator.clipboard && window.isSecureContext) navigator.clipboard.writeText(text).then(function () { note("Kopiert."); }, old); else old();
}
function qrImage(svg, alt) { return h("img", { alt: alt, src: "data:image/svg+xml;base64," + btoa(unescape(encodeURIComponent(svg))) }); }
/* A small PDF, one A4 page: opens on every device and prints well. */
function pdf(x) {
  var y = 780, out = [], esc = function (t) {
    return t.replace(/[^\x20-\xff]/g, function (c) { return { "„": "\x84", "“": "\x93", "”": "\x94", "–": "\x96", "’": "\x92", "…": "\x85" }[c] || "?"; }).replace(/[\\()]/g, "\\$&"); };
  function line(t, font, size, left, gap, grey) { y -= gap; out.push("BT /" + font + " " + size + " Tf " + (grey ? ".38 .36 .44" : "0 0 0") + " rg " + left + " " + y + " Td (" + esc(t) + ") Tj ET"); }
  out.push(".38 .19 .87 rg 50 " + (y - 2) + " 495 4 re f");
  line("Notfall-Zettel für deinen BCC-Server", "F2", 20, 50, 40); line("Stand: " + x.date, "F1", 10.5, 50, 18, true);
  rows(x).forEach(function (s) {
    line(s[0], "F2", 13, 50, 38); out.push(".8 .78 .86 rg 50 " + (y - 7) + " 495 .8 re f"); y -= 4;
    s[1].forEach(function (r) { line(r[0], "F1", 10.5, 50, 22, true); out.push("BT /" + (r[3] ? "F3" : "F2") + " 11.500 Tf 0 0 0 rg 195 " + y + " Td (" + esc(r[1]) + ") Tj ET"); if (r[2]) line(r[2], "F1", 9.5, 195, 13, true); });
  });
  line("Wer diesen Zettel hat, kommt an die Daten des Servers.", "F2", 11, 50, 46); line("Bitte sicher aufheben: bei den wichtigen Papieren, nicht neben dem Server.", "F1", 11, 50, 16);
  if (x.appqr) {
    var m, one = /<rect x="(\d+)" y="(\d+)" width="(\d+)" height="1"/g, u = 3.2, top = y - 26;
    out.push("0 0 0 rg"); while ((m = one.exec(x.appqr))) out.push((50 + m[1] * u).toFixed(1) + " " + (top - (+m[2] + 1) * u).toFixed(1) + " " + (m[3] * u).toFixed(1) + " " + u + " re f");
    line("QR-Code für die Apps", "F2", 11, 165, 40); line("In einer BCC-App auf „QR-Code vom Server scannen“ tippen.", "F1", 11, 165, 16);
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
  var a = h("a", { href: URL.createObjectURL(new Blob([pdf(x)], { type: "application/pdf" })), download: "BCC-Notfall-Zettel.pdf" });
  document.body.appendChild(a); a.click(); document.body.removeChild(a); note("Gespeichert: BCC-Notfall-Zettel.pdf");
}
function print(x) {
  var qr = x.appqr ? qrImage(x.appqr, "") : null, go = function () { window.print(); };
  swap($("#paper"), h("h1", null, "Notfall-Zettel für deinen BCC-Server"), h("p", null, "Stand: " + x.date), rows(x).map(function (s) {
    return [h("h2", null, s[0]), h("table", null, s[1].map(function (r) { return h("tr", null, h("td", null, r[0]), h("td" + (r[3] ? ".mono" : ""), null, r[1], r[2] ? h("small", null, h("br"), r[2]) : null)); }))]; }),
    h("p", null, "Wer diesen Zettel hat, kommt an die Daten des Servers. Bitte sicher aufheben: bei den wichtigen Papieren, nicht neben dem Server."),
    qr ? [h("p", null, h("b", null, "QR-Code für die Apps: "), "In einer BCC-App auf „QR-Code vom Server scannen“ tippen."), qr] : null);
  if (qr && qr.decode) qr.decode().then(go, go); else go();
}
PAGES.finish = function () {
  var x = L.sheet, b, t;
  if (!x) return { middle: true, body: [face("happy"), h("p.lead", null, "Einen Moment …")] };
  if (S.kind === "change") {
    b = button("Fertig", async function () { try { await busy(b, function () { return ask("done", { saved: true }); }); L.over = true; show(); } catch (e) { note(L.error); } });
    return { middle: true, body: [face("happy"), h("h1", null, "Alles übernommen"), h("p.lead", null, "Dein Server läuft mit den neuen Einstellungen. Der Assistent räumt sich jetzt wieder weg.")], bottom: b };
  }
  t = h("button.tick", { type: "button", role: "checkbox", "aria-checked": String(L.saved), onclick: function () { L.saved = !L.saved; this.setAttribute("aria-checked", String(L.saved)); this.classList.remove("nag"); } }, h("i", null, icon("check")), h("span", null, "Ich habe ihn sicher aufgehoben."));
  b = button("Weiter", async function () {
    if (!L.saved) { t.classList.remove("nag"); void t.offsetWidth; t.classList.add("nag"); t.scrollIntoView({ block: "center", behavior: "smooth" }); return note("Speichere oder drucke zuerst den Notfall-Zettel."); }
    try { await busy(b, function () { return ask("done", { saved: true }, 30000); }); L.over = true; show(); } catch (e) { note(L.error); }
  });
  var notes = (S.notes || []).length ? h("div.card", null, h("h2", null, "Gut zu wissen"), h("ul.plan", null, S.notes.map(function (t) { return h("li", null, icon("info"), h("div", null, t)); }))) : null;
  return { body: [face("happy"), h("h1", null, x.kind === "restore" ? "Dein Server ist wieder da!" : "Dein Server ist fertig!"),
    h("p.lead", null, "Nur eins noch: Das ist dein Notfall-Zettel. Damit kommst du an deine Daten, wenn einmal etwas kaputtgeht. Du siehst ihn nur jetzt."),
    h("div.card", null, rows(x).map(function (s) { return [h("h2", null, s[0]), h("dl.facts", null, s[1].map(function (r) { return [h("dt", null, r[0]), h("dd" + (r[3] ? ".mono" : ""), null, r[1], r[2] ? h("small", null, r[2]) : null)]; }))]; })),
    button("Als Datei speichern", function () { save(x); }, "", "download"),
    h("div.row", null, button("Drucken", function () { print(x); }, "soft", "printer"), button("Kopieren", function () { copy(plainText(x)); }, "soft", "copy")),
    hint("Wer den Zettel hat, kommt an deine Daten. Leg ihn zu deinen wichtigen Papieren oder in einen Passwort-Manager, nicht neben den Server.", "calm", "shield-check"), t, notes], bottom: b };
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
  var app = ["Lade die App und öffne die Datei. Fragt dein Handy, erlaube „Aus dieser Quelle installieren“.", "Tippe hier auf „App verbinden“. Dann kennt sie deinen Server.", "Melde dich in der App mit Name und PIN an."];
  function steps(list) { return h("ol.do", null, list.map(function (t) { return h("li", null, t); })); }
  function link(name, title, text, port) { return h("a", { href: "https://" + x.ip + (port ? ":" + port : ""), target: "_blank", rel: "noreferrer" }, icon(name), h("span", null, title, h("small", null, text)), icon("external-link")); }
  if (S && S.kind === "change") return { middle: true, body: [face("happy"), h("h1", null, "Fertig"), h("p.lead", null, "Du kannst diese Seite schließen.")] };
  var parts = x.parts || {};
  return { body: [h("h1", null, "So geht es weiter"), h("p.lead", null, "Der Assistent hat sich verabschiedet, dein Server läuft. Diese Seite bleibt offen, bis du sie schließt."),
    mine === "android" ? h("div.card", null, h("h2", null, "1. Die BCC-App auf dieses Handy"), steps(app), get("BCC-App laden", "http://" + x.ip + "/bcc.apk"),
      x.code ? h("a.btn.soft", { href: "bccserver:" + x.ip + "/" + x.code }, icon("smartphone"), "App verbinden") : null,
      h("p.small", null, "Öffnet sich die App nicht? Dann gib in ihr die Adresse ", h("b.nowrap", null, x.ip), " und den Server-Code von unten ein.")) :
      h("div.card", null, h("h2", null, "1. Diesem Gerät den Server vorstellen"), h("p.small", null, "Sonst warnt der Browser vor deinem Server. Die Seite führt dich Schritt für Schritt und zeigt einen grünen Haken, wenn es geklappt hat."),
        h("a.btn", { href: connect, target: "_blank", rel: "noreferrer" }, icon("shield-check"), "Gerät verbinden")),
    x.code ? h("div.card", null, h("h2", null, "2. Weitere Handys und Apps verbinden"), h("p.small", null, "In jeder BCC-App auf „QR-Code vom Server scannen“ tippen und diesen Code scannen:"),
      x.appqr ? h("div.qr", null, qrImage(x.appqr, "QR-Code für die Apps")) : null, h("p.small", null, "Ohne Kamera: Fragt die App nach dem Server-Code, gib ihn ein. Beides steht auch auf dem Notfall-Zettel und in der Verwaltung unter Einstellungen → „Geräte verbinden“."),
      h("span.big.mono", null, x.code), button("Code kopieren", function () { copy(x.code); }, "soft", "copy")) : null,
    h("div.card", null, h("h2", null, "3. Dein Server"), h("div.links", null, link("house", "Startseite", "Alle Bereiche, alle Apps und Anleitungen"), link("images", "Fotos, Dateien, Kalender", "Anmelden mit Name und PIN", 8443),
      link("shield-check", "Verwaltung", "Konten für die Familie anlegen. Name und Passwort stehen auf dem Zettel", 8444), parts.vaultwarden ? link("key-round", "Passwort-Manager", "Anleitung auf der Startseite", 8445) : null, parts.homeassistant ? link("lightbulb" in ICONS ? "lightbulb" : "house", "Smart Home", "Home Assistant, Anmelden mit Name und PIN", 8446) : null),
      mine === "android" ? h("p.small", null, "Willst du den Server auch im Browser öffnen? ", h("a", { href: connect, target: "_blank", rel: "noreferrer" }, "Handy dafür verbinden"), ". Die App braucht das nicht.") : null),
    x.qr ? h("div.card", null, h("h2", null, "4. iPhone, Tablet und Computer"), h("p.small", null, "Im selben WLAN mit der Kamera scannen oder im Browser ", h("b.nowrap", null, connect), " öffnen. Die Seite zeigt die Schritte für das jeweilige Gerät."), h("div.qr", null, qrImage(x.qr, "QR-Code zum Verbinden von Geräten"))) : null,
    h("div.card", null, h("h2", null, "Unterwegs"), h("p.small", null, "Dein Server ist aus dem Internet nicht erreichbar, das ist Absicht. Mit dem VPN deiner FRITZ!Box kommst du trotzdem hinein, die Anleitung dafür ist kurz."),
      h("div.links", null, h("a", { href: "https://" + x.ip + "/#unterwegs", target: "_blank", rel: "noreferrer" }, icon("house"), h("span", null, "Von unterwegs auf den Server"), icon("external-link"))))] };
};

/* ================================================================ start */
window.addEventListener("beforeunload", function (e) { if (S && S.stage === "finish" && !L.saved && S.kind !== "change") { e.preventDefault(); e.returnValue = ""; } });
window.addEventListener("hashchange", function () { var c = Channel.normalise(location.hash.slice(1)); if (c && c !== net.code) location.reload(); });
document.addEventListener("visibilitychange", function () { if (!document.hidden && S && !L.over) poll(); });
var first = Channel.normalise(location.hash.slice(1));
if (first) connect(first); else PAGES.connect();
})();
