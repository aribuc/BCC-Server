import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { HardDrive, KeyRound, Laptop, Plus, QrCode, Trash2, UserPlus, Users as UsersIcon } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Empty, Field, FullSpinner, Input, Meter, useToast } from "@ui/components";
import { avatarColor, PageHead } from "@ui/shell";
import { bytes, date, relTime } from "@ui/format";
import type { UserRow } from "../types";
import { IP } from "../address";
import Invite from "./Invite";

interface Split { disk_total: number; share: number; parts: number; rows: { name: string; used: number; quota: number }[]; over: string[] }

/** Equal parts of the NAS disk: every person + the family folder (incl. family devices). */
function StorageSplit({ tick }: { tick: number }) {
  const [q, setQ] = useState<Split | null>(null);
  useEffect(() => { get<Split>("/api/admin/storage").then(setQ).catch(() => setQ(null)); }, [tick]);
  if (!q) return null;
  const family = q.rows.find((r) => r.name === "Familie")?.quota ?? 0;
  return (
    <Card title="How the storage is shared" icon={<HardDrive size={18} />}
      actions={<span className="small faint"><strong>{bytes(q.share)}</strong> per person, {bytes(family)} family folder</span>}>
      <div className="split-grid">
        {q.rows.map((r) => {
          const pct = r.quota ? (r.used / r.quota) * 100 : 0;
          return (
            <div key={r.name} className="stack" style={{ gap: 5 }}>
              <div className="spread small">
                <strong className="ellipsis">{r.name === "Familie" ? "Family folder" : r.name}</strong>
                {pct >= 100 ? <Badge tone="bad">full</Badge> : pct >= 90 ? <Badge tone="warn">almost full</Badge> : <span className="faint">{Math.round(pct)} %</span>}
              </div>
              <Meter value={pct} warnAt={90} badAt={100} />
              <div className="small faint">{bytes(r.used)} of {bytes(r.quota)}</div>
            </div>
          );
        })}
      </div>
      <p className="small faint" style={{ margin: "14px 0 0" }}>
        The family folder has {bytes(family)}, the rest is split evenly between the people. When somebody is added or removed, the shares
        adapt by themselves. Family devices (e.g. the family laptop) count towards the family folder. When a share is full, uploads through
        the website and the app stop; writing through the network drive is only reported.
      </p>
    </Card>
  );
}

