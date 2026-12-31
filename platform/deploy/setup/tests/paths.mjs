/* All ways through the setup page, against the pretend computer (pretend.py), with an invisible browser. Nothing is installed or erased.

     node deploy/setup/tests/paths.mjs [--pictures <folder>] [--port 8540] [name of a test …]

   Uses the ports from --port on (web page: port, browser: port + 1 …). Prints one line per test, exit code 1 if one fails. */
import { spawn } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { browser, sleep } from "./browser.mjs";
import { Drive, ME } from "./drive.mjs";

const HERE = dirname(fileURLToPath(import.meta.url)), KEY = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH", NASKEY = "ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2345-67ABC-DEFGH";
const argv = process.argv.slice(2), opt = (n, d) => { const i = argv.indexOf(n); return i < 0 ? d : argv.splice(i, 2)[1]; };
const pictures = opt("--pictures", null), base = +opt("--port", "8540"), only = argv;

class Server {
  constructor(scene, port, { error = "", speed = 120 } = {}) {
    Object.assign(this, { scene, port, dir: mkdtempSync(join(tmpdir(), "bcc-setup-")), env: { ...process.env, BCC_SETUP_PRETEND: scene, BCC_SETUP_PRETEND_ERROR: error, BCC_SETUP_PRETEND_SPEED: String(speed) } });
    this.start();
  }
  start() { this.p = spawn("python3", [join(HERE, "..", "wizard.py"), "--port", String(this.port), "--state", this.dir], { env: this.env, stdio: ["ignore", "inherit", "inherit"] }); this.dead = new Promise((r) => this.p.on("exit", r)); }
  read(name) { try { return JSON.parse(readFileSync(join(this.dir, name))); } catch { return {}; } }
  async url() { for (let i = 0; i < 100; i++) { const u = this.read("screen.json").url; if (u) return u; await sleep(100); } throw new Error("the wizard did not start"); }
  steps() { return existsSync(join(this.dir, "pretend-steps.txt")) ? readFileSync(join(this.dir, "pretend-steps.txt"), "utf8").trim().split("\n").map((l) => l.split("|")) : []; }
  env_of(step) { const s = this.steps().find((x) => x[0] === step); return Object.fromEntries((s ? s[2] : "").match(/SETUP_\w+=.*?(?= SETUP_|\s*$)/g)?.map((x) => [x.slice(6, x.indexOf("=")), x.slice(x.indexOf("=") + 1)]) ?? []); }
  put(name, text) { writeFileSync(join(this.dir, name), text); }
  async kill() { this.p.kill("SIGKILL"); await this.dead; }                    // like pulling the plug
  async stop() { this.p.kill(); await this.dead; rmSync(this.dir, { recursive: true, force: true }); }
}
function same(is, want, what) { if (JSON.stringify(is) !== JSON.stringify(want)) throw new Error(`${what}: ${JSON.stringify(is)} instead of ${JSON.stringify(want)}`); }
function ok(x, what) { if (!x) throw new Error(what); }
const D = (s) => `/dev/disk/by-id/${s}`, SSD = D("nvme-Samsung_SSD_980_500GB_S64DNX0R1"), SMALL = D("ata-KINGSTON_SA400S37240G_50026B7"), HDD = D("ata-WDC_WD40EFRX-68N32N0_WD-WCC7K1"),
  WIN = D("nvme-WD_Blue_SN570_1TB_22123A8"), SAME = D("ata-TOSHIBA_HDWD110_78UTK1NS"), FILES = D("ata-ST2000DM008-2FR102_ZFL1A2B3"), USB = D("usb-WD_Elements_25A2_575842314139-0:0"),
  OLD = D("ata-Samsung_SSD_870_QVO_2TB_S5RP1"), LOCKED = D("ata-CT2000MX500SSD1_2211E61"), BACKUP = D("ata-ST1000LM035-1RK172_WL1X9ABC");
