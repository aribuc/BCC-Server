import { useState } from "react";
import { CheckCircle2, History, LockOpen, ShieldAlert } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dot, FullSpinner, usePoll, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import UsbCard from "./UsbCard";
import { dateTime } from "@ui/format";
import type { SecurityInfo } from "../types";

const JAILS: Record<string, string> = { sshd: "SSH" };
const KIND: Record<string, { label: string; tone: "ok" | "bad" | "accent" }> = {
  login_ok: { label: "Sign-in", tone: "ok" },
  login_failed: { label: "Failed attempt", tone: "bad" },
  admin_action: { label: "Change", tone: "accent" },
};

export default function Security() {
  const toast = useToast();
  const { data, error, setData } = usePoll(() => get<SecurityInfo>("/api/admin/security", { background: true }), 15000);
  const [busy, setBusy] = useState(false);

  if (!data) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  const bans = Object.entries(data.bans).flatMap(([jail, ips]) => ips.map((ip) => ({ jail, ip })));
  const blocked = [...data.login_locks.map((l) => ({ where: "Sign-in (websites)", ip: l.ip, extra: `${Math.ceil(l.seconds_left / 60)} min left` })),
    ...bans.map((b) => ({ where: JAILS[b.jail] ?? b.jail, ip: b.ip, extra: "" }))];

  const unban = async () => {
    setBusy(true);
    try {
      await post("/api/admin/security/unban");
      toast("ok", "All blocks were lifted.");
      setData(await get<SecurityInfo>("/api/admin/security"));
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHead title="Security" sub="Blocked devices and recent sign-ins."
        actions={<Button variant="primary" icon={<LockOpen size={16} />} loading={busy} onClick={unban} disabled={!blocked.length}>Lift all blocks</Button>} />

      <Card title="Blocked devices" icon={<ShieldAlert size={18} />}>
        <p className="small muted" style={{ marginTop: 0 }}>
          After 10 wrong entries within 10 minutes a device cannot sign in for 15 minutes.
        </p>
        {blocked.length === 0 ? (
          <div className="row small muted"><CheckCircle2 size={16} color="var(--ok)" /> No device is blocked at the moment.</div>
        ) : (
          <div className="list">
            {blocked.map((b) => (
              <div className="list-row" key={b.where + b.ip}>
                <Dot tone="bad" />
                <span className="mono grow">{b.ip}</span>
                <Badge>{b.where}</Badge>
                {b.extra && <span className="small faint">{b.extra}</span>}
              </div>
            ))}
          </div>
        )}
      </Card>

      <div className="section-gap" />
      <Card title="Recent events" icon={<History size={18} />}>
        <div className="log">
          {data.events.length === 0 ? <div className="small faint">Nothing has happened yet.</div> : data.events.map((e, i) => (
            <div className="log-row" key={i}>
              <span className="faint">{dateTime(e.ts)}</span>
              <span><Badge tone={KIND[e.kind]?.tone ?? "neutral"}>{KIND[e.kind]?.label ?? e.kind}</Badge></span>
              <span>
                <strong>{e.user ?? "?"}</strong>
                {e.kind === "admin_action" ? ` · ${e.detail}` : ` · ${e.detail === "admin" ? "Administration" : "NAS"}`}
                {e.ip && <span className="faint mono"> · {e.ip}</span>}
              </span>
            </div>
          ))}
        </div>
      </Card>
      <div className="section-gap" />
      <UsbCard />
    </>
  );
}
