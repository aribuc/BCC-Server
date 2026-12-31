/* Drive-style frame parts: "Neu" button (+ phone FAB), search field in the top bar. */
import { useEffect, useRef, useState } from "react";
import type { FormEvent } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { FileUp, FolderPlus, FolderUp, Plus, Search as SearchIcon, X } from "lucide-react";
import * as be from "./backend";
import { Alert, Button, Dialog, Field, Input, useToast } from "@ui/components";
import { useUploads } from "./uploads";
import { folderRoute, join } from "./lib";

/** Folder shown right now ("" when not in the file view). */
function useCurrentFolder(): { path: string; inFiles: boolean } {
  const { pathname } = useLocation();
  const inFiles = /^\/files(\/|$)/.test(pathname);
  const path = inFiles ? decodeURIComponent(pathname.replace(/^\/files\/?/, "")).replace(/\/$/, "") : "";
  return { path, inFiles };
}

export function NewMenu({ fab = false }: { fab?: boolean }) {
  const [open, setOpen] = useState(false);
  const [mkdir, setMkdir] = useState(false);
  const [name, setName] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const ref = useRef<HTMLDivElement>(null);
  const files = useRef<HTMLInputElement>(null);
  const folder = useRef<HTMLInputElement>(null);
  const { path, inFiles } = useCurrentFolder();
  const nav = useNavigate();
  const uploads = useUploads();
  const toast = useToast();

  useEffect(() => {
    if (!open) return;
    const close = (e: MouseEvent) => { if (!ref.current?.contains(e.target as Node)) setOpen(false); };
    document.addEventListener("mousedown", close);
    return () => document.removeEventListener("mousedown", close);
  }, [open]);

  const show = () => { if (!inFiles) nav(folderRoute("")); };

  const uploadFiles = (list: FileList | null) => {
    if (list && list.length) { uploads.add(path, Array.from(list)); show(); }
  };

  /** Folder upload: create the folder tree first (existing folders are fine), then queue the files. */
  const uploadFolder = async (list: FileList | null) => {
    if (!list || !list.length) return;
    const all = Array.from(list);
    const dirs = new Set<string>();
    all.forEach((f) => {
      const parts = (f.webkitRelativePath || f.name).split("/").slice(0, -1);
      parts.forEach((_, i) => dirs.add(parts.slice(0, i + 1).join("/")));
    });
    for (const d of [...dirs].sort((a, b) => a.split("/").length - b.split("/").length)) {
      const parent = d.split("/").slice(0, -1).join("/");
      try { await be.mkdir(join(path, parent), d.split("/").pop()!); } catch { /* exists already */ }
    }
    const byDir = new Map<string, File[]>();
    all.forEach((f) => {
      const dir = (f.webkitRelativePath || f.name).split("/").slice(0, -1).join("/");
      byDir.set(dir, [...(byDir.get(dir) ?? []), f]);
    });
    byDir.forEach((fs, dir) => uploads.add(join(path, dir), fs));
    uploads.refresh();
    show();
  };

  const createFolder = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await be.mkdir(path, name.trim());
      toast("ok", `Ordner „${name.trim()}“ angelegt.`);
      setMkdir(false);
      uploads.refresh();
      show();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const pick = (fn: () => void) => { setOpen(false); fn(); };

  return (
    <div className={`new-wrap ${fab ? "is-fab" : ""}`} ref={ref}>
      {fab ? (
        <button className="fab" onClick={() => setOpen((o) => !o)} aria-label="Neu" aria-expanded={open}><Plus size={26} /></button>
      ) : (
        <button className="new-btn" onClick={() => setOpen((o) => !o)} aria-expanded={open}><Plus size={22} /> Neu</button>
      )}
      {open && (
        <div className="menu card new-menu">
          <button onClick={() => pick(() => { setName(""); setError(null); setMkdir(true); })}><FolderPlus size={17} /> Neuer Ordner</button>
          <div className="menu-sep" />
          <button onClick={() => pick(() => files.current?.click())}><FileUp size={17} /> Dateien hochladen</button>
          <button onClick={() => pick(() => folder.current?.click())}><FolderUp size={17} /> Ordner hochladen</button>
        </div>
      )}
      <input ref={files} type="file" multiple hidden onChange={(e) => { uploadFiles(e.target.files); e.target.value = ""; }} />
      <input ref={folder} type="file" hidden {...{ webkitdirectory: "", directory: "" }}
        onChange={(e) => { uploadFolder(e.target.files); e.target.value = ""; }} />

      <Dialog open={mkdir} onClose={() => !busy && setMkdir(false)} title="Neuer Ordner"
        footer={<>
          <Button onClick={() => setMkdir(false)} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form={`mkdir-${fab ? "fab" : "side"}`} variant="primary" loading={busy}>Erstellen</Button>
        </>}>
        <form id={`mkdir-${fab ? "fab" : "side"}`} className="stack" onSubmit={createFolder}>
          {error && <Alert>{error}</Alert>}
          <Field label="Name" hint={`in „${path || "Meine Dateien"}“`}>
            {(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} placeholder="Unbenannter Ordner" required autoFocus />}
          </Field>
        </form>
      </Dialog>
    </div>
  );
}

/** Search field in the top bar; typing opens the result page. */
export function HeaderSearch() {
  const { pathname, search } = useLocation();
  const nav = useNavigate();
  const onSearch = pathname === "/suche";
  const [text, setText] = useState(() => (onSearch ? new URLSearchParams(search).get("q") ?? "" : ""));
  const touched = useRef(false);

  useEffect(() => { if (!onSearch) { setText(""); touched.current = false; } }, [onSearch]);
  useEffect(() => {
    if (!touched.current) return;
    const t = setTimeout(() => {
      const q = text.trim();
      if (q) nav(`/suche?q=${encodeURIComponent(q)}`, { replace: onSearch });
      else if (onSearch) nav("/suche", { replace: true });
    }, 300);
    return () => clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [text]);

  return (
    <form className="hsearch" role="search" onSubmit={(e) => { e.preventDefault(); if (text.trim()) nav(`/suche?q=${encodeURIComponent(text.trim())}`); }}>
      <SearchIcon size={18} />
      <input value={text} placeholder="In NAS suchen" aria-label="In NAS suchen" enterKeyHint="search"
        onChange={(e) => { touched.current = true; setText(e.target.value); }} />
      {text && <button type="button" aria-label="Suche leeren" onClick={() => { touched.current = true; setText(""); }}><X size={17} /></button>}
    </form>
  );
}
