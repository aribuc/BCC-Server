/** Albums: own ones (made in the app), the family's and shared ones, one album, and picking photos for an album or a collage. */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { ArrowLeft, Check, Image as ImageIcon, LogOut, Pencil, Plus, Trash2, UserMinus, UserPlus, Users } from "lucide-react";
import { Alert, Button, Dialog, Empty, Input, Loading, useToast } from "@ui/components";
import type { Album } from "../e2e/store";
import * as d from "./data";
import type { Photo } from "./gallery";
import { Grid, MoreMenu } from "./Grid";
import { Cover, count } from "./media";
import { PartnerDialog } from "./Partner";
import { PersonPicker, initial, usePersons } from "./ShareSheet";

export function AlbumCard({ a, cover, n, note }: { a: Album; cover: Photo | undefined; n: number; note: string }) {
  return (
    <Link to={`/fotos/alben/${encodeURIComponent(a.id)}`} className="palbum">
      <div className="palbum-cover pcover">{cover ? <Cover p={cover} /> : <ImageIcon size={30} />}</div>
      <strong className="ellipsis">{a.name}</strong>
      <span className="small faint ellipsis">{count(n, "item", "items")}{note ? ` · ${note}` : ""}</span>
    </Link>
  );
}

/** Who is in a shared album, for the album card. */
function sharedNote(albumId: string): string {
  const { owner, members } = d.sharedInfo(albumId);
  if (owner && owner !== d.me()) return `by ${owner}`;
  const others = members.filter((m) => m !== d.me());
  return others.length ? `with ${others.join(", ")}` : "only you";
}

/** Runs `fn` once now and again whenever the browser tab comes back to the front. */
function useOnFocus(fn: () => void) {
  const ref = useRef(fn);
  ref.current = fn;
  useEffect(() => {
    ref.current();
    const on = () => { if (document.visibilityState === "visible") ref.current(); };
    document.addEventListener("visibilitychange", on);
    return () => document.removeEventListener("visibilitychange", on);
  }, []);
}

export function Albums({ photos, reload }: { photos: Photo[]; reload: () => void }) {
  const [list, setList] = useState<Album[] | null>(null);
  const [partner, setPartner] = useState(false);
  const partnerUi = <>
    <Button icon={<Users size={17} />} onClick={() => setPartner(true)}>Partner sharing</Button>
    <PartnerDialog open={partner} onClose={() => setPartner(false)} reload={reload} />
  </>;
  const [error, setError] = useState<string | null>(null);
  const [spacesTick, setSpacesTick] = useState(0);
  // the space list on opening and when the tab comes back: an album shared with me appears, one I was taken out of goes
  useOnFocus(() => { d.sharedAlbums().catch(() => []).then(() => setSpacesTick((t) => t + 1)); });
  useEffect(() => { d.albums().then(setList).catch((e) => setError((e as Error).message)); }, [photos, spacesTick]);
  const byId = useMemo(() => new Map(photos.map((p) => [p.id, p])), [photos]);
  if (error) return <Alert>{error}</Alert>;
  if (!list) return <Loading />;
  const shared = list.filter((a) => d.isShared(a) || a.space === "family");
  const mine = list.filter((a) => !shared.includes(a));
  const head = <div className="phead"><div className="grow"><h1>Albums</h1>{list.length > 0 && <p>{count(list.length, "Album", "Albums")}</p>}</div>{list.length > 0 && <div className="phead-tools">{partnerUi}</div>}</div>;
  if (!list.length) return <>{head}<Empty icon={<ImageIcon size={26} />} title="No albums yet" text="You create albums in the Gallerie app. To share: select photos › “Share”." action={partnerUi} /></>;
  const card = (a: Album) => {
    if (d.isShared(a)) {
      const items = d.sharedPhotos(a.id).sort((x, y) => y.when - x.when);
      return <AlbumCard key={a.id} a={a} cover={items[0]} n={items.length}
        note={a.auto !== undefined && !/^(Partnerfreigabe|Partner sharing)/.test(a.name) ? `Partner sharing · ${sharedNote(a.id)}` : sharedNote(a.id)} />;
    }
    const items = a.items.map((id) => byId.get(id)).filter((x): x is Photo => !!x);
    return <AlbumCard key={a.id} a={a} cover={(a.cover && byId.get(a.cover)) || items[0]} n={items.length} note={a.space === "family" ? "Whole family" : ""} />;
  };
  return (
    <>
      {head}
      {shared.length > 0 && <><h2 className="palbums-head">Shared</h2><div className="palbums" data-glide="cards">{shared.map(card)}</div></>}
      {mine.length > 0 && <><h2 className="palbums-head" data-glide="self">My albums</h2><div className="palbums" data-glide="cards">{mine.map(card)}</div></>}
    </>
  );
}

