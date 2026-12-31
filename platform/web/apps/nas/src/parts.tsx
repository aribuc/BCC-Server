import { Suspense, lazy, useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import { Archive, ChevronRight, FileSpreadsheet, Download, ExternalLink, File, FileText, Film, Folder, FolderInput, Home, Image, MoreVertical, Music, Pencil, Trash2, Users } from "lucide-react";
import * as be from "./backend";
import { Button, Dialog, Spinner, usePresence } from "@ui/components";
import { bytes } from "@ui/format";
import { join, kindOf } from "./lib";
import type { Item, Kind } from "./lib";
import { saveOne } from "./save";
import { isAvi } from "./video/avi";
import { mendPreview } from "./video/mend";
import { BLACK, light } from "./video/still";

const AviPlayer = lazy(() => import("./video/AviPlayer").then((m) => ({ default: m.AviPlayer })));

const ICONS: Record<Kind, ReactNode> = {
  folder: <Folder size={20} />, image: <Image size={20} />, video: <Film size={20} />, audio: <Music size={20} />,
  pdf: <FileText size={20} />, office: <FileText size={20} />, table: <FileSpreadsheet size={20} />,
  text: <FileText size={20} />, archive: <Archive size={20} />, file: <File size={20} />,
};

export function FileIcon({ item, path }: { item: Item; path?: string }) {
  const k = kindOf(item);
  if (path === "Familie" && item.type === "dir") return <span className="ficon k-family"><Users size={20} /></span>;
  return <span className={`ficon k-${k}`}>{ICONS[k]}</span>;
}

/** Grid preview: the picture made when the file was uploaded, or its icon. A video without one, or with a black one, gets one now. */
export function Thumb({ item, path }: { item: Item; path: string }) {
  const k = kindOf(item);
  const [failed, setFailed] = useState(false), [black, setBlack] = useState(false), [made, setMade] = useState(false);
  const at = useRef<HTMLElement | null>(null), here = (el: HTMLElement | null) => { at.current = el; };
  const src = k === "image" || k === "video" ? be.thumbUrl(path, 512) : null;
  const mend = k === "video" && (failed || black) && !made;
  useEffect(() => {
    const id = mend && be.idOf(path);
    if (!id) return;
    let alive = true;
    const inView = () => { const r = at.current?.getBoundingClientRect(); return alive && !!r && r.bottom > -200 && r.top < window.innerHeight + 200; };
    mendPreview(id, inView, !failed).then((ok) => { if (ok && alive) { setMade(true); setFailed(false); } });
    return () => { alive = false; };
  }, [mend, path]);                                         // eslint-disable-line react-hooks/exhaustive-deps
  if (src && !failed) {
    return <img className="thumb-img" ref={here} src={src} alt="" loading="lazy" onError={() => setFailed(true)}
      onLoad={(e) => { if (k === "video" && light(e.currentTarget) <= BLACK) setBlack(true); }} />;
  }
  return <div className="thumb-icon" ref={here}><FileIcon item={item} path={path} /></div>;
}

export function Breadcrumbs({ path, onGo }: { path: string; onGo: (p: string) => void }) {
  const all = path ? path.split("/") : [];
  // inside the family folder the trail starts at "Familie" (it is its own area in the sidebar)
  const family = all[0] === "Familie";
  const base = family ? 1 : 0;
  const parts = all.slice(base);
  const rootPath = family ? "Familie" : "";
  return (
    <nav className="crumbs" aria-label="Pfad">
      <button onClick={() => onGo(rootPath)} className={parts.length === 0 ? "current" : ""}>
        {family ? <><Users size={16} /> Familie</> : <><Home size={16} /> Meine Dateien</>}
      </button>
      {parts.map((p, i) => (
        <span key={i} className="row" style={{ gap: 2 }}>
          <ChevronRight size={15} className="faint" />
          <button onClick={() => onGo(all.slice(0, base + i + 1).join("/"))} className={i === parts.length - 1 ? "current" : ""}>{p}</button>
        </span>
      ))}
    </nav>
  );
}

export type Action = "open" | "download" | "rename" | "move" | "delete";

function MenuItems({ item, act, protectedItem }: { item: Item; act: (a: Action) => void; protectedItem?: boolean }) {
  return (
    <>
      <button onClick={() => act("open")}><ExternalLink size={16} /> {item.type === "dir" ? "Öffnen" : "Vorschau / Öffnen"}</button>
      {item.type === "file" && <button onClick={() => act("download")}><Download size={16} /> Herunterladen</button>}
      {!protectedItem && <>
        <div className="menu-sep" />
        <button onClick={() => act("rename")}><Pencil size={16} /> Umbenennen</button>
        <button onClick={() => act("move")}><FolderInput size={16} /> Verschieben</button>
        <div className="menu-sep" />
        <button className="danger" onClick={() => act("delete")}><Trash2 size={16} /> In den Papierkorb</button>
      </>}
    </>
  );
}

/** "⋮"-menu of a row / tile. */
export function RowMenu({ item, onAction, protectedItem }: { item: Item; onAction: (a: Action) => void; protectedItem?: boolean }) {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!open) return;
    const close = (e: MouseEvent) => { if (!ref.current?.contains(e.target as Node)) setOpen(false); };
    document.addEventListener("mousedown", close);
    return () => document.removeEventListener("mousedown", close);
  }, [open]);
  const menu = usePresence(open, 150);
  const act = (a: Action) => { setOpen(false); onAction(a); };
  return (
    <div className="menu-wrap" ref={ref} onClick={(e) => e.stopPropagation()}>
      <button className="dots" aria-label="Aktionen" onClick={() => setOpen((o) => !o)}><MoreVertical size={18} /></button>
      {menu.mounted && <div className={`menu card ${menu.closing ? "closing" : ""}`}><MenuItems item={item} act={act} protectedItem={protectedItem} /></div>}
    </div>
  );
}

