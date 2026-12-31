/**
 * What the viewer shows: the photo in the middle and its neighbours left and right of it, already loaded. Going on glides to a
 * photo that is there, so nobody sees it load. A finger pulls the strip along, and it glides on when it is let go.
 */
import { Suspense, lazy, useEffect, useLayoutEffect, useRef, useState } from "react";
import type { CSSProperties, PointerEvent as ReactPointer } from "react";
import * as d from "./data";
import type { Photo } from "./gallery";
import { calm, showable } from "./media";
import { sharpUrl } from "./previews";
import { learnRatio, ratioOf } from "./ratio";
import { isAvi } from "../video/avi";

const AviPlayer = lazy(() => import("../video/AviPlayer").then((m) => ({ default: m.AviPlayer })));

/** between two photos, the same as in photos.css */
const GAP = 40;
/** changes that come faster than this (a key held down) do not glide */
const HURRY = 160;
/** the curve of the site; after a swipe one that starts as fast as the finger was */
export const EASE = "cubic-bezier(.2, 0, 0, 1)";
const FLICK = "cubic-bezier(.2, .6, .25, 1)";

const zoomedIn = () => (window.visualViewport?.scale ?? 1) > 1.05;
/** Is the original small enough to be loaded before anybody asks for it? */
const light = (p: Photo) => p.size < 15e6 && (p.w ?? 0) * (p.h ?? 0) < 26e6 && !(navigator as { connection?: { saveData?: boolean } }).connection?.saveData;

