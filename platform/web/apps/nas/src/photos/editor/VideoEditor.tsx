/**
 * Video editor (Stufe 3, website): trim, sound off, tempo, turn, crop, save a still. The preview is the original
 * <video> turned with CSS; the real work happens on saving (videoExport.ts). Locked-folder videos: still only.
 */
import { useEffect, useMemo, useRef, useState } from "react";
import type { PointerEvent as RPointerEvent } from "react";
import { Camera, Pause, Play, RotateCw, Volume2, VolumeX, X } from "lucide-react";
import { Button, Dialog, Loading, useToast } from "@ui/components";
import type { Photo } from "../gallery";
import * as d from "../data";
import { isIdentityVideo, parseVideo, SPEEDS, turnVideo, videoDuration, type VideoRecipe } from "./videoRecipe";
import "./editor.css";

type Corner = "nw" | "n" | "ne" | "e" | "se" | "s" | "sw" | "w" | "move";
const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));
const same = (a: VideoRecipe, b: VideoRecipe) => JSON.stringify(a) === JSON.stringify(b);
const time = (s: number) => `${Math.floor(s / 60)}:${(s % 60).toFixed(1).padStart(4, "0")}`;
const speedLabel = (x: number) => `${String(x).replace(".", ",")}×`;
const MIN_TRIM = 0.5;

