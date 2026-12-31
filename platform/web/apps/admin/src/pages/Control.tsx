import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { AlarmClock, Power, PowerOff, RotateCw } from "lucide-react";
import { post } from "@ui/api";
import { Alert, Button, Dialog, Field, Input, Spinner, useToast } from "@ui/components";
import { nextTime, spanText, wakeDate, wakeText } from "./wake";

/** "until": switch off now, the server starts again by itself at a chosen time */
export type PowerAction = "reboot" | "poweroff" | "until";

const LAST = "bcc-aus-bis";     // the time chosen last, as a start for the next time
const lastTime = () => { try { return localStorage.getItem(LAST) ?? "07:00"; } catch { return "07:00"; } };

const WARN: Record<string, string> = {
  docker: "Alle Container (auch diese Website) starten neu – die Seite ist ein paar Sekunden nicht erreichbar.",
  "bcc-api": "Diese Verwaltung ist ein paar Sekunden nicht erreichbar.",
  ssh: "Bestehende SSH-Verbindungen bleiben bestehen.",
  caddy: "Alle Websites sind ein paar Sekunden nicht erreichbar.",
};

/** Small restart button with a confirmation dialog, for a service or a container. */
export function RestartButton({ kind, id, label, highlight }: { kind: "services" | "containers"; id: string; label: string; highlight?: boolean }) {
  const toast = useToast();
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const run = async () => {
    setBusy(true);
    try {
      await post(`/api/admin/${kind}/${encodeURIComponent(id)}/restart`);
      toast("ok", `${label} wird neu gestartet.`);
      setOpen(false);
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <Button size="sm" variant={highlight ? "primary" : "ghost"} icon={<RotateCw size={14} />} onClick={() => setOpen(true)}
        title={`${label} neu starten`} aria-label={`${label} neu starten`}>{highlight ? "Starten" : undefined}</Button>
      <Dialog open={open} onClose={() => !busy && setOpen(false)} title={`${label} neu starten?`}
        footer={<><Button onClick={() => setOpen(false)} disabled={busy}>Abbrechen</Button>
          <Button variant="primary" loading={busy} onClick={run}>Neu starten</Button></>}>
        <p className="muted" style={{ margin: 0 }}>{WARN[id] ?? "Der Dienst ist für einen Moment nicht verfügbar."}</p>
      </Dialog>
    </>
  );
}

/** Reboot / shutdown with the admin password as confirmation. */
export function PowerDialog({ action, onClose, onDone }: { action: PowerAction | null; onClose: () => void; onDone: (a: PowerAction, wake?: Date) => void }) {
  const [pw, setPw] = useState("");
  const [time, setTime] = useState(lastTime);
  const [now, setNow] = useState(() => new Date());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { setPw(""); setError(null); }, [action]);
  // keeps "in 6 Stunden 40 Minuten" (and today / tomorrow) right while the dialog is open
  useEffect(() => {
    if (action !== "until") return;
    setNow(new Date());
    const t = setInterval(() => setNow(new Date()), 5000);
    return () => clearInterval(t);
  }, [action]);
  if (!action) return null;
  const reboot = action === "reboot", until = action === "until";
  const wake = until ? nextTime(time, now) : null;
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      if (until) {
        if (!wake) throw new Error("Bitte eine Uhrzeit wählen.");
        await post("/api/admin/power", { action: "poweroff", password: pw, until: Math.round(wake.getTime() / 1000) });
        try { localStorage.setItem(LAST, time); } catch { /* private mode */ }
        onDone(action, wake);
        return;
      }
      await post("/api/admin/power", { action, password: pw });
      onDone(action);
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog open onClose={() => !busy && onClose()} title={reboot ? "Server neu starten?" : until ? "Herunterfahren bis …" : "Server herunterfahren?"}
      footer={<><Button onClick={onClose} disabled={busy}>Abbrechen</Button>
        <Button type="submit" form="power-form" variant={reboot ? "primary" : "danger"} loading={busy}
          icon={reboot ? <RotateCw size={16} /> : <PowerOff size={16} />}>{reboot ? "Neu starten" : "Herunterfahren"}</Button></>}>
      <form id="power-form" className="stack" onSubmit={submit}>
        {error && <Alert>{error}</Alert>}
        {until ? (
          <>
            <Field label="Wieder einschalten um">
              {(id) => <Input id={id} type="time" value={time} onChange={(e) => { setTime(e.target.value); setNow(new Date()); }} required autoFocus />}
            </Field>
            <p className="muted" style={{ margin: 0 }}>
              {wake ? <>Der Server geht jetzt aus und startet <strong>{wakeText(wake, now)}</strong> von selbst wieder, also in {spanText(wake.getTime() - now.getTime())}. </> : null}
              Bis dahin sind NAS, Netzlaufwerk, Passwörter und alle Websites nicht erreichbar.
            </p>
          </>
        ) : reboot ? (
          <p className="muted" style={{ margin: 0 }}>NAS, Netzlaufwerk und alle Websites sind etwa 1–2 Minuten nicht erreichbar.</p>
        ) : (
          <Alert tone="warn">
            Danach ist der Server <strong>aus</strong> – NAS, Netzlaufwerk und Websites gehen erst wieder, wenn jemand am Gerät den
            Einschaltknopf drückt. Von unterwegs kannst du ihn nicht wieder einschalten.
          </Alert>
        )}
        <Field label="Admin-Passwort zur Bestätigung">
          {(id) => <Input id={id} type="password" autoComplete="current-password" value={pw} onChange={(e) => setPw(e.target.value)} required autoFocus={!until} />}
        </Field>
      </form>
    </Dialog>
  );
}