export function Stage({ list, index, onIndex, onClose, still, motion, onMotionEnd, onSize }: {
  list: Photo[]; index: number; onIndex: (i: number) => void; onClose: () => void;
  /** an editor is open: nothing may play behind it */
  still?: boolean;
  /** the short video inside of this photo, while it plays */
  motion?: string | null; onMotionEnd?: () => void;
  /** real size of a photo that stores none, once it is known */
  onSize?: (size: { id: string; w: number; h: number }) => void;
}) {
  const p = list[index];
  const strip = useRef<HTMLDivElement>(null), anim = useRef<Animation | null>(null);
  const last = useRef(-1e9), speed = useRef(0);
  const [first] = useState(p.id);                           // the viewer was opened with this one

  // ------------------------------------------------------------ gliding
  /** Where the strip is seen right now: under the finger or on its way. */
  const seen = () => { const m = new DOMMatrixReadOnly(getComputedStyle(strip.current!).transform); return { x: m.m41, y: m.m42 }; };
  const hold = (x: number, y: number) => { anim.current?.cancel(); anim.current = null; strip.current!.style.transform = x || y ? `translate(${x}px, ${y}px)` : ""; };
  /** From there to its place. */
  const glide = (x: number, y: number) => {
    const way = Math.hypot(x, y), v = Math.abs(speed.current);
    speed.current = 0;
    hold(0, 0);
    if (way < 1 || calm()) return;
    anim.current = strip.current!.animate([{ transform: `translate(${x}px, ${y}px)` }, { transform: "none" }],
      v > 0.2 ? { duration: Math.max(170, Math.min(320, (3 * way) / v)), easing: FLICK } : { duration: 320, easing: EASE });
  };
  const was = useRef<{ id: string; left?: string; right?: string } | null>(null);
  useLayoutEffect(() => {
    const b = was.current;
    was.current = { id: p.id, left: list[index - 1]?.id, right: list[index + 1]?.id };
    if (!b || b.id === p.id) return;
    // also when the photo before is gone (deleted): the next one comes from where it was waiting
    const dir = b.right === p.id ? 1 : b.left === p.id ? -1 : 0, now = performance.now(), hurry = now - last.current < HURRY;
    last.current = now;
    if (!dir || hurry) { speed.current = 0; hold(0, 0); return; }
    const way = strip.current!.clientWidth + GAP;
    glide(Math.max(-way, Math.min(way, seen().x + dir * way)), 0);
  });

  // ------------------------------------------------------------ one finger: left/right = next photo, down = back to the grid.
  // While the page is zoomed in the browser moves the view instead (class "zoomed" on the viewer allows that).
  const touch = useRef<{ x: number; y: number; base: number; axis: "" | "x" | "y"; vx: number; vy: number; lx: number; ly: number; lt: number } | null>(null);
  const down = (e: ReactPointer) => {
    if (e.pointerType !== "touch") return;
    if (!e.isPrimary) { if (touch.current) { touch.current = null; const s = seen(); glide(s.x, s.y); } return; }      // a second finger zooms
    const on = e.target as HTMLElement, controls = on instanceof HTMLVideoElement && on.controls && e.clientY > on.getBoundingClientRect().bottom - 90;
    if (controls || zoomedIn()) { touch.current = null; return; }
    // a strip that is still on its way is caught
    const s = seen();
    if (s.x) hold(s.x, 0);
    touch.current = { x: e.clientX, y: e.clientY, base: s.x, axis: s.x ? "x" : "", vx: 0, vy: 0, lx: e.clientX, ly: e.clientY, lt: e.timeStamp };
  };
  const pulled = (s: { base: number }, dx: number) => { const x = s.base + dx; return list[index + (x < 0 ? 1 : -1)] ? x : x * 0.35; };
  const move = (e: ReactPointer) => {
    const s = touch.current;
    if (!s || !e.isPrimary || zoomedIn()) return;
    const dx = e.clientX - s.x, dy = e.clientY - s.y, dt = e.timeStamp - s.lt;
    if (dt > 0) {
      s.vx = s.vx * 0.4 + ((e.clientX - s.lx) / dt) * 0.6; s.vy = s.vy * 0.4 + ((e.clientY - s.ly) / dt) * 0.6;
      s.lx = e.clientX; s.ly = e.clientY; s.lt = e.timeStamp;
    }
    if (!s.axis) { if (Math.hypot(dx, dy) < 8) return; s.axis = Math.abs(dx) >= Math.abs(dy) ? "x" : "y"; }
    if (s.axis === "x") hold(pulled(s, dx), 0); else hold(0, Math.max(0, dy));
  };
  const up = (e: ReactPointer) => {
    const s = touch.current;
    if (!s || !e.isPrimary) return;
    touch.current = null;
    if (zoomedIn()) return;
    const dx = e.clientX - s.x, dy = e.clientY - s.y, x = pulled(s, dx), rested = e.timeStamp - s.lt > 90, vx = rested ? 0 : s.vx, vy = rested ? 0 : s.vy;
    if (s.axis === "x") {
      // a flick counts for itself: the strip can still be on its way from the one before
      const flick = Math.abs(vx) > 0.3 && Math.abs(dx) > 16 && Math.sign(vx) === Math.sign(dx);
      const far = Math.abs(x) > Math.min(110, strip.current!.clientWidth * 0.22) && (Math.sign(vx) === Math.sign(x) || Math.abs(vx) < 0.3);
      const n = index + ((flick ? dx : x) < 0 ? 1 : -1);
      if (list[n] && (flick || far)) { speed.current = vx; onIndex(n); return; }
    } else if (s.axis === "y" && (dy > 110 || (vy > 0.5 && dy > 40))) { onClose(); return; }
    const at = seen();
    glide(at.x, at.y);
  };
  const cancel = () => { if (!touch.current) return; touch.current = null; const s = seen(); glide(s.x, s.y); };

  // ------------------------------------------------------------ what is loaded when
  const [rested, setRested] = useState<string | null>(null), [whole, setWhole] = useState<string | null>(null);
  useEffect(() => { const t = setTimeout(() => setRested(p.id), 380); return () => clearTimeout(t); }, [p.id]);
  const rest = rested === p.id;

  return (
    <div className="pviewer-stage" onPointerDown={down} onPointerMove={move} onPointerUp={up} onPointerCancel={cancel}
      onClick={(e) => (e.target as HTMLElement).matches(".pviewer-stage, .pstrip, .pcell") && onClose()}>
      <div ref={strip} className="pstrip">
        {[index - 1, index, index + 1].filter((i) => list[i]).map((i) => {
          const q = list[i], now = i === index;
          return (
            <div key={q.id} className={`pcell ${now ? "now" : ""}`} style={{ "--at": i - index } as CSSProperties} aria-hidden={!now || undefined}>
              {q.video ? <Clip p={q} now={now} near={rest} still={still} soon={q.id === first} />
                : <Shot p={q} now={now} near={rest} ahead={rest && whole === p.id && light(q)} soon={q.id === first} motion={now ? motion : null} onMotionEnd={onMotionEnd}
                  onSize={now ? (px) => onSize?.({ id: q.id, ...px }) : undefined} onWhole={now ? () => setWhole(q.id) : undefined} />}
            </div>
          );
        })}
      </div>
    </div>
  );
}

interface PictureProps {
  p: Photo;
  /** it is the one to be seen / the viewer rests at its neighbour / the neighbour is complete: get this one ready, too */
  now: boolean; near?: boolean; ahead?: boolean;
  /** the viewer was opened with it: no gliding to wait for */
  soon?: boolean;
  /** poster of a video: fills the place like the video will, no original */
  poster?: boolean;
  /** something else shows in its place */
  hidden?: boolean;
  onSize?: (px: { w: number; h: number }) => void;
  onWhole?: () => void;
}

