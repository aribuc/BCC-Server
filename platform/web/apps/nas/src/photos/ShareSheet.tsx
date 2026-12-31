/**
 * Teilen (Google Photos style, only with family persons): pick persons, name the album (date of the photos) and share –
 * or add the photos to a shared album that already exists. Also the person picker of "Personen hinzufügen".
 */
import { useEffect, useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { Check, Images } from "lucide-react";
import { Alert, Button, Dialog, Input, Spinner, useToast } from "@ui/components";
import type { Album } from "../e2e/store";
import * as d from "./data";
import { shareName, type Photo } from "./gallery";

export const initial = (name: string) => (name.trim()[0] ?? "?").toUpperCase();

/** Round person tiles with the first letter, several can be chosen. */
export function PersonPicker({ people, chosen, toggle }: { people: d.Person[]; chosen: Set<string>; toggle: (name: string) => void }) {
  return (
    <div className="share-people">
      {people.map((p) => (
        <button key={p.name} type="button" className={`share-person ${chosen.has(p.name) ? "on" : ""}`} aria-pressed={chosen.has(p.name)} onClick={() => toggle(p.name)}>
          <span className="share-avatar">{chosen.has(p.name) ? <Check size={22} /> : initial(p.name)}</span>
          <span className="small ellipsis">{p.name}</span>
        </button>
      ))}
    </div>
  );
}

/** Family persons (without me) that are not in `except`; null while loading. */
export function usePersons(except: string[] = []): { people: d.Person[] | null; error: string | null } {
  const [all, setAll] = useState<d.Person[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { d.persons().then(setAll).catch((e) => setError((e as Error).message)); }, []);
  const key = except.join("\n");
  const people = useMemo(() => all && all.filter((p) => !key.split("\n").includes(p.name)), [all, key]);
  return { people, error };
}

export default function ShareSheet({ photos, onDone }: { photos: Photo[]; onDone: (shared: boolean) => void }) {
  const toast = useToast();
  const nav = useNavigate();
  const { people, error } = usePersons();
  const [albums, setAlbums] = useState<Album[] | null>(null);
  const [chosen, setChosen] = useState<Set<string>>(new Set());
  const [target, setTarget] = useState<string | null>(null);
  const suggested = useMemo(() => shareName(photos.map((p) => p.when)), [photos]);
  const [name, setName] = useState(suggested);
  const [busy, setBusy] = useState(false);
  useEffect(() => { d.sharedAlbums().then(setAlbums).catch(() => setAlbums([])); }, []);
  const ids = photos.map((p) => p.id);
  const toggle = (n: string) => { setTarget(null); setChosen((s) => { const x = new Set(s); if (x.has(n)) x.delete(n); else x.add(n); return x; }); };
  const go = async () => {
    setBusy(true);
    try {
      if (target) {
        const n = await d.addToShared(target, ids);
        toast("ok", n ? `${n} ${n === 1 ? "Foto" : "Fotos"} hinzugefügt.` : "War schon alles im Album.");
        onDone(true);
        nav(`/fotos/alben/${encodeURIComponent(target)}`);
      } else {
        const ps = (people ?? []).filter((p) => chosen.has(p.name));
        const id = await d.createShared(name.trim() || suggested, ps, ids);
        toast("ok", `Geteilt mit ${ps.map((p) => p.name).join(", ")}.`);
        onDone(true);
        nav(`/fotos/alben/${encodeURIComponent(id)}`);
      }
    } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  const can = !busy && (!!target || chosen.size > 0);
  return (
    <Dialog open onClose={() => !busy && onDone(false)} title={`${photos.length} ${photos.length === 1 ? "Foto" : "Fotos"} teilen`}
      footer={<>
        <Button onClick={() => onDone(false)} disabled={busy}>Abbrechen</Button>
        <Button variant="primary" loading={busy} disabled={!can} onClick={go}>Teilen</Button>
      </>}>
      {error && <Alert>{error}</Alert>}
      <p className="muted small" style={{ marginTop: 0 }}>Nur mit Familienmitgliedern – Ende-zu-Ende verschlüsselt. Gesperrte Fotos werden nie geteilt.</p>
      {!people ? (!error && <Spinner />) : people.length === 0
        ? <p className="muted">Noch niemand aus der Familie hat die Verschlüsselung eingerichtet.</p>
        : <PersonPicker people={people} chosen={chosen} toggle={toggle} />}
      {chosen.size > 0 && (
        <label className="share-name">
          <span className="small muted">Name des Albums</span>
          <Input value={name} onChange={(e) => setName(e.target.value)} maxLength={120} />
        </label>
      )}
      {!!albums?.length && (
        <>
          <div className="small muted" style={{ margin: "16px 0 6px" }}>Bestehende geteilte Alben</div>
          <div className="share-albums">
            {albums.map((a) => (
              <button key={a.id} type="button" className={`share-album ${target === a.id ? "on" : ""}`} aria-pressed={target === a.id}
                onClick={() => { setChosen(new Set()); setTarget((t) => (t === a.id ? null : a.id)); }}>
                <Images size={18} /><span className="grow ellipsis">{a.name}</span>{target === a.id && <Check size={18} />}
              </button>
            ))}
          </div>
        </>
      )}
    </Dialog>
  );
}
