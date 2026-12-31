/** Video player for AVI files, which browsers cannot play themselves. Looks like the other floating bars of the site. */
import { useCallback, useEffect, useRef, useState } from "react";
import { LoaderCircle, Maximize, Minimize, Pause, Play, RotateCcw, Volume2, VolumeX } from "lucide-react";
import { Button } from "@ui/components";
import type { Info, Trouble } from "./engine";
import { Player, type State } from "./player";
import "./avi.css";

const clock = (s: number) => {
  const t = Math.floor(s + 0.05), h = Math.floor(t / 3600), two = (n: number) => String(n).padStart(2, "0");
  return h ? `${h}:${two(Math.floor(t / 60) % 60)}:${two(t % 60)}` : `${Math.floor(t / 60)}:${two(t % 60)}`;
};
const reason = (t: Trouble) => t.why === "format" ? `Dieses Video ist im Format „${t.name}“ gespeichert. Das kann die Website nicht abspielen – bitte herunterladen.`
  : t.why === "network" ? "Das Video konnte nicht geladen werden. Vielleicht ist der Server aus oder die Verbindung weg."
  : "Dieses Video lässt sich hier nicht abspielen, vielleicht ist die Datei beschädigt – bitte herunterladen.";

type Full = Element & { webkitRequestFullscreen?: () => void };
const fullNow = () => document.fullscreenElement ?? (document as { webkitFullscreenElement?: Element | null }).webkitFullscreenElement ?? null;

