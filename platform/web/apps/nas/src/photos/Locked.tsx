/**
 * Fotos › Gesperrt: the locked folder. Opens only with Windows Hello / a passkey (WebAuthn PRF) or the recovery code;
 * its key and photos stay in RAM and are forgotten after 5 minutes without activity, on reload or with “Lock”.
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

const NO_PRF = "This browser cannot open the locked folder.";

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

  if (!lk) return <Alert>Please sign in again.</Alert>;
  if (error && !look) return <Alert>{error}</Alert>;
  if (!look || supported === null) return <Loading />;
  const { state, copy, empty, fingerprint } = look;
  // no way in from here: waiting, never asked, or Windows Hello did not work just now
  const outside = supported && (state === "pending" || state === "unregistered" || (state === "ready" && !!error));
  const noPrf = <Alert tone="warn">{NO_PRF} It needs Windows Hello or a passkey for that (for example Edge or Chrome).</Alert>;

  return (
    <div className="stack" style={{ maxWidth: 560 }}>
      {error && <Alert>{error}</Alert>}
      {state === "none" && (!supported ? noPrf : (
        <Card pad>
          <div className="stack">
            <div className="row" style={{ gap: 8 }}><Lock size={18} /><strong>Locked folder</strong></div>
            <p className="muted small" style={{ margin: 0 }}>
              Photos in here are encrypted once more: they can only be read with Windows Hello or a passkey on approved devices.
              They do not appear in the timeline, in the search or with the duplicates.
            </p>
            <Alert tone="warn">Without the recovery code and without an approved device, locked photos are lost.</Alert>
            <Alert tone="info">Please update BCC Gallerie and the BCC app on every phone first. Older versions would upload locked photos again.</Alert>
            <Button variant="primary" icon={<ShieldCheck size={16} />} loading={busy}
              onClick={() => run(() => session.unlockLocked("setup"), "Locked folder set up.")}>Set up</Button>
          </div>
        </Card>
      ))}
      {state === "ready" && (
        <Empty icon={<Lock size={26} />} title="Locked" text="Open it with Windows Hello or a passkey."
          action={<Button variant="primary" icon={<LockOpen size={16} />} loading={busy} onClick={() => run(() => session.unlockLocked("hello"))}>Unlock</Button>} />
      )}
      {state === "pending" && (
        <Card pad>
          <div className="stack">
            <Alert tone="info">This browser is waiting for approval. Open the locked folder on an approved device and tap “Approve” there.</Alert>
            {fingerprint && <p className="small" style={{ margin: 0 }}>Check code of this browser: <strong className="mono">{fingerprint}</strong><br />
              <span className="muted">Only approve it if the other device shows exactly this check code.</span></p>}
            <Button onClick={() => setTick((t) => t + 1)}>Check again</Button>
          </div>
        </Card>
      )}
      {state === "unregistered" && (!supported ? noPrf : (
        <Card pad>
          <div className="stack">
            <p className="muted small" style={{ margin: 0 }}>This browser has no access to the locked folder yet.</p>
            <Button variant="primary" icon={<ShieldCheck size={16} />} loading={busy}
              onClick={() => run(() => lk.register(), "Asked for access.")}>Ask for access</Button>
          </div>
        </Card>
      ))}
      {(state === "pending" || state === "unregistered") && supported && copy !== "none" && !!session.currentKeys()?.hasRecovery && (
        <CodeForm label="Open with the recovery code" button="Open" busy={busy}
          hint={copy === "old" ? "Use the code here that was valid before your new one. It is not saved." : undefined}
          onCode={(code) => run(() => session.unlockLocked({ code }))} />
      )}
      {outside && empty && (
        <Card pad>
          <div className="stack">
            <div className="row" style={{ gap: 8 }}><ShieldCheck size={18} /><strong>Set up again</strong></div>
            <p className="muted small" style={{ margin: 0 }}>
              There is nothing in the locked folder right now. If you cannot open it on any device any more, simply set it up again here.
              After that your other devices have to be approved once more.
            </p>
            <Button icon={<ShieldCheck size={16} />} loading={busy}
              onClick={() => run(() => session.unlockLocked("anew"), "The locked folder is set up again.")}>Set up again</Button>
          </div>
        </Card>
      )}
    </div>
  );
}

function CodeForm({ label, button, busy, onCode, hint = "24 characters, hyphens and spaces do not matter. It is not saved." }: {
  label: string; button: string; busy: boolean; onCode: (code: string) => void; hint?: string;
}) {
  const [code, setCode] = useState("");
  const submit = (e: FormEvent) => { e.preventDefault(); onCode(code); };
  return (
    <form className="card card-pad stack" onSubmit={submit}>
      <div className="row small" style={{ gap: 8 }}><KeyRound size={16} /><strong>{label}</strong></div>
      <Field label="Recovery code" hint={hint}>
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
      toast("ok", ids.length === 1 ? "Back in the gallery." : `${ids.length} back in the gallery.`);
      setSel(new Set()); setView(null); refresh(); reload();
    } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  const toggle = (id: string) => setSel((s) => { const n = new Set(s); if (n.has(id)) n.delete(id); else n.add(id); return n; });

  return (
    <div className="stack">
      <div className="row" style={{ gap: 8 }}>
        <span className="grow small muted"><LockOpen size={14} /> Open. Locks itself after 5 minutes without activity.</span>
        <Button icon={<Lock size={16} />} onClick={() => session.lockNow()}>Lock</Button>
      </div>
      {sel.size > 0 && (
        <div className="selbar">
          <Button variant="ghost" size="sm" icon={<X size={18} />} aria-label="Clear the selection" onClick={() => setSel(new Set())} />
          <span className="sel-count grow">{sel.size} selected</span>
          <Button variant="ghost" size="sm" icon={<Undo2 size={17} />} loading={busy} onClick={() => takeOut([...sel])}>Take out</Button>
        </div>
      )}
      {!order.length ? (
        <Empty icon={<Lock size={26} />} title="Nothing locked yet" text="Select photos in the timeline and tap “Move to the locked folder”." />
      ) : (
        <div className="pgrid">
          {order.map((p, i) => (
            <div key={p.id} className={`ptile ${sel.has(p.id) ? "sel" : ""}`} role="button" tabIndex={0} title={p.name}
              onClick={() => (sel.size ? toggle(p.id) : setView(i))} onKeyDown={(e) => e.key === "Enter" && setView(i)}>
              <LockedThumb p={p} />
              {p.video && <span className="ptile-badge"><Film size={13} /></span>}
              <button className="ptile-check" aria-label={sel.has(p.id) ? "Deselect" : "Select"} onClick={(e) => { e.stopPropagation(); toggle(p.id); }}>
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
        <Button variant="ghost" icon={<ArrowLeft size={22} />} aria-label="Close" onClick={onClose} />
        <span className="grow ellipsis small">{dateTime(p.when)}</span>
        <Button variant="ghost" icon={<Undo2 size={20} />} loading={busy} onClick={() => onTakeOut(p)}>Take out</Button>
      </div>
      <Stage list={list} index={index} onIndex={onIndex} onClose={onClose} />
      {index > 0 && <button className="pnav left" aria-label="Previous" onClick={() => onIndex(index - 1)}><ChevronLeft size={30} /></button>}
      {index < list.length - 1 && <button className="pnav right" aria-label="Next" onClick={() => onIndex(index + 1)}><ChevronRight size={30} /></button>}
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
    <Card title="Devices with access" icon={<ShieldCheck size={18} />}>
      <div className="stack">
        {list.map((x) => (
          <div key={x.id} className="row" style={{ gap: 8 }}>
            <span className="grow ellipsis">{x.name}{x.id === lk.thisDevice && <span className="faint small"> · this browser</span>}
              {fps[x.id] ? <span className="faint small mono"> · {fps[x.id]}</span>
                : fps[x.id] === "" && <span className="danger-text small"> · check code cannot be read</span>}</span>
            {!x.wrap && <Badge tone="warn">is waiting</Badge>}
            {!x.wrap && <Button size="sm" variant="primary" disabled={busy || !fps[x.id]} title={fps[x.id] === "" ? "Not possible without a readable check code. Remove the device and pair it again" : undefined} onClick={() => setGive(x)}>Approve</Button>}
            <Button size="sm" variant="ghost" className="danger-text" icon={<Trash2 size={15} />} disabled={busy} onClick={() => setDrop(x)}>Remove</Button>
          </div>
        ))}
      </div>
      <Dialog open={!!give} onClose={() => !busy && setGive(null)} title="Approve the device?"
        footer={<><Button onClick={() => setGive(null)} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!give || !fps[give.id]} onClick={() => give && fps[give.id] && act(() => lk.approve(give.id, give.pub), `${give.name} is approved.`)}>The check code matches, approve</Button></>}>
        <div className="stack">
          <p style={{ margin: 0 }}>“{give?.name}” gets access to the locked folder.</p>
          <p style={{ margin: 0 }}>Check code: <strong className="mono">{give ? fps[give.id] : ""}</strong></p>
          <Alert tone="warn">Compare it with the check code the waiting device itself shows. Only approve it if both are exactly the same.</Alert>
        </div>
      </Dialog>
      <Dialog open={!!drop} onClose={() => !busy && setDrop(null)} title="Remove the device?"
        footer={<><Button onClick={() => setDrop(null)} disabled={busy}>{blocked ? "Close" : "Cancel"}</Button>
          {!blocked && <Button variant="danger" loading={busy} onClick={() => drop && act(async () => { await lk.remove(drop.id); if (drop.id === lk.thisDevice) session.lockNow(); }, "Device removed.")}>Remove “{drop?.name}”</Button>}</>}>
        {blocked ? (
          <Alert>“{drop?.name}” is the only approved device and there is no emergency copy. Without it the locked
                              photos would be lost forever. Make an emergency copy first or approve another device.</Alert>
        ) : (
          <div className="stack">
            <p className="muted" style={{ margin: 0 }}>“{drop?.name}” cannot open the locked folder any more after this.</p>
            {drop?.id === lk.thisDevice && <Alert tone="warn">This is the browser you are using. The folder locks at once, and here
                                                              you need a new approval after that.</Alert>}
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
    return <Alert tone="warn">Your account has no recovery code. If all approved devices are lost, the locked photos are gone.</Alert>;
  }
  const save = async (code: string) => {
    setBusy(true); setError(null);
    try { await lk.saveRecovery(code); setCopy("ok"); toast("ok", "Emergency copy made."); }
    catch (e) { setError((e as Error).message); } finally { setBusy(false); }
  };
  return (
    <div className="stack">
      {copy === "ok" && <Alert tone="ok">There is an emergency copy: with your recovery code the folder can be opened even without a device.</Alert>}
      {copy === "none" && <Alert tone="warn">No emergency copy yet. Without it and without an approved device, locked photos are lost.</Alert>}
      {copy === "old" && <Alert tone="warn">The emergency copy still belongs to your old recovery code. Enter the new one here, then it is valid for this folder too.</Alert>}
      {error && <Alert>{error}</Alert>}
      {(copy === "none" || copy === "old") && <CodeForm label="Make an emergency copy with the recovery code" button="Make it" busy={busy} onCode={save} />}
    </div>
  );
}