/** Right-click menu at the mouse position. */
export function ContextMenu({ at, item, onAction, onClose, protectedItem }: {
  at: { x: number; y: number }; item: Item; onAction: (a: Action) => void; onClose: () => void; protectedItem?: boolean;
}) {
  const ref = useRef<HTMLDivElement>(null);
  const [pos, setPos] = useState(at);
  useEffect(() => {
    const el = ref.current;
    if (el) {
      const r = el.getBoundingClientRect();
      setPos({ x: Math.min(at.x, window.innerWidth - r.width - 8), y: Math.min(at.y, window.innerHeight - r.height - 8) });
    }
    const close = (e: Event) => { if (!(e.target instanceof Node && el?.contains(e.target))) onClose(); };
    const esc = (e: KeyboardEvent) => { if (e.key === "Escape") onClose(); };
    document.addEventListener("mousedown", close);
    document.addEventListener("keydown", esc);
    window.addEventListener("scroll", onClose, true);
    window.addEventListener("resize", onClose);
    return () => {
      document.removeEventListener("mousedown", close); document.removeEventListener("keydown", esc);
      window.removeEventListener("scroll", onClose, true); window.removeEventListener("resize", onClose);
    };
  }, [at, onClose]);
  return (
    <div ref={ref} className="menu card ctx-menu" style={{ left: pos.x, top: pos.y }} onContextMenu={(e) => e.preventDefault()}>
      <MenuItems item={item} protectedItem={protectedItem} act={(a) => { onClose(); onAction(a); }} />
    </div>
  );
}

/** Folder picker for "Verschieben". */
export function MoveDialog({ open, count, exclude, onClose, onMove }: {
  open: boolean; count: number; exclude: string[]; onClose: () => void; onMove: (dest: string) => Promise<void>;
}) {
  const [dir, setDir] = useState("");
  const [dirs, setDirs] = useState<Item[] | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => { if (open) setDir(""); }, [open]);
  useEffect(() => {
    if (!open) return;
    setDirs(null);
    be.list(dir).then((l) => setDirs(l.items.filter((i) => i.type === "dir"))).catch(() => setDirs([]));
  }, [dir, open]);
  const parts = dir ? dir.split("/") : [];
  return (
    <Dialog open={open} onClose={onClose} title={`${count} Element${count > 1 ? "e" : ""} verschieben`}
      footer={<>
        <Button onClick={onClose}>Abbrechen</Button>
        <Button variant="primary" loading={busy} onClick={async () => { setBusy(true); try { await onMove(dir); } finally { setBusy(false); } }}>
          Hierher verschieben
        </Button>
      </>}>
      <div className="crumbs small" style={{ marginBottom: 8 }}>
        <button onClick={() => setDir("")}><Home size={15} /> Meine Dateien</button>
        {parts.map((p, i) => (
          <span key={i} className="row" style={{ gap: 2 }}><ChevronRight size={14} className="faint" />
            <button onClick={() => setDir(parts.slice(0, i + 1).join("/"))}>{p}</button></span>
        ))}
      </div>
      <div className="picker">
        {dirs === null ? <div className="row small faint" style={{ padding: 12 }}><Spinner /> Lade…</div>
          : dirs.length === 0 ? <div className="small faint" style={{ padding: 12 }}>Keine Unterordner.</div>
            : dirs.map((d) => {
              const p = join(dir, d.name);
              const disabled = exclude.includes(p);
              return (
                <button key={d.name} disabled={disabled} onClick={() => setDir(p)}>
                  <FileIcon item={d} path={p} /> <span className="ellipsis">{d.name}</span>
                </button>
              );
            })}
      </div>
    </Dialog>
  );
}

