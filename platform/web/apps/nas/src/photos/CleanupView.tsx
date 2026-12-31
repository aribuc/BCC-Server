/** Aufräumen: Screenshots, unscharfe Fotos und Serienbilder vorschlagen (nur Vorschläge, nichts wird automatisch gelöscht). */
import { useEffect, useMemo, useState } from "react";
import type { ComponentType, ReactNode } from "react";
import { Sparkles } from "lucide-react";
import { Alert, Button, Empty, Loading, useToast } from "@ui/components";
import * as d from "./data";
import { isScreenshot, suggestions } from "./cleanup";
import type { Photo } from "./gallery";

type GridType = ComponentType<{ items: Photo[]; reload: () => void; empty: ReactNode; flat?: boolean; onKeep?: (ps: Photo[]) => Promise<void> }>;

/** Sharpness per node id, kept in memory for the whole session. */
const scores = new Map<string, number>();
let worker: Worker | null = null;
let broken = false;                                   // the worker failed: no more scoring this session
let nextReq = 0;
const waiting = new Map<number, (n: number | null) => void>();
const MEASURE_TIMEOUT = 15000;

function failAll() {
  broken = true;
  worker?.terminate();
  worker = null;
  for (const r of [...waiting.values()]) r(null);
  waiting.clear();
}

function getWorker(): Worker | null {
  if (broken) return null;
  if (worker) return worker;
  try {
    const w = new Worker(new URL("./cleanup.worker.ts", import.meta.url), { type: "module" });
    w.onmessage = (e: MessageEvent<{ req: number; score: number | null }>) => { waiting.get(e.data.req)?.(e.data.score); waiting.delete(e.data.req); };
    w.onerror = failAll;
    w.onmessageerror = failAll;
    worker = w;
  } catch { broken = true; }
  return worker;
}

/** Always resolves: a score, or null on any failure or timeout (then the photo is never suggested). */
async function measure(p: Photo): Promise<number | null> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<null>((resolve) => { timer = setTimeout(() => resolve(null), MEASURE_TIMEOUT); });   // covers fetch + decode + worker
  try { return await Promise.race([measureInner(p), timeout]); } finally { clearTimeout(timer); }
}

async function measureInner(p: Photo): Promise<number | null> {
  try {
    const w = getWorker();
    if (!w) return null;
    const r = await fetch(d.thumb(p));
    if (!r.ok) return null;
    const bitmap = await createImageBitmap(await r.blob());
    if (broken || !worker) { bitmap.close(); return null; }
    return await new Promise<number | null>((resolve) => {
      const req = ++nextReq;
      const timer = setTimeout(() => { waiting.delete(req); resolve(null); }, MEASURE_TIMEOUT);
      waiting.set(req, (n) => { clearTimeout(timer); resolve(n); });
      try { w.postMessage({ req, bitmap }, [bitmap]); } catch { clearTimeout(timer); waiting.delete(req); resolve(null); }
    });
  } catch { return null; }
}

/** Scores the given photos 4 at a time; returns how many are still open. */
function useSharpness(list: Photo[]): number {
  const [, setTick] = useState(0);
  const todo = useMemo(() => list.filter((p) => !p.video && !isScreenshot(p) && !scores.has(p.id)), [list]);
  useEffect(() => {
    let alive = true;
    const queue = [...todo];
    let n = 0;
    const run = async () => {
      for (let p = queue.shift(); p && alive; p = queue.shift()) {
        const s = await measure(p);
        scores.set(p.id, s ?? Infinity);          // failure -> never suggested
        if (++n % 10 === 0 && alive) setTick((t) => t + 1);
      }
    };
    Promise.all([run(), run(), run(), run()]).then(() => alive && setTick((t) => t + 1));
    return () => { alive = false; };
  }, [todo]);
  return todo.filter((p) => !scores.has(p.id)).length;
}

export default function Cleanup({ photos, reload, Grid }: { photos: Photo[]; reload: () => void; Grid: GridType }) {
  const toast = useToast();
  const base = useMemo(() => d.timeline(photos), [photos]);          // no locked, no archived
  const [kept, setKept] = useState<Set<string> | null>(null);
  const [keptError, setKeptError] = useState<string | null>(null);
  const [tries, setTries] = useState(0);
  useEffect(() => {
    let alive = true;
    d.keptIds().then((k) => { if (alive) { setKept(k); setKeptError(null); } }, (e) => alive && setKeptError((e as Error).message || "Unbekannter Fehler"));
    return () => { alive = false; };
  }, [tries]);
  const open = useSharpness(base);
  const s = useMemo(() => (kept ? suggestions(base, scores, kept) : null), [base, kept, open]);   // eslint-disable-line react-hooks/exhaustive-deps
  if (!kept || !s) {
    return keptError ? (
      <Alert>Die gemerkten Fotos konnten nicht geladen werden ({keptError}). Aufräumen ist gesperrt, bis das klappt.{" "}
        <Button size="sm" onClick={() => setTries((n) => n + 1)}>Erneut versuchen</Button></Alert>
    ) : <Loading />;
  }
  const keep = keptError ? undefined : async (ps: Photo[]) => {
    const next = await d.addKept(ps.map((p) => p.id));
    setKept(next);
    toast("ok", "Gemerkt.");
  };
  const none = <></>;
  const total = s.screens.length + s.blurry.length + s.bursts.length;
  return (
    <>
      <p className="muted small" style={{ marginTop: 0 }}>
        Vorschläge zum Aufräumen. Wähle Fotos aus und lege sie in den Papierkorb (30 Tage wiederherstellbar), archiviere sie oder tippe auf „Behalten“, dann schlagen wir sie nicht mehr vor.
        {open > 0 && ` Unschärfe wird noch geprüft (${open} offen)…`}
      </p>
      {keptError && <Alert>Die gemerkten Fotos konnten nicht geladen werden ({keptError}). „Behalten“ ist gesperrt, bis das klappt.{" "}
        <Button size="sm" onClick={() => setTries((n) => n + 1)}>Erneut versuchen</Button></Alert>}
      {total === 0 && open === 0 && <Empty icon={<Sparkles size={26} />} title="Nichts zum Aufräumen" text="Keine Screenshots, unscharfen Fotos oder Serienbilder gefunden." />}
      {s.screens.length > 0 && <Section title="Screenshots" count={s.screens.length}><Grid items={s.screens} reload={reload} flat empty={none} onKeep={keep} /></Section>}
      {s.blurry.length > 0 && <Section title="Unscharfe Fotos" count={s.blurry.length}><Grid items={s.blurry} reload={reload} flat empty={none} onKeep={keep} /></Section>}
      {s.bursts.length > 0 && (
        <Section title="Serienbilder" count={s.bursts.length} unit="Serien">
          {s.bursts.slice(0, 40).map((g) => (
            <div key={g[0].id} style={{ marginBottom: 12 }}>
              <div className="small faint">{g.length} Fotos in Folge</div>
              <Grid items={g} reload={reload} flat empty={none} onKeep={keep} />
            </div>
          ))}
        </Section>
      )}
    </>
  );
}

function Section({ title, count, unit, children }: { title: string; count: number; unit?: string; children: ReactNode }) {
  return <section className="pmonth"><h3>{title}<span className="faint small"> · {count}{unit ? ` ${unit}` : ""}</span></h3>{children}</section>;
}
