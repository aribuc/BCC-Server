import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { HardDrive, KeyRound, Laptop, Plus, QrCode, Trash2, UserPlus, Users as UsersIcon } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Empty, Field, FullSpinner, Input, Meter, useToast } from "@ui/components";
import { avatarColor, PageHead } from "@ui/shell";
import { bytes, date, relTime } from "@ui/format";
import type { UserRow } from "../types";
import Invite from "./Invite";

interface Split { disk_total: number; share: number; parts: number; rows: { name: string; used: number; quota: number }[]; over: string[] }

/** Equal parts of the NAS disk: every person + the family folder (incl. family devices). */
function StorageSplit({ tick }: { tick: number }) {
  const [q, setQ] = useState<Split | null>(null);
  useEffect(() => { get<Split>("/api/admin/storage").then(setQ).catch(() => setQ(null)); }, [tick]);
  if (!q) return null;
  const family = q.rows.find((r) => r.name === "Familie")?.quota ?? 0;
  return (
    <Card title="Speicher-Aufteilung" icon={<HardDrive size={18} />}
      actions={<span className="small faint"><strong>{bytes(q.share)}</strong> je Person, {bytes(family)} Familienordner</span>}>
      <div className="split-grid">
        {q.rows.map((r) => {
          const pct = r.quota ? (r.used / r.quota) * 100 : 0;
          return (
            <div key={r.name} className="stack" style={{ gap: 5 }}>
              <div className="spread small">
                <strong className="ellipsis">{r.name === "Familie" ? "Familienordner" : r.name}</strong>
                {pct >= 100 ? <Badge tone="bad">voll</Badge> : pct >= 90 ? <Badge tone="warn">fast voll</Badge> : <span className="faint">{Math.round(pct)} %</span>}
              </div>
              <Meter value={pct} warnAt={90} badAt={100} />
              <div className="small faint">{bytes(r.used)} von {bytes(r.quota)}</div>
            </div>
          );
        })}
      </div>
      <p className="small faint" style={{ margin: "14px 0 0" }}>
        Der Familienordner hat {bytes(family)}, der Rest wird gleichmäßig auf die Personen verteilt. Kommt eine Person dazu oder wird gelöscht, passen sich die Anteile
        automatisch an. Familien-Geräte (z. B. der Familien-Laptop) zählen zum Familienordner. Ist ein Anteil voll, sind Uploads über
        Website und App gesperrt; Schreiben übers Netzlaufwerk wird nur gemeldet.
      </p>
    </Card>
  );
}

function PinFields({ pin, setPin, pin2, setPin2 }: { pin: string; setPin: (v: string) => void; pin2: string; setPin2: (v: string) => void }) {
  return (
    <>
      <Field label="PIN oder Passwort" hint="Mindestens 4 Zeichen. Gilt für das NAS, die App und das Netzlaufwerk (Familienordner).">
        {(id) => <Input id={id} type="password" inputMode="text" autoComplete="new-password" value={pin} onChange={(e) => setPin(e.target.value)} required />}
      </Field>
      <Field label="Wiederholen" error={pin2 && pin !== pin2 ? "Stimmt nicht überein." : null}>
        {(id) => <Input id={id} type="password" autoComplete="new-password" value={pin2} onChange={(e) => setPin2(e.target.value)} required />}
      </Field>
    </>
  );
}

