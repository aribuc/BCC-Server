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
  docker: "All containers (this website as well) restart. The page is gone for a few seconds.",
  "bcc-api": "This administration is gone for a few seconds.",
  ssh: "Open SSH connections stay open.",
  caddy: "All websites are gone for a few seconds.",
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
      toast("ok", `${label} is restarting.`);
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
        title={`Restart ${label}`} aria-label={`Restart ${label}`}>{highlight ? "Start" : undefined}</Button>
      <Dialog open={open} onClose={() => !busy && setOpen(false)} title={`Restart ${label}?`}
        footer={<><Button onClick={() => setOpen(false)} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} onClick={run}>Restart</Button></>}>
        <p className="muted" style={{ margin: 0 }}>{WARN[id] ?? "The service is gone for a moment."}</p>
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
  // keeps "in 6 hours 40 minutes" (and today / tomorrow) right while the dialog is open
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
        if (!wake) throw new Error("Please choose a time.");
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
    <Dialog open onClose={() => !busy && onClose()} title={reboot ? "Restart the server?" : until ? "Shut down until …" : "Shut down the server?"}
      footer={<><Button onClick={onClose} disabled={busy}>Cancel</Button>
        <Button type="submit" form="power-form" variant={reboot ? "primary" : "danger"} loading={busy}
          icon={reboot ? <RotateCw size={16} /> : <PowerOff size={16} />}>{reboot ? "Restart" : "Shut down"}</Button></>}>
      <form id="power-form" className="stack" onSubmit={submit}>
        {error && <Alert>{error}</Alert>}
        {until ? (
          <>
            <Field label="Switch on again at">
              {(id) => <Input id={id} type="time" value={time} onChange={(e) => { setTime(e.target.value); setNow(new Date()); }} required autoFocus />}
            </Field>
            <p className="muted" style={{ margin: 0 }}>
              {wake ? <>The server switches off now and starts again by itself <strong>{wakeText(wake, now)}</strong>, in {spanText(wake.getTime() - now.getTime())}. </> : null}
              Until then the NAS, the network drive and all websites are gone.
            </p>
          </>
        ) : reboot ? (
          <p className="muted" style={{ margin: 0 }}>The NAS, the network drive and all websites are gone for 1 to 2 minutes.</p>
        ) : (
          <Alert tone="warn">
            The server is <strong>off</strong> then. The NAS, the network drive and the websites only work again when somebody presses the power
            button on the device. You cannot switch it on from elsewhere.
          </Alert>
        )}
        <Field label="Admin password to confirm">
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
        <h2>{action !== "reboot" && phase !== "back" ? "The server is shutting down" : phase === "back" ? "The server is back" : "The server is restarting…"}</h2>
        <p className="muted small" style={{ marginBottom: 0 }}>
          {action === "poweroff"
            ? "You can close this window. Press the button on the device to switch it on."
            : phase === "back" ? "The page is being reloaded."
            : action === "until" ? `It starts again by itself ${wake ? wakeDate(wake) : "at the chosen time"}. The button on the device starts it earlier. You can close this window.` : "The page reloads by itself as soon as the server is back."}
        </p>
      </div>
    </div>
  );
}
