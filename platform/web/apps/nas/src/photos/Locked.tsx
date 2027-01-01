/**
 * Fotos › Gesperrt: the locked folder. Opens only with Windows Hello / a passkey (WebAuthn PRF) or the recovery code;
 * its key and photos stay in RAM and are forgotten after 5 minutes without activity, on reload or with „Sperren“.
 */
import { useCallback, useEffect, useMemo, useState } from "react";
import type { FormEvent } from "react";
import { ArrowLeft, Check, ChevronLeft, ChevronRight, Film, Image as ImageIcon, KeyRound, Lock, LockOpen, ShieldCheck, Trash2, Undo2, X } from "lucide-react";
import { Alert, Badge, Button, Card, Dialog, Empty, Field, Input, Loading, useToast } from "@ui/components";
import { dateTime } from "@ui/format";
import * as session from "../e2e/session";
import type { Closed as Look, Copy, Device } from "../e2e/lockedKeys";
import { LockedKeys } from "../e2e/lockedKeys";
import { deviceFingerprint, lockedRemoveBlocked } from "../e2e/locked";
import * as d from "./data";
import type { Photo } from "./gallery";
import { Stage } from "./Stage";

const NO_PRF = "Dieser Browser kann den gesperrten Ordner nicht öffnen.";

function useLockOpen(): boolean {
  const [open, setOpen] = useState(session.lockedOpen());
  useEffect(() => session.onLockChange(() => setOpen(session.lockedOpen())), []);
  return open;
}

export default function Locked({ reload }: { reload: () => void }) {
  const open = useLockOpen();
  return open ? <OpenFolder reload={reload} /> : <Closed />;
}