/** Full-screen state after reboot/shutdown. Reloads the page when the server is back. */
export function PowerOverlay({ action, wake }: { action: PowerAction; wake?: Date | null }) {
  const [phase, setPhase] = useState<"going" | "down" | "back">("going");
  useEffect(() => {
    if (action === "poweroff") return;
    let alive = true;
    let wasDown = false;
    const tick = async () => {
      try {
        const r = await fetch("/api/health", { cache: "no-store" });
        if (r.ok && wasDown) { setPhase("back"); setTimeout(() => location.reload(), 1200); return; }
        if (!r.ok) { wasDown = true; setPhase("down"); }
      } catch {
        wasDown = true;
        setPhase("down");
      }
      if (alive) setTimeout(tick, action === "until" ? 15000 : 3000);
    };
    const t = setTimeout(tick, 4000);
    return () => { alive = false; clearTimeout(t); };
  }, [action]);
  return (
    <div className="overlay" style={{ zIndex: 80 }}>
      <div className="dialog" style={{ padding: "32px 28px", textAlign: "center" }}>
        <div style={{ display: "grid", placeItems: "center", marginBottom: 14 }}>
          {action === "poweroff" ? <Power size={36} color="var(--text-3)" /> : action === "until" ? <AlarmClock size={36} color="var(--accent)" /> : <Spinner large />}
        </div>
        <h2>{action !== "reboot" && phase !== "back" ? "Server wird heruntergefahren" : phase === "back" ? "Server ist wieder da" : "Server startet neu…"}</h2>
        <p className="muted small" style={{ marginBottom: 0 }}>
          {action === "poweroff"
            ? "Du kannst dieses Fenster schließen. Zum Einschalten den Knopf am Gerät drücken."
            : phase === "back" ? "Die Seite wird neu geladen."
            : action === "until" ? `Er startet ${wake ? wakeDate(wake) : "zur gewählten Zeit"} von selbst wieder. Früher geht es mit dem Knopf am Gerät. Du kannst dieses Fenster schließen.` : "Die Seite lädt automatisch neu, sobald der Server erreichbar ist."}
        </p>
      </div>
    </div>
  );
}
