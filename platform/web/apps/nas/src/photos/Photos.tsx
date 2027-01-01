/**
 * Fotos: the BCC gallery in the browser (same data as the Gallerie app, decrypted here). This file holds the pages and the
 * upload by drag & drop into Galerie/JJJJ/MM; the grid is in Grid.tsx, one photo in Viewer.tsx, the start page in Home.tsx,
 * the locked folder in Locked.tsx.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { DragEvent } from "react";
import { Link, Navigate, Route, Routes, useLocation } from "react-router-dom";
import { Archive, Clock3, Copy, Heart, Trash2, Upload, Video } from "lucide-react";
import { Alert, Button, Dialog, Empty, Loading, useToast } from "@ui/components";
import { InFrame } from "@ui/shell";
import { bytes } from "@ui/format";
import { useUploads } from "../uploads";
import * as d from "./data";
import Locked from "./Locked";
import Cleanup from "./CleanupView";
import { AddMenu } from "./AddMenu";
import { AlbumView, Albums } from "./Albums";
import { extraCopies, type Photo } from "./gallery";
import { Grid } from "./Grid";
import { Home } from "./Home";
import { count } from "./media";
import { photosNav } from "./nav";
import { PlaceView, Places } from "./Places";
import { openRatios } from "./ratio";
import { useScrollMemory } from "./scroll";
import { SearchField, SearchPage } from "./SearchView";
import { TrashView } from "./TrashView";
import { clearVideoTemp } from "./editor/videoTemp";
import "./photos.css";

/** All photos, reloaded when uploads finish or something changed. */
function usePhotos(): { list: Photo[] | null; error: string | null; reload: () => void } {
  const { version } = useUploads();
  const [list, setList] = useState<Photo[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    let alive = true;
    d.photos().then((l) => {
      if (!alive) return;
      setList(l); setError(null);
      // Partnerfreigabe: my new photos go in by themselves (in the background)
      d.syncPartner(l).then((n) => { if (n && alive) setTick((t) => t + 1); }).catch(() => {});
    }).catch((e) => alive && setError((e as Error).message));
    return () => { alive = false; };
  }, [version, tick]);
  return { list, error, reload: useCallback(() => setTick((t) => t + 1), []) };
}

/** Quick choice between the pages where the sidebar is hidden (phones, tablets). */
function Chips() {
  const { pathname } = useLocation(), row = useRef<HTMLElement>(null);
  useEffect(() => { row.current?.querySelector(".on")?.scrollIntoView({ block: "nearest", inline: "center" }); }, [pathname]);
  return (
    <nav className="chips pchips" aria-label="Areas of the photos" ref={row}>
      {photosNav.map((n) => {
        const on = n.end ? pathname === n.to : pathname.startsWith(n.to);
        return <Link key={n.to} to={n.to} className={`chip ${on ? "on" : ""}`} aria-current={on ? "page" : undefined}>{n.icon}{n.label}</Link>;
      })}
    </nav>
  );
}

/** the newest arrivals; more would only repeat the timeline */
const RECENT = 1000;

export default function Photos({ user }: { user?: string }) {
  if (!d.available()) return <Alert tone="info">The photos are only available with the encrypted storage.</Alert>;
  return <Area user={user} />;
}

