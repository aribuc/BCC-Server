import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { DragEvent, FormEvent, MouseEvent as ReactMouseEvent } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { ArrowDown, ArrowUp, Check, Download, FolderInput, FolderOpen, LayoutGrid, List, Trash2, Upload, X } from "lucide-react";
import * as be from "./backend";
import { Alert, Button, Dialog, Empty, Field, Input, Loading, useToast } from "@ui/components";
import { bytes, relTime } from "@ui/format";
import { Avatar } from "@ui/shell";
import { Breadcrumbs, ContextMenu, FileIcon, MoveDialog, Preview, RowMenu, Thumb } from "./parts";
import type { Action } from "./parts";
import { useUploads } from "./uploads";
import { folderRoute, join, kindOf, previewable } from "./lib";
import type { Item, Kind, Listing } from "./lib";
import { save, saveOne } from "./save";

/* ---------------------------------------------------------------- remembered view settings */
type View = "list" | "grid";
type SortKey = "name" | "mtime" | "size";
interface Sort { key: SortKey; desc: boolean }

function useStored<T>(key: string, initial: T): [T, (v: T) => void] {
  const [v, setV] = useState<T>(() => {
    try { const raw = localStorage.getItem(key); return raw ? (JSON.parse(raw) as T) : initial; } catch { return initial; }
  });
  return [v, (nv) => { setV(nv); try { localStorage.setItem(key, JSON.stringify(nv)); } catch { /* ignore */ } }];
}

const FILTERS: { id: string; label: string; kinds: Kind[] }[] = [
  { id: "folder", label: "Ordner", kinds: ["folder"] },
  { id: "image", label: "Bilder", kinds: ["image"] },
  { id: "video", label: "Videos", kinds: ["video"] },
  { id: "doc", label: "Dokumente", kinds: ["pdf", "office", "table", "text"] },
  { id: "audio", label: "Audio", kinds: ["audio"] },
  { id: "archive", label: "Archive", kinds: ["archive"] },
];

const SORT_LABEL: Record<SortKey, string> = { name: "Name", mtime: "Zuletzt geändert", size: "Größe" };

const coarse = () => typeof matchMedia !== "undefined" && matchMedia("(pointer: coarse)").matches;