export function AlbumView({ photos, reload }: { photos: Photo[]; reload: () => void }) {
  const { id = "" } = useParams();
  const [album, setAlbum] = useState<Album | null | undefined>(undefined);
  const [spacesTick, setSpacesTick] = useState(0);
  useOnFocus(() => { d.sharedAlbums().catch(() => []).then(() => setSpacesTick((t) => t + 1)); });
  useEffect(() => { d.albums().then((l) => setAlbum(l.find((a) => a.id === id) ?? null)).catch(() => setAlbum(null)); }, [id, photos, spacesTick]);
  if (album === undefined) return <Loading />;
  if (!album) return <Alert>Album not found.</Alert>;
  if (d.isShared(album)) return <SharedAlbumView album={album} photos={photos} reload={reload} />;
  const byId = new Map(photos.map((p) => [p.id, p]));
  const items = album.items.map((x) => byId.get(x)).filter((x): x is Photo => !!x);
  return (
    <>
      {back}
      <Grid items={items} reload={reload} flat title={album.name} note={`${album.space === "family" ? "Whole family · " : ""}${count(items.length, "item", "items")}`} empty={<Empty icon={<ImageIcon size={26} />} title="The album is empty" />} />
    </>
  );
}

const back = <Link to="/fotos/alben" className="pback"><ArrowLeft size={18} />Albums</Link>;

type SharedAsk = "add-people" | "remove-person" | "rename" | "delete" | "leave" | "add-photos" | null;

/** A shared album: entries of the family members in it, members on top, ⋮ for people, name and delete/leave. */
/** My Partnerfreigabe fills up in the background: shows what has arrived, until nothing new came for a while. */
function useFilling(album: Album, mine: boolean, show: () => void) {
  useEffect(() => {
    if (!mine || album.auto === undefined) return;
    let n = d.sharedPhotos(album.id).length, quiet = 0;
    const t = setInterval(() => {
      const now = d.sharedPhotos(album.id).length;
      if (now !== n) { n = now; quiet = 0; show(); } else if (++quiet > 12) clearInterval(t);
    }, 1200);
    return () => clearInterval(t);
  }, [album.id, album.auto, mine, show]);
}