function Area({ user }: { user?: string }) {
  openRatios(d.me());
  useScrollMemory();
  const p = usePhotos();
  useEffect(() => { void clearVideoTemp(); }, []);           // left-over temp files of a video edit
  const { add } = useUploads();
  const [drag, setDrag] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const upload = (files: FileList | File[] | null) => {
    const l = [...(files ?? [])].filter((f) => f.size > 0);
    if (l.length) add("Gallery", l, true);
  };
  const onDrop = (e: DragEvent) => { e.preventDefault(); setDrag(false); upload(e.dataTransfer.files); };
  const lists = useMemo(() => {
    const l = p.list ?? [], line = d.timeline(l);
    return { favorites: l.filter((x) => x.favorite), videos: line.filter((x) => x.video), archive: d.archive(l), recent: [...line].sort((a, b) => b.added - a.added).slice(0, RECENT) };
  }, [p.list]);
  const page = { reload: p.reload };
  return (
    <div className={`photos ${drag ? "dragging" : ""}`}
      onDragOver={(e) => { if (e.dataTransfer.types.includes("Files")) { e.preventDefault(); setDrag(true); } }}
      onDragLeave={(e) => { if (e.currentTarget === e.target) setDrag(false); }} onDrop={onDrop}>
      <input ref={input} type="file" multiple accept="image/*,video/*" hidden onChange={(e) => { upload(e.target.files); e.target.value = ""; }} />
      <AddMenu list={p.list ?? []} reload={p.reload} onUpload={() => input.current?.click()} />
      <InFrame at="bar"><SearchField list={p.list ?? []} /></InFrame>
      <Chips />
      {p.error && <Alert>{p.error}</Alert>}
      {!p.list ? (!p.error && <Loading label="Photos are being decrypted…" />) : (
        <Routes>
          <Route index element={<Home list={p.list} user={user} {...page} />} />
          <Route path="suche" element={<SearchPage list={p.list} {...page} />} />
          <Route path="favoriten" element={<Grid key="fav" items={lists.favorites} {...page} title="Favourites" note={count(lists.favorites.length, "item", "items")}
            empty={<Empty icon={<Heart size={26} />} title="No favourites yet" text="Open a photo and tap the heart." />} />} />
          <Route path="videos" element={<Grid key="vid" items={lists.videos} {...page} lockable title="Videos" note={count(lists.videos.length, "video", "videos")}
            empty={<Empty icon={<Video size={26} />} title="No videos yet" text="Videos from the Gallerie app and uploaded videos are shown here." />} />} />
          <Route path="orte" element={<Places photos={p.list} />} />
          <Route path="orte/:id" element={<PlaceView photos={p.list} {...page} />} />
          <Route path="zuletzt" element={<Grid key="new" items={lists.recent} {...page} lockable by="added" title="Recently added" note="Sorted by the day the photos arrived on the server."
            empty={<Empty icon={<Clock3 size={26} />} title="Nothing added yet" text="New photos and videos are shown here, even if they are older themselves." />} />} />
          <Route path="alben" element={<Albums photos={p.list} reload={p.reload} />} />
          <Route path="alben/:id" element={<AlbumView photos={p.list} {...page} />} />
          <Route path="duplikate" element={<Duplicates photos={p.list} {...page} />} />
          <Route path="archiv" element={<Grid key="arc" items={lists.archive} {...page} title="Archive" note="These photos are not in the timeline, but stay in albums and in the file search."
            empty={<Empty icon={<Archive size={26} />} title="The archive is empty" text="Archived photos disappear from the timeline but are kept. Select photos and tap “Archive”." />} />} />
          <Route path="aufraeumen" element={<><div className="phead"><div className="grow"><h1>Clean up</h1></div></div><Cleanup photos={p.list} {...page} Grid={Grid} /></>} />
          <Route path="gesperrt" element={<><div className="phead"><div className="grow"><h1>Locked folder</h1></div></div><Locked {...page} /></>} />
          <Route path="papierkorb" element={<TrashView {...page} />} />
          <Route path="*" element={<Navigate to="/fotos" replace />} />
        </Routes>
      )}
      {drag && <div className="drop-hint"><Upload size={28} /><strong>Drop to upload</strong><span>into the gallery (year/month), duplicates are skipped</span></div>}
    </div>
  );
}

function Duplicates({ photos, reload }: { photos: Photo[]; reload: () => void }) {
  const toast = useToast();
  const extra = useMemo(() => extraCopies(photos), [photos]);
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  if (!extra.length) return <><div className="phead"><div className="grow"><h1>Duplicates</h1></div></div><Empty icon={<Copy size={26} />} title="No duplicates" text="You have every photo and video only once." /></>;
  const size = extra.reduce((s, p) => s + p.size, 0);
  const all = async () => {
    setBusy(true);
    try { await d.toTrash(extra.map((p) => p.id)); toast("ok", `${extra.length === 1 ? "The copy was" : `${extra.length} copies were`} moved to the trash.`); setConfirm(false); reload(); }
    catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  return (
    <>
      <div className="phead"><div className="grow"><h1>Duplicates</h1></div></div>
      <div className="dup-head card">
        <div className="grow">
          <strong>{extra.length} extra {extra.length === 1 ? "copy" : "copies"} ({bytes(size)})</strong>
          <div className="small muted">Exactly the same content. One of each photo stays: a favourite before one that is not archived before the one uploaded first. Family photos are not counted.</div>
        </div>
        <Button variant="danger" icon={<Trash2 size={16} />} onClick={() => setConfirm(true)}>Move all to the trash</Button>
      </div>
      <Grid items={extra} reload={reload} flat empty={null} />
      <Dialog open={confirm} onClose={() => !busy && setConfirm(false)} title={extra.length === 1 ? "Move the copy to the trash?" : "Move the copies to the trash?"}
        footer={<><Button onClick={() => setConfirm(false)} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={all}>{extra.length} to the trash</Button></>}>
        <p className="muted" style={{ margin: 0 }}>{extra.length === 1 ? "The copy shown goes" : `The ${extra.length} copies shown go`} to the trash (can be restored for 30 days). The original stays.</p>
      </Dialog>
    </>
  );
}