function PinFields({ pin, setPin, pin2, setPin2 }: { pin: string; setPin: (v: string) => void; pin2: string; setPin2: (v: string) => void }) {
  return (
    <>
      <Field label="PIN or password" hint="At least 4 characters. Used for the NAS, the app and the network drive (family folder).">
        {(id) => <Input id={id} type="password" inputMode="text" autoComplete="new-password" value={pin} onChange={(e) => setPin(e.target.value)} required />}
      </Field>
      <Field label="Repeat" error={pin2 && pin !== pin2 ? "Does not match." : null}>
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
      if (pin !== pin2) return setError("The PINs do not match.");
      const added = name.trim().toLowerCase(), person = mode.account === "person";
      run(() => post("/api/admin/users", { name: added, pin, kind: mode.account }).then(() => { if (person) setInvited(added); }), `${added} was added.`);
    } else if (mode.kind === "pin") {
      if (pin !== pin2) return setError("The PINs do not match.");
      run(() => post(`/api/admin/users/${mode.user.name}/pin`, { pin }), `PIN of ${mode.user.name} changed.`);
    } else {
      run(() => post(`/api/admin/users/${mode.user.name}/delete`, { confirm }), `${mode.user.name} was deleted.`);
    }
  };

  if (!users) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  return (
    <>
      <PageHead title="Users" sub="Accounts for the NAS, the app and the network drive of the family folder."
        actions={<>
          <Button icon={<Laptop size={16} />} onClick={() => open({ kind: "add", account: "device" })}>Family device</Button>
          <Button variant="primary" icon={<UserPlus size={16} />} onClick={() => open({ kind: "add", account: "person" })}>New user</Button>
        </>} />

      <StorageSplit tick={users.length} />
      <div className="section-gap" />

      <Card>
        {users.length === 0 ? (
          <Empty icon={<UsersIcon size={26} />} title="No users yet" text="Add the first member of the family."
            action={<Button variant="primary" icon={<Plus size={16} />} onClick={() => open({ kind: "add", account: "person" })}>Add user</Button>} />
        ) : users.map((u) => (
          <div className="user-row" key={u.name}>
            <div className="avatar" style={{ background: u.kind === "device" ? "var(--text-3)" : avatarColor(u.name) }}>{u.kind === "device" ? <Laptop size={18} /> : u.name[0]}</div>
            <div className="grow">
              <strong>{u.name}</strong>{" "}
              {u.network_drive
                ? <Badge tone="ok">Network drive ready</Badge>
                : <span title="Set up at the next sign-in on the NAS or in the app, or when the PIN is changed."><Badge tone="warn">Network drive after the next sign-in</Badge></span>}
              {u.kind === "device" ? (
                <div className="small faint">Family device · network drive <span className="mono">{u.share}</span> → <span className="mono">{u.folder}</span> ({bytes(u.size)})</div>
              ) : (
                <div className="small faint">Network drive folder {bytes(u.size)} · added {u.created_at ? date(u.created_at) : "earlier"} · last sign-in {relTime(u.last_login)}</div>
              )}
            </div>
            <div className="row">
              {u.kind !== "device" && <Button size="sm" icon={<QrCode size={15} />} onClick={() => setInvited(u.name)}>Invite</Button>}
              <Button size="sm" icon={<KeyRound size={15} />} onClick={() => open({ kind: "pin", user: u })}>Change PIN</Button>
              <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => open({ kind: "delete", user: u })} aria-label={`Delete ${u.name}`} />
            </div>
          </div>
        ))}
      </Card>

      <Invite name={invited} onClose={() => setInvited(null)} />
      <Dialog open={!!mode} onClose={close}
        title={mode?.kind === "add" ? (mode.account === "device" ? "New family device" : "New user") : mode?.kind === "pin" ? `Change the PIN of ${mode.user.name}` : mode ? `Delete ${mode.user.name}` : ""}
        footer={<>
          <Button onClick={close} disabled={busy}>Cancel</Button>
          <Button type="submit" form="user-form" variant={mode?.kind === "delete" ? "danger" : "primary"} loading={busy}
            disabled={mode?.kind === "delete" && mode.user.name !== confirm.trim().toLowerCase()}>
            {mode?.kind === "add" ? "Add" : mode?.kind === "pin" ? "Save" : "Delete for good"}
          </Button>
        </>}>
        <form id="user-form" className="stack" onSubmit={submit}>
          {error && <Alert>{error}</Alert>}
          {mode?.kind === "add" && (
            <>
              {mode.account === "device" && (
                <Alert tone="info">
                  A family device (e.g. the family laptop) has <strong>no NAS folder of its own</strong> and cannot sign in to the NAS.
                  It gets a folder in the family folder and a network drive that shows <strong>only this folder</strong>, e.g. <span className="mono">family-laptop</span> → network drive <span className="mono">{`\\\\${IP}\\family-laptop`}</span>.
                </Alert>
              )}
              <Field label="Name" hint={mode.account === "device" ? "Lower-case letters, e.g. family-laptop. This is the user name for the network drive." : "Lower-case letters, e.g. anna. Used to sign in."}>
                {(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} autoCapitalize="none" autoCorrect="off" spellCheck={false} required autoFocus />}
              </Field>
              <PinFields pin={pin} setPin={setPin} pin2={pin2} setPin2={setPin2} />
            </>
          )}
          {mode?.kind === "pin" && (
            <>
              <PinFields pin={pin} setPin={setPin} pin2={pin2} setPin2={setPin2} />
              <div className="small faint">{mode.user.kind === "device"
                ? "The network drive then uses the new PIN: connect once more on the device."
                : `${mode.user.name} is signed out on all devices and signs in again with the new PIN.`}</div>
            </>
          )}
          {mode?.kind === "delete" && (
            <>
              {mode.user.kind === "device" ? (
                <Alert tone="info">
                  Only removes the access of the device. The folder <span className="mono">{mode.user.folder}</span> and its files stay in the family folder.
                </Alert>
              ) : (
                <Alert tone="warn">
                  Deletes the account and <strong>all its own files ({bytes(mode.user.size)})</strong> for good. This cannot be undone.
                  The family folder stays.
                </Alert>
              )}
              <Field label={`Type “${mode.user.name}” to confirm`}>
                {(id) => <Input id={id} value={confirm} onChange={(e) => setConfirm(e.target.value)} autoCapitalize="none" autoComplete="off" autoFocus />}
              </Field>
            </>
          )}
        </form>
      </Dialog>
    </>
  );
}