export default function Users() {
  const toast = useToast();
  const [users, setUsers] = useState<UserRow[] | null>(null);
  const [mode, setMode] = useState<{ kind: "add"; account: "person" | "device" } | { kind: "pin" | "delete"; user: UserRow } | null>(null);
  const [name, setName] = useState("");
  const [pin, setPin] = useState("");
  const [pin2, setPin2] = useState("");
  const [confirm, setConfirm] = useState("");
  const [invited, setInvited] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = () => get<UserRow[]>("/api/admin/users").then(setUsers).catch((e) => setError(e.message));
  useEffect(() => { load(); }, []);

  const open = (m: typeof mode) => { setMode(m); setName(""); setPin(""); setPin2(""); setConfirm(""); setError(null); };
  const close = () => !busy && setMode(null);

  const run = async (fn: () => Promise<unknown>, okText: string) => {
    setBusy(true);
    setError(null);
    try {
      await fn();
      toast("ok", okText);
      setMode(null);
      load();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!mode) return;
    if (mode.kind === "add") {
      if (pin !== pin2) return setError("Die PINs stimmen nicht überein.");
      const added = name.trim().toLowerCase(), person = mode.account === "person";
      run(() => post("/api/admin/users", { name: added, pin, kind: mode.account }).then(() => { if (person) setInvited(added); }), `${added} wurde angelegt.`);
    } else if (mode.kind === "pin") {
      if (pin !== pin2) return setError("Die PINs stimmen nicht überein.");
      run(() => post(`/api/admin/users/${mode.user.name}/pin`, { pin }), `PIN von ${mode.user.name} geändert.`);
    } else {
      run(() => post(`/api/admin/users/${mode.user.name}/delete`, { confirm }), `${mode.user.name} wurde gelöscht.`);
    }
  };

  if (!users) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  return (
    <>
      <PageHead title="Benutzer" sub="Konten für NAS, App und das Netzlaufwerk des Familienordners."
        actions={<>
          <Button icon={<Laptop size={16} />} onClick={() => open({ kind: "add", account: "device" })}>Familien-Gerät</Button>
          <Button variant="primary" icon={<UserPlus size={16} />} onClick={() => open({ kind: "add", account: "person" })}>Neuer Benutzer</Button>
        </>} />

      <StorageSplit tick={users.length} />
      <div className="section-gap" />

      <Card>
        {users.length === 0 ? (
          <Empty icon={<UsersIcon size={26} />} title="Noch keine Benutzer" text="Lege das erste Familienmitglied an."
            action={<Button variant="primary" icon={<Plus size={16} />} onClick={() => open({ kind: "add", account: "person" })}>Benutzer anlegen</Button>} />
        ) : users.map((u) => (
          <div className="user-row" key={u.name}>
            <div className="avatar" style={{ background: u.kind === "device" ? "var(--text-3)" : avatarColor(u.name) }}>{u.kind === "device" ? <Laptop size={18} /> : u.name[0]}</div>
            <div className="grow">
              <strong>{u.name}</strong>{" "}
              {u.network_drive
                ? <Badge tone="ok">Netzlaufwerk bereit</Badge>
                : <span title="Wird bei der nächsten Anmeldung im NAS bzw. in der App oder beim Ändern der PIN eingerichtet."><Badge tone="warn">Netzlaufwerk nach nächster Anmeldung</Badge></span>}
              {u.kind === "device" ? (
                <div className="small faint">Familien-Gerät · Netzlaufwerk <span className="mono">{u.share}</span> → <span className="mono">{u.folder}</span> ({bytes(u.size)})</div>
              ) : (
                <div className="small faint">Netzlaufwerk-Ordner {bytes(u.size)} · angelegt {u.created_at ? date(u.created_at) : "früher"} · zuletzt angemeldet {relTime(u.last_login)}</div>
              )}
            </div>
            <div className="row">
              {u.kind !== "device" && <Button size="sm" icon={<QrCode size={15} />} onClick={() => setInvited(u.name)}>Einladen</Button>}
              <Button size="sm" icon={<KeyRound size={15} />} onClick={() => open({ kind: "pin", user: u })}>PIN ändern</Button>
              <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => open({ kind: "delete", user: u })} aria-label={`${u.name} löschen`} />
            </div>
          </div>
        ))}
      </Card>

      <Invite name={invited} onClose={() => setInvited(null)} />
      <Dialog open={!!mode} onClose={close}
        title={mode?.kind === "add" ? (mode.account === "device" ? "Neues Familien-Gerät" : "Neuer Benutzer") : mode?.kind === "pin" ? `PIN von ${mode.user.name} ändern` : mode ? `${mode.user.name} löschen` : ""}
        footer={<>
          <Button onClick={close} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form="user-form" variant={mode?.kind === "delete" ? "danger" : "primary"} loading={busy}
            disabled={mode?.kind === "delete" && mode.user.name !== confirm.trim().toLowerCase()}>
            {mode?.kind === "add" ? "Anlegen" : mode?.kind === "pin" ? "Speichern" : "Endgültig löschen"}
          </Button>
        </>}>
        <form id="user-form" className="stack" onSubmit={submit}>
          {error && <Alert>{error}</Alert>}
          {mode?.kind === "add" && (
            <>
              {mode.account === "device" && (
                <Alert tone="info">
                  Ein Familien-Gerät (z. B. der Familien-Laptop) hat <strong>keinen eigenen NAS-Ordner</strong> und kann sich nicht im NAS anmelden.
                  Es bekommt im Familienordner einen eigenen Ordner und ein eigenes Netzlaufwerk, das <strong>nur diesen Ordner</strong> zeigt – z. B. <span className="mono">familien-laptop</span> → Netzlaufwerk <span className="mono">\\192.168.178.89\familien-laptop</span> = <span className="mono">Familie/Familien-Laptop</span>.
                </Alert>
              )}
              <Field label="Name" hint={mode.account === "device" ? "Kleinbuchstaben, z. B. familien-laptop – das ist der Benutzername am Netzlaufwerk." : "Kleinbuchstaben, z. B. anna – damit meldet man sich an."}>
                {(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} autoCapitalize="none" autoCorrect="off" spellCheck={false} required autoFocus />}
              </Field>
              <PinFields pin={pin} setPin={setPin} pin2={pin2} setPin2={setPin2} />
            </>
          )}
          {mode?.kind === "pin" && (
            <>
              <PinFields pin={pin} setPin={setPin} pin2={pin2} setPin2={setPin2} />
              <div className="small faint">{mode.user.kind === "device"
                ? "Am Netzlaufwerk gilt danach die neue PIN – auf dem Gerät einmal neu verbinden."
                : `${mode.user.name} wird auf allen Geräten abgemeldet und meldet sich mit der neuen PIN wieder an.`}</div>
            </>
          )}
          {mode?.kind === "delete" && (
            <>
              {mode.user.kind === "device" ? (
                <Alert tone="info">
                  Entfernt nur den Zugang des Geräts. Der Ordner <span className="mono">{mode.user.folder}</span> mit seinen Dateien bleibt im Familienordner erhalten.
                </Alert>
              ) : (
                <Alert tone="warn">
                  Löscht das Konto und <strong>alle eigenen Dateien ({bytes(mode.user.size)})</strong> endgültig. Das kann nicht rückgängig gemacht werden.
                  Der Familienordner bleibt erhalten.
                </Alert>
              )}
              <Field label={`Zum Bestätigen „${mode.user.name}“ eintippen`}>
                {(id) => <Input id={id} value={confirm} onChange={(e) => setConfirm(e.target.value)} autoCapitalize="none" autoComplete="off" autoFocus />}
              </Field>
            </>
          )}
        </form>
      </Dialog>
    </>
  );
}
