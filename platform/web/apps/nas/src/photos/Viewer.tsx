/**
 * One photo or video on black: back on the left, actions on the right, arrows while the mouse moves, infos as a panel on the
 * right (a sheet from below on phones, where the main actions sit at the bottom).
 */
import { Suspense, lazy, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { Archive, ArchiveRestore, ArrowLeft, CalendarDays, Camera, ChevronLeft, ChevronRight, ClipboardCopy, Download, Film, FolderClosed, Heart, Image as ImageIcon, Info, MapPin, Pencil, PlayCircle, RotateCcw, Share2, Text, Trash2, Undo2, X } from "lucide-react";
import { Button, Dialog, usePresence, useToast } from "@ui/components";
import { bytes, dateTime } from "@ui/format";
import * as d from "./data";
import { canEditInfo, canEditVideo, type Photo } from "./gallery";
import { dayTitle } from "./groups";
import { InfoEdit } from "./InfoEdit";
import { calm, canEdit, canOpenVideo, clock, download, fullDate, useMedia } from "./media";
import { motionVideo } from "./motion";
import { MoreMenu, type Bin, type MenuItem } from "./Grid";
import { placeOf } from "./geo";
import ShareSheet from "./ShareSheet";
import { EASE, Stage } from "./Stage";
import { parseVideo, type VideoRecipe } from "./editor/videoRecipe";
import { copyable, parseRecipe, type Recipe } from "./editor/recipe";
import { revertEdit, saveEdit, saveFrame, saveVideoEdit } from "./editor/save";
import { setCopiedEdit } from "./editor/clip";
import { daysLeft } from "./trash";

// The editors are big and only needed for editing.
const Editor = lazy(() => import("./editor/Editor"));
const VideoEditor = lazy(() => import("./editor/VideoEditor"));

/** the info panel stays open while going through the photos and for the next photo opened */
let infoOpen = false;

export function Viewer({ list, index, onIndex, onClose, reload, shared, bin }: { bin?: Bin; list: Photo[]; index: number; onIndex: (i: number) => void; onClose: () => void; reload: () => void; shared?: string }) {
  const toast = useToast();
  const p = list[index];
  const [sharing, setSharing] = useState(false);
  const [askRemove, setAskRemove] = useState(false);
  const removeShared = async () => {
    try { await d.removeEntries([p.id]); toast("ok", "Aus dem Album entfernt."); setAskRemove(false); if (list.length <= 1) onClose(); reload(); }
    catch (e) { toast("bad", (e as Error).message); }
  };
  const [fav, setFav] = useState(p.favorite);
  const [info, setInfo] = useState(infoOpen);
  const [infoEdit, setInfoEdit] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const [editing, setEditing] = useState(false);
  const [askSave, setAskSave] = useState<{ r: Recipe; src: Uint8Array; done: (ok: boolean) => void } | null>(null);
  const [askRevert, setAskRevert] = useState(false);
  const [saving, setSaving] = useState(false);
  const [vEditing, setVEditing] = useState(false);
  const [askVideo, setAskVideo] = useState<{ r: VideoRecipe; done: (ok: boolean) => void } | null>(null);
  const [vProg, setVProg] = useState<number | null>(null);
  const vAbort = useRef<AbortController | null>(null);
  useEffect(() => { setFav(p.favorite); setHop(0); }, [p]);
  // an edited version is edited again from its original with the stored recipe (no loss from saving twice)
  const fromOrig = !!(p.orig && p.canRevert);
  const editPhoto = useMemo(() => (fromOrig ? { ...p, id: p.orig! } : p), [fromOrig, p]);
  const editStart = useMemo(() => (fromOrig && p.edit ? parseRecipe(p.edit) : null), [fromOrig, p.edit]);
  const save = (r: Recipe, src: Uint8Array) => new Promise<boolean>((done) => setAskSave({ r, src, done }));
  const doSave = async (mode: "replace" | "copy") => {
    if (!askSave) return;
    setSaving(true);
    try {
      await saveEdit(p, askSave.r, mode, askSave.src, (st) => {
        if (st.phase === "slow") toast("ok", "Dauert hier lange – in der App geht es schneller");
        if (st.phase === "noPerson") toast("bad", "Keine Person gefunden");
        if (st.phase === "noSky") toast("bad", "Kein Himmel gefunden");
      });
      toast("ok", mode === "replace" ? "Gespeichert. Das Original bleibt erhalten." : "Als Kopie gespeichert.");
      askSave.done(true); setAskSave(null); reload();
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setSaving(false); }
  };
  const cancelSave = () => { if (saving || !askSave) return; askSave.done(false); setAskSave(null); };
  const vStart = useMemo(() => (fromOrig && p.video && p.edit ? parseVideo(p.edit) : null), [fromOrig, p.video, p.edit]);
  const saveVideo = (r: VideoRecipe) => new Promise<boolean>((done) => setAskVideo({ r, done }));
  const doVideoSave = async (mode: "replace" | "copy") => {
    if (!askVideo || vProg !== null) return;
    const ac = new AbortController();
    vAbort.current = ac;
    setVProg(0);
    try {
      await saveVideoEdit(p, askVideo.r, mode, setVProg, ac.signal);
      toast("ok", mode === "replace" ? "Gespeichert. Das Original bleibt erhalten." : "Als Kopie gespeichert.");
      askVideo.done(true); setAskVideo(null); reload();
    } catch (e) {
      if ((e as { status?: number }).status === -1) { toast("ok", "Abgebrochen."); askVideo.done(false); setAskVideo(null); }
      else toast("bad", (e as Error).message);
    } finally { setVProg(null); vAbort.current = null; }
  };
  const cancelVideoSave = () => {
    if (vProg !== null) { vAbort.current?.abort(); return; }
    if (!askVideo) return;
    askVideo.done(false); setAskVideo(null);
  };
  const frame = async (r: VideoRecipe, t: number) => { await saveFrame(p, r, t); reload(); };
  const revert = async () => {
    try { await revertEdit(p); toast("ok", "Original wiederhergestellt."); setAskRevert(false); if (list.length <= 1) onClose(); reload(); }
    catch (e) { toast("bad", (e as Error).message); }
  };
  useEffect(() => {
    const k = (e: KeyboardEvent) => {
      if (confirm || editing || vEditing || askRevert || sharing || askRemove || infoEdit || askSave || askVideo) return;
      if (e.key === "Escape") onClose();
      if (e.key === "i" && !e.ctrlKey && !e.metaKey) turn();
      if (e.key === "ArrowRight" && index < list.length - 1) onIndex(index + 1);
      if (e.key === "ArrowLeft" && index > 0) onIndex(index - 1);
    };
    window.addEventListener("keydown", k);
    return () => window.removeEventListener("keydown", k);
  }, [index, list.length, onClose, onIndex, confirm, editing, vEditing, askRevert, sharing, askRemove, infoEdit, askSave, askVideo]);   // eslint-disable-line react-hooks/exhaustive-deps
  const [hop, setHop] = useState(0);            // heart hops when switched on (not when a favourite is just shown)
  const toggleFav = async () => {
    const on = !fav;
    setFav(on);
    if (on) setHop((n) => n + 1);
    try { await d.setFavorite(p, on); reload(); } catch (e) { setFav(!on); toast("bad", (e as Error).message); }
  };
  const toggleArchive = async () => {
    try {
      await d.setArchived(p, !p.archived);
      toast("ok", p.archived ? "Aus dem Archiv geholt." : "Archiviert.");
      if (list.length <= 1) onClose();
      reload();
    } catch (e) { toast("bad", (e as Error).message); }
  };
  const del = async () => {
    try { await d.toTrash([p.id]); toast("ok", "In den Papierkorb gelegt."); setConfirm(false); if (list.length <= 1) onClose(); reload(); }
    catch (e) { toast("bad", (e as Error).message); }
  };
  useEffect(() => { infoOpen = info; }, [info]);
  const phone = useMedia("(max-width: 600px)");
  const motion = useMotion(p);
  const [moving, setMoving] = useState(false);
  useEffect(() => setMoving(false), [p.id]);

  // the arrows show while the mouse moves
  const [real, setReal] = useState<{ id: string; w: number; h: number } | null>(null);       // size in pixels of photos that store none
  const px = p.w && p.h ? { w: p.w, h: p.h } : real?.id === p.id ? real : null;
  const root = useRef<HTMLDivElement>(null), sleep = useRef<ReturnType<typeof setTimeout>>();
  const wake = () => { root.current?.classList.add("awake"); clearTimeout(sleep.current); sleep.current = setTimeout(() => root.current?.classList.remove("awake"), 2200); };
  useEffect(() => { root.current?.focus({ preventScroll: true }); return () => clearTimeout(sleep.current); }, []);
  // while the page is zoomed in the browser moves the view, not the finger the photo
  useEffect(() => {
    const v = window.visualViewport, on = () => root.current?.classList.toggle("zoomed", (v?.scale ?? 1) > 1.05);
    v?.addEventListener("resize", on);
    return () => v?.removeEventListener("resize", on);
  }, []);

  // the panel pushes the photo aside: what stands elsewhere afterwards glides there (photo, buttons on the right, arrow)
  const panel = usePresence(info, 300), before = useRef<Map<Element, DOMRect> | null>(null);
  const turn = useCallback((to?: boolean) => {
    before.current = root.current && !phone && !calm() ? places(root.current) : null;
    setInfo((x) => to ?? !x);
  }, [phone]);
  useLayoutEffect(() => {
    const el = root.current, old = before.current;
    before.current = null;
    if (!el || !old) return;
    const how = { duration: 300, easing: EASE };
    places(el).forEach((r, x) => {
      const o = old.get(x);
      if (!o || !r.width) return;
      if (x.matches(".pviewer-pic")) {
        const dx = o.left + o.width / 2 - r.left - r.width / 2, dy = o.top + o.height / 2 - r.top - r.height / 2;
        x.parentElement!.animate([{ transform: `translate(${dx}px, ${dy}px) scale(${o.width / r.width})` }, { transform: "none" }], how);
      } else if (Math.abs(o.left - r.left) > 1) x.animate([{ transform: `translateX(${o.left - r.left}px)` }, { transform: "none" }], how);
    });
    el.setAttribute("data-turning", "");
    const t = setTimeout(() => el.removeAttribute("data-turning"), 320);
    return () => { clearTimeout(t); el.removeAttribute("data-turning"); };
  }, [info]);

  const toggleInfo = () => turn();
  const act: (MenuItem & { at: "bar" | "main" | "more" })[] = bin ? [
    { at: "bar", icon: <Info size={20} />, label: "Infos", on: toggleInfo },
    { at: "main", icon: <RotateCcw size={20} />, label: "Wiederherstellen", on: () => void bin.restore([p]) },
    { at: "main", icon: <Trash2 size={20} />, label: "Endgültig löschen", on: () => bin.purge([p]) },
  ] : shared ? [
    { at: "bar", icon: <Info size={20} />, label: "Infos", on: toggleInfo },
    { at: "main", icon: <Download size={20} />, label: "Herunterladen", on: () => download(p) },
    { at: "main", icon: <Trash2 size={20} />, label: "Aus Album entfernen", on: () => setAskRemove(true), hide: !d.canRemoveShared(p, shared) },
  ] : [
    { at: "main", icon: <Share2 size={20} />, label: "Teilen", on: () => setSharing(true), hide: !d.shareable(p) },
    { at: "main", icon: <Pencil size={20} />, label: "Bearbeiten", on: () => setEditing(true), hide: !canEdit(p) },
    { at: "main", icon: <Pencil size={20} />, label: "Video bearbeiten", on: () => setVEditing(true), hide: !canOpenVideo(p) },
    { at: "bar", icon: <Info size={20} />, label: "Infos", on: toggleInfo },
    { at: "bar", icon: <Heart size={20} fill={fav ? "currentColor" : "none"} />, label: fav ? "Kein Favorit mehr" : "Favorit", on: toggleFav },
    { at: "main", icon: <Download size={20} />, label: "Herunterladen", on: () => download(p) },
    { at: "main", icon: <Trash2 size={20} />, label: "In den Papierkorb", on: () => setConfirm(true) },
    { at: "more", icon: p.archived ? <ArchiveRestore size={18} /> : <Archive size={18} />, label: p.archived ? "Aus dem Archiv holen" : "Archivieren", on: toggleArchive, hide: p.space.startsWith("locked:") },
    { at: "more", icon: <ClipboardCopy size={18} />, label: "Bearbeitung kopieren", hide: !p.edit || p.video,
      on: () => { setCopiedEdit(copyable(parseRecipe(p.edit))); toast("ok", "Bearbeitung kopiert"); } },
    { at: "more", icon: <Undo2 size={18} />, label: "Original wiederherstellen", on: () => setAskRevert(true), hide: !p.canRevert },
  ];
  const shown = act.filter((a) => !a.hide), top = shown.filter((a) => a.at === "bar" || (a.at === "main" && !phone)), more = shown.filter((a) => a.at === "more");
  const button = (a: MenuItem) => <Button key={a.label === "Kein Favorit mehr" || a.label === "Favorit" ? `fav${hop}` : a.label} variant="ghost" icon={a.icon} aria-label={a.label} title={a.label}
    className={a.label === "Infos" && info ? "on" : a.label === "Kein Favorit mehr" ? `fav ${hop ? "fav-on" : ""}` : undefined} onClick={a.on} />;
  const when = new Date(p.when * 1000), where = placeOf(p);
  return (
    <div ref={root} className={`pviewer ${info ? "with-info" : ""}`} role="dialog" aria-modal="true" aria-label={p.name} tabIndex={-1} onPointerMove={(e) => e.pointerType === "mouse" && wake()}>
      <div className="pviewer-main">
        <div className="pviewer-bar">
          <Button variant="ghost" icon={<ArrowLeft size={22} />} aria-label="Schließen" title="Zurück (Esc)" onClick={onClose} />
          <div className="grow pviewer-when"><strong className="ellipsis">{dayTitle(when, new Date())}, {when.toLocaleTimeString("de-DE", { hour: "2-digit", minute: "2-digit" })}</strong>
            {(where || (shared && p.by)) && <span className="ellipsis">{[where, shared && p.by ? `Geteilt von ${p.by}` : ""].filter(Boolean).join(" · ")}</span>}</div>
          {motion && button({ icon: <PlayCircle size={20} />, label: "Bewegung abspielen", on: () => setMoving((x) => !x) })}
          {top.map(button)}
          {more.length > 0 && <MoreMenu items={more} label="Weitere Aktionen" />}
        </div>
        <Stage list={list} index={index} onIndex={onIndex} onClose={onClose} still={vEditing} motion={moving ? motion : null} onMotionEnd={() => setMoving(false)} onSize={setReal} />
        {index > 0 && <button className="pnav left" aria-label="Vorheriges" onClick={() => onIndex(index - 1)}><ChevronLeft size={30} /></button>}
        {index < list.length - 1 && <button className="pnav right" aria-label="Nächstes" onClick={() => onIndex(index + 1)}><ChevronRight size={30} /></button>}
        {phone && <div className="pviewer-foot">{shown.filter((a) => a.at === "main").map((a) => <button key={a.label} aria-label={a.label} onClick={a.on}>{a.icon}<span>{a.label.replace("In den ", "").replace("Video bearbeiten", "Bearbeiten").replace("Aus Album entfernen", "Entfernen")}</span></button>)}</div>}
      </div>
      {panel.mounted && (
        <aside className={`pinfo ${panel.closing ? "closing" : ""}`} aria-label="Infos">
          <div className="pinfo-head"><h2>Infos</h2><Button variant="ghost" icon={<X size={20} />} aria-label="Infos schließen" onClick={() => turn(false)} /></div>
          <Fact icon={<Text size={20} />} show={!!p.desc}><span style={{ whiteSpace: "pre-wrap" }}>{p.desc}</span></Fact>
          <Fact icon={<CalendarDays size={20} />} show><strong>{fullDate(p.when)}</strong></Fact>
          <Fact icon={<MapPin size={20} />} show={!!where}><strong>{where}</strong></Fact>
          <Fact icon={p.video ? <Film size={20} /> : <ImageIcon size={20} />} show><strong className="break">{p.name}</strong>
            <span>{[px ? `${px.w} × ${px.h}` : "", !p.video && px ? `${((px.w * px.h) / 1e6).toLocaleString("de-DE", { maximumFractionDigits: 1 })} MP` : "", p.dur ? clock(p.dur) : "", bytes(p.size)].filter(Boolean).join(" · ")}</span></Fact>
          <Fact icon={<Camera size={20} />} show={!!p.cam}><strong>{p.cam}</strong></Fact>
          <Fact icon={<FolderClosed size={20} />} show>
            <strong>{shared ? `Geteiltes Album${p.by ? ` · von ${p.by}` : ""}` : p.space === "family" ? "Familie" : "Eigene Fotos"}</strong>
            {!p.space.startsWith("album:") && <span className="break">{p.path}</span>}<span>{bin ? "gelöscht" : "hinzugefügt"} {dateTime(p.added)}{bin && ` · noch ${daysLeft(p) === 1 ? "1 Tag" : `${daysLeft(p)} Tage`} hier`}</span></Fact>
          {canEditInfo(p) && !bin && <Button icon={<Pencil size={16} />} onClick={() => setInfoEdit(true)}>Infos bearbeiten</Button>}
        </aside>
      )}
      <InfoEdit photo={p} open={infoEdit} onClose={() => setInfoEdit(false)} onSaved={reload} />
      {editing && <Suspense fallback={null}><Editor photo={editPhoto} startRecipe={editStart} save={save} onDone={() => setEditing(false)} /></Suspense>}
      {vEditing && <Suspense fallback={null}><VideoEditor photo={editPhoto} start={vStart} save={saveVideo} frame={frame} stillOnly={!canEditVideo(p, d.ownSpace())}
        onDone={() => setVEditing(false)} /></Suspense>}
      <Dialog open={!!askVideo} onClose={cancelVideoSave} title={vProg === null ? "Wie speichern?" : "Video wird gespeichert"}
        footer={vProg === null
          ? <><Button onClick={cancelVideoSave}>Abbrechen</Button>
            <Button onClick={() => doVideoSave("copy")}>Als Kopie</Button>
            <Button variant="primary" onClick={() => doVideoSave("replace")}>Ersetzen</Button></>
          : <Button onClick={cancelVideoSave}>Abbrechen</Button>}>
        {vProg === null
          ? <p className="muted" style={{ margin: 0 }}>Ersetzen: Du siehst nur noch das bearbeitete Video. Das Original bleibt versteckt erhalten und lässt sich wiederherstellen.
            Als Kopie: Beide Videos bleiben sichtbar.</p>
          : <><progress value={vProg} max={1} style={{ width: "100%" }} />
            <p className="muted small" style={{ margin: "8px 0 0" }}>{Math.round(vProg * 100)} % – das Fenster bitte offen lassen.</p></>}
      </Dialog>
      <Dialog open={!!askSave} onClose={cancelSave} title="Wie speichern?"
        footer={<><Button onClick={cancelSave} disabled={saving}>Abbrechen</Button>
          <Button onClick={() => doSave("copy")} disabled={saving}>Als Kopie</Button>
          <Button variant="primary" onClick={() => doSave("replace")} disabled={saving}>Ersetzen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Ersetzen: Du siehst nur noch das bearbeitete Foto. Das Original bleibt versteckt erhalten und lässt sich wiederherstellen.
          Als Kopie: Beide Fotos bleiben sichtbar.</p>
      </Dialog>
      <Dialog open={askRevert} onClose={() => setAskRevert(false)} title="Original wiederherstellen?"
        footer={<><Button onClick={() => setAskRevert(false)}>Abbrechen</Button><Button variant="primary" onClick={revert}>Wiederherstellen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Das Original wird wieder gezeigt. Die bearbeitete Fassung kommt in den Papierkorb.</p>
      </Dialog>
      {sharing && <ShareSheet photos={[p]} onDone={() => setSharing(false)} />}
      <Dialog open={askRemove} onClose={() => setAskRemove(false)} title="Aus dem Album entfernen?"
        footer={<><Button onClick={() => setAskRemove(false)}>Abbrechen</Button><Button variant="danger" onClick={removeShared}>Entfernen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Das Foto verschwindet für alle aus dem geteilten Album. Das Original bleibt.</p>
      </Dialog>
      <Dialog open={confirm} onClose={() => setConfirm(false)} title="In den Papierkorb?"
        footer={<><Button onClick={() => setConfirm(false)}>Abbrechen</Button><Button variant="danger" onClick={del}>In den Papierkorb</Button></>}>
        <p className="muted" style={{ margin: 0 }}>„{p.name}“ kommt in den Papierkorb und kann dort 30 Tage lang wiederhergestellt werden.</p>
      </Dialog>
    </div>
  );
}

const Fact = ({ icon, show, children }: { icon: ReactNode; show: boolean; children: ReactNode }) => (show ? <div className="pfact">{icon}<div>{children}</div></div> : null);

/** Where the things are that move when the panel opens or closes. */
const places = (el: HTMLElement) => new Map([...el.querySelectorAll(".pviewer-bar > *, .pnav.right, .pcell.now > .pviewer-pic")].map((x) => [x, x.getBoundingClientRect()] as const));

/** Bewegungsfoto: the MP4 inside a JPEG as a blob URL (null for normal photos). */
function useMotion(p: Photo): string | null {
  const [url, setUrl] = useState<string | null>(null);
  useEffect(() => {
    setUrl(null);
    if (p.video || p.mime !== "image/jpeg") return;
    const stop = new AbortController();
    let made: string | null = null;
    // the whole file has to be read for it: only where one stays, and after the photo itself
    const t = setTimeout(() => {
      fetch(d.original(p), { signal: stop.signal }).then((r) => (r.ok ? r.arrayBuffer() : null)).then((buf) => {
        if (stop.signal.aborted || !buf) return;
        const b = new Uint8Array(buf);
        const m = motionVideo(b);
        if (!m) return;
        made = URL.createObjectURL(new Blob([b.subarray(m.start, m.end)], { type: "video/mp4" }));
        setUrl(made);
      }).catch(() => {});
    }, 700);
    return () => { clearTimeout(t); stop.abort(); if (made) URL.revokeObjectURL(made); };
  }, [p.id]);   // eslint-disable-line react-hooks/exhaustive-deps
  return url;
}