const FULL = ["to-disk", "packages", "base", "disks", "containers", "install", "apps", "admin", "finish"], BACK = ["to-disk", "packages", "base", "disks", "restore", "containers", "install", "apps", "finish"];

/* the usual way with what the wizard suggests */
async function plain(s, d, wanted, steps = FULL) {
  await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras();
  const erase = await d.confirm(); await d.progress(5); const sheet = await d.sheet(); await d.done();
  same(s.steps().map((x) => x[0]), steps, "steps");
  const e = s.env_of("disks"); same({ system: e.SYSTEM_DISK, data: e.DATA === "system" ? "system" : e.DATA_DISK, keep: e.DATA_KEEP, backup: e.BACKUP_DISK }, wanted, "disks");
  same(s.steps().find((x) => x[0] === "admin")[1], ME.pin, "secrets of the step admin");
  ok(!readFileSync(join(s.dir, "log.txt"), "utf8").includes(ME.pin) && !JSON.stringify(s.read("state.json")).includes(ME.pin), "the PIN was written down");
  return { erase, sheet };
}

const TESTS = {
  "one empty disk": ["one", async (s, d) => { const r = await plain(s, d, { system: SSD, data: "system", keep: "0", backup: "" }); same(r.erase, [], "nothing to erase"); ok(r.sheet["Server-Code"] === "Y0HF-PZ1V-WJ9V-XVYB", "code"); }],
  "one disk with Windows": ["one-windows", async (s, d) => { const r = await plain(s, d, { system: WIN, data: "system", keep: "0", backup: "" }); same(r.erase.length, 1, "erase list"); }],
  "two disks, one much bigger": ["two", (s, d) => plain(s, d, { system: SMALL, data: HDD, keep: "0", backup: "" })],
  "two disks of about the same size": ["two-same", (s, d) => plain(s, d, { system: WIN, data: "system", keep: "0", backup: SAME })],
  "old BIOS, only an NVMe disk": ["bios-one", async (s, d) => { await d.open(await s.url()); await d.hello(); await d.me(); await d.b.wait("Bitte einmal anders starten"); await d.shot("uefi"); }],
  "old BIOS, NVMe and SATA": ["bios-two", (s, d) => plain(s, d, { system: SAME, data: "system", keep: "0", backup: SSD })],
  "three disks": ["three", async (s, d) => { const r = await plain(s, d, { system: SMALL, data: FILES, keep: "0", backup: USB }); same(r.erase.length, 3, "erase list"); }],
  "old data disk stays": ["kept", async (s, d) => { const r = await plain(s, d, { system: SMALL, data: OLD, keep: "1", backup: HDD }); same(r.erase.length, 1, "erase list"); }],
  "own Debian": ["own", async (s, d) => { await plain(s, d, { system: "", data: FILES, keep: "0", backup: USB }, ["packages", "base", "disks", "containers", "web", "install", "apps", "admin", "finish"]); }],
  "own Debian without another disk": ["own-alone", (s, d) => plain(s, d, { system: "", data: "system", keep: "0", backup: "" }, ["packages", "base", "disks", "containers", "web", "install", "apps", "admin", "finish"])],

  "old encrypted data disk": ["kept-locked", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Schlüssel dieser Platte"); await d.shot("locked");
    await b.click("Weiter"); await b.wait("Es fehlt noch der Schlüssel"); await b.fill("naskey", NASKEY.replace("ABCDE", "ABCDF")); await b.click("Weiter"); await b.wait("Der Schlüssel passt nicht"); await d.shot("wrong-key");
    await b.fill("naskey", NASKEY.toLowerCase().replaceAll("-", " ")); await b.click("Weiter"); await d.extras(); await d.confirm(); await d.progress(5); await d.sheet(); await d.done();
    same(s.steps().find((x) => x[0] === "disks")[1], NASKEY, "recovery key for the step disks"); }],

  "restore": ["restore", async (s, d, b) => {
    await d.open(await s.url()); await d.hello("Aus Backup wiederherstellen"); await b.wait("Dein Backup-Schlüssel"); await b.fill("key", "AAAA-BBBB"); await b.click("Backup öffnen"); await b.wait("Da fehlt noch etwas");
    await b.fill("key", KEY.replace("AAAA", "AAAB")); await b.click("Backup öffnen"); await b.wait("passt nicht zu dem Backup"); await d.shot("wrong-key");
    await b.fill("key", KEY.toLowerCase()); await b.click("Backup öffnen"); await b.wait("Dein Backup ist da"); await d.shot("night"); await b.click("Einen anderen Stand nehmen");
    await b.js(`(() => { const s = document.querySelector("select"); s.value = "bcc-5"; s.onchange(); })()`); await b.wait("Älteres Backup"); await d.shot("older"); await b.click("Weiter");
    await d.disks(); await d.confirm(); await d.progress(5); const sheet = await d.sheet(); ok(await b.has("Gut zu wissen") && await b.has("Stand vom 24.12.2026"), "notes of the restore"); await d.done();
    same(s.steps().map((x) => x[0]), BACK, "steps"); same(s.steps().find((x) => x[0] === "restore")[1], KEY, "backup key for the step restore");
    const e = s.env_of("restore"); same([e.SYSTEM_DISK, e.DATA_DISK, e.BACKUP_DISK, e.BACKUP_KEEP, e.VERSION, e.SOURCE], [SMALL, HDD, BACKUP, "1", "bcc-5", BACKUP], "plan"); ok(sheet["Passwort"], "password"); }],
  "restore on one disk": ["restore-one", async (s, d) => {
    await d.open(await s.url()); await d.hello("Aus Backup wiederherstellen"); await d.key(KEY); await d.disks(); await d.confirm(); await d.progress(5); await d.sheet(); await d.done();
    const e = s.env_of("restore"); same([e.SYSTEM_DISK, e.DATA, e.BACKUP_DISK], [SSD, "system", BACKUP], "plan"); }],
  "restore, old data disk is fine": ["restore-kept", async (s, d) => {
    await d.open(await s.url()); await d.hello("Aus Backup wiederherstellen"); await d.key(KEY); await d.disks(); const erase = await d.confirm(); await d.progress(5); await d.sheet(); await d.done();
    const e = s.env_of("restore"); same([e.DATA_DISK, e.DATA_KEEP, e.BACKUP_KEEP], [LOCKED, "1", "1"], "plan"); same(erase.length, 1, "only the system disk is erased"); }],
  "new although there is a backup": ["restore", async (s, d, b) => {
    await d.open(await s.url()); await d.hello("Neu einrichten"); await d.me(); await b.wait("Welche Platte"); ok(!(await b.has("Backup eines BCC-Servers")) || (await b.has("bleib")), "backup is not suggested for erasing");
    await b.click("Backup: andere Platte wählen"); await b.wait("Platte für das Backup"); await sleep(400); await d.shot("choose"); await b.click("Festplatte, 1 TB"); await b.wait("Wird gelöscht: Backup eines BCC-Servers"); await b.click("Weiter"); await d.extras();
    await b.wait("Das passiert jetzt"); same(await b.js(`document.querySelectorAll(".tick").length`), 2, "second yes for the backup"); await b.js(`document.querySelectorAll(".tick")[0].click()`); await b.click("Jetzt einrichten"); await b.wait("Setz bitte erst den Haken");
    await d.confirm(); await d.progress(5); same(s.env_of("disks").BACKUP_KEEP, "0", "backup disk is made new"); }],

  "choosing disks": ["three", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Welche Platte"); const cards = () => b.js(`[...document.querySelectorAll(".disk b")].map((x) => x.textContent)`);
    await b.click("Fotos und Dateien: andere Platte wählen"); await b.wait("Am besten die größte Platte"); await sleep(400); await d.shot("choose"); await b.click("USB-Platte, 2 TB"); await sleep(300); same(await cards(), ["SSD, 240 GB", "USB-Platte, 2 TB", "Festplatte, 2 TB"], "data and backup swap");
    await b.click("System: andere Platte wählen"); await b.wait("Hier läuft der Server selbst"); await b.click("Festplatte, 2 TB"); await sleep(300); same(await cards(), ["Festplatte, 2 TB", "USB-Platte, 2 TB", "SSD, 240 GB"], "system and backup swap");
    await b.click("Fotos und Dateien: andere Platte wählen"); await b.wait("Mit auf die System-Platte"); await b.click("Mit auf die System-Platte"); await sleep(300); ok(await b.has("Auf der Systemplatte") || await b.has("System, Fotos und Dateien"), "both on one");
    await b.click("Backup: andere Platte wählen"); await b.wait("Kein Backup"); await b.click("Kein Backup"); await sleep(400); ok(await b.has("Geht die Platte einmal kaputt"), "warning without backup"); await d.shot("no-backup");
    await b.reload(); await b.wait("Welche Platte"); ok(await b.has("System, Fotos und Dateien"), "choices are still there after a reload");
    s.put("unplug", "hdd-files"); await b.js(`window.scrollTo(0, 99999)`); await b.click("Noch einmal suchen"); await b.wait("SSD, 240 GB"); await d.ready(); ok(!(await b.has("Festplatte, 2 TB")), "pulled disk is gone"); }],
  "no disk": ["none", async (s, d, b) => { await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Ich finde keine Platte"); await d.shot("no-disk"); s.put("plug", "ssd"); await b.click("Noch einmal suchen"); await b.wait("SSD, 500 GB"); }],
  "disk too small": ["tiny", async (s, d, b) => { await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Welche Platte"); await d.shot("tiny"); await b.click("Weiter"); await b.wait("Es fehlt noch die Platte für das System"); await d.shot("tiny-error"); }],
  "backup disk is plugged in later": ["one", async (s, d, b) => { await d.open(await s.url()); ok(!(await b.has("wiederherstellen")), "nothing to restore yet"); }],

  "bad names, PINs and passwords": ["one", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await b.wait("Wer bist du"); await b.click("Weiter"); await b.wait("Wie heißt du?"); await b.fill("name", "Jörg Müller"); same(await b.js(`document.getElementById("name").value`), "joerg-mueller", "umlauts");
    await b.fill("name", "admin"); await b.click("Weiter"); await b.wait("braucht der Server selbst"); await d.shot("bad-name"); await b.fill("name", "anna"); await b.click("Weiter"); await b.wait("Bitte ausfüllen"); await b.fill("pin", "12"); await b.click("Weiter"); await b.wait("zu kurz");
    await b.fill("pin", "1234"); await b.fill("pin2", "1235"); await b.click("Weiter"); await b.wait("nicht dasselbe"); await b.fill("pin2", "1234"); await b.click("Weiter"); await b.wait("errät jeder schnell"); await b.click("Anzeigen"); await d.shot("eye"); await b.click("Weiter"); await b.wait("Welche Platte");
    await b.click("Zurück"); await b.wait("Wer bist du"); same(await b.js(`document.getElementById("name").value`), "anna", "name is kept"); }],

  "wrong code": ["one", async (s, d, b) => {
    const url = await s.url(), right = url.split("#")[1]; await b.go(url.replace(/#.*/, "")); await b.wait("Mit dem Server verbinden"); await d.shot("connect"); await b.fill("code", "abc"); await b.click("Verbinden"); await b.wait("noch keine 16 Zeichen");
    for (let i = 0; i < 4; i++) { await b.fill("code", "ABCDEFGHJKMNPQR" + i); await sleep(350); } await b.wait("falsche Versuche"); await d.shot("wrong-code");
    await sleep(4500); await b.fill("code", right.toLowerCase().replace(/(.{4})(?=.)/g, "$1 ")); await b.wait("Hallo"); }],

  "reload everywhere": ["three", async (s, d, b) => {
    await d.open(await s.url()); await b.reload(); await b.wait("Hallo"); await d.ready(); await d.hello(); await b.wait("Wer bist du"); await b.reload(); await b.wait("Wer bist du"); await d.me(); await b.wait("Welche Platte"); await b.reload(); await b.wait("Welche Platte"); await d.ready(); await b.wait("Festplatte, 2 TB"); await b.click("Weiter"); await b.wait("Was soll er");
    await b.click("Smart Home"); await sleep(500); await b.reload(); await b.wait("Was soll er"); same(await b.js(`document.querySelectorAll(".switch")[1].getAttribute("aria-checked")`), "true", "switch after a reload"); await b.click("Weiter");
    await b.wait("Bitte noch einmal eingeben"); await d.shot("again"); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.reload(); await b.wait("%"); await b.wait("Der Server startet neu", 60000);
    await b.wait("Damit ich gleich alles fertig machen kann", 60000); await d.shot("asks-again"); await b.fill("n-pin", ME.pin); await b.click("Weiter"); await d.progress(5); await b.reload(); await b.wait("Notfall-Zettel"); ok((await d.sheet())["Passwort"], "sheet after a reload");
    ok(s.env_of("install").FEATURES.includes("vaultwarden=off homeassistant=on"), "only what was switched on"); await d.done(); }],
  "power cut": ["three", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.wait("Der Server startet neu", 60000);
    for (let i = 0; i < 400 && !s.steps().some((x) => x[0] === "containers"); i++) await sleep(50);
    await s.kill(); s.start(); await d.progress(5); same(s.steps().filter((x) => x[0] === "disks").length, 1, "a finished step does not run again"); same(s.steps().filter((x) => x[0] === "containers").length, 2, "the interrupted step runs again"); await d.sheet(); await d.done(); }, { speed: 40 }],
  "page was closed": ["one", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.wait("Der Server startet neu", 60000); await b.blank();
    for (let i = 0; i < 600 && !(s.read("screen.json").run?.need ?? []).length; i++) await sleep(100); same(s.read("screen.json").run.need, ["pin"], "the server waits for the PIN"); await b.go(await s.url()); await b.wait("Ich brauche dich kurz"); await d.shot("needs-you");
    await b.fill("n-pin", "123"); await b.click("Weiter"); await b.wait("Mindestens 4 Zeichen"); await b.fill("n-pin", ME.pin); await b.click("Weiter"); await d.progress(5); await d.sheet(); }],
  "two phones": ["one", async (s, d, b, more) => {
    const c = await more(), e = new Drive(c); await d.open(await s.url()); await e.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await c.wait("%", 20000);
    await d.progress(5); await e.progress(1); ok((await e.sheet())["Passwort"] === (await d.sheet())["Passwort"], "same sheet on both"); await d.done(); await c.wait("So geht es weiter"); }],
  "nobody may start twice": ["one", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); ok(!(await b.has("Jetzt einrichten")), "no second start"); await d.progress(5); same(s.steps().filter((x) => x[0] === "to-disk").length, 1, "copied once"); }],

  "change: parts and a backup disk": ["change", async (s, d, b) => {
    await b.go(await s.url()); await b.wait("Was soll dein Server können?"); await d.ready(); await d.shot("change"); ok(await b.js(`[...document.querySelectorAll(".bottom .btn")].pop().disabled`), "nothing changed yet"); await b.click("Smart Home"); await b.click("Netzlaufwerk"); await b.click("Backup-Platte hinzufügen"); await b.wait("Platte für das Backup"); await d.ready(); await sleep(1500);
    await b.click("USB-Platte, 2 TB"); await b.wait("Neue Backup-Platte"); await d.shot("change-disk"); await b.click("Weiter"); await b.wait("Das ändert sich"); await d.shot("change-check", true); await b.js(`document.querySelectorAll(".tick").forEach((x) => x.click())`); await b.click("Übernehmen");
    await b.wait("Alles übernommen", 60000); await d.shot("change-done"); await b.click("Fertig"); await b.wait("Du kannst diese Seite schließen"); same(s.steps().map((x) => x[0]), ["packages", "base", "disks", "containers", "install", "finish"], "steps");
    const e = s.env_of("install"); same([e.FEATURES, e.BACKUP_DISK, e.DATA_DISK, e.SYSTEM_DISK], ["samba=off vaultwarden=on homeassistant=on nightmode=on dnsfilter=on", USB, "", ""], "plan"); }],
};
for (const step of [...FULL, "restore", "web"]) TESTS[`error in step ${step}`] = [step === "restore" ? "restore" : step === "web" ? "own" : "three", async (s, d, b) => {
  await d.open(await s.url());
  if (step === "restore") { await d.hello("Aus Backup wiederherstellen"); await d.key(KEY); await d.disks(); } else { await d.hello(); await d.me(); await d.disks(); await d.extras(); }
  await d.confirm(); await b.wait("Da hat etwas nicht geklappt", 60000); await d.shot(`error-${step}`); await b.click("Mehr dazu"); await b.wait("a longer technical message", 5000);
  await b.click("Noch einmal versuchen"); for (let i = 0; i < 50 && await b.has("Da hat etwas nicht geklappt"); i++) await sleep(100);
  if (step === "admin") { await b.wait("Ich brauche dich kurz"); await b.fill("n-pin", ME.pin); await b.click("Weiter"); }
  if (step === "restore") { await b.wait("Ich brauche dich kurz"); await b.fill("n-backupkey", KEY); await b.click("Weiter"); }
  await d.progress(5); await d.sheet(); await d.done(); same(s.steps().filter((x) => x[0] === step).length, 2, "the step ran twice"); }, { error: step }];
