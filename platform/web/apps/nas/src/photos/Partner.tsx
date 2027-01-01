/** Partnerfreigabe: share all my photos (from a date on) with one family member, new ones go in by themselves. */
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { Alert, Button, Dialog, Field, Input, Loading, useToast } from "@ui/components";
import * as d from "./data";
import { PersonPicker, usePersons } from "./ShareSheet";
import { toLocal } from "./InfoEdit";

export function PartnerDialog({ open, onClose, reload }: { open: boolean; onClose: () => void; reload: () => void }) {
  const nav = useNavigate();
  const toast = useToast();
  const { people, error } = usePersons();
  const [who, setWho] = useState<string | null>(null);
  const [all, setAll] = useState(true);
  const [from, setFrom] = useState(() => toLocal(Date.now() / 1000).slice(0, 10));
  const [busy, setBusy] = useState(false);
  const go = async () => {
    const p = people?.find((x) => x.name === who);
    if (!p) return;
    const since = all ? 0 : Math.floor(new Date(`${from}T00:00`).getTime() / 1000);
    if (!Number.isFinite(since)) { toast("bad", "Please choose a valid date."); return; }
    setBusy(true);
    try {
      const id = await d.createPartner(p, since);
      toast("ok", `Partner sharing with ${p.name} has started. Your photos are added bit by bit.`);
      onClose();
      nav(`/fotos/alben/${id}`);
      void d.photos().then((l) => d.syncPartner(l)).then(reload).catch(() => {});   // loading again also sends the next ones, until all are there
    } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  return (
    <Dialog open={open} onClose={() => !busy && onClose()} title="Partner sharing"
      footer={<><Button onClick={onClose} disabled={busy}>Cancel</Button>
        <Button variant="primary" loading={busy} disabled={!who} onClick={go}>Start</Button></>}>
      <div className="stack" style={{ gap: 12 }}>
        <p className="muted small" style={{ margin: 0 }}>
          One person in the family sees your photos and videos, all new ones too, by itself. Encrypted like everything else.
          Locked and archived photos stay with you. To stop: delete the album.
        </p>
        {error && <Alert>{error}</Alert>}
        {!people ? <Loading /> : !people.length ? <Alert tone="info">Nobody in the family has a BCC key yet.</Alert>
          : <PersonPicker people={people} chosen={new Set(who ? [who] : [])} toggle={(n) => setWho((w) => (w === n ? null : n))} />}
        <label className="row small" style={{ gap: 8 }}><input type="radio" checked={all} onChange={() => setAll(true)} /> All photos</label>
        <label className="row small" style={{ gap: 8 }}><input type="radio" checked={!all} onChange={() => setAll(false)} /> Photos from a date on</label>
        {!all && <Field label="Ab">{(id) => <Input id={id} type="date" value={from} onChange={(e) => setFrom(e.target.value)} />}</Field>}
      </div>
    </Dialog>
  );
}