export default function Files({ onChange, me }: { onChange: () => void; me: string }) {
  const loc = useLocation();
  const nav = useNavigate();
  const toast = useToast();
  const uploads = useUploads();
  const path = decodeURIComponent(loc.pathname.replace(/^\/files\/?/, "")).replace(/\/$/, "");
  const [listing, setListing] = useState<Listing | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [view, setView] = useStored<View>("bcc-nas-view2", "list");
  const [sort, setSort] = useStored<Sort>("bcc-nas-sort", { key: "name", desc: false });
  const [filter, setFilter] = useState<string | null>(null);
  const [dragging, setDragging] = useState(false);
  // in the history, so that the back button closes the picture and not the folder
  const opened = (loc.state as { preview?: string } | null)?.preview;
  const left = useRef("");                       // a double click on "close" must not go back twice
  const closePreview = () => { if (left.current !== loc.key) { left.current = loc.key; nav(-1); } };
  const preview = opened ? listing?.items.find((i) => i.name === opened) ?? null : null;
  const [ctx, setCtx] = useState<{ item: Item; at: { x: number; y: number } } | null>(null);
  const [dialog, setDialog] = useState<null | { kind: "rename"; item: Item } | { kind: "delete"; names: string[] } | { kind: "move"; names: string[] }>(null);
  const [value, setValue] = useState("");
  const [busy, setBusy] = useState(false);
  const [dialogError, setDialogError] = useState<string | null>(null);
  const fileInput = useRef<HTMLInputElement>(null);
  const dragDepth = useRef(0);
  const press = useRef<{ timer?: ReturnType<typeof setTimeout>; fired: boolean }>({ fired: false });

  const here = useRef(path);
  here.current = path;
  const load = useCallback(() => {
    // a slow answer must not show the files of the folder before
    be.list(path)
      .then((l) => { if (here.current === path) { setListing(l); setError(null); } })
      .catch((e) => { if (here.current === path) setError(e.message); });
  }, [path]);

  // Another folder, also with the back button: an open question was about the files of the folder before.
  useEffect(() => { setListing(null); setSelected(new Set()); setFilter(null); setDialog(null); load(); }, [load]);
  useEffect(() => { if (uploads.version) load(); }, [uploads.version, load]);

  // Live: changes from other devices (network drive, app, other browser) appear without reloading.
  // Re-reads the folder every 3 s while the tab is visible, and immediately when it becomes visible again.
  useEffect(() => {
    let alive = true;
    const refresh = () => {
      if (document.visibilityState !== "visible") return;
      be.list(path)
        .then((l) => {
          if (!alive) return;
          setError(null);
          setListing((old) => {
            if (old && JSON.stringify(old) === JSON.stringify(l)) return old;   // unchanged: no re-render
            const names = new Set(l.items.map((i) => i.name));
            setSelected((sel) => new Set([...sel].filter((n) => names.has(n))));
            if (old) onChange();                                                // storage display
            return l;
          });
        })
        .catch(() => { /* offline for a moment – try again next tick */ });
    };
    const timer = setInterval(refresh, 3000);
    document.addEventListener("visibilitychange", refresh);
    return () => { alive = false; clearInterval(timer); document.removeEventListener("visibilitychange", refresh); };
  }, [path, onChange]);

  const go = (p: string) => nav(folderRoute(p));
  const open = (item: Item) => {
    if (item.type === "dir") return go(join(path, item.name));
    if (previewable(kindOf(item))) return nav(loc.pathname, { state: { preview: item.name } });
    saveOne(be.fileUrl(join(path, item.name)), item.name);
  };

  const toggle = (name: string) => setSelected((s) => {
    const n = new Set(s);
    if (n.has(name)) n.delete(name); else n.add(name);
    return n;
  });

  const startDialog = (d: typeof dialog, initial = "") => { setDialog(d); setValue(initial); setDialogError(null); };

  const run = async (fn: () => Promise<unknown>, ok: string) => {
    setBusy(true);
    setDialogError(null);
    try {
      await fn();
      toast("ok", ok);
      setDialog(null);
      setSelected(new Set());
      load();
      onChange();
    } catch (e) {
      setDialogError((e as Error).message);
      if (!dialog || dialog.kind === "move") toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const submitDialog = (e: FormEvent) => {
    e.preventDefault();
    if (!dialog) return;
    if (dialog.kind === "rename") run(() => be.rename(join(path, dialog.item.name), value.trim()), "Umbenannt.");
    if (dialog.kind === "delete") run(() => be.remove(dialog.names.map((n) => join(path, n))),
      `${dialog.names.length} Element${dialog.names.length > 1 ? "e" : ""} in den Papierkorb verschoben.`);
  };

  const onAction = (item: Item, a: Action) => {
    if (a === "open") open(item);
    if (a === "download") saveOne(be.fileUrl(join(path, item.name)), item.name);
    if (a === "rename") startDialog({ kind: "rename", item }, item.name);
    if (a === "move") startDialog({ kind: "move", names: [item.name] });
    if (a === "delete") startDialog({ kind: "delete", names: [item.name] });
  };

  const addFiles = (list: FileList | null) => {
    if (list && list.length) uploads.add(path, Array.from(list));
  };

  const dragProps = {
    onDragEnter: (e: DragEvent) => { if (e.dataTransfer.types.includes("Files")) { dragDepth.current++; setDragging(true); } },
    onDragLeave: () => { dragDepth.current = Math.max(0, dragDepth.current - 1); if (!dragDepth.current) setDragging(false); },
    onDragOver: (e: DragEvent) => { if (e.dataTransfer.types.includes("Files")) e.preventDefault(); },
    onDrop: (e: DragEvent) => { e.preventDefault(); dragDepth.current = 0; setDragging(false); addFiles(e.dataTransfer.files); },
  };

  // "Familie" is reached through the sidebar only, not shown inside "Meine Dateien"
  const all = (listing?.items ?? []).filter((i) => !(path === "" && i.type === "dir" && i.name === "Familie"));
  const items = useMemo(() => {
    const kinds = FILTERS.find((f) => f.id === filter)?.kinds;
    const xs = kinds ? all.filter((i) => kinds.includes(kindOf(i))) : [...all];
    const cmp = (a: Item, b: Item) => {
      if (a.type !== b.type) return a.type === "dir" ? -1 : 1;                   // folders first, like Drive
      const r = sort.key === "name" ? a.name.localeCompare(b.name, "de", { numeric: true, sensitivity: "base" })
        : sort.key === "mtime" ? a.mtime - b.mtime : (a.size ?? 0) - (b.size ?? 0);
      return sort.desc ? -r : r;
    };
    return xs.sort(cmp);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [listing, filter, sort.key, sort.desc, path]);
  const isProtected = (name: string) => path === "" && name === "Familie";
  const selNames = Array.from(selected);
  const selFiles = all.filter((i) => selected.has(i.name) && i.type === "file");
  const canModifySel = selNames.length > 0 && !selNames.some(isProtected);
  const allSelected = items.length > 0 && items.every((i) => selected.has(i.name));
  const closeCtx = useCallback(() => setCtx(null), []);

  const sortBy = (key: SortKey) => setSort(sort.key === key ? { key, desc: !sort.desc } : { key, desc: key !== "name" });
  const arrow = (key: SortKey) => (sort.key === key ? (sort.desc ? <ArrowDown size={14} /> : <ArrowUp size={14} />) : null);

  /* click / long-press / right-click handling for one entry */
  const itemProps = (it: Item) => ({
    onClick: () => {
      if (press.current.fired) { press.current.fired = false; return; }
      if (selected.size > 0 && coarse()) toggle(it.name); else open(it);
    },
    onContextMenu: (e: ReactMouseEvent) => {
      e.preventDefault();
      if (!coarse()) setCtx({ item: it, at: { x: e.clientX, y: e.clientY } });
    },
    onTouchStart: () => {
      press.current.fired = false;
      clearTimeout(press.current.timer);
      press.current.timer = setTimeout(() => {
        press.current.fired = true;
        if (!isProtected(it.name)) { toggle(it.name); navigator.vibrate?.(15); }
      }, 450);
    },
    onTouchEnd: () => clearTimeout(press.current.timer),
    onTouchMove: () => clearTimeout(press.current.timer),
  });

  const inFamily = path === "Familie" || path.startsWith("Familie/");
  const byLabel = (it: Item) => (it.by ? (it.by === me ? "ich" : it.by) : "—");
  const sizeOf = (it: Item) => (it.type === "dir" ? "—" : bytes(it.size));
  const folders = items.filter((i) => i.type === "dir");
  const fileItems = items.filter((i) => i.type === "file");

  return (
    <div className={`files ${selected.size ? "selecting" : ""} ${inFamily ? "with-owner" : ""}`} {...dragProps}>
      <div className="files-head">
        <Breadcrumbs path={path} onGo={go} />
        <div className="seg" role="group" aria-label="Ansicht">
          <button className={view === "list" ? "on" : ""} onClick={() => setView("list")} aria-label="Liste" title="Liste">
            {view === "list" && <Check size={14} />}<List size={17} /></button>
          <button className={view === "grid" ? "on" : ""} onClick={() => setView("grid")} aria-label="Kacheln" title="Kacheln">
            {view === "grid" && <Check size={14} />}<LayoutGrid size={17} /></button>
        </div>
      </div>

      {selected.size > 0 ? (
        <div className="selbar">
          <Button size="sm" variant="ghost" icon={<X size={18} />} onClick={() => setSelected(new Set())} aria-label="Auswahl aufheben" />
          <strong className="sel-count">{selected.size} ausgewählt</strong>
          <span className="grow" />
          {selFiles.length > 0 && (
            <Button size="sm" variant="ghost" icon={<Download size={17} />} title="Herunterladen" onClick={() => save(selFiles.map((f) => ({ url: be.fileUrl(join(path, f.name)), name: f.name })), 400)}><span className="hide-xs">Herunterladen</span></Button>
          )}
          <Button size="sm" variant="ghost" icon={<FolderInput size={17} />} title="Verschieben" disabled={!canModifySel}
            onClick={() => startDialog({ kind: "move", names: selNames })}><span className="hide-xs">Verschieben</span></Button>
          <Button size="sm" variant="ghost" className="danger-text" icon={<Trash2 size={17} />} title="In den Papierkorb" disabled={!canModifySel}
            onClick={() => startDialog({ kind: "delete", names: selNames })}><span className="hide-xs">Löschen</span></Button>
        </div>
      ) : (
        <div className="toolbar">
          <div className="chips" role="group" aria-label="Filter nach Typ">
            {FILTERS.map((f) => (
              <button key={f.id} className={`chip ${filter === f.id ? "on" : ""}`} onClick={() => setFilter(filter === f.id ? null : f.id)}>
                {filter === f.id && <Check size={14} />}{f.label}
              </button>
            ))}
          </div>
          <div className="sort-ctl">
            <select value={sort.key} onChange={(e) => setSort({ key: e.target.value as SortKey, desc: e.target.value !== "name" })} aria-label="Sortieren nach">
              {(Object.keys(SORT_LABEL) as SortKey[]).map((k) => <option key={k} value={k}>{SORT_LABEL[k]}</option>)}
            </select>
            <button onClick={() => setSort({ ...sort, desc: !sort.desc })} aria-label={sort.desc ? "Absteigend" : "Aufsteigend"} title={sort.desc ? "Absteigend" : "Aufsteigend"}>
              {sort.desc ? <ArrowDown size={16} /> : <ArrowUp size={16} />}
            </button>
          </div>
        </div>
      )}

      {error ? <Alert>{error}</Alert> : !listing ? (
        <Loading />
      ) : items.length === 0 ? (
        filter ? (
          <Empty icon={<FolderOpen size={26} />} title="Keine passenden Dateien" text="In diesem Ordner gibt es nichts von diesem Typ."
            action={<Button onClick={() => setFilter(null)}>Filter entfernen</Button>} />
        ) : (
          <Empty icon={<FolderOpen size={26} />} title="Dieser Ordner ist leer"
            text={<>Ziehe Dateien hierher oder nutze <strong>Neu</strong> → Dateien hochladen.</>}
            action={<Button variant="primary" icon={<Upload size={16} />} onClick={() => fileInput.current?.click()}>Dateien hochladen</Button>} />
        )
      ) : view === "list" ? (
        <div className="file-list">
          <div className="frow fhead">
            <span className="fcheck">
              <input type="checkbox" checked={allSelected} aria-label="Alle auswählen"
                ref={(el) => { if (el) el.indeterminate = !allSelected && selected.size > 0; }}
                onChange={() => setSelected(allSelected ? new Set() : new Set(items.filter((i) => !isProtected(i.name)).map((i) => i.name)))} />
            </span>
            <button className="sorth" onClick={() => sortBy("name")}>Name {arrow("name")}</button>
            {inFamily && <span className="hide-sm">Hochgeladen von</span>}
            <button className="sorth hide-sm" onClick={() => sortBy("mtime")}>Zuletzt geändert {arrow("mtime")}</button>
            <button className="sorth hide-sm right" onClick={() => sortBy("size")}>Dateigröße {arrow("size")}</button>
            <span />
          </div>
          {items.map((it) => (
            <div key={it.name} className={`frow ${selected.has(it.name) ? "sel" : ""}`} {...itemProps(it)}>
              <span className="fcheck" onClick={(e) => e.stopPropagation()}>
                {!isProtected(it.name) && <input type="checkbox" checked={selected.has(it.name)} onChange={() => toggle(it.name)} aria-label={`${it.name} auswählen`} />}
              </span>
              <span className="fname">
                {selected.has(it.name) && <span className="ficon k-selected"><Check size={20} /></span>}
                <FileIcon item={it} path={join(path, it.name)} />
                <span className="grow">
                  <span className="ellipsis" style={{ display: "block" }}>{it.name}</span>
                  <span className="fsub faint">{relTime(it.mtime)}{it.type === "file" && ` · ${bytes(it.size)}`}{inFamily && it.by && ` · von ${byLabel(it)}`}</span>
                </span>
              </span>
              {inFamily && <span className="hide-sm small owner">{it.by && <Avatar name={it.by} />}{byLabel(it)}</span>}
              <span className="hide-sm faint small">{relTime(it.mtime)}</span>
              <span className="hide-sm faint small right">{sizeOf(it)}</span>
              <span>{!isProtected(it.name) && <RowMenu item={it} onAction={(a) => onAction(it, a)} />}</span>
            </div>
          ))}
        </div>
      ) : (
        <>
          {folders.length > 0 && (
            <>
              <div className="section-title">Ordner</div>
              <div className="fgrid folders" data-glide="cards">
                {folders.map((it) => (
                  <div key={it.name} className={`fchip ${selected.has(it.name) ? "sel" : ""}`} {...itemProps(it)}>
                    {selected.has(it.name) ? <span className="ficon k-selected"><Check size={20} /></span> : <FileIcon item={it} path={join(path, it.name)} />}
                    <span className="ellipsis grow">{it.name}</span>
                    {!isProtected(it.name) && <RowMenu item={it} onAction={(a) => onAction(it, a)} />}
                  </div>
                ))}
              </div>
            </>
          )}
          {fileItems.length > 0 && (
            <>
              <div className="section-title" data-glide="self">Dateien</div>
              <div className="fgrid" data-glide="cards">
                {fileItems.map((it) => (
                  <div key={it.name} className={`ftile ${selected.has(it.name) ? "sel" : ""}`} {...itemProps(it)}>
                    <div className="ftile-top">
                      <FileIcon item={it} />
                      <span className="ellipsis grow small" title={inFamily && it.by ? `${it.name} – hochgeladen von ${byLabel(it)}` : it.name}>{it.name}</span>
                      <RowMenu item={it} onAction={(a) => onAction(it, a)} />
                    </div>
                    <div className="thumb"><Thumb item={it} path={join(path, it.name)} /></div>
                    <input className="tile-check" type="checkbox" checked={selected.has(it.name)} onClick={(e) => e.stopPropagation()} onChange={() => toggle(it.name)} aria-label={`${it.name} auswählen`} />
                  </div>
                ))}
              </div>
            </>
          )}
        </>
      )}

      <input ref={fileInput} type="file" multiple hidden onChange={(e) => { addFiles(e.target.files); e.target.value = ""; }} />

      {dragging && (
        <div className="dropzone"><div><Upload size={36} /><h2>Loslassen zum Hochladen</h2><p className="muted">nach „{path || "Meine Dateien"}“</p></div></div>
      )}

      {ctx && <ContextMenu at={ctx.at} item={ctx.item} protectedItem={isProtected(ctx.item.name)} onClose={closeCtx} onAction={(a) => onAction(ctx.item, a)} />}

      <Preview item={preview} path={preview ? join(path, preview.name) : ""} onClose={closePreview} />

      <MoveDialog open={dialog?.kind === "move"} count={dialog?.kind === "move" ? dialog.names.length : 0}
        exclude={dialog?.kind === "move" ? dialog.names.map((n) => join(path, n)) : []}
        onClose={() => setDialog(null)}
        onMove={(dest) => run(() => be.move((dialog as { names: string[] }).names.map((n) => join(path, n)), dest), "Verschoben.")} />

      <Dialog open={!!dialog && dialog.kind !== "move"} onClose={() => !busy && setDialog(null)}
        title={dialog?.kind === "rename" ? "Umbenennen" : "In den Papierkorb verschieben?"}
        footer={<>
          <Button onClick={() => setDialog(null)} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form="nas-form" variant={dialog?.kind === "delete" ? "danger" : "primary"} loading={busy}>
            {dialog?.kind === "rename" ? "Speichern" : "Löschen"}
          </Button>
        </>}>
        <form id="nas-form" className="stack" onSubmit={submitDialog}>
          {dialogError && <Alert>{dialogError}</Alert>}
          {dialog?.kind === "rename" && (
            <Field label="Name">
              {(id) => <Input id={id} value={value} onChange={(e) => setValue(e.target.value)} required autoFocus
                onFocus={(e) => { const dot = e.target.value.lastIndexOf("."); e.target.setSelectionRange(0, dot > 0 ? dot : e.target.value.length); }} />}
            </Field>
          )}
          {dialog?.kind === "delete" && (
            <p className="muted" style={{ margin: 0 }}>
              {dialog.names.length === 1 ? <>„{dialog.names[0]}“ wird</> : <>{dialog.names.length} Elemente werden</>} in den Papierkorb verschoben
              und dort nach 30 Tagen endgültig gelöscht. Bis dahin kannst du alles wiederherstellen.
            </p>
          )}
        </form>
      </Dialog>
    </div>
  );
}