// ------------------------------------------------------------ locked: set up, ask for access, open
function Closed() {
  const toast = useToast();
  const [look, setLook] = useState<Look | null>(null);
  const [supported, setSupported] = useState<boolean | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [tick, setTick] = useState(0);
  const lk = session.lockedKeys();

  useEffect(() => {
    if (!lk) return;
    let alive = true;
    Promise.all([lk.look(), LockedKeys.supported()])
      .then(([l, sup]) => { if (alive) { setLook(l); setSupported(sup); } })   // keeps an action's error
      .catch((e) => alive && setError((e as Error).message));
    return () => { alive = false; };
  }, [lk, tick]);

  const run = async (fn: () => Promise<unknown>, ok?: string) => {
    setBusy(true); setError(null);
    try { await fn(); if (ok) toast("ok", ok); } catch (e) { setError((e as Error).message); } finally { setBusy(false); setTick((t) => t + 1); }
  };

  if (!lk) return <Alert>Bitte melde dich neu an.</Alert>;
  if (error && !look) return <Alert>{error}</Alert>;
  if (!look || supported === null) return <Loading />;
  const { state, copy, empty, fingerprint } = look;
  // no way in from here: waiting, never asked, or Windows Hello did not work just now
  const outside = supported && (state === "pending" || state === "unregistered" || (state === "ready" && !!error));
  const noPrf = <Alert tone="warn">{NO_PRF} Dafür braucht er Windows Hello oder einen Passkey (z. B. Edge oder Chrome).</Alert>;

  return (
    <div className="stack" style={{ maxWidth: 560 }}>
      {error && <Alert>{error}</Alert>}
      {state === "none" && (!supported ? noPrf : (
        <Card pad>
          <div className="stack">
            <div className="row" style={{ gap: 8 }}><Lock size={18} /><strong>Gesperrter Ordner</strong></div>
            <p className="muted small" style={{ margin: 0 }}>
              Fotos hier sind extra verschlüsselt: nur mit Windows Hello oder Passkey auf freigeschalteten Geräten lesbar.
              Sie erscheinen nicht in der Zeitleiste, Suche oder bei Duplikaten.
            </p>
            <Alert tone="warn">Ohne Wiederherstellungs-Code und ohne freigeschaltetes Gerät sind gesperrte Fotos verloren.</Alert>
            <Alert tone="info">Bitte vorher auf jedem Handy die BCC Gallerie und die BCC-App aktualisieren – ältere Versionen laden gesperrte Fotos sonst wieder hoch.</Alert>
            <Button variant="primary" icon={<ShieldCheck size={16} />} loading={busy}
              onClick={() => run(() => session.unlockLocked("setup"), "Gesperrter Ordner eingerichtet.")}>Einrichten</Button>
          </div>
        </Card>
      ))}
      {state === "ready" && (
        <Empty icon={<Lock size={26} />} title="Gesperrt" text="Öffnen mit Windows Hello oder Passkey."
          action={<Button variant="primary" icon={<LockOpen size={16} />} loading={busy} onClick={() => run(() => session.unlockLocked("hello"))}>Entsperren</Button>} />
      )}
      {state === "pending" && (
        <Card pad>
          <div className="stack">
            <Alert tone="info">Dieser Browser wartet auf Freigabe. Öffne den gesperrten Ordner auf einem freigeschalteten Gerät und tippe dort „Freigeben“.</Alert>
            {fingerprint && <p className="small" style={{ margin: 0 }}>Prüfzeichen dieses Browsers: <strong className="mono">{fingerprint}</strong><br />
              <span className="muted">Gib nur frei, wenn das freigebende Gerät genau dieses Prüfzeichen zeigt.</span></p>}
            <Button onClick={() => setTick((t) => t + 1)}>Erneut prüfen</Button>
          </div>
        </Card>
      )}
      {state === "unregistered" && (!supported ? noPrf : (
        <Card pad>
          <div className="stack">
            <p className="muted small" style={{ margin: 0 }}>Dieser Browser hat noch keinen Zugang zum gesperrten Ordner.</p>
            <Button variant="primary" icon={<ShieldCheck size={16} />} loading={busy}
              onClick={() => run(() => lk.register(), "Zugang angefragt.")}>Zugang anfragen</Button>
          </div>
        </Card>
      ))}
      {(state === "pending" || state === "unregistered") && supported && copy !== "none" && !!session.currentKeys()?.hasRecovery && (
        <CodeForm label="Mit Wiederherstellungs-Code öffnen" button="Öffnen" busy={busy}
          hint={copy === "old" ? "Nimm hier den Code, der vor deinem neuen galt. Er wird nicht gespeichert." : undefined}
          onCode={(code) => run(() => session.unlockLocked({ code }))} />
      )}
      {outside && empty && (
        <Card pad>
          <div className="stack">
            <div className="row" style={{ gap: 8 }}><ShieldCheck size={18} /><strong>Neu einrichten</strong></div>
            <p className="muted small" style={{ margin: 0 }}>
              Im gesperrten Ordner liegt gerade nichts. Kommst du auf keinem Gerät mehr hinein, richte ihn hier einfach neu ein.
              Deine anderen Geräte brauchen danach einmal eine neue Freigabe.
            </p>
            <Button icon={<ShieldCheck size={16} />} loading={busy}
              onClick={() => run(() => session.unlockLocked("anew"), "Gesperrter Ordner neu eingerichtet.")}>Neu einrichten</Button>
          </div>
        </Card>
      )}
    </div>
  );
}

function CodeForm({ label, button, busy, onCode, hint = "24 Zeichen, Bindestriche und Leerzeichen sind egal. Er wird nicht gespeichert." }: {
  label: string; button: string; busy: boolean; onCode: (code: string) => void; hint?: string;
}) {
  const [code, setCode] = useState("");
  const submit = (e: FormEvent) => { e.preventDefault(); onCode(code); };
  return (
    <form className="card card-pad stack" onSubmit={submit}>
      <div className="row small" style={{ gap: 8 }}><KeyRound size={16} /><strong>{label}</strong></div>
      <Field label="Wiederherstellungs-Code" hint={hint}>
        {(id) => <Input id={id} value={code} onChange={(e) => setCode(e.target.value)} autoComplete="off" autoCapitalize="characters" spellCheck={false} />}
      </Field>
      <Button type="submit" loading={busy} disabled={code.replace(/[\s-]/g, "").length < 24}>{button}</Button>
    </form>
  );
}