TESTS["back to the questions after an error"] = ["two", async (s, d, b) => {
  await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.wait("Da hat etwas nicht geklappt", 60000); await b.click("Mehr dazu"); await b.click("Fragen noch einmal beantworten"); await b.wait("Hallo"); await d.ready(); await d.hello(); await d.me(); await b.wait("Welche Platte"); await d.shot("second-round");
  same(await b.js(`[...document.querySelectorAll(".disk .role")].map((x) => x.textContent)`), ["Fotos und Dateien", "Backup"], "the system is not asked again after the restart"); await b.click("Weiter"); await d.extras(); await d.confirm(); await d.progress(5); same(s.steps().filter((x) => x[0] === "to-disk").length, 1, "copied once"); await d.sheet(); }, { error: "disks" }];

let failed = 0;
const names = Object.keys(TESTS).filter((n) => !only.length || only.some((o) => n.includes(o)));
async function lane(k, queue) {
  const port = base + 3 * k, b = await browser(port + 1);
  for (let name = queue.shift(); name; name = queue.shift()) {
    const [scene, test, o] = TESTS[name], s = new Server(scene, port, o), extra = [];
    b.errors.length = 0;
    try {
      await b.size(390, 844, true, 2); await b.dark(false);
      const d = new Drive(b, pictures, name.replace(/[^a-z0-9]+/gi, "-") + "-");
      await test(s, d, b, async () => { const x = await browser(port + 2); extra.push(x); await x.size(390, 844, true, 1); return x; });
      if (b.errors.length) throw new Error("errors of the page: " + b.errors.join(" / "));
      console.log(`ok      ${name}`);
    } catch (e) {
      failed++; console.log(`FAILED  ${name}: ${e.message}`);
      if (pictures) await b.shot(join(pictures, `FAILED-${name.replace(/[^a-z0-9]+/gi, "-")}.png`)).catch(() => {});
    }
    for (const x of extra) await x.close();
    await b.blank().catch(() => {}); await s.stop();
  }
  await b.close();
}
const queue = [...names];
await Promise.all([0, 1, 2, 3].slice(0, names.length).map((k) => lane(k, queue)));
console.log(`${names.length - failed} of ${names.length} fine`);
process.exit(failed ? 1 : 0);
