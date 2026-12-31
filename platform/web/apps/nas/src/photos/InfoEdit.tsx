/** Infos bearbeiten: date, place name and description of a photo (encrypted in its meta like everything else). */
import { useEffect, useState } from "react";
import { Button, Dialog, Field, Input, useToast } from "@ui/components";
import type { Photo } from "./gallery";
import * as d from "./data";

const pad = (n: number) => String(n).padStart(2, "0");
/** seconds -> value of <input type="datetime-local"> in local time */
export function toLocal(sec: number): string {
  const t = new Date(sec * 1000);
  return `${t.getFullYear()}-${pad(t.getMonth() + 1)}-${pad(t.getDate())}T${pad(t.getHours())}:${pad(t.getMinutes())}`;
}

export function InfoEdit({ photo, open, onClose, onSaved }: { photo: Photo; open: boolean; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [when, setWhen] = useState("");
  const [place, setPlace] = useState("");
  const [desc, setDesc] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (!open) return;
    setWhen(toLocal(photo.when)); setPlace(photo.place ?? ""); setDesc(photo.desc ?? "");
  }, [open, photo]);
  const save = async () => {
    const t = Date.parse(when);
    if (!Number.isFinite(t)) { toast("bad", "Bitte ein gültiges Datum eingeben."); return; }
    setBusy(true);
    try {
      const sec = Math.floor(t / 1000);
      await d.setInfo(photo, { ...(toLocal(photo.when) !== when ? { taken: sec } : {}), place, desc });
      toast("ok", "Infos gespeichert.");
      onSaved(); onClose();
    } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  return (
    <Dialog open={open} onClose={() => !busy && onClose()} title="Infos bearbeiten"
      footer={<><Button onClick={onClose} disabled={busy}>Abbrechen</Button><Button variant="primary" loading={busy} onClick={save}>Speichern</Button></>}>
      <div className="stack" style={{ gap: 12 }}>
        <Field label="Aufgenommen am">{(id) => <Input id={id} type="datetime-local" value={when} onChange={(e) => setWhen(e.target.value)} />}</Field>
        <Field label="Ort">{(id) => <Input id={id} value={place} maxLength={200} placeholder="z. B. Kiel, Strand" onChange={(e) => setPlace(e.target.value)} />}</Field>
        <Field label="Beschreibung">{(id) => <textarea id={id} className="input" rows={4} maxLength={2000} value={desc} onChange={(e) => setDesc(e.target.value)} />}</Field>
      </div>
    </Dialog>
  );
}