// ------------------------------------------------------------ open: photos, take out, devices, emergency copy
function OpenFolder({ reload }: { reload: () => void }) {
  const toast = useToast();
  const [list, setList] = useState<Photo[]>(() => d.lockedPhotos());
  const [sel, setSel] = useState<Set<string>>(new Set());
  const [view, setView] = useState<number | null>(null);
  const [busy, setBusy] = useState(false);
  const order = useMemo(() => [...list].sort((a, b) => b.when - a.when), [list]);
  const refresh = useCallback(() => setList(d.lockedPhotos()), []);

  const takeOut = async (ids: string[]) => {
    setBusy(true);
    try {
      await d.moveFromLocked(ids);
      toast("ok", ids.length === 1 ? "Zurück in der Galerie." : `${ids.length} zurück in der Galerie.`);
      setSel(new Set()); setView(null); refresh(); reload();
    } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  const toggle = (id: string) => setSel((s) => { const n = new Set(s); if (n.has(id)) n.delete(id); else n.add(id); return n; });

  return (
    <div className="stack">
      <div className="row" style={{ gap: 8 }}>
        <span className="grow small muted"><LockOpen size={14} /> Offen – sperrt nach 5 Minuten ohne Aktivität.</span>
        <Button icon={<Lock size={16} />} onClick={() => session.lockNow()}>Sperren</Button>
      </div>
      {sel.size > 0 && (
        <div className="selbar">
          <Button variant="ghost" size="sm" icon={<X size={18} />} aria-label="Auswahl aufheben" onClick={() => setSel(new Set())} />
          <span className="sel-count grow">{sel.size} ausgewählt</span>
          <Button variant="ghost" size="sm" icon={<Undo2 size={17} />} loading={busy} onClick={() => takeOut([...sel])}>Herausholen</Button>
        </div>
      )}
      {!order.length ? (
        <Empty icon={<Lock size={26} />} title="Noch nichts gesperrt" text="Wähle in der Zeitleiste Fotos aus und tippe „In gesperrten Ordner“." />
      ) : (
        <div className="pgrid">
          {order.map((p, i) => (
            <div key={p.id} className={`ptile ${sel.has(p.id) ? "sel" : ""}`} role="button" tabIndex={0} title={p.name}
              onClick={() => (sel.size ? toggle(p.id) : setView(i))} onKeyDown={(e) => e.key === "Enter" && setView(i)}>
              <LockedThumb p={p} />
              {p.video && <span className="ptile-badge"><Film size={13} /></span>}
              <button className="ptile-check" aria-label={sel.has(p.id) ? "Abwählen" : "Auswählen"} onClick={(e) => { e.stopPropagation(); toggle(p.id); }}>
                <Check size={16} strokeWidth={3} />
              </button>
            </div>
          ))}
        </div>
      )}
      {view !== null && order[view] && (
        <LockedViewer list={order} index={view} onIndex={setView} onClose={() => setView(null)} busy={busy} onTakeOut={(p) => takeOut([p.id])} />
      )}
      <Devices />
      <Recovery />
    </div>
  );
}

function LockedThumb({ p }: { p: Photo }) {
  const [failed, setFailed] = useState(false);
  return failed ? <div className="ptile-ph">{p.video ? <Film size={26} /> : <ImageIcon size={26} />}</div>
    : <img src={d.thumb(p)} alt="" loading="lazy" decoding="async" onError={() => setFailed(true)} />;
}

function LockedViewer({ list, index, onIndex, onClose, busy, onTakeOut }: {
  list: Photo[]; index: number; onIndex: (i: number) => void; onClose: () => void; busy: boolean; onTakeOut: (p: Photo) => void;
}) {
  const p = list[index];
  // locked folder: only look and move (take out) - no editor, no still pictures
  useEffect(() => {
    const k = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
      if (e.key === "ArrowRight" && index < list.length - 1) onIndex(index + 1);
      if (e.key === "ArrowLeft" && index > 0) onIndex(index - 1);
    };
    window.addEventListener("keydown", k);
    return () => window.removeEventListener("keydown", k);
  }, [index, list.length, onClose, onIndex]);
  return (
    <div className="pviewer awake" role="dialog" aria-modal="true" aria-label={p.name}><div className="pviewer-main">
      <div className="pviewer-bar">
        <Button variant="ghost" icon={<ArrowLeft size={22} />} aria-label="Schließen" onClick={onClose} />
        <span className="grow ellipsis small">{dateTime(p.when)}</span>
        <Button variant="ghost" icon={<Undo2 size={20} />} loading={busy} onClick={() => onTakeOut(p)}>Herausholen</Button>
      </div>
      <Stage list={list} index={index} onIndex={onIndex} onClose={onClose} />
      {index > 0 && <button className="pnav left" aria-label="Vorheriges" onClick={() => onIndex(index - 1)}><ChevronLeft size={30} /></button>}
      {index < list.length - 1 && <button className="pnav right" aria-label="Nächstes" onClick={() => onIndex(index + 1)}><ChevronRight size={30} /></button>}
    </div></div>
  );
}