function SharedAlbumView({ album, photos, reload }: { album: Album; photos: Photo[]; reload: () => void }) {
  const nav = useNavigate();
  const toast = useToast();
  const [tick, setTick] = useState(0);
  const items = useMemo(() => d.sharedPhotos(album.id), [album, photos, tick]);   // eslint-disable-line react-hooks/exhaustive-deps
  const info = d.sharedInfo(album.id);
  const owner = info.owner === d.me();
  const [ask, setAsk] = useState<SharedAsk>(null);
  const [busy, setBusy] = useState(false);
  const [name, setName] = useState(album.name);
  const [chosen, setChosen] = useState<Set<string>>(new Set());
  const { people } = usePersons(info.members);
  const show = useCallback(() => setTick((t) => t + 1), []);
  const again = () => { show(); reload(); };
  useFilling(album, owner, show);
  const run = async (fn: () => Promise<unknown>, ok: string, after?: () => void) => {
    setBusy(true);
    try { await fn(); toast("ok", ok); setAsk(null); setChosen(new Set()); after ? after() : again(); }
    catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  const close = () => !busy && (setAsk(null), setChosen(new Set()));
  const toggle = (n: string) => setChosen((s) => { const x = new Set(s); if (x.has(n)) x.delete(n); else x.add(n); return x; });
  return (
    <>
      {back}
      <Grid items={items} reload={again} flat shared={album.id} title={album.name} note={`${count(items.length, "item", "items")} · ${sharedNote(album.id)}`} actions={<>
        <div className="share-members" title={info.members.join(", ")}>
          {info.members.map((m) => <span key={m} className={`share-avatar sm ${m === info.owner ? "owner" : ""}`} aria-label={m}>{initial(m)}</span>)}
        </div>
        <Button variant="ghost" icon={<Plus size={18} />} aria-label="Add photos" onClick={() => setAsk("add-photos")}><span className="hide-xs">Add photos</span></Button>
        <MoreMenu label="Manage the album" items={[
          { icon: <UserPlus size={18} />, label: "Add people", on: () => setAsk("add-people") },
          ...(owner ? [
            { icon: <UserMinus size={18} />, label: "Remove a person", on: () => setAsk("remove-person") },
            { icon: <Pencil size={18} />, label: "Rename", on: () => { setName(album.name); setAsk("rename"); } },
            { icon: <Trash2 size={18} />, label: "Delete the album", on: () => setAsk("delete"), danger: true },
          ] : [{ icon: <LogOut size={18} />, label: "Leave the album", on: () => setAsk("leave"), danger: true }]),
        ]} />
      </>}
        empty={<Empty icon={<Users size={26} />} title="No photos yet" text="Tap “Add photos”." />} />
      {ask === "add-photos" && <PhotoPicker photos={d.timeline(photos).filter(d.shareable)} busy={busy} onClose={close}
        onPick={(ids) => run(async () => { const n = await d.addToShared(album.id, ids); if (!n) throw new Error("Everything was already in the album."); }, "Photos added.")} />}
      <Dialog open={ask === "add-people"} onClose={close} title="Add people"
        footer={<><Button onClick={close} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!chosen.size}
            onClick={() => run(() => d.addPeople(album.id, (people ?? []).filter((p) => chosen.has(p.name))), "Added.")}>Add</Button></>}>
        {!people ? <Loading /> : people.length === 0 ? <p className="muted">Everybody in the family is already in it.</p>
          : <PersonPicker people={people} chosen={chosen} toggle={toggle} />}
      </Dialog>
      <Dialog open={ask === "remove-person"} onClose={close} title="Remove a person"
        footer={<Button onClick={close} disabled={busy}>Done</Button>}>
        {info.members.filter((m) => m !== info.owner).length === 0 ? <p className="muted">Nobody but you is in the album.</p>
          : info.members.filter((m) => m !== info.owner).map((m) => (
            <div key={m} className="row" style={{ gap: 12, padding: "6px 0" }}>
              <span className="share-avatar sm">{initial(m)}</span><span className="grow">{m}</span>
              <Button size="sm" variant="danger" disabled={busy} onClick={() => run(() => d.removePerson(album.id, m), `${m} is no longer in the album.`)}>Remove</Button>
            </div>))}
        <p className="muted small">A person you remove no longer sees the album and its photos.</p>
      </Dialog>
      <Dialog open={ask === "rename"} onClose={close} title="Rename the album"
        footer={<><Button onClick={close} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!name.trim()} onClick={() => run(() => d.renameShared(album.id, name.trim(), album.auto), "Renamed.")}>Save</Button></>}>
        <Input value={name} onChange={(e) => setName(e.target.value)} maxLength={120} autoFocus />
      </Dialog>
      <Dialog open={ask === "delete"} onClose={close} title="Delete the album?"
        footer={<><Button onClick={close} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={() => run(() => d.deleteShared(album.id), "Album deleted.", () => { reload(); nav("/fotos/alben"); })}>Delete for everybody</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Delete the album for everybody? The originals stay.</p>
      </Dialog>
      <Dialog open={ask === "leave"} onClose={close} title="Leave the album?"
        footer={<><Button onClick={close} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={() => run(() => d.leaveShared(album.id), "You left the album.", () => { reload(); nav("/fotos/alben"); })}>Leave</Button></>}>
        <p className="muted" style={{ margin: 0 }}>After this you no longer see “{album.name}”. Your originals stay with you.</p>
      </Dialog>
    </>
  );
}

/** Pick photos of the timeline (newest first) to put into a shared album. */
/** Choose photos of the timeline: for a shared album, or 2 to 9 for a collage. */
export function PhotoPicker({ photos, busy, onClose, onPick, title = "Add photos", verb = "Add", least = 1, most = Infinity }: {
  photos: Photo[]; busy: boolean; onClose: () => void; onPick: (ids: string[]) => void; title?: string; verb?: string; least?: number; most?: number }) {
  const [sel, setSel] = useState<Set<string>>(new Set());
  const [shown, setShown] = useState(120);
  const list = useMemo(() => [...photos].sort((a, b) => b.when - a.when), [photos]);
  const toggle = (id: string) => setSel((s) => { const n = new Set(s); if (n.has(id)) n.delete(id); else if (n.size < most) n.add(id); return n; });
  return (
    <Dialog open wide onClose={() => !busy && onClose()} title={title}
      footer={<><span className="grow small faint">{most < Infinity ? `${sel.size} of at most ${most} selected` : ""}</span><Button onClick={onClose} disabled={busy}>Cancel</Button>
        <Button variant="primary" loading={busy} disabled={sel.size < least} onClick={() => onPick([...sel])}>{sel.size ? `${verb} ${sel.size}` : verb.charAt(0).toUpperCase() + verb.slice(1)}</Button></>}>
      {!list.length ? <p className="muted">There are no photos for this yet.</p> : (
        <div className="pgrid picker">
          {list.slice(0, shown).map((p) => (
            <button key={p.id} className={`ptile ${sel.has(p.id) ? "sel" : ""}`} aria-pressed={sel.has(p.id)} aria-label={p.name} onClick={() => toggle(p.id)}>
              <Cover p={p} sharp={false} /><span className="ptile-check"><Check size={16} strokeWidth={3} /></span>
            </button>
          ))}
        </div>
      )}
      {shown < list.length && <Button variant="ghost" block onClick={() => setShown((n) => n + 240)}>Show more</Button>}
    </Dialog>
  );
}