/** The photo: the small preview is there at once, the 1024 px one and the original come on top as they arrive. */
function Picture({ p, now, near, ahead, soon, poster, hidden, onSize, onWhole }: PictureProps) {
  const [size, setSize] = useState(p.w && p.h ? { w: p.w, h: p.h } : null);      // real size in pixels, once known
  const [ratio, setRatio] = useState(() => ratioOf(p));
  const [level, setLevel] = useState(0);
  const [mid, setMid] = useState(now), [full, setFull] = useState(false), [bad, setBad] = useState(false);
  const [sharp] = useState(() => sharpUrl(p));
  const orig = !poster && !bad && showable(p);
  useEffect(() => { if (now || near) setMid(true); }, [now, near]);
  useEffect(() => {
    if (full || !orig || !(now || ahead)) return;
    // whoever flies through the photos does not need the big files on the way, and gliding goes first
    const t = setTimeout(() => setFull(true), ahead ? 0 : soon ? 160 : 340);
    return () => clearTimeout(t);
  }, [now, ahead, full, orig, soon]);
  // leaving stops the download
  const big = useRef<HTMLImageElement | null>(null);
  useEffect(() => () => { if (big.current && !big.current.complete) big.current.removeAttribute("src"); }, []);

  const whole = level === 3 || (level === 2 && !orig);
  const told = useRef({ onSize, onWhole });
  told.current = { onSize, onWhole };
  useEffect(() => { if (now && whole) told.current.onWhole?.(); }, [now, whole]);
  useEffect(() => { if (now && size && !(p.w && p.h)) told.current.onSize?.(size); }, [now, size, p]);
  const loaded = (n: number) => (e: { currentTarget: HTMLImageElement }) => {
    const { naturalWidth: a, naturalHeight: b } = e.currentTarget;
    if (a && b) { learnRatio(p, a, b); if (n === 3) setSize({ w: a, h: b }); else if (!size) setRatio(a / b); }
    setLevel((x) => Math.max(x, n));
  };
  const cls = (n: number) => (level > n ? "under" : level === n ? "in" : "");
  const r = size ? size.w / size.h : ratio;
  return (
    // small pictures are not blown up
    <div className={`pviewer-pic ${hidden ? "off" : ""}`} role="img" aria-label={p.name} style={{ "--r": r.toFixed(5), "--cap": size && !poster ? `${size.w}px` : "99999px" } as CSSProperties}>
      <img src={d.thumb(p)} alt="" className={cls(1)} onLoad={loaded(1)} draggable={false} />
      {mid && <img src={sharp} alt="" className={cls(2)} onLoad={loaded(2)} draggable={false} />}
      {/* without it the 1024 preview stays (formats the browser cannot show) */}
      {full && orig && <img ref={(el) => { if (el) big.current = el; }} src={d.original(p)} alt="" className={cls(3)} onLoad={loaded(3)} onError={() => setBad(true)} draggable={false} />}
    </div>
  );
}

/** A photo, and over it the short video that some phones store in it. */
function Shot({ motion, onMotionEnd, ...pic }: PictureProps & { motion?: string | null; onMotionEnd?: () => void }) {
  const [over, setOver] = useState(false);
  useEffect(() => { if (!motion) setOver(false); }, [motion]);
  return <>
    <Picture {...pic} hidden={!!motion && over} />
    {motion && <video src={motion} autoPlay playsInline onLoadedData={() => setOver(true)} onEnded={onMotionEnd} onError={onMotionEnd} onClick={onMotionEnd} />}
  </>;
}

/** A video: its preview glides and flies like a photo, the player lies on top of it. */
function Clip({ p, now, near, still, soon }: PictureProps & { still?: boolean }) {
  const want = now && !still;
  const [on, setOn] = useState(want && !!soon);
  const [kind, setKind] = useState<"video" | "avi" | "none">(() => (isAvi(p.name, p.mime) ? "avi" : "video"));
  const [over, setOver] = useState(false);
  const video = useRef<HTMLVideoElement>(null);
  useEffect(() => {
    if (want) void video.current?.play().catch(() => {}); else video.current?.pause();
    // it starts when the gliding is nearly over, and stays until it is out of sight
    const t = setTimeout(() => setOn(want), want ? 220 : still ? 0 : 420);
    return () => clearTimeout(t);
  }, [want, still]);
  useEffect(() => { if (!on) setOver(false); }, [on]);
  /** the name of the file may lie */
  const failed = async () => {
    const { reallyAvi } = await import("../video/player");
    setKind(await reallyAvi({ url: d.original(p), size: p.size }) ? "avi" : "none");
  };
  if (kind === "none") return <div className="preview-note"><img src={d.thumb(p, 1024)} alt="" /><p>Dieses Videoformat kann der Browser nicht abspielen – bitte herunterladen.</p></div>;
  return <>
    <Picture p={p} now={now} near={near} poster hidden={on && over} />
    {on && !still && (kind === "avi"
      ? <Suspense fallback={null}><AviPlayer url={d.original(p)} size={p.size} poster={d.thumb(p, 1024)} active={want} onShow={() => setOver(true)} /></Suspense>
      : <video ref={video} src={d.original(p)} controls autoPlay playsInline onLoadedData={() => setOver(true)} onError={() => void failed()} />)}
  </>;
}
