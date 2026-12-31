/* Invisible browser for the tests, no packages needed: Chromium's remote control over a WebSocket (node 22 or newer).
   BROWSER=/path/to/chrome if none of the usual names is installed. */
import { spawn, execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const NAMES = ["chromium", "chromium-browser", "google-chrome", "google-chrome-stable", "/opt/helium-browser-bin/helium"];
function find() {
  if (process.env.BROWSER) return process.env.BROWSER;
  for (const n of NAMES) try { return execFileSync("sh", ["-c", 'command -v "$1"', "_", n]).toString().trim(); } catch { /* next one */ }
  throw new Error("no browser found, set BROWSER=/path/to/chrome");
}

export async function browser(port) {
  const profile = mkdtempSync(join(tmpdir(), "bcc-setup-browser-"));
  const p = spawn(find(), ["--headless=new", "--no-sandbox", `--user-data-dir=${profile}`, `--remote-debugging-port=${port}`, "--no-first-run", "--disable-extensions",
    "--force-color-profile=srgb", "--lang=de", "about:blank"], { stdio: "ignore" });
  let page;
  for (let i = 0; i < 360 && !page; i++) {
    await sleep(250);
    page = await fetch(`http://127.0.0.1:${port}/json/list`).then((r) => r.json()).then((l) => l.find((t) => t.type === "page")).catch(() => null);
  }
  if (!page) { p.kill(); throw new Error("the browser did not start"); }
  const ws = new WebSocket(page.webSocketDebuggerUrl), open = new Map(), errors = [];
  await new Promise((r) => { ws.onopen = r; });
  let n = 0;
  ws.onmessage = (e) => {
    const m = JSON.parse(e.data), text = (x) => { errors.push(x.slice(0, 400)); };
    open.get(m.id)?.(m.result ?? m.error);
    if (m.method === "Page.javascriptDialogOpening") ws.send(JSON.stringify({ id: ++n, method: "Page.handleJavaScriptDialog", params: { accept: true } }));   // "leave this page?": yes
    if (m.method === "Runtime.exceptionThrown") text(JSON.stringify(m.params.exceptionDetails.exception?.description ?? m.params.exceptionDetails));
    if (m.method === "Runtime.consoleAPICalled" && m.params.type === "error") text(m.params.args.map((a) => a.value ?? a.description ?? "").join(" "));
    if (m.method === "Log.entryAdded" && m.params.entry.level === "error" && m.params.entry.source !== "network") text(m.params.entry.text);
  };
  const send = (method, params = {}) => new Promise((ok, bad) => {
    const id = ++n, t = setTimeout(() => { open.delete(id); bad(new Error(`the browser does not answer (${method})`)); }, 60000);
    open.set(id, (r) => { clearTimeout(t); open.delete(id); ok(r); }); ws.send(JSON.stringify({ id, method, params }));
  });
  const js = async (expression) => {
    const r = await send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true, userGesture: true });
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description ?? "page error");
    return r.result?.value;
  };
  await send("Runtime.enable"); await send("Page.enable"); await send("Log.enable");
  const b = {
    send, js, errors,
    size: async (width, height, mobile = false, scale = 1) => {
      await send("Emulation.setDeviceMetricsOverride", { width, height, deviceScaleFactor: scale, mobile });
      await send("Emulation.setTouchEmulationEnabled", { enabled: mobile });
    },
    dark: (on, still = false) => send("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: on ? "dark" : "light" }, { name: "prefers-reduced-motion", value: still ? "reduce" : "no-preference" }] }),
    go: async (url) => {
      for (let i = 0; i < 20; i++) {
        const r = await send("Page.navigate", { url });
        await sleep(400);
        if (!r.errorText && (await js("location.href")).startsWith("http")) return;
      }
      throw new Error("not loaded: " + url);
    },
    blank: async () => { await send("Page.navigate", { url: "about:blank" }); await sleep(200); },
    reload: async () => { await send("Page.reload"); await sleep(500); },
    text: () => js("document.body.innerText"),
    has: async (t) => (await b.text()).includes(t),
    wait: async (t, ms = 20000) => {
      const end = Date.now() + ms;
      while (Date.now() < end) { try { if (await b.has(t)) return true; } catch { /* page is changing */ } await sleep(150); }
      throw new Error(`"${t}" did not appear. The page says: ${(await b.text()).slice(0, 700)}`);
    },
    click: (t, i = 0) => js(`(() => { const t = ${JSON.stringify(t)}, l = [...document.querySelectorAll("button, a, summary, select")].filter((x) => x.getClientRects().length && !x.disabled);
      const e = l.filter((x) => x.textContent.trim() === t || x.getAttribute("aria-label") === t)[${i}] || l.filter((x) => x.textContent.trim().startsWith(t))[${i}] || l.filter((x) => x.textContent.includes(t))[${i}];
      if (!e) throw new Error("no button " + t + " in: " + document.body.innerText.slice(0, 700)); e.click(); })()`),
    fill: async (id, text) => {
      await js(`(() => { const e = document.getElementById(${JSON.stringify(id)}); if (!e) throw new Error("no field ${id} in: " + document.body.innerText.slice(0, 500)); e.focus(); e.select(); })()`);
      await send("Input.insertText", { text });
    },
    key: async (key, code = key, vk = 0) => { for (const type of ["keyDown", "keyUp"]) await send("Input.dispatchKeyEvent", { type, key, code, windowsVirtualKeyCode: vk, text: type === "keyDown" && key === "Enter" ? "\r" : undefined }); },
    shot: async (file, whole = false) => {
      const o = { format: "png" };
      if (whole) { const { cssContentSize: c } = await send("Page.getLayoutMetrics"); o.captureBeyondViewport = true; o.clip = { x: 0, y: 0, width: c.width, height: c.height, scale: 1 }; }
      const { data } = await send("Page.captureScreenshot", o);
      mkdirSync(dirname(file), { recursive: true }); writeFileSync(file, Buffer.from(data, "base64"));
    },
    close: async () => { ws.close(); p.kill(); await sleep(300); rmSync(profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }); },
  };
  return b;
}
