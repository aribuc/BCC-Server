import { useState } from "react";
import { Keyboard, Usb } from "lucide-react";
import { get, post } from "@ui/api";
import { Badge, Button, Card, Dialog, usePoll, useToast } from "@ui/components";

interface Dev { id: number; status: string; usb_id: string; serial: string; name: string; keyboard: boolean }

/** USB protection: new devices are blocked until allowed here. */
export default function UsbCard() {
  const toast = useToast();
  const { data, setData } = usePoll(() => get<{ active: boolean; devices: Dev[] }>("/api/admin/usb", { background: true }), 5000);
  const [ask, setAsk] = useState<Dev | null>(null);
  const [busy, setBusy] = useState(false);
  const allow = async () => {
    if (!ask) return;
    setBusy(true);
    try {
      await post(`/api/admin/usb/${ask.id}/allow`);
      toast("ok", `„${ask.name}“ ist jetzt dauerhaft erlaubt.`);
      setAsk(null);
      setData(await get("/api/admin/usb"));
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };
  return (
    <Card title="USB-Geräte" icon={<Usb size={18} />}
      actions={data?.active ? <Badge tone="ok">Schutz aktiv</Badge> : <Badge tone="warn">Schutz aus</Badge>}>
      <p className="muted small" style={{ margin: "0 0 10px" }}>
        Neue USB-Geräte werden gesperrt (Schutz vor manipulierten Sticks, die sich als Tastatur ausgeben). Du bekommst dann eine Nachricht aufs Handy.
        Ein eigenes Gerät hier freigeben – danach funktioniert es immer, egal an welchem Anschluss.
      </p>
      <div className="list">
        {(data?.devices ?? []).filter((d) => !/Host Controller/.test(d.name)).map((d) => (
          <div className="list-row" key={d.id}>
            <span className="faint">{d.keyboard ? <Keyboard size={16} /> : <Usb size={16} />}</span>
            <div className="grow">
              <strong>{d.name}</strong> <span className="faint small mono">{d.usb_id}</span>
            </div>
            {d.status === "allow" ? <Badge tone="ok">erlaubt</Badge> : (
              <span className="row" style={{ gap: 6 }}>
                <Badge tone="bad">gesperrt</Badge>
                <Button size="sm" onClick={() => setAsk(d)}>Erlauben</Button>
              </span>
            )}
          </div>
        ))}
      </div>
      <Dialog open={!!ask} onClose={() => !busy && setAsk(null)} title={`„${ask?.name ?? ""}“ dauerhaft erlauben?`}
        footer={<><Button onClick={() => setAsk(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="primary" loading={busy} onClick={allow}>Erlauben</Button></>}>
        <p className="muted" style={{ margin: 0 }}>
          Nur erlauben, wenn du das Gerät selbst eingesteckt hast und kennst.
          {ask?.keyboard && <> <strong>Achtung:</strong> Es meldet sich als Tastatur – genau so arbeiten manipulierte USB-Sticks.</>}
        </p>
      </Dialog>
    </Card>
  );
}
