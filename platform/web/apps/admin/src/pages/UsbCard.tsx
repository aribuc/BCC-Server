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
      toast("ok", `“${ask.name}” is allowed from now on.`);
      setAsk(null);
      setData(await get("/api/admin/usb"));
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };
  return (
    <Card title="USB devices" icon={<Usb size={18} />}
      actions={data?.active ? <Badge tone="ok">Protection on</Badge> : <Badge tone="warn">Protection off</Badge>}>
      <p className="muted small" style={{ margin: "0 0 10px" }}>
        New USB devices are blocked (protection against manipulated sticks that pretend to be a keyboard). You get a message on your phone then.
        Allow your own device here. After that it always works, in any port.
      </p>
      <div className="list">
        {(data?.devices ?? []).filter((d) => !/Host Controller/.test(d.name)).map((d) => (
          <div className="list-row" key={d.id}>
            <span className="faint">{d.keyboard ? <Keyboard size={16} /> : <Usb size={16} />}</span>
            <div className="grow">
              <strong>{d.name}</strong> <span className="faint small mono">{d.usb_id}</span>
            </div>
            {d.status === "allow" ? <Badge tone="ok">allowed</Badge> : (
              <span className="row" style={{ gap: 6 }}>
                <Badge tone="bad">blocked</Badge>
                <Button size="sm" onClick={() => setAsk(d)}>Allow</Button>
              </span>
            )}
          </div>
        ))}
      </div>
      <Dialog open={!!ask} onClose={() => !busy && setAsk(null)} title={`Always allow “${ask?.name ?? ""}”?`}
        footer={<><Button onClick={() => setAsk(null)} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} onClick={allow}>Allow</Button></>}>
        <p className="muted" style={{ margin: 0 }}>
          Only allow it if you plugged it in yourself and know it.
          {ask?.keyboard && <> <strong>Careful:</strong> It says it is a keyboard. That is how manipulated USB sticks work.</>}
        </p>
      </Dialog>
    </Card>
  );
}
