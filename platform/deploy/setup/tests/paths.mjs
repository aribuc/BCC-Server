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
  WIN = D("nvme-WD_Blue_SN570_1TB_22123A8"), SAME = D("ata-TOSHIBA_HDWD110_78UTK1NS"), SAME2 = D("ata-TOSHIBA_HDWD110_91XTK7FS"), FILES = D("ata-ST2000DM008-2FR102_ZFL1A2B3"), USB = D("usb-WD_Elements_25A2_575842314139-0:0"),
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
  ok(!existsSync(join(s.dir, "pin")), "the PIN is gone when the account is there");
  return { erase, sheet };
}

const TESTS = {
  "one empty disk": ["one", async (s, d) => { const r = await plain(s, d, { system: SSD, data: "system", keep: "0", backup: "" }); same(r.erase, [], "nothing to erase"); ok(r.sheet["Server-Code"] === "Y0HF-PZ1V-WJ9V-XVYB", "code"); }],
  "one disk with Windows": ["one-windows", async (s, d) => { const r = await plain(s, d, { system: WIN, data: "system", keep: "0", backup: "" }); same(r.erase.length, 1, "erase list"); }],
  "two disks, one much bigger": ["two", (s, d) => plain(s, d, { system: SMALL, data: HDD, keep: "0", backup: "" })],
  "two disks of about the same size": ["two-same", (s, d) => plain(s, d, { system: WIN, data: "system", keep: "0", backup: SAME })],
  "old BIOS, only an NVMe disk": ["bios-one", async (s, d) => { await d.open(await s.url()); await d.hello(); await d.me(); await d.b.wait("Please start it differently once"); await d.shot("uefi"); }],
  "old BIOS, NVMe and SATA": ["bios-two", (s, d) => plain(s, d, { system: SAME, data: "system", keep: "0", backup: SSD })],
  "three disks": ["three", async (s, d) => { const r = await plain(s, d, { system: SMALL, data: FILES, keep: "0", backup: USB }); same(r.erase.length, 3, "erase list"); }],
  "old data disk stays": ["kept", async (s, d) => { const r = await plain(s, d, { system: SMALL, data: OLD, keep: "1", backup: HDD }); same(r.erase.length, 1, "erase list"); }],
  "own Debian": ["own", async (s, d) => { await plain(s, d, { system: "", data: FILES, keep: "0", backup: USB }, ["packages", "base", "disks", "containers", "web", "install", "apps", "admin", "finish"]); }],
  "own Debian without another disk": ["own-alone", (s, d) => plain(s, d, { system: "", data: "system", keep: "0", backup: "" }, ["packages", "base", "disks", "containers", "web", "install", "apps", "admin", "finish"])],

  "old encrypted data disk": ["kept-locked", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Key of this disk"); await d.shot("locked");
    await b.click("Next"); await b.wait("The key of the old disk is still missing"); await b.fill("naskey", NASKEY.replace("ABCDE", "ABCDF")); await b.click("Next"); await b.wait("The key does not fit"); await d.shot("wrong-key");
    await b.fill("naskey", NASKEY.toLowerCase().replaceAll("-", " ")); await b.click("Next"); await d.extras(); await d.confirm(); await d.progress(5); await d.sheet(); await d.done();
    same(s.steps().find((x) => x[0] === "disks")[1], NASKEY, "recovery key for the step disks"); }],

  "restore": ["restore", async (s, d, b) => {
    await d.open(await s.url()); await d.hello("Restore from a backup"); await b.wait("Your backup key"); await b.fill("key", "AAAA-BBBB"); await b.click("Open the backup"); await b.wait("Something is missing");
    await b.fill("key", KEY.replace("AAAA", "AAAB")); await b.click("Open the backup"); await b.wait("does not fit the backup"); await d.shot("wrong-key");
    await b.fill("key", KEY.toLowerCase()); await b.click("Open the backup"); await b.wait("Your backup is here"); await d.shot("night"); await b.click("Use another backup");
    await b.js(`(() => { const s = document.querySelector("select"); s.value = "bcc-5"; s.onchange(); })()`); await b.wait("Older backup"); await d.shot("older"); await b.click("Next");
    await d.disks(); await d.confirm(); await d.progress(5); const sheet = await d.sheet(); ok(await b.has("Good to know") && await b.has("as it was on 24 Dec 2026"), "notes of the restore"); await d.done();
    same(s.steps().map((x) => x[0]), BACK, "steps"); same(s.steps().find((x) => x[0] === "restore")[1], KEY, "backup key for the step restore");
    const e = s.env_of("restore"); same([e.SYSTEM_DISK, e.DATA_DISK, e.BACKUP_DISK, e.BACKUP_KEEP, e.VERSION, e.SOURCE], [SMALL, HDD, BACKUP, "1", "bcc-5", BACKUP], "plan"); ok(sheet["Password"], "password"); }],
  "restore on one disk": ["restore-one", async (s, d) => {
    await d.open(await s.url()); await d.hello("Restore from a backup"); await d.key(KEY); await d.disks(); await d.confirm(); await d.progress(5); await d.sheet(); await d.done();
    const e = s.env_of("restore"); same([e.SYSTEM_DISK, e.DATA, e.BACKUP_DISK], [SSD, "system", BACKUP], "plan"); }],
  "restore, old data disk is fine": ["restore-kept", async (s, d) => {
    await d.open(await s.url()); await d.hello("Restore from a backup"); await d.key(KEY); await d.disks(); const erase = await d.confirm(); await d.progress(5); await d.sheet(); await d.done();
    const e = s.env_of("restore"); same([e.DATA_DISK, e.DATA_KEEP, e.BACKUP_KEEP], [LOCKED, "1", "1"], "plan"); same(erase.length, 1, "only the system disk is erased"); }],
  "new although there is a backup": ["restore", async (s, d, b) => {
    await d.open(await s.url()); await d.hello("Set up as new"); await d.me(); await b.wait("Which disk"); ok(!(await b.has("Backup of a BCC server")) || (await b.has("left alone")), "backup is not suggested for erasing");
    await b.click("Backup: choose another disk"); await b.wait("Disk for the backup"); await sleep(400); await d.shot("choose"); await b.click("Hard disk, 1 TB"); await b.wait("Will be erased: Backup of a BCC server"); await b.click("Next"); await d.extras();
    await b.wait("What happens now"); same(await b.js(`document.querySelectorAll(".tick").length`), 2, "second yes for the backup"); await b.js(`document.querySelectorAll(".tick")[0].click()`); await b.click("Set up now"); await b.wait("Please tick the box first");
    await d.confirm(); await d.progress(5); same(s.env_of("disks").BACKUP_KEEP, "0", "backup disk is made new"); }],

  "choosing disks": ["three", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Which disk"); const cards = () => b.js(`[...document.querySelectorAll(".disk b")].map((x) => x.textContent)`);
    await b.click("Photos and files: choose another disk"); await b.wait("Best is the biggest disk"); await sleep(400); await d.shot("choose"); await b.click("USB disk, 2 TB"); await sleep(300); same(await cards(), ["SSD, 240 GB", "USB disk, 2 TB", "Hard disk, 2 TB"], "data and backup swap");
    await b.click("System: choose another disk"); await b.wait("The server itself runs here"); await b.click("Hard disk, 2 TB"); await sleep(300); same(await cards(), ["Hard disk, 2 TB", "USB disk, 2 TB", "SSD, 240 GB"], "system and backup swap");
    await b.click("Photos and files: choose another disk"); await b.wait("On the system disk as well"); await b.click("On the system disk as well"); await sleep(300); ok(await b.has("On the system disk") || await b.has("System, photos and files"), "both on one");
    await b.click("Backup: choose another disk"); await b.wait("No backup"); await b.click("No backup"); await sleep(400); ok(await b.has("If the disk breaks one day"), "warning without backup"); await d.shot("no-backup");
    await b.reload(); await b.wait("Which disk"); ok(await b.has("System, photos and files"), "choices are still there after a reload");
    s.put("unplug", "hdd-files"); await b.js(`window.scrollTo(0, 99999)`); await b.click("Search again"); await b.wait("SSD, 240 GB"); await d.ready(); ok(!(await b.has("Hard disk, 2 TB")), "pulled disk is gone"); }],
  "RAID on two disks of the same size": ["raid", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Which disk"); await d.shot("offer"); await b.click("RAID"); await b.wait("Room for your files: 1 TB"); await d.shot("raid", true);
    same(await b.js(`[...document.querySelectorAll(".disk b")].map((x) => x.textContent)`), ["SSD, 240 GB", "Hard disk, 1 TB", "Hard disk, 1 TB", "None"], "cards"); await b.reload(); await b.wait("Room for your files"); await b.click("Next"); await d.extras(); await b.wait("Please type it in again"); await d.me(); await b.wait("Room for your files"); await d.disks(); await d.extras();
    same((await d.confirm()).length, 1, "erase list"); await d.progress(5); await d.sheet(); await d.done();
    const e = s.env_of("disks"); same([e.SYSTEM_DISK, e.DATA_DISK, e.RAID, e.RAID1_DISK, e.BACKUP_DISK].map(String), [SMALL, SAME, "1", SAME2, ""], "plan"); }],
  "RAID and back to the backup disk": ["raid", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Which disk"); await b.click("RAID"); await b.wait("Room for your files"); await b.click("Backup disk"); await b.wait("Every night a copy goes"); await b.click("Next"); await d.extras(); await d.confirm(); await d.progress(5);
    const e = s.env_of("disks"); same([e.DATA_DISK, e.RAID, e.BACKUP_DISK], [SAME, "0", SAME2], "plan"); }],
  "RAID of the system disk and another one": ["two-same", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Which disk"); await b.click("RAID"); await b.wait("second copy"); await d.shot("raid-system", true); await b.click("Next"); await d.extras(); await d.confirm(); await d.progress(5);
    const e = s.env_of("disks"); same([e.SYSTEM_DISK, e.DATA, e.RAID, e.RAID1_DISK, e.BACKUP_DISK], [WIN, "system", "1", SAME, ""], "plan"); }],
  "change: new disk for the RAID": ["change-raid", async (s, d, b) => {
    await b.go(await s.url()); await b.wait("One disk of your RAID is missing"); await d.ready(); await d.shot("raid-missing"); await b.click("Replace the broken disk"); await b.wait("New disk for the RAID"); await d.ready(); await sleep(1500); ok(await b.has("Too small"), "small disks cannot be chosen"); await d.shot("raid-choose");
    await b.click("USB disk, 2 TB"); await sleep(300); await b.click("Next"); await b.wait("What changes"); await b.js(`document.querySelectorAll(".tick").forEach((x) => x.click())`); await b.click("Apply"); await b.wait("Everything is changed", 60000);
    const e = s.env_of("disks"); same([e.RAID, e.RAID1_DISK, e.BACKUP_DISK, e.DATA], ["1", USB, "", ""], "plan"); }],
  "no disk": ["none", async (s, d, b) => { await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("I cannot find a disk"); await d.shot("no-disk"); s.put("plug", "ssd"); await b.click("Search again"); await b.wait("SSD, 500 GB"); }],
  "disk too small": ["tiny", async (s, d, b) => { await d.open(await s.url()); await d.hello(); await d.me(); await b.wait("Which disk"); await d.shot("tiny"); await b.click("Next"); await b.wait("The disk for the system is still missing"); await d.shot("tiny-error"); }],
  "backup disk is plugged in later": ["one", async (s, d, b) => { await d.open(await s.url()); ok(!(await b.has("Restore from")), "nothing to restore yet"); }],

  "bad names, PINs and passwords": ["one", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await b.wait("Who are you"); await b.click("Next"); await b.wait("What is your name?"); await b.fill("name", "Jörg Müller"); same(await b.js(`document.getElementById("name").value`), "joerg-mueller", "umlauts");
    await b.fill("name", "admin"); await b.click("Next"); await b.wait("The server needs the name"); await d.shot("bad-name"); await b.fill("name", "anna"); await b.click("Next"); await b.wait("Please fill this in"); await b.fill("pin", "12"); await b.click("Next"); await b.wait("too short");
    await b.fill("pin", "1234"); await b.fill("pin2", "1235"); await b.click("Next"); await b.wait("not the same"); await b.fill("pin2", "1234"); await b.click("Next"); await b.wait("guess this PIN quickly"); await b.click("Show"); await d.shot("eye"); await b.click("Next"); await b.wait("Which disk");
    await b.click("Back"); await b.wait("Who are you"); same(await b.js(`document.getElementById("name").value`), "anna", "name is kept"); }],

  "wrong code": ["one", async (s, d, b) => {
    const url = await s.url(), right = url.split("#")[1]; await b.go(url.replace(/#.*/, "")); await b.wait("Connect to the server"); await d.shot("connect"); await b.fill("code", "abc"); await b.click("Connect"); await b.wait("not 16 characters yet");
    for (let i = 0; i < 4; i++) { await b.fill("code", "ABCDEFGHJKMNPQR" + i); await sleep(350); } await b.wait("wrong tries"); await d.shot("wrong-code");
    await sleep(4500); await b.fill("code", right.toLowerCase().replace(/(.{4})(?=.)/g, "$1 ")); await b.wait("Hello!"); }],

  "reload everywhere": ["three", async (s, d, b) => {
    await d.open(await s.url()); await b.reload(); await b.wait("Hello!"); await d.ready(); await d.hello(); await b.wait("Who are you"); await b.reload(); await b.wait("Who are you"); await d.me(); await b.wait("Which disk"); await b.reload(); await b.wait("Which disk"); await d.ready(); await b.wait("Hard disk, 2 TB"); await b.click("Next"); await b.wait("What should it");
    await b.click("Smart home"); await sleep(500); await b.reload(); await b.wait("What should it"); same(await b.js(`document.querySelectorAll(".switch")[1].getAttribute("aria-checked")`), "true", "switch after a reload"); await b.click("Next");
    await b.wait("Please type it in again"); await d.shot("again"); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.reload(); await b.wait("%"); await b.wait("The server restarts", 60000);
    await d.progress(5); await b.reload(); await b.wait("mergency sheet"); ok((await d.sheet())["Password"], "sheet after a reload");
    ok(s.env_of("install").FEATURES.includes("vaultwarden=off homeassistant=on"), "only what was switched on"); await d.done(); }],
  "power cut": ["three", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.wait("The server restarts", 60000);
    for (let i = 0; i < 400 && !s.steps().some((x) => x[0] === "containers"); i++) await sleep(50);
    await s.kill(); s.start(); await d.progress(5); same(s.steps().filter((x) => x[0] === "disks").length, 1, "a finished step does not run again"); same(s.steps().filter((x) => x[0] === "containers").length, 2, "the interrupted step runs again"); await d.sheet(); await d.done(); }, { speed: 40 }],
  "page was closed": ["one", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.wait("The server restarts", 60000); await b.blank();
    for (let i = 0; i < 1200 && s.read("screen.json").stage !== "finish"; i++) await sleep(100);
    same(s.read("screen.json").stage, "finish", "nobody is needed until the end"); await b.go(await s.url()); await d.sheet(); }],
  "two phones": ["one", async (s, d, b, more) => {
    const c = await more(), e = new Drive(c); await d.open(await s.url()); await e.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await c.wait("%", 20000);
    await d.progress(5); await e.progress(1); ok((await e.sheet())["Password"] === (await d.sheet())["Password"], "same sheet on both"); await d.done(); await c.wait("What to do next"); }],
  "nobody may start twice": ["one", async (s, d, b) => {
    await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); ok(!(await b.has("Set up now")), "no second start"); await d.progress(5); same(s.steps().filter((x) => x[0] === "to-disk").length, 1, "copied once"); }],

  "change: parts and a backup disk": ["change", async (s, d, b) => {
    await b.go(await s.url()); await b.wait("What should your server be able to do?"); await d.ready(); await d.shot("change"); ok(await b.js(`[...document.querySelectorAll(".bottom .btn")].pop().disabled`), "nothing changed yet"); await b.click("Smart home"); await b.click("Network drive"); await b.click("Add a backup disk"); await b.wait("Disk for the backup"); await d.ready(); await sleep(1500);
    await b.click("USB disk, 2 TB"); await b.wait("New backup disk"); await d.shot("change-disk"); await b.click("Next"); await b.wait("What changes"); await d.shot("change-check", true); await b.js(`document.querySelectorAll(".tick").forEach((x) => x.click())`); await b.click("Apply");
    await b.wait("Everything is changed", 60000); await d.shot("change-done"); await b.click("Done"); await b.wait("You can close this page"); same(s.steps().map((x) => x[0]), ["packages", "base", "disks", "containers", "install", "finish"], "steps");
    const e = s.env_of("install"); same([e.FEATURES, e.BACKUP_DISK, e.DATA_DISK, e.SYSTEM_DISK], ["samba=off vaultwarden=on homeassistant=on nightmode=on dnsfilter=on", USB, "", ""], "plan"); }],
};
for (const step of [...FULL, "restore", "web"]) TESTS[`error in step ${step}`] = [step === "restore" ? "restore" : step === "web" ? "own" : "three", async (s, d, b) => {
  await d.open(await s.url());
  if (step === "restore") { await d.hello("Restore from a backup"); await d.key(KEY); await d.disks(); } else { await d.hello(); await d.me(); await d.disks(); await d.extras(); }
  await d.confirm(); await b.wait("Something did not work", 60000); await d.shot(`error-${step}`); await b.click("More about this"); await b.wait("a longer technical message", 5000);
  await b.click("Try again"); for (let i = 0; i < 50 && await b.has("Something did not work"); i++) await sleep(100);
  if (step === "admin") { await b.wait("I need you for a moment"); await b.fill("n-pin", ME.pin); await b.click("Next"); }
  if (step === "restore") { await b.wait("I need you for a moment"); await b.fill("n-backupkey", KEY); await b.click("Next"); }
  await d.progress(5); await d.sheet(); await d.done(); same(s.steps().filter((x) => x[0] === step).length, 2, "the step ran twice"); }, { error: step }];
TESTS["back to the questions after an error"] = ["two", async (s, d, b) => {
  await d.open(await s.url()); await d.hello(); await d.me(); await d.disks(); await d.extras(); await d.confirm(); await b.wait("Something did not work", 60000); await b.click("More about this"); await b.click("Answer the questions again"); await b.wait("Hello!"); await d.ready(); await d.hello(); await d.me(); await b.wait("Which disk"); await d.shot("second-round");
  same(await b.js(`[...document.querySelectorAll(".disk .role")].map((x) => x.textContent)`), ["Photos and files", "Backup"], "the system is not asked again after the restart"); await b.click("Next"); await d.extras(); await d.confirm(); await d.progress(5); same(s.steps().filter((x) => x[0] === "to-disk").length, 1, "copied once"); await d.sheet(); }, { error: "disks" }];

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