/** The player of the browser, or our own for the AVI files no browser can play. */
function Video({ item, url, poster }: { item: Item; url: string; poster?: string }) {
  const [by, setBy] = useState<"browser" | "avi" | "none">(() => (isAvi(item.name, item.mime) ? "avi" : "browser"));
  const from = { url, size: item.size ?? 0 };
  // the name of the file may lie
  const failed = () => void import("./video/player").then((m) => m.reallyAvi(from)).then((avi) => setBy(avi ? "avi" : "none"), () => setBy("none"));
  if (by === "none") return <div className="preview-note">{poster && <img src={poster} alt="" />}<p>Dieses Videoformat kann der Browser nicht abspielen – bitte herunterladen.</p></div>;
  if (by === "avi") return <Suspense fallback={null}><AviPlayer {...from} poster={poster} /></Suspense>;
  return <video src={url} controls autoPlay playsInline poster={poster} onError={failed} />;
}

/** Preview for images, video, audio, pdf, text. */
export function Preview({ item, path, onClose }: { item: Item | null; path: string; onClose: () => void }) {
  const [text, setText] = useState<string | null>(null);
  const [rows, setRows] = useState<string[][] | null>(null);
  const [failed, setFailed] = useState(false);
  const k = item ? kindOf(item) : "file";
  useEffect(() => {
    setText(null); setRows(null); setFailed(false);
    let alive = true;                                           // a slow answer must not end up under the next file
    if (item && k === "text") be.beginning(path).catch(() => "Konnte nicht geladen werden.").then((t) => { if (alive) setText(t); });
    if (item && k === "table") be.table(path).then((r) => { if (alive) setRows(r); }).catch(() => { if (alive) setFailed(true); });
    return () => { alive = false; };
  }, [item, path, k]);
  if (!item) return null;
  const url = be.fileUrl(path, true);
  const poster = be.thumbUrl(path, 1024) ?? undefined;
  return (
    <Dialog open wide onClose={onClose} title={<span className="ellipsis" style={{ display: "block", maxWidth: "60vw" }}>{item.name}</span>}
      footer={<>
        <span className="faint small grow">{bytes(item.size)}</span>
        <Button variant="primary" icon={<Download size={16} />} onClick={() => saveOne(be.fileUrl(path), item.name)}>{k === "image" ? "Original herunterladen" : "Herunterladen"}</Button>
      </>}>
      <div className="preview">
        {/* pictures: the original when the browser can show it, else the preview made on upload */}
        {k === "image" && !failed && <img src={be.pictureUrl(path)} alt={item.name} onError={() => setFailed(true)} />}
        {k === "image" && failed && <div className="preview-note"><p>Dieses Bild kann hier nicht angezeigt werden. Lade es herunter, um es zu öffnen.</p></div>}
        {k === "table" && failed && <pre>Konnte nicht geladen werden.</pre>}
        {k === "video" && <Video key={url} item={item} url={url} poster={poster} />}
        {k === "audio" && <audio src={url} controls autoPlay />}
        {k === "pdf" && <iframe src={url} title={item.name} />}
        {k === "office" && <div className="preview-note"><p>Für verschlüsselte Office-Dateien gibt es keine Vorschau im Browser – bitte herunterladen.</p></div>}
        {k === "table" && !failed && (rows === null ? <pre>Lade…</pre> : (
          <div className="table-wrap">
            <table className="ptable"><tbody>
              {rows.map((r, i) => <tr key={i}>{r.map((c, j) => i === 0 ? <th key={j}>{c}</th> : <td key={j}>{c}</td>)}</tr>)}
            </tbody></table>
          </div>))}
        {k === "text" && <pre>{text ?? "Lade…"}</pre>}
        {k === "text" && text !== null && (item.size ?? 0) > be.TEXT_MAX && <p className="faint small">Das ist nur der Anfang. Lade die Datei herunter, um alles zu lesen.</p>}
      </div>
    </Dialog>
  );
}
