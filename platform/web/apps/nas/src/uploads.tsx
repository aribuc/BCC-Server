import { createContext, useCallback, useContext, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { CheckCircle2, ChevronDown, ChevronUp, RotateCcw, UploadCloud, X, XCircle } from "lucide-react";
import { upload } from "./backend";
import { uploadPhoto } from "./photos/data";
import { Button, Meter } from "@ui/components";
import { bytes } from "@ui/format";

interface Job {
  id: number; name: string; dir: string; size: number; loaded: number;
  state: "queued" | "running" | "done" | "error"; error?: string; ctrl: AbortController;
  /** gallery upload (Galerie/JJJJ/MM, duplicates skipped); known = was already there */
  gallery?: boolean; known?: boolean;
  /** second try: the first may have arrived although its answer got lost */
  again?: boolean;
}

/** `refresh` makes open folder views reload at once (e.g. after "Neuer Ordner"). */
const Ctx = createContext<{ add: (dir: string, files: File[], gallery?: boolean) => void; refresh: () => void; version: number }>({ add: () => {}, refresh: () => {}, version: 0 });
export const useUploads = () => useContext(Ctx);

const PARALLEL = 2;

let live = 0;
/** Is anything being uploaded right now? A reload would cut it off. */
export const uploading = () => live > 0;

export function UploadProvider({ children, onDone }: { children: ReactNode; onDone: () => void }) {
  const [jobs, setJobs] = useState<Job[]>([]);
  const [open, setOpen] = useState(true);
  const [version, setVersion] = useState(0);
  const files = useRef(new Map<number, File>());
  const running = useRef(0);
  const queue = useRef<Job[]>([]);
  const tried = useRef(new WeakSet<Job>());

  const update = (id: number, patch: Partial<Job>) => setJobs((js) => js.map((j) => (j.id === id ? { ...j, ...patch } : j)));

  const pump = useCallback(() => {
    while (running.current < PARALLEL && queue.current.length) {
      const job = queue.current.shift()!;
      const file = files.current.get(job.id)!;
      running.current++;
      live++;
      update(job.id, { state: "running" });
      (job.gallery ? uploadPhoto(file, (loaded) => update(job.id, { loaded }), job.ctrl.signal)
        : upload(job.dir, file, (loaded) => update(job.id, { loaded }), job.ctrl.signal, job.again))
        .then((r) => { files.current.delete(job.id); update(job.id, { state: "done", loaded: job.size, known: r === "known" }); setVersion((v) => v + 1); })
        .catch((e: Error) => update(job.id, { state: "error", error: e.message }))
        .finally(() => {
          running.current--;
          live--;
          if (!queue.current.length && running.current === 0) onDone();
          pump();
        });
    }
  }, [onDone]);

  const add = useCallback((dir: string, list: File[], gallery = false) => {
    const now = Date.now();
    const newJobs = list.map((f, i): Job => ({ id: now + i + Math.random(), name: f.name, dir, size: f.size, loaded: 0, state: "queued", ctrl: new AbortController(), gallery }));
    newJobs.forEach((j, i) => files.current.set(j.id, list[i]));
    queue.current.push(...newJobs);
    setJobs((js) => [...js.filter((j) => j.state !== "done"), ...newJobs]);
    setOpen(true);
    pump();
  }, [pump]);

  const retry = (j: Job) => {
    if (!files.current.has(j.id) || tried.current.has(j)) return;      // a double click is one try
    tried.current.add(j);
    const next: Job = { ...j, state: "queued", error: undefined, loaded: 0, again: true, ctrl: new AbortController() };
    queue.current.push(next);
    update(j.id, next);
    pump();
  };
  const close = () => { files.current.clear(); setJobs([]); };

  const refresh = useCallback(() => setVersion((v) => v + 1), []);
  // the same object while a file uploads: otherwise every step of the progress would draw the whole folder again
  const ctx = useMemo(() => ({ add, refresh, version }), [add, refresh, version]);

  const active = jobs.filter((j) => j.state === "running" || j.state === "queued");
  const counted = jobs.filter((j) => j.state !== "error");
  const total = counted.reduce((s, j) => s + j.size, 0);
  const loaded = counted.reduce((s, j) => s + (j.state === "done" ? j.size : j.loaded), 0);
  const failed = jobs.filter((j) => j.state === "error").length;

  return (
    <Ctx.Provider value={ctx}>
      {children}
      {jobs.length > 0 && (
        <div className="upload-panel card">
          <div className="spread upload-head">
            <div className="row">
              <UploadCloud size={18} />
              <strong>{active.length ? (active.length > 1 ? `${active.length} Uploads laufen` : "1 Upload läuft") : failed ? `${failed} fehlgeschlagen` : "Uploads fertig"}</strong>
            </div>
            <div className="row" style={{ gap: 2 }}>
              <Button size="sm" variant="ghost" icon={open ? <ChevronDown size={16} /> : <ChevronUp size={16} />} onClick={() => setOpen((o) => !o)} aria-label="Ein-/ausklappen" />
              {!active.length && <Button size="sm" variant="ghost" icon={<X size={16} />} onClick={close} aria-label="Schließen" />}
            </div>
          </div>
          {active.length > 0 && <div style={{ padding: "0 16px 10px" }}><Meter value={total ? (loaded / total) * 100 : 0} /></div>}
          {open && (
            <div className="upload-list">
              {jobs.map((j) => (
                <div className="upload-row" key={j.id}>
                  <div className="grow" style={{ minWidth: 0 }}>
                    <div className="ellipsis small">{j.name}</div>
                    <div className="faint" style={{ fontSize: ".75rem" }}>
                      {j.state === "error" ? <span style={{ color: "var(--bad)" }}>{j.error}</span>
                        : j.state === "done" ? (j.known ? "schon in der Galerie – übersprungen" : bytes(j.size))
                          : j.state === "queued" ? "wartet…" : `${bytes(j.loaded)} von ${bytes(j.size)}`}
                    </div>
                  </div>
                  {j.state === "done" ? <CheckCircle2 size={18} color="var(--ok)" />
                    : j.state === "error" ? <>
                      <XCircle size={18} color="var(--bad)" style={{ flexShrink: 0 }} />
                      <Button size="sm" variant="ghost" icon={<RotateCcw size={15} />} onClick={() => retry(j)}>Nochmal versuchen</Button>
                    </>
                      : <Button size="sm" variant="ghost" icon={<X size={15} />} aria-label="Abbrechen" onClick={() => {
                        queue.current = queue.current.filter((x) => x.id !== j.id);
                        j.ctrl.abort();
                        if (j.state === "queued") update(j.id, { state: "error", error: "Abgebrochen" });
                      }} />}
                </div>
              ))}
            </div>
          )}
        </div>
      )}
    </Ctx.Provider>
  );
}