export default function VideoEditor({ photo, start, onDone, save, frame, stillOnly }: {
  /** the video the recipe applies to (the original of an edited version) */
  photo: Photo; start: VideoRecipe | null; onDone: (saved: boolean) => void;
  /** asks how to save and makes the video; false = the person went back to editing */
  save: (r: VideoRecipe) => Promise<boolean>;
  /** stores a still at `t` seconds (source time) */
  frame: (r: VideoRecipe, t: number) => Promise<void>;
  /** locked folder: only turn, crop and save a still */
  stillOnly: boolean;
}) {
  const toast = useToast();
  const first = useMemo(() => start ?? parseVideo({}), [start]);
  const [r, setR] = useState<VideoRecipe>(first);
  const [aspect, setAspect] = useState<"free" | "orig">("free");
  const [meta, setMeta] = useState<{ w: number; h: number; dur: number } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [now, setNow] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [box, setBox] = useState({ w: 0, h: 0 });
  const [ask, setAsk] = useState(false);
  const [busy, setBusy] = useState(false);
  const [grabbing, setGrabbing] = useState(false);
  const stage = useRef<HTMLDivElement>(null);
  const video = useRef<HTMLVideoElement>(null);
  const bar = useRef<HTMLDivElement>(null);
  const dirty = !same(r, first);
  const src = useMemo(() => d.original(photo), [photo]);

  // ---- stage size
  useEffect(() => {
    const el = stage.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setBox({ w: el.clientWidth, h: el.clientHeight }));
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  // the turned picture, fitted into the stage
  const turned = meta ? (r.rot % 180 ? { w: meta.h, h: meta.w } : { w: meta.w, h: meta.h }) : null;
  const f = turned && box.w ? Math.min((box.w - 32) / turned.w, (box.h - 32) / turned.h) : 0;
  const cssW = turned ? Math.max(1, Math.floor(turned.w * f)) : 0, cssH = turned ? Math.max(1, Math.floor(turned.h * f)) : 0;
  // the <video> itself is not turned: it gets the unturned size and a CSS rotation
  const vw = r.rot % 180 ? cssH : cssW, vh = r.rot % 180 ? cssW : cssH;

  const trim = r.trim ?? (meta ? [0, meta.dur] as [number, number] : [0, 0] as [number, number]);

  // ---- playback: stays inside the trim, tempo and sound like the result
  useEffect(() => {
    const v = video.current;
    if (!v) return;
    v.playbackRate = r.speed;
    v.muted = r.mute || r.speed !== 1;
  }, [r.speed, r.mute, meta]);
  const onTime = () => {
    const v = video.current;
    if (!v || !meta) return;
    if (v.currentTime >= trim[1] - 0.02 || v.currentTime < trim[0] - 0.05) v.currentTime = trim[0];
    setNow(v.currentTime);
  };
  const toggle = () => {
    const v = video.current;
    if (!v) return;
    if (v.paused) { if (v.currentTime < trim[0] || v.currentTime >= trim[1] - 0.05) v.currentTime = trim[0]; void v.play(); } else v.pause();
  };

  // ---- crop handles (free or the video's own shape)
  const drag = useRef<{ kind: Corner; x: number; y: number; crop: number[] } | null>(null);
  const down = (kind: Corner) => (e: RPointerEvent) => {
    e.preventDefault(); e.stopPropagation();
    (e.target as Element).setPointerCapture(e.pointerId);
    drag.current = { kind, x: e.clientX, y: e.clientY, crop: [...r.crop] };
  };
  const move = (e: RPointerEvent) => {
    const dr = drag.current;
    if (!dr || !cssW || !turned) return;
    const dx = (e.clientX - dr.x) / cssW, dy = (e.clientY - dr.y) / cssH;
    let [x0, y0, x1, y1] = dr.crop;
    const MIN = 0.05, k = dr.kind;
    if (k === "move") {
      const w = x1 - x0, h = y1 - y0;
      x0 = clamp(x0 + dx, 0, 1 - w); y0 = clamp(y0 + dy, 0, 1 - h); x1 = x0 + w; y1 = y0 + h;
    } else {
      if (k.includes("w")) x0 = clamp(x0 + dx, 0, x1 - MIN);
      if (k.includes("e")) x1 = clamp(x1 + dx, x0 + MIN, 1);
      if (k.includes("n")) y0 = clamp(y0 + dy, 0, y1 - MIN);
      if (k.includes("s")) y1 = clamp(y1 + dy, y0 + MIN, 1);
      if (aspect === "orig") {
        // same shape as the whole picture: in 0..1 units that means as wide as high
        if (k === "n" || k === "s") { const w = y1 - y0, cx = (x0 + x1) / 2; x0 = cx - w / 2; x1 = cx + w / 2; }
        else { const h = x1 - x0; if (k.includes("n")) y0 = y1 - h; else if (k.includes("s")) y1 = y0 + h; else { const cy = (y0 + y1) / 2; y0 = cy - h / 2; y1 = cy + h / 2; } }
        if (x0 < 0 || y0 < 0 || x1 > 1 || y1 > 1) return;
      }
    }
    setR((p) => parseVideo({ ...p, crop: [x0, y0, x1, y1] }, meta?.dur));
  };
  const up = () => { drag.current = null; };
  const chooseAspect = (a: "free" | "orig") => {
    setAspect(a);
    if (a === "orig") setR((p) => {
      const [x0, y0, x1, y1] = p.crop, s = Math.min(x1 - x0, y1 - y0), cx = (x0 + x1) / 2, cy = (y0 + y1) / 2;
      const nx = clamp(cx - s / 2, 0, 1 - s), ny = clamp(cy - s / 2, 0, 1 - s);
      return parseVideo({ ...p, crop: [nx, ny, nx + s, ny + s] }, meta?.dur);
    });
  };

  // ---- trim handles
  const tdrag = useRef<{ which: 0 | 1 } | null>(null);
  const tdown = (which: 0 | 1) => (e: RPointerEvent) => {
    e.preventDefault(); e.stopPropagation();
    (e.target as Element).setPointerCapture(e.pointerId);
    tdrag.current = { which };
    video.current?.pause();
  };
  const tmove = (e: RPointerEvent) => {
    if (!tdrag.current || !meta || !bar.current) return;
    const b = bar.current.getBoundingClientRect();
    const t = clamp(((e.clientX - b.left) / b.width) * meta.dur, 0, meta.dur);
    const [a, z] = trim;
    const next: [number, number] = tdrag.current.which === 0 ? [Math.min(t, z - MIN_TRIM), z] : [a, Math.max(t, a + MIN_TRIM)];
    const whole = next[0] <= 0.05 && next[1] >= meta.dur - 0.05;
    setR((p) => parseVideo({ ...p, trim: whole ? null : next }, meta.dur));
    if (video.current) video.current.currentTime = tdrag.current.which === 0 ? next[0] : next[1];
  };
  const tup = () => { tdrag.current = null; };
  const seek = (e: RPointerEvent) => {
    if (!meta || !bar.current || !video.current) return;
    const b = bar.current.getBoundingClientRect();
    video.current.currentTime = clamp(((e.clientX - b.left) / b.width) * meta.dur, trim[0], trim[1]);
  };

  const cancel = () => (dirty ? setAsk(true) : onDone(false));
  const doSave = async () => {
    video.current?.pause();
    setBusy(true);
    try { if (await save(r)) onDone(true); }
    catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };
  const still = async () => {
    const v = video.current;
    if (!v) return;
    v.pause();
    setGrabbing(true);
    try { await frame(r, v.currentTime); toast("ok", "Standbild gespeichert."); }
    catch (e) { toast("bad", (e as Error).message); }
    finally { setGrabbing(false); }
  };
  useEffect(() => {
    const k = (e: KeyboardEvent) => { if (e.key === "Escape" && !ask && !busy) { e.stopPropagation(); cancel(); } };
    window.addEventListener("keydown", k, true);
    return () => window.removeEventListener("keydown", k, true);
  });

  const out = meta ? videoDuration(r, meta.dur) : 0;
  const pct = (t: number) => (meta && meta.dur > 0 ? `${(t / meta.dur) * 100}%` : "0%");
  return (
    <div className="editor" role="dialog" aria-modal="true" aria-label={`${photo.name} bearbeiten`}>
      <div className="ed-bar">
        <Button variant="ghost" icon={<X size={20} />} aria-label="Abbrechen" onClick={cancel} disabled={busy} />
        <span className="grow ellipsis small">{stillOnly ? "Standbild" : "Video bearbeiten"}</span>
        <Button variant="ghost" onClick={() => { setR(parseVideo({})); setAspect("free"); }} disabled={busy || isIdentityVideo(r)}>Zurücksetzen</Button>
        {!stillOnly && <Button variant="primary" onClick={doSave} loading={busy} disabled={!meta || !dirty || r.stab}>Speichern</Button>}
      </div>
      <div className="ed-stage" ref={stage}>
        {error ? <p className="ed-error">{error}</p> : !meta && <Loading />}
        <div className="ed-canvas" style={{ width: cssW, height: cssH, visibility: meta ? "visible" : "hidden" }}
          onPointerMove={move} onPointerUp={up} onPointerCancel={up}>
          <video ref={video} src={src} playsInline preload="auto" className="ved-video"
            style={{ width: vw, height: vh, transform: `translate(-50%, -50%) rotate(${r.rot}deg)` }}
            onLoadedMetadata={(e) => {
              const v = e.currentTarget;
              if (!v.videoWidth || !Number.isFinite(v.duration)) { setError("Dieses Video kann der Browser nicht abspielen."); return; }
              setMeta({ w: v.videoWidth, h: v.videoHeight, dur: v.duration });
              setR((p) => parseVideo(p, v.duration));
              if (first.trim) v.currentTime = first.trim[0];
            }}
            onError={() => setError("Dieses Video kann der Browser nicht abspielen.")}
            onTimeUpdate={onTime} onPlay={() => setPlaying(true)} onPause={() => setPlaying(false)} onClick={toggle} />
          <div className="ed-cropbox" style={{ left: `${r.crop[0] * 100}%`, top: `${r.crop[1] * 100}%`, width: `${(r.crop[2] - r.crop[0]) * 100}%`, height: `${(r.crop[3] - r.crop[1]) * 100}%` }}
            onPointerDown={down("move")} onDoubleClick={toggle}>
            {(["nw", "n", "ne", "e", "se", "s", "sw", "w"] as Corner[]).map((c) => <span key={c} className={"ed-h ed-h-" + c} onPointerDown={down(c)} />)}
          </div>
        </div>
      </div>
      <div className="ed-panel ved-panel">
        <div className="ved-play">
          <Button variant="ghost" icon={playing ? <Pause size={20} /> : <Play size={20} />} aria-label={playing ? "Anhalten" : "Abspielen"} onClick={toggle} disabled={!meta} />
          <div className="ved-bar" ref={bar} onPointerDown={seek} onPointerMove={tmove} onPointerUp={tup} onPointerCancel={tup}>
            <div className="ved-sel" style={{ left: pct(trim[0]), width: `calc(${pct(trim[1])} - ${pct(trim[0])})` }} />
            <div className="ved-head" style={{ left: pct(now) }} />
            {!stillOnly && <>
              <span className="ved-grip" style={{ left: pct(trim[0]) }} onPointerDown={tdown(0)} role="slider" aria-label="Anfang" aria-valuenow={trim[0]} />
              <span className="ved-grip" style={{ left: pct(trim[1]) }} onPointerDown={tdown(1)} role="slider" aria-label="Ende" aria-valuenow={trim[1]} />
            </>}
          </div>
        </div>
        <div className="ved-times small">
          <span>{time(trim[0])}</span>
          <span>{stillOnly ? time(now) : `Länge ${time(out)}`}</span>
          <span>{time(trim[1])}</span>
        </div>
        <div className="ed-row">
          <Button variant="ghost" icon={<RotateCw size={18} />} onClick={() => setR((p) => turnVideo(p))} disabled={!meta}>Drehen</Button>
          <div className="ed-chips">
            <button className={"chip" + (aspect === "free" ? " on" : "")} onClick={() => chooseAspect("free")}>Frei</button>
            <button className={"chip" + (aspect === "orig" ? " on" : "")} onClick={() => chooseAspect("orig")}>Original</button>
          </div>
          {!stillOnly && <Button variant="ghost" icon={r.mute ? <VolumeX size={18} /> : <Volume2 size={18} />}
            onClick={() => setR((p) => ({ ...p, mute: !p.mute }))}>{r.mute ? "Ton aus" : "Ton an"}</Button>}
          <Button variant="ghost" icon={<Camera size={18} />} onClick={still} loading={grabbing} disabled={!meta || busy}>Standbild speichern</Button>
        </div>
        {!stillOnly && <div className="ed-chips ved-speed" aria-label="Tempo">
          {SPEEDS.map((x) => <button key={x} className={"chip" + (r.speed === x ? " on" : "")} onClick={() => setR((p) => ({ ...p, speed: x }))}>{speedLabel(x)}</button>)}
          {r.speed !== 1 && !r.mute && <span className="small ved-note">Bei anderem Tempo ohne Ton</span>}
          {r.stab && <button className="chip on" onClick={() => setR((p) => ({ ...p, stab: false }))}>Stabilisieren</button>}
          {r.stab && <span className="small ved-note">Stabilisieren geht nur in der App. Zum Speichern hier ausschalten.</span>}
        </div>}
      </div>
      <Dialog open={ask} onClose={() => setAsk(false)} title="Änderungen verwerfen?"
        footer={<><Button onClick={() => setAsk(false)}>Weiter bearbeiten</Button><Button variant="danger" onClick={() => onDone(false)}>Verwerfen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Die Bearbeitung ist noch nicht gespeichert.</p>
      </Dialog>
    </div>
  );
}