function Devices() {
  const toast = useToast();
  const lk = session.lockedKeys();
  const [list, setList] = useState<Device[] | null>(null);
  const [hasRc, setHasRc] = useState(false);
  const [fps, setFps] = useState<Record<string, string>>({});
  const [drop, setDrop] = useState<Device | null>(null);
  const [give, setGive] = useState<Device | null>(null);
  const [busy, setBusy] = useState(false);
  const load = useCallback(() => {
    lk?.overview().then(async (o) => {
      setList(o.devices); setHasRc(o.hasRecovery);
      const out: Record<string, string> = {};
      // "" = check characters cannot be computed (broken key): then never let it be approved
      for (const x of o.devices) out[x.id] = await deviceFingerprint(x.pub).catch(() => "");
      setFps(out);
    }).catch(() => setList([]));
  }, [lk]);
  useEffect(load, [load]);
  if (!lk || !list) return null;
  const act = async (fn: () => Promise<unknown>, ok: string) => {
    setBusy(true);
    try { await fn(); toast("ok", ok); setDrop(null); setGive(null); } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); load(); }
  };
  const blocked = !!drop && lockedRemoveBlocked(list, drop.id, hasRc);
  return (
    <Card title="Geräte mit Zugang" icon={<ShieldCheck size={18} />}>
      <div className="stack">
        {list.map((x) => (
          <div key={x.id} className="row" style={{ gap: 8 }}>
            <span className="grow ellipsis">{x.name}{x.id === lk.thisDevice && <span className="faint small"> · dieser Browser</span>}
              {fps[x.id] ? <span className="faint small mono"> · {fps[x.id]}</span>
                : fps[x.id] === "" && <span className="danger-text small"> · Prüfzeichen nicht lesbar</span>}</span>
            {!x.wrap && <Badge tone="warn">wartet</Badge>}
            {!x.wrap && <Button size="sm" variant="primary" disabled={busy || !fps[x.id]} title={fps[x.id] === "" ? "Ohne lesbares Prüfzeichen nicht möglich – Gerät entfernen und neu koppeln" : undefined} onClick={() => setGive(x)}>Freigeben</Button>}
            <Button size="sm" variant="ghost" className="danger-text" icon={<Trash2 size={15} />} disabled={busy} onClick={() => setDrop(x)}>Entfernen</Button>
          </div>
        ))}
      </div>
      <Dialog open={!!give} onClose={() => !busy && setGive(null)} title="Gerät freigeben?"
        footer={<><Button onClick={() => setGive(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="primary" loading={busy} disabled={!give || !fps[give.id]} onClick={() => give && fps[give.id] && act(() => lk.approve(give.id, give.pub), `${give.name} freigegeben.`)}>Prüfzeichen stimmt – freigeben</Button></>}>
        <div className="stack">
          <p style={{ margin: 0 }}>„{give?.name}“ bekommt Zugang zum gesperrten Ordner.</p>
          <p style={{ margin: 0 }}>Prüfzeichen: <strong className="mono">{give ? fps[give.id] : ""}</strong></p>
          <Alert tone="warn">Vergleiche es mit dem Prüfzeichen, das das wartende Gerät selbst zeigt. Gib nur frei, wenn beide genau gleich sind.</Alert>
        </div>
      </Dialog>
      <Dialog open={!!drop} onClose={() => !busy && setDrop(null)} title="Gerät entfernen?"
        footer={<><Button onClick={() => setDrop(null)} disabled={busy}>{blocked ? "Schließen" : "Abbrechen"}</Button>
          {!blocked && <Button variant="danger" loading={busy} onClick={() => drop && act(async () => { await lk.remove(drop.id); if (drop.id === lk.thisDevice) session.lockNow(); }, "Gerät entfernt.")}>„{drop?.name}“ entfernen</Button>}</>}>
        {blocked ? (
          <Alert>„{drop?.name}“ ist das einzige freigeschaltete Gerät und es gibt keine Notfallkopie. Ohne es wären die gesperrten
            Fotos für immer verloren. Lege zuerst eine Notfallkopie an oder gib ein weiteres Gerät frei.</Alert>
        ) : (
          <div className="stack">
            <p className="muted" style={{ margin: 0 }}>„{drop?.name}“ kann den gesperrten Ordner danach nicht mehr öffnen.</p>
            {drop?.id === lk.thisDevice && <Alert tone="warn">Das ist dieser Browser – der Ordner wird gleich gesperrt, und hier
              brauchst du danach eine neue Freigabe.</Alert>}
          </div>
        )}
      </Dialog>
    </Card>
  );
}

function Recovery() {
  const toast = useToast();
  const lk = session.lockedKeys();
  const personHasCode = !!session.currentKeys()?.hasRecovery;
  const [copy, setCopy] = useState<Copy | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { lk?.copy().then(setCopy).catch(() => setCopy(null)); }, [lk]);
  if (!lk) return null;
  if (!personHasCode) {
    return <Alert tone="warn">Dein Konto hat keinen Wiederherstellungs-Code. Gehen alle freigeschalteten Geräte verloren, sind die gesperrten Fotos weg.</Alert>;
  }
  const save = async (code: string) => {
    setBusy(true); setError(null);
    try { await lk.saveRecovery(code); setCopy("ok"); toast("ok", "Notfallkopie angelegt."); }
    catch (e) { setError((e as Error).message); } finally { setBusy(false); }
  };
  return (
    <div className="stack">
      {copy === "ok" && <Alert tone="ok">Notfallkopie vorhanden: Mit deinem Wiederherstellungs-Code lässt sich der Ordner auch ohne Gerät öffnen.</Alert>}
      {copy === "none" && <Alert tone="warn">Noch keine Notfallkopie. Ohne sie und ohne freigeschaltetes Gerät sind gesperrte Fotos verloren.</Alert>}
      {copy === "old" && <Alert tone="warn">Die Notfallkopie gehört noch zu deinem alten Wiederherstellungs-Code. Gib hier den neuen ein, dann gilt er auch für diesen Ordner.</Alert>}
      {error && <Alert>{error}</Alert>}
      {(copy === "none" || copy === "old") && <CodeForm label="Notfallkopie mit Wiederherstellungs-Code anlegen" button="Anlegen" busy={busy} onCode={save} />}
    </div>
  );
}
