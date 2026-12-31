/* offline.html: asks every few seconds whether the server is back and then opens the page that was wanted. */
const theme = /(?:^|;\s*)bcc_theme=(light|dark)/.exec(document.cookie);
if (theme) document.documentElement.dataset.theme = theme[1];

const button = document.getElementById("again");
let asking = false;

async function ask() {
  if (asking) return;
  asking = true;
  const stop = new AbortController();
  const t = setTimeout(() => stop.abort(), 10000);
  try {
    if ((await fetch("/api/health", { cache: "no-store", signal: stop.signal })).ok) { location.reload(); return; }
  } catch { /* still off */ } finally { clearTimeout(t); asking = false; }
}

button.addEventListener("click", async () => {
  button.disabled = true; button.textContent = "Ich versuche es …";
  await Promise.all([ask(), new Promise((r) => setTimeout(r, 700))]);
  button.disabled = false; button.textContent = "Jetzt versuchen";
});
setInterval(() => { if (document.visibilityState === "visible") ask(); }, 5000);
document.addEventListener("visibilitychange", () => { if (document.visibilityState === "visible") ask(); });
window.addEventListener("online", ask);
