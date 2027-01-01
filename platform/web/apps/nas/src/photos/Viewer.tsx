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
    try { await d.removeEntries([p.id]); toast("ok", "Removed from the album."); setAskRemove(false); if (list.length <= 1) onClose(); reload(); }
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
        if (st.phase === "slow") toast("ok", "This takes a while here. The app is faster");
        if (st.phase === "noPerson") toast("bad", "No person found");
        if (st.phase === "noSky") toast("bad", "No sky found");
      });
      toast("ok", mode === "replace" ? "Saved. The original is kept." : "Saved as a copy.");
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
      toast("ok", mode === "replace" ? "Saved. The original is kept." : "Saved as a copy.");
      askVideo.done(true); setAskVideo(null); reload();
    } catch (e) {
      if ((e as { status?: number }).status === -1) { toast("ok", "Cancelled."); askVideo.done(false); setAskVideo(null); }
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
    try { await revertEdit(p); toast("ok", "The original is back."); setAskRevert(false); if (list.length <= 1) onClose(); reload(); }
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
      toast("ok", p.archived ? "Taken out of the archive." : "Archived.");
      if (list.length <= 1) onClose();
      reload();
    } catch (e) { toast("bad", (e as Error).message); }
  };
  const del = async () => {
    try { await d.toTrash([p.id]); toast("ok", "Moved to the trash."); setConfirm(false); if (list.length <= 1) onClose(); reload(); }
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
    { at: "bar", icon: <Info size={20} />, label: "Info", on: toggleInfo },
    { at: "main", icon: <RotateCcw size={20} />, label: "Restore", on: () => void bin.restore([p]) },
    { at: "main", icon: <Trash2 size={20} />, label: "Delete for good", on: () => bin.purge([p]) },
  ] : shared ? [
    { at: "bar", icon: <Info size={20} />, label: "Info", on: toggleInfo },
    { at: "main", icon: <Download size={20} />, label: "Download", on: () => download(p) },
    { at: "main", icon: <Trash2 size={20} />, label: "Remove from the album", on: () => setAskRemove(true), hide: !d.canRemoveShared(p, shared) },
  ] : [
    { at: "main", icon: <Share2 size={20} />, label: "Share", on: () => setSharing(true), hide: !d.shareable(p) },
    { at: "main", icon: <Pencil size={20} />, label: "Edit", on: () => setEditing(true), hide: !canEdit(p) },
    { at: "main", icon: <Pencil size={20} />, label: "Edit the video", on: () => setVEditing(true), hide: !canOpenVideo(p) },
    { at: "bar", icon: <Info size={20} />, label: "Info", on: toggleInfo },
    { at: "bar", icon: <Heart size={20} fill={fav ? "currentColor" : "none"} />, label: fav ? "Not a favourite any more" : "Favourite", on: toggleFav },
    { at: "main", icon: <Download size={20} />, label: "Download", on: () => download(p) },
    { at: "main", icon: <Trash2 size={20} />, label: "Move to the trash", on: () => setConfirm(true) },
    { at: "more", icon: p.archived ? <ArchiveRestore size={18} /> : <Archive size={18} />, label: p.archived ? "Take out of the archive" : "Archive", on: toggleArchive, hide: p.space.startsWith("locked:") },
    { at: "more", icon: <ClipboardCopy size={18} />, label: "Copy the edits", hide: !p.edit || p.video,
      on: () => { setCopiedEdit(copyable(parseRecipe(p.edit))); toast("ok", "Edits copied"); } },
    { at: "more", icon: <Undo2 size={18} />, label: "Restore the original", on: () => setAskRevert(true), hide: !p.canRevert },
  ];
  const shown = act.filter((a) => !a.hide), top = shown.filter((a) => a.at === "bar" || (a.at === "main" && !phone)), more = shown.filter((a) => a.at === "more");
  const button = (a: MenuItem) => <Button key={a.label === "Not a favourite any more" || a.label === "Favourite" ? `fav${hop}` : a.label} variant="ghost" icon={a.icon} aria-label={a.label} title={a.label}
    className={a.label === "Info" && info ? "on" : a.label === "Not a favourite any more" ? `fav ${hop ? "fav-on" : ""}` : undefined} onClick={a.on} />;
  const when = new Date(p.when * 1000), where = placeOf(p);
  return (
    <div ref={root} className={`pviewer ${info ? "with-info" : ""}`} role="dialog" aria-modal="true" aria-label={p.name} tabIndex={-1} onPointerMove={(e) => e.pointerType === "mouse" && wake()}>
      <div className="pviewer-main">
        <div className="pviewer-bar">
          <Button variant="ghost" icon={<ArrowLeft size={22} />} aria-label="Close" title="Back (Esc)" onClick={onClose} />
          <div className="grow pviewer-when"><strong className="ellipsis">{dayTitle(when, new Date())}, {when.toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" })}</strong>
            {(where || (shared && p.by)) && <span className="ellipsis">{[where, shared && p.by ? `Shared by ${p.by}` : ""].filter(Boolean).join(" · ")}</span>}</div>
          {motion && button({ icon: <PlayCircle size={20} />, label: "Play the motion", on: () => setMoving((x) => !x) })}
          {top.map(button)}
          {more.length > 0 && <MoreMenu items={more} label="More actions" />}
        </div>
        <Stage list={list} index={index} onIndex={onIndex} onClose={onClose} still={vEditing} motion={moving ? motion : null} onMotionEnd={() => setMoving(false)} onSize={setReal} />
        {index > 0 && <button className="pnav left" aria-label="Previous" onClick={() => onIndex(index - 1)}><ChevronLeft size={30} /></button>}
        {index < list.length - 1 && <button className="pnav right" aria-label="Next" onClick={() => onIndex(index + 1)}><ChevronRight size={30} /></button>}
        {phone && <div className="pviewer-foot">{shown.filter((a) => a.at === "main").map((a) => <button key={a.label} aria-label={a.label} onClick={a.on}>{a.icon}<span>{a.label.replace("Move to the ", "").replace("Edit the video", "Edit").replace("Remove from the album", "Remove")}</span></button>)}</div>}
      </div>
      {panel.mounted && (
        <aside className={`pinfo ${panel.closing ? "closing" : ""}`} aria-label="Info">
          <div className="pinfo-head"><h2>Info</h2><Button variant="ghost" icon={<X size={20} />} aria-label="Close the info" onClick={() => turn(false)} /></div>
          <Fact icon={<Text size={20} />} show={!!p.desc}><span style={{ whiteSpace: "pre-wrap" }}>{p.desc}</span></Fact>
          <Fact icon={<CalendarDays size={20} />} show><strong>{fullDate(p.when)}</strong></Fact>
          <Fact icon={<MapPin size={20} />} show={!!where}><strong>{where}</strong></Fact>
          <Fact icon={p.video ? <Film size={20} /> : <ImageIcon size={20} />} show><strong className="break">{p.name}</strong>
            <span>{[px ? `${px.w} × ${px.h}` : "", !p.video && px ? `${((px.w * px.h) / 1e6).toLocaleString("en-GB", { maximumFractionDigits: 1 })} MP` : "", p.dur ? clock(p.dur) : "", bytes(p.size)].filter(Boolean).join(" · ")}</span></Fact>
          <Fact icon={<Camera size={20} />} show={!!p.cam}><strong>{p.cam}</strong></Fact>
          <Fact icon={<FolderClosed size={20} />} show>
            <strong>{shared ? `Shared album${p.by ? ` · by ${p.by}` : ""}` : p.space === "family" ? "Family" : "Your own photos"}</strong>
            {!p.space.startsWith("album:") && <span className="break">{p.path}</span>}<span>{bin ? "deleted" : "added"} {dateTime(p.added)}{bin && ` · here for ${daysLeft(p) === 1 ? "1 more day" : `${daysLeft(p)} more days`}`}</span></Fact>
          {canEditInfo(p) && !bin && <Button icon={<Pencil size={16} />} onClick={() => setInfoEdit(true)}>Edit the info</Button>}
        </aside>
      )}
      <InfoEdit photo={p} open={infoEdit} onClose={() => setInfoEdit(false)} onSaved={reload} />
      {editing && <Suspense fallback={null}><Editor photo={editPhoto} startRecipe={editStart} save={save} onDone={() => setEditing(false)} /></Suspense>}
      {vEditing && <Suspense fallback={null}><VideoEditor photo={editPhoto} start={vStart} save={saveVideo} frame={frame} stillOnly={!canEditVideo(p, d.ownSpace())}
        onDone={() => setVEditing(false)} /></Suspense>}
      <Dialog open={!!askVideo} onClose={cancelVideoSave} title={vProg === null ? "How should it be saved?" : "The video is being saved"}
        footer={vProg === null
          ? <><Button onClick={cancelVideoSave}>Cancel</Button>
            <Button onClick={() => doVideoSave("copy")}>As a copy</Button>
            <Button variant="primary" onClick={() => doVideoSave("replace")}>Replace</Button></>
          : <Button onClick={cancelVideoSave}>Cancel</Button>}>
        {vProg === null
          ? <p className="muted" style={{ margin: 0 }}>Replace: you only see the edited video. The original is kept, hidden, and can be restored.
                                                       As a copy: both videos stay visible.</p>
          : <><progress value={vProg} max={1} style={{ width: "100%" }} />
            <p className="muted small" style={{ margin: "8px 0 0" }}>{Math.round(vProg * 100)} %. Please keep the window open.</p></>}
      </Dialog>
      <Dialog open={!!askSave} onClose={cancelSave} title="How should it be saved?"
        footer={<><Button onClick={cancelSave} disabled={saving}>Cancel</Button>
          <Button onClick={() => doSave("copy")} disabled={saving}>As a copy</Button>
          <Button variant="primary" onClick={() => doSave("replace")} disabled={saving}>Replace</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Replace: you only see the edited photo. The original is kept, hidden, and can be restored.
                                                   As a copy: both photos stay visible.</p>
      </Dialog>
      <Dialog open={askRevert} onClose={() => setAskRevert(false)} title="Restore the original?"
        footer={<><Button onClick={() => setAskRevert(false)}>Cancel</Button><Button variant="primary" onClick={revert}>Restore</Button></>}>
        <p className="muted" style={{ margin: 0 }}>The original is shown again. The edited version goes to the trash.</p>
      </Dialog>
      {sharing && <ShareSheet photos={[p]} onDone={() => setSharing(false)} />}
      <Dialog open={askRemove} onClose={() => setAskRemove(false)} title="Remove from the album?"
        footer={<><Button onClick={() => setAskRemove(false)}>Cancel</Button><Button variant="danger" onClick={removeShared}>Remove</Button></>}>
        <p className="muted" style={{ margin: 0 }}>The photo disappears from the shared album for everybody. The original stays.</p>
      </Dialog>
      <Dialog open={confirm} onClose={() => setConfirm(false)} title="Move to the trash?"
        footer={<><Button onClick={() => setConfirm(false)}>Cancel</Button><Button variant="danger" onClick={del}>Move to the trash</Button></>}>
        <p className="muted" style={{ margin: 0 }}>“{p.name}” goes to the trash and can be restored there for 30 days.</p>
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
