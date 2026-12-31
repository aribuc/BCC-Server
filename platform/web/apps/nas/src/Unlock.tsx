/* Screens around the BCC key: unlock a new browser (QR for the BCC app or recovery code) and show a new code once. */
import { useEffect, useMemo, useState } from "react";
import type { FormEvent, ReactNode } from "react";
import { KeyRound, LogOut, ShieldCheck, Smartphone } from "lucide-react";
import qrcode from "qrcode-generator";
import { Alert, Button, Field, Input, Spinner } from "@ui/components";
import type { Keys } from "./e2e/keys";

function Frame({ icon, title, text, children }: { icon: ReactNode; title: string; text: ReactNode; children: ReactNode }) {
  return (
    <div className="login-bg">
      <div className="login-card unlock-card">
        <div className="login-intro">
          <div className="brand-mark">{icon}</div>
          <h1>{title}</h1>
          <p>{text}</p>
        </div>
        <div className="login-form">{children}</div>
      </div>
    </div>
  );
}

/** QR code drawn as SVG rectangles (no HTML strings). */
function Qr({ text }: { text: string }) {
  const cells = useMemo(() => {
    const q = qrcode(0, "M");
    q.addData(text);
    q.make();
    const n = q.getModuleCount();
    const out: [number, number][] = [];
    for (let r = 0; r < n; r++) for (let c = 0; c < n; c++) if (q.isDark(r, c)) out.push([c, r]);
    return { n, out };
  }, [text]);
  const m = 3;
  return (
    <svg className="unlock-qr" viewBox={`0 0 ${cells.n + 2 * m} ${cells.n + 2 * m}`} role="img" aria-label="QR-Code zum Freigeben">
      <rect width="100%" height="100%" fill="#fff" />
      <path fill="#000" d={cells.out.map(([x, y]) => `M${x + m} ${y + m}h1v1h-1z`).join("")} />
    </svg>
  );
}

/** Both ways to get the key into this browser (also used by the browser extension). */
export function UnlockForm({ keys, onReady }: { keys: Keys; onReady: () => void }) {
  const [code, setCode] = useState<string | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [round, setRound] = useState(0);
  const [rc, setRc] = useState("");
  const [busy, setBusy] = useState(false);
  const [rcError, setRcError] = useState<string | null>(null);

  useEffect(() => {
    let alive = true;
    let timer: ReturnType<typeof setTimeout> | undefined;
    setCode(null); setFailed(null);
    keys.startPairing().then((c) => {
      if (!alive) return;
      setCode(c);
      const started = Date.now();
      const tick = async () => {
        if (!alive) return;
        if (Date.now() - started > 9.5 * 60 * 1000) { setFailed("Der Code ist abgelaufen."); return; }
        try {
          if (await keys.pollPairing(c)) { if (alive) onReady(); return; }
        } catch (e) { if (alive) { setFailed((e as Error).message); return; } }
        timer = setTimeout(tick, 2000);
      };
      timer = setTimeout(tick, 2000);
    }).catch((e) => alive && setFailed((e as Error).message));
    return () => { alive = false; clearTimeout(timer); };
  }, [keys, round, onReady]);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true); setRcError(null);
    try { await keys.unlockWithCode(rc); onReady(); }
    catch (err) { setRcError((err as Error).message); }
    finally { setBusy(false); }
  };

  return (
    <>
      <div className="row small" style={{ gap: 8 }}><Smartphone size={16} /><strong>Mit der BCC-App (empfohlen)</strong></div>
      <p className="small muted" style={{ margin: 0 }}>
        In der BCC-App auf dem Handy: <strong>Konto › BCC-Schlüssel › „Gerät koppeln“</strong> und diesen Code scannen.
      </p>
      {failed ? (
        <>
          <Alert>{failed}</Alert>
          <Button onClick={() => setRound((r) => r + 1)}>Neuen Code anzeigen</Button>
        </>
      ) : code ? (
        <div className="unlock-qr-wrap">
          <Qr text={`bccpair:${code}`} />
          <div className="small faint">Code: <strong className="mono">{code}</strong> · wartet auf Freigabe <Spinner /></div>
        </div>
      ) : <div className="row small faint"><Spinner /> Code wird erstellt…</div>}

      <div className="menu-sep" />
      <form className="stack" onSubmit={submit}>
        <div className="row small" style={{ gap: 8 }}><KeyRound size={16} /><strong>Mit dem Wiederherstellungscode</strong></div>
        {!keys.hasRecovery ? <p className="small muted" style={{ margin: 0 }}>Für dein Konto gibt es keinen Wiederherstellungscode.</p> : <>
          {rcError && <Alert>{rcError}</Alert>}
          <Field label="Wiederherstellungscode" hint="24 Zeichen, Bindestriche und Leerzeichen sind egal">
            {(id) => <Input id={id} value={rc} onChange={(e) => setRc(e.target.value)} autoComplete="off" autoCapitalize="characters" spellCheck={false} />}
          </Field>
          <Button type="submit" loading={busy} disabled={rc.replace(/[\s-]/g, "").length < 24}>Freigeben</Button>
        </>}
      </form>
    </>
  );
}

export function UnlockScreen({ keys, onReady, onLogout }: { keys: Keys; onReady: () => void; onLogout: () => void }) {
  return (
    <Frame icon={<ShieldCheck size={24} />} title="Diesen Browser freigeben"
      text="Deine Dateien sind Ende-zu-Ende verschlüsselt. Damit dieser Browser sie lesen kann, braucht er einmal deinen BCC-Schlüssel.">
      <div className="stack">
        <UnlockForm keys={keys} onReady={onReady} />
        <Button variant="ghost" icon={<LogOut size={16} />} onClick={onLogout}>Abmelden</Button>
      </div>
    </Frame>
  );
}

/** First key made in this browser: the recovery code is shown exactly once. */
export function NewCodeScreen({ code, onDone, renewed, note }: { code: string; onDone: () => void; renewed?: boolean; note?: string }) {
  const [ok, setOk] = useState(false);
  const groups = code.match(/.{1,4}/g)?.join("-") ?? code;
  return (
    <Frame icon={<KeyRound size={24} />} title="Dein Wiederherstellungscode"
      text={renewed
        ? "Dein neuer Code. Der alte gilt nicht mehr. Geräte ohne Schlüssel (z. B. ein neu eingerichtetes Handy) entsperrst du mit diesem Code; Geräte, die den alten Schlüssel hatten, musst du neu koppeln oder auch damit entsperren."
        : "Deine Dateien werden ab jetzt Ende-zu-Ende verschlüsselt. Mit diesem Code kommst du an sie heran, falls du alle Geräte verlierst."}>
      <div className="stack">
        <div className="unlock-code mono">{groups}</div>
        {note && <Alert tone="info">{note}</Alert>}
        <Alert tone="warn">Schreibe ihn auf Papier und bewahre ihn sicher auf. Er wird nur dieses eine Mal angezeigt – ohne ihn und ohne ein Gerät kann niemand die Dateien wiederherstellen, auch nicht der Verwalter.</Alert>
        <label className="row small" style={{ gap: 8 }}><input type="checkbox" checked={ok} onChange={(e) => setOk(e.target.checked)} /> Ich habe den Code aufgeschrieben.</label>
        <Button variant="primary" disabled={!ok} onClick={onDone}>Weiter</Button>
      </div>
    </Frame>
  );
}