export function AviPlayer({ url, size, poster, active = true, onShow }: { url: string; size: number; poster?: string; active?: boolean; /** it shows a picture (or why not) */ onShow?: () => void }) {
  const root = useRef<HTMLDivElement>(null), canvas = useRef<HTMLCanvasElement>(null), bar = useRef<HTMLInputElement>(null), time = useRef<HTMLSpanElement>(null);
  const player = useRef<Player | null>(null), moving = useRef(false), keyed = useRef(false), sleep = useRef<ReturnType<typeof setTimeout>>();
  const [info, setInfo] = useState<Info | null>(null);
  const [state, setState] = useState<State>("loading");
  const [trouble, setTrouble] = useState<Trouble | null>(null);
  const [slow, setSlow] = useState(false);
  const [part, setPart] = useState(0);
  const [awake, setAwake] = useState(true);
  const [level, setLevel] = useState({ loud: 1, muted: false });
  const [full, setFull] = useState(false);
  const [again, setAgain] = useState(0);
  const [posterOk, setPosterOk] = useState(true);

  /** the time and the slider change many times a second: without React */
  const show = useCallback((t: number) => {
    const d = player.current?.duration ?? 0, b = bar.current;
    if (time.current) time.current.textContent = `${clock(t)} / ${clock(d)}`;
    if (!b || !d) return;
    if (!moving.current) b.value = String(t);
    b.style.setProperty("--p", `${Math.min(100, (Number(b.value) / d) * 100)}%`);
    b.setAttribute("aria-valuetext", `${clock(Number(b.value))} von ${clock(d)}`);
  }, []);

  useEffect(() => {
    if (!active) return;
    setInfo(null); setState("loading"); setTrouble(null); setPart(0);
    const p = new Player(canvas.current!, { url, size }, {
      ready: (i) => { setInfo(i); setLevel(p.level); requestAnimationFrame(() => show(0)); }, state: setState, time: show, progress: setPart, bad: setTrouble,
    }, true);
    player.current = p;
    return () => { player.current = null; p.close(); };
  }, [url, size, active, again, show]);

  const shows = useRef(onShow);
  shows.current = onShow;
  useEffect(() => { if (info || trouble) shows.current?.(); }, [info, trouble]);

  // a short wait is not worth a spinner
  const waits = !trouble && (state === "loading" || state === "waiting");
  useEffect(() => { if (!waits) { setSlow(false); return; } const t = setTimeout(() => setSlow(true), 350); return () => clearTimeout(t); }, [waits]);

  const wake = useCallback((ms = 2600) => { setAwake(true); clearTimeout(sleep.current); sleep.current = setTimeout(() => setAwake(false), ms); }, []);
  useEffect(() => { if (state === "playing") wake(); else { clearTimeout(sleep.current); setAwake(true); } return () => clearTimeout(sleep.current); }, [state, wake]);
  useEffect(() => {
    const on = () => setFull(!!root.current && fullNow() === root.current);
    for (const e of ["fullscreenchange", "webkitfullscreenchange"]) document.addEventListener(e, on);
    return () => { for (const e of ["fullscreenchange", "webkitfullscreenchange"]) document.removeEventListener(e, on); };
  }, []);

  const mute = useCallback(() => { const p = player.current; if (!p) return; const l = p.level; p.volume(l.loud || 1, !l.muted); setLevel(p.level); }, []);
  const canFull = typeof document !== "undefined" && (document.fullscreenEnabled || !!(Element.prototype as Full).webkitRequestFullscreen);
  const toggleFull = useCallback(() => {
    const el = root.current as Full | null, d = document as Document & { webkitExitFullscreen?: () => void };
    if (fullNow()) { if (d.exitFullscreen) void d.exitFullscreen().catch(() => {}); else d.webkitExitFullscreen?.(); }
    else if (el?.requestFullscreen) void el.requestFullscreen().catch(() => {}); else el?.webkitRequestFullscreen?.();
  }, []);
  useEffect(() => {
    if (!active || !info) return;
    const k = (e: KeyboardEvent) => {
      const at = e.target as HTMLElement;
      if (e.ctrlKey || e.metaKey || e.altKey || at.closest?.("input:not([type=range]), textarea, select, .menu, .dialog-foot") || (document.querySelector("dialog[open], .dialog") && !root.current?.closest("dialog, .dialog"))) return;
      if ((e.key === " " && !at.closest?.("button, a")) || e.key === "k") { e.preventDefault(); player.current?.toggle(); wake(); }
      else if (e.key === "m") mute();
      else if (e.key === "f" && canFull) toggleFull();
    };
    window.addEventListener("keydown", k);
    return () => window.removeEventListener("keydown", k);
  }, [active, info, wake, mute, toggleFull, canFull]);

  /** the slider: key pictures while it moves, the exact place when it is let go */
  const drag = () => { moving.current = true; player.current?.seek(Number(bar.current!.value), false); wake(8000); };
  const drop = useCallback(() => { if (!moving.current) return; moving.current = false; player.current?.seek(Number(bar.current!.value), true); wake(); }, [wake]);
  useEffect(() => {
    // "change" = the value is final. Counts, too, in case the browser never tells that the finger is up; with the keys it comes at every step
    const el = bar.current, final = () => { if (!keyed.current) drop(); };
    el?.addEventListener("change", final);
    return () => el?.removeEventListener("change", final);
  }, [info, trouble, drop]);
  const tap = (e: React.MouseEvent) => {
    const finger = (e.nativeEvent as PointerEvent).pointerType === "touch";
    if (!info || trouble) return;
    if (finger && state === "playing") { if (awake) { clearTimeout(sleep.current); setAwake(false); } else wake(); }
    else player.current?.toggle();
  };

  if (trouble) return (
    <div className="preview-note avi-note">
      {poster && posterOk && <img src={poster} alt="" onError={() => setPosterOk(false)} />}
      <p>{reason(trouble)}</p>
      {trouble.why === "network" && <Button icon={<RotateCcw size={16} />} onClick={() => setAgain((n) => n + 1)}>Noch einmal versuchen</Button>}
    </div>);
  const plays = state === "playing" || state === "waiting";
  return (
    <div ref={root} className={`avi ${awake || !plays ? "awake" : ""} ${full ? "full" : ""}`} style={info ? { "--shape": info.shape } as React.CSSProperties : undefined}
      onPointerMove={(e) => e.pointerType === "mouse" && plays && wake()} onClick={tap}>
      <canvas ref={canvas} className={info ? "in" : ""} />
      {!info && poster && posterOk && <img className="avi-poster" src={poster} alt="" draggable={false} onError={() => setPosterOk(false)} />}
      {slow && <span className="avi-wait"><LoaderCircle size={44} />{!info && part > 0.02 && <span>Wird vorbereitet … {Math.round(part * 100)} %</span>}</span>}
      {info && (state === "paused" || state === "ended") && <button className="avi-big" aria-label="Abspielen" onClick={(e) => { e.stopPropagation(); player.current?.play(); }}><Play size={34} fill="currentColor" /></button>}
      {info?.silent && <span className="avi-hint">Ohne Ton: „{info.silent}“ kann die Website nicht abspielen.</span>}
      {info && <div className="avi-bar" onClick={(e) => e.stopPropagation()} onPointerDown={(e) => e.stopPropagation()} onKeyDown={(e) => { if (e.key.startsWith("Arrow") && e.target === bar.current) e.stopPropagation(); }}>
        <button aria-label={plays ? "Pause" : "Abspielen"} title={plays ? "Pause" : "Abspielen"} onClick={() => player.current?.toggle()}>{plays ? <Pause size={20} fill="currentColor" /> : <Play size={20} fill="currentColor" />}</button>
        <span ref={time} className="avi-time">0:00 / {clock(info.duration)}</span>
        <input ref={bar} type="range" min={0} max={info.duration} step={Math.min(1, info.duration / 200)} defaultValue={0} aria-label="Stelle im Video"
          onInput={drag} onPointerUp={drop} onPointerCancel={drop} onKeyDown={() => { keyed.current = true; }} onKeyUp={() => { keyed.current = false; drop(); }} onBlur={() => { keyed.current = false; drop(); }} />
        {info.sound !== null && <button aria-label={level.muted ? "Ton an" : "Ton aus"} title={level.muted ? "Ton an" : "Ton aus"} onClick={mute}>{level.muted ? <VolumeX size={20} /> : <Volume2 size={20} />}</button>}
        {info.sound !== null && <input className="avi-loud" type="range" min={0} max={1} step={0.02} value={level.muted ? 0 : level.loud} aria-label="Lautstärke"
          style={{ "--p": `${(level.muted ? 0 : level.loud) * 100}%` } as React.CSSProperties}
          onChange={(e) => { const p = player.current, v = Number(e.target.value); if (!p) return; p.volume(v || p.level.loud, v === 0); setLevel(p.level); }} />}
        {canFull && <button aria-label={full ? "Vollbild beenden" : "Vollbild"} title={full ? "Vollbild beenden" : "Vollbild"} onClick={toggleFull}>{full ? <Minimize size={20} /> : <Maximize size={20} />}</button>}
      </div>}
    </div>
  );
}
