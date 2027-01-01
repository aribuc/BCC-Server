/* Goes through the whole wizard like a person would, with a headless browser. Used by paths.mjs and for the run on a (virtual) machine:

     node drive.mjs 'http://<ip>:8099/#<code>' [--restore <backup key>] [--pictures <folder>] [--name anna] [--pin 4711] [--off "Smart home,…"] [--raid 1] [--replace 1] [--dark 1] [--port 9333]

   Prints what the last page shows (emergency sheet) as JSON. Exit code 1 with the text of the page if it gets stuck. */
import { browser, sleep } from "./browser.mjs";
import { pathToFileURL } from "node:url";

export const ME = { name: "anna", pin: "4711-tulpe" };

export class Drive {
  constructor(b, folder = null, tag = "") { Object.assign(this, { b, folder, tag, n: 0 }); }
  async shot(name, whole = false) { if (this.folder) { await sleep(650); await this.b.shot(`${this.folder}/${this.tag}${String(++this.n).padStart(2, "0")}-${name}.png`, whole); } }
  async open(url) { await this.b.go(url); await this.b.wait("Hello!"); await this.ready(); }
  /* the disks have been looked at */
  async ready() { for (let i = 0; i < 300; i++) { if (!(await this.b.js(`document.body.innerText.includes("One moment")`)) && !(await this.b.has("Looking at the disks")) && !(await this.b.has("Having a quick look"))) return; await sleep(100); } }
  async hello(kind = "Set up as new") { await this.shot("hello"); await this.b.click(kind); }
  async me(me = ME) {
    await this.b.wait("Who are you?"); await this.b.fill("name", me.name); await this.b.fill("pin", me.pin); await this.b.fill("pin2", me.pin); await this.shot("name"); await this.b.click("Next");
  }
  async key(key) {
    await this.b.wait("Your backup key"); await this.b.fill("key", key); await this.shot("key"); await this.b.click("Open the backup");
    for (let i = 0; !(await this.b.has("Your backup is here")); i++) {
      const wrong = await this.b.js(`(() => { const e = document.querySelector(".bad, .err, [role=alert]"); return e ? e.innerText.trim() : ""; })()`).catch(() => "");
      if (i > 5 && wrong) throw new Error("the key was refused: " + wrong);
      if (i > 900) throw new Error("the backup does not open: " + (await this.b.text()).slice(0, 600));
      await sleep(1000);
    } await this.shot("night"); await this.b.click("Next");
  }
  async disks(raid) { await this.b.wait("Which disk for what?", 60000); if (raid) { await this.b.click("RAID"); await this.b.wait("Room for your files"); } await this.shot("disks"); await this.b.click("Next"); }
  /* off: titles of the parts to switch off, all others are switched on. Without it everything stays as the page suggests it */
  async extras(off) {
    await this.b.wait("What should it be able to do?");
    if (off) await this.b.js(`document.querySelectorAll(".switch").forEach((x) => { if ((x.getAttribute("aria-checked") === "true") === ${JSON.stringify(off)}.some((t) => x.textContent.includes(t))) x.click(); })`);
    await this.shot("extras"); await this.b.click("Next"); }
  /* a server that already runs: the first disk that fits takes the place of the broken one */
  async replace(url) {
    await this.b.go(url); await this.b.wait("What should your server be able to do?", 60000); await this.ready(); await this.b.click("Replace the broken disk"); await this.b.wait("New disk for the RAID"); await this.ready(); await sleep(3000); await this.shot("replace");
    await this.b.js(`document.querySelector(".sheet .pick:not([disabled])").click()`); await sleep(500); await this.b.click("Next"); await this.b.wait("What changes"); await this.shot("check");
    await this.b.js(`document.querySelectorAll(".tick").forEach((x) => x.click())`); await this.b.click("Apply"); await this.b.wait("Everything is changed", 1500000); await this.shot("changed");
    await this.b.click("Done"); await this.b.wait("You can close this page");
  }
  /* sets every tick and starts; says which disks the page wants to erase */
  async confirm() {
    await this.b.wait("What happens now"); await this.b.js("window.scrollTo(0, 99999)"); await this.shot("check");
    const erase = await this.b.js(`[...document.querySelectorAll(".erase li")].map((x) => x.innerText.replace(/\\n+/g, " | "))`);
    await this.b.js(`document.querySelectorAll(".tick").forEach((x) => { if (x.getAttribute("aria-checked") !== "true") x.click(); })`);
    await this.b.click("Set up now"); await this.b.wait("%", 60000);
    return erase;
  }
  /* until the last page is there; every new step gives one picture */
  async progress(minutes = 60) {
    const end = Date.now() + minutes * 60000; let last = "", seen = [];
    while (Date.now() < end) {
      const t = await this.b.js(`(() => { const h = document.querySelector("h1"); return h ? h.textContent : ""; })()`).catch(() => "");
      if (/is ready|is back/.test(t)) return seen;
      if (t === "Something did not work") throw new Error("the setup stopped: " + (await this.b.text()).slice(0, 600));
      const s = t + "/" + (await this.b.js(`(() => { const s = document.querySelector(".steps .now"); return s ? s.textContent : ""; })()`).catch(() => ""));
      if (s !== last && t) { last = s; seen.push(s); await this.shot("run"); }
      await sleep(400);
    }
    throw new Error("not finished in time: " + (await this.b.text()).slice(0, 600));
  }
  async sheet() {
    await this.b.wait("mergency sheet"); await this.shot("sheet", true);
    return this.b.js(`Object.fromEntries([...document.querySelectorAll(".facts dt")].map((x) => [x.textContent, x.nextSibling.firstChild.textContent]))`);
  }
  async done() {
    await this.b.js(`document.querySelectorAll(".tick").forEach((x) => { if (x.getAttribute("aria-checked") !== "true") x.click(); })`);
    await this.b.click("Next"); await this.b.wait("What to do next", 60000); await this.shot("next", true);
  }
}

async function main(argv) {
  const url = argv[0], o = { port: "9333", name: ME.name, pin: ME.pin };
  for (let i = 1; i < argv.length; i += 2) o[argv[i].replace(/^--/, "")] = argv[i + 1];
  if (!url || !url.includes("#")) { console.error("node drive.mjs 'http://<ip>:8099/#<code>' [--restore KEY] [--pictures DIR]"); process.exit(2); }
  const b = await browser(+o.port);
  try {
    await b.size(390, 844, true, 2); if (o.dark) await b.dark(true);
    const d = new Drive(b, o.pictures);
    if (o.replace) { await d.replace(url); console.log(JSON.stringify({ sheet: {}, errors: b.errors })); return; }
    await d.open(url);
    if (o.restore) { await d.hello("Restore from a backup"); await d.key(o.restore); await d.disks(); }
    else { await d.hello(); await d.me(o); await d.disks(o.raid); await d.extras(o.off ? o.off.split(",") : []); }
    const erase = await d.confirm(), steps = await d.progress(+(o.minutes ?? 90)), sheet = await d.sheet();
    await d.done();
    console.log(JSON.stringify({ erase, steps, sheet, errors: b.errors }, null, 1));
  } catch (e) {
    if (o.pictures) await b.shot(`${o.pictures}/stuck.png`).catch(() => {});
    console.error(e.message); process.exitCode = 1;
  } finally { await b.close(); }
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main(process.argv.slice(2));
